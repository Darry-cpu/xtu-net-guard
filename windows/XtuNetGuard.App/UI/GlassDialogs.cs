using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Effects;
using System.Windows.Media.Imaging;
using XtuNetGuard.App.Services;
using XtuNetGuard.Core.Models;
using WpfBrush = System.Windows.Media.Brush;
using WpfButton = System.Windows.Controls.Button;
using WpfOrientation = System.Windows.Controls.Orientation;
using WpfHorizontalAlignment = System.Windows.HorizontalAlignment;

namespace XtuNetGuard.App.UI;

public enum UpdateDialogAction
{
    Skipped,
    IgnoreVersion,
    RestartingToApply
}

/// <summary>
/// Liquid-Glass rounded modal dialogs for Windows matching Android GlassDialogHelper:
/// Confirm, Captcha, STRICT Manual Device Picker, and 3-Step Beginner Onboarding Guide.
/// </summary>
public static class GlassDialogs
{
    private static WpfBrush Res(string key) => (WpfBrush)System.Windows.Application.Current.Resources[key];

    private static Window CreateGlassShell(Window? owner, double width, out StackPanel content)
    {
        // Guard against --minimized / hidden owner windows (setting Owner on an unshown Window throws InvalidOperationException!)
        bool validOwner = owner is not null &&
                          owner.IsVisible &&
                          new System.Windows.Interop.WindowInteropHelper(owner).Handle != IntPtr.Zero;
        var win = new Window
        {
            Owner = validOwner ? owner : null,
            WindowStyle = WindowStyle.None,
            AllowsTransparency = true,
            Background = System.Windows.Media.Brushes.Transparent,
            ResizeMode = ResizeMode.NoResize,
            SizeToContent = SizeToContent.Height,
            Width = width,
            ShowInTaskbar = !validOwner,
            Topmost = !validOwner,
            WindowStartupLocation = validOwner ? WindowStartupLocation.CenterOwner : WindowStartupLocation.CenterScreen
        };

        var outer = new Border
        {
            Margin = new Thickness(18),
            CornerRadius = new CornerRadius(24),
            Background = Res("XtuDialogBg"),
            BorderBrush = Res("XtuStroke"),
            BorderThickness = new Thickness(1.2),
            Padding = new Thickness(24, 22, 24, 22),
            Effect = new DropShadowEffect
            {
                BlurRadius = 28,
                ShadowDepth = 8,
                Opacity = ThemeManager.IsDarkActive ? 0.55 : 0.18,
                Color = Colors.Black
            }
        };

        content = new StackPanel { Orientation = WpfOrientation.Vertical };
        outer.Child = content;
        var scaleTf = new ScaleTransform(0.95, 0.95);
        outer.RenderTransformOrigin = new System.Windows.Point(0.5, 0.5);
        outer.RenderTransform = scaleTf;
        outer.Opacity = 0;
        win.Loaded += (_, _) =>
        {
            var ease = new System.Windows.Media.Animation.CubicEase { EasingMode = System.Windows.Media.Animation.EasingMode.EaseOut };
            outer.BeginAnimation(UIElement.OpacityProperty, new System.Windows.Media.Animation.DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(200)) { EasingFunction = ease });
            scaleTf.BeginAnimation(ScaleTransform.ScaleXProperty, new System.Windows.Media.Animation.DoubleAnimation(0.95, 1, TimeSpan.FromMilliseconds(220)) { EasingFunction = ease });
            scaleTf.BeginAnimation(ScaleTransform.ScaleYProperty, new System.Windows.Media.Animation.DoubleAnimation(0.95, 1, TimeSpan.FromMilliseconds(220)) { EasingFunction = ease });
        };
        win.Content = outer;
        return win;
    }

    private static WpfButton CreatePillButton(string text, bool primary, bool danger = false)
    {
        var bg = danger ? Res("XtuStatusErrorSoft") : (primary ? Res("XtuPrimary") : Res("XtuTonalBtnBg"));
        var fg = danger ? Res("XtuStatusError") : (primary ? System.Windows.Media.Brushes.White : Res("XtuTonalBtnText"));
        var btn = new WpfButton
        {
            Content = text,
            Height = 40,
            Padding = new Thickness(18, 0, 18, 0),
            Foreground = fg,
            Background = bg,
            BorderThickness = new Thickness(0),
            FontSize = 13,
            FontWeight = FontWeights.SemiBold,
            Cursor = System.Windows.Input.Cursors.Hand
        };
        var template = new ControlTemplate(typeof(WpfButton));
        var borderFactory = new FrameworkElementFactory(typeof(Border));
        borderFactory.SetValue(Border.CornerRadiusProperty, new CornerRadius(22));
        borderFactory.SetBinding(Border.BackgroundProperty, new System.Windows.Data.Binding("Background") { RelativeSource = System.Windows.Data.RelativeSource.TemplatedParent });
        borderFactory.SetBinding(Border.PaddingProperty, new System.Windows.Data.Binding("Padding") { RelativeSource = System.Windows.Data.RelativeSource.TemplatedParent });
        var cpFactory = new FrameworkElementFactory(typeof(ContentPresenter));
        cpFactory.SetValue(ContentPresenter.HorizontalAlignmentProperty, WpfHorizontalAlignment.Center);
        cpFactory.SetValue(ContentPresenter.VerticalAlignmentProperty, VerticalAlignment.Center);
        borderFactory.AppendChild(cpFactory);
        template.VisualTree = borderFactory;
        btn.Template = template;
        return btn;
    }

    public static bool ShowConfirm(Window? owner, string title, string message, string confirmText = "确认", string cancelText = "取消", bool danger = false)
    {
        bool confirmed = false;
        var win = CreateGlassShell(owner, 430, out var sp);

        sp.Children.Add(new TextBlock
        {
            Text = title,
            FontSize = 18,
            FontWeight = FontWeights.Bold,
            Foreground = Res("XtuTextPrimary"),
            TextAlignment = TextAlignment.Center,
            TextWrapping = TextWrapping.Wrap
        });
        sp.Children.Add(new TextBlock
        {
            Text = message,
            Margin = new Thickness(0, 12, 0, 0),
            FontSize = 13.5,
            LineHeight = 21,
            Foreground = Res("XtuTextSecondary"),
            TextWrapping = TextWrapping.Wrap
        });

        var row = new Grid { Margin = new Thickness(0, 22, 0, 0) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(10) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var btnCancel = CreatePillButton(cancelText, primary: false);
        btnCancel.Click += (_, _) => { confirmed = false; win.Close(); };
        Grid.SetColumn(btnCancel, 0);

        var btnOk = CreatePillButton(confirmText, primary: !danger, danger: danger);
        btnOk.Click += (_, _) => { confirmed = true; win.Close(); };
        Grid.SetColumn(btnOk, 2);

        row.Children.Add(btnCancel);
        row.Children.Add(btnOk);
        sp.Children.Add(row);

        win.ShowDialog();
        return confirmed;
    }

    public static string? ShowCaptcha(Window? owner, CasCaptchaChallenge challenge)
    {
        string? result = null;
        var win = CreateGlassShell(owner, 420, out var sp);

        sp.Children.Add(new TextBlock
        {
            Text = "安全验证码",
            FontSize = 18,
            FontWeight = FontWeights.Bold,
            Foreground = Res("XtuTextPrimary"),
            TextAlignment = TextAlignment.Center
        });
        sp.Children.Add(new TextBlock
        {
            Text = challenge.HintMessage,
            Margin = new Thickness(0, 8, 0, 0),
            FontSize = 13,
            Foreground = Res("XtuTextSecondary"),
            TextAlignment = TextAlignment.Center,
            TextWrapping = TextWrapping.Wrap
        });

        if (challenge.ImageBytes is { Length: > 0 })
        {
            try
            {
                var bmp = new BitmapImage();
                using var ms = new MemoryStream(challenge.ImageBytes);
                bmp.BeginInit();
                bmp.CacheOption = BitmapCacheOption.OnLoad;
                bmp.StreamSource = ms;
                bmp.EndInit();
                bmp.Freeze();
                sp.Children.Add(new System.Windows.Controls.Image
                {
                    Source = bmp,
                    Height = 56,
                    Margin = new Thickness(0, 14, 0, 0),
                    Stretch = Stretch.Uniform
                });
            }
            catch { }
        }

        var box = new System.Windows.Controls.TextBox
        {
            Margin = new Thickness(0, 14, 0, 0),
            Height = 40,
            FontSize = 15,
            Padding = new Thickness(12, 8, 12, 8),
            Background = Res("XtuCardElevated"),
            Foreground = Res("XtuTextPrimary"),
            BorderBrush = Res("XtuStroke"),
            BorderThickness = new Thickness(1)
        };
        sp.Children.Add(box);

        var row = new Grid { Margin = new Thickness(0, 18, 0, 0) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(10) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var btnCancel = CreatePillButton("取消", false);
        btnCancel.Click += (_, _) => win.Close();
        Grid.SetColumn(btnCancel, 0);

        var btnOk = CreatePillButton("提交验证", true);
        btnOk.Click += (_, _) =>
        {
            var txt = box.Text.Trim();
            if (!string.IsNullOrEmpty(txt)) { result = txt; win.Close(); }
        };
        Grid.SetColumn(btnOk, 2);

        row.Children.Add(btnCancel);
        row.Children.Add(btnOk);
        sp.Children.Add(row);

        win.ShowDialog();
        return result;
    }

    public static OnlineDevice? ShowManualDevicePicker(
        Window? owner,
        List<OnlineDevice> devices,
        IReadOnlySet<string> protUuids,
        IReadOnlySet<string> protIps,
        IReadOnlySet<string> protMacs)
    {
        OnlineDevice? picked = null;
        var win = CreateGlassShell(owner, 480, out var sp);

        sp.Children.Add(new TextBlock
        {
            Text = "安全确认 · 选择要下线的设备",
            FontSize = 18,
            FontWeight = FontWeights.Bold,
            Foreground = Res("XtuTextPrimary"),
            TextAlignment = TextAlignment.Center
        });
        sp.Children.Add(new TextBlock
        {
            Text = "当前已有 2 台设备在线，安全确认模式不会私自踢人。请选择一台下线（湘大网关生效约需 30 秒，释放后自动连网）：",
            Margin = new Thickness(0, 8, 0, 12),
            FontSize = 13,
            LineHeight = 20,
            Foreground = Res("XtuTextSecondary"),
            TextWrapping = TextWrapping.Wrap
        });

        foreach (var dev in devices)
        {
            var isProt = dev.IsServerTaggedProtected ||
                         (!string.IsNullOrWhiteSpace(dev.SessionKey) && protUuids.Contains(dev.SessionKey)) ||
                         (!string.IsNullOrWhiteSpace(dev.Ip) && protIps.Contains(dev.Ip)) ||
                         protMacs.Contains(dev.Mac);

            var card = new Border
            {
                Margin = new Thickness(0, 0, 0, 8),
                Padding = new Thickness(14, 10, 14, 10),
                CornerRadius = new CornerRadius(14),
                Background = Res("XtuCardElevated"),
                BorderBrush = Res("XtuStroke"),
                BorderThickness = new Thickness(1)
            };
            var g = new Grid();
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var info = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
            info.Children.Add(new TextBlock
            {
                Text = isProt ? $"{dev.CleanDisplayName}  [已锁定保护]" : dev.CleanDisplayName,
                FontSize = 14,
                FontWeight = FontWeights.SemiBold,
                Foreground = isProt ? Res("XtuPrimary") : Res("XtuTextPrimary")
            });
            info.Children.Add(new TextBlock
            {
                Text = $"IP {dev.Ip}  ·  在线 {dev.OnlineDuration}",
                Margin = new Thickness(0, 2, 0, 0),
                FontSize = 11.5,
                Foreground = Res("XtuTextSecondary")
            });
            Grid.SetColumn(info, 0);

            var btn = CreatePillButton(isProt ? "强行下线" : "下线并连网", primary: !isProt, danger: isProt);
            btn.Height = 34;
            btn.Margin = new Thickness(10, 0, 0, 0);
            btn.Click += (_, _) => { picked = dev; win.Close(); };
            Grid.SetColumn(btn, 1);

            g.Children.Add(info);
            g.Children.Add(btn);
            card.Child = g;
            sp.Children.Add(card);
        }

        var btnCancel = CreatePillButton("暂不连网（保留当前在线设备）", false);
        btnCancel.Margin = new Thickness(0, 6, 0, 0);
        btnCancel.Click += (_, _) => win.Close();
        sp.Children.Add(btnCancel);

        win.ShowDialog();
        return picked;
    }

    public static void ShowOnboardingGuide(Window? owner)
    {
        var steps = new (string Badge, string Title, string Body)[]
        {
            ("新手引导 · 第 1 / 3 步", "一键直连湘大校园网",
             "1. 在「设置」保存一次湘大学号和校园网密码（采用 Windows DPAPI 加密存储在本地，绝不上传第三方）。\n\n2. 每次开机、休眠唤醒或点击「一键连网」均自动识别真实物理校园网卡直连认证，简单省心。"),
            ("新手引导 · 第 2 / 3 步", "自动保护本电脑 + 联动手机端",
             "1. 本软件默认开启「登录后自动将本电脑标记为 [保护]」，并保持 240 秒轻量心跳防超时掉线。\n\n2. 配合安卓端 XTU Net Guard（关闭手机无感认证 MAB），你的手机和平板在满 2 台时将自动避开电脑、只互换移动端，电脑稳稳不掉线。"),
            ("新手引导 · 第 3 / 3 步", "系统托盘静默守护 & 小贴士",
             "• 点击窗口右上角关闭按钮默认最小化到右下角系统托盘，安静守护网络与记录「本月校园网累计流量」（断网重连自动续计）。\n• 多设备切换支持「智能无感切换」与「安全确认模式」，手机与电脑间可通过设置页的同步口令一键同步配置。\n• 湘大校园网下线指令约需 30 秒生效，软件会自动倒计时并等待名额释放。")
        };

        var win = CreateGlassShell(owner, 470, out var sp);
        int idx = 0;

        var badge = new Border
        {
            HorizontalAlignment = WpfHorizontalAlignment.Center,
            CornerRadius = new CornerRadius(12),
            Background = Res("XtuPrimarySoft"),
            Padding = new Thickness(12, 4, 12, 4)
        };
        var badgeText = new TextBlock { FontSize = 11.5, FontWeight = FontWeights.SemiBold, Foreground = Res("XtuPrimary") };
        badge.Child = badgeText;
        sp.Children.Add(badge);

        var titleText = new TextBlock
        {
            Margin = new Thickness(0, 14, 0, 0),
            FontSize = 19,
            FontWeight = FontWeights.Bold,
            Foreground = Res("XtuTextPrimary"),
            TextAlignment = TextAlignment.Center,
            TextWrapping = TextWrapping.Wrap
        };
        sp.Children.Add(titleText);

        var bodyText = new TextBlock
        {
            Margin = new Thickness(0, 12, 0, 0),
            FontSize = 13.5,
            LineHeight = 22,
            Foreground = Res("XtuTextSecondary"),
            TextWrapping = TextWrapping.Wrap
        };
        sp.Children.Add(bodyText);

        var row = new Grid { Margin = new Thickness(0, 22, 0, 0) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(10) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1.3, GridUnitType.Star) });

        var btnLeft = CreatePillButton("跳过", false);
        var btnRight = CreatePillButton("下一步", true);
        Grid.SetColumn(btnLeft, 0);
        Grid.SetColumn(btnRight, 2);
        row.Children.Add(btnLeft);
        row.Children.Add(btnRight);
        sp.Children.Add(row);

        void Render()
        {
            var s = steps[idx];
            badgeText.Text = s.Badge;
            titleText.Text = s.Title;
            bodyText.Text = s.Body;
            btnLeft.Content = idx == 0 ? "跳过" : "上一步";
            btnRight.Content = idx == steps.Length - 1 ? "开始使用" : "下一步";
        }

        btnLeft.Click += (_, _) =>
        {
            if (idx == 0) win.Close();
            else { idx--; Render(); }
        };
        btnRight.Click += (_, _) =>
        {
            if (idx < steps.Length - 1) { idx++; Render(); }
            else win.Close();
        };

        Render();
        win.ShowDialog();
    }

    /// <summary>
    /// Modal Liquid-Glass Update Dialog with explicit "跳过" / "不再提示此版本" choices
    /// and one-click automatic in-app ZIP download, extraction, and seamless restart upgrade.
    /// </summary>
    public static UpdateDialogAction ShowUpdateAvailable(
        Window? owner,
        string currentVersion,
        XtuNetGuard.Core.Update.AppReleaseInfo release)
    {
        var cleanLines = (release.Notes ?? "")
            .Split('\n')
            .Select(l => l.Trim())
            .Where(l => !string.IsNullOrWhiteSpace(l) && !l.StartsWith("### 下载说明", StringComparison.Ordinal) && !l.StartsWith("## ", StringComparison.Ordinal))
            .Select(l => System.Text.RegularExpressions.Regex.Replace(l, @"^#+\s*", ""))
            .Select(l => System.Text.RegularExpressions.Regex.Replace(l, @"^[-*]\s+", "• "))
            .Select(l => l.Replace("**", "").Replace("`", "").Trim())
            .Where(l => !string.IsNullOrWhiteSpace(l));
        var cleanNotes = string.Join("\n", cleanLines);
        if (cleanNotes.Length > 1200) cleanNotes = cleanNotes[..1200].TrimEnd() + "…";
        if (string.IsNullOrWhiteSpace(cleanNotes)) cleanNotes = "包含体验优化与问题修复，建议更新至最新版本。";

        var result = UpdateDialogAction.Skipped;
        CancellationTokenSource? downloadCts = null;
        string? extractedDir = null;

        var win = CreateGlassShell(owner, 470, out var sp);

        // Brand Logo (seamless, no extra double border)
        try
        {
            var logo = new BitmapImage(new Uri("pack://application:,,,/Assets/brand_logo.png", UriKind.Absolute));
            var img = new System.Windows.Controls.Image
            {
                Source = logo,
                Width = 60,
                Height = 60,
                HorizontalAlignment = WpfHorizontalAlignment.Center
            };
            RenderOptions.SetBitmapScalingMode(img, BitmapScalingMode.HighQuality);
            sp.Children.Add(img);
        }
        catch { }

        sp.Children.Add(new TextBlock
        {
            Text = $"发现新版本 {release.TagName}",
            Margin = new Thickness(0, 12, 0, 0),
            FontSize = 19,
            FontWeight = FontWeights.Bold,
            Foreground = Res("XtuTextPrimary"),
            TextAlignment = TextAlignment.Center
        });

        // Version Jump Pill
        var badge = new Border
        {
            Margin = new Thickness(0, 8, 0, 0),
            HorizontalAlignment = WpfHorizontalAlignment.Center,
            CornerRadius = new CornerRadius(12),
            Background = Res("XtuPrimarySoft"),
            Padding = new Thickness(12, 4, 12, 4)
        };
        badge.Child = new TextBlock
        {
            Text = $"v{currentVersion}  →  {release.TagName}",
            FontSize = 12,
            FontWeight = FontWeights.SemiBold,
            Foreground = Res("XtuPrimary")
        };
        sp.Children.Add(badge);

        // Frosted Inset Changelog Card
        var notesCard = new Border
        {
            Margin = new Thickness(0, 14, 0, 0),
            CornerRadius = new CornerRadius(14),
            Background = Res("XtuCardElevated"),
            BorderBrush = Res("XtuStroke"),
            BorderThickness = new Thickness(1),
            Padding = new Thickness(14, 12, 14, 12)
        };
        var notesScroll = new ScrollViewer
        {
            MaxHeight = 165,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto
        };
        notesScroll.Content = new TextBlock
        {
            Text = cleanNotes,
            FontSize = 13,
            LineHeight = 21,
            Foreground = Res("XtuTextSecondary"),
            TextWrapping = TextWrapping.Wrap
        };
        notesCard.Child = notesScroll;
        sp.Children.Add(notesCard);

        // Liquid-Glass Frosted Download Progress Card (matches Android M3 capsule progress 1-for-1!)
        var progressCard = new Border
        {
            Margin = new Thickness(0, 12, 0, 0),
            CornerRadius = new CornerRadius(14),
            Background = Res("XtuCardElevated"),
            BorderBrush = Res("XtuStroke"),
            BorderThickness = new Thickness(1),
            Padding = new Thickness(14, 12, 14, 12),
            Visibility = Visibility.Collapsed
        };
        var progressPanel = new StackPanel();
        var progHeader = new Grid();
        var txtProgress = new TextBlock
        {
            Text = $"正在下载 {release.TagName}",
            FontSize = 13,
            FontWeight = FontWeights.SemiBold,
            Foreground = Res("XtuTextPrimary")
        };
        var txtPercent = new TextBlock
        {
            Text = "",
            HorizontalAlignment = WpfHorizontalAlignment.Right,
            FontSize = 13,
            FontWeight = FontWeights.Bold,
            Foreground = Res("XtuPrimary")
        };
        progHeader.Children.Add(txtProgress);
        progHeader.Children.Add(txtPercent);

        // True full-pill rounded capsule track + smoothly gliding pill fill
        var trackBorder = new Border
        {
            Margin = new Thickness(0, 10, 0, 0),
            Height = 8,
            CornerRadius = new CornerRadius(4),
            Background = Res("XtuPrimarySoft"),
            ClipToBounds = true
        };
        var fillCanvas = new Grid();
        var fillPill = new Border
        {
            Height = 8,
            Width = 0,
            HorizontalAlignment = WpfHorizontalAlignment.Left,
            CornerRadius = new CornerRadius(4),
            Background = Res("XtuPrimary")
        };
        var pulseTransform = new TranslateTransform(0, 0);
        fillPill.RenderTransform = pulseTransform;
        fillCanvas.Children.Add(fillPill);
        trackBorder.Child = fillCanvas;

        var txtProgressDetail = new TextBlock
        {
            Margin = new Thickness(0, 7, 0, 0),
            Text = "正在准备加速节点...",
            FontSize = 11.5,
            Foreground = Res("XtuTextMuted"),
            TextWrapping = TextWrapping.Wrap
        };

        progressPanel.Children.Add(progHeader);
        progressPanel.Children.Add(trackBorder);
        progressPanel.Children.Add(txtProgressDetail);
        progressCard.Child = progressPanel;
        sp.Children.Add(progressCard);

        void StartIndeterminateCapsule()
        {
            var trackW = trackBorder.ActualWidth > 40 ? trackBorder.ActualWidth : 360.0;
            fillPill.BeginAnimation(FrameworkElement.WidthProperty, null);
            fillPill.Width = trackW * 0.34;
            var anim = new System.Windows.Media.Animation.DoubleAnimation(-trackW * 0.34, trackW, TimeSpan.FromMilliseconds(1150))
            {
                RepeatBehavior = System.Windows.Media.Animation.RepeatBehavior.Forever,
                EasingFunction = new System.Windows.Media.Animation.SineEase { EasingMode = System.Windows.Media.Animation.EasingMode.EaseInOut }
            };
            pulseTransform.BeginAnimation(TranslateTransform.XProperty, anim);
        }

        void SetCapsuleProgress(int pct)
        {
            pulseTransform.BeginAnimation(TranslateTransform.XProperty, null);
            pulseTransform.X = 0;
            var trackW = trackBorder.ActualWidth > 40 ? trackBorder.ActualWidth : 360.0;
            var targetW = trackW * Math.Clamp(pct, 0, 100) / 100.0;
            var ease = new System.Windows.Media.Animation.CubicEase { EasingMode = System.Windows.Media.Animation.EasingMode.EaseOut };
            fillPill.BeginAnimation(FrameworkElement.WidthProperty, new System.Windows.Media.Animation.DoubleAnimation(targetW, TimeSpan.FromMilliseconds(160)) { EasingFunction = ease });
        }

        // Balanced Full-Plump Equal-Height Single-Line Pill Buttons
        var row = new Grid { Margin = new Thickness(0, 16, 0, 0) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(10) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1.25, GridUnitType.Star) });

        var btnSkip = CreatePillButton("跳过", primary: false);
        btnSkip.Height = 44;
        var btnUpdate = CreatePillButton("立即更新", primary: true);
        btnUpdate.Height = 44;
        Grid.SetColumn(btnSkip, 0);
        Grid.SetColumn(btnUpdate, 2);
        row.Children.Add(btnSkip);
        row.Children.Add(btnUpdate);
        sp.Children.Add(row);

        // Bottom links: 不再提示此版本 & 改用浏览器下载
        var footer = new StackPanel
        {
            Orientation = WpfOrientation.Horizontal,
            HorizontalAlignment = WpfHorizontalAlignment.Center,
            Margin = new Thickness(0, 10, 0, 0)
        };
        var btnIgnore = new WpfButton
        {
            Content = "不再提示此版本",
            Background = System.Windows.Media.Brushes.Transparent,
            BorderThickness = new Thickness(0),
            Foreground = Res("XtuTextMuted"),
            FontSize = 12,
            Padding = new Thickness(10, 4, 10, 4),
            Cursor = System.Windows.Input.Cursors.Hand
        };
        var btnBrowser = new WpfButton
        {
            Content = "改用浏览器下载",
            Background = System.Windows.Media.Brushes.Transparent,
            BorderThickness = new Thickness(0),
            Foreground = Res("XtuPrimary"),
            FontSize = 12,
            Padding = new Thickness(10, 4, 10, 4),
            Cursor = System.Windows.Input.Cursors.Hand,
            Visibility = Visibility.Collapsed
        };
        footer.Children.Add(btnIgnore);
        footer.Children.Add(btnBrowser);
        sp.Children.Add(footer);

        async void StartDownload()
        {
            if (!string.IsNullOrWhiteSpace(extractedDir))
            {
                ApplyDownloaded();
                return;
            }

            downloadCts?.Cancel();
            downloadCts?.Dispose();
            downloadCts = new CancellationTokenSource();
            var ct = downloadCts.Token;

            if (progressCard.Visibility != Visibility.Visible)
            {
                progressCard.Opacity = 0;
                progressCard.Visibility = Visibility.Visible;
                progressCard.BeginAnimation(UIElement.OpacityProperty, new System.Windows.Media.Animation.DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(200)));
            }
            txtProgress.Text = "正在优选加速节点...";
            txtPercent.Text = "";
            txtProgressDetail.Text = "正在并发测速国内加速节点，自动选择最快通道...";
            StartIndeterminateCapsule();
            btnUpdate.IsEnabled = false;
            btnUpdate.Opacity = 0.70;
            btnUpdate.Content = "下载中...";
            btnSkip.Content = "取消";
            btnIgnore.Visibility = Visibility.Collapsed;
            btnBrowser.Visibility = Visibility.Visible;

            var (ok, dir, err) = await WindowsUpdateChecker.DownloadAndExtractUpdateAsync(
                release,
                (downloaded, total, sourceLabel) =>
                {
                    if (ct.IsCancellationRequested) return;
                    try
                    {
                        win.Dispatcher.BeginInvoke(() =>
                        {
                            if (ct.IsCancellationRequested || !win.IsLoaded) return;
                            if (total > 0)
                            {
                                var pct = (int)Math.Clamp(downloaded * 100L / total, 0, 100);
                                SetCapsuleProgress(pct);
                                txtProgress.Text = $"正在下载 {release.TagName}";
                                txtPercent.Text = $"{pct}%";
                                txtProgressDetail.Text = $"{WindowsUpdateChecker.FormatSize(downloaded)} / {WindowsUpdateChecker.FormatSize(total)} · {sourceLabel}";
                                btnUpdate.Content = $"下载中 {pct}%";
                            }
                            else
                            {
                                txtProgress.Text = $"正在下载 {release.TagName}";
                                txtPercent.Text = "";
                                txtProgressDetail.Text = $"已下载 {WindowsUpdateChecker.FormatSize(downloaded)} · {sourceLabel}";
                            }
                        });
                    }
                    catch { }
                },
                statusMsg =>
                {
                    if (ct.IsCancellationRequested) return;
                    try
                    {
                        win.Dispatcher.BeginInvoke(() =>
                        {
                            if (ct.IsCancellationRequested || !win.IsLoaded) return;
                            txtProgressDetail.Text = statusMsg;
                        });
                    }
                    catch { }
                },
                ct);

            if (ct.IsCancellationRequested || !win.IsLoaded) return;

            if (ok)
            {
                extractedDir = dir;
                SetCapsuleProgress(100);
                txtProgress.Text = "下载并解压完成";
                txtPercent.Text = "100%";
                txtProgressDetail.Text = "正在自动替换并重启新版本...";
                ApplyDownloaded();
            }
            else
            {
                SetCapsuleProgress(0);
                txtProgress.Text = "下载未完成";
                txtPercent.Text = "";
                txtProgressDetail.Text = $"{err}（可重试或改用浏览器下载）";
                btnUpdate.IsEnabled = true;
                btnUpdate.Opacity = 1.0;
                btnUpdate.Content = "重试下载";
                btnSkip.Content = "跳过";
                btnIgnore.Visibility = Visibility.Visible;
                btnBrowser.Visibility = Visibility.Visible;
            }
        }

        void ApplyDownloaded()
        {
            if (string.IsNullOrWhiteSpace(extractedDir)) return;
            var outcome = WindowsUpdateChecker.ApplyExtractedUpdate(extractedDir);
            if (outcome == WindowsUpdateApplyOutcome.RestartingToApply)
            {
                result = UpdateDialogAction.RestartingToApply;
                win.Close();
            }
            else if (outcome == WindowsUpdateApplyOutcome.OpenedExtractedFolder)
            {
                txtProgress.Text = "更新包已就绪";
                txtPercent.Text = "100%";
                txtProgressDetail.Text = "已为您打开新版本文件夹，请直接运行新程序。";
                btnUpdate.IsEnabled = true;
                btnUpdate.Opacity = 1.0;
                btnUpdate.Content = "打开文件夹";
                btnSkip.Content = "关闭";
            }
            else
            {
                txtProgress.Text = "自动替换失败";
                txtPercent.Text = "";
                txtProgressDetail.Text = "请点击下方「改用浏览器下载」手动更新。";
                btnUpdate.IsEnabled = true;
                btnUpdate.Opacity = 1.0;
                btnUpdate.Content = "重试";
                btnSkip.Content = "跳过";
                btnBrowser.Visibility = Visibility.Visible;
            }
        }

        btnUpdate.Click += (_, _) => StartDownload();
        btnSkip.Click += (_, _) =>
        {
            downloadCts?.Cancel();
            result = UpdateDialogAction.Skipped;
            win.Close();
        };
        btnIgnore.Click += (_, _) =>
        {
            downloadCts?.Cancel();
            result = UpdateDialogAction.IgnoreVersion;
            win.Close();
        };
        btnBrowser.Click += (_, _) =>
        {
            downloadCts?.Cancel();
            WindowsUpdateChecker.OpenReleasePage(release);
            result = UpdateDialogAction.Skipped;
            win.Close();
        };
        win.Closed += (_, _) =>
        {
            downloadCts?.Cancel();
            downloadCts?.Dispose();
            downloadCts = null;
        };

        win.ShowDialog();
        return result;
    }
}
