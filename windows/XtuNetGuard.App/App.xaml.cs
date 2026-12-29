using System.IO;
using System.Windows;
using XtuNetGuard.App.Services;
using XtuNetGuard.App.UI;

namespace XtuNetGuard.App;

public partial class App : System.Windows.Application
{
    private Mutex? _singleInstanceMutex;
    private bool _ownsMutex;

    public DpapiSecureStore SecureStore { get; private set; } = null!;
    public SettingsStore Settings { get; private set; } = null!;
    public MonthlyTrafficStore MonthlyTraffic { get; private set; } = null!;
    public WindowsGuardCoordinator Coordinator { get; private set; } = null!;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        _singleInstanceMutex = new Mutex(true, "XtuNetGuard_Windows_SingleInstance_v1", out var isNew);
        _ownsMutex = isNew;
        if (!isNew)
        {
            System.Windows.MessageBox.Show("XTU Net Guard 已在后台运行，请点击右下角系统托盘图标打开。", "XTU Net Guard", MessageBoxButton.OK, MessageBoxImage.Information);
            Shutdown();
            return;
        }

        var dataDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "XtuNetGuard");
        SecureStore = new DpapiSecureStore(dataDir);
        Settings = new SettingsStore(dataDir);
        MonthlyTraffic = new MonthlyTrafficStore(dataDir);
        Coordinator = new WindowsGuardCoordinator(SecureStore, Settings, MonthlyTraffic);

        var isDark = ThemeManager.ResolveIsDark(Settings.Current.ThemeMode);
        ThemeManager.ApplyTheme(Resources, isDark);

        var startMinimized = e.Args.Any(a => a.Equals("--minimized", StringComparison.OrdinalIgnoreCase));
        var main = new MainWindow(this, startMinimized);
        MainWindow = main;
        SessionEnding += (_, _) => main.ExitApplication();
        if (!startMinimized)
        {
            main.Show();
        }
    }

    protected override void OnExit(ExitEventArgs e)
    {
        Coordinator?.Dispose();
        if (_ownsMutex)
        {
            try { _singleInstanceMutex?.ReleaseMutex(); } catch { }
            _ownsMutex = false;
        }
        _singleInstanceMutex?.Dispose();
        base.OnExit(e);
    }
}
