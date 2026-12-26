using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class SettingsPage : Page
{
    private bool _loading = true;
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
        VersionText.Text = $"版本 {UpdateChecker.CurrentVersion}";
        RefreshToggleLabels();
        _loading = false;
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
        SaveBadge.Text = SettingsStore.Save()
            ? "●  已保存到本机" : "●  保存失败，请重试";
        if (Application.Current is App app) app.ApplyTheme(s.Theme);
    }
    private void RefreshToggleLabels()
    {
        AutoStartToggleLabel.Text = AutoStartToggle.IsOn ? "已开启" : "已关闭";
        AutoConnectToggleLabel.Text = AutoConnectToggle.IsOn ? "已开启" : "已关闭";
        KillSwitchToggleLabel.Text = KillSwitchToggle.IsOn ? "已开启" : "已关闭";
    }
    private void Setting_Toggled(object sender, RoutedEventArgs e)
    { RefreshToggleLabels(); Save(); }
    private void Setting_SelectionChanged(object sender, SelectionChangedEventArgs e) => Save();
    private UpdateChecker.UpdateAsset? _availableUpdate;
    private bool _updateBusy;

    /// <summary>Check once and paint the capsule with the
    /// three-state result. Failure shows 检查失败，点击重试
    /// (with the reason in a toast), never 已是最新版本.</summary>
    private async Task RefreshUpdateStateAsync()
    {
        if (_updateBusy) return;
        _updateBusy = true;
        UpdateButton.IsEnabled = false;
        UpdateButtonText.Text = "正在检查更新…";
        try
        {
            var result = await UpdateChecker.CheckAsync();
            switch (result.State)
            {
                case UpdateChecker.UpdateCheckState.Available
                        when result.Asset != null:
                    _availableUpdate = result.Asset;
                    MainWindow.Instance?.ShowUpdateCard(result.Asset);
                    UpdateButtonText.Text =
                        $"发现新版本 v{result.Asset.Version}，点击更新";
                    break;
                case UpdateChecker.UpdateCheckState.UpToDate:
                    _availableUpdate = null;
                    UpdateButtonText.Text = "已是最新版本";
                    break;
                default:
                    _availableUpdate = null;
                    UpdateButtonText.Text = "检查失败，点击重试";
                    if (!string.IsNullOrEmpty(result.Error))
                        MainWindow.ShowToast(InfoBarSeverity.Warning,
                            $"检查更新失败（{result.Error}），请稍后重试。");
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
            await RefreshUpdateStateAsync();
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
                    UpdateButtonText.Text = percent >= 0
                        ? $"{stage} {percent}%" : $"{stage}…");
            if (await UpdateChecker.TrySilentUpdateAsync(asset, Progress))
            {
                MainWindow.ShowToast(InfoBarSeverity.Success,
                    $"新版本 {asset.Version} 正在静默安装，完成后自动重启。");
                return;
            }
            await UpdateChecker.DownloadVerifyAndLaunchAsync(asset, Progress);
            MainWindow.ShowToast(InfoBarSeverity.Success, $"新版本 {asset.Version} 安装程序已启动，应用将退出以完成安装。");
            await Task.Delay(800);
            MainWindow.Instance?.ExitApp();
        }
        catch (Exception ex)
        {
            MainWindow.ShowToast(InfoBarSeverity.Error, ex.Message);
            UpdateButtonText.Text =
                $"发现新版本 v{asset.Version}，点击更新";
        }
        finally
        {
            _updateBusy = false;
            UpdateButton.IsEnabled = true;
        }
    }
}
