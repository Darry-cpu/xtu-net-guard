using System.ComponentModel;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;
using XtuNetGuard.App.Services;
using XtuNetGuard.App.UI;
using XtuNetGuard.Core.Models;
using XtuNetGuard.Core.Protocol;
using XtuNetGuard.Core.Update;
using XtuNetGuard.Core.Util;
using Forms = System.Windows.Forms;
using WpfBrush = System.Windows.Media.Brush;
using WpfButton = System.Windows.Controls.Button;

namespace XtuNetGuard.App;

public partial class MainWindow : Window
{
    private readonly App _app;
    private readonly DispatcherTimer _uiTimer;
    private Forms.NotifyIcon? _trayIcon;
    private System.Drawing.Icon? _customTrayIcon;
    private Forms.ContextMenuStrip? _trayMenu;
    private CancellationTokenSource? _kickCountdownCts;
    private volatile bool _kickCountdownActive;
    private int _trafficRefreshInFlight;
    private AppReleaseInfo? _pendingModalUpdate;
    private int _currentTab = 0;
    private bool _exiting;

    public MainWindow(App app, bool startMinimized)
    {
        _app = app;
        InitializeComponent();

        SourceInitialized += (_, _) => ThemeManager.ApplyWindowDwm(this, ThemeManager.IsDarkActive);
        StateChanged += (_, _) =>
        {
            // Compensate maximized window frame inset on borderless WindowChrome windows
            RootFrameBorder.Padding = WindowState == WindowState.Maximized ? new Thickness(7) : new Thickness(0);
        };
        UpdateThemeGlyph();
        SetupSystemTray();
        LoadSettingsUi();
        HookCoordinatorEvents();

        _uiTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) };
        _uiTimer.Tick += (_, _) => { if (IsVisible && !_exiting) _ = RefreshLiveTrafficAsync(); };
        if (!startMinimized) _uiTimer.Start();

        IsVisibleChanged += (_, _) =>
        {
            if (_exiting) return;
            if (IsVisible) { _uiTimer.Start(); _ = RefreshLiveTrafficAsync(); }
            else { _uiTimer.Stop(); }
        };

        if (startMinimized)
        {
            // Loaded never fires when starting hidden in tray (--minimized): still run initial probe & update check!
            _ = Task.Run(async () =>
            {
                await _app.Coordinator.ProbeOnlyAsync();
                await RunStartupUpdateCheckAsync(startMinimized: true);
            });
        }

        Loaded += async (_, _) =>
        {
            RefreshDashboardMeta();
            RenderModeCards();
            _ = RefreshLiveTrafficAsync();
            await _app.Coordinator.ProbeOnlyAsync();

            if (!_app.Settings.Current.OnboardingCompleted && !startMinimized)
            {
                await Task.Delay(350);
                GlassDialogs.ShowOnboardingGuide(this);
                _app.Settings.Update(s => s.OnboardingCompleted = true);
            }
            if (!startMinimized)
            {
                _ = RunStartupUpdateCheckAsync(startMinimized: false);
            }
        };
    }

    private async Task RunStartupUpdateCheckAsync(bool startMinimized)
    {
        await Task.Delay(1200);
        var res = await WindowsUpdateChecker.CheckLatestReleaseAsync();
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (res.Status == UpdateCheckStatus.UpdateAvailable && res.Release is not null)
        {
            _app.Settings.Update(s => s.LastUpdateCheckEpochMs = nowMs);
            if (res.Release.TagName == _app.Settings.Current.IgnoredUpdateTag) return;
            Dispatcher.Invoke(() =>
            {
                if (startMinimized || !IsVisible)
                {
                    _pendingModalUpdate = res.Release;
                    _trayIcon?.ShowBalloonTip(4000, $"发现新版本 {res.Release.TagName}", "双击托盘打开主界面即可一键自动下载更新", Forms.ToolTipIcon.Info);
                }
                else
                {
                    PresentUpdateModal(res.Release);
                }
            });
        }
        else if (res.Status == UpdateCheckStatus.UpToDate)
        {
            _app.Settings.Update(s => s.LastUpdateCheckEpochMs = nowMs);
        }
    }

    private void PresentUpdateModal(AppReleaseInfo release)
    {
        var action = GlassDialogs.ShowUpdateAvailable(this, WindowsUpdateChecker.CurrentVersion, release);
        if (action == UpdateDialogAction.IgnoreVersion)
        {
            _app.Settings.Update(s => s.IgnoredUpdateTag = release.TagName);
        }
        else if (action == UpdateDialogAction.RestartingToApply)
        {
            ExitApplication();
        }
    }

    private WpfBrush Res(string key) => (WpfBrush)System.Windows.Application.Current.Resources[key];

    private void SetupSystemTray()
    {
        var icoPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico");
        _customTrayIcon = File.Exists(icoPath) ? new System.Drawing.Icon(icoPath) : null;
        var icon = _customTrayIcon ?? System.Drawing.SystemIcons.Shield;

        _trayMenu = new Forms.ContextMenuStrip();
        _trayMenu.Items.Add("打开主界面", null, (_, _) => SafeUiInvoke(RestoreFromTray));
        _trayMenu.Items.Add("一键连网 / 重测", null, (_, _) => SafeUiInvoke(() => _ = RunManualConnectAsync()));
        _trayMenu.Items.Add("查看在线设备", null, (_, _) => SafeUiInvoke(() => { RestoreFromTray(); SwitchTab(1); }));
        _trayMenu.Items.Add(new Forms.ToolStripSeparator());
        _trayMenu.Items.Add("退出 XTU Net Guard", null, (_, _) => SafeUiInvoke(ExitApplication));

        _trayIcon = new Forms.NotifyIcon
        {
            Icon = icon,
            Text = "XTU Net Guard · 湘大校园网",
            ContextMenuStrip = _trayMenu,
            Visible = true
        };
        _trayIcon.DoubleClick += (_, _) => SafeUiInvoke(RestoreFromTray);
    }

    private void SafeUiInvoke(Action action)
    {
        if (_exiting || Dispatcher.HasShutdownStarted || Dispatcher.HasShutdownFinished) return;
        try { Dispatcher.BeginInvoke(action); } catch { }
    }

    private void RestoreFromTray()
    {
        if (_exiting) return;
        Show();
        WindowState = WindowState.Normal;
        Activate();
        if (_pendingModalUpdate is not null)
        {
            var rel = _pendingModalUpdate;
            _pendingModalUpdate = null;
            PresentUpdateModal(rel);
        }
    }

    public void ExitApplication()
    {
        if (_exiting) return;
        _exiting = true;
        CleanupBeforeShutdown();
        try { Close(); } catch { }
        System.Windows.Application.Current.Shutdown();
    }

    private void CleanupBeforeShutdown()
    {
        _uiTimer.Stop();
        try { _kickCountdownCts?.Cancel(); } catch { }
        try { _kickCountdownCts?.Dispose(); } catch { }
        _kickCountdownCts = null;
        if (_trayIcon is not null)
        {
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
            _trayIcon = null;
        }
        _trayMenu?.Dispose();
        _trayMenu = null;
        _customTrayIcon?.Dispose();
        _customTrayIcon = null;
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        if (!_exiting && _app.Settings.Current.MinimizeToTrayOnClose)
        {
            e.Cancel = true;
            Hide();
            _trayIcon?.ShowBalloonTip(2000, "XTU Net Guard 已最小化到托盘", "正在后台守护校园网心跳与本月流量统计", Forms.ToolTipIcon.Info);
            return;
        }
        if (!_exiting)
        {
            _exiting = true;
            CleanupBeforeShutdown();
            System.Windows.Application.Current.Shutdown();
        }
        base.OnClosing(e);
    }

    private void HookCoordinatorEvents()
    {
        _app.Coordinator.SnapshotChanged += snap => SafeUiInvoke(() => RenderSnapshot(snap));
        _app.Coordinator.OnlineDevicesChanged += list => SafeUiInvoke(() =>
        {
            if (!_kickCountdownActive)
                RenderOnlineDevices(list);
        });
        _app.Coordinator.AlertRaised += (title, msg) => SafeUiInvoke(() =>
        {
            _trayIcon?.ShowBalloonTip(3500, title, msg, Forms.ToolTipIcon.Warning);
        });
    }

    private void SwitchTab(int targetTab)
    {
        if (targetTab == _currentTab) return;
        int prev = _currentTab;
        _currentTab = targetTab;

        // Smoothly glide floating dock pill with elastic stretch!
        double targetX = targetTab * 126.0; // 120 width + 6 margin
        var slideAnim = new DoubleAnimation(targetX, TimeSpan.FromMilliseconds(280))
        {
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
        };
        DockIndicatorTranslate.BeginAnimation(TranslateTransform.XProperty, slideAnim);

        var stretch = new DoubleAnimationUsingKeyFrames();
        stretch.KeyFrames.Add(new EasingDoubleKeyFrame(1.09, KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(130))));
        stretch.KeyFrames.Add(new EasingDoubleKeyFrame(1.0, KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(280))));
        DockIndicatorScale.BeginAnimation(ScaleTransform.ScaleXProperty, stretch);

        var c0 = targetTab == 0 ? Res("XtuPrimary") : Res("XtuTextSecondary");
        var c1 = targetTab == 1 ? Res("XtuPrimary") : Res("XtuTextSecondary");
        var c2 = targetTab == 2 ? Res("XtuPrimary") : Res("XtuTextSecondary");
        TxtDock0.Foreground = c0; IconDock0.Fill = c0;
        TxtDock1.Foreground = c1; IconDock1.Fill = c1;
        TxtDock2.Foreground = c2; IconDock2.Fill = c2;

        UIElement[] tabs = [TabHome, TabDevices, TabSettings];
        for (int i = 0; i < tabs.Length; i++)
            tabs[i].Visibility = i == targetTab ? Visibility.Visible : Visibility.Collapsed;

        // Smooth horizontal slide + fade transition for incoming page
        var incoming = tabs[targetTab];
        var tf = new TranslateTransform { X = targetTab > prev ? 28 : -28 };
        incoming.RenderTransform = tf;
        incoming.Opacity = 0;
        tf.BeginAnimation(TranslateTransform.XProperty, new DoubleAnimation(0, TimeSpan.FromMilliseconds(240))
        {
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
        });
        incoming.BeginAnimation(OpacityProperty, new DoubleAnimation(1, TimeSpan.FromMilliseconds(220)));

        if (targetTab == 1)
        {
            RenderModeCards();
            _ = RefreshOnlineDevicesAsync();
        }
        else if (targetTab == 2)
        {
            LoadSettingsUi();
        }
        else
        {
            RefreshDashboardMeta();
        }
    }

    private void RenderSnapshot(GuardSnapshot snap)
    {
        var (outerKey, innerKey, ctaText) = snap.UiState switch
        {
            GuardUiState.ONLINE => ("XtuStatusOnlineSoft", "XtuStatusOnline", "重新检测连接"),
            GuardUiState.WORKING => ("XtuPrimarySoft", "XtuPrimary", "连接中..."),
            GuardUiState.PORTAL_REQUIRED or GuardUiState.COOLDOWN => ("XtuStatusWarnSoft", "XtuStatusWarn", "一键连网"),
            GuardUiState.HARD_FUSE => ("XtuStatusErrorSoft", "XtuStatusError", "核对账号后重试"),
            _ => ("XtuStatusIdleSoft", "XtuStatusIdle", "重新检测网络")
        };

        OrbOuter.Fill = Res(outerKey);
        OrbMid.Fill = Res(outerKey);
        OrbInner.Fill = Res(innerKey);
        TxtHeroTitle.Text = snap.Title;
        TxtHeroSub.Text = snap.Detail;
        BtnPrimaryConnect.Content = ctaText;
        BtnPrimaryConnect.IsEnabled = snap.UiState != GuardUiState.WORKING;

        if (_trayIcon is not null)
        {
            var tip = $"XTU Net Guard · {snap.Title}";
            _trayIcon.Text = tip.Length > 63 ? tip[..63] : tip;
        }

        RefreshDashboardMeta();
    }

    private void RefreshDashboardMeta()
    {
        var creds = _app.SecureStore.LoadCredentials();
        CardQuickSetup.Visibility = creds is null ? Visibility.Visible : Visibility.Collapsed;

        var s = _app.Settings.Current;
        TxtBentoMode.Text = s.HandoverMode == HandoverMode.PERSONAL_SEAMLESS ? "智能无感切换" : "安全确认模式";
        var protCount = Math.Max(s.ProtectedIps.Count, Math.Min(s.ProtectedSessionKeys.Count, 2));
        TxtBentoProtected.Text = protCount > 0 ? $"已锁定保护 {protCount} 台电脑" : "点击管理在线设备";
        TxtBentoPcGuard.Text = s.AutoProtectThisPc && s.HeartbeatEnabled ? "自动保护 + 240s 心跳" : "按自定义策略守护";
    }

    private async Task RefreshLiveTrafficAsync()
    {
        if (_exiting || Interlocked.CompareExchange(ref _trafficRefreshInFlight, 1, 0) != 0) return;
        try
        {
            var state = _app.Coordinator.CurrentSnapshot.UiState;
            var isOnline = state == GuardUiState.ONLINE;
            var snap = await Task.Run(() => _app.MonthlyTraffic.SampleForState(state));
            if (_exiting) return;

            TxtTrafficMonth.Text = MonthlyTrafficStore.FormatMonthLabel(snap.MonthKey);
            TxtLiveSpeed.Text = isOnline
                ? $"↓ {MonthlyTrafficStore.FormatSpeed(snap.RxBytesPerSec)}  ↑ {MonthlyTrafficStore.FormatSpeed(snap.TxBytesPerSec)}"
                : "待连校园网";
            TxtTrafficMain.Text = MonthlyTrafficStore.FormatBytes(snap.MonthTotalBytes);
            var tail = !string.IsNullOrWhiteSpace(snap.SourceLabel)
                ? snap.SourceLabel
                : (isOnline ? "本机网卡实时统计" : "断网重连自动续计");
            TxtTrafficSub.Text = $"下载 {MonthlyTrafficStore.FormatBytes(snap.MonthRxBytes)} · 上传 {MonthlyTrafficStore.FormatBytes(snap.MonthTxBytes)} · {tail}";
        }
        catch { }
        finally
        {
            Volatile.Write(ref _trafficRefreshInFlight, 0);
        }
    }

    private async Task RunManualConnectAsync(string captchaCode = "", CasCaptchaChallenge? pending = null)
    {
        if (_app.SecureStore.LoadCredentials() is null)
        {
            CardQuickSetup.Visibility = Visibility.Visible;
            TxtQuickUser.Focus();
            return;
        }
        var outcome = await _app.Coordinator.ConnectAsync(HandoverTrigger.USER_MANUAL, captchaCode, pending);
        if (outcome.CaptchaChallenge is not null)
        {
            var code = GlassDialogs.ShowCaptcha(this, outcome.CaptchaChallenge);
            if (!string.IsNullOrWhiteSpace(code))
                await RunManualConnectAsync(code, outcome.CaptchaChallenge);
        }
        else if (outcome.Snapshot.ManualSelectDevices is { Count: > 0 } devices)
        {
            var s = _app.Settings.Current;
            var picked = GlassDialogs.ShowManualDevicePicker(this, devices, s.ProtectedSessionKeys, s.ProtectedIps, s.ProtectedMacs);
            if (picked is not null)
                await _app.Coordinator.KickDeviceAndConnectAsync(picked);
        }
    }

    private async Task RefreshOnlineDevicesAsync(string captchaCode = "", CasCaptchaChallenge? pending = null)
    {
        TxtOnlineSummary.Text = "正在查询在线设备...";
        var res = await _app.Coordinator.FetchOnlineDevicesAsync(captchaCode, pending);
        if (res.IsSuccess && res.Data is not null)
        {
            RenderOnlineDevices(res.Data);
            RefreshDashboardMeta();
        }
        else if (res.Status == SelfServiceStatus.CaptchaRequired && res.Challenge is not null)
        {
            TxtOnlineSummary.Text = "需要输入一次安全验证码";
            var code = GlassDialogs.ShowCaptcha(this, res.Challenge);
            if (!string.IsNullOrWhiteSpace(code))
                await RefreshOnlineDevicesAsync(code, res.Challenge);
        }
        else
        {
            TxtOnlineSummary.Text = string.IsNullOrWhiteSpace(res.Message) ? "查询在线设备失败" : res.Message;
        }
    }

    private void RenderOnlineDevices(List<OnlineDevice> devices)
    {
        PanelOnlineDevices.Children.Clear();
        TxtOnlineSummary.Text = $"当前在线 {devices.Count} 台（上限 2 台）";
        if (devices.Count == 0)
        {
            PanelOnlineDevices.Children.Add(new TextBlock
            {
                Text = "当前账号下暂无在线设备",
                Foreground = Res("XtuTextMuted"),
                FontSize = 12.5,
                Margin = new Thickness(0, 8, 0, 4)
            });
            return;
        }

        var s = _app.Settings.Current;
        foreach (var dev in devices)
        {
            var isProt = dev.IsServerTaggedProtected ||
                         (!string.IsNullOrWhiteSpace(dev.SessionKey) && s.ProtectedSessionKeys.Contains(dev.SessionKey)) ||
                         (!string.IsNullOrWhiteSpace(dev.Ip) && s.ProtectedIps.Contains(dev.Ip)) ||
                         s.ProtectedMacs.Contains(dev.Mac);

            var card = new Border
            {
                Margin = new Thickness(0, 8, 0, 0),
                Padding = new Thickness(16, 12, 16, 12),
                CornerRadius = new CornerRadius(16),
                Background = Res("XtuCardElevated"),
                BorderBrush = Res("XtuStroke"),
                BorderThickness = new Thickness(1)
            };

            var root = new StackPanel();

            var top = new Grid();
            var title = new TextBlock
            {
                Text = dev.CleanDisplayName,
                FontSize = 14.5,
                FontWeight = FontWeights.Bold,
                Foreground = Res("XtuTextPrimary")
            };
            var tags = new List<string>();
            if (dev.IsCurrentDevice) tags.Add("本电脑");
            if (isProt) tags.Add("已锁定保护");
            else if (dev.IsServerTaggedMobile) tags.Add("移动端");

            var badge = new TextBlock
            {
                Text = string.Join(" · ", tags),
                HorizontalAlignment = System.Windows.HorizontalAlignment.Right,
                FontSize = 11.5,
                FontWeight = FontWeights.Bold,
                Foreground = isProt ? Res("XtuPrimary") : (dev.IsCurrentDevice ? Res("XtuStatusOnline") : Res("XtuGold"))
            };
            top.Children.Add(title);
            top.Children.Add(badge);
            root.Children.Add(top);

            root.Children.Add(new TextBlock
            {
                Text = $"IP {dev.Ip}  ·  在线 {dev.OnlineDuration}  ·  {MacNormalizer.FormatColon(dev.Mac)}",
                Margin = new Thickness(0, 4, 0, 0),
                FontFamily = new System.Windows.Media.FontFamily("Consolas"),
                FontSize = 11.5,
                Foreground = Res("XtuTextSecondary")
            });

            if (dev.BindNoSense && !string.IsNullOrWhiteSpace(dev.NoSenseUuid))
            {
                var mabRow = new Grid { Margin = new Thickness(0, 8, 0, 0) };
                mabRow.Children.Add(new TextBlock
                {
                    Text = isProt ? "已开网关无感(MAB) · 主力电脑可保留" : "已开网关无感(MAB)：移动端连 Wi-Fi 会绕过 App 挤掉电脑",
                    Foreground = Res("XtuStatusWarn"),
                    FontSize = 11.5,
                    VerticalAlignment = VerticalAlignment.Center
                });
                var btnMab = new WpfButton
                {
                    Content = "关闭无感",
                    HorizontalAlignment = System.Windows.HorizontalAlignment.Right,
                    Height = 28,
                    Padding = new Thickness(12, 0, 12, 0),
                    Style = (Style)FindResource("PillTonalButton"),
                    Background = Res("XtuStatusWarnSoft"),
                    Foreground = Res("XtuStatusWarn"),
                    FontSize = 11.5
                };
                btnMab.Click += async (_, _) =>
                {
                    if (GlassDialogs.ShowConfirm(this, "关闭网关无感认证 (MAB)？", $"设备：{dev.CleanDisplayName}\n关闭后该设备不再由校园网关直接静默认证挤掉电脑。", "确认关闭", "取消"))
                    {
                        TxtOnlineSummary.Text = $"正在关闭 {dev.CleanDisplayName} 的无感认证...";
                        var u = await _app.Coordinator.UnbindNoSenseAsync(dev);
                        if (u.IsSuccess && u.Data is not null) RenderOnlineDevices(u.Data);
                        else await RefreshOnlineDevicesAsync();
                    }
                };
                mabRow.Children.Add(btnMab);
                root.Children.Add(mabRow);
            }

            var actions = new StackPanel { Orientation = System.Windows.Controls.Orientation.Horizontal, Margin = new Thickness(0, 10, 0, 0) };
            var btnProt = new WpfButton
            {
                Content = isProt ? "取消锁定" : "锁定保护此会话",
                Height = 32,
                Padding = new Thickness(14, 0, 14, 0),
                Style = (Style)FindResource("PillTonalButton")
            };
            btnProt.Click += async (_, _) =>
            {
                await _app.Coordinator.ToggleProtectDeviceAsync(dev, !isProt);
                await RefreshOnlineDevicesAsync();
            };

            var btnKick = new WpfButton
            {
                Content = dev.IsCurrentDevice ? "本机下线" : "下线",
                Margin = new Thickness(8, 0, 0, 0),
                Height = 32,
                Padding = new Thickness(16, 0, 16, 0),
                Style = (Style)FindResource("PillTonalButton"),
                Background = Res("XtuStatusErrorSoft"),
                Foreground = Res("XtuStatusError")
            };
            btnKick.Click += async (_, _) =>
            {
                if (GlassDialogs.ShowConfirm(this, dev.IsCurrentDevice ? "下线本电脑？" : "下线这台设备？",
                    $"设备：{dev.CleanDisplayName}\nIP：{dev.Ip}\n\n注意：湘大校园网网关存在缓存延迟，提交后约需等待 30 秒才会彻底断开生效。", "立即下线", "取消", danger: true))
                {
                    TxtOnlineSummary.Text = $"正在提交下线指令（{dev.CleanDisplayName}）...";
                    var k = await _app.Coordinator.KickDeviceAsync(dev);
                    if (k.IsSuccess)
                    {
                        if (k.Data is not null) RenderOnlineDevices(k.Data);
                        StartKickGatewayCountdown(dev.CleanDisplayName, dev.SessionKey);
                    }
                    else
                    {
                        TxtOnlineSummary.Text = string.IsNullOrWhiteSpace(k.Message) ? "下线提交失败，请重试" : k.Message;
                    }
                }
            };

            actions.Children.Add(btnProt);
            actions.Children.Add(btnKick);
            root.Children.Add(actions);

            card.Child = root;
            PanelOnlineDevices.Children.Add(card);
        }
    }

    private void StartKickGatewayCountdown(string name, string kickedUuid)
    {
        try { _kickCountdownCts?.Cancel(); } catch { }
        try { _kickCountdownCts?.Dispose(); } catch { }
        var localCts = new CancellationTokenSource();
        _kickCountdownCts = localCts;
        _kickCountdownActive = true;
        var ct = localCts.Token;
        _ = Task.Run(async () =>
        {
            try
            {
                for (int rem = 30; rem >= 1; rem--)
                {
                    if (ct.IsCancellationRequested || _exiting) return;
                    SafeUiInvoke(() => TxtOnlineSummary.Text = $"已下线 {name} · 校园网网关生效倒计时 {rem}s");
                    if (rem is 22 or 12 or 1)
                    {
                        var res = await _app.Coordinator.FetchOnlineDevicesAsync();
                        if (ct.IsCancellationRequested || _exiting) return;
                        if (res.IsSuccess && res.Data is not null)
                        {
                            var still = !string.IsNullOrWhiteSpace(kickedUuid) && res.Data.Any(d => d.SessionKey == kickedUuid);
                            SafeUiInvoke(() => RenderOnlineDevices(res.Data));
                            if (!still && rem <= 22)
                            {
                                SafeUiInvoke(() => TxtOnlineSummary.Text = $"已下线 {name}（如对方仍短暂有网，属校园网约 30 秒缓存）");
                                return;
                            }
                        }
                    }
                    try { await Task.Delay(1000, ct); } catch { return; }
                }
                SafeUiInvoke(() => { _ = RefreshOnlineDevicesAsync(); });
            }
            finally
            {
                if (ReferenceEquals(_kickCountdownCts, localCts))
                    _kickCountdownActive = false;
            }
        }, CancellationToken.None);
    }

    private void RenderModeCards()
    {
        var seamless = _app.Settings.Current.HandoverMode == HandoverMode.PERSONAL_SEAMLESS;
        CardModeSeamless.BorderBrush = seamless ? Res("XtuPrimary") : Res("XtuStroke");
        CardModeSeamless.BorderThickness = new Thickness(seamless ? 2 : 1);
        BadgeModeSeamless.Visibility = seamless ? Visibility.Visible : Visibility.Collapsed;

        CardModeStrict.BorderBrush = !seamless ? Res("XtuPrimary") : Res("XtuStroke");
        CardModeStrict.BorderThickness = new Thickness(!seamless ? 2 : 1);
        BadgeModeStrict.Visibility = !seamless ? Visibility.Visible : Visibility.Collapsed;
    }

    private void LoadSettingsUi()
    {
        var creds = _app.SecureStore.LoadCredentials();
        if (creds is not null)
        {
            TxtSettingsUser.Text = creds.StudentId;
            TxtSettingsPass.Password = creds.Password;
        }
        var s = _app.Settings.Current;
        ChkAutoProtectPc.IsChecked = s.AutoProtectThisPc;
        ChkHeartbeat.IsChecked = s.HeartbeatEnabled;
        ChkWakeReconnect.IsChecked = s.AutoReconnectOnWake;
        ChkCloseToTray.IsChecked = s.MinimizeToTrayOnClose;
        ChkAutoStart.IsChecked = SettingsStore.IsAutoStartEnabled();
        BtnCheckUpdate.Content = $"检查新版本 (v{WindowsUpdateChecker.CurrentVersion})";
        TxtMaskedLogs.Text = s.MaskedLogs.Count == 0
            ? "暂无运行日志"
            : string.Join(Environment.NewLine, s.MaskedLogs.AsEnumerable().Reverse());
    }

    // Event Handlers
    private void DockTab0_Click(object sender, RoutedEventArgs e) => SwitchTab(0);
    private void DockTab1_Click(object sender, RoutedEventArgs e) => SwitchTab(1);
    private void DockTab2_Click(object sender, RoutedEventArgs e) => SwitchTab(2);
    private void CardBentoDevices_Click(object sender, RoutedEventArgs e) => SwitchTab(1);
    private void BtnPrimaryConnect_Click(object sender, RoutedEventArgs e) => _ = RunManualConnectAsync();
    private void BtnRefreshDevices_Click(object sender, RoutedEventArgs e) => _ = RefreshOnlineDevicesAsync();
    private void BtnWinMinimize_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void BtnWinMaximize_Click(object sender, RoutedEventArgs e) =>
        WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;

    private void BtnWinClose_Click(object sender, RoutedEventArgs e) => Close();

    private void UpdateThemeGlyph()
    {
        // Pure Fill-only crisp Material Sun (Dark Mode) / Moon (Light Mode) vector glyphs
        IconThemeGlyph.Data = Geometry.Parse(ThemeManager.IsDarkActive
            ? "M6.76,4.84l-1.8,-1.79 -1.41,1.41 1.79,1.79 1.42,-1.41zM4,10.5H1v2h3v-2zM13,0.55h-2V3.5h2V0.55zM20.45,4.46l-1.41,-1.41 -1.79,1.79 1.41,1.41 1.79,-1.79zM17.24,18.16l1.79,1.8 1.41,-1.41 -1.8,-1.79 -1.4,1.4zM20,10.5v2h3v-2h-3zM12,5.5c-3.31,0 -6,2.69 -6,6s2.69,6 6,6 6,-2.69 6,-6 -2.69,-6 -6,-6zM11,22.45h2V19.5h-2v2.95zM3.55,18.54l1.41,1.41 1.79,-1.8 -1.41,-1.41 -1.79,1.8z"
            : "M12,3a9,9 0 1,0 9,9c0,-0.46 -0.04,-0.92 -0.1,-1.36a5.389,5.389 0 0,1 -4.4,2.26 5.403,5.403 0 0,1 -3.14,-9.8c-0.44,-0.06 -0.9,-0.1 -1.36,-0.1z");
    }

    private void BtnHelpGuide_Click(object sender, RoutedEventArgs e)
    {
        GlassDialogs.ShowOnboardingGuide(this);
        _app.Settings.Update(s => s.OnboardingCompleted = true);
    }

    private void BtnToggleTheme_Click(object sender, RoutedEventArgs e)
    {
        var nextDark = !ThemeManager.IsDarkActive;
        _app.Settings.Update(s => s.ThemeMode = nextDark ? "Dark" : "Light");
        ThemeManager.ApplyTheme(System.Windows.Application.Current.Resources, nextDark, this);
        UpdateThemeGlyph();
        var c0 = _currentTab == 0 ? Res("XtuPrimary") : Res("XtuTextSecondary");
        var c1 = _currentTab == 1 ? Res("XtuPrimary") : Res("XtuTextSecondary");
        var c2 = _currentTab == 2 ? Res("XtuPrimary") : Res("XtuTextSecondary");
        TxtDock0.Foreground = c0; IconDock0.Fill = c0;
        TxtDock1.Foreground = c1; IconDock1.Fill = c1;
        TxtDock2.Foreground = c2; IconDock2.Fill = c2;
        RenderSnapshot(_app.Coordinator.CurrentSnapshot);
        RenderModeCards();
        if (_app.Coordinator.OnlineDevices.Count > 0)
            RenderOnlineDevices(_app.Coordinator.OnlineDevices);
    }

    private async void BtnCheckUpdate_Click(object sender, RoutedEventArgs e)
    {
        BtnCheckUpdate.IsEnabled = false;
        BtnCheckUpdate.Content = "正在检查更新...";
        try
        {
            var res = await WindowsUpdateChecker.CheckLatestReleaseAsync();
            var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            if (res.Status == UpdateCheckStatus.UpdateAvailable && res.Release is not null)
            {
                _app.Settings.Update(s => s.LastUpdateCheckEpochMs = nowMs);
                PresentUpdateModal(res.Release);
            }
            else if (res.Status == UpdateCheckStatus.UpToDate)
            {
                _app.Settings.Update(s => s.LastUpdateCheckEpochMs = nowMs);
                GlassDialogs.ShowConfirm(this, "已是最新版本", $"当前版本 v{WindowsUpdateChecker.CurrentVersion} 已是 GitHub 最新版本。", "好的", "关闭");
            }
            else
            {
                GlassDialogs.ShowConfirm(this, "检查更新失败", res.Message, "知道了", "关闭");
            }
        }
        finally
        {
            BtnCheckUpdate.IsEnabled = true;
            BtnCheckUpdate.Content = $"检查新版本 (v{WindowsUpdateChecker.CurrentVersion})";
        }
    }

    private async void BtnCreateDesktopShortcut_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var exe = Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "XtuNetGuard.exe");
            var ico = Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico");
            var desktop = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
            var lnk = Path.Combine(desktop, "XTU Net Guard.lnk");
            var ok = await Task.Run(() =>
            {
                var ps = $"$s=(New-Object -ComObject WScript.Shell).CreateShortcut('{lnk.Replace("'", "''")}');$s.TargetPath='{exe.Replace("'", "''")}';$s.WorkingDirectory='{Path.GetDirectoryName(exe)!.Replace("'", "''")}';$s.IconLocation='{ico.Replace("'", "''")}';$s.Description='湘潭大学校园网守护';$s.Save()";
                var encoded = Convert.ToBase64String(System.Text.Encoding.Unicode.GetBytes(ps));
                var psi = new System.Diagnostics.ProcessStartInfo("powershell.exe", $"-NoProfile -WindowStyle Hidden -EncodedCommand {encoded}")
                {
                    UseShellExecute = false,
                    CreateNoWindow = true
                };
                using var p = System.Diagnostics.Process.Start(psi);
                if (p is null) return false;
                if (!p.WaitForExit(5000)) return false;
                return p.ExitCode == 0 && File.Exists(lnk);
            });
            if (ok)
                GlassDialogs.ShowConfirm(this, "已创建桌面快捷图标", "已在 Windows 桌面生成「XTU Net Guard」快捷方式，随时双击即可打开。", "好的", "关闭");
            else
                GlassDialogs.ShowConfirm(this, "创建失败", "未能生成桌面快捷方式，请检查安全软件拦截。", "知道了", "关闭");
        }
        catch (Exception ex)
        {
            GlassDialogs.ShowConfirm(this, "创建失败", ex.Message, "知道了", "关闭");
        }
    }

    private void BtnQuickSaveConnect_Click(object sender, RoutedEventArgs e)
    {
        var u = TxtQuickUser.Text.Trim();
        var p = TxtQuickPass.Password;
        if (string.IsNullOrWhiteSpace(u) || string.IsNullOrEmpty(p))
        {
            GlassDialogs.ShowConfirm(this, "请完整填写账号", "请填写湘大学号和校园网密码。", "知道了", "关闭");
            return;
        }
        _app.SecureStore.SaveCredentials(u, p);
        _app.SecureStore.ClearSelfCookies();
        _app.Coordinator.ClearHardFuse();
        _app.Settings.AppendMaskedLog("首次引导完成：已使用 DPAPI 加密保存账号", u, p);
        CardQuickSetup.Visibility = Visibility.Collapsed;
        _ = RunManualConnectAsync();
    }

    private void BtnSaveAccount_Click(object sender, RoutedEventArgs e)
    {
        var u = TxtSettingsUser.Text.Trim();
        var p = TxtSettingsPass.Password;
        if (string.IsNullOrWhiteSpace(u) || string.IsNullOrEmpty(p))
        {
            GlassDialogs.ShowConfirm(this, "提示", "请完整填写湘大学号和校园网密码。", "好的", "关闭");
            return;
        }
        _app.SecureStore.SaveCredentials(u, p);
        _app.SecureStore.ClearSelfCookies();
        _app.Coordinator.ClearHardFuse();
        _app.Settings.AppendMaskedLog("已在设置页通过 Windows DPAPI 加密保存账号", u, p);
        GlassDialogs.ShowConfirm(this, "保存成功", "校园网账号密码已通过 Windows DPAPI 本地加密保存。", "好的", "关闭");
        LoadSettingsUi();
    }

    private void SettingsToggle_Click(object sender, RoutedEventArgs e)
    {
        _app.Settings.Update(s =>
        {
            s.AutoProtectThisPc = ChkAutoProtectPc.IsChecked == true;
            s.HeartbeatEnabled = ChkHeartbeat.IsChecked == true;
            s.AutoReconnectOnWake = ChkWakeReconnect.IsChecked == true;
            s.MinimizeToTrayOnClose = ChkCloseToTray.IsChecked == true;
        });
        RefreshDashboardMeta();
    }

    private void ChkAutoStart_Click(object sender, RoutedEventArgs e)
    {
        var enable = ChkAutoStart.IsChecked == true;
        if (!SettingsStore.SetAutoStartEnabled(enable))
        {
            ChkAutoStart.IsChecked = !enable;
            GlassDialogs.ShowConfirm(this, "开机自启设置失败", "写入当前用户启动项失败，请检查安全软件拦截。", "知道了", "关闭");
        }
    }

    private void CardModeSeamless_Click(object sender, RoutedEventArgs e)
    {
        if (_app.Settings.Current.HandoverMode == HandoverMode.PERSONAL_SEAMLESS) return;
        if (GlassDialogs.ShowConfirm(this, "开启「智能无感切换」？", "牢牢保护主力电脑，满 2 台时自动静默下线另一台非保护的手机/平板。\n请确认该校园网账号仅由你本人使用。", "确认开启", "先不用"))
        {
            _app.Settings.Update(s => s.HandoverMode = HandoverMode.PERSONAL_SEAMLESS);
            RenderModeCards();
            RefreshDashboardMeta();
        }
    }

    private void CardModeStrict_Click(object sender, RoutedEventArgs e)
    {
        _app.Settings.Update(s => s.HandoverMode = HandoverMode.STRICT);
        RenderModeCards();
        RefreshDashboardMeta();
    }

    private static bool TrySetClipboardText(string text)
    {
        for (int i = 0; i < 3; i++)
        {
            try
            {
                System.Windows.Clipboard.SetDataObject(text, true);
                return true;
            }
            catch
            {
                Thread.Sleep(60);
            }
        }
        return false;
    }

    private void BtnCopySync_Click(object sender, RoutedEventArgs e)
    {
        var s = _app.Settings.Current;
        var code = ConfigSyncCodec.Encode(new SyncPayload(s.HandoverMode, s.ProtectedMacs, s.PreemptibleRules));
        if (TrySetClipboardText(code))
            GlassDialogs.ShowConfirm(this, "已复制同步口令", "同步口令（不含密码）已复制到剪贴板，可在安卓版 XTU Net Guard 中粘贴导入。", "好的", "关闭");
        else
            GlassDialogs.ShowConfirm(this, "剪贴板暂被占用", "请稍后再试一次复制同步口令。", "知道了", "关闭");
    }

    private void BtnImportSync_Click(object sender, RoutedEventArgs e)
    {
        var text = "";
        try { text = System.Windows.Clipboard.ContainsText() ? System.Windows.Clipboard.GetText() : ""; } catch { }
        var payload = ConfigSyncCodec.Decode(text);
        if (payload is null)
        {
            GlassDialogs.ShowConfirm(this, "未找到有效口令", "剪贴板里未检测到 XTUNG1: 开头的同步口令。", "知道了", "关闭");
            return;
        }
        var label = payload.Mode == HandoverMode.PERSONAL_SEAMLESS ? "智能无感切换" : "安全确认模式";
        if (GlassDialogs.ShowConfirm(this, "导入多端配置？", $"将同步切换模式为：{label}\n受保护设备记录：{payload.ProtectedMacs.Count} 条", "立即同步", "取消"))
        {
            _app.Settings.Update(s =>
            {
                s.HandoverMode = payload.Mode;
                s.ProtectedMacs = new HashSet<string>(payload.ProtectedMacs, StringComparer.OrdinalIgnoreCase);
                s.PreemptibleRules = new List<PreemptibleRule>(payload.PreemptibleRules);
            });
            RenderModeCards();
            RefreshDashboardMeta();
            GlassDialogs.ShowConfirm(this, "同步成功", "多端配置已同步完成。", "好的", "关闭");
        }
    }

    private void BtnCopyDiag_Click(object sender, RoutedEventArgs e)
    {
        var creds = _app.SecureStore.LoadCredentials();
        if (TrySetClipboardText(_app.Settings.BuildDiagnosticBundle(creds?.StudentId)))
            GlassDialogs.ShowConfirm(this, "已复制脱敏诊断报告", "已隐藏学号、密码、内网 IP 与 MAC 地址，可直接用于排查反馈。", "好的", "关闭");
        else
            GlassDialogs.ShowConfirm(this, "剪贴板暂被占用", "请稍后再试一次复制诊断报告。", "知道了", "关闭");
    }
}
