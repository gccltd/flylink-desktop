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
    /// <summary>Display name of the last selected/connected
    /// node, persisted beside SelectedNodeId so a cold start
    /// shows the real node name at once instead of flashing
    /// 自动推荐 until the first subscription sync lands.
    /// Empty = auto-recommend / no selection. Cleared on
    /// identity switch and sign-out with the in-memory name.</summary>
    public string SelectedNodeName { get; set; } = "";
    /// <summary>Editable split rules (rule drawer). Null in an old
    /// settings file reads as the Compose default list.</summary>
    public List<SplitRule>? Rules { get; set; }
    /// <summary>其余流量（兜底）: proxy|direct.</summary>
    public string FallbackAction { get; set; } = "proxy";
    /// <summary>Update version the user tapped 稍后 on; the
    /// auto-check dialog stays silent for that version.</summary>
    public string DismissedUpdateVersion { get; set; } = "";
    /// <summary>Update version whose install demonstrably did
    /// not land (reconnect marker target still ahead of the
    /// running build, or the in-session update attempt
    /// failed). Auto-check must not re-offer it -- neither
    /// dialog nor card -- or a broken release loops forever;
    /// manual check/install stays available. Distinct from
    /// DismissedUpdateVersion (user tapped 稍后: dialog
    /// silenced, card reminder kept).</summary>
    public string FailedUpdateVersion { get; set; } = "";
    /// <summary>Reconnect marker already consumed, as
    /// "version|unixMs". The service marker lives in a
    /// SYSTEM-owned directory the GUI cannot delete; clearing
    /// goes through helper IPC, and this record is the
    /// belt-and-braces guarantee that a marker whose IPC
    /// clear failed can never auto-connect the user again
    /// after the tunnel was restored / deliberately dropped.</summary>
    public string ConsumedReconnectMarker { get; set; } = "";
    /// <summary>All consumed reconnect markers ("version|unixMs"
    /// each). Two marker copies (service + per-user) can carry
    /// different timestamps; consuming only the freshest left
    /// the older one due when its IPC clear failed. The legacy
    /// single field above is kept as the most recent entry
    /// for downgrade compatibility.</summary>
    public List<string> ConsumedReconnectMarkers { get; set; } = new();
    /// <summary>Service-marker identities whose IPC clear
    /// failed and must be retried by the state poll. Stored
    /// by identity so a retry can never delete a newer
    /// update cycle's marker, and persisted so the retry
    /// survives a GUI restart. The consumed record above is
    /// what prevents misconnect meanwhile.</summary>
    public List<string> PendingReconnectMarkerClears { get; set; } = new();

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
                loaded.SelectedNodeId ??= "";
                loaded.SelectedNodeName ??= "";
                loaded.ConsumedReconnectMarkers ??= new();
                loaded.PendingReconnectMarkerClears ??= new();
                return loaded;
            }
        }
        catch { /* corrupted settings fall back to defaults */ }
        return new();
    }

    /// <summary>Atomic file replace: write a unique temp file
    /// in the same directory, flush it to disk, then rename
    /// over the target. A crash/power cut mid-save can no
    /// longer leave a torn settings.json -- which mattered
    /// beyond preferences: the consumed-reconnect-marker
    /// record lives in settings, and a torn file silently
    /// reset it to defaults, resurrecting a due marker.
    /// Returns false on failure; callers that persist
    /// safety records must check it.</summary>
    internal static bool AtomicWriteAllText(string path, string content)
    {
        string? temp = null;
        try
        {
            var dir = Path.GetDirectoryName(path)!;
            Directory.CreateDirectory(dir);
            temp = Path.Combine(dir,
                "." + Path.GetFileName(path) + "." +
                Guid.NewGuid().ToString("N") + ".tmp");
            using (var stream = new FileStream(temp,
                       FileMode.CreateNew, FileAccess.Write,
                       FileShare.None))
            {
                var bytes = System.Text.Encoding.UTF8.GetBytes(content);
                stream.Write(bytes, 0, bytes.Length);
                stream.Flush(flushToDisk: true);
            }
            File.Move(temp, path, overwrite: true);
            temp = null;
            return true;
        }
        catch
        {
            return false;
        }
        finally
        {
            if (temp != null)
            {
                try { File.Delete(temp); } catch { }
            }
        }
    }

    public static bool Save()
    {
        Current.Language = NormalizeLanguage(Current.Language);
        Current.CloseBehavior = NormalizeCloseBehavior(Current.CloseBehavior);
        Current.SyncIntervalMinutes = NormalizeSyncInterval(Current.SyncIntervalMinutes);
        var ok = AtomicWriteAllText(FilePath,
            JsonSerializer.Serialize(Current));
        if (ok) ApplyAutoStart(Current.AutoStart);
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
