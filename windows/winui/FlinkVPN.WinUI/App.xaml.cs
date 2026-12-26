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
            Environment.Exit(AccountSync.SrpSelfTest() && SubLinkLocal.SelfTest()
                && UpdateChecker.SelfTest() ? 0 : 3);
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
        // Auto-check on launch + every 6 hours (v0.2.7; was
        // daily); dialog/card only, install stays on the user
        // click. A failed auto-check stays silent here -- the
        // settings page surfaces 检查失败，点击重试 -- and is
        // never reported as "already the latest".
        while (true)
        {
            try
            {
                var result = await UpdateChecker.CheckAsync();
                if (result.State ==
                        UpdateChecker.UpdateCheckState.Available &&
                    result.Asset != null && _window != null)
                    await _window.OfferUpdateAsync(result.Asset,
                        manual: false);
            }
            catch { }
            await Task.Delay(TimeSpan.FromHours(6));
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
