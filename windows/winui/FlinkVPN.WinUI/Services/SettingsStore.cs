using System.Text.Json;
using System.Text.Json.Serialization;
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
    public string Language { get; set; } = "zh"; // zh|en
    public string Mode { get; set; } = "auto";
    /// <summary>Auto subscription sync interval (Yi round11):
    /// 30 minutes (default) / 6 hours / 24 hours.</summary>
    public int SyncIntervalMinutes { get; set; } = 30;
    public string SelectedNodeId { get; set; } = "";
    /// <summary>Editable split rules (rule drawer). Null in an old
    /// settings file reads as the Compose default list.</summary>
    public List<SplitRule>? Rules { get; set; }
    /// <summary>其余流量（兜底）: proxy|direct.</summary>
    public string FallbackAction { get; set; } = "proxy";
    /// <summary>Update version the user tapped 稍后 on; the
    /// auto-check dialog stays silent for that version.</summary>
    public string DismissedUpdateVersion { get; set; } = "";

    [JsonIgnore]
    public List<SplitRule> EffectiveRules =>
        Rules is { Count: > 0 } ? Rules : SplitRules.DefaultRules();
}

public static class SettingsStore
{
    private static string Dir => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "FlinkVPN", "winui");
    private static string FilePath => Path.Combine(Dir, "settings.json");
    public static ShellSettings Current { get; private set; } = Load();

    // Last language subscribers were told about; Save() compares
    // against it so a language change made through any path
    // (login-page toggle, settings selector) raises the event
    // exactly once.
    private static string _announcedLanguage = Current.Language;

    /// <summary>Raised after the UI language changes (already
    /// applied to <see cref="Current"/> and persisted best-effort).
    /// Pages re-apply their strings from <see cref="Tr"/>.</summary>
    public static event Action? LanguageChanged;

    public static bool IsEnglish => Current.Language == "en";

    /// <summary>Effective dark for code-drawn colours: explicit
    /// dark, or system + Windows app theme dark.</summary>
    public static bool IsDark => (Environment.GetEnvironmentVariable("FLINK_CAPTURE_THEME") ?? Current.Theme) switch
    {
        "dark" => true,
        "light" => false,
        _ => Microsoft.Win32.Registry.GetValue(
            @"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
            "AppsUseLightTheme", 1) is int v && v == 0,
    };

    /// <summary>Pick the string for the current UI language
    /// (Compose I18n.tr parity).</summary>
    public static string Tr(string zh, string en) => IsEnglish ? en : zh;

    /// <summary>Switch UI language, persist it, and notify
    /// subscribers. Returns false only when persisting failed;
    /// the in-memory switch still applies for this run.</summary>
    public static bool SetLanguage(string language)
    {
        Current.Language = NormalizeLanguage(language);
        return Save();
    }

    public static int NormalizeSyncInterval(int minutes) =>
        minutes is 360 or 1440 ? minutes : 30;

    private static string NormalizeLanguage(string? language) =>
        language == "en" ? "en" : "zh";

    // Default close behavior is minimize-to-tray; only an
    // explicit "exit" choice exits. Old/corrupt values (incl.
    // settings saved by v0.2.1, which dropped the field) read
    // back as tray.
    public static string NormalizeCloseBehavior(string? value) =>
        value == "exit" ? "exit" : "tray";

    private static ShellSettings Load()
    {
        try
        {
            if (File.Exists(FilePath))
            {
                var loaded = JsonSerializer.Deserialize<ShellSettings>(
                    File.ReadAllText(FilePath)) ?? new();
                loaded.Language = NormalizeLanguage(loaded.Language);
                loaded.CloseBehavior = NormalizeCloseBehavior(loaded.CloseBehavior);
                loaded.SyncIntervalMinutes = NormalizeSyncInterval(loaded.SyncIntervalMinutes);
                return loaded;
            }
        }
        catch { /* corrupted settings fall back to defaults */ }
        return new();
    }

    public static bool Save()
    {
        Current.Language = NormalizeLanguage(Current.Language);
        Current.CloseBehavior = NormalizeCloseBehavior(Current.CloseBehavior);
        Current.SyncIntervalMinutes = NormalizeSyncInterval(Current.SyncIntervalMinutes);
        var ok = true;
        try
        {
            Directory.CreateDirectory(Dir);
            File.WriteAllText(FilePath, JsonSerializer.Serialize(Current));
            ApplyAutoStart(Current.AutoStart);
        }
        catch { ok = false; }
        if (_announcedLanguage != Current.Language)
        {
            _announcedLanguage = Current.Language;
            LanguageChanged?.Invoke();
        }
        return ok;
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
