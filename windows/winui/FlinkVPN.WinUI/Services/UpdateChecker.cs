using System.Diagnostics;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace FlinkVPN.WinUI.Services;

/// <summary>
/// Auto-update, C# port of the Compose shell's UpdateChecker +
/// UpdateInstaller (Yi 2026-12-23): the official-site manifest
/// (https://flinkvpn.com/version.json) is tried first and GitHub
/// Releases second (v0.2.7 -- direct api.github.com access is
/// unreliable for many users, and a swallowed failure used to
/// misreport "already the latest"); the settings capsule
/// downloads the MSI asset, verifies its
/// SHA-256 against the release digest, verifies Authenticode
/// (Valid formal certificate, or untrusted-chain status with the
/// pinned self-signed signer thumbprint), and only then starts
/// msiexec. Any verification failure deletes the download and
/// installs nothing.
/// </summary>
public static class UpdateChecker
{
    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    public static string CurrentVersion =>
        typeof(UpdateChecker).Assembly.GetName().Version?.ToString(3) ?? "0.0.0";

    /// <summary>Public certificate fingerprint pinned for the
    /// fingerprint-whitelist release (not a secret).</summary>
    private static readonly string[] TrustedSignerThumbprints =
        { "DD8FF7A83D71D59C9BB393DF0596D550AF157BFB" };

    // Dual clients: system-proxy leg capped short, direct leg
    // as fallback. A dead system proxy used to intercept every
    // update check/download (single default client, no direct
    // path), so updates silently never arrived for those users.
    private static readonly HttpClient HttpProxy = new(
        new SocketsHttpHandler
        {
            ConnectTimeout = TimeSpan.FromSeconds(3),
        })
    {
        Timeout = TimeSpan.FromMinutes(30),
    };
    private static readonly HttpClient HttpDirect = new(
        new SocketsHttpHandler
        {
            ConnectTimeout = TimeSpan.FromSeconds(15),
            UseProxy = false,
        })
    {
        Timeout = TimeSpan.FromMinutes(30),
    };

    public sealed record UpdateAsset(string Version, string Name, string Url,
        string? Sha256, long SizeBytes, string? Notes = null);

    /// <summary>Three-state check result: a failed check is its
    /// own state with a plain-language reason, never collapsed
    /// into "already the latest" (the v0.2.5 misreport).</summary>
    public enum UpdateCheckState { Available, UpToDate, Failed }

    public sealed record UpdateCheckResult(UpdateCheckState State,
        UpdateAsset? Asset = null, string? Error = null)
    {
        public static UpdateCheckResult Available(UpdateAsset asset) =>
            new(UpdateCheckState.Available, asset);
        public static readonly UpdateCheckResult UpToDate =
            new(UpdateCheckState.UpToDate);
        public static UpdateCheckResult Failed(string error) =>
            new(UpdateCheckState.Failed, Error: error);
    }

    private const string WebsiteManifestUrl =
        "https://flinkvpn.com/version.json";
    private const string GitHubLatestUrl =
        "https://api.github.com/repos/gccltd/flylink-desktop/releases/latest";
    private static readonly TimeSpan MetadataTimeout =
        TimeSpan.FromSeconds(10);

    // Check throttle: entering Settings used to fire a fresh
    // check (and a failure toast) every time. Non-forced checks
    // reuse the last result for 10 minutes and coalesce onto
    // one flight; only an explicit user click forces.
    private static readonly SingleFlight CheckFlight = new();
    private static UpdateCheckResult? _lastCheck;
    private static DateTimeOffset _lastCheckAt;
    internal static readonly TimeSpan CheckCacheWindow =
        TimeSpan.FromMinutes(10);
    // A failed check is cached only briefly: caching it for
    // the full window left Settings showing 检查失败 for
    // 10 minutes after a transient outage, recoverable only
    // by a manual click.
    internal static readonly TimeSpan CheckFailureCacheWindow =
        TimeSpan.FromMinutes(1);

    internal static bool CheckCacheFresh(
        DateTimeOffset lastAt, DateTimeOffset now,
        bool failed = false) =>
        lastAt != default && now - lastAt <
            (failed ? CheckFailureCacheWindow : CheckCacheWindow);

    /// <summary>Check for an update: official-site manifest
    /// first, GitHub API second; each source tries the proxy
    /// leg (3s cap) then direct, so a dead system proxy cannot
    /// intercept the check. The first source that answers
    /// decides. Both failing is Failed with both reasons, so
    /// the UI can say 检查失败，点击重试.</summary>
    public static async Task<UpdateCheckResult> CheckAsync(
        CancellationToken ct = default, bool force = false)
    {
        if (!force && _lastCheck != null &&
            CheckCacheFresh(_lastCheckAt, DateTimeOffset.Now,
                _lastCheck.State == UpdateCheckState.Failed))
            return _lastCheck;
        await CheckFlight.Run(async () =>
        {
            if (!force && _lastCheck != null &&
                CheckCacheFresh(_lastCheckAt, DateTimeOffset.Now,
                    _lastCheck.State == UpdateCheckState.Failed))
                return;
            _lastCheck = await CheckCoreAsync(
                CancellationToken.None);
            _lastCheckAt = DateTimeOffset.Now;
        }).WaitAsync(ct);
        return _lastCheck!;
    }

    private static async Task<UpdateCheckResult> CheckCoreAsync(
        CancellationToken ct)
    {
        string websiteError;
        try
        {
            return await FetchMetadataAsync(WebsiteManifestUrl,
                json => ParseWebsiteManifest(json, CurrentVersion),
                ct);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            websiteError = Reason(ex);
        }
        try
        {
            return await FetchMetadataAsync(GitHubLatestUrl,
                json => ParseGitHubRelease(json, CurrentVersion),
                ct);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            DiagLog.Write("update.check", "FAILED");
            return UpdateCheckResult.Failed(
                Tr($"官网：{websiteError}；GitHub：{Reason(ex)}",
                    $"Website: {websiteError}; GitHub: {Reason(ex)}"));
        }
    }

    private static string Reason(Exception ex) => ex switch
    {
        HttpRequestException http when http.StatusCode != null =>
            Tr($"服务器返回 {(int)http.StatusCode.Value}",
                $"Server returned {(int)http.StatusCode.Value}"),
        InvalidOperationException invalid => invalid.Message,
        _ => NetPolicy.Describe(
            NetPolicy.Classify(ex, viaProxy: false)),
    };

