using System.Collections;
using System.IO.Pipes;
using System.Text;
using System.Text.Json;

namespace FlinkVPN.WinUI.Services;

/// <summary>
/// Client half of the existing engine IPC contract (IPC-01), ported 1:1
/// from shared-core EngineIpc.kt / EngineIpcClient.kt. Do not change the
/// wire shape here: the Go helper (windows/helper) is the authority.
/// Transport: Windows Named Pipe "flylink-engine-v1", NDJSON frames,
/// 64 KiB cap, one outstanding request, per-type timeouts, hello must
/// present service "flylink-engine" + protocol v1.
/// </summary>
public sealed class EngineIpcClient : IDisposable
{
    public const int ProtocolVersion = 1;
    public const int MaxMessageBytes = 64 * 1024;
    public const string ServiceName = "flylink-engine";
    public const string DefaultPipeName = "flylink-engine-v1";

    private static readonly HashSet<string> Whitelist = new()
    {
        "ipc.hello", "config.begin", "config.chunk", "config.commit",
        "config.abort", "grant.challenge", "engine.start", "engine.stop",
        "engine.startLocal", "engine.status", "engine.subscribe",
        "engine.diagnostics", "engine.traffic", "helper.provisionChallenge",
        "helper.provision", "helper.provisionStatus",
        "helper.update", "helper.updateStatus",
        "helper.clearReconnectMarker",
    };

    private static readonly Dictionary<string, int> TimeoutsMs = new()
    {
        ["ipc.hello"] = 5_000, ["engine.status"] = 5_000,
        ["engine.subscribe"] = 5_000, ["config.begin"] = 10_000,
        ["config.commit"] = 10_000, ["config.abort"] = 10_000,
        ["engine.start"] = 60_000, ["engine.startLocal"] = 60_000,
        ["engine.stop"] = 60_000, ["engine.diagnostics"] = 10_000, ["engine.traffic"] = 5_000,
        ["grant.challenge"] = 10_000,
        ["helper.provisionChallenge"] = 10_000,
        ["helper.provision"] = 30_000,
        ["helper.provisionStatus"] = 10_000,
        ["helper.update"] = 10_000, ["helper.updateStatus"] = 10_000,
        ["helper.clearReconnectMarker"] = 10_000,
        ["config.chunk"] = 10_000,
    };

    private static readonly HashSet<string> ForbiddenKeys = new()
    {
        "path", "command", "cmd", "url", "executable", "shell",
    };

    private readonly string _pipeName;
    private readonly SemaphoreSlim _gate = new(1, 1);
    private NamedPipeClientStream? _pipe;
    // Bounded NDJSON line reader state (replaces StreamReader,
    // whose ReadLineAsync buffered an unbounded line before
    // the 64 KiB cap could be checked, and whose internal
    // buffer made a cancelled read's partial frame
    // unrecoverable). _lineBytes survives a cancelled/timed-
    // out read, so the late frame's remainder is reassembled
    // and drained by id instead of desyncing the channel.
    // Residual: bytes the OS consumed into a pipe read that
    // is cancelled at the exact moment it completes can
    // still be lost; the next frame then fails the id check
    // below and the channel reconnects rather than
    // misattributing a response.
    private readonly byte[] _readBuffer = new byte[8192];
    private int _readPos;
    private int _readLen;
    private readonly List<byte> _lineBytes = new();
    internal const int MaxLateFramesPerRequest = 16;
    private const int MaxAbandonedResponseIds = 8;

    internal static bool LateFrameDrainExceeded(int lateFrames) =>
        lateFrames > MaxLateFramesPerRequest;
    private long _epoch;
    private long _seq;
    private readonly HashSet<string> _seenResponseIds = new();
    // Requests whose read timed out (or whose caller
    // cancelled) while the pipe stayed open: their late
    // responses are drained and discarded by the next
    // request instead of desyncing the channel.
    private readonly HashSet<string> _abandonedResponseIds = new();

    public string? SessionId { get; private set; }
    public bool IsConnected => _pipe is { IsConnected: true } && SessionId != null;

    public EngineIpcClient(string? pipeName = null)
    {
        _pipeName = pipeName
            ?? Environment.GetEnvironmentVariable("FLYLINK_PIPE_NAME")
            ?? DefaultPipeName;
    }

    public sealed record HelloReceipt(
        string SessionId, string Service, long? ServicePid,
        IReadOnlyList<int> SupportedVersions, string EngineState);

