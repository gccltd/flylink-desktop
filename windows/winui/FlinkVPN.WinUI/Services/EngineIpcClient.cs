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
        ["config.chunk"] = 10_000,
    };

    private static readonly HashSet<string> ForbiddenKeys = new()
    {
        "path", "command", "cmd", "url", "executable", "shell",
    };

    private readonly string _pipeName;
    private readonly SemaphoreSlim _gate = new(1, 1);
    private NamedPipeClientStream? _pipe;
    private StreamReader? _reader;
    private long _epoch;
    private long _seq;
    private readonly HashSet<string> _seenResponseIds = new();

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

    public async Task<HelloReceipt> ConnectAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct);
        try
        {
            DisconnectLocked();
            _epoch++;
            _seq = 0;
            _seenResponseIds.Clear();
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
            _reader = new StreamReader(_pipe, Encoding.UTF8,
                detectEncodingFromByteOrderMarks: false,
                bufferSize: 4096, leaveOpen: true);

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
        finally { _gate.Release(); }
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

    public async Task<string> StopEngineAsync(CancellationToken ct = default)
    {
        var resp = await RequestAsync("engine.stop", ct: ct);
        return resp.GetProperty("payload").TryGetProperty("state", out var st)
            ? st.GetString() ?? "UNKNOWN" : "UNKNOWN";
    }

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
        string? raw;
        try
        {
            var bytes = Encoding.UTF8.GetBytes(line + "\n");
            await _pipe!.WriteAsync(bytes, timeout.Token);
            await _pipe.FlushAsync(timeout.Token);
            raw = await _reader!.ReadLineAsync(timeout.Token);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            DisconnectLocked(); // late frame dies with the channel
            throw new IpcException("IPC_TIMEOUT", $"no helper receipt within {timeoutMs}ms");
        }
        if (raw == null)
            throw new IpcException("IPC_CLOSED", "helper closed the pipe");
        if (Encoding.UTF8.GetByteCount(raw) > MaxMessageBytes)
            throw new IpcException("IPC_MESSAGE_TOO_LARGE", "frame exceeds 64 KiB cap");

        using var doc = JsonDocument.Parse(raw);
        var root = doc.RootElement.Clone();
        if (root.GetProperty("v").GetInt32() != ProtocolVersion)
            throw new IpcException("IPC_VERSION_UNSUPPORTED", "response version mismatch");
        var respId = root.GetProperty("id").GetString();
        if (respId != id)
            throw new IpcException("IPC_BAD_REQUEST",
                $"response id mismatch: sent {id}, got {respId}");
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

    private void DisconnectLocked()
    {
        try { _reader?.Dispose(); } catch { /* best effort */ }
        try { _pipe?.Dispose(); } catch { /* best effort */ }
        _reader = null;
        _pipe = null;
        SessionId = null;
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
