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
                "{\"tag_name\":\"v0.2.7\",\"assets\":[]}", "0.2.6"));
    }

    /// <summary>Download → verify → launch. Progress reports
    /// (stage text, percent or -1). Throws with a plain-language
    /// message on any failure; installs nothing then.</summary>
    public static async Task DownloadVerifyAndLaunchAsync(UpdateAsset asset,
        Action<string, int> progress, CancellationToken ct = default)
    {
        if (string.IsNullOrEmpty(asset.Sha256))
            throw new InvalidOperationException(
                Tr("发布资产缺少 SHA-256 摘要，更新未安装，请从官网手动下载安装",
                    "The release asset has no SHA-256 digest, so the update was not installed. Please download it manually from the official website."));
        var dir = Path.Combine(Path.GetTempPath(), "flylink-update");
        Directory.CreateDirectory(dir);
        var target = Path.Combine(dir, asset.Name);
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
            Process.Start(new ProcessStartInfo("msiexec.exe",
                $"/i \"{target}\" /passive /norestart")
            {
                UseShellExecute = true,
            });
        }
        catch
        {
            try { File.Delete(target); } catch { }
            throw;
        }
    }

    /// <summary>True silent update: the engine service (already
    /// privileged) downloads, verifies and installs /quiet, then
    /// relaunches the GUI. Returns false when the service path is
    /// unavailable/failed before installing, so the capsule can
    /// fall back to the /passive installer. Progress mirrors the
    /// service status poll.</summary>
    public static async Task<bool> TrySilentUpdateAsync(UpdateAsset asset,
        Action<string, int> progress, CancellationToken ct = default)
    {
        try
        {
            var ipc = MainWindow.Ipc;
            if (!ipc.IsConnected) await ipc.ConnectAsync(ct);
            await ipc.RequestAsync("helper.update",
                new() { ["version"] = asset.Version }, ct);
            var deadline = DateTime.UtcNow.AddMinutes(30);
            while (DateTime.UtcNow < deadline)
            {
                await Task.Delay(1000, ct);
                if (!ipc.IsConnected) await ipc.ConnectAsync(ct);
                var resp = await ipc.RequestAsync("helper.updateStatus", ct: ct);
                var p = resp.GetProperty("payload");
                var state = p.TryGetProperty("state", out var st)
                    ? st.GetString() : null;
                var percent = p.TryGetProperty("percent", out var pc)
                    && pc.TryGetInt32(out var pv) ? pv : -1;
                switch (state)
                {
                    case "downloading":
                        progress(Tr("正在下载更新", "Downloading update"), percent); break;
                    case "verifying":
                        progress(Tr("正在校验更新", "Verifying update"), -1); break;
                    case "installing":
                        progress(Tr("正在静默安装，应用将自动重启",
                            "Installing silently; the app will restart automatically"), -1);
                        return true; // MSI closes + watchdog relaunches us
                    case "done":
                        return true;
                    case "failed":
                        return false;
                }
            }
            return false;
        }
        catch
        {
            return false;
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
