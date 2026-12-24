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
        var s = SettingsStore.Current;
        AutoStartToggle.IsOn = s.AutoStart;
        AutoConnectToggle.IsOn = s.AutoConnect;
        KillSwitchToggle.IsOn = s.KillSwitch;
        SelectByTag(CloseBox, s.CloseBehavior);
        SelectByTag(ThemeBox, s.Theme);
        SelectByTag(FontSizeBox, s.FontSize);
        SelectByTag(LanguageBox, s.Language);
        VersionText.Text = $"版本 {UpdateChecker.CurrentVersion}";
        RefreshToggleLabels();
        _loading = false;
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
    private async void UpdateButton_Click(object sender, RoutedEventArgs e)
    {
        UpdateButton.IsEnabled = false;
        var original = UpdateButton.Content;
        try
        {
            UpdateButton.Content = "正在检查更新…";
            var asset = await UpdateChecker.CheckLatestAsync();
            if (asset == null)
            {
                SettingsInfo.Severity = InfoBarSeverity.Informational;
                SettingsInfo.Message = "已是最新版本，或暂时无法检查更新。";
                SettingsInfo.IsOpen = true;
                return;
            }
            // Capsule: download -> SHA-256 -> signature -> msiexec,
            // progress on the capsule itself.
            await UpdateChecker.DownloadVerifyAndLaunchAsync(asset,
                (stage, percent) => DispatcherQueue.TryEnqueue(() =>
                    UpdateButton.Content = percent >= 0
                        ? $"{stage} {percent}%" : $"{stage}…"));
            SettingsInfo.Severity = InfoBarSeverity.Success;
            SettingsInfo.Message = $"新版本 {asset.Version} 安装程序已启动，应用将退出以完成安装。";
            SettingsInfo.IsOpen = true;
            await Task.Delay(800);
            MainWindow.Instance?.ExitApp();
        }
        catch (Exception ex)
        {
            SettingsInfo.Severity = InfoBarSeverity.Error;
            SettingsInfo.Message = ex.Message;
            SettingsInfo.IsOpen = true;
        }
        finally
        {
            UpdateButton.Content = original;
            UpdateButton.IsEnabled = true;
        }
    }
}
