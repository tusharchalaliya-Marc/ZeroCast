using System.Buffers.Binary;
using System.IO;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Protocol;
using Xunit;

namespace MarcMirror.Tests;

public sealed class ProtocolSerializerTests
{
    [Fact]
    public async Task RoundTrip_JsonHandshakeMessage_Succeeds()
    {
        var req = new HandshakeRequestPayload
        {
            DeviceId = "pixel-9-pro",
            DeviceName = "Pixel 9 Pro",
            Manufacturer = "Google",
            Model = "Pixel 9 Pro",
            AndroidVersion = "16",
            AppVersion = "1.0.0",
            TransportMode = "usb_tcp"
        };

        var original = ProtocolSerializer.CreateJsonMessage(
            MessageType.HandshakeRequest,
            sessionId: 42,
            req,
            FrameFlags.None);

        using var ms = new MemoryStream();
        await ProtocolSerializer.WriteMessageAsync(ms, original, CancellationToken.None);
        ms.Position = 0;

        var decoded = await ProtocolSerializer.ReadMessageAsync(ms, CancellationToken.None);
        Assert.NotNull(decoded);
        Assert.Equal(ProtocolMessage.CurrentVersion, decoded.Version);
        Assert.Equal(MessageType.HandshakeRequest, decoded.Type);
        Assert.Equal(42u, decoded.SessionId);

        var payload = ProtocolSerializer.ReadJsonPayload<HandshakeRequestPayload>(decoded);
        Assert.NotNull(payload);
        Assert.Equal("Pixel 9 Pro", payload.DeviceName);
        Assert.Equal("pixel-9-pro", payload.DeviceId);
    }

    [Fact]
    public async Task ReadMessageAsync_RejectsInvalidMagicBytes()
    {
        var badHeader = new byte[ProtocolMessage.HeaderSize];
        badHeader[0] = 0xDE;
        badHeader[1] = 0xAD;
        badHeader[2] = ProtocolMessage.CurrentVersion;
        badHeader[3] = (byte)MessageType.Ping;

        using var ms = new MemoryStream(badHeader);
        await Assert.ThrowsAsync<ProtocolException>(
            () => ProtocolSerializer.ReadMessageAsync(ms, CancellationToken.None));
    }

    [Fact]
    public async Task ReadMessageAsync_RejectsOversizedPayloadLength()
    {
        var badHeader = new byte[ProtocolMessage.HeaderSize];
        badHeader[0] = ProtocolMessage.MagicByte0;
        badHeader[1] = ProtocolMessage.MagicByte1;
        badHeader[2] = ProtocolMessage.CurrentVersion;
        badHeader[3] = (byte)MessageType.VideoFrame;
        BinaryPrimitives.WriteUInt32BigEndian(badHeader.AsSpan(8, 4), ProtocolMessage.MaxPayloadLength + 1);

        using var ms = new MemoryStream(badHeader);
        await Assert.ThrowsAsync<ProtocolException>(
            () => ProtocolSerializer.ReadMessageAsync(ms, CancellationToken.None));
    }

    [Fact]
    public async Task ReadMessageAsync_HandlesFragmentedStream()
    {
        var original = new ProtocolMessage
        {
            Type = MessageType.VideoFrame,
            SessionId = 7,
            Flags = FrameFlags.KeyFrame,
            Payload = [0x00, 0x00, 0x00, 0x01, 0x65, 0xAA, 0xBB, 0xCC]
        };

        var raw = ProtocolSerializer.Encode(original);
        using var fragmented = new OneByteAtATimeStream(raw);

        var decoded = await ProtocolSerializer.ReadMessageAsync(fragmented, CancellationToken.None);
        Assert.NotNull(decoded);
        Assert.Equal(MessageType.VideoFrame, decoded.Type);
        Assert.Equal(FrameFlags.KeyFrame, decoded.Flags);
        Assert.Equal(original.Payload, decoded.Payload);
    }

    [Fact]
    public async Task ReadMessageAsync_ReturnsNullOnCleanEof()
    {
        using var empty = new MemoryStream();
        var result = await ProtocolSerializer.ReadMessageAsync(empty, CancellationToken.None);
        Assert.Null(result);
    }

    [Fact]
    public void VideoSettings_Validate_ClampsBitrateAndFps()
    {
        var invalid = new VideoSettings
        {
            PreferredBitrateMbps = 500,
            PreferredFps = 144,
            PreferredCodec = VideoCodec.H265,
            PreferredResolution = ResolutionPreset.P1440
        };

        var valid = invalid.Validate();
        Assert.Equal(VideoSettings.MaxBitrateMbps, valid.PreferredBitrateMbps);
        Assert.Equal(60, valid.PreferredFps);
        Assert.False(valid.IsNegotiatedWithDevice);
    }

    private sealed class OneByteAtATimeStream(byte[] data) : Stream
    {
        private int _position;
        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => data.Length;
        public override long Position { get => _position; set => throw new NotSupportedException(); }

        public override int Read(byte[] buffer, int offset, int count)
        {
            if (_position >= data.Length) return 0;
            buffer[offset] = data[_position++];
            return 1;
        }

        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            if (_position >= data.Length) return ValueTask.FromResult(0);
            buffer.Span[0] = data[_position++];
            return ValueTask.FromResult(1);
        }

        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    }
}
