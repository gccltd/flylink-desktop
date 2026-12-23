using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class HomePage : Page
{
    private bool _connected;

    public HomePage()
    {
        InitializeComponent();
        Loaded += async (_, _) => await RefreshStatusAsync();
    }

    private async Task RefreshStatusAsync()
    {
        try
        {
            if (!MainWindow.Ipc.IsConnected)
            {
                var hello = await MainWindow.Ipc.ConnectAsync();
                ApplyState(hello.EngineState);
            }
            else
            {
                ApplyState(await MainWindow.Ipc.StatusAsync());
            }
        }
        catch (Exception ex)
        {
            // Honest state: engine service unreachable is shown, not faked.
            StatusText.Text = "引擎服务未运行";
            ShowInfo(InfoBarSeverity.Warning, ex.Message);
        }
    }

    private void ApplyState(string state)
    {
        _connected = state == "CONNECTED";
        StatusText.Text = state switch
        {
            "CONNECTED" => "已连接",
            "BUSY" => "连接中…",
            "DISCONNECTED" => "未连接",
            _ => "状态未知",
        };
    }

    private async void PowerButton_Click(object sender, RoutedEventArgs e)
    {
        PowerButton.IsEnabled = false;
        try
        {
            if (_connected)
            {
                ApplyState(await MainWindow.Ipc.StopEngineAsync());
            }
            else
            {
                // TODO(grant): engine.start needs the Grant flow
                // (grant.challenge -> config.begin/chunk/commit ->
                // engine.start) ported from EngineController.kt +
                // GrantBackend.kt. Not wired in this Draft shell;
                // never fake a connected state.
                ShowInfo(InfoBarSeverity.Informational,
                    "连接链（Grant）尚未接通：本 Draft 壳只接了状态与断开。");
            }
        }
        catch (Exception ex)
        {
            ShowInfo(InfoBarSeverity.Error, ex.Message);
        }
        finally { PowerButton.IsEnabled = true; }
    }

    private void ShowInfo(InfoBarSeverity severity, string message)
    {
        HomeInfo.Severity = severity;
        HomeInfo.Message = message;
        HomeInfo.IsOpen = true;
    }
}
