namespace MarcMirror.Desktop.Video;

/// <summary>
/// Contract for decoding encoded H.264/H.265 NAL packets into renderable frames.
/// Future implementations can wrap Windows Media Foundation (D3D11VA) or FFmpeg (libavcodec).
/// </summary>
public interface IVideoDecoder : IDisposable
{
    string BackendName { get; }
    bool IsInitialized { get; }
    bool IsHardwareAccelerated { get; }

    event EventHandler<VideoFrame>? FrameDecoded;
    event EventHandler? KeyFrameRequested;

    /// <summary>
    /// Configures the decoder pipeline with codec and optional SPS/PPS/VPS headers.
    /// </summary>
    bool Initialize(DecoderConfiguration configuration);

    /// <summary>
    /// Supplies raw Annex-B codec configuration bytes (SPS/PPS for H.264, VPS/SPS/PPS for H.265).
    /// </summary>
    void SubmitCodecConfig(ReadOnlyMemory<byte> configData);

    /// <summary>
    /// Submits a single encoded video access unit (frame) for decoding.
    /// </summary>
    void DecodePacket(ReadOnlyMemory<byte> encodedData, long timestampUs, bool isKeyFrame);

    /// <summary>
    /// Flushes internal reorder buffers and resets the decoder state.
    /// </summary>
    void Reset();
}
