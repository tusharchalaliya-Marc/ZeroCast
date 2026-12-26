using MarcMirror.Desktop.Models;

namespace MarcMirror.Desktop.Video;

/// <summary>
/// Represents a single decoded video frame ready for Direct3D/WPF presentation.
/// </summary>
public sealed class VideoFrame : IDisposable
{
    public int Width { get; init; }
    public int Height { get; init; }
    public long PresentationTimestampUs { get; init; }
    public bool IsKeyFrame { get; init; }
    public VideoCodec SourceCodec { get; init; }

    /// <summary>
    /// Raw pixel buffer (BGRA32 or NV12 depending on decoder backend).
    /// </summary>
    public byte[] Buffer { get; init; } = [];

    public int Stride { get; init; }
    public DateTimeOffset ReceivedAt { get; init; } = DateTimeOffset.UtcNow;

    public void Dispose()
    {
        // Reserved for pooled ArrayPool buffers / native DXGI surface handles.
    }
}
