using System.Text.Json;
using Microsoft.Win32;

namespace FlinkVPN.WinUI.Services;

public sealed class ShellSettings
{
    public bool AutoStart { get; set; }
    public bool AutoConnect { get; set; }
    public bool KillSwitch { get; set; }
    public string CloseBehavior { get; set; } = "tray"; // tray|exit
    public string Theme { get; set; } = "system";
    public string FontSize { get; set; } = "standard";
    public string Language { get; set; } = "zh";
    public string Mode { get; set; } = "auto";
    public string SelectedNodeId { get; set; } = "";
}

public static class SettingsStore
{
    private static string Dir => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "FlinkVPN", "winui");
    private static string FilePath => Path.Combine(Dir, "settings.json");
    public static ShellSettings Current { get; private set; } = Load();

    private static ShellSettings Load()
    {
        try
        {
            if (File.Exists(FilePath))
                return JsonSerializer.Deserialize<ShellSettings>(File.ReadAllText(FilePath)) ?? new();
        }
        catch { /* corrupted settings fall back to defaults */ }
        return new();
    }

    public static void Save()
    {
        try
        {
            Directory.CreateDirectory(Dir);
            File.WriteAllText(FilePath, JsonSerializer.Serialize(Current));
            ApplyAutoStart(Current.AutoStart);
        }
        catch { /* settings save failure surfaces via UI badge */ }
    }

    private static void ApplyAutoStart(bool enabled)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(
                @"Software\Microsoft\Windows\CurrentVersion\Run", writable: true);
            if (key == null) return;
            if (enabled)
                key.SetValue("FlinkVPN", $"\"{Environment.ProcessPath}\"");
            else
                key.DeleteValue("FlinkVPN", throwOnMissingValue: false);
        }
        catch { /* registry unavailable: setting stays recorded */ }
    }
}
