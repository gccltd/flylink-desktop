using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class SettingsPage : Page
{
    public SettingsPage()
    {
        InitializeComponent();
        VersionText.Text = $"版本 {UpdateChecker.CurrentVersion}（.NET Draft 壳）";
    }

    private async void UpdateButton_Click(object sender, RoutedEventArgs e)
    {
        UpdateButton.IsEnabled = false;
        try
        {
            var latest = await UpdateChecker.CheckLatestAsync();
            SettingsInfo.Severity = InfoBarSeverity.Informational;
            SettingsInfo.Message = latest == null
                ? "已是最新版本，或暂时无法检查更新。"
                : $"发现新版本 {latest}。自动下载安装尚未接通（Draft 壳）。";
            SettingsInfo.IsOpen = true;
        }
        finally { UpdateButton.IsEnabled = true; }
    }
}
