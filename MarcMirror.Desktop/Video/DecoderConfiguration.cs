using MarcMirror.Desktop.Models;

namespace MarcMirror.Desktop.Video;

/// <summary>
/// Initialization parameters for an H.264 / H.265 hardware or software decoder.
/// </summary>
public sealed class DecoderConfiguration
{
    public VideoCodec Codec { get; set; } = VideoCodec.H264;
    public int Width { get; set; }
    public int Height { get; set; }
    public int TargetFps { get; set; } = 60;
    public bool PreferHardwareAcceleration { get; set; } = true;

    /// <summary>
    /// Optional out-of-band codec configuration data (e.g. H.264 SPS/PPS or H.265 VPS/SPS/PPS).
    /// </summary>
    public byte[] CodecConfigData { get; set; } = [];
}
