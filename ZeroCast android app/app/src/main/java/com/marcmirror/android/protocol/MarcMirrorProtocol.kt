package com.marcmirror.android.protocol

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Wire protocol framing constants and Big-Endian 16-byte header codec for MARC MIRROR v1.
 *
 * Frame layout:
 *  - Bytes 0..1   : Magic bytes 0x4D, 0x4D ("MM")
 *  - Byte  2      : Protocol version (1)
 *  - Byte  3      : MessageType (uint8)
 *  - Bytes 4..7   : SessionId (uint32, 0 until assigned by host)
 *  - Bytes 8..11  : PayloadLength (uint32, max 16_777_216 bytes)
 *  - Bytes 12..15 : Flags (uint32 bitmask)
 *  - Bytes 16..N  : Payload
 */
object MarcMirrorProtocol {
    const val MAGIC_BYTE_0: Byte = 0x4D
    const val MAGIC_BYTE_1: Byte = 0x4D
    const val PROTOCOL_VERSION: Byte = 1
    const val HEADER_SIZE: Int = 16
    const val DEFAULT_PORT: Int = 45800
    const val MAX_PAYLOAD_LENGTH: Int = 16_777_216 // 16 MiB

    // Frame header flags (uint32 bitmask)
    const val FLAG_NONE: Int = 0x00
    const val FLAG_KEY_FRAME: Int = 0x01
    const val FLAG_CODEC_CONFIG: Int = 0x02
    const val FLAG_END_OF_STREAM: Int = 0x04

    const val TRANSPORT_MODE_USB_TCP: String = "usb_tcp"
    const val UINT32_MAX: Long = 0xFFFFFFFFL

    enum class MessageType(val code: Int) {
        HANDSHAKE_REQUEST(0x01),
        HANDSHAKE_RESPONSE(0x02),
        PING(0x03),
        PONG(0x04),
        DISCONNECT(0x05),
        ERROR(0x06),
        DEVICE_CAPABILITIES(0x10),
        CONFIGURE_STREAM(0x11),
        CONFIGURE_STREAM_ACK(0x12),
        REQUEST_KEY_FRAME(0x13),
        VIDEO_CONFIG(0x20),
        VIDEO_FRAME(0x21),
        AUDIO_CONFIG(0x22),
        AUDIO_FRAME(0x23),
        STATS_REPORT(0x30);

        companion object {
            private val byCode = entries.associateBy { it.code }

            fun fromCode(code: Int): MessageType? = byCode[code and 0xFF]
        }
    }

    data class FrameHeader(
        val version: Int = PROTOCOL_VERSION.toInt(),
        val type: MessageType,
        val sessionId: Long = 0L,
        val payloadLength: Int = 0,
        val flags: Int = FLAG_NONE,
    ) {
        init {
            require(version == PROTOCOL_VERSION.toInt()) {
                "Unsupported protocol version: $version"
            }
            require(sessionId in 0L..UINT32_MAX) {
                "sessionId out of uint32 range: $sessionId"
            }
            require(payloadLength in 0..MAX_PAYLOAD_LENGTH) {
                "payloadLength out of allowed range [0, $MAX_PAYLOAD_LENGTH]: $payloadLength"
            }
        }
    }

    class ProtocolException(message: String, cause: Throwable? = null) :
        IOException(message, cause)

    fun encodeHeader(
        type: MessageType,
        sessionId: Long,
        payloadLength: Int,
        flags: Int = FLAG_NONE,
    ): ByteArray {
        val out = ByteArray(HEADER_SIZE)
        encodeHeader(
            header = FrameHeader(
                version = PROTOCOL_VERSION.toInt(),
                type = type,
                sessionId = sessionId,
                payloadLength = payloadLength,
                flags = flags,
            ),
            out = out,
            offset = 0,
        )
        return out
    }

    fun encodeHeader(header: FrameHeader, out: ByteArray, offset: Int = 0) {
        require(offset >= 0 && out.size - offset >= HEADER_SIZE) {
            "Output buffer too small for $HEADER_SIZE-byte header"
        }
        val buffer = ByteBuffer.wrap(out, offset, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buffer.put(MAGIC_BYTE_0)
        buffer.put(MAGIC_BYTE_1)
        buffer.put(header.version.toByte())
        buffer.put(header.type.code.toByte())
        buffer.putInt(header.sessionId.toInt())
        buffer.putInt(header.payloadLength)
        buffer.putInt(header.flags)
    }

    @Throws(ProtocolException::class)
    fun decodeHeader(bytes: ByteArray, offset: Int = 0): FrameHeader {
        if (offset < 0 || bytes.size - offset < HEADER_SIZE) {
            throw ProtocolException("Insufficient bytes for header: ${bytes.size - offset}")
        }
        val buffer = ByteBuffer.wrap(bytes, offset, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        val magic0 = buffer.get()
        val magic1 = buffer.get()
        if (magic0 != MAGIC_BYTE_0 || magic1 != MAGIC_BYTE_1) {
            throw ProtocolException(
                "Invalid magic bytes: 0x%02X 0x%02X".format(
                    magic0.toInt() and 0xFF,
                    magic1.toInt() and 0xFF,
                )
            )
        }

        val version = buffer.get().toInt() and 0xFF
        if (version != PROTOCOL_VERSION.toInt()) {
            throw ProtocolException("Unsupported protocol version: $version")
        }

        val typeCode = buffer.get().toInt() and 0xFF
        val type = MessageType.fromCode(typeCode)
            ?: throw ProtocolException("Unknown message type: 0x%02X".format(typeCode))

        val sessionId = buffer.getInt().toLong() and UINT32_MAX
        val payloadLengthUnsigned = buffer.getInt().toLong() and UINT32_MAX
        if (payloadLengthUnsigned > MAX_PAYLOAD_LENGTH.toLong()) {
            throw ProtocolException(
                "Payload length exceeds maximum ($MAX_PAYLOAD_LENGTH): $payloadLengthUnsigned"
            )
        }

        val flags = buffer.getInt()
        return FrameHeader(
            version = version,
            type = type,
            sessionId = sessionId,
            payloadLength = payloadLengthUnsigned.toInt(),
            flags = flags,
        )
    }

    @Throws(IOException::class)
    fun readFully(input: InputStream, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset) {
        var totalRead = 0
        while (totalRead < length) {
            val read = input.read(buffer, offset + totalRead, length - totalRead)
            if (read < 0) {
                throw EOFException("Stream closed after reading $totalRead of $length bytes")
            }
            totalRead += read
        }
    }
}
