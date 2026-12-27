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

    private static readonly HttpClient Http = new()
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

    /// <summary>Check for an update: official-site manifest
    /// first, GitHub API second, 10s each; the first source that
    /// answers decides. Both failing is Failed with both
    /// reasons, so the UI can say 检查失败，点击重试.</summary>
    public static async Task<UpdateCheckResult> CheckAsync(
        CancellationToken ct = default)
    {
        string websiteError;
        try
        {
            var json = await FetchMetadataAsync(WebsiteManifestUrl, ct);
            return ParseWebsiteManifest(json, CurrentVersion);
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
            var json = await FetchMetadataAsync(GitHubLatestUrl, ct);
            return ParseGitHubRelease(json, CurrentVersion);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            return UpdateCheckResult.Failed(
                Tr($"官网：{websiteError}；GitHub：{Reason(ex)}",
                    $"Website: {websiteError}; GitHub: {Reason(ex)}"));
        }
    }

    private static string Reason(Exception ex) => ex switch
    {
        TimeoutException => Tr("连接超时", "Connection timed out"),
        HttpRequestException http when http.StatusCode != null =>
            Tr($"服务器返回 {(int)http.StatusCode.Value}",
                $"Server returned {(int)http.StatusCode.Value}"),
        HttpRequestException => Tr("无法连接", "Could not connect"),
        InvalidOperationException invalid => invalid.Message,
        _ => Tr("返回内容无法解析", "Response could not be parsed"),
    };

    private static async Task<string> FetchMetadataAsync(string url,
        CancellationToken ct)
    {
        using var timeout = CancellationTokenSource
            .CreateLinkedTokenSource(ct);
        timeout.CancelAfter(MetadataTimeout);
        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        req.Headers.UserAgent.ParseAdd("FlinkVPN-WinUI");
        try
        {
            using var resp = await Http.SendAsync(req, timeout.Token);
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
            && ReconnectMarkerSelfTest();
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

    private sealed record MarkerFile(string Path,
        ReconnectMarker? Marker, ReconnectDecision Decision);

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
                try { File.Delete(file.Path); } catch { }
            }
            else if (file.Decision == ReconnectDecision.Due &&
                     file.Marker != null &&
                     !IsConsumed(file.Marker,
                         SettingsStore.Current
                             .ConsumedReconnectMarker) &&
                     (due == null ||
                      file.Marker.WrittenAt > due.WrittenAt))
                due = file.Marker;
        }
        return due;
    }

    // Set when the IPC clear of the service marker failed;
    // the state poll retries it once IPC is back. The
    // consumed record already prevents any misconnect in
    // the meantime, so this is cleanup, not correctness.
    private static bool _serviceMarkerClearPending;

    /// <summary>Consume + clear every reconnect marker.
    /// Order matters: the consumed record is persisted first
    /// (it alone prevents misconnect), then the user copy is
    /// deleted, then the service is asked over IPC to delete
    /// its copy. Returns whether the service marker is
    /// confirmed gone; false leaves a pending retry for the
    /// state poll instead of silently swallowing the failure
    /// (the old DeleteReconnectMarkers catch{}-deleted a
    /// SYSTEM-owned file the GUI could never delete, so the
    /// marker stayed due for 60 minutes).</summary>
    public static async Task<bool> ClearReconnectMarkersAsync(
        CancellationToken ct = default)
    {
        var due = ReadDueReconnectMarker();
        if (due != null)
        {
            SettingsStore.Current.ConsumedReconnectMarker =
                MarkerKey(due);
            SettingsStore.Save();
        }
        try { File.Delete(UserReconnectMarkerPath); } catch { }
        if (!MainWindow.Ipc.IsConnected)
        {
            // Helper unreachable: do not block the caller on a
            // 12s pipe-open retry. The consumed record already
            // prevents misconnect; the poll retries the clear.
            _serviceMarkerClearPending = true;
            return false;
        }
        try
        {
            await MainWindow.Ipc.ClearReconnectMarkerAsync(ct);
            _serviceMarkerClearPending = false;
            return true;
        }
        catch
        {
            _serviceMarkerClearPending = true;
            return false;
        }
    }

    /// <summary>Retry a failed service-marker clear. Called
    /// from the state poll when IPC is connected; cheap
    /// no-op otherwise.</summary>
    public static async Task RetryPendingMarkerClearAsync(
        CancellationToken ct = default)
    {
        if (!_serviceMarkerClearPending) return;
        try
        {
            await MainWindow.Ipc.ClearReconnectMarkerAsync(ct);
            _serviceMarkerClearPending = false;
        }
        catch { /* next poll retries; consumed record holds */ }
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
    public static void ApplyUpdateOutcomeSuppression()
    {
        var marker = ReadDueReconnectMarker();
        if (marker == null) return;
        if (!Version.TryParse(marker.Version, out var target) ||
            !Version.TryParse(CurrentVersion, out var current))
            return;
        if (target > current)
        {
            if (SettingsStore.Current.FailedUpdateVersion !=
                marker.Version)
            {
                SettingsStore.Current.FailedUpdateVersion =
                    marker.Version;
                SettingsStore.Save();
            }
        }
        else if (SettingsStore.Current.FailedUpdateVersion ==
                 marker.Version)
        {
            SettingsStore.Current.FailedUpdateVersion = "";
            SettingsStore.Save();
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

    private static void WriteUserReconnectMarker(string version)
    {
        try
        {
            Directory.CreateDirectory(
                Path.GetDirectoryName(UserReconnectMarkerPath)!);
            File.WriteAllText(UserReconnectMarkerPath,
                ReconnectMarkerContent(
                    version, DateTimeOffset.UtcNow));
        }
        catch { /* best effort; AutoConnect still applies */ }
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
        int installerPid, string exePath)
    {
        var exe = exePath.Replace("'", "''");
        var name = Path.GetFileNameWithoutExtension(exePath)
            .Replace("'", "''");
        // Wait for the installer to actually exit (bounded
        // at 2h so a wedged msiexec cannot strand the GUI
        // forever; the old 30-minute Wait-Process timeout
        // relaunched the GUI while msiexec was still
        // replacing its files). Then start the GUI only if
        // none is running, and confirm it stays alive --
        // process creation alone is not a relaunch.
        return "$ProgressPreference='SilentlyContinue';" +
            $"$deadline=(Get-Date).AddHours(2);" +
            $"while((Get-Process -Id {installerPid} " +
            "-ErrorAction SilentlyContinue) -and " +
            "(Get-Date) -lt $deadline)" +
            "{Start-Sleep -Seconds 2};" +
            "Start-Sleep -Seconds 3;" +
            "for($i=0;$i -lt 3;$i++){" +
            $"if(Get-Process -Name '{name}' " +
            "-ErrorAction SilentlyContinue){break};" +
            $"try{{Start-Process -FilePath '{exe}'}}catch{{}};" +
            "Start-Sleep -Seconds 3}";
    }

    private static void SpawnRelauncher(
        int installerPid, string? exePath)
    {
        if (string.IsNullOrEmpty(exePath)) return;
        try
        {
            var script = BuildRelauncherScript(
                installerPid, exePath);
            Process.Start(new ProcessStartInfo("powershell.exe",
                "-NoProfile -NonInteractive -WindowStyle Hidden " +
                "-Command \"" +
                script.Replace("\"", "\\\"") + "\"")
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
            @"C:\Program Files\FlyLink\FlyLink.exe");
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
                now.AddSeconds(30));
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
        var dir = Path.Combine(Path.GetTempPath(), "flylink-update");
        Directory.CreateDirectory(dir);
        var target = Path.Combine(dir, asset.Name);
        var installerStarted = false;
        try
        {
            progress(Tr("正在下载更新", "Downloading update"), 0);
            using (var resp = await Http.GetAsync(asset.Url,
                       HttpCompletionOption.ResponseHeadersRead, ct))
            {
                resp.EnsureSuccessStatusCode();
                var total = resp.Content.Headers.ContentLength
                    ?? asset.SizeBytes;
                await using var input = await resp.Content
                    .ReadAsStreamAsync(ct);
                await using var output = File.Create(target);
                var buffer = new byte[81920];
                long done = 0;
                int read;
                while ((read = await input.ReadAsync(buffer, ct)) > 0)
                {
                    await output.WriteAsync(buffer.AsMemory(0, read), ct);
                    done += read;
                    progress(Tr("正在下载更新", "Downloading update"),
                        total > 0 ? (int)(done * 100 / total) : -1);
                }
            }
            progress(Tr("正在校验更新", "Verifying update"), -1);
            var actual = await Sha256HexAsync(target, ct);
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
            // Preserve the pre-update connection state exactly
            // like the silent path: ask the helper (not the
            // possibly stale UI copy). The marker is written
            // only after msiexec has actually started, so a
            // spawn failure/cancel-before-start can never leave
            // a due marker that auto-connects a user whose
            // tunnel was never dropped.
            string? state = null;
            try
            {
                state = (await MainWindow.Ipc
                    .EnsureConnectedAsync(ct)).EngineState;
                AppState.Current.ObserveEngineState(state);
            }
            catch
            {
                // State unknown (helper unreachable): explicit
                // choice below -- no new marker, and any old
                // due marker is consumed+cleared. Guessing
                // "was connected" here is how a disconnected
                // user gets auto-connected; losing auto-
                // reconnect when the helper was merely
                // transiently unreachable leaves the GUI
                // relaunched in front of the user to reconnect
                // manually, which is the safe failure.
                state = null;
            }
            var action = DecidePassiveMarker(state,
                preserveReconnectMarker,
                ReadDueReconnectMarker()?.Version, asset.Version);
            if (action == PassiveMarkerAction.ClearExisting)
                await ClearReconnectMarkersAsync(ct);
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
                await ClearReconnectMarkersAsync(ct);
                throw new InvalidOperationException(Tr(
                    "安装程序未能启动，更新未安装，请重试或从官网手动下载安装",
                    "The installer could not be started, so the update was not installed. Please retry or download it manually from the official website."));
            }
            installerStarted = true;
            if (action == PassiveMarkerAction.WriteUserMarker)
                WriteUserReconnectMarker(asset.Version);
            // PreserveExisting: the service marker from the
            // just-failed silent attempt (same version) already
            // records the pre-update connected state; leave it.
            SpawnRelauncher(installer.Id, Environment.ProcessPath);
        }
        catch
        {
            // Passive attempt failed before the installer
            // started: a preserved silent-path marker must not
            // stay due and auto-connect on an unrelated later
            // launch -- the update attempt is over and the
            // failure is in front of the user now.
            if (preserveReconnectMarker && !installerStarted)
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
            var deadline = DateTimeOffset.UtcNow.AddMinutes(35);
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
                "-NoProfile -NonInteractive -Command \"" +
                script.Replace("\"", "\\\"") + "\"")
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
