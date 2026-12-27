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
    // Single-instance guard: watchdog relaunch, MSI launch-gui,
    // the passive-install relauncher and a user double-click
    // can all fire around an update; exactly one GUI may own
    // the tray/IPC session. Later launches signal the resident
    // instance to show itself and exit.
    private static Mutex? _instanceMutex;
    private static EventWaitHandle? _showWindowEvent;
    private readonly DispatcherTimer _stateTimer = new()
        { Interval = TimeSpan.FromSeconds(5) };
    private bool _pollingState;
    private DateTimeOffset _lastHelloAttempt =
        DateTimeOffset.MinValue;

    public App()
    {
        InitializeComponent();
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        if (!string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_SELFTEST")))
            Environment.Exit(AccountSync.SrpSelfTest() && SubLinkLocal.SelfTest()
                && UpdateChecker.SelfTest() && AppState.SelfTest() ? 0 : 3);
        if (string.IsNullOrEmpty(
                Environment.GetEnvironmentVariable("FLINK_CAPTURE"))
            && !ClaimSingleInstance())
            return;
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
            _stateTimer.Tick += async (_, _) =>
                await PollEngineStateAsync();
            _stateTimer.Start();
            _ = AutoCheckUpdateAsync();
        }
    }

    private bool ClaimSingleInstance()
    {
        try
        {
            _instanceMutex = new Mutex(true,
                @"Local\FlyLinkGuiSingleInstance",
                out var createdNew);
            _showWindowEvent = new EventWaitHandle(false,
                EventResetMode.AutoReset,
                @"Local\FlyLinkGuiShowWindow");
            if (!createdNew)
            {
                _showWindowEvent.Set();
                Environment.Exit(0);
                return false;
            }
            ThreadPool.RegisterWaitForSingleObject(
                _showWindowEvent,
                (_, _) => _window?.DispatcherQueue.TryEnqueue(
                    () => _window?.ShowWindow()),
                null, Timeout.Infinite, executeOnlyOnce: false);
            return true;
        }
        catch
        {
            // A mutex failure must never block the GUI itself.
            return true;
        }
    }

    /// <summary>Keep AppState.EngineState equal to the helper's
    /// real state for the whole session (cold start, tray
    /// toggles, service restarts, tunnel drops). Pages paint
    /// from the EngineStateChanged event; before this poll the
    /// only status read was HomePage's one Loaded snapshot.
    /// Hello attempts are throttled while the service is down
    /// so the 12s pipe-open retry cannot starve user actions
    /// queued on the IPC gate.</summary>
    private async Task PollEngineStateAsync()
    {
        if (_pollingState) return;
        _pollingState = true;
        try
        {
            var ipc = MainWindow.Ipc;
            if (ipc.IsConnected)
            {
                try
                {
                    AppState.Current.ObserveEngineState(
                        await ipc.StatusAsync());
                    return;
                }
                catch
                {
                    // Stale pipe after a service restart:
                    // fall through to one fresh hello below
                    // instead of reporting ENGINE_DOWN forever
                    // on a dead session.
                }
            }
            if (DateTimeOffset.UtcNow - _lastHelloAttempt >
                TimeSpan.FromSeconds(30))
            {
                _lastHelloAttempt = DateTimeOffset.UtcNow;
                var hello = await ipc.ConnectAsync();
                AppState.Current.ObserveEngineState(
                    hello.EngineState);
            }
        }
        catch
        {
            AppState.Current.ObserveEngineState("ENGINE_DOWN");
            // Service may have just restarted: allow the next
            // tick to hello again instead of waiting 30s.
            _lastHelloAttempt = DateTimeOffset.MinValue;
        }
        finally { _pollingState = false; }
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
        // Real engine state first, before account restore: a
        // tunnel already running at cold start (service kept
        // it, previous GUI died, update relaunched us) must
        // paint as connected even when sign-in restore is
        // slow or fails.
        await PollEngineStateAsync();
        bool restored;
        try { restored = await AccountSync.RestoreAsync(); }
        catch { restored = false; }
        if (!restored)
        {
            // Keep any due reconnect marker: it is evaluated
            // again (and expires) on the next launch instead
            // of being silently dropped with the tunnel state.
            _window?.ShowLogin();
            return;
        }
        _window?.RefreshFooter();
        try
        {
            await AccountSync.SyncAsync();
            _window?.RefreshFooter();
        }
        catch
        {
            // Sync failure must not strand a live-tunnel
            // restore or bounce a signed-in user to login.
        }
        var marker = UpdateChecker.ReadDueReconnectMarker();
        if (marker != null &&
            Version.TryParse(marker.Version, out var target) &&
            Version.TryParse(UpdateChecker.CurrentVersion,
                out var current))
        {
            if (target > current)
            {
                // Install did not land (still the old build):
                // do not auto-offer the same failed version
                // again on this launch (update loop); manual
                // check in Settings remains available.
                SettingsStore.Current.DismissedUpdateVersion =
                    marker.Version;
                SettingsStore.Save();
            }
            else if (SettingsStore.Current
                         .DismissedUpdateVersion == marker.Version)
            {
                SettingsStore.Current.DismissedUpdateVersion = "";
                SettingsStore.Save();
            }
        }
        if (AppState.Current.EngineState == "CONNECTED")
        {
            // Tunnel survived / already restored: the marker
            // has done its job.
            if (marker != null)
                UpdateChecker.DeleteReconnectMarkers();
            _window?.RefreshFooter();
            return;
        }
        if (!SettingsStore.Current.AutoConnect && marker == null)
            return;
        try
        {
            var result = await GrantConnect.ConnectAsync();
            AppState.Current.ObserveEngineState(result);
            if (result == "CONNECTED" && marker != null)
                UpdateChecker.DeleteReconnectMarkers();
            // On failure the marker stays for the next launch
            // (bounded by its 60-minute freshness window)
            // instead of the pre-update state being lost.
        }
        catch { /* home page shows real state + error on tap */ }
        _window?.RefreshFooter();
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