    private static async Task<UpdateCheckResult> FetchMetadataAsync(
        string url, Func<string, UpdateCheckResult> parse,
        CancellationToken ct)
    {
        // Proxy leg capped at 3s, direct leg gets the full
        // metadata budget. GET is idempotent: any proxy failure
        // falls back -- including a 200 with garbage content
        // (captive portal / broken proxy), which only the parse
        // can detect, so the parse runs inside the leg attempt.
        try
        {
            return parse(await FetchMetadataLegAsync(
                HttpProxy, url, TimeSpan.FromSeconds(3), ct));
        }
        catch (OperationCanceledException)
            when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            return parse(await FetchMetadataLegAsync(
                HttpDirect, url, MetadataTimeout, ct));
        }
    }

    private static async Task<string> FetchMetadataLegAsync(
        HttpClient client, string url, TimeSpan budget,
        CancellationToken ct)
    {
        using var timeout = CancellationTokenSource
            .CreateLinkedTokenSource(ct);
        timeout.CancelAfter(budget);
        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        req.Headers.UserAgent.ParseAdd("FlinkVPN-WinUI");
        try
        {
            using var resp = await client.SendAsync(req, timeout.Token);
            if (!resp.IsSuccessStatusCode)
                throw new HttpRequestException(
                    $"HTTP {(int)resp.StatusCode}", null, resp.StatusCode);
            return await resp.Content.ReadAsStringAsync(timeout.Token);
        }
        catch (OperationCanceledException)
            when (!ct.IsCancellationRequested)
        {
            throw new TimeoutException();
        }
    }

    /// <summary>Parse the official-site manifest (schemaVersion
    /// 1). Throws InvalidOperationException with a plain reason
    /// on any schema/asset problem so the caller falls back to
    /// GitHub; a newer version without a usable Windows asset
    /// is a failure, not "up to date". The manifest sha256 feeds
    /// the same verification chain as the GitHub digest.</summary>
    internal static UpdateCheckResult ParseWebsiteManifest(string json,
        string currentVersion)
    {
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        if (!root.TryGetProperty("schemaVersion", out var schema) ||
            schema.ValueKind != JsonValueKind.Number ||
            !schema.TryGetInt32(out var schemaVersion) ||
            schemaVersion != 1 ||
            !root.TryGetProperty("product", out var product) ||
            Str(product) != "flinkvpn-desktop")
            throw new InvalidOperationException(Tr("版本信息格式不对", "Invalid version information format"));
        var latest = root.TryGetProperty("version", out var v)
            ? Str(v)?.TrimStart('v') : null;
        if (!IsNewer(latest, currentVersion, out var isNewer))
            throw new InvalidOperationException(Tr("版本号无法解析", "Version number could not be parsed"));
        if (!isNewer) return UpdateCheckResult.UpToDate;
        if (!root.TryGetProperty("assets", out var assets) ||
            !assets.TryGetProperty("windows", out var win))
            throw new InvalidOperationException(Tr("缺少 Windows 安装包信息", "Missing Windows installer information"));
        var name = Path.GetFileName(
            win.TryGetProperty("name", out var n) ? Str(n) ?? "" : "");
        var url = win.TryGetProperty("url", out var u)
            ? Str(u) ?? "" : "";
        var sha = win.TryGetProperty("sha256", out var d)
            ? Str(d) : null;
        var size = win.TryGetProperty("size", out var sz) &&
                   sz.TryGetInt64(out var sizeValue) ? sizeValue : 0;
        if (!name.EndsWith(".msi", StringComparison.OrdinalIgnoreCase) ||
            !Uri.TryCreate(url, UriKind.Absolute, out var uri) ||
            uri.Scheme != Uri.UriSchemeHttps ||
            !IsSha256(sha))
            throw new InvalidOperationException(Tr("Windows 安装包信息不完整", "Incomplete Windows installer information"));
        string? notes = null;
        if (root.TryGetProperty("notes", out var notesEl))
        {
            var zhNotes = notesEl.TryGetProperty("zh", out var zh)
                ? Str(zh) : null;
            var enNotes = notesEl.TryGetProperty("en", out var en)
                ? Str(en) : null;
            notes = SettingsStore.IsEnglish
                ? enNotes ?? zhNotes : zhNotes ?? enNotes;
        }
        return UpdateCheckResult.Available(
            new UpdateAsset(latest!, name, url, sha, size, notes));
    }

    /// <summary>Parse a GitHub latest-release response (the
    /// fallback source). Same contract as the website parser.</summary>
    internal static UpdateCheckResult ParseGitHubRelease(string json,
        string currentVersion)
    {
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        var latest = root.TryGetProperty("tag_name", out var tag)
            ? Str(tag)?.TrimStart('v') : null;
        if (!IsNewer(latest, currentVersion, out var isNewer))
            throw new InvalidOperationException(Tr("版本号无法解析", "Version number could not be parsed"));
        if (!isNewer) return UpdateCheckResult.UpToDate;
        if (root.TryGetProperty("assets", out var assets))
        {
            foreach (var asset in assets.EnumerateArray())
            {
                var name = Path.GetFileName(
                    asset.TryGetProperty("name", out var n)
                        ? Str(n) ?? "" : "");
                if (!name.EndsWith(".msi",
                        StringComparison.OrdinalIgnoreCase))
                    continue;
                var url = asset.TryGetProperty("browser_download_url",
                        out var u) ? Str(u) ?? "" : "";
                var digest = asset.TryGetProperty("digest", out var d)
                    ? Str(d)?.Replace("sha256:", "") : null;
                var size = asset.TryGetProperty("size", out var sz) &&
                           sz.TryGetInt64(out var sizeValue)
                    ? sizeValue : 0;
                if (url.Length == 0 || !IsSha256(digest))
                    throw new InvalidOperationException(
                        Tr("Windows 安装包信息不完整", "Incomplete Windows installer information"));
                var notes = root.TryGetProperty("body", out var b)
                    ? Str(b) : null;
                return UpdateCheckResult.Available(
                    new UpdateAsset(latest!, name, url, digest, size,
                        notes));
            }
        }
        throw new InvalidOperationException(Tr("缺少 Windows 安装包信息", "Missing Windows installer information"));
    }

    private static string? Str(JsonElement element) =>
        element.ValueKind == JsonValueKind.String
            ? element.GetString() : null;

    /// <summary>Semver compare: only a strictly newer release is
    /// an update. False return = unparsable version.</summary>
    private static bool IsNewer(string? latest, string currentVersion,
        out bool isNewer)
    {
        isNewer = false;
        if (latest == null ||
            !Version.TryParse(latest, out var latestV) ||
            !Version.TryParse(currentVersion, out var currentV))
            return false;
        isNewer = latestV > currentV;
        return true;
    }

    private static bool IsSha256(string? value) =>
        value is { Length: 64 } &&
        value.All(c => char.IsAsciiHexDigit(c));

    /// <summary>Offline parser checks (FLINK_SELFTEST): website
    /// manifest and GitHub fixtures across the three states.</summary>
    public static bool SelfTest()
    {
        var sha = new string('a', 64);
        var manifest = $$"""
            {"schemaVersion":1,"product":"flinkvpn-desktop",
             "version":"0.2.7","tag":"v0.2.7",
             "notes":{"zh":"更新说明","en":"notes"},
             "assets":{"windows":{"name":"FlinkVPN-0.2.7.msi",
               "url":"https://flinkvpn.com/dl/FlinkVPN-0.2.7.msi",
               "sha256":"{{sha}}","size":123}
              }
             }
            """;
        var available = ParseWebsiteManifest(manifest, "0.2.6");
        var upToDate = ParseWebsiteManifest(manifest, "0.2.7");
        var github = $$"""
            {"tag_name":"v0.2.7","body":"notes","assets":[
             {"name":"FlinkVPN-0.2.7.msi",
              "browser_download_url":"https://github.com/x/FlinkVPN-0.2.7.msi",
              "digest":"sha256:{{sha}}","size":123}]}
            """;
        var ghAvailable = ParseGitHubRelease(github, "0.2.6");
        bool Throws(Func<UpdateCheckResult> parse)
        {
            try { parse(); return false; }
            catch (InvalidOperationException) { return true; }
        }
        return available.State == UpdateCheckState.Available
            && available.Asset?.Version == "0.2.7"
            && available.Asset?.Sha256 == sha
            && available.Asset?.Notes == Tr("更新说明", "notes")
            && upToDate.State == UpdateCheckState.UpToDate
            && ghAvailable.State == UpdateCheckState.Available
            && ghAvailable.Asset?.Sha256 == sha
            // Wrong product / missing digest / http asset URL are
            // source failures (fallback), never "up to date".
            && Throws(() => ParseWebsiteManifest(
                manifest.Replace("flinkvpn-desktop", "other"), "0.2.6"))
            && Throws(() => ParseWebsiteManifest(
                manifest.Replace(sha, "xyz"), "0.2.6"))
            && Throws(() => ParseWebsiteManifest(
                manifest.Replace("https://", "http://"), "0.2.6"))
            && Throws(() => ParseGitHubRelease(
                "{\"tag_name\":\"v0.2.7\",\"assets\":[]}", "0.2.6"))
            && ReconnectMarkerSelfTest()
            && CheckCacheFresh(
                DateTimeOffset.Now.AddMinutes(-5), DateTimeOffset.Now)
            && !CheckCacheFresh(
                DateTimeOffset.Now.AddMinutes(-11), DateTimeOffset.Now)
            && CheckCacheFresh(
                DateTimeOffset.Now.AddSeconds(-30),
                DateTimeOffset.Now, failed: true)
            && !CheckCacheFresh(
                DateTimeOffset.Now.AddMinutes(-5),
                DateTimeOffset.Now, failed: true)
            && !CheckCacheFresh(default, DateTimeOffset.Now);
    }

    // ---------- update reconnect marker ----------
    // Written before an install that will drop a live tunnel
    // (service silent path writes the ProgramData copy; the
    // GUI /passive fallback writes the per-user copy because
    // ProgramData may not be GUI-writable). Format: line 1 =
    // target version, line 2 = unix ms written. The relaunched
    // GUI reconnects only while the marker is fresh and its
    // version is not already behind the running build, and
    // deletes it only after the tunnel is back (or it goes
    // stale): deleting before the attempt lost the state on
    // any connect failure, and an undated marker could
    // misconnect on an unrelated launch weeks later.
    public static readonly TimeSpan ReconnectMarkerMaxAge =
        TimeSpan.FromMinutes(60);

    public static string ServiceReconnectMarkerPath => Path.Combine(
        Environment.GetFolderPath(
            Environment.SpecialFolder.CommonApplicationData),
        "FlyLinkEngine", "update", "update-reconnect");

    public static string UserReconnectMarkerPath => Path.Combine(
        Environment.GetFolderPath(
            Environment.SpecialFolder.ApplicationData),
        "FlyLink", "update-reconnect");

    public sealed record ReconnectMarker(
        string Version, DateTimeOffset WrittenAt);

    public enum ReconnectDecision { None, Due, Stale }

    internal static ReconnectDecision EvaluateReconnectMarker(
        string? content, DateTimeOffset fileWrittenAt,
        DateTimeOffset now, string currentVersion,
        out ReconnectMarker? marker)
    {
        marker = null;
        if (string.IsNullOrWhiteSpace(content))
            return ReconnectDecision.None;
        var lines = content.Split('\n',
            StringSplitOptions.TrimEntries |
            StringSplitOptions.RemoveEmptyEntries);
        if (lines.Length == 0) return ReconnectDecision.None;
        var version = lines[0].TrimStart('v', 'V');
        var writtenAt = fileWrittenAt;
        if (lines.Length > 1 &&
            long.TryParse(lines[1], out var unixMs))
            writtenAt = DateTimeOffset.FromUnixTimeMilliseconds(
                unixMs);
        marker = new ReconnectMarker(version, writtenAt);
        if (!Version.TryParse(version, out var target) ||
            !Version.TryParse(currentVersion, out var current))
            return ReconnectDecision.Stale;
        // Already running something newer than the marker's
        // target: a leftover from a superseded update cycle.
        if (target < current) return ReconnectDecision.Stale;
        var age = now - writtenAt;
        if (age < TimeSpan.FromMinutes(-5) ||
            age > ReconnectMarkerMaxAge)
            return ReconnectDecision.Stale;
        return ReconnectDecision.Due;
    }

    /// <summary>Identity of one marker instance for the
    /// consumed record: version + written-at. A later update
    /// cycle writes a different timestamp, so consuming one
    /// marker never suppresses the next cycle's.</summary>
    internal static string MarkerKey(ReconnectMarker marker) =>
        marker.Version + "|" +
        marker.WrittenAt.ToUnixTimeMilliseconds();

    internal static bool IsConsumed(ReconnectMarker marker,
        string consumedKey) =>
        consumedKey.Length > 0 && MarkerKey(marker) == consumedKey;

    internal static bool IsConsumed(ReconnectMarker marker,
        IEnumerable<string> consumedKeys) =>
        consumedKeys.Contains(MarkerKey(marker));

    /// <summary>Merge consumed-marker records from every
    /// store (settings list, legacy single field, fallback
    /// file, in-memory), de-duplicated, newest last, capped.
    /// Both marker copies must be consumable at once: their
    /// timestamps differ, and consuming only the freshest
    /// left the older copy due when its clear failed.</summary>
    internal static List<string> MergeConsumedKeys(
        params IEnumerable<string>[] sources)
    {
        var merged = new List<string>();
        foreach (var source in sources)
            foreach (var key in source)
                if (!string.IsNullOrEmpty(key) &&
                    !merged.Contains(key))
                    merged.Add(key);
        return merged.TakeLast(16).ToList();
    }

    // In-memory consumed set: holds for this run even if
    // every persistent store fails, so a deliberate
    // disconnect can never misconnect within the session.
    private static readonly HashSet<string> _consumedInMemory = new();

    private static string ConsumedMarkerFilePath => Path.Combine(
        Environment.GetFolderPath(
            Environment.SpecialFolder.ApplicationData),
        "FlyLink", "update-reconnect-consumed");

    private static List<string> ReadConsumedFileKeys()
    {
        try
        {
            return File.Exists(ConsumedMarkerFilePath)
                ? File.ReadAllLines(ConsumedMarkerFilePath).ToList()
                : new List<string>();
        }
        catch { return new List<string>(); }
    }

    internal static List<string> ConsumedKeys() =>
        MergeConsumedKeys(
            SettingsStore.Current.ConsumedReconnectMarkers,
            new[] { SettingsStore.Current.ConsumedReconnectMarker },
            ReadConsumedFileKeys(),
            _consumedInMemory);

    /// <summary>Persist consumed keys to settings AND a
    /// dedicated fallback file (both atomic writes). Returns
    /// whether at least one store landed; the in-memory set
    /// is updated regardless. The old flow ignored
    /// SettingsStore.Save()'s result, so a failed/torn save
    /// silently resurrected a due marker.</summary>
    private static bool PersistConsumedKeys(
        IEnumerable<string> keys)
    {
        var existing = ConsumedKeys();
        var merged = MergeConsumedKeys(existing, keys);
        var persistent = MergeConsumedKeys(
            SettingsStore.Current.ConsumedReconnectMarkers,
            new[] { SettingsStore.Current.ConsumedReconnectMarker },
            ReadConsumedFileKeys());
        if (merged.SequenceEqual(persistent))
            return true; // already on disk; poll retry no-op
        foreach (var key in merged) _consumedInMemory.Add(key);
        SettingsStore.Current.ConsumedReconnectMarkers = merged;
        if (merged.Count > 0)
            SettingsStore.Current.ConsumedReconnectMarker =
                merged[^1];
        var settingsOk = SettingsStore.Save();
        var fileOk = SettingsStore.AtomicWriteAllText(
            ConsumedMarkerFilePath,
            string.Join("\n", merged) + "\n");
        return settingsOk || fileOk;
    }

    private sealed record MarkerFile(string Path,
        ReconnectMarker? Marker, ReconnectDecision Decision);

    // Serializes every GUI-side marker mutation against the
    // two flows that must not interleave: deliberate
    // disconnect (consume+clear, stop, clear again) and the
    // passive install start (sample state, write/clear the
    // per-user marker, spawn msiexec). Without it a passive
    // flow that sampled CONNECTED could write its marker
    // after a deliberate disconnect had already cleared and
    // stopped, leaving a due marker that auto-connects a
    // user who just chose to disconnect. The silent path's
    // service marker is serialized server-side instead
    // (engine manager lock: StopForUpdate vs StopDeliberate).
    private static readonly SemaphoreSlim _markerGate = new(1, 1);

    /// <summary>Delete a marker file only if it is still the
    /// exact instance the snapshot saw (version + written-at
    /// re-read immediately before the delete). The old
    /// unconditional File.Delete could remove a newer update
    /// cycle's per-user marker that landed after the
    /// snapshot, silently losing that cycle's reconnect.
    /// Returns whether the file is gone or was replaced by a
    /// different instance (either way this instance needs no
    /// further clearing).</summary>
    private static bool DeleteMarkerFileIfIdentity(
        string path, ReconnectMarker? snapshot)
    {
        if (snapshot == null) return false;
        try
        {
            if (!File.Exists(path)) return true;
            EvaluateReconnectMarker(
                File.ReadAllText(path),
                File.GetLastWriteTimeUtc(path),
                DateTimeOffset.UtcNow, CurrentVersion,
                out var current);
            if (current == null ||
                MarkerKey(current) != MarkerKey(snapshot))
                return true; // replaced: not ours to delete
            File.Delete(path);
            return true;
        }
        catch { return false; }
    }

    internal static bool MarkerIdentityMatches(
        string? snapshotKey, string? currentKey) =>
        snapshotKey != null && snapshotKey == currentKey;

    private static List<MarkerFile> ReadMarkerFiles()
    {
        var files = new List<MarkerFile>();
        foreach (var path in new[]
                 {
                     ServiceReconnectMarkerPath,
                     UserReconnectMarkerPath,
                 })
        {
            try
            {
                if (!File.Exists(path)) continue;
                var decision = EvaluateReconnectMarker(
                    File.ReadAllText(path),
                    File.GetLastWriteTimeUtc(path),
                    DateTimeOffset.UtcNow, CurrentVersion,
                    out var marker);
                files.Add(new MarkerFile(path, marker, decision));
            }
            catch { /* unreadable marker never blocks launch */ }
        }
        return files;
    }

    /// <summary>Freshest due marker across both locations.
    /// Stale markers are deleted where deletable (the user
    /// copy; the service copy may refuse -- a stale marker is
    /// never due again regardless). A due marker already
    /// consumed (tunnel restored / deliberately dropped, IPC
    /// clear failed) is suppressed here: that record is what
    /// stops an undeletable service marker from
    /// auto-connecting the user within its 60-minute window
    /// after they disconnect and reopen the GUI.</summary>
    public static ReconnectMarker? ReadDueReconnectMarker()
    {
        ReconnectMarker? due = null;
        foreach (var file in ReadMarkerFiles())
        {
            if (file.Decision == ReconnectDecision.Stale)
            {
                // Identity-checked: a fresh marker written
                // after this snapshot (new update cycle) is
                // not the stale one and must survive.
                DeleteMarkerFileIfIdentity(file.Path, file.Marker);
            }
            else if (file.Decision == ReconnectDecision.Due &&
                     file.Marker != null &&
                     !IsConsumed(file.Marker, ConsumedKeys()) &&
                     (due == null ||
                      file.Marker.WrittenAt > due.WrittenAt))
                due = file.Marker;
        }
        return due;
    }

    // Service-marker identities whose IPC clear failed.
    // Persisted in settings (survives GUI restart) and
    // retried by the state poll, always identity-checked so
    // a retry can never delete a newer cycle's marker. The
    // consumed record already prevents any misconnect in
    // the meantime, so this is cleanup, not correctness.
    private static readonly HashSet<string> _pendingInMemory = new();

    private static List<string> PendingClearKeys() =>
        MergeConsumedKeys(
            SettingsStore.Current.PendingReconnectMarkerClears,
            _pendingInMemory);

    private static void PersistPendingClearKeys(
        IEnumerable<string> keys)
    {
        var merged = MergeConsumedKeys(keys);
        if (merged.SequenceEqual(SettingsStore.Current
                .PendingReconnectMarkerClears) &&
            merged.All(k => _pendingInMemory.Contains(k)))
            return; // already persisted
        _pendingInMemory.Clear();
        foreach (var key in merged) _pendingInMemory.Add(key);
        SettingsStore.Current.PendingReconnectMarkerClears = merged;
        SettingsStore.Save();
    }

    internal enum PendingClearAction { Drop, Retry }

    /// <summary>Pending-clear decision: retry only while the
    /// service marker on disk is still the exact instance
    /// that failed to clear. Absent or replaced by a newer
    /// cycle: drop the pending record and leave the new
    /// marker alone.</summary>
    internal static PendingClearAction DecidePendingClear(
        string pendingKey, string? currentServiceKey) =>
        currentServiceKey == pendingKey
            ? PendingClearAction.Retry
            : PendingClearAction.Drop;

    private static (string Version, long WrittenAtMs)
        ParseMarkerKey(string key)
    {
        var parts = key.Split('|');
        return parts.Length == 2 &&
               long.TryParse(parts[1], out var ms)
            ? (parts[0], ms) : ("", 0);
    }

    /// <summary>Consume + clear every reconnect marker.
    /// Order matters: consumed records for BOTH copies are
    /// persisted first (they alone prevent misconnect), then
    /// the user copy is deleted, then the service is asked
    /// over IPC to delete its copy by identity. Returns
    /// whether the consumed service marker is confirmed
    /// gone; false leaves a persisted pending retry for the
    /// state poll instead of silently swallowing the failure
    /// (the old catch{}-delete of a SYSTEM-owned file left
    /// the marker due for 60 minutes).</summary>
    public static async Task<bool> ClearReconnectMarkersAsync(
        CancellationToken ct = default)
    {
        await _markerGate.WaitAsync(ct);
        try { return await ClearReconnectMarkersInternalAsync(ct); }
        finally { _markerGate.Release(); }
    }

    // Caller must hold _markerGate.
    private static async Task<bool>
        ClearReconnectMarkersInternalAsync(
            CancellationToken ct = default)
    {
        var files = ReadMarkerFiles();
        var dueKeys = files
            .Where(f => f.Decision == ReconnectDecision.Due &&
                        f.Marker != null)
            .Select(f => MarkerKey(f.Marker!))
            .ToList();
        var persisted = dueKeys.Count == 0 ||
            PersistConsumedKeys(dueKeys);
        // Identity-checked delete of the per-user copy: only
        // the instance this snapshot consumed may be removed.
        // No snapshot instance (absent/unreadable then) means
        // a copy that appeared since belongs to a newer cycle
        // and stays; the deliberate-disconnect flow re-clears
        // after its stop and consumes whatever is due then.
        var userFile = files.FirstOrDefault(f =>
            f.Path == UserReconnectMarkerPath);
        if (userFile?.Marker != null)
            DeleteMarkerFileIfIdentity(
                UserReconnectMarkerPath, userFile.Marker);
        var serviceFile = files.FirstOrDefault(f =>
            f.Path == ServiceReconnectMarkerPath &&
            f.Marker != null);
        if (serviceFile?.Marker == null)
        {
            if (!persisted)
                // Queue a persist retry via the pending list;
                // the poll re-persists consumed keys first.
                PersistPendingClearKeys(
                    PendingClearKeys().Concat(dueKeys));
            return persisted;
        }
        var serviceKey = MarkerKey(serviceFile.Marker);
        if (!MainWindow.Ipc.IsConnected)
        {
            // Helper unreachable: do not block the caller on a
            // 12s pipe-open retry. The consumed record already
            // prevents misconnect; the poll retries the clear.
            PersistPendingClearKeys(
                PendingClearKeys().Append(serviceKey));
            return false;
        }
        try
        {
            // Identity clear: deletes only this instance; a
            // newer cycle's marker (cleared=false) stays and
            // this pending record is done either way.
            await MainWindow.Ipc.ClearReconnectMarkerAsync(
                serviceFile.Marker.Version,
                serviceFile.Marker.WrittenAt
                    .ToUnixTimeMilliseconds(), ct);
            PersistPendingClearKeys(PendingClearKeys()
                .Where(k => k != serviceKey)
                .Concat(persisted
                    ? Enumerable.Empty<string>() : dueKeys));
            return persisted;
        }
        catch
        {
            PersistPendingClearKeys(
                PendingClearKeys().Append(serviceKey));
            return false;
        }
    }

    /// <summary>Retry failed service-marker clears. Called
    /// from the state poll when IPC is connected; cheap
    /// no-op otherwise. Each pending identity is re-checked
    /// against the marker currently on disk and cleared by
    /// identity over IPC, so a newer cycle's marker is
    /// never deleted by an old retry.</summary>
    public static async Task RetryPendingMarkerClearAsync(
        CancellationToken ct = default)
    {
        // Never queue behind a deliberate disconnect / passive
        // install holding the marker gate: this retry is
        // identity-checked cleanup, safe to skip a poll tick.
        if (!await _markerGate.WaitAsync(0, ct)) return;
        try { await RetryPendingMarkerClearInternalAsync(ct); }
        finally { _markerGate.Release(); }
    }

    // Caller must hold _markerGate.
    private static async Task RetryPendingMarkerClearInternalAsync(
        CancellationToken ct = default)
    {
        var pending = PendingClearKeys();
        if (pending.Count == 0) return;
        // Re-persist consumed records first: if the original
        // persist failed, this is the second chance before
        // any clear attempt.
        var persisted = PersistConsumedKeys(pending);
        var serviceFile = ReadMarkerFiles().FirstOrDefault(f =>
            f.Path == ServiceReconnectMarkerPath &&
            f.Marker != null);
        var currentKey = serviceFile?.Marker != null
            ? MarkerKey(serviceFile.Marker) : null;
        var remaining = new List<string>();
        foreach (var key in pending)
        {
            if (DecidePendingClear(key, currentKey) ==
                PendingClearAction.Drop)
                continue;
            var (version, writtenAtMs) = ParseMarkerKey(key);
            try
            {
                await MainWindow.Ipc.ClearReconnectMarkerAsync(
                    version, writtenAtMs, ct);
                // Cleared, or replaced by a newer marker:
                // either way this pending record is done.
            }
            catch
            {
                remaining.Add(key);
            }
        }
        if (!persisted)
            remaining = remaining.Union(pending).ToList();
        PersistPendingClearKeys(remaining);
    }

    /// <summary>Deliberate user disconnect (power button,
    /// tray, logout), serialized against the passive install
    /// start by the marker gate, in three steps:
    /// 1. consume+clear every marker that exists now
    ///    (consumed records persisted first, per-user copy
    ///    identity-deleted, service copy identity-cleared,
    ///    pending retry on failure);
    /// 2. engine.stop WITH the clear flag: server-side the
    ///    stop and the service-marker clear are one atomic
    ///    step under the engine manager lock, the same lock
    ///    the silent update holds while it samples state and
    ///    writes its marker -- so either the update already
    ///    wrote its marker and this stop clears it, or this
    ///    stop lands first and the update then samples
    ///    disconnected and writes no marker;
    /// 3. consume+clear again, snapshotting after the stop,
    ///    so any marker the update wrote before the stop won
    ///    the lock is consumed here even if the server-side
    ///    clear failed (pending retry then covers deletion).
    /// The previous order (clear, then stop without the flag,
    /// server clear after the lock) raced exactly that
    /// update: clear snapshotted before the marker existed,
    /// the queued stop no-opped on the already-down tunnel,
    /// and the fresh marker auto-connected a user who had
    /// just deliberately disconnected. Rollback and
    /// node-switch stops do NOT come through here, so a
    /// pending post-update reconnect survives those.</summary>
    public static async Task<string> DeliberateDisconnectAsync(
        CancellationToken ct = default)
    {
        await _markerGate.WaitAsync(ct);
        try
        {
            try { await MainWindow.Ipc.EnsureConnectedAsync(ct); }
            catch { /* clear still records consumed+pending */ }
            await ClearReconnectMarkersInternalAsync(ct);
            string state;
            try
            {
                state = await MainWindow.Ipc.StopEngineAsync(
                    ct, clearReconnectMarker: true);
            }
            catch
            {
                // Stop timed out / pipe dropped: the queued
                // server-side stop still clears the service
                // marker under the manager lock when it runs,
                // and the post-clear below consumes whatever
                // is due now. Residual: if that queued clear
                // itself fails, its response is a late frame
                // nobody reads and no pending record names the
                // marker; the consumed record from the
                // post-clear is the backstop whenever the
                // marker already existed at snapshot time.
                try
                {
                    await ClearReconnectMarkersInternalAsync(ct);
                }
                catch { /* original stop error wins */ }
                throw;
            }
            await ClearReconnectMarkersInternalAsync(ct);
            return state;
        }
        finally { _markerGate.Release(); }
    }

    /// <summary>Apply failed-version suppression from the
    /// reconnect marker, synchronously at launch before the
    /// auto-check can offer anything: marker target still
    /// ahead of the running build means the install did not
    /// land, so auto-offer of that version is suppressed
    /// (dialog and card; manual check remains). Target
    /// reached clears a previous failure record. The old
    /// flow wrote this late in RestoreSessionAsync, after
    /// account sync, while AutoCheckUpdateAsync was already
    /// racing it from launch.</summary>
    /// <summary>Failed-version value implied by a marker:
    /// target still ahead of the running build means the
    /// install did not land (suppress auto-offer); target
    /// reached clears a previous failure record for it;
    /// anything else leaves the record unchanged.</summary>
    internal static string SuppressionFor(string? markerVersion,
        string currentVersion, string currentFailed)
    {
        if (markerVersion == null ||
            !Version.TryParse(markerVersion, out var target) ||
            !Version.TryParse(currentVersion, out var current))
            return currentFailed;
        if (target > current) return markerVersion;
        if (target == current && currentFailed == markerVersion)
            return "";
        return currentFailed;
    }

    public static void ApplyUpdateOutcomeSuppression()
    {
        // Any marker copy counts, due or stale, consumed or
        // not: the old flow only looked at a due marker, so
        // reopening after the 60-minute window (marker stale)
        // lost the failure record and auto-offered the
        // broken version again.
        var marker = ReadMarkerFiles()
            .Where(f => f.Marker != null)
            .OrderByDescending(f => f.Marker!.WrittenAt)
            .FirstOrDefault()?.Marker;
        var next = SuppressionFor(marker?.Version,
            CurrentVersion,
            SettingsStore.Current.FailedUpdateVersion);
        if (next != SettingsStore.Current.FailedUpdateVersion)
        {
            SettingsStore.Current.FailedUpdateVersion = next;
            if (!SettingsStore.Save()) SettingsStore.Save();
        }
    }

    /// <summary>Auto-offer gate, checked before any card or
    /// dialog: a failed version is never auto-offered again;
    /// a dismissed (稍后) version keeps its card reminder but
    /// no dialog. Manual offers bypass both.</summary>
    internal static bool AutoOfferSuppressed(string version,
        string failedVersion) =>
        failedVersion.Length > 0 && version == failedVersion;

    internal static string ReconnectMarkerContent(
        string version, DateTimeOffset now) =>
        version + "\n" +
        now.ToUnixTimeMilliseconds().ToString() + "\n";

    /// <summary>Write the per-user reconnect marker
    /// atomically with retries; returns success. The old
    /// silent catch{} lost auto-reconnect without a trace.
    /// Failure is safe-direction (no marker, no misconnect;
    /// the relaunched GUI is in front of the user to
    /// reconnect manually), so callers proceed with the
    /// install either way but must not claim the marker
    /// exists.</summary>
    private static bool WriteUserReconnectMarker(string version)
    {
        for (var attempt = 0; attempt < 3; attempt++)
        {
            if (SettingsStore.AtomicWriteAllText(
                    UserReconnectMarkerPath,
                    ReconnectMarkerContent(
                        version, DateTimeOffset.UtcNow)))
                return true;
        }
        return false;
    }

    /// <summary>Detached relauncher for the /passive fallback:
    /// waits for msiexec to exit (success, failure or user
    /// cancel alike), then starts the GUI if none is running.
    /// The MSI launch-gui action only fires at UILevel&gt;2 and
    /// never on cancel, and the old flow exited the GUI right
    /// after launching the installer, so a cancelled/failed
    /// passive install left no GUI and no tunnel. The GUI
    /// single-instance mutex makes a double launch harmless
    /// when the MSI action also fires.</summary>
    internal static string BuildRelauncherScript(
        int installerPid, string exePath,
        long installerStartTicks = 0)
    {
        var exe = exePath.Replace("'", "''");
        var name = Path.GetFileNameWithoutExtension(exePath)
            .Replace("'", "''");
        // Wait for THIS installer to exit (bounded at 2h so
        // a wedged msiexec cannot strand the GUI forever):
        // pid alone is not identity -- if msiexec exits and
        // the pid is reused by an unrelated long-lived
        // process, the old script waited on the stranger.
        // Process name and start time must both match.
        // Then start the GUI only if the installed image is
        // not already running (path-checked, not name-only:
        // any FlyLink.exe anywhere used to count), and
        // confirm it stays alive -- process creation alone
        // is not a relaunch. All literals are single-quoted
        // with '' escaping, and the script is passed via
        // -EncodedCommand, so a path containing $(...) or
        // quotes can never be expanded/executed.
        return "$ProgressPreference='SilentlyContinue';" +
            "$deadline=(Get-Date).AddHours(2);" +
            "while((Get-Date) -lt $deadline){" +
            $"$p=Get-Process -Id {installerPid} " +
            "-ErrorAction SilentlyContinue;" +
            "if(-not $p){break};" +
            "if($p.ProcessName -ne 'msiexec'){break};" +
            (installerStartTicks > 0
                ? "if([Math]::Abs($p.StartTime.Ticks-" +
                  installerStartTicks +
                  ") -gt 50000000){break};"
                : "") +
            "Start-Sleep -Seconds 2};" +
            "Start-Sleep -Seconds 3;" +
            "for($i=0;$i -lt 3;$i++){" +
            $"if(Get-Process -Name '{name}' " +
            "-ErrorAction SilentlyContinue | " +
            $"Where-Object{{$_.Path -eq '{exe}'}}){{break}};" +
            $"try{{Start-Process -FilePath '{exe}'}}catch{{}};" +
            "Start-Sleep -Seconds 3}";
    }

    /// <summary>PowerShell -EncodedCommand arguments: the
    /// script travels base64-encoded, so no command-line
    /// quoting or $(...) expansion can reinterpret paths
    /// embedded in it.</summary>
    internal static string PowerShellEncodedArgs(string script) =>
        "-NoProfile -NonInteractive -WindowStyle Hidden " +
        "-EncodedCommand " + Convert.ToBase64String(
            System.Text.Encoding.Unicode.GetBytes(script));

    private static void SpawnRelauncher(
        int installerPid, string? exePath,
        long installerStartTicks = 0)
    {
        if (string.IsNullOrEmpty(exePath)) return;
        try
        {
            var script = BuildRelauncherScript(
                installerPid, exePath, installerStartTicks);
            Process.Start(new ProcessStartInfo("powershell.exe",
                PowerShellEncodedArgs(script))
            {
                UseShellExecute = false,
                CreateNoWindow = true,
            });
        }
        catch { /* MSI launch-gui remains as fallback */ }
    }

    private static bool ReconnectMarkerSelfTest()
    {
        var now = DateTimeOffset.FromUnixTimeMilliseconds(
            1_800_000_000_000);
        ReconnectDecision Eval(string content,
            DateTimeOffset mtime, string current) =>
            EvaluateReconnectMarker(content, mtime, now,
                current, out _);
        var fresh = ReconnectMarkerContent("0.2.10", now);
        var script = BuildRelauncherScript(4242,
            @"C:\Program Files\FlyLink\FlyLink.exe",
            638_000_000_000_000_000);
        var evilScript = BuildRelauncherScript(4242,
            @"C:\$(Remove-Item C:\x)\FlyLink.exe");
        var encoded = PowerShellEncodedArgs(evilScript);
        var decoded = System.Text.Encoding.Unicode.GetString(
            Convert.FromBase64String(
                encoded.Split("-EncodedCommand ")[1]));
        // Atomic settings write: overwrite lands, no temp left.
        var atomicDir = Path.Combine(Path.GetTempPath(),
            "flylink-selftest-" + Guid.NewGuid().ToString("N"));
        var atomicPath = Path.Combine(atomicDir, "settings.json");
        var atomicOk = SettingsStore.AtomicWriteAllText(
                atomicPath, "{\"a\":1}")
            && SettingsStore.AtomicWriteAllText(
                atomicPath, "{\"a\":2}")
            && File.ReadAllText(atomicPath) == "{\"a\":2}"
            && Directory.GetFiles(atomicDir).Length == 1;
        try { Directory.Delete(atomicDir, recursive: true); }
        catch { }
        return
            // Installed build reached the target: reconnect.
            Eval(fresh, now, "0.2.10") ==
                ReconnectDecision.Due
            // Install failed, still on old build: reconnect
            // the tunnel the update dropped.
            && Eval(fresh, now, "0.2.9") ==
                ReconnectDecision.Due
            // Marker behind the running build: superseded.
            && Eval(fresh, now, "0.2.11") ==
                ReconnectDecision.Stale
            // Old undated marker: file mtime is the clock,
            // fresh is due, two hours old is stale.
            && Eval("0.2.10", now, "0.2.10") ==
                ReconnectDecision.Due
            && Eval("0.2.10", now.AddHours(-2), "0.2.10") ==
                ReconnectDecision.Stale
            && Eval(ReconnectMarkerContent(
                    "0.2.10", now.AddHours(-2)), now, "0.2.10") ==
                ReconnectDecision.Stale
            && Eval("garbage", now, "0.2.10") ==
                ReconnectDecision.Stale
            && Eval("", now, "0.2.10") ==
                ReconnectDecision.None
            && script.Contains("Get-Process -Id 4242")
            && script.Contains("AddHours(2)")
            && !script.Contains("Wait-Process")
            // Relauncher identity: msiexec name + start time,
            // GUI alive by installed path, encoded command so
            // $(...) in a path is never expanded.
            && script.Contains("ProcessName -ne 'msiexec'")
            && script.Contains("StartTime.Ticks-638000000000000000")
            && script.Contains("$_.Path -eq 'C:\\Program Files")
            && decoded == evilScript
            && atomicOk
            && script.Contains(
                @"'C:\Program Files\FlyLink\FlyLink.exe'")
            // Consumed marker: same instance suppressed, a
            // later cycle (different timestamp) is not.
            && IsConsumed(new ReconnectMarker("0.2.10", now),
                MarkerKey(new ReconnectMarker("0.2.10", now)))
            && !IsConsumed(new ReconnectMarker("0.2.10", now),
                MarkerKey(new ReconnectMarker("0.2.10",
                    now.AddMinutes(-30))))
            && !IsConsumed(new ReconnectMarker("0.2.10", now), "")
            // Both marker copies consumed at once (different
            // timestamps): neither stays due.
            && IsConsumed(new ReconnectMarker("0.2.10", now),
                MergeConsumedKeys(
                    new[] { MarkerKey(new ReconnectMarker(
                        "0.2.10", now.AddMinutes(-30))) },
                    new[] { MarkerKey(new ReconnectMarker(
                        "0.2.10", now)) }))
            && IsConsumed(
                new ReconnectMarker("0.2.10",
                    now.AddMinutes(-30)),
                MergeConsumedKeys(
                    new[] { MarkerKey(new ReconnectMarker(
                        "0.2.10", now.AddMinutes(-30))) },
                    new[] { MarkerKey(new ReconnectMarker(
                        "0.2.10", now)) }))
            // Pending clear retries only the exact instance.
            && DecidePendingClear("0.2.10|100", "0.2.10|100") ==
                PendingClearAction.Retry
            && DecidePendingClear("0.2.10|100", "0.2.10|200") ==
                PendingClearAction.Drop
            && DecidePendingClear("0.2.10|100", null) ==
                PendingClearAction.Drop
            // Suppression from any marker (stale included):
            // target ahead suppresses, reached clears.
            && SuppressionFor("0.2.10", "0.2.9", "") == "0.2.10"
            && SuppressionFor("0.2.10", "0.2.10", "0.2.10") == ""
            && SuppressionFor("0.2.10", "0.2.11", "0.2.10") ==
                "0.2.10"
            && SuppressionFor(null, "0.2.9", "0.2.10") == "0.2.10"
            // Probe timeout keeps the pipe (busy helper);
            // only hello tears down. Silent deadline exceeds
            // the dual-source download worst case.
            && !EngineIpcClient.DisconnectOnReadTimeout(
                "engine.status")
            && EngineIpcClient.DisconnectOnReadTimeout(
                "ipc.hello")
            && SilentUpdateDeadline > TimeSpan.FromMinutes(65)
            // Passive marker decision: connected writes,
            // silent-failure same-version preserves, every
            // other disconnected/unknown case clears.
            && DecidePassiveMarker("CONNECTED", false, null,
                    "0.2.10") ==
                PassiveMarkerAction.WriteUserMarker
            && DecidePassiveMarker("DISCONNECTED", true,
                    "0.2.10", "0.2.10") ==
                PassiveMarkerAction.PreserveExisting
            && DecidePassiveMarker("DISCONNECTED", true,
                    "0.2.9", "0.2.10") ==
                PassiveMarkerAction.ClearExisting
            && DecidePassiveMarker("DISCONNECTED", false,
                    "0.2.10", "0.2.10") ==
                PassiveMarkerAction.ClearExisting
            && DecidePassiveMarker(null, true, "0.2.10",
                    "0.2.10") ==
                PassiveMarkerAction.ClearExisting
            // Silent poll: fresh installing confirms, stale
            // installing falls back, idle-after-active
            // confirms, idle-at-start continues.
            && DecideSilentPoll("installing", true,
                    now.ToUnixTimeMilliseconds(), now) ==
                SilentPollAction.ConfirmInstalling
            && DecideSilentPoll("installing", true,
                    now.AddMinutes(-31).ToUnixTimeMilliseconds(),
                    now) == SilentPollAction.Fallback
            && DecideSilentPoll("idle", true, 0, now) ==
                SilentPollAction.ConfirmInstalling
            && DecideSilentPoll("idle", false, 0, now) ==
                SilentPollAction.Continue
            && DecideSilentPoll("failed", true, 0, now) ==
                SilentPollAction.Fallback
            // Failed-version auto-offer suppression.
            && AutoOfferSuppressed("0.2.10", "0.2.10")
            && !AutoOfferSuppressed("0.2.11", "0.2.10")
            && !AutoOfferSuppressed("0.2.10", "")
            // Hello throttle: failure does not reset it; only
            // 30s since the attempt makes the next one due.
            && !EngineIpcClient.HelloAttemptDue(now,
                now.AddSeconds(5))
            && EngineIpcClient.HelloAttemptDue(now,
                now.AddSeconds(30))
            // Identity-checked marker delete: only the exact
            // snapshot instance may be deleted.
            && MarkerIdentityMatches("0.2.10|100", "0.2.10|100")
            && !MarkerIdentityMatches("0.2.10|100", "0.2.10|200")
            && !MarkerIdentityMatches(null, "0.2.10|100")
            && !MarkerIdentityMatches("0.2.10|100", null)
            // Shared update-flow guard: second entry refused
            // until the first exits.
            && UpdateFlowGuardSelfTest()
            // IPC late-frame drain is capped.
            && !EngineIpcClient.LateFrameDrainExceeded(0)
            && EngineIpcClient.LateFrameDrainExceeded(
                EngineIpcClient.MaxLateFramesPerRequest + 1);
    }

    private static bool UpdateFlowGuardSelfTest()
    {
        var state = 0;
        if (!TryEnterUpdateFlow(ref state)) return false;
        if (TryEnterUpdateFlow(ref state)) return false;
        ExitUpdateFlow(ref state);
        if (!TryEnterUpdateFlow(ref state)) return false;
        ExitUpdateFlow(ref state);
        return state == 0;
    }

    /// <summary>Download the MSI: proxy leg first (headers
    /// budget 15s so a dead proxy fails fast), direct leg on
    /// any proxy failure -- including mid-stream, restarting
    /// the file. Returns true when the file came over the
    /// proxy leg, so a SHA mismatch (proxy served garbage
    /// with a 200) can retry direct once. The GUI download
    /// used to share the check's single-client fault surface:
    /// dead proxy, no update.</summary>
    private static async Task<bool> DownloadAssetAsync(
        UpdateAsset asset, string target,
        Action<string, int> progress, CancellationToken ct,
        bool directOnly = false)
    {
        if (!directOnly)
        {
            try
            {
                await DownloadLegAsync(HttpProxy, asset, target,
                    progress, ct,
                    headersBudget: TimeSpan.FromSeconds(15));
                return true;
            }
            catch (OperationCanceledException)
                when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                DiagLog.Write("update.download",
                    NetPolicy.Classify(ex, viaProxy: true)
                        .ToString());
                try { File.Delete(target); } catch { }
                progress(Tr("正在下载更新", "Downloading update"), 0);
            }
        }
        await DownloadLegAsync(HttpDirect, asset, target,
            progress, ct, headersBudget: TimeSpan.FromMinutes(2));
        return false;
    }

    private static async Task DownloadLegAsync(HttpClient client,
        UpdateAsset asset, string target,
        Action<string, int> progress, CancellationToken ct,
        TimeSpan headersBudget)
    {
        using var headersTimeout =
            CancellationTokenSource.CreateLinkedTokenSource(ct);
        headersTimeout.CancelAfter(headersBudget);
        using var resp = await client.GetAsync(asset.Url,
            HttpCompletionOption.ResponseHeadersRead,
            headersTimeout.Token);
        resp.EnsureSuccessStatusCode();
        var total = resp.Content.Headers.ContentLength
            ?? asset.SizeBytes;
        await using var input = await resp.Content
            .ReadAsStreamAsync(ct);
        await using var output = File.Create(target);
        var buffer = new byte[81920];
        long done = 0;
        while (true)
        {
            int read;
            // Idle-read budget: a proxy that sends headers then
            // drip-feeds (or stalls) must fail over to direct
            // instead of holding the download for the caller's
            // whole timeout. 45s without a single byte is a
            // stall, not a slow link.
            using var idle = CancellationTokenSource
                .CreateLinkedTokenSource(ct);
            idle.CancelAfter(TimeSpan.FromSeconds(45));
            try
            {
                read = await input.ReadAsync(buffer, idle.Token);
            }
            catch (OperationCanceledException)
                when (!ct.IsCancellationRequested)
            {
                throw new TimeoutException();
            }
            if (read == 0) break;
            await output.WriteAsync(buffer.AsMemory(0, read), ct);
            done += read;
            progress(Tr("正在下载更新", "Downloading update"),
                total > 0 ? (int)(done * 100 / total) : -1);
        }
    }

    /// <summary>Download → verify → launch. Progress reports
    /// (stage text, percent or -1). Throws with a plain-language
    /// message on any failure; installs nothing then.</summary>
    public static async Task DownloadVerifyAndLaunchAsync(UpdateAsset asset,
        Action<string, int> progress, CancellationToken ct = default,
        bool preserveReconnectMarker = false)
    {
        if (string.IsNullOrEmpty(asset.Sha256))
            throw new InvalidOperationException(
                Tr("发布资产缺少 SHA-256 摘要，更新未安装，请从官网手动下载安装",
                    "The release asset has no SHA-256 digest, so the update was not installed. Please download it manually from the official website."));
        // Unique directory per attempt: a fixed-name MSI
        // could be truncated by a later download while an
        // earlier (timed-out) msiexec is still reading it.
        var dir = Path.Combine(Path.GetTempPath(), "flylink-update",
            Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        var target = Path.Combine(dir, asset.Name);
        var installerStarted = false;
        var markerTouched = false;
        try
        {
            progress(Tr("正在下载更新", "Downloading update"), 0);
            var viaProxy = await DownloadAssetAsync(
                asset, target, progress, ct);
            progress(Tr("正在校验更新", "Verifying update"), -1);
            var actual = await Sha256HexAsync(target, ct);
            if (!actual.Equals(asset.Sha256,
                    StringComparison.OrdinalIgnoreCase) && viaProxy)
            {
                // Proxy answered 200 with the wrong bytes
                // (captive portal / broken proxy): one direct
                // re-download before giving up.
                DiagLog.Write("update.download", "SHA_PROXY_RETRY");
                try { File.Delete(target); } catch { }
                progress(Tr("正在下载更新", "Downloading update"), 0);
                await DownloadAssetAsync(asset, target, progress,
                    ct, directOnly: true);
                progress(Tr("正在校验更新", "Verifying update"), -1);
                actual = await Sha256HexAsync(target, ct);
            }
            if (!actual.Equals(asset.Sha256,
                    StringComparison.OrdinalIgnoreCase))
                throw new InvalidOperationException(
                    Tr("下载文件 SHA-256 与发布摘要不一致，已删除，请重试",
                        "The downloaded file's SHA-256 does not match the release digest. It has been deleted; please try again."));
            var signature = AuthenticodeInfo(target);
            if (!SignatureAccepted(signature))
                throw new InvalidOperationException(
                    SignatureFailureMessage(signature));
            progress(Tr("正在启动安装", "Starting installation"), -1);
            // Marker gate held across sample -> marker
            // decision/write -> msiexec spawn, serialized
            // against deliberate disconnect: either the
            // disconnect completes first (this sample then
            // sees DISCONNECTED and clears instead of
            // writing) or this install start completes
            // first (the disconnect then consumes+clears
            // the marker written here and stops the
            // tunnel). Sampling outside the gate let a
            // CONNECTED sample write a due marker after a
            // deliberate disconnect had already cleared
            // and stopped.
            await _markerGate.WaitAsync(ct);
            try
            {
                // Preserve the pre-update connection state exactly
                // like the silent path: ask the helper (not the
                // possibly stale UI copy), sampled inside the
                // marker gate immediately before the marker
                // decision. The marker is written BEFORE
                // msiexec starts and consumed+cleared if the
                // spawn fails; the gate (not timing) is what
                // closes the deliberate-disconnect race in
                // both directions.
                async Task<string?> SampleStateAsync()
                {
                    try
                    {
                        var sampled = (await MainWindow.Ipc
                            .EnsureConnectedAsync(ct)).EngineState;
                        AppState.Current.ObserveEngineState(sampled);
                        return sampled;
                    }
                    catch
                    {
                        // State unknown (helper unreachable):
                        // explicit choice below -- no new marker,
                        // and any old due marker is consumed+
                        // cleared. Guessing "was connected" here
                        // is how a disconnected user gets auto-
                        // connected; losing auto-reconnect when
                        // the helper was merely transiently
                        // unreachable leaves the GUI relaunched
                        // in front of the user to reconnect
                        // manually, which is the safe failure.
                        return null;
                    }
                }
                var state = await SampleStateAsync();
                var action = DecidePassiveMarker(state,
                    preserveReconnectMarker,
                    ReadDueReconnectMarker()?.Version, asset.Version);
                markerTouched = true;
                if (action == PassiveMarkerAction.ClearExisting)
                    await ClearReconnectMarkersInternalAsync(ct);
                else
                    // WriteUserMarker, and PreserveExisting too:
                    // refreshing the per-user copy restarts the
                    // 60-minute freshness window at passive-
                    // install start (the preserved service marker
                    // was written before the silent attempt and
                    // could age out during a long passive install,
                    // losing the reconnect). A write failure is
                    // safe-direction; the preserved service copy
                    // may still be due.
                    WriteUserReconnectMarker(asset.Version);
                Process? installer;
                try
                {
                    installer = Process.Start(
                        new ProcessStartInfo("msiexec.exe",
                            $"/i \"{target}\" /passive /norestart")
                        {
                            UseShellExecute = true,
                        });
                }
                catch
                {
                    installer = null;
                }
                if (installer == null)
                {
                    // Install never started: no marker may remain
                    // due from this attempt (including a preserved
                    // silent-path marker -- the update attempt is
                    // over, the tunnel state is whatever it is now
                    // in front of the user).
                    await ClearReconnectMarkersInternalAsync(ct);
                    throw new InvalidOperationException(Tr(
                        "安装程序未能启动，更新未安装，请重试或从官网手动下载安装",
                        "The installer could not be started, so the update was not installed. Please retry or download it manually from the official website."));
                }
                installerStarted = true;
                if (action == PassiveMarkerAction.ClearExisting &&
                    await SampleStateAsync() == "CONNECTED")
                    // A tunnel came up between the sample and the
                    // installer start; msiexec is about to drop
                    // it, so it needs the marker after all.
                    WriteUserReconnectMarker(asset.Version);
                long installerStartTicks = 0;
                try
                {
                    installerStartTicks = installer.StartTime.Ticks;
                }
                catch { /* relauncher falls back to name check */ }
                SpawnRelauncher(installer.Id,
                    Environment.ProcessPath, installerStartTicks);
            }
            finally { _markerGate.Release(); }
        }
        catch
        {
            // Passive attempt failed before the installer
            // started: a preserved silent-path marker must not
            // stay due and auto-connect on an unrelated later
            // launch -- the update attempt is over and the
            // failure is in front of the user now.
            if (markerTouched && !installerStarted)
            {
                try { await ClearReconnectMarkersAsync(ct); }
                catch { }
            }
            try { File.Delete(target); } catch { }
            throw;
        }
    }

    internal enum PassiveMarkerAction
    {
        WriteUserMarker,
        PreserveExisting,
        ClearExisting,
    }

    /// <summary>Passive-install marker decision. Connected:
    /// write (after msiexec starts). Disconnected but the
    /// silent attempt just failed after dropping the tunnel
    /// for this same version: preserve its marker. Anything
    /// else -- disconnected, unknown state, or a marker for a
    /// different version: clear, so no stale marker can
    /// auto-connect a user who deliberately disconnected.</summary>
    internal static PassiveMarkerAction DecidePassiveMarker(
        string? engineState, bool preserveReconnectMarker,
        string? existingDueVersion, string assetVersion)
    {
        if (engineState == "CONNECTED")
            return PassiveMarkerAction.WriteUserMarker;
        if (engineState != null && preserveReconnectMarker &&
            existingDueVersion == assetVersion)
            return PassiveMarkerAction.PreserveExisting;
        return PassiveMarkerAction.ClearExisting;
    }

    /// <summary>Outcome of the silent attempt. Handled =
    /// install is proceeding/done, no passive fallback.
    /// PreserveReconnectMarker = the silent attempt failed
    /// after the service had dropped the tunnel and written
    /// its marker (installing observed, then failed), so the
    /// passive fallback must preserve that marker instead of
    /// clearing it as "disconnected".</summary>
    public sealed record SilentUpdateResult(bool Handled,
        bool PreserveReconnectMarker);

    internal enum SilentPollAction
    {
        Continue,
        ConfirmInstalling,
        Handled,
        Fallback,
    }

    // Mirrors the helper's InstallingTimeout: an installing
    // state older than this is wedged, not live. The helper
    // decays it to failed itself; this is the GUI-side guard
    // for talking to an older helper.
    internal static readonly TimeSpan InstallingTimeout =
        TimeSpan.FromMinutes(30);

    // Mirrors the helper: per-source download 30m x2 sources
    // + metadata, downloading decay 65m. The GUI must not
    // passive-fallback before the service run has either
    // finished, failed, or decayed-and-cancelled.
    internal static readonly TimeSpan SilentUpdateDeadline =
        TimeSpan.FromMinutes(70);

    internal static SilentPollAction DecideSilentPoll(
        string? state, bool sawActive, long startedAtMs,
        DateTimeOffset now)
    {
        switch (state)
        {
            case "downloading":
            case "verifying":
                return SilentPollAction.Continue;
            case "installing":
                if (startedAtMs > 0 &&
                    now - DateTimeOffset.FromUnixTimeMilliseconds(
                        startedAtMs) > InstallingTimeout)
                    return SilentPollAction.Fallback;
                return SilentPollAction.ConfirmInstalling;
            case "done":
                return SilentPollAction.Handled;
            case "failed":
                return SilentPollAction.Fallback;
            case "idle":
                // Idle after active states: the service was
                // restarted by the MSI and the installing
                // status file is missing/unreadable. Treat
                // like installing (confirm window), never as
                // "fall back to passive" racing msiexec.
                return sawActive
                    ? SilentPollAction.ConfirmInstalling
                    : SilentPollAction.Continue;
            default:
                return SilentPollAction.Continue;
        }
    }

    // Shared reentrancy guard for the whole update flow
    // (silent attempt + passive fallback as one unit). The
    // two entry points (update dialog/card and the settings
    // capsule) each had only their own busy flag, so both
    // could run at once: two silent attempts, or one flow's
    // passive msiexec racing the other's silent install.
    private static int _updateFlowActive;

    internal static bool TryEnterUpdateFlow(ref int state) =>
        Interlocked.CompareExchange(ref state, 1, 0) == 0;

    internal static void ExitUpdateFlow(ref int state) =>
        Volatile.Write(ref state, 0);

    /// <summary>Outcome of one guarded update flow.
    /// AlreadyRunning: another flow owns the guard; the
    /// caller must not treat it as a failure (no failed-
    /// version suppression). Handled: silent install is
    /// proceeding. Neither: the passive installer was
    /// launched.</summary>
    public sealed record UpdateFlowResult(
        bool Handled, bool AlreadyRunning);

    /// <summary>Run the full update flow under the shared
    /// guard: silent service update first, /passive fallback
    /// only when the silent attempt did not confirm an
    /// install. Throws with a plain-language message when
    /// the passive download/verify/launch fails.</summary>
    public static async Task<UpdateFlowResult> RunUpdateFlowAsync(
        UpdateAsset asset, Action<string, int> progress,
        CancellationToken ct = default)
    {
        if (!TryEnterUpdateFlow(ref _updateFlowActive))
            return new UpdateFlowResult(false, true);
        try
        {
            var silent = await TrySilentUpdateAsync(
                asset, progress, ct);
            if (silent.Handled)
                return new UpdateFlowResult(true, false);
            await DownloadVerifyAndLaunchAsync(asset, progress,
                ct, silent.PreserveReconnectMarker);
            return new UpdateFlowResult(false, false);
        }
        finally { ExitUpdateFlow(ref _updateFlowActive); }
    }

    /// <summary>True silent update: the engine service (already
    /// privileged) downloads, verifies and installs /quiet, then
    /// relaunches the GUI. Falls back to the /passive installer
    /// only when the service path failed before a confirmed
    /// install. "Installing" is confirmed over a short window
    /// before being trusted: a watchdog spawn failure flips
    /// installing -> failed within moments, and returning
    /// handled on the first installing sample stranded the
    /// user disconnected with no install and no fallback.
    /// Progress mirrors the service status poll.</summary>
    public static async Task<SilentUpdateResult>
        TrySilentUpdateAsync(UpdateAsset asset,
            Action<string, int> progress,
            CancellationToken ct = default)
    {
        var sawActive = false;
        var sawInstalling = false;
        DateTimeOffset? confirmUntil = null;
        DateTimeOffset? unreachableSince = null;
        try
        {
            var ipc = MainWindow.Ipc;
            await ipc.EnsureConnectedAsync(ct);
            await ipc.RequestAsync("helper.update",
                new() { ["version"] = asset.Version }, ct);
            // Deadline exceeds the service's worst legitimate
            // dual-source download (2x30m + metadata) and its
            // 65m downloading decay: falling back to passive
            // earlier raced a still-running service install
            // (msiexec collision on slow networks).
            var deadline = DateTimeOffset.UtcNow
                .Add(SilentUpdateDeadline);
            while (DateTimeOffset.UtcNow < deadline)
            {
                await Task.Delay(1000, ct);
                string? state;
                int percent;
                long startedAtMs;
                try
                {
                    await ipc.EnsureConnectedAsync(ct);
                    var resp = await ipc.RequestAsync(
                        "helper.updateStatus", ct: ct);
                    var p = resp.GetProperty("payload");
                    state = p.TryGetProperty("state", out var st)
                        ? st.GetString() : null;
                    percent = p.TryGetProperty("percent", out var pc)
                        && pc.TryGetInt32(out var pv) ? pv : -1;
                    startedAtMs = p.TryGetProperty("startedAtMs",
                            out var sa) && sa.TryGetInt64(out var sv)
                        ? sv : 0;
                    unreachableSince = null;
                }
                catch (OperationCanceledException)
                    when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch
                {
                    // IPC dropped: during a confirmed install
                    // that is the MSI replacing the service --
                    // handled. After active states but before
                    // installing was observed, give the service
                    // a bounded window to come back and report
                    // failed/installing; still unreachable after
                    // that means the install is proceeding
                    // without us, and a passive fallback would
                    // race msiexec. Before any active state,
                    // the service path is simply unavailable.
                    if (confirmUntil != null)
                        return new SilentUpdateResult(true, false);
                    if (!sawActive)
                        return new SilentUpdateResult(false, false);
                    unreachableSince ??= DateTimeOffset.UtcNow;
                    if (DateTimeOffset.UtcNow - unreachableSince >
                        TimeSpan.FromSeconds(60))
                        return new SilentUpdateResult(true, false);
                    continue;
                }
                if (state is "downloading" or "verifying" or
                    "installing")
                    sawActive = true;
                if (state == "installing")
                    sawInstalling = true;
                switch (state)
                {
                    case "downloading":
                        progress(Tr("正在下载更新", "Downloading update"), percent); break;
                    case "verifying":
                        progress(Tr("正在校验更新", "Verifying update"), -1); break;
                    case "installing":
                        progress(Tr("正在静默安装，应用将自动重启",
                            "Installing silently; the app will restart automatically"), -1);
                        break;
                }
                var action = DecideSilentPoll(state, sawActive,
                    startedAtMs, DateTimeOffset.UtcNow);
                switch (action)
                {
                    case SilentPollAction.Handled:
                        return new SilentUpdateResult(true, false);
                    case SilentPollAction.Fallback:
                        // Preserve the marker only when the
                        // tunnel was already dropped for this
                        // install (installing observed); a
                        // download/verify failure never touched
                        // the tunnel or the marker.
                        return new SilentUpdateResult(false,
                            sawInstalling);
                    case SilentPollAction.ConfirmInstalling:
                        sawInstalling = true;
                        confirmUntil ??= DateTimeOffset.UtcNow
                            .AddSeconds(5);
                        if (DateTimeOffset.UtcNow >= confirmUntil)
                            return new SilentUpdateResult(true,
                                false);
                        break;
                }
            }
            // Deadline: if an install was confirmed in flight,
            // do not race it with a passive install.
            return new SilentUpdateResult(sawInstalling,
                false);
        }
        catch (OperationCanceledException)
            when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            return new SilentUpdateResult(false, sawInstalling);
        }
    }

    private static async Task<string> Sha256HexAsync(string path,
        CancellationToken ct)
    {
        await using var stream = File.OpenRead(path);
        var hash = await SHA256.HashDataAsync(stream, ct);
        return Convert.ToHexString(hash);
    }

    private sealed record SignatureInfo(string? Status, string? Thumbprint);

    private static SignatureInfo? AuthenticodeInfo(string path)
    {
        try
        {
            var escaped = path.Replace("'", "''");
            var script =
                "$ProgressPreference='SilentlyContinue';" +
                $"$s=Get-AuthenticodeSignature -LiteralPath '{escaped}';" +
                "\"FLINK-SIG:$($s.Status)|$($s.SignerCertificate.Thumbprint)\"";
            var psi = new ProcessStartInfo("powershell.exe",
                PowerShellEncodedArgs(script))
            {
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                UseShellExecute = false,
                CreateNoWindow = true,
            };
            using var process = Process.Start(psi);
            if (process == null) return null;
            var output = process.StandardOutput.ReadToEnd();
            process.WaitForExit(30000);
            var match = Regex.Matches(output,
                @"FLINK-SIG:([A-Za-z]+)\|([0-9A-Fa-f]*)").LastOrDefault();
            if (match == null) return null;
            return new SignatureInfo(match.Groups[1].Value,
                match.Groups[2].Value.Length > 0
                    ? match.Groups[2].Value : null);
        }
        catch
        {
            return null;
        }
    }

    private static bool SignatureAccepted(SignatureInfo? info)
    {
        var status = info?.Status?.Trim() ?? "";
        if (status.Equals("Valid", StringComparison.OrdinalIgnoreCase))
            return true;
        var untrustedChain =
            status.Equals("NotTrusted", StringComparison.OrdinalIgnoreCase) ||
            status.Equals("UnknownError", StringComparison.OrdinalIgnoreCase);
        if (!untrustedChain) return false;
        var thumbprint = NormalizeThumbprint(info?.Thumbprint);
        return thumbprint.Length > 0 && TrustedSignerThumbprints.Any(
            t => NormalizeThumbprint(t) == thumbprint);
    }

    private static string NormalizeThumbprint(string? thumbprint) =>
        new((thumbprint ?? "").Where(char.IsLetterOrDigit)
            .Select(char.ToUpperInvariant).ToArray());

    private static string SignatureFailureMessage(SignatureInfo? info) =>
        info?.Status?.Trim() switch
        {
            "HashMismatch" => Tr(
                "签名校验未通过：文件内容与签名不一致（可能已损坏），" +
                "更新未安装，请重新下载或从官网手动安装",
                "Signature verification failed: the file does not match its signature (it may be corrupted). The update was not installed; please download it again or install manually from the official website."),
            "NotSigned" => Tr(
                "签名校验未通过：安装包没有签名，更新未安装，" +
                "请从官网手动下载安装",
                "Signature verification failed: the installer is not signed. The update was not installed; please download and install it manually from the official website."),
            _ => Tr(
                "签名校验未通过：无法确认安装包签名，更新未安装，" +
                "请重试或从官网手动下载安装",
                "Signature verification failed: the installer signature could not be verified. The update was not installed; please try again or install manually from the official website."),
        };
}
