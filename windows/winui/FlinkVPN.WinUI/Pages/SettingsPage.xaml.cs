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
        VersionText.Text = $"版本 {UpdateChecker.CurrentVersion}（.NET 壳）";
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
        SettingsStore.Save();
        SaveBadge.Text = "●  已保存到本机";
        if (Application.Current is App app) app.ApplyTheme(s.Theme);
    }
    private void Setting_Toggled(object sender, RoutedEventArgs e) => Save();
    private void Setting_SelectionChanged(object sender, SelectionChangedEventArgs e) => Save();
    private async void UpdateButton_Click(object sender, RoutedEventArgs e)
    {
        UpdateButton.IsEnabled = false;
        try
        {
            var latest = await UpdateChecker.CheckLatestAsync();
            SettingsInfo.Severity = InfoBarSeverity.Informational;
            SettingsInfo.Message = latest == null
                ? "已是最新版本，或暂时无法检查更新。"
                : $"发现新版本 {latest}，正在打开下载页。";
            SettingsInfo.IsOpen = true;
            if (latest != null)
                await Windows.System.Launcher.LaunchUriAsync(new Uri(
                    $"https://github.com/gccltd/flylink-desktop/releases/tag/v{latest}"));
        }
        finally { UpdateButton.IsEnabled = true; }
    }
}
