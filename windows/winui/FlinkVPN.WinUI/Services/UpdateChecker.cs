using System.Text.Json;

namespace FlinkVPN.WinUI.Services;

/// <summary>
/// Auto-update skeleton: checks GitHub Releases (same channel as the
/// Compose shell). Download/verify/install capsule is TODO and must
/// reuse the existing fingerprint-whitelist + MSI flow; this Draft
/// only reports availability.
/// </summary>
public static class UpdateChecker
{
    public static string CurrentVersion =>
        typeof(UpdateChecker).Assembly.GetName().Version?.ToString(3) ?? "0.0.0";

    private static readonly HttpClient Http = new()
    {
        Timeout = TimeSpan.FromSeconds(10),
    };

    public static async Task<string?> CheckLatestAsync(CancellationToken ct = default)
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
            return latest != null && latest != CurrentVersion ? latest : null;
        }
        catch
        {
            return null;
        }
    }
}
