# MARC MIRROR — Future Android Kotlin Integration Guide

This document defines the exact wire protocol and integration sequence for the future **Android Kotlin** client application (`MediaProjection` + `MediaCodec`) to connect to **MARC MIRROR Desktop** without requiring ADB or USB debugging.

---

## 1. End-to-End Video Pipeline

```text
Android MediaProjection
  → Android MediaCodec (H.264 / H.265 encoder)
  → Framed Binary Protocol v1 (TCP over USB tethering or local LAN)
  → MarcMirror.Desktop TcpTransport
  → IVideoDecoder (Media Foundation / FFmpeg hardware decoder)
  → IVideoRenderer (Direct3D / D3DImage WPF surface)
```

> **Security Model:** MARC MIRROR is strictly **view-only**. The protocol defines no input, touch, mouse, or keyboard injection message types.

---

## 2. Default Transport Parameters

- **Protocol:** TCP (default port `45800`, configurable in Connection Settings)
- **Byte Order:** Big-Endian (Network Byte Order)
- **Network Scope:** Local/private subnets and loopback only by default (`127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`)
- **Future Wireless Transport:** `WebRtcTransport` implements the same `ITransport` interface for future SDP/ICE/SRTP streaming over Wi-Fi.

---

## 3. Binary Frame Header (16 Bytes, Big-Endian)

Every TCP message is strictly length-prefixed so packet fragmentation never corrupts message boundaries:

| Offset | Size | Field | Value / Description |
|---:|---:|---|---|
| `0..1` | 2 bytes | Magic | `0x4D 0x4D` (`"MM"`) |
| `2` | 1 byte | Protocol Version | `1` |
| `3` | 1 byte | Message Type | See `MessageType` table below |
| `4..7` | 4 bytes | Session ID | `uint32` assigned by host in `HandshakeResponse` |
| `8..11` | 4 bytes | Payload Length | `uint32` (max `16,777,216` bytes / 16 MiB) |
| `12..15` | 4 bytes | Flags | Bitmask (`0x01` = KeyFrame, `0x02` = CodecConfig, `0x04` = EndOfStream) |
| `16..N` | `Length` | Payload | UTF-8 JSON for control messages, or raw Annex-B NAL units for video |

### Message Types

| Value | Name | Payload |
|---|---|---|
| `0x01` | `HandshakeRequest` | JSON (`deviceId`, `deviceName`, `manufacturer`, `model`, `androidVersion`, `appVersion`, `transportMode`) |
| `0x02` | `HandshakeResponse` | JSON (`accepted`, `sessionId`, `hostName`, `hostVersion`, `reason`, `viewOnly`) |
| `0x03` | `Ping` | Empty or 8-byte timestamp |
| `0x04` | `Pong` | Echo of `Ping` payload |
| `0x05` | `Disconnect` | JSON (`reason`) |
| `0x06` | `Error` | JSON (`code`, `message`) |
| `0x10` | `DeviceCapabilities` | JSON (`nativeWidth`, `nativeHeight`, `supportedCodecs`, `supportedFrameRates`, `supportedResolutions`, `maxBitrateMbps`) |
| `0x11` | `ConfigureStream` | JSON (`resolution`, `fps`, `codec`, `bitrateMbps`) |
| `0x12` | `ConfigureStreamAck` | JSON (`applied`, `appliedWidth`, `appliedHeight`, `appliedFps`, `appliedCodec`, `appliedBitrateMbps`, `message`) |
| `0x13` | `RequestKeyFrame` | Empty |
| `0x20` | `VideoConfig` | Raw SPS/PPS (H.264) or VPS/SPS/PPS (H.265) |
| `0x21` | `VideoFrame` | Raw encoded H.264/H.265 frame |
| `0x30` | `StatsReport` | JSON (`encoderFps`, `bitrateMbps`, `droppedFrames`, `timestampUnixMs`) |

---

## 4. Connection Handshake & Capability Negotiation

1. Android connects to `<windows-host-ip>:45800` via `Socket`.
2. Android sends `HandshakeRequest` (`sessionId = 0`).
3. If host confirmation is enabled, the Windows user clicks **Accept** or **Reject**.
4. Windows responds with `HandshakeResponse` containing `accepted: true` and the assigned `sessionId`.
5. Android sends `DeviceCapabilities` advertising what the phone's `MediaCodec` actually supports.
6. Windows may send `ConfigureStream` with the user's preferred resolution/FPS/codec/bitrate.
7. Android replies with `ConfigureStreamAck` stating what was actually applied.
8. Android sends `VideoConfig` (SPS/PPS/VPS) followed by `VideoFrame` packets.

---

## 5. Minimal Kotlin Framing Example

```kotlin
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object MarcMirrorProtocol {
    const val MAGIC_0: Byte = 0x4D // 'M'
    const val MAGIC_1: Byte = 0x4D // 'M'
    const val VERSION: Byte = 1

    const val TYPE_HANDSHAKE_REQUEST: Byte = 0x01
    const val TYPE_VIDEO_CONFIG: Byte = 0x20
    const val TYPE_VIDEO_FRAME: Byte = 0x21

    const val FLAG_KEY_FRAME: Int = 1 shl 0

    fun writeFrame(
        out: OutputStream,
        type: Byte,
        sessionId: Int,
        flags: Int,
        payload: ByteArray
    ) {
        val header = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
            put(MAGIC_0)
            put(MAGIC_1)
            put(VERSION)
            put(type)
            putInt(sessionId)
            putInt(payload.size)
            putInt(flags)
        }
        out.write(header.array())
        if (payload.isNotEmpty()) {
            out.write(payload)
        }
        out.flush()
    }
}
```
