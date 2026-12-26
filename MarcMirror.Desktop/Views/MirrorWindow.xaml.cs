using System.Windows;
using System.Windows.Input;
using System.Windows.Media;
using MarcMirror.Desktop.Audio;
using MarcMirror.Desktop.Services;

namespace MarcMirror.Desktop.Views;

/// <summary>
/// Dedicated standalone opaque window for displaying the live mirrored Android screen.
/// Uses an opaque capture-safe surface (no AllowsTransparency / Acrylic) so OBS Window Capture
/// works cleanly in both BitBlt and Windows Graphics Capture modes.
/// Automatically adapts window aspect ratio when the phone rotates between portrait and landscape.
/// </summary>
public partial class MirrorWindow : Window
{
    private const double DefaultTitleBarHeight = 46;
    private const double DefaultBottomBarHeight = 68;
    private const double OuterBorderThickness = 2;

    private AudioPlayer? _audioPlayer;
    private bool _isFullscreen;
    private bool _fitToWindow = true;
    private int _lastFrameWidth;
    private int _lastFrameHeight;
    private int _rotationAngle;
    private WindowStyle _savedStyle;
    private WindowState _savedState;
    private ResizeMode _savedResizeMode;

    public MirrorWindow() => InitializeComponent();

    public void AttachAudioPlayer(AudioPlayer audioPlayer)
    {
        _audioPlayer = audioPlayer;
        MuteAudioCheck.IsChecked = audioPlayer.IsMuted;
    }

    private void OnSourceInitialized(object? sender, EventArgs e) =>
        GlassBackdropHelper.ApplyOpaqueCaptureSafeFrame(this);

    public void SetSurface(ImageSource? surface, int frameWidth, int frameHeight, string? deviceName = null)
    {
        MirrorImage.Source = surface;

        if (!string.IsNullOrWhiteSpace(deviceName))
        {
            Title = $"{deviceName} · ZeroCast";
            TitleLabel.Text = $"{deviceName} · ZeroCast";
        }

        if (frameWidth <= 0 || frameHeight <= 0)
        {
            return;
        }

        var orientationChanged = _lastFrameWidth == 0 ||
            _lastFrameHeight == 0 ||
            (_lastFrameWidth > _lastFrameHeight) != (frameWidth > frameHeight);

        var sizeChanged = frameWidth != _lastFrameWidth || frameHeight != _lastFrameHeight;
        _lastFrameWidth = frameWidth;
        _lastFrameHeight = frameHeight;

        if ((orientationChanged || sizeChanged) && !_isFullscreen)
        {
            var effectiveWidth = _rotationAngle is 90 or 270 ? frameHeight : frameWidth;
            var effectiveHeight = _rotationAngle is 90 or 270 ? frameWidth : frameHeight;
            FitWindowToAspect(effectiveWidth, effectiveHeight);
        }
    }

    public void ResetSizing()
    {
        _lastFrameWidth = 0;
        _lastFrameHeight = 0;
    }

    private void FitWindowToAspect(int frameWidth, int frameHeight)
    {
        var workArea = SystemParameters.WorkArea;
        var isLandscape = frameWidth > frameHeight;

        // Measure actual top title bar and bottom toolbar chrome so the video area
        // keeps its exact aspect ratio with no clipping or black bars.
        var titleHeight = TitleBar.ActualHeight > 0 ? TitleBar.ActualHeight : DefaultTitleBarHeight;
        var bottomHeight = BottomBar.ActualHeight > 0 ? BottomBar.ActualHeight : DefaultBottomBarHeight;
        var totalChromeHeight = titleHeight + bottomHeight + OuterBorderThickness;

        var maxVideoWidth = Math.Max(MinWidth - OuterBorderThickness, workArea.Width * 0.90 - OuterBorderThickness);
        var maxVideoHeight = Math.Max(MinHeight - totalChromeHeight, workArea.Height * 0.90 - totalChromeHeight);

        var aspect = (double)frameWidth / frameHeight;
        double videoWidth;
        double videoHeight;

        if (isLandscape)
        {
            videoWidth = Math.Min(maxVideoWidth, 1180);
            videoHeight = videoWidth / aspect;
            if (videoHeight > maxVideoHeight)
            {
                videoHeight = maxVideoHeight;
                videoWidth = videoHeight * aspect;
            }
        }
        else
        {
            videoHeight = Math.Min(maxVideoHeight, 840);
            videoWidth = videoHeight * aspect;
            if (videoWidth > maxVideoWidth)
            {
                videoWidth = maxVideoWidth;
                videoHeight = videoWidth / aspect;
            }
        }

        var centerX = Left + Width / 2;
        var centerY = Top + Height / 2;

        Width = Math.Max(MinWidth, videoWidth + OuterBorderThickness);
        Height = Math.Max(MinHeight, videoHeight + totalChromeHeight);

        var newLeft = centerX - Width / 2;
        var newTop = centerY - Height / 2;

        Left = Math.Clamp(newLeft, workArea.Left, Math.Max(workArea.Left, workArea.Right - Width));
        Top = Math.Clamp(newTop, workArea.Top, Math.Max(workArea.Top, workArea.Bottom - Height));
    }

