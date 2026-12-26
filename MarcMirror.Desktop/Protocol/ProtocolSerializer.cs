using System.Buffers.Binary;
using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace MarcMirror.Desktop.Protocol;

/// <summary>
/// Exception thrown when an incoming framed message violates the wire protocol.
/// </summary>
public sealed class ProtocolException(string message) : Exception(message);

/// <summary>
/// Reads and writes length-prefixed <see cref="ProtocolMessage"/> frames safely
/// over arbitrary byte streams (e.g. TCP) where packet boundaries do not align
/// with application message boundaries.
/// </summary>
public static class ProtocolSerializer
{
    public static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        Converters = { new JsonStringEnumConverter(JsonNamingPolicy.CamelCase) }
    };

    /// <summary>
    /// Encodes a <see cref="ProtocolMessage"/> into a contiguous framed byte array.
    /// </summary>
    public static byte[] Encode(ProtocolMessage message)
    {
        ArgumentNullException.ThrowIfNull(message);

        if ((uint)message.Payload.Length > ProtocolMessage.MaxPayloadLength)
        {
            throw new ProtocolException(
                $"Payload length {message.Payload.Length} exceeds maximum allowed {ProtocolMessage.MaxPayloadLength} bytes.");
        }

        var buffer = new byte[ProtocolMessage.HeaderSize + message.Payload.Length];
        var header = buffer.AsSpan(0, ProtocolMessage.HeaderSize);

        header[0] = ProtocolMessage.MagicByte0;
        header[1] = ProtocolMessage.MagicByte1;
        header[2] = message.Version;
        header[3] = (byte)message.Type;
        BinaryPrimitives.WriteUInt32BigEndian(header[4..8], message.SessionId);
        BinaryPrimitives.WriteUInt32BigEndian(header[8..12], (uint)message.Payload.Length);
        BinaryPrimitives.WriteUInt32BigEndian(header[12..16], (uint)message.Flags);

        if (message.Payload.Length > 0)
        {
            message.Payload.CopyTo(buffer.AsSpan(ProtocolMessage.HeaderSize));
        }

        return buffer;
    }

    /// <summary>
    /// Encodes a JSON-serialized control message.
    /// </summary>
    public static ProtocolMessage CreateJsonMessage<T>(
        MessageType type,
        uint sessionId,
        T payload,
        FrameFlags flags = FrameFlags.None)
    {
        var jsonBytes = JsonSerializer.SerializeToUtf8Bytes(payload, JsonOptions);
        return new ProtocolMessage
        {
            Version = ProtocolMessage.CurrentVersion,
            Type = type,
            SessionId = sessionId,
            Flags = flags,
            Payload = jsonBytes
        };
    }

    /// <summary>
    /// Deserializes a JSON payload from a protocol message.
    /// </summary>
    public static T? ReadJsonPayload<T>(ProtocolMessage message)
    {
        ArgumentNullException.ThrowIfNull(message);
        if (message.Payload.Length == 0)
        {
            return default;
        }

        return JsonSerializer.Deserialize<T>(message.Payload, JsonOptions);
    }

    /// <summary>
    /// Writes a complete framed message to the target stream asynchronously.
    /// </summary>
    public static async Task WriteMessageAsync(
        Stream stream,
        ProtocolMessage message,
        CancellationToken cancellationToken)
    {
        ArgumentNullException.ThrowIfNull(stream);
        var bytes = Encode(message);
        await stream.WriteAsync(bytes, cancellationToken).ConfigureAwait(false);
        await stream.FlushAsync(cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// Reads exactly one complete framed message from a stream.
    /// Returns <c>null</c> only on a clean EOF before any header byte is read.
    /// Throws <see cref="ProtocolException"/> on invalid magic, version, type, or payload size.
    /// </summary>
    public static async Task<ProtocolMessage?> ReadMessageAsync(
        Stream stream,
        CancellationToken cancellationToken)
    {
        ArgumentNullException.ThrowIfNull(stream);

        var header = new byte[ProtocolMessage.HeaderSize];
        var gotHeader = await ReadExactOrCleanEofAsync(stream, header, cancellationToken)
            .ConfigureAwait(false);

        if (!gotHeader)
        {
            return null;
        }

        if (header[0] != ProtocolMessage.MagicByte0 || header[1] != ProtocolMessage.MagicByte1)
        {
            throw new ProtocolException(
                $"Invalid magic bytes: 0x{header[0]:X2} 0x{header[1]:X2}. Expected 0x4D 0x4D ('MM').");
        }

        var version = header[2];
        if (version != ProtocolMessage.CurrentVersion)
        {
            throw new ProtocolException(
                $"Unsupported protocol version {version}. Expected {ProtocolMessage.CurrentVersion}.");
        }

        var rawType = header[3];
        if (!Enum.IsDefined(typeof(MessageType), rawType))
        {
            throw new ProtocolException($"Unknown protocol message type: 0x{rawType:X2}.");
        }

        var messageType = (MessageType)rawType;
        var sessionId = BinaryPrimitives.ReadUInt32BigEndian(header.AsSpan(4, 4));
        var payloadLength = BinaryPrimitives.ReadUInt32BigEndian(header.AsSpan(8, 4));
        var flags = (FrameFlags)BinaryPrimitives.ReadUInt32BigEndian(header.AsSpan(12, 4));

        if (payloadLength > ProtocolMessage.MaxPayloadLength)
        {
            throw new ProtocolException(
                $"Incoming payload length {payloadLength} exceeds maximum allowed {ProtocolMessage.MaxPayloadLength} bytes.");
        }

        byte[] payload;
        if (payloadLength == 0)
        {
            payload = [];
        }
        else
        {
            payload = new byte[payloadLength];
            await ReadExactAsync(stream, payload, cancellationToken).ConfigureAwait(false);
        }

        return new ProtocolMessage
        {
            Version = version,
            Type = messageType,
            SessionId = sessionId,
            Flags = flags,
            Payload = payload
        };
    }

    private static async Task<bool> ReadExactOrCleanEofAsync(
        Stream stream,
        byte[] buffer,
        CancellationToken cancellationToken)
    {
        var totalRead = 0;
        while (totalRead < buffer.Length)
        {
            var read = await stream.ReadAsync(
                buffer.AsMemory(totalRead, buffer.Length - totalRead),
                cancellationToken).ConfigureAwait(false);

            if (read == 0)
            {
                if (totalRead == 0)
                {
                    return false; // Clean EOF between frames
                }

                throw new EndOfStreamException(
                    $"Unexpected EOF while reading frame header ({totalRead}/{buffer.Length} bytes received).");
            }

            totalRead += read;
        }

        return true;
    }

    private static async Task ReadExactAsync(
        Stream stream,
        byte[] buffer,
        CancellationToken cancellationToken)
    {
        var totalRead = 0;
        while (totalRead < buffer.Length)
        {
            var read = await stream.ReadAsync(
                buffer.AsMemory(totalRead, buffer.Length - totalRead),
                cancellationToken).ConfigureAwait(false);

            if (read == 0)
            {
                throw new EndOfStreamException(
                    $"Unexpected EOF while reading frame payload ({totalRead}/{buffer.Length} bytes received).");
            }

            totalRead += read;
        }
    }
}
