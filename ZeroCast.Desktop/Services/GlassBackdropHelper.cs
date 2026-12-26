using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;

namespace MarcMirror.Desktop.Services;

/// <summary>
/// Enables native Windows 11 rounded corners, immersive dark frame, and translucent
/// Acrylic/Mica backdrop via DWM so windows carry a frosted macOS Liquid Glass feel.
/// Gracefully no-ops on older Windows 10 builds.
/// </summary>
public static class GlassBackdropHelper
{
    private const int DWMWA_USE_IMMERSIVE_DARK_MODE = 20;
    private const int DWMWA_WINDOW_CORNER_PREFERENCE = 33;
    private const int DWMWA_SYSTEMBACKDROP_TYPE = 38;
    private const int DWMWCP_ROUND = 2;
    private const int DWMSBT_TRANSIENTWINDOW = 3; // Acrylic frosted glass

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

    public static void ApplyLiquidGlass(Window window)
    {
        try
        {
            var hwnd = new WindowInteropHelper(window).Handle;
            if (hwnd == IntPtr.Zero)
            {
                return;
            }

            var darkMode = 1;
            _ = DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, ref darkMode, sizeof(int));

            var roundCorners = DWMWCP_ROUND;
            _ = DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, ref roundCorners, sizeof(int));

            // Acrylic backdrop gives real translucent desktop blur behind the glass shell on Windows 11.
            var acrylic = DWMSBT_TRANSIENTWINDOW;
            _ = DwmSetWindowAttribute(hwnd, DWMWA_SYSTEMBACKDROP_TYPE, ref acrylic, sizeof(int));
        }
        catch
        {
            // Older Windows versions safely fall back to semi-transparent glass brushes.
        }
    }

    /// <summary>
    /// Applies native Windows 11 dark frame and rounded corners WITHOUT Acrylic/transparency
    /// so OBS Window Capture (BitBlt &amp; Windows Graphics Capture) captures video frames cleanly.
    /// </summary>
    public static void ApplyOpaqueCaptureSafeFrame(Window window)
    {
        try
        {
            var hwnd = new WindowInteropHelper(window).Handle;
            if (hwnd == IntPtr.Zero)
            {
                return;
            }

            var darkMode = 1;
            _ = DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, ref darkMode, sizeof(int));

            var roundCorners = DWMWCP_ROUND;
            _ = DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, ref roundCorners, sizeof(int));
        }
        catch
        {
            // Gracefully ignore on older Windows 10 builds.
        }
    }
}
