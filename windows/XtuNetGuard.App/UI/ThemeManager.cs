using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using Microsoft.Win32;
using MediaColor = System.Windows.Media.Color;

namespace XtuNetGuard.App.UI;

/// <summary>
/// Windows 11 Liquid-Glass DayNight Theme Manager matching our exact Android BiliPai/Miuix palette,
/// plus DWM native rounded corners and immersive dark titlebar support.
/// </summary>
public static class ThemeManager
{
    private const int DwmwaUseImmersiveDarkMode = 20;
    private const int DwmwaWindowCornerPreference = 33;
    private const int DwmwcpRound = 2;

    [DllImport("dwmapi.dll", PreserveSig = true)]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

    public static bool IsDarkActive { get; private set; }

    public static bool ResolveIsDark(string preference)
    {
        if (preference.Equals("Dark", StringComparison.OrdinalIgnoreCase)) return true;
        if (preference.Equals("Light", StringComparison.OrdinalIgnoreCase)) return false;
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize");
            if (key?.GetValue("AppsUseLightTheme") is int v) return v == 0;
        }
        catch { }
        return false;
    }

    public static void ApplyTheme(ResourceDictionary resources, bool dark, Window? window = null)
    {
        IsDarkActive = dark;
        void SetBrush(string key, string hex) =>
            resources[key] = new SolidColorBrush((MediaColor)System.Windows.Media.ColorConverter.ConvertFromString(hex));

        if (dark)
        {
            SetBrush("XtuBg", "#080C14");
            SetBrush("XtuCard", "#EB131B2A");
            SetBrush("XtuCardElevated", "#1C2639");
            SetBrush("XtuStroke", "#26334C");
            SetBrush("XtuGlassHighlight", "#386487C4");
            SetBrush("XtuPrimary", "#4C8DFF");
            SetBrush("XtuPrimarySoft", "#264C8DFF");
            SetBrush("XtuGold", "#EBB266");
            SetBrush("XtuTextPrimary", "#F1F5FB");
            SetBrush("XtuTextSecondary", "#9AA9C2");
            SetBrush("XtuTextMuted", "#667691");
            SetBrush("XtuStatusOnline", "#1CC289");
            SetBrush("XtuStatusOnlineSoft", "#261CC289");
            SetBrush("XtuStatusWarn", "#F4B042");
            SetBrush("XtuStatusWarnSoft", "#28F4B042");
            SetBrush("XtuStatusError", "#F87171");
            SetBrush("XtuStatusErrorSoft", "#28F87171");
            SetBrush("XtuStatusIdle", "#8B9BB4");
            SetBrush("XtuStatusIdleSoft", "#248B9BB4");
            SetBrush("XtuDialogBg", "#F7151E2E");
            SetBrush("XtuTonalBtnBg", "#202B3F");
            SetBrush("XtuTonalBtnText", "#D5DFEE");
        }
        else
        {
            SetBrush("XtuBg", "#EEF3FA");
            SetBrush("XtuCard", "#F5FFFFFF");
            SetBrush("XtuCardElevated", "#E5EEF9");
            SetBrush("XtuStroke", "#D8E2F0");
            SetBrush("XtuGlassHighlight", "#FFFFFFFF");
            SetBrush("XtuPrimary", "#183C85");
            SetBrush("XtuPrimarySoft", "#1A183C85");
            SetBrush("XtuGold", "#D99648");
            SetBrush("XtuTextPrimary", "#0F1B33");
            SetBrush("XtuTextSecondary", "#5B6B85");
            SetBrush("XtuTextMuted", "#8796AE");
            SetBrush("XtuStatusOnline", "#0EA571");
            SetBrush("XtuStatusOnlineSoft", "#1E0EA571");
            SetBrush("XtuStatusWarn", "#DF8B24");
            SetBrush("XtuStatusWarnSoft", "#20DF8B24");
            SetBrush("XtuStatusError", "#E04343");
            SetBrush("XtuStatusErrorSoft", "#1EE04343");
            SetBrush("XtuStatusIdle", "#64748B");
            SetBrush("XtuStatusIdleSoft", "#1A64748B");
            SetBrush("XtuDialogBg", "#FAFFFFFF");
            SetBrush("XtuTonalBtnBg", "#E9EFF8");
            SetBrush("XtuTonalBtnText", "#334155");
        }

        if (window is not null)
            ApplyWindowDwm(window, dark);
    }

    public static void ApplyWindowDwm(Window window, bool dark)
    {
        try
        {
            var hwnd = new WindowInteropHelper(window).Handle;
            if (hwnd == IntPtr.Zero) return;
            int darkVal = dark ? 1 : 0;
            DwmSetWindowAttribute(hwnd, DwmwaUseImmersiveDarkMode, ref darkVal, sizeof(int));
            int corner = DwmwcpRound;
            DwmSetWindowAttribute(hwnd, DwmwaWindowCornerPreference, ref corner, sizeof(int));
        }
        catch { }
    }
}
