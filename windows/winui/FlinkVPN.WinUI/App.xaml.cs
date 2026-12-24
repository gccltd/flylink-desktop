using System.IO;
using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI;

public partial class App : Application
{
    private MainWindow? _window;
    private readonly DispatcherTimer _syncTimer = new()
        { Interval = TimeSpan.FromMinutes(1) };
    private bool _syncing;

    public App()
    {
        InitializeComponent();
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        if (!string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_SELFTEST")))
            Environment.Exit(AccountSync.SrpSelfTest() && SubLinkLocal.SelfTest() ? 0 : 3);
        _window = new MainWindow();
        ApplyTheme(Environment.GetEnvironmentVariable("FLINK_CAPTURE_THEME")
            ?? SettingsStore.Current.Theme);
        _window.Activate();
        // FLINK_KEEP_HOME: CI memory probe only — stay on the
        // home page so the atlas animation runs during measuring.
        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_CAPTURE"))
            && string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_KEEP_HOME")))
            _ = RestoreSessionAsync();
        // Round11: subscription auto-sync on the settings
        // interval (30m default / 6h / 24h); checked each
        // minute against LastSync, silent on failure.
        _syncTimer.Tick += async (_, _) =>
        {
            if (_syncing || !AppState.Current.IsSignedIn) return;
            var last = AppState.Current.LastSync;
            if (last != null && DateTimeOffset.Now - last.Value <
                TimeSpan.FromMinutes(SettingsStore.Current.SyncIntervalMinutes))
                return;
            _syncing = true;
            try { await AccountSync.SyncAsync(); _window?.RefreshFooter(); }
            catch { /* next minute retries; manual refresh stays on nodes/account */ }
            finally { _syncing = false; }
        };
        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_CAPTURE")))
        {
            _syncTimer.Start();
            _ = AutoCheckUpdateAsync();
        }
    }

    private async Task AutoCheckUpdateAsync()
    {
        // Auto-check on launch + daily; toast only, install stays
        // on the settings capsule click.
        while (true)
        {
            try
            {
                var asset = await UpdateChecker.CheckLatestAsync();
                if (asset != null)
                    MainWindow.ShowToast(InfoBarSeverity.Informational,
                        $"发现新版本 {asset.Version}，在系统设置点「下载更新」静默安装。");
            }
            catch { }
            await Task.Delay(TimeSpan.FromHours(24));
        }
    }

    private async Task RestoreSessionAsync()
    {
        try
        {
            if (await AccountSync.RestoreAsync())
            {
                _window?.RefreshFooter();
                await AccountSync.SyncAsync();
                _window?.RefreshFooter();
                // Silent-update reconnect: the service wrote a
                // marker when it stopped a live tunnel to install.
                var marker = Path.Combine(
                    Environment.GetFolderPath(
                        Environment.SpecialFolder.CommonApplicationData),
                    "FlyLinkEngine", "update", "update-reconnect");
                var reconnect = File.Exists(marker);
                if (reconnect) { try { File.Delete(marker); } catch { } }
                if (SettingsStore.Current.AutoConnect || reconnect)
                {
                    try { await GrantConnect.ConnectAsync(); }
                    catch { /* home page shows real state + error on tap */ }
                    _window?.RefreshFooter();
                }
            }
            else
            {
                _window?.ShowLogin();
            }
        }
        catch
        {
            _window?.ShowLogin();
        }
    }

    public void ApplyTheme(string theme)
    {
        if (_window?.Content is FrameworkElement root)
            root.RequestedTheme = theme switch
            {
                "light" => ElementTheme.Light,
                "dark" => ElementTheme.Dark,
                _ => ElementTheme.Default,
            };
    }
}
