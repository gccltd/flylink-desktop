using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class SettingsPage : Page
{
    private bool _loading = true;
    private bool _languageSubscribed;
    // Dynamic-text state, re-rendered by ApplyLanguage so a
    // language switch updates the save badge / update capsule
    // in place instead of leaving the old language behind.
    private int _saveBadgeState; // 0 auto-save, 1 saved, 2 failed
    private enum UpdateCapsuleState
    { Idle, Checking, Available, UpToDate, Failed, Progress }
    private UpdateCapsuleState _updateState;
    private string _updateVersion = "";
    private string _progressStage = "";
    private int _progressPercent = -1;
    public SettingsPage()
    {
        InitializeComponent();
        Loaded += (_, _) => Controls.DropdownChrome.Attach(this);
        var s = SettingsStore.Current;
        AutoStartToggle.IsOn = s.AutoStart;
        AutoConnectToggle.IsOn = s.AutoConnect;
        KillSwitchToggle.IsOn = s.KillSwitch;
        SelectByTag(CloseBox, s.CloseBehavior);
        SelectByTag(ThemeBox, s.Theme);
        SelectByTag(FontSizeBox, s.FontSize);
        SelectByTag(LanguageBox, s.Language);
        SelectByTag(SyncIntervalBox, s.SyncIntervalMinutes.ToString());
        RefreshToggleLabels();
        _loading = false;
        ApplyLanguage();
        Loaded += (_, _) =>
        {
            if (_languageSubscribed) return;
            _languageSubscribed = true;
            SettingsStore.LanguageChanged += ApplyLanguage;
            ApplyLanguage();
        };
        Unloaded += (_, _) =>
        {
            if (!_languageSubscribed) return;
            _languageSubscribed = false;
            SettingsStore.LanguageChanged -= ApplyLanguage;
        };
        // Opening settings checks once (v0.2.7): the capsule
        // shows the real state -- update available / already
        // latest / 检查失败，点击重试 -- without a click.
        if (string.IsNullOrEmpty(
                Environment.GetEnvironmentVariable("FLINK_CAPTURE")))
            Loaded += async (_, _) => await RefreshUpdateStateAsync();
        // Capture fixture (round15 dropdown review): open the
        // sync-interval list so CI renders the real popup.
        if (Environment.GetEnvironmentVariable("FLINK_CAPTURE_PAGE") == "dropdown"
            && !string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_CAPTURE")))
            Loaded += (_, _) => SyncIntervalBox.IsDropDownOpen = true;
    }

    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    /// <summary>Re-apply every visible string in the current UI
    /// language, including dynamic state (toggle labels, save
    /// badge, update capsule, version). The 简体中文/English
    /// language options themselves stay untranslated.</summary>
    private void ApplyLanguage()
    {
        PageTitle.Text = Tr("系统设置", "Settings");
        GeneralHeader.Text = Tr("通用", "General");
        AutoStartTitle.Text = Tr("开机时启动 FlinkVPN",
            "Launch FlinkVPN at startup");
        AutoStartSub.Text = Tr("登录 Windows 后自动启动。",
            "Starts automatically when you sign in to Windows.");
        AutoConnectTitle.Text = Tr("启动后自动连接",
            "Connect automatically on launch");
        CloseTitle.Text = Tr("关闭窗口时", "When closing the window");
        CloseTrayItem.Content = Tr("最小化到托盘", "Minimize to tray");
        CloseExitItem.Content = Tr("退出应用", "Exit the app");
        ConnectionHeader.Text = Tr("连接", "Connection");
        KillSwitchTitle.Text = Tr("断网保护（Kill Switch）",
            "Kill Switch");
        // Honest interim wording: the toggle currently arms only
        // subscription-link (local) connections; account-mode
        // wiring is pending a protocol change. DNS leak blocking
        // is always on while connected, independent of this toggle.
        KillSwitchSub.Text = Tr(
            "开启后下次连接生效（当前仅订阅链接模式；账号模式待接入）：连接意外中断时阻断网络，防止流量裸奔。连接期间 DNS 防泄漏始终开启，不受此开关影响。",
            "Takes effect on the next connection (subscription-link "
            + "mode for now; account mode pending): if the connection "
            + "drops unexpectedly, network traffic is blocked so "
            + "nothing leaks outside the tunnel. DNS leak blocking "
            + "is always on while connected.");
        SyncTitle.Text = Tr("订阅自动同步",
            "Automatic subscription sync");
        SyncSub.Text = Tr("按间隔自动同步订阅与套餐；节点页可随时手动刷新。",
            "Syncs your subscription and plan on a schedule; "
            + "you can refresh manually anytime on the Nodes page.");
        Sync30Item.Content = Tr("每 30 分钟", "Every 30 minutes");
        Sync360Item.Content = Tr("每 6 小时", "Every 6 hours");
        Sync1440Item.Content = Tr("每 24 小时", "Every 24 hours");
        AppearanceHeader.Text = Tr("外观与语言", "Appearance & language");
        ThemeTitle.Text = Tr("应用主题", "App theme");
        ThemeSystemItem.Content = Tr("跟随系统", "Follow system");
        ThemeLightItem.Content = Tr("浅色", "Light");
        ThemeDarkItem.Content = Tr("深色", "Dark");
        FontTitle.Text = Tr("字体管理", "Font size");
        FontStandardItem.Content = Tr("标准", "Standard");
        FontLargeItem.Content = Tr("大字", "Large");
        LanguageTitle.Text = Tr("界面语言", "Interface language");
        VersionText.Text = Tr($"版本 {UpdateChecker.CurrentVersion}",
            $"Version {UpdateChecker.CurrentVersion}");
        RefreshToggleLabels();
        RefreshSaveBadge();
        RefreshUpdateButtonText();
    }

    private void RefreshSaveBadge()
    {
        SaveBadge.Text = _saveBadgeState switch
        {
            1 => Tr("●  已保存到本机", "●  Saved on this device"),
            2 => Tr("●  保存失败，请重试",
                "●  Save failed, please try again"),
            _ => Tr("●  自动保存到本机",
                "●  Saves automatically on this device"),
        };
    }

    private void RefreshUpdateButtonText()
    {
        UpdateButtonText.Text = _updateState switch
        {
            UpdateCapsuleState.Checking =>
                Tr("正在检查更新…", "Checking for updates…"),
            UpdateCapsuleState.Available => Tr(
                $"发现新版本 v{_updateVersion}，点击更新",
                $"Update v{_updateVersion} available — click to update"),
            UpdateCapsuleState.UpToDate =>
                Tr("已是最新版本", "You're on the latest version"),
            UpdateCapsuleState.Failed => Tr("检查失败，点击重试",
                "Check failed — click to retry"),
            UpdateCapsuleState.Progress => _progressPercent >= 0
                ? $"{LocalizeStage(_progressStage)} {_progressPercent}%"
                : $"{LocalizeStage(_progressStage)}…",
            _ => Tr("下载更新", "Download update"),
        };
    }

    /// <summary>Update-progress stage strings arrive from
    /// UpdateChecker; map the known ones for English (already
    /// localized or unknown stages pass through unchanged).</summary>
    private static string LocalizeStage(string stage) =>
        SettingsStore.IsEnglish
            ? stage switch
            {
                "正在下载更新" => "Downloading update",
                "正在校验更新" => "Verifying update",
                "正在启动安装" => "Starting installer",
                "正在静默安装，应用将自动重启" =>
                    "Installing silently; the app will restart",
                _ => stage,
            }
            : stage;

    private static void SelectByTag(ComboBox box, string tag)
    {
        foreach (var item in box.Items.OfType<ComboBoxItem>())
            if ((item.Tag as string) == tag) box.SelectedItem = item;
        box.SelectedIndex = box.SelectedIndex < 0 ? 0 : box.SelectedIndex;
    }
    private static string TagOf(ComboBox box) =>
        (box.SelectedItem as ComboBoxItem)?.Tag as string ?? "";
    private void Save()
    {
        if (_loading) return;
        var s = SettingsStore.Current;
        s.AutoStart = AutoStartToggle.IsOn;
        s.AutoConnect = AutoConnectToggle.IsOn;
        s.KillSwitch = KillSwitchToggle.IsOn;
        s.CloseBehavior = TagOf(CloseBox);
        s.Theme = TagOf(ThemeBox);
        s.FontSize = TagOf(FontSizeBox);
        s.Language = TagOf(LanguageBox);
        s.SyncIntervalMinutes = int.TryParse(TagOf(SyncIntervalBox), out var mins) ? mins : 30;
        _saveBadgeState = SettingsStore.Save() ? 1 : 2;
        RefreshSaveBadge();
        if (Application.Current is App app) app.ApplyTheme(s.Theme);
    }
    private void RefreshToggleLabels()
    {
        AutoStartToggleLabel.Text = AutoStartToggle.IsOn
            ? Tr("已开启", "On") : Tr("已关闭", "Off");
        AutoConnectToggleLabel.Text = AutoConnectToggle.IsOn
            ? Tr("已开启", "On") : Tr("已关闭", "Off");
        KillSwitchToggleLabel.Text = KillSwitchToggle.IsOn
            ? Tr("已开启", "On") : Tr("已关闭", "Off");
    }
    private void Setting_Toggled(object sender, RoutedEventArgs e)
    { RefreshToggleLabels(); Save(); }
    private void Setting_SelectionChanged(object sender, SelectionChangedEventArgs e) => Save();
    private UpdateChecker.UpdateAsset? _availableUpdate;
    private bool _updateBusy;

    /// <summary>Check once and paint the capsule with the
    /// three-state result. Failure shows 检查失败，点击重试,
    /// never 已是最新版本. The automatic on-entry check is
    /// throttled (cached result) and silent -- no global toast
    /// for a check the user did not ask for; only a manual
    /// click forces a fresh check and surfaces the reason.</summary>
    private async Task RefreshUpdateStateAsync(bool manual = false)
    {
        if (_updateBusy) return;
        _updateBusy = true;
        UpdateButton.IsEnabled = false;
        _updateState = UpdateCapsuleState.Checking;
        RefreshUpdateButtonText();
        try
        {
            var result = await UpdateChecker.CheckAsync(force: manual);
            switch (result.State)
            {
                case UpdateChecker.UpdateCheckState.Available
                        when result.Asset != null:
                    _availableUpdate = result.Asset;
                    MainWindow.Instance?.ShowUpdateCard(result.Asset);
                    _updateVersion = result.Asset.Version;
                    _updateState = UpdateCapsuleState.Available;
                    RefreshUpdateButtonText();
                    break;
                case UpdateChecker.UpdateCheckState.UpToDate:
                    _availableUpdate = null;
                    _updateState = UpdateCapsuleState.UpToDate;
                    RefreshUpdateButtonText();
                    break;
                default:
                    _availableUpdate = null;
                    _updateState = UpdateCapsuleState.Failed;
                    RefreshUpdateButtonText();
                    if (manual && !string.IsNullOrEmpty(result.Error))
                        MainWindow.ShowToast(InfoBarSeverity.Warning, Tr(
                            $"检查更新失败（{result.Error}），请稍后重试。",
                            $"Update check failed ({result.Error}). "
                            + "Please try again later."));
                    break;
            }
        }
        finally
        {
            _updateBusy = false;
            UpdateButton.IsEnabled = true;
        }
    }

    private async void UpdateButton_Click(object sender, RoutedEventArgs e)
    {
        if (_updateBusy) return;
        // No known update yet (first click, up-to-date, or the
        // 检查失败，点击重试 state): check first; only an
        // available update proceeds to install in this click.
        if (_availableUpdate == null)
        {
            await RefreshUpdateStateAsync(manual: true);
            if (_availableUpdate == null) return;
        }
        var asset = _availableUpdate;
        _updateBusy = true;
        UpdateButton.IsEnabled = false;
        try
        {
            MainWindow.Instance?.ShowUpdateCard(asset);
            // Capsule: silent service update first (no UAC, no
            // installer window, GUI relaunched by the watchdog);
            // /passive installer only as fallback.
            void Progress(string stage, int percent) =>
                DispatcherQueue.TryEnqueue(() =>
                {
                    _progressStage = stage;
                    _progressPercent = percent;
                    _updateState = UpdateCapsuleState.Progress;
                    RefreshUpdateButtonText();
                });
            // Shared guarded flow (silent, then passive
            // fallback): the update dialog/card may already
            // be running one. AlreadyRunning is not a failure
            // (no failed-version suppression).
            var flow = await UpdateChecker
                .RunUpdateFlowAsync(asset, Progress);
            if (flow.AlreadyRunning)
            {
                MainWindow.ShowToast(
                    InfoBarSeverity.Informational, Tr(
                        "更新已在进行中，请稍候。",
                        "An update is already in progress."));
                return;
            }
            if (flow.Handled)
            {
                MainWindow.ShowToast(InfoBarSeverity.Success, Tr(
                    $"新版本 {asset.Version} 正在静默安装，完成后自动重启。",
                    $"Version {asset.Version} is installing silently "
                    + "and will restart when done."));
                return;
            }
            MainWindow.ShowToast(InfoBarSeverity.Success, Tr(
                $"新版本 {asset.Version} 安装程序已启动，完成后应用将自动重启。",
                $"The version {asset.Version} installer has started; "
                + "the app will restart when it finishes."));
            // No ExitApp here: MSI kill-gui closes us when
            // files move and the detached relauncher brings
            // the GUI back on success/failure/cancel alike;
            // exiting now stranded a cancelled install.
        }
        catch (Exception ex)
        {
            SettingsStore.Current.FailedUpdateVersion =
                asset.Version;
            SettingsStore.Save();
            MainWindow.ShowToast(InfoBarSeverity.Error, ex.Message);
            _updateVersion = asset.Version;
            _updateState = UpdateCapsuleState.Available;
            RefreshUpdateButtonText();
        }
        finally
        {
            _updateBusy = false;
            UpdateButton.IsEnabled = true;
        }
    }
}
