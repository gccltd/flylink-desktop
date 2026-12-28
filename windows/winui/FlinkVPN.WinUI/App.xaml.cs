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
    private bool _checkingUnread;
    private DateTimeOffset _lastUnreadCheck =
        DateTimeOffset.MinValue;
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
                && UpdateChecker.SelfTest() && AppState.SelfTest()
                && GrantConnect.SelfTest() ? 0 : 3);
        if (string.IsNullOrEmpty(
                Environment.GetEnvironmentVariable("FLINK_CAPTURE"))
            && !ClaimSingleInstance())
            return;
        // Failed-version suppression from any due reconnect
        // marker, synchronously before RestoreSession and
        // the auto-check race each other: an install that did
        // not land must not be auto-offered again this launch.
        if (string.IsNullOrEmpty(
                Environment.GetEnvironmentVariable("FLINK_CAPTURE")))
            UpdateChecker.ApplyUpdateOutcomeSuppression();
        // Arm the restore gate before the window is clickable:
        // connect queues behind restore+sync (恢复中) instead of
        // racing a half-restored identity.
        if (string.IsNullOrEmpty(
                Environment.GetEnvironmentVariable("FLINK_CAPTURE"))
            && string.IsNullOrEmpty(
                Environment.GetEnvironmentVariable("FLINK_KEEP_HOME")))
            AccountSync.BeginRestoreGate();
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
            // Unread-count poll rides the same 1-minute timer,
            // throttled to 5 minutes inside CheckUnreadAsync;
            // independent of the sync interval below.
            _ = CheckUnreadAsync();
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
                // Resident may have died between our mutex
                // check and the signal (update kill-gui race):
                // exiting then would leave no GUI at all.
                // Give it a moment, then try to take over;
                // an abandoned mutex means we now own it.
                Thread.Sleep(500);
                bool tookOver;
                try
                {
                    tookOver = _instanceMutex.WaitOne(0);
                }
                catch (AbandonedMutexException)
                {
                    tookOver = true;
                }
                if (!tookOver)
                {
                    Environment.Exit(0);
                    return false;
                }
            }
            ThreadPool.RegisterWaitForSingleObject(
                _showWindowEvent,
                (_, _) => _window?.DispatcherQueue.TryEnqueue(
                    () => _window?.ShowWindow()),
                null, Timeout.Infinite, executeOnlyOnce: false);
            return true;
        }
        catch (AbandonedMutexException)
        {
            // Previous GUI was killed holding the mutex; the
            // constructor handed ownership to us. We are the
            // resident instance.
            try
            {
                if (_instanceMutex == null)
                {
                    _instanceMutex = new Mutex(false,
                        @"Local\FlyLinkGuiSingleInstance");
                    try { _instanceMutex.WaitOne(0); }
                    catch (AbandonedMutexException) { }
                }
                _showWindowEvent ??= new EventWaitHandle(false,
                    EventResetMode.AutoReset,
                    @"Local\FlyLinkGuiShowWindow");
                ThreadPool.RegisterWaitForSingleObject(
                    _showWindowEvent,
                    (_, _) => _window?.DispatcherQueue.TryEnqueue(
                        () => _window?.ShowWindow()),
                    null, Timeout.Infinite, executeOnlyOnce: false);
            }
            catch { /* show-window signal is best effort */ }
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
                    await UpdateChecker
                        .RetryPendingMarkerClearAsync();
                    return;
                }
                catch (IpcException ex)
                    when (ex.Code == "IPC_TIMEOUT")
                {
                    // Helper busy under the manager lock, pipe
                    // kept: keep the last known state instead
                    // of painting ENGINE_DOWN over a live
                    // tunnel; the next poll drains the late
                    // frame and converges.
                    return;
                }
                catch
                {
                    // Stale pipe after a service restart:
                    // fall through to the throttled hello
                    // below instead of reporting ENGINE_DOWN
                    // forever on a dead session.
                }
            }
            if (!EngineIpcClient.HelloAttemptDue(
                    _lastHelloAttempt, DateTimeOffset.UtcNow))
            {
                // Throttled: we only reach here when not
                // connected or the status read just failed,
                // so ENGINE_DOWN is the honest state; report
                // it without holding the IPC gate on another
                // 12s pipe-open retry.
                AppState.Current.ObserveEngineState(
                    "ENGINE_DOWN");
                return;
            }
            _lastHelloAttempt = DateTimeOffset.UtcNow;
            // EnsureConnected rechecks inside the IPC gate:
            // if a user action connected while this poll was
            // queued, it only reads status instead of tearing
            // down the live session (and tunnel) with a
            // fresh hello.
            var hello = await ipc.EnsureConnectedAsync();
            AppState.Current.ObserveEngineState(
                hello.EngineState);
            await UpdateChecker.RetryPendingMarkerClearAsync();
        }
        catch (IpcException ex) when (ex.Code == "IPC_TIMEOUT")
        {
            // Busy helper: last known state stands (see above).
        }
        catch
        {
            AppState.Current.ObserveEngineState("ENGINE_DOWN");
            // Deliberately do NOT reset _lastHelloAttempt:
            // resetting on failure defeated the 30s throttle
            // and let a down service hold the IPC gate with a
            // 12s hello retry every 5s tick, starving user
            // actions queued behind it. Recovery is at most
            // one throttle interval late.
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

    /// <summary>Unread-count check, throttled to once per
    /// 5 minutes (attempts count, so a failing backend is not
    /// hammered every minute). RefreshUnreadCountAsync itself
    /// is silent and keeps the last count on failure; this
    /// only repaints the footer dot/tooltip afterwards.</summary>
    internal async Task CheckUnreadAsync(bool force = false)
    {
        // A forced check (login/restore just landed) waits out
        // an in-flight poll for the previous identity instead
        // of being dropped and delayed a full throttle window.
        for (var waited = 0; _checkingUnread && force &&
                waited < 300; waited++)
            await Task.Delay(200);
        if (_checkingUnread || !AppState.Current.IsSignedIn)
            return;
        if (!force && DateTimeOffset.Now - _lastUnreadCheck <
                TimeSpan.FromMinutes(5))
            return;
        _checkingUnread = true;
        _lastUnreadCheck = DateTimeOffset.Now;
        try
        {
            await AccountSync.RefreshUnreadCountAsync();
            _window?.RefreshFooter();
        }
        catch { /* RefreshUnreadCountAsync never throws */ }
        finally { _checkingUnread = false; }
    }

    private async Task RestoreSessionAsync()
    {
        // Real engine state first, before account restore: a
        // tunnel already running at cold start (service kept
        // it, previous GUI died, update relaunched us) must
        // paint as connected even when sign-in restore is
        // slow or fails.
        bool restored;
        try
        {
            await PollEngineStateAsync();
            try { restored = await AccountSync.RestoreAsync(); }
            catch { restored = false; }
            if (!restored)
            {
                // Network/service failure keeps the saved
                // sign-in: say so plainly instead of implying
                // expiry. True expiry and no-session stay quiet
                // on the login page (restore button / fresh
                // sign-in there).
                if (AccountSync.LastRestoreFailure ==
                        AccountSync.RestoreFailure.Network)
                    MainWindow.ShowToast(
                        Microsoft.UI.Xaml.Controls
                            .InfoBarSeverity.Warning,
                        SettingsStore.Tr(
                            "网络连接失败，登录状态已保留，联网后点“恢复登录”重试。",
                            "Network connection failed. Your sign-in is kept; tap Restore sign-in once you are back online."));
                else if (AccountSync.LastRestoreFailure ==
                        AccountSync.RestoreFailure.Service)
                    MainWindow.ShowToast(
                        Microsoft.UI.Xaml.Controls
                            .InfoBarSeverity.Warning,
                        SettingsStore.Tr(
                            "服务暂时不可用或操作太频繁，登录状态已保留，请稍后点“恢复登录”重试。",
                            "The service is temporarily unavailable or rate-limited. Your sign-in is kept; tap Restore sign-in again later."));
                // Superseded: the user signed out or signed in
                // as someone else while restore was in flight.
                // Bouncing a now-signed-in user to the login
                // page would be wrong; a signed-out user still
                // lands there.
                if (AccountSync.LastRestoreFailure ==
                        AccountSync.RestoreFailure.Superseded &&
                    AppState.Current.IsSignedIn)
                {
                    _window?.RefreshFooter();
                    return;
                }
                // Keep any due reconnect marker: it is evaluated
                // again (and expires) on the next launch instead
                // of being silently dropped with the tunnel state.
                _window?.ShowLogin();
                return;
            }
            _window?.RefreshFooter();
            // Cold-start restore landed: query unread at once
            // instead of waiting for the first timer tick.
            _ = CheckUnreadAsync(force: true);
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
        }
        finally
        {
            // Gate covers restore+sync only: complete it before
            // the auto-connect below so that path (and any user
            // connect queued behind us) proceeds.
            AccountSync.CompleteRestoreGate();
        }
        var marker = UpdateChecker.ReadDueReconnectMarker();
        // Failed-version suppression was already applied
        // synchronously in OnLaunched, before the auto-check
        // could offer the failed version again.
        if (AppState.Current.EngineState == "CONNECTED")
        {
            // Tunnel survived / already restored: the marker
            // has done its job. Consume it locally and clear
            // the service copy over IPC (the GUI cannot delete
            // the SYSTEM-owned file; a failed clear is retried
            // by the state poll and the consumed record blocks
            // any misconnect meanwhile).
            if (marker != null)
                await UpdateChecker.ClearReconnectMarkersAsync();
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
                await UpdateChecker.ClearReconnectMarkersAsync();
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