    private void OnPinTopChanged(object sender, RoutedEventArgs e) =>
        Topmost = PinTopCheck.IsChecked == true;

    private void OnMuteAudioChanged(object sender, RoutedEventArgs e)
    {
        var muted = MuteAudioCheck.IsChecked == true;
        if (_audioPlayer is not null)
        {
            _audioPlayer.IsMuted = muted;
        }

        MuteAudioCheck.Content = muted ? "Muted" : "Mute";
    }

    private void OnFitToggleClick(object sender, RoutedEventArgs e)
    {
        _fitToWindow = !_fitToWindow;
        MirrorImage.Stretch = _fitToWindow ? Stretch.Uniform : Stretch.None;
        FitBtnLabel.Text = _fitToWindow ? "Fit" : "Actual Size";
    }

    private void OnRotateClick(object sender, RoutedEventArgs e) => RotateNext();

    private void OnFullscreenClick(object sender, RoutedEventArgs e) => ToggleFullscreen();

    private void OnMinimizeClick(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void OnCloseClick(object sender, RoutedEventArgs e) => Close();

    private void OnDashboardClick(object sender, RoutedEventArgs e)
    {
        if (Application.Current?.MainWindow is { } main)
        {
            if (main.WindowState == WindowState.Minimized)
            {
                main.WindowState = WindowState.Normal;
            }

            main.Activate();
        }
    }

    private void OnWindowDoubleClick(object sender, MouseButtonEventArgs e) => ToggleFullscreen();

    private void OnPreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.F11)
        {
            ToggleFullscreen();
            e.Handled = true;
        }
        else if (e.Key == Key.R)
        {
            RotateNext();
            e.Handled = true;
        }
        else if (e.Key == Key.Escape && _isFullscreen)
        {
            ToggleFullscreen();
            e.Handled = true;
        }
    }

    private void RotateNext()
    {
        _rotationAngle = (_rotationAngle + 90) % 360;
        MirrorRotateTransform.Angle = _rotationAngle;

        if (!_isFullscreen && _lastFrameWidth > 0 && _lastFrameHeight > 0)
        {
            var effectiveWidth = _rotationAngle is 90 or 270 ? _lastFrameHeight : _lastFrameWidth;
            var effectiveHeight = _rotationAngle is 90 or 270 ? _lastFrameWidth : _lastFrameHeight;
            FitWindowToAspect(effectiveWidth, effectiveHeight);
        }
    }

    private void ToggleFullscreen()
    {
        if (!_isFullscreen)
        {
            _savedStyle = WindowStyle;
            _savedState = WindowState;
            _savedResizeMode = ResizeMode;

            // Hide title bar and bottom toolbar in fullscreen for pure video edge-to-edge.
            TitleBar.Visibility = Visibility.Collapsed;
            TitleBarRow.Height = new GridLength(0);
            BottomBar.Visibility = Visibility.Collapsed;
            BottomBarRow.Height = new GridLength(0);

            WindowStyle = WindowStyle.None;
            ResizeMode = ResizeMode.NoResize;
            WindowState = WindowState.Maximized;
            _isFullscreen = true;
        }
        else
        {
            TitleBar.Visibility = Visibility.Visible;
            TitleBarRow.Height = new GridLength(DefaultTitleBarHeight);
            BottomBar.Visibility = Visibility.Visible;
            BottomBarRow.Height = GridLength.Auto;

            WindowStyle = _savedStyle;
            ResizeMode = _savedResizeMode;
            WindowState = _savedState;
            _isFullscreen = false;

            if (_lastFrameWidth > 0 && _lastFrameHeight > 0)
            {
                var effectiveWidth = _rotationAngle is 90 or 270 ? _lastFrameHeight : _lastFrameWidth;
                var effectiveHeight = _rotationAngle is 90 or 270 ? _lastFrameWidth : _lastFrameHeight;
                FitWindowToAspect(effectiveWidth, effectiveHeight);
            }
        }
    }
}
