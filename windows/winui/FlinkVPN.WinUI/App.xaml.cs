using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;

namespace FlinkVPN.WinUI;

public partial class App : Application
{
    private MainWindow? _window;

    public App()
    {
        InitializeComponent();
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        _window = new MainWindow();
        ApplyTheme(SettingsStore.Current.Theme);
        _window.Activate();
        // FLINK_KEEP_HOME: CI memory probe only — stay on the
        // home page so the atlas animation runs during measuring.
        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_CAPTURE"))
            && string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_KEEP_HOME")))
            _ = RestoreSessionAsync();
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
