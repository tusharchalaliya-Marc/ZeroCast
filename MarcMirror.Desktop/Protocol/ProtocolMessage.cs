namespace MarcMirror.Desktop.Protocol;

/// <summary>
/// Represents a single framed message in the MARC MIRROR binary protocol.
///
/// Header layout (16 bytes, big-endian / network byte order):
///   Offset 0..1   Magic bytes ('M', 'M' = 0x4D, 0x4D)
///   Offset 2      ProtocolVersion (uint8, currently 1)
///   Offset 3      MessageType (uint8)
///   Offset 4..7   SessionId (uint32)
///   Offset 8..11  PayloadLength (uint32)
///   Offset 12..15 Flags (uint32)
///   Offset 16..N  Payload (PayloadLength bytes)
/// </summary>
public sealed class ProtocolMessage
{
    public const byte MagicByte0 = 0x4D; // 'M'
    public const byte MagicByte1 = 0x4D; // 'M'
    public const byte CurrentVersion = 1;
    public const int HeaderSize = 16;

    /// <summary>
    /// Hard upper bound on a single frame payload to prevent memory exhaustion
    /// from malformed or malicious length headers (16 MiB).
    /// </summary>
    public const uint MaxPayloadLength = 16 * 1024 * 1024;

    public byte Version { get; init; } = CurrentVersion;
    public MessageType Type { get; init; }
    public uint SessionId { get; init; }
    public FrameFlags Flags { get; init; } = FrameFlags.None;
    public byte[] Payload { get; init; } = [];

    public int TotalSize => HeaderSize + Payload.Length;

    public override string ToString() =>
        $"ProtocolMessage(v{Version}, {Type}, Session={SessionId}, Flags={Flags}, Len={Payload.Length})";
}