    /// <summary>Hello throttle for the background state poll:
    /// while the service is down, hello attempts are at most
    /// one per 30s. A failed attempt must NOT reset the
    /// throttle (the old poll did, so a down service got a
    /// fresh 12s pipe-open retry holding the IPC gate every
    /// 5s tick, starving user actions queued behind it).</summary>
    public static readonly TimeSpan HelloThrottle =
        TimeSpan.FromSeconds(30);

    public static bool HelloAttemptDue(DateTimeOffset lastAttempt,
        DateTimeOffset now) => now - lastAttempt >= HelloThrottle;

    /// <summary>Force a fresh hello, tearing down any existing
    /// session. Callers that merely need a session must use
    /// EnsureConnectedAsync instead: a queued ConnectAsync
    /// running after another caller already connected (and
    /// possibly brought the tunnel up) would DisconnectLocked
    /// the live pipe, and the helper stops the tunnel when
    /// its client disconnects.</summary>
    public async Task<HelloReceipt> ConnectAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct);
        try { return await ConnectLockedAsync(ct); }
        finally { _gate.Release(); }
    }

    /// <summary>Return a usable session without disturbing a
    /// live one. The connected check happens inside the gate,
    /// so a caller queued behind a user connect observes the
    /// established session and only reads status. A stale
    /// pipe (service restarted under us) fails the status
    /// probe and falls through to one fresh hello, still
    /// inside the same gate hold.</summary>
    public async Task<HelloReceipt> EnsureConnectedAsync(
        CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct);
        try
        {
            if (IsConnected)
            {
                try
                {
                    var resp = await RequestLockedAsync(
                        "engine.status", new(), ct);
                    var state = resp.GetProperty("payload")
                        .TryGetProperty("state", out var st)
                        ? st.GetString() ?? "UNKNOWN" : "UNKNOWN";
                    return new HelloReceipt(SessionId!, ServiceName,
                        null, new[] { ProtocolVersion }, state);
                }
                catch (OperationCanceledException)
                    when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch (IpcException ex)
                    when (ex.Code == "IPC_TIMEOUT")
                {
                    // The helper is busy, not dead: status
                    // shares the manager lock with start/stop/
                    // watch, so a probe can legitimately wait
                    // past its timeout. Tearing the pipe down
                    // here would make the helper stop the live
                    // tunnel (client-disconnect). Keep the
                    // session, surface the timeout, and let
                    // the next request drain the late frame.
                    throw;
                }
                catch
                {
                    // Stale session: reconnect below.
                }
            }
            return await ConnectLockedAsync(ct);
        }
        finally { _gate.Release(); }
    }

    private async Task<HelloReceipt> ConnectLockedAsync(
        CancellationToken ct)
    {
        try
        {
            DisconnectLocked();
            _epoch++;
            _seq = 0;
            _seenResponseIds.Clear();
            _abandonedResponseIds.Clear();
            _pipe = new NamedPipeClientStream(".", _pipeName,
                PipeDirection.InOut, PipeOptions.Asynchronous);
            // Bounded open retry mirrors NamedPipeTransport.kt (12s):
            // service restart / stale DACL races must not surface as a
            // permanent authorization failure.
            var deadline = DateTime.UtcNow.AddSeconds(12);
            while (true)
            {
                try
                {
                    await _pipe.ConnectAsync(500, ct);
                    break;
                }
                catch (Exception) when (DateTime.UtcNow < deadline)
                {
                    await Task.Delay(100, ct);
                }
            }

            var resp = await RequestLockedAsync("ipc.hello",
                new Dictionary<string, object?> { ["client"] = "flylink-desktop" }, ct);
            var p = resp.GetProperty("payload");
            var service = p.TryGetProperty("service", out var s) ? s.GetString() : null;
            if (service != ServiceName)
                throw new IpcException("IPC_UNAUTHORIZED",
                    $"pipe identity mismatch: expected {ServiceName}, got {service}");
            var supported = new List<int>();
            if (p.TryGetProperty("supported", out var sup) &&
                sup.ValueKind == JsonValueKind.Array)
                foreach (var v in sup.EnumerateArray())
                    if (v.TryGetInt32(out var n)) supported.Add(n);
            if (!supported.Contains(ProtocolVersion))
                throw new IpcException("IPC_VERSION_UNSUPPORTED",
                    $"service does not support protocol v{ProtocolVersion}");
            SessionId = p.TryGetProperty("sessionId", out var sid)
                ? sid.GetString() : null;
            if (SessionId == null)
                throw new IpcException("IPC_BAD_REQUEST", "hello receipt missing sessionId");
            return new HelloReceipt(SessionId, service!,
                p.TryGetProperty("pid", out var pid) && pid.TryGetInt64(out var pv) ? pv : null,
                supported,
                p.TryGetProperty("state", out var st) ? st.GetString() ?? "UNKNOWN" : "UNKNOWN");
        }
        catch
        {
            DisconnectLocked();
            throw;
        }
    }

    public async Task<JsonElement> RequestAsync(string type,
        Dictionary<string, object?>? payload = null, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct);
        try
        {
            if (!IsConnected)
                throw new InvalidOperationException("not connected: call ConnectAsync first");
            return await RequestLockedAsync(type, payload ?? new(), ct);
        }
        finally { _gate.Release(); }
    }

    public async Task<string> StatusAsync(CancellationToken ct = default)
    {
        var resp = await RequestAsync("engine.status", ct: ct);
        return resp.GetProperty("payload").TryGetProperty("state", out var st)
            ? st.GetString() ?? "UNKNOWN" : "UNKNOWN";
    }

    public async Task<(ulong Rx, ulong Tx)> TrafficAsync(CancellationToken ct = default)
    {
        var resp = await RequestAsync("engine.traffic", ct: ct);
        var p = resp.GetProperty("payload");
        return (p.TryGetProperty("rxBytes", out var rx) ? rx.GetUInt64() : 0,
                p.TryGetProperty("txBytes", out var tx) ? tx.GetUInt64() : 0);
    }

    /// <summary>Stop the tunnel. clearReconnectMarker is set
    /// only by deliberate user disconnect paths (power
    /// button, tray, logout) so a leftover update marker
    /// cannot auto-connect the user on the next launch;
    /// rollback/node-switch stops leave the marker alone.</summary>
    public async Task<string> StopEngineAsync(CancellationToken ct = default,
        bool clearReconnectMarker = false)
    {
        var resp = await RequestAsync("engine.stop",
            clearReconnectMarker
                ? new Dictionary<string, object?>
                    { ["clearReconnectMarker"] = true }
                : null, ct);
        return resp.GetProperty("payload").TryGetProperty("state", out var st)
            ? st.GetString() ?? "UNKNOWN" : "UNKNOWN";
    }

    /// <summary>Ask the service to delete its reconnect
    /// marker (the GUI cannot: the update directory is
    /// SYSTEM-owned). With an identity (version + writtenAtMs)
    /// the service deletes only that exact marker instance,
    /// so a pending-clear retry can never delete a newer
    /// cycle's marker; returns false when the marker on disk
    /// is a different instance (the retry is done, the new
    /// marker stays). Throws on failure so the caller keeps
    /// its consumed-marker record and retries; never reports
    /// cleared when the marker may still be due.</summary>
    public async Task<bool> ClearReconnectMarkerAsync(
        string? version = null, long writtenAtMs = 0,
        CancellationToken ct = default)
    {
        await EnsureConnectedAsync(ct);
        var resp = await RequestAsync(
            "helper.clearReconnectMarker",
            string.IsNullOrEmpty(version)
                ? null
                : new Dictionary<string, object?>
                {
                    ["version"] = version,
                    ["writtenAtMs"] = writtenAtMs,
                }, ct);
        return !resp.GetProperty("payload")
            .TryGetProperty("cleared", out var cleared) ||
            cleared.ValueKind != JsonValueKind.False;
    }

    /// <summary>Whether a read timeout on this request type
    /// must tear the pipe down. Only hello: no session is
    /// established yet and the peer's identity is unproven.
    /// Every other timeout keeps the pipe (the helper may
    /// merely be busy under the manager lock, and a pipe
    /// disconnect stops the live tunnel server-side); the
    /// late response is drained by the next request.</summary>
    internal static bool DisconnectOnReadTimeout(string type) =>
        type == "ipc.hello";

    /// <summary>
    /// Subscription-link start (engine.startLocal). The payload is
    /// exactly {stagedConfigRef, source:"subscription"}: the helper
    /// decodes with DisallowUnknownFields and refuses anything else
    /// (a Grant smuggled into the local channel refuses whole), so
    /// this shape is built here and nowhere else.
    /// </summary>
    public async Task<string> StartLocalAsync(string stagedConfigRef,
        CancellationToken ct = default)
    {
        var resp = await RequestAsync("engine.startLocal", new()
        {
            ["stagedConfigRef"] = stagedConfigRef,
            ["source"] = "subscription",
        }, ct);
        return resp.GetProperty("payload").TryGetProperty("state", out var st)
            ? st.GetString() ?? "UNKNOWN" : "UNKNOWN";
    }

    private async Task<JsonElement> RequestLockedAsync(string type,
        Dictionary<string, object?> payload, CancellationToken ct)
    {
        if (!Whitelist.Contains(type))
            throw new IpcException("IPC_UNKNOWN_TYPE", $"type not whitelisted: {type}");
        RejectForbiddenKeys(payload);
        _seq++;
        var id = $"e{_epoch}-{_seq}";
        var frame = new Dictionary<string, object?>
        {
            ["v"] = ProtocolVersion,
            ["id"] = id,
            ["type"] = type,
            ["ts"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
        };
        if (SessionId != null) frame["sessionId"] = SessionId;
        if (payload.Count > 0) frame["payload"] = payload;
        var line = JsonSerializer.Serialize(frame);
        if (Encoding.UTF8.GetByteCount(line) > MaxMessageBytes)
            throw new IpcException("IPC_MESSAGE_TOO_LARGE", "request exceeds 64 KiB cap");

        var timeoutMs = TimeoutsMs.GetValueOrDefault(type, 10_000);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(timeoutMs);
        try
        {
            var bytes = Encoding.UTF8.GetBytes(line + "\n");
            await _pipe!.WriteAsync(bytes, timeout.Token);
            await _pipe.FlushAsync(timeout.Token);
        }
        catch (OperationCanceledException)
        {
            // A timed-out/cancelled write may have sent a
            // partial frame: the channel is desynced, tear
            // it down (unlike a read timeout, where the
            // frame was fully sent and the late response can
            // be drained).
            DisconnectLocked();
            if (ct.IsCancellationRequested) throw;
            throw new IpcException("IPC_TIMEOUT", $"no helper receipt within {timeoutMs}ms");
        }
        JsonElement root;
        var lateFrames = 0;
        while (true)
        {
            string? raw;
            try
            {
                raw = await ReadLineBoundedAsync(timeout.Token);
            }
            catch (OperationCanceledException)
            {
                if (DisconnectOnReadTimeout(type) ||
                    _abandonedResponseIds.Count >=
                        MaxAbandonedResponseIds)
                {
                    DisconnectLocked();
                }
                else
                {
                    // Busy helper, live pipe: abandon this
                    // request id and drain its late response
                    // on the next request. Disconnecting here
                    // stopped the tunnel server-side whenever
                    // a status probe queued behind a long
                    // start/stop under the manager lock.
                    _abandonedResponseIds.Add(id);
                }
                if (ct.IsCancellationRequested) throw;
                throw new IpcException("IPC_TIMEOUT",
                    $"no helper receipt within {timeoutMs}ms");
            }
            if (raw == null)
            {
                DisconnectLocked();
                throw new IpcException("IPC_CLOSED",
                    "helper closed the pipe");
            }
            try
            {
                using var doc = JsonDocument.Parse(raw);
                root = doc.RootElement.Clone();
            }
            catch (JsonException)
            {
                // Residual partial frame after a cancelled
                // read, or a peer not speaking NDJSON: the
                // channel is desynced, reconnect cleanly
                // instead of attributing later frames.
                DisconnectLocked();
                throw new IpcException("IPC_BAD_REQUEST",
                    "unparseable frame from helper");
            }
            var frameId = root.TryGetProperty("id", out var idEl)
                ? idEl.GetString() : null;
            if (frameId != null &&
                _abandonedResponseIds.Remove(frameId))
            {
                // Late frame of a timed-out/cancelled request:
                // drain, but capped -- an unbounded drain lets
                // a flooding peer hold the IPC gate (and every
                // queued user action) forever.
                if (LateFrameDrainExceeded(++lateFrames))
                {
                    DisconnectLocked();
                    throw new IpcException("IPC_BAD_REQUEST",
                        "too many late frames from helper");
                }
                continue;
            }
            if (frameId != id)
            {
                DisconnectLocked();
                throw new IpcException("IPC_BAD_REQUEST",
                    $"response id mismatch: sent {id}, got {frameId}");
            }
            break;
        }
        if (root.GetProperty("v").GetInt32() != ProtocolVersion)
            throw new IpcException("IPC_VERSION_UNSUPPORTED", "response version mismatch");
        var respId = root.GetProperty("id").GetString();
        if (respId != id)
        {
            DisconnectLocked();
            throw new IpcException("IPC_BAD_REQUEST",
                $"response id mismatch: sent {id}, got {respId}");
        }
        // Ids are monotonic per epoch and must equal the
        // outstanding request id (checked above), so the
        // seen set is a duplicate tripwire, not correctness:
        // cap it instead of growing for the process lifetime.
        if (_seenResponseIds.Count > 1024)
            _seenResponseIds.Clear();
        if (!_seenResponseIds.Add(respId!))
            throw new IpcException("IPC_BAD_REQUEST", $"duplicate response id: {respId}");
        if (root.GetProperty("type").GetString() != $"{type}.result")
            throw new IpcException("IPC_BAD_REQUEST", "response type mismatch");
        if (SessionId != null &&
            root.TryGetProperty("sessionId", out var rs) &&
            rs.GetString() is { } rsv && rsv != SessionId)
            throw new IpcException("IPC_UNAUTHORIZED", "response session mismatch");
        if (!root.TryGetProperty("ok", out var ok) || ok.ValueKind != JsonValueKind.True)
        {
            var code = "IPC_BAD_REQUEST";
            var message = "request failed";
            if (root.TryGetProperty("error", out var err))
            {
                if (err.TryGetProperty("code", out var c)) code = c.GetString() ?? code;
                if (err.TryGetProperty("message", out var m)) message = m.GetString() ?? message;
            }
            throw new IpcException(code, message);
        }
        return root;
    }

    private static void RejectForbiddenKeys(object? value)
    {
        switch (value)
        {
            // Any dictionary shape (Dictionary<string, object?>,
            // Dictionary<string, string>, ...): a forbidden key
            // must not slip through in a differently-typed map.
            case IDictionary map:
                foreach (DictionaryEntry entry in map)
                {
                    var key = entry.Key?.ToString() ?? "";
                    if (ForbiddenKeys.Contains(key.ToLowerInvariant()))
                        throw new IpcException("IPC_BAD_REQUEST", $"forbidden payload key: {key}");
                    RejectForbiddenKeys(entry.Value);
                }
                break;
            case IEnumerable list when value is not string:
                foreach (var item in list) RejectForbiddenKeys(item);
                break;
        }
    }

    /// <summary>Read one NDJSON line, enforcing the 64 KiB
    /// frame cap while accumulating (not after an unbounded
    /// line is already in memory). Partial-line bytes are
    /// kept across a cancelled/timed-out call so the late
    /// frame can be reassembled and drained by id. Returns
    /// null only on clean EOF with nothing buffered.</summary>
    private async Task<string?> ReadLineBoundedAsync(
        CancellationToken ct)
    {
        while (true)
        {
            if (_readPos >= _readLen)
            {
                _readPos = 0;
                _readLen = await _pipe!.ReadAsync(
                    _readBuffer.AsMemory(), ct);
                if (_readLen == 0)
                    return _lineBytes.Count == 0
                        ? null : TakeLine();
            }
            var start = _readPos;
            while (_readPos < _readLen &&
                   _readBuffer[_readPos] != (byte)'\n')
                _readPos++;
            var count = _readPos - start;
            if (_lineBytes.Count + count > MaxMessageBytes)
            {
                DisconnectLocked();
                throw new IpcException("IPC_MESSAGE_TOO_LARGE",
                    "frame exceeds 64 KiB cap");
            }
            for (var i = 0; i < count; i++)
                _lineBytes.Add(_readBuffer[start + i]);
            if (_readPos < _readLen)
            {
                _readPos++; // consume the newline
                return TakeLine();
            }
        }
    }

    private string TakeLine()
    {
        var bytes = _lineBytes.ToArray();
        _lineBytes.Clear();
        var len = bytes.Length;
        if (len > 0 && bytes[len - 1] == (byte)'\r') len--;
        return Encoding.UTF8.GetString(bytes, 0, len);
    }

    private void DisconnectLocked()
    {
        try { _pipe?.Dispose(); } catch { /* best effort */ }
        _pipe = null;
        SessionId = null;
        _abandonedResponseIds.Clear();
        _readPos = 0;
        _readLen = 0;
        _lineBytes.Clear();
    }

    public void Dispose()
    {
        // Disconnect only: the shell owns one process-lifetime
        // client (MainWindow.Ipc) and reconnects it after helper
        // restarts, so the gate must survive Dispose. SemaphoreSlim
        // needs no disposal unless its wait handle was materialised,
        // which never happens here.
        DisconnectLocked();
    }
}

public sealed class IpcException(string code, string message)
    : Exception($"{code}: {message}")
{
    public string Code { get; } = code;
}
