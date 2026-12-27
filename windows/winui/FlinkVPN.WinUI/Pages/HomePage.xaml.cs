using System.Net;
using System.Net.Http;
using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Media.Animation;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class HomePage : Page
{
    private bool _connected;
    private bool _languageSubscribed;
    private bool _stateSubscribed;
    private bool _appliedOnce;
    private bool _refreshingStatus;
    private bool _isLoaded;
    private string _engineState = "DISCONNECTED";
    // Exit-IP card state, kept language-neutral so a language
    // switch re-renders it without re-probing: kind is
    // disconnected|loading|ok|failed, reason is a key mapped
    // to text in ExitIpReasonText.
    private string _exitIpKind = "disconnected";
    private string _exitIpReasonKey = "no-response";
    private ulong _lastRx, _lastTx;
    private bool _hasSample;
    private int _exitIpGen;
    private string? _latencyProbeKey;
    // Round19 exit-IP root cause: the old probe was serial
    // (4 endpoints x 5s x 4 rounds = ~95s of 获取中) over the
    // default handler, which (a) honours the Windows system
    // proxy - a leftover Clash proxy pointing at a dead port
    // fails every request - and (b) may sit on a black-holed
    // IPv6 route while the TUN is IPv4. Now: all endpoints
    // race in parallel over two routes (direct, bypassing the
    // system proxy so the TUN captures it; and system-proxy),
    // sockets forced to IPv4, 6s per probe, 3 rounds. The
    // failure reason shown comes from the direct leg: with a
    // dead proxy configured, every system-leg probe fails
    // "refused" instantly and used to win the majority vote,
    // masking why the direct (tunnel) leg really failed
    // (v0.2.10 lucky acceptance: 获取失败：连接被拒绝 under a
    // dead proxy while the tunnel itself was healthy).
    private static readonly HttpClient _httpDirect = MakeHttp(false);
    private static readonly HttpClient _httpSystem = MakeHttp(true);
    private static HttpClient MakeHttp(bool useProxy)
    {
        var handler = new SocketsHttpHandler
        {
            UseProxy = useProxy,
            ConnectTimeout = TimeSpan.FromSeconds(6),
            ConnectCallback = ConnectIPv4Async,
            // A pooled connection opened before the tunnel came
            // up (or on the previous node) must not poison
            // probes after a reconnect.
            PooledConnectionLifetime = TimeSpan.FromMinutes(1),
        };
        var http = new HttpClient(handler)
            { Timeout = TimeSpan.FromSeconds(8) };
        http.DefaultRequestHeaders.UserAgent.ParseAdd(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) FlinkVPN-WinUI");
        http.DefaultRequestHeaders.Accept.ParseAdd("text/plain");
        return http;
    }
    private static async ValueTask<System.IO.Stream> ConnectIPv4Async(
        SocketsHttpConnectionContext ctx, CancellationToken ct)
    {
        var addrs = await Dns.GetHostAddressesAsync(
            ctx.DnsEndPoint.Host, ct);
        Exception? last = null;
        foreach (var addr in addrs.Where(a =>
                     a.AddressFamily ==
                     System.Net.Sockets.AddressFamily.InterNetwork))
        {
            var socket = new System.Net.Sockets.Socket(
                System.Net.Sockets.AddressFamily.InterNetwork,
                System.Net.Sockets.SocketType.Stream,
                System.Net.Sockets.ProtocolType.Tcp)
                { NoDelay = true };
            try
            {
                await socket.ConnectAsync(
                    new IPEndPoint(addr, ctx.DnsEndPoint.Port), ct);
                return new System.Net.Sockets.NetworkStream(
                    socket, ownsSocket: true);
            }
            catch (Exception ex) { last = ex; socket.Dispose(); }
        }
        throw last ?? new HttpRequestException(
            $"no IPv4 address for {ctx.DnsEndPoint.Host}");
    }
    private readonly DispatcherTimer _tick = new()
        { Interval = TimeSpan.FromSeconds(1) };
    public HomePage()
    {
        InitializeComponent();
        UpCurve.CurveColor = Windows.UI.Color.FromArgb(255, 0xA3, 0x5C, 0xFF);
        _tick.Tick += async (_, _) =>
        {
            if (_connected)
            {
                StatusTimer.Text = AppState.Current.ConnectedDurationText;
                await SampleTrafficAsync();
            }
            // External state changes arrive via
            // AppState.EngineStateChanged (App-level helper
            // poll + every connect/disconnect receipt).
        };
        ApplyLanguage();
        Loaded += async (_, _) =>
        {
            _isLoaded = true;
            if (!_languageSubscribed)
            {
                _languageSubscribed = true;
                SettingsStore.LanguageChanged += ApplyLanguage;
            }
            ApplyLanguage();
            if (!_stateSubscribed)
            {
                _stateSubscribed = true;
                AppState.Current.EngineStateChanged +=
                    OnEngineStateChanged;
            }
            // Paint the already-observed state first (cold
            // start: RestoreSession may have connected before
            // this page loaded), then verify against helper.
            ApplyState(AppState.Current.EngineState);
            await RefreshStatusAsync(); _tick.Start();
        };
        Unloaded += (_, _) =>
        {
            _tick.Stop();
            if (_stateSubscribed)
            {
                _stateSubscribed = false;
                AppState.Current.EngineStateChanged -=
                    OnEngineStateChanged;
            }
            if (!_languageSubscribed) return;
            _languageSubscribed = false;
            SettingsStore.LanguageChanged -= ApplyLanguage;
        };
    }

    private static string Tr(string zh, string en) =>
        SettingsStore.Tr(zh, en);

    /// <summary>Re-apply every visible string in the current UI
    /// language, including the dynamic status/node/traffic/exit
    /// -IP text, so switching language takes effect at once.</summary>
    private void ApplyLanguage()
    {
        HomeTitle.Text = Tr("首页", "Home");
        HomeSubtitle.Text = Tr("安全、快速、稳定地连接全球网络",
            "Secure, fast, reliable access to the global network");
        SwitchNodeButton.Content = Tr("切换节点 ›", "Switch node ›");
        ToolTipService.SetToolTip(SwitchNodeIconButton,
            Tr("切换节点", "Switch node"));
        DownSpeedLabel.Text = Tr("下载速度", "Download speed");
        UpSpeedLabel.Text = Tr("上传速度", "Upload speed");
        ConnInfoLabel.Text = Tr("连接信息", "Connection");
        ProtoLabel.Text = Tr("协议", "Protocol");
        LatencyLabel.Text = Tr("延迟", "Latency");
        RemainingLabel.Text = Tr("剩余", "Remaining");
        ExitIpLabel.Text = Tr("出口 IP", "Exit IP");
        ToolTipService.SetToolTip(CopyIpButton,
            Tr("复制出口 IP", "Copy exit IP"));
        ExitIpRetry.Content = Tr("重试", "Retry");
        ModeLabel.Text = Tr("分流模式", "Routing mode");
        ModeGlobalItem.Content = Tr("全局模式", "Global");
        ModeRuleItem.Content = Tr("规则模式", "Rules");
        ModeAutoItem.Content = Tr("自动分流", "Auto routing");
        AutoReconnectLabel.Text = Tr("自动重连", "Auto-reconnect");
        AutoReconnectSub.Text = Tr("启动后自动连接",
            "Connect automatically on startup");
        if (!_isLoaded)
        {
            // Pre-Loaded defaults so an English UI never flashes
            // the XAML Chinese placeholders; Loaded re-renders
            // everything from live state.
            StatusCapsuleText.Text = StatusText(_engineState);
            NodeText.Text = AppState.Current.SelectedNodeName;
            NodeSub.Text = Tr("已选择", "Selected");
            DownTotal.Text = Tr($"总下载 {FmtBytes(0)}",
                $"Total downloaded {FmtBytes(0)}");
            UpTotal.Text = Tr($"总上传 {FmtBytes(0)}",
                $"Total uploaded {FmtBytes(0)}");
            RenderExitIpText();
            return;
        }
        // Dynamic text: re-render from current state (no
        // re-probe, no speed/curve reset).
        ApplyAccount();
        StatusCapsuleText.Text = _powerBusy
            ? _connected ? Tr("断开中…", "Disconnecting…")
                         : Tr("连接中…", "Connecting…")
            : StatusText(_engineState);
        DownTotal.Text = Tr($"总下载 {FmtBytes(_lastRx)}",
            $"Total downloaded {FmtBytes(_lastRx)}");
        UpTotal.Text = Tr($"总上传 {FmtBytes(_lastTx)}",
            $"Total uploaded {FmtBytes(_lastTx)}");
        RenderExitIpText();
    }

    private static string StatusText(string state) => state switch
    {
        "CONNECTED" => Tr("已连接", "Connected"),
        "BUSY" => Tr("连接中…", "Connecting…"),
        "DISCONNECTED" => Tr("未连接", "Not connected"),
        "ENGINE_DOWN" => Tr("引擎服务未运行",
            "Engine service not running"),
        _ => Tr("状态未知", "Status unknown"),
    };

    /// <summary>Latency values come from the probe service as
    /// measured ms or a Chinese state word; map the state words
    /// for display (node names/regions stay as served).</summary>
    private static string LocalizeLatency(string? latency) =>
        latency switch
        {
            "测试中" => Tr("测试中", "Testing…"),
            "超时" => Tr("超时", "Timed out"),
            null or "" => "—",
            _ => latency,
        };

    private void RenderExitIpText()
    {
        switch (_exitIpKind)
        {
            case "loading":
                ExitIpText.Text = Tr("获取中…", "Looking up…");
                ExitIpSub.Text = Tr("正在查询真实出口",
                    "Checking your actual exit address");
                break;
            case "failed":
                ExitIpText.Text = Tr("获取失败", "Lookup failed");
                ExitIpSub.Text = Tr("查询失败：", "Lookup failed: ")
                    + ExitIpReasonText(_exitIpReasonKey);
                break;
            case "ok":
                // ExitIpText holds the IP itself; only the
                // fallback sub-line is local text.
                var node = AppState.Current.Nodes.FirstOrDefault(
                    n => n.Id == AppState.Current.SelectedNodeId);
                ExitIpSub.Text = node != null
                    ? node.DisplayName
                    : Tr("真实出口", "Actual exit address");
                break;
            default:
                ExitIpText.Text = Tr("未连接", "Not connected");
                ExitIpSub.Text = Tr("连接后显示真实出口",
                    "Your exit address appears once connected");
                break;
        }
    }

    private static string ExitIpReasonText(string key) => key switch
    {
        "bad-content" => Tr("返回内容异常", "unexpected response"),
        "timeout" => Tr("连接超时", "connection timed out"),
        "dns" => Tr("DNS 解析失败", "DNS lookup failed"),
        "refused" => Tr("连接被拒绝", "connection refused"),
        "unreachable" => Tr("网络不可达", "network unreachable"),
        "request-failed" => Tr("网络请求失败", "network request failed"),
        _ => Tr("查询无响应", "no response"),
    };
    private void ApplyAccount()
    {
        var s = AppState.Current;
        var node = s.Nodes.FirstOrDefault(n => n.Id == s.SelectedNodeId);
        NodeText.Text = node?.DisplayName
            ?? (s.SelectedNodeName == "自动推荐"
                ? Tr("自动推荐", "Auto (recommended)")
                : s.SelectedNodeName);
        NodeSub.Text = string.IsNullOrEmpty(s.SelectedProtocol)
            ? Tr("已选择", "Selected")
            : $"{s.SelectedProtocol} · {Tr("已选择", "Selected")}";
        NodeFlag.Code = node?.Flag ?? node?.Region;
        TrafficText.Inlines.Clear();
        if (s.TotalGb > 0)
        {
            
            TrafficText.Inlines.Add(new Run
            {
                Text = $"{s.RemainingGb:0.00} GB",
                FontSize = 18,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Foreground = new SolidColorBrush(
                    Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF)),
            });
            TrafficText.Inlines.Add(new Run { Text = $" / {s.TotalGb:0.00} GB" });
        }
        else TrafficText.Inlines.Add(new Run { Text = "—" });
        TrafficBar.Value = s.TotalGb > 0 ? s.RemainingGb / s.TotalGb * 100 : 0;
        LatencyText.Text = node == null ? "— ms"
            : LocalizeLatency(node.Latency);
        PaintLatency(node?.Latency);
        LatencyText2.Text = LocalizeLatency(node?.Latency);
        EnsureLatency(node);
        ProtoText.Text = string.IsNullOrEmpty(s.SelectedProtocol) ? "—" : s.SelectedProtocol.ToUpperInvariant();
        AutoReconnectToggle.IsOn = SettingsStore.Current.AutoConnect;
        AutoReconnectState.Text = SettingsStore.Current.AutoConnect
            ? Tr("当前：已开启", "Currently: On")
            : Tr("当前：未开启", "Currently: Off");
        PaintMode();
    }
    // Home latency must be a real measured ms, not "—":
    // probe the selected node once per selection/connection
    // when no measured value exists yet (Yi).
    private void EnsureLatency(AppState.NodeItem? node)
    {
        if (node == null || string.IsNullOrEmpty(node.Host)) return;
        if (node.Latency?.EndsWith(" ms") == true) return;
        var key = node.Id + "|" + _connected;
        if (_latencyProbeKey == key) return;
        _latencyProbeKey = key;
        LatencyText.Text = Tr("测试中", "Testing…");
        _ = Task.Run(async () =>
        {
            var result = await LatencyProbe.ProbeNodeAsync(node);
            DispatcherQueue.TryEnqueue(() =>
            {
                if (AppState.Current.SelectedNodeId != node.Id) return;
                LatencyText.Text = LocalizeLatency(result);
                LatencyText2.Text = LocalizeLatency(result);
                PaintLatency(result);
            });
        });
    }
    private void OnEngineStateChanged(string state)
    {
        // ObserveEngineState can fire from async continuations
        // off the UI thread; marshal before touching controls.
        // While the power button is busy its own handler owns
        // the capsule and repaints from AppState in finally.
        DispatcherQueue.TryEnqueue(() =>
        {
            if (_isLoaded && !_powerBusy) ApplyState(state);
        });
    }

    private async Task RefreshStatusAsync(bool quiet = false)
    {
        if (!string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_CAPTURE")))
        { ApplyState(AppState.Current.EngineState); return; }
        if (_refreshingStatus) return;
        _refreshingStatus = true;
        try
        {
            string state;
            try
            {
                state = MainWindow.Ipc.IsConnected
                    ? await MainWindow.Ipc.StatusAsync()
                    : (await MainWindow.Ipc
                        .EnsureConnectedAsync()).EngineState;
            }
            catch (IpcException ex)
                when (ex.Code == "IPC_TIMEOUT")
            {
                // Helper busy (status queued behind start/stop
                // under the manager lock), pipe kept: keep
                // the last known state; do not hello over a
                // live session or paint ENGINE_DOWN.
                ApplyState(AppState.Current.EngineState);
                return;
            }
            catch
            {
                // Stale pipe after a service restart: IsConnected
                // can still read true on a dead session. One
                // fresh hello distinguishes "service back, state
                // X" from genuinely down.
                // EnsureConnected, not a forced hello: a
                // queued forced reconnect could tear down a
                // session (and tunnel) another caller just
                // established.
                state = (await MainWindow.Ipc
                    .EnsureConnectedAsync()).EngineState;
            }
            ApplyState(state);
        }
        catch (Exception ex)
        {
            ApplyState("ENGINE_DOWN");
            if (!quiet)
                ShowInfo(InfoBarSeverity.Warning, ex.Message);
        }
        finally { _refreshingStatus = false; }
    }
    private void ApplyState(string state)
    {
        // Idempotent: the poll, the state-change event and the
        // power handler can all deliver the same state; only a
        // real transition repaints / re-probes exit IP. The
        // event fired by ObserveEngineState below re-enters
        // here via the dispatcher and lands on this guard.
        if (_appliedOnce && state == _engineState) return;
        _appliedOnce = true;
        AppState.Current.ObserveEngineState(state);
        _connected = state == "CONNECTED";
        _engineState = state;
        StatusCapsuleText.Text = StatusText(state);
        StatusDot.Fill = new SolidColorBrush(_connected
            ? Windows.UI.Color.FromArgb(255, 0x16, 0xA7, 0x79)
            : state == "BUSY"
                ? Windows.UI.Color.FromArgb(255, 0xD9, 0x7A, 0x06)
                : Windows.UI.Color.FromArgb(255, 0x89, 0x93, 0xA3));
        StatusTimer.Text = _connected
            ? AppState.Current.ConnectedDurationText : "";
        // Yi 2026-12-24: blue while disconnected/connecting,
        // green once connected (halo + ring follow).
        var (top, bottom, halo) = _connected
            ? (Windows.UI.Color.FromArgb(255, 0x2E, 0xD3, 0xA3),
               Windows.UI.Color.FromArgb(255, 0x0E, 0x9F, 0x6E),
               Windows.UI.Color.FromArgb(0x99, 0x2E, 0xD3, 0xA3))
            : (Windows.UI.Color.FromArgb(255, 0x3D, 0x9B, 0xFF),
               Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF),
               Windows.UI.Color.FromArgb(0x99, 0x7F, 0xB8, 0xFF));
        PowerButton.Background = new LinearGradientBrush
        {
            StartPoint = new Windows.Foundation.Point(0, 0),
            EndPoint = new Windows.Foundation.Point(0, 1),
            GradientStops =
            {
                new GradientStop { Color = top, Offset = 0 },
                new GradientStop { Color = bottom, Offset = 1 },
            },
        };
        PowerHalo.Fill = new RadialGradientBrush
        {
            GradientStops =
            {
                new GradientStop { Color = halo, Offset = 0 },
                new GradientStop
                {
                    Color = Windows.UI.Color.FromArgb(0,
                        halo.R, halo.G, halo.B),
                    Offset = 1,
                },
            },
        };
        PowerRing.Stroke = new SolidColorBrush(_connected
            ? Windows.UI.Color.FromArgb(255, 0x9F, 0xE3, 0xC8)
            : Windows.UI.Color.FromArgb(255, 0xB9, 0xD4, 0xF5));
        StartBreathing(_connected);
        if (_connected)
            EnsureLatency(AppState.Current.Nodes.FirstOrDefault(
                n => n.Id == AppState.Current.SelectedNodeId));
        MainWindow.Instance?.RefreshFooter();
        if (_connected) _ = RefreshExitIpAsync();
        else { _exitIpGen++; _exitIpKind = "disconnected"; RenderExitIpText(); ExitIpRetry.Visibility = Visibility.Collapsed; _hasSample = false; DownCurve.Clear(); UpCurve.Clear(); SetSpeed(DownSpeed, 0); SetSpeed(UpSpeed, 0); }
        PowerButton.BorderBrush = new SolidColorBrush(_connected
            ? Windows.UI.Color.FromArgb(255, 0xD9, 0xF7, 0xEA)
            : Windows.UI.Color.FromArgb(255, 0xEA, 0xF4, 0xFF));
    }

    // Power halo breathing: ~2.8s soft cycle (opacity + scale,
    // auto-reverse), stronger when connected, faint when not.
    // Two lightweight property animations; hover/press feedback
    // on the button itself is untouched.
    private void StartBreathing(bool connected)
    {
        // Official Windows Composition key-frame animations
        // (compositor thread) instead of XAML Storyboard.
        foreach (var (el, from, to, scaleTo) in new[]
        {
            (PowerHalo as UIElement, connected ? 0.55f : 0.22f,
                connected ? 1.0f : 0.45f, connected ? 1.13f : 1.05f),
            (PowerRing as UIElement, connected ? 0.45f : 0.3f,
                connected ? 0.95f : 0.55f, connected ? 1.045f : 1.02f),
        })
        {
            var visual = ElementCompositionPreview.GetElementVisual(el);
            visual.CenterPoint = new System.Numerics.Vector3(
                (float)((FrameworkElement)el).ActualWidth / 2,
                (float)((FrameworkElement)el).ActualHeight / 2, 0);
            var c = visual.Compositor;
            var opacity = c.CreateScalarKeyFrameAnimation();
            opacity.InsertKeyFrame(0, from);
            opacity.InsertKeyFrame(1, to);
            opacity.Duration = TimeSpan.FromMilliseconds(1400);
            opacity.IterationBehavior =
                AnimationIterationBehavior.Forever;
            opacity.Direction = AnimationDirection.Alternate;
            visual.StartAnimation("Opacity", opacity);
            var scale = c.CreateVector3KeyFrameAnimation();
            scale.InsertKeyFrame(0, System.Numerics.Vector3.One);
            scale.InsertKeyFrame(1,
                new System.Numerics.Vector3(scaleTo, scaleTo, 1));
            scale.Duration = TimeSpan.FromMilliseconds(1400);
            scale.IterationBehavior =
                AnimationIterationBehavior.Forever;
            scale.Direction = AnimationDirection.Alternate;
            visual.StartAnimation("Scale", scale);
        }
    }
    private bool _powerBusy;
    private Storyboard? _ringSpin;
    // Yi 2026-12-24: power click must never feel dead -
    // instant pulse ring + busy capsule + spinning dashed
    // ring while connecting/disconnecting, explicit
    // success/failure toast at the end.
    private void PulsePower()
    {
        var sb = new Storyboard();
        var scale = new DoubleAnimation
        {
            From = 1.0, To = 1.55,
            Duration = TimeSpan.FromMilliseconds(550),
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
        };
        Storyboard.SetTarget(scale, PowerPulse);
        Storyboard.SetTargetProperty(scale, "(UIElement.RenderTransform).(ScaleTransform.ScaleX)");
        var scaleY = new DoubleAnimation
        {
            From = 1.0, To = 1.55,
            Duration = TimeSpan.FromMilliseconds(550),
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
        };
        Storyboard.SetTarget(scaleY, PowerPulse);
        Storyboard.SetTargetProperty(scaleY, "(UIElement.RenderTransform).(ScaleTransform.ScaleY)");
        var fade = new DoubleAnimation
        {
            From = 0.85, To = 0,
            Duration = TimeSpan.FromMilliseconds(550),
        };
        Storyboard.SetTarget(fade, PowerPulse);
        Storyboard.SetTargetProperty(fade, "Opacity");
        PowerPulse.RenderTransform = new ScaleTransform();
        sb.Children.Add(scale); sb.Children.Add(scaleY); sb.Children.Add(fade);
        sb.Begin();
    }
    private void SetRingSpinning(bool spin)
    {
        _ringSpin?.Stop(); _ringSpin = null;
        if (!spin) return;
        PowerRing.RenderTransform = new RotateTransform();
        var rot = new DoubleAnimation
        {
            From = 0, To = 360,
            Duration = TimeSpan.FromMilliseconds(1400),
            RepeatBehavior = RepeatBehavior.Forever,
        };
        Storyboard.SetTarget(rot, PowerRing);
        Storyboard.SetTargetProperty(rot,
            "(UIElement.RenderTransform).(RotateTransform.Angle)");
        _ringSpin = new Storyboard();
        _ringSpin.Children.Add(rot);
        _ringSpin.Begin();
    }
    private async void PowerButton_Click(object sender, RoutedEventArgs e)
    {
        if (_powerBusy) return;
        _powerBusy = true;
        var disconnecting = _connected;
        PulsePower();
        PowerButton.IsEnabled = false;
        StatusCapsuleText.Text = disconnecting
            ? Tr("断开中…", "Disconnecting…")
            : AccountSync.RestorePending
                ? Tr("正在恢复登录…", "Restoring sign-in…")
                : Tr("连接中…", "Connecting…");
        StatusDot.Fill = new SolidColorBrush(
            Windows.UI.Color.FromArgb(255, 0xD9, 0x7A, 0x06));
        SetRingSpinning(true);
        try
        {
            if (disconnecting)
            {
                // Deliberate disconnect: consume+clear both
                // marker copies (pending retry on failure)
                // before stopping, so reopening cannot
                // auto-connect.
                ApplyState(await UpdateChecker
                    .DeliberateDisconnectAsync());
                ShowInfo(InfoBarSeverity.Informational,
                    Tr("已断开连接。", "Disconnected."));
            }
            else
            {
                var result = await GrantConnect.ConnectAsync();
                ApplyState(result);
                if (result == "CONNECTED")
                {
                    PulsePower();
                    ShowInfo(InfoBarSeverity.Success,
                        Tr("连接成功。", "Connected."));
                }
                else ShowInfo(InfoBarSeverity.Warning,
                    Tr("连接未完成，请重试。",
                        "Connection didn't complete. Please try again."));
            }
        }
        catch (Exception ex)
        {
            ApplyState(AppState.Current.EngineState);
            ShowInfo(InfoBarSeverity.Error, ex.Message);
        }
        finally
        {
            SetRingSpinning(false);
            _powerBusy = false;
            PowerButton.IsEnabled = true;
            // State changes observed while busy were not
            // painted by the event handler; converge now.
            ApplyState(AppState.Current.EngineState);
            StatusCapsuleText.Text = StatusText(_engineState);
            ApplyAccount();
        }
    }

    private async Task SampleTrafficAsync()
    {
        try
        {
            var (rx, tx) = await MainWindow.Ipc.TrafficAsync();
            if (_hasSample && rx >= _lastRx && tx >= _lastTx)
            {
                var down = rx - _lastRx; var up = tx - _lastTx;
                SetSpeed(DownSpeed, down); SetSpeed(UpSpeed, up);
                DownCurve.Push(down); UpCurve.Push(up);
            }
            _lastRx = rx; _lastTx = tx; _hasSample = true;
            DownTotal.Text = Tr($"总下载 {FmtBytes(rx)}",
                $"Total downloaded {FmtBytes(rx)}");
            UpTotal.Text = Tr($"总上传 {FmtBytes(tx)}",
                $"Total uploaded {FmtBytes(tx)}");
        }
        catch { /* engine not up yet; next tick retries */ }
    }
    // Concept仪表: big number + small unit.
    private void SetSpeed(TextBlock tb, ulong bps)
    {
        var (num, unit) = bps switch
        {
            >= 1024 * 1024 => ($"{bps / 1048576.0:0.00}", " MB/s"),
            >= 1024 => ($"{bps / 1024.0:0.0}", " KB/s"),
            _ => ($"{bps}", " B/s"),
        };
        tb.Inlines.Clear();
        tb.Inlines.Add(new Run
        {
            Text = num, FontSize = 26,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
        });
        tb.Inlines.Add(new Run
        {
            Text = unit, FontSize = 14,
            Foreground = new SolidColorBrush(
                Windows.UI.Color.FromArgb(255, 0x89, 0x93, 0xA3)),
        });
    }
    // Latency capsule colour tiers by real measured ms; no
    // value stays grey with — (never fabricated).
    private void PaintLatency(string? latency)
    {
        var digits = new string((latency ?? "")
            .TakeWhile(c => char.IsDigit(c) || c == ' ').ToArray()).Trim();
        int? ms = int.TryParse(digits, out var v) ? v : null;
        var (bg, fg, bars) = ms switch
        {
            null => (0x1F8993A3u, 0x8993A3u, 0),
            <= 150 => (0x2616A779u, 0x0B8A5Fu, 3),
            <= 300 => (0x26D97706u, 0xB45309u, 2),
            _ => (0x26DC2626u, 0xB91C1Cu, 1),
        };
        static Windows.UI.Color C(uint argb) => Windows.UI.Color.FromArgb(
            (byte)(argb >> 24), (byte)(argb >> 16),
            (byte)(argb >> 8), (byte)argb);
        LatencyCapsule.Background = new SolidColorBrush(C(
            bg >> 24 == 0 ? bg | 0xFF000000 : bg));
        LatencyText.Foreground = new SolidColorBrush(C(fg | 0xFF000000));
        var barBrush = new SolidColorBrush(C(fg | 0xFF000000));
        var dimBrush = new SolidColorBrush(C(0x408993A3));
        SignalBar1.Fill = bars >= 1 ? barBrush : dimBrush;
        SignalBar2.Fill = bars >= 2 ? barBrush : dimBrush;
        SignalBar3.Fill = bars >= 3 ? barBrush : dimBrush;
    }
    private static string FmtBytes(ulong b) => b switch
    {
        >= 1024UL * 1024 * 1024 => $"{b / 1073741824.0:0.00} GB",
        >= 1024 * 1024 => $"{b / 1048576.0:0.0} MB",
        >= 1024 => $"{b / 1024.0:0.0} KB",
        _ => $"{b} B",
    };
    // Round19: parallel race, see MakeHttp note. First real
    // IP wins; total failure names the reason and offers a
    // retry instead of 获取中 forever. Nothing is fabricated.
    private static readonly (string Url, bool Trace)[] ExitIpEndpoints =
    {
        ("https://www.cloudflare.com/cdn-cgi/trace", true),
        ("https://api.ipify.org", false),
        ("https://icanhazip.com", false),
        ("https://checkip.amazonaws.com", false),
        ("https://ipinfo.io/ip", false),
        ("https://ifconfig.me/ip", false),
    };
    private async Task RefreshExitIpAsync()
    {
        var gen = ++_exitIpGen;
        _exitIpKind = "loading";
        RenderExitIpText();
        ExitIpRetry.Visibility = Visibility.Collapsed;
        // Let the tunnel settle before the first probe so the
        // answer reflects the exit, not the pre-connect route.
        await Task.Delay(1200);
        string reason = "no-response";
        foreach (var backoffMs in new[] { 0, 3000, 6000 })
        {
            if (!_connected || gen != _exitIpGen) return;
            if (backoffMs > 0) await Task.Delay(backoffMs);
            var (ip, why) = await RaceExitIpAsync();
            if (!_connected || gen != _exitIpGen) return;
            if (ip != null)
            {
                _exitIpKind = "ok";
                ExitIpText.Text = ip;
                RenderExitIpText();
                ExitIpRetry.Visibility = Visibility.Collapsed;
                return;
            }
            reason = why;
        }
        if (_connected && gen == _exitIpGen)
        {
            _exitIpKind = "failed";
            _exitIpReasonKey = reason;
            RenderExitIpText();
            ExitIpRetry.Visibility = Visibility.Visible;
        }
    }
    private static async Task<(string? Ip, string Reason)>
        RaceExitIpAsync()
    {
        using var cts = new CancellationTokenSource(
            TimeSpan.FromSeconds(7));
        var tasks = ExitIpEndpoints
            .SelectMany(ep => new[]
            {
                ProbeLegAsync(_httpDirect, ep, direct: true, cts.Token),
                ProbeLegAsync(_httpSystem, ep, direct: false, cts.Token),
            }).ToList();
        var directReasons = new List<string>();
        var systemReasons = new List<string>();
        while (tasks.Count > 0)
        {
            var done = await Task.WhenAny(tasks);
            tasks.Remove(done);
            var (ip, why, direct) = await done;
            if (ip != null)
            {
                cts.Cancel();
                return (ip, "");
            }
            if (why.Length > 0)
                (direct ? directReasons : systemReasons).Add(why);
        }
        // Direct-leg reason first (see MakeHttp note): a dead
        // configured proxy makes every system-leg probe fail
        // "refused", which says nothing about the tunnel exit.
        static string? Top(List<string> reasons) => reasons
            .GroupBy(r => r).OrderByDescending(g => g.Count())
            .FirstOrDefault()?.Key;
        var reason = Top(directReasons) ?? Top(systemReasons)
            ?? "no-response";
        // Identifier-shaped code only (DiagLog drops anything
        // else whole): d-<top direct reason>.<count>-s-<top
        // system reason>.<count>.
        static string LegCode(string tag, List<string> reasons)
        {
            var top = reasons.GroupBy(r => r)
                .OrderByDescending(g => g.Count()).FirstOrDefault();
            return top == null ? $"{tag}-none.0"
                : $"{tag}-{top.Key}.{top.Count()}";
        }
        DiagLog.Write("exitip",
            $"{LegCode("d", directReasons)}-{LegCode("s", systemReasons)}");
        return (null, reason);
    }
    private static async Task<(string? Ip, string Reason, bool Direct)>
        ProbeLegAsync(HttpClient http, (string Url, bool Trace) ep,
            bool direct, CancellationToken ct)
    {
        var (ip, why) = await ProbeExitIpAsync(http, ep.Url, ep.Trace, ct);
        return (ip, why, direct);
    }
    private static async Task<(string? Ip, string Reason)>
        ProbeExitIpAsync(HttpClient http, string url, bool trace,
            CancellationToken ct)
    {
        try
        {
            using var probeCts = CancellationTokenSource
                .CreateLinkedTokenSource(ct);
            probeCts.CancelAfter(TimeSpan.FromSeconds(6));
            var body = await http.GetStringAsync(url, probeCts.Token);
            string? candidate = null;
            if (trace)
            {
                foreach (var line in body.Split('\n'))
                    if (line.StartsWith("ip=", StringComparison.Ordinal))
                        candidate = line[3..].Trim();
            }
            else candidate = body.Trim();
            return candidate != null
                && IPAddress.TryParse(candidate, out var parsed)
                ? (parsed.ToString(), "") : (null, "bad-content");
        }
        catch (OperationCanceledException)
        {
            return (null, ct.IsCancellationRequested ? "" : "timeout");
        }
        catch (HttpRequestException ex)
        {
            return (null, ex.InnerException is
                System.Net.Sockets.SocketException se
                ? se.SocketErrorCode switch
                {
                    System.Net.Sockets.SocketError.HostNotFound
                        or System.Net.Sockets.SocketError.NoData
                        => "dns",
                    System.Net.Sockets.SocketError.ConnectionRefused
                        => "refused",
                    System.Net.Sockets.SocketError.TimedOut
                        => "timeout",
                    _ => "unreachable",
                }
                : "request-failed");
        }
        catch { return (null, "request-failed"); }
    }
    private void ExitIpRetry_Click(object sender, RoutedEventArgs e)
    {
        if (_connected) _ = RefreshExitIpAsync();
    }
    private void CopyIp_Click(object sender, RoutedEventArgs e)
    {
        if (!IPAddress.TryParse(ExitIpText.Text, out _))
        {
            ShowInfo(InfoBarSeverity.Warning,
                Tr("暂无可复制的出口 IP",
                    "No exit IP to copy yet"));
            return;
        }
        var pkg = new Windows.ApplicationModel.DataTransfer.DataPackage();
        pkg.SetText(ExitIpText.Text);
        Windows.ApplicationModel.DataTransfer.Clipboard.SetContent(pkg);
        ShowInfo(InfoBarSeverity.Success,
            Tr("出口 IP 已复制", "Exit IP copied"));
    }
    private bool _paintingMode;
    private void ModeSegmented_SelectionChanged(object sender,
        SelectionChangedEventArgs e)
    {
        if (_paintingMode) return;
        if (ModeSegmented.SelectedItem is
            CommunityToolkit.WinUI.Controls.SegmentedItem item
            && item.Tag is string mode)
        {
            SettingsStore.Current.Mode = mode;
            AppState.Current.Mode = mode;
            SettingsStore.Save();
            PaintMode();
            ShowInfo(InfoBarSeverity.Informational,
                Tr("分流模式已保存，下次连接生效",
                    "Routing mode saved. It will apply on the next connection."));
        }
    }
    private void PaintMode()
    {
        _paintingMode = true;
        ModeSegmented.SelectedIndex = SettingsStore.Current.Mode switch
        {
            "global" => 0, "rule" => 1, _ => 2,
        };
        _paintingMode = false;
        ModeSub.Text = SettingsStore.Current.Mode switch
        {
            "global" => Tr("全部流量走所选节点",
                "All traffic goes through the selected node"),
            "rule" => Tr("按规则决定直连或走节点",
                "Rules decide what goes direct vs. via the node"),
            _ => Tr("自动选择每条连接的走向",
                "Each connection is routed automatically"),
        };
    }
    private void AutoReconnect_Toggled(object sender, RoutedEventArgs e)
    {
        SettingsStore.Current.AutoConnect = AutoReconnectToggle.IsOn;
        SettingsStore.Save();
        AutoReconnectState.Text = AutoReconnectToggle.IsOn
            ? Tr("当前：已开启", "Currently: On")
            : Tr("当前：未开启", "Currently: Off");
    }
    private void SwitchNode_Click(object sender, RoutedEventArgs e) => MainWindow.Instance?.Navigate("nodes");
    private async void ManagePlan_Click(object sender, RoutedEventArgs e) =>
        await Windows.System.Launcher.LaunchUriAsync(new Uri("https://web.flinkvpn.com/#portal=dashboard"));
    private void ShowInfo(InfoBarSeverity sev, string msg) =>
        MainWindow.ShowToast(sev, msg);
}
