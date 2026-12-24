using System.Diagnostics;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace FlinkVPN.WinUI.Services;

/// <summary>
/// Auto-update, C# port of the Compose shell's UpdateChecker +
/// UpdateInstaller (Yi 2026-12-23): GitHub Releases is the channel;
/// the settings capsule downloads the MSI asset, verifies its
/// SHA-256 against the release digest, verifies Authenticode
/// (Valid formal certificate, or untrusted-chain status with the
/// pinned self-signed signer thumbprint), and only then starts
/// msiexec. Any verification failure deletes the download and
/// installs nothing.
/// </summary>
public static class UpdateChecker
{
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

    public static async Task<UpdateAsset?> CheckLatestAsync(
        CancellationToken ct = default)
    {
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get,
                "https://api.github.com/repos/gccltd/flylink-desktop/releases/latest");
            req.Headers.UserAgent.ParseAdd("FlinkVPN-WinUI");
            using var resp = await Http.SendAsync(req, ct);
            if (!resp.IsSuccessStatusCode) return null;
            using var doc = JsonDocument.Parse(
                await resp.Content.ReadAsStringAsync(ct));
            var tag = doc.RootElement.GetProperty("tag_name").GetString();
            var latest = tag?.TrimStart('v');
            // Semver compare: only a strictly newer release is an
            // update (was string equality vs default 1.0.0, so it
            // always "updated" to an older MSI).
            if (latest == null ||
                !Version.TryParse(latest, out var latestV) ||
                !Version.TryParse(CurrentVersion, out var currentV) ||
                latestV <= currentV) return null;
            if (!doc.RootElement.TryGetProperty("assets", out var assets))
                return null;
            foreach (var asset in assets.EnumerateArray())
            {
                var name = asset.GetProperty("name").GetString() ?? "";
                if (!name.EndsWith(".msi", StringComparison.OrdinalIgnoreCase))
                    continue;
                var url = asset.GetProperty("browser_download_url")
                    .GetString() ?? "";
                var digest = asset.TryGetProperty("digest", out var d)
                    ? d.GetString()?.Replace("sha256:", "") : null;
                var size = asset.TryGetProperty("size", out var s)
                    ? s.GetInt64() : 0;
                var notes = doc.RootElement.TryGetProperty("body", out var b)
                    ? b.GetString() : null;
                return new UpdateAsset(latest, name, url, digest, size, notes);
            }
            return null;
        }
        catch
        {
            return null;
        }
    }

    /// <summary>Download → verify → launch. Progress reports
    /// (stage text, percent or -1). Throws with a plain-language
    /// message on any failure; installs nothing then.</summary>
    public static async Task DownloadVerifyAndLaunchAsync(UpdateAsset asset,
        Action<string, int> progress, CancellationToken ct = default)
    {
        if (string.IsNullOrEmpty(asset.Sha256))
            throw new InvalidOperationException(
                "发布资产缺少 SHA-256 摘要，更新未安装，请从官网手动下载安装");
        var dir = Path.Combine(Path.GetTempPath(), "flylink-update");
        Directory.CreateDirectory(dir);
        var target = Path.Combine(dir, asset.Name);
        try
        {
            progress("正在下载更新", 0);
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
                    progress("正在下载更新",
                        total > 0 ? (int)(done * 100 / total) : -1);
                }
            }
            progress("正在校验更新", -1);
            var actual = await Sha256HexAsync(target, ct);
            if (!actual.Equals(asset.Sha256,
                    StringComparison.OrdinalIgnoreCase))
                throw new InvalidOperationException(
                    "下载文件 SHA-256 与发布摘要不一致，已删除，请重试");
            var signature = AuthenticodeInfo(target);
            if (!SignatureAccepted(signature))
                throw new InvalidOperationException(
                    SignatureFailureMessage(signature));
            progress("正在启动安装", -1);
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
                        progress("正在下载更新", percent); break;
                    case "verifying":
                        progress("正在校验更新", -1); break;
                    case "installing":
                        progress("正在静默安装，应用将自动重启", -1);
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
            "HashMismatch" =>
                "签名校验未通过：文件内容与签名不一致（可能已损坏），" +
                "更新未安装，请重新下载或从官网手动安装",
            "NotSigned" =>
                "签名校验未通过：安装包没有签名，更新未安装，" +
                "请从官网手动下载安装",
            _ =>
                "签名校验未通过：无法确认安装包签名，更新未安装，" +
                "请重试或从官网手动下载安装",
        };
}
