using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace MarcMirror.Desktop.Video;

/// <summary>
/// Contract for rendering decoded <see cref="VideoFrame"/> instances to a WPF-compatible surface
/// (e.g. WriteableBitmap BGRA32 or future D3DImage backed by Direct3D11/DXGI).
/// </summary>
public interface IVideoRenderer : IDisposable
{
    string RendererBackend { get; }
    ImageSource? VideoSurface { get; }
    int FrameWidth { get; }
    int FrameHeight { get; }
    bool HasFrame { get; }

    event EventHandler? SurfaceUpdated;

    void RenderFrame(VideoFrame frame);
    void Clear();
}

/// <summary>
/// Ultra-low-latency race-free WPF <see cref="WriteableBitmap"/> (BGRA32) renderer.
/// Copies incoming decoder buffers into an internal locked staging buffer so the decoder
/// can immediately reuse its read buffer without ever causing torn or half-written frames.
/// </summary>
public sealed class VideoRenderer : IVideoRenderer
{
    private readonly object _frameLock = new();
    private byte[]? _stagingBuffer;
    private int _pendingWidth;
    private int _pendingHeight;
    private int _pendingStride;
    private bool _hasPendingFrame;
    private int _dispatchScheduled;
    private WriteableBitmap? _bitmap;

    public string RendererBackend => "WPF WriteableBitmap (BGRA32, Locked Staging Buffer)";
    public ImageSource? VideoSurface => _bitmap;
    public int FrameWidth { get; private set; }
    public int FrameHeight { get; private set; }
    public bool HasFrame { get; private set; }

    public event EventHandler? SurfaceUpdated;

    public void RenderFrame(VideoFrame frame)
    {
        ArgumentNullException.ThrowIfNull(frame);
        if (frame.Width <= 0 || frame.Height <= 0 || frame.Buffer.Length == 0)
        {
            return;
        }

        var requiredBytes = frame.Stride * frame.Height;
        if (frame.Buffer.Length < requiredBytes)
        {
            return;
        }

        // Copy into our own locked staging buffer so VideoDecoder can safely reuse its buffer immediately.
        lock (_frameLock)
        {
            if (_stagingBuffer is null || _stagingBuffer.Length != requiredBytes)
            {
                _stagingBuffer = new byte[requiredBytes];
            }

            Buffer.BlockCopy(frame.Buffer, 0, _stagingBuffer, 0, requiredBytes);
            _pendingWidth = frame.Width;
            _pendingHeight = frame.Height;
            _pendingStride = frame.Stride;
            _hasPendingFrame = true;
        }

        var dispatcher = Application.Current?.Dispatcher;
        if (dispatcher is null)
        {
            return;
        }

        if (dispatcher.CheckAccess())
        {
            PresentLatestFrame();
            return;
        }

        if (Interlocked.Exchange(ref _dispatchScheduled, 1) == 0)
        {
            dispatcher.BeginInvoke(DispatcherPriority.Render, () =>
            {
                Interlocked.Exchange(ref _dispatchScheduled, 0);
                PresentLatestFrame();
            });
        }
    }

    private void PresentLatestFrame()
    {
        var surfaceRecreated = false;
        var firstFrame = false;

        lock (_frameLock)
        {
            if (!_hasPendingFrame || _stagingBuffer is null)
            {
                return;
            }

            var width = _pendingWidth;
            var height = _pendingHeight;
            var stride = _pendingStride;
            var requiredBytes = stride * height;
            _hasPendingFrame = false;

            if (_bitmap is null || _bitmap.PixelWidth != width || _bitmap.PixelHeight != height)
            {
                _bitmap = new WriteableBitmap(width, height, 96, 96, PixelFormats.Bgra32, null);
                FrameWidth = width;
                FrameHeight = height;
                surfaceRecreated = true;
            }

            _bitmap.Lock();
            try
            {
                var copyBytes = Math.Min(requiredBytes, _bitmap.BackBufferStride * _bitmap.PixelHeight);
                Marshal.Copy(_stagingBuffer, 0, _bitmap.BackBuffer, copyBytes);
                _bitmap.AddDirtyRect(new Int32Rect(0, 0, width, height));
            }
            finally
            {
                _bitmap.Unlock();
            }

            firstFrame = !HasFrame;
            HasFrame = true;
        }

        if (surfaceRecreated || firstFrame)
        {
            SurfaceUpdated?.Invoke(this, EventArgs.Empty);
        }
    }

    public void Clear()
    {
        lock (_frameLock)
        {
            _hasPendingFrame = false;
            _stagingBuffer = null;
        }

        var dispatcher = Application.Current?.Dispatcher;
        void ResetSurface()
        {
            _bitmap = null;
            FrameWidth = 0;
            FrameHeight = 0;
            HasFrame = false;
            SurfaceUpdated?.Invoke(this, EventArgs.Empty);
        }

        if (dispatcher is null || dispatcher.CheckAccess())
        {
            ResetSurface();
        }
        else
        {
            dispatcher.BeginInvoke(DispatcherPriority.Render, ResetSurface);
        }
    }

    public void Dispose() => Clear();
}
