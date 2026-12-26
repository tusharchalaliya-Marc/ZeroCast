package com.marcmirror.android.protocol

import android.media.MediaFormat
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.nio.charset.StandardCharsets

enum class VideoCodec(val wireValue: String, val mimeType: String, val displayName: String) {
    H264("h264", MediaFormat.MIMETYPE_VIDEO_AVC, "H.264"),
    H265("h265", MediaFormat.MIMETYPE_VIDEO_HEVC, "H.265");

    companion object {
        fun fromWireValue(value: String?): VideoCodec? =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) }
    }
}

enum class StreamResolution(val wireValue: String, val shortSideLimit: Int?) {
    NATIVE("native", null),
    P720("p720", 720),
    P1080("p1080", 1080),
    P1440("p1440", 1440),
    P2160("p2160", 2160);

    companion object {
        fun fromWireValue(value: String?): StreamResolution? =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) }
    }
}

interface JsonPayload {
    fun toJson(): JSONObject

    fun toUtf8Bytes(): ByteArray = toJson().toString().toByteArray(StandardCharsets.UTF_8)
}

data class HandshakeRequest(
    val deviceId: String,
    val deviceName: String,
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val appVersion: String,
    val transportMode: String = MarcMirrorProtocol.TRANSPORT_MODE_USB_TCP,
    val supportsAudio: Boolean = false,
) : JsonPayload {
    override fun toJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("deviceName", deviceName)
        put("manufacturer", manufacturer)
        put("model", model)
        put("androidVersion", androidVersion)
        put("appVersion", appVersion)
        put("transportMode", transportMode)
        put("supportsAudio", supportsAudio)
    }
}

data class HandshakeResponse(
    val accepted: Boolean,
    val sessionId: Long,
    val hostName: String,
    val hostVersion: String,
    val reason: String,
    val viewOnly: Boolean,
    val supportsAudio: Boolean = false,
) {
    companion object {
        @Throws(JSONException::class)
        fun fromUtf8Bytes(bytes: ByteArray): HandshakeResponse {
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            return HandshakeResponse(
                accepted = json.optBoolean("accepted", false),
                sessionId = json.optLong("sessionId", 0L) and MarcMirrorProtocol.UINT32_MAX,
                hostName = json.optString("hostName", ""),
                hostVersion = json.optString("hostVersion", ""),
                reason = json.optString("reason", ""),
                viewOnly = json.optBoolean("viewOnly", true),
                supportsAudio = json.optBoolean("supportsAudio", false),
            )
        }
    }
}

data class DisconnectPayload(
    val reason: String,
) : JsonPayload {
    override fun toJson(): JSONObject = JSONObject().apply {
        put("reason", reason)
    }

    companion object {
        fun fromUtf8Bytes(bytes: ByteArray): DisconnectPayload {
            if (bytes.isEmpty()) return DisconnectPayload("")
            return try {
                val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
                DisconnectPayload(reason = json.optString("reason", ""))
            } catch (_: JSONException) {
                DisconnectPayload("")
            }
        }
    }
}

data class ErrorPayload(
    val code: String,
    val message: String,
) : JsonPayload {
    override fun toJson(): JSONObject = JSONObject().apply {
        put("code", code)
        put("message", message)
    }

    companion object {
        fun fromUtf8Bytes(bytes: ByteArray): ErrorPayload {
            if (bytes.isEmpty()) return ErrorPayload("unknown", "Unknown host error")
            return try {
                val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
                ErrorPayload(
                    code = json.optString("code", "unknown"),
                    message = json.optString("message", ""),
                )
            } catch (_: JSONException) {
                ErrorPayload("invalid_payload", String(bytes, StandardCharsets.UTF_8))
            }
        }
    }
}

data class DeviceCapabilities(
    val nativeWidth: Int,
    val nativeHeight: Int,
    val supportedCodecs: List<VideoCodec>,
    val supportedFrameRates: List<Int>,
    val supportedResolutions: List<StreamResolution>,
    val maxBitrateMbps: Int,
) : JsonPayload {
    override fun toJson(): JSONObject = JSONObject().apply {
        put("nativeWidth", nativeWidth)
        put("nativeHeight", nativeHeight)
        put("supportedCodecs", JSONArray().apply {
            supportedCodecs.forEach { put(it.wireValue) }
        })
        put("supportedFrameRates", JSONArray().apply {
            supportedFrameRates.forEach { put(it) }
        })
        put("supportedResolutions", JSONArray().apply {
            supportedResolutions.forEach { put(it.wireValue) }
        })
        put("maxBitrateMbps", maxBitrateMbps)
    }
}

data class ConfigureStream(
    val resolution: StreamResolution,
    val fps: Int,
    val codec: VideoCodec,
    val bitrateMbps: Int,
) {
    companion object {
        @Throws(JSONException::class)
        fun fromUtf8Bytes(bytes: ByteArray): ConfigureStream {
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            val resolution = StreamResolution.fromWireValue(json.optString("resolution", "native"))
                ?: StreamResolution.NATIVE
            val codec = VideoCodec.fromWireValue(json.optString("codec", "h264"))
                ?: VideoCodec.H264
            val fps = json.optInt("fps", 30).coerceIn(1, 120)
            val bitrateMbps = json.optInt("bitrateMbps", 8).coerceIn(1, 100)
            return ConfigureStream(
                resolution = resolution,
                fps = fps,
                codec = codec,
                bitrateMbps = bitrateMbps,
            )
        }
    }
}

data class ConfigureStreamAck(
    val applied: Boolean,
    val appliedWidth: Int,
    val appliedHeight: Int,
    val appliedFps: Int,
    val appliedCodec: VideoCodec,
    val appliedBitrateMbps: Int,
    val message: String,
) : JsonPayload {
    override fun toJson(): JSONObject = JSONObject().apply {
        put("applied", applied)
        put("appliedWidth", appliedWidth)
        put("appliedHeight", appliedHeight)
        put("appliedFps", appliedFps)
        put("appliedCodec", appliedCodec.wireValue)
        put("appliedBitrateMbps", appliedBitrateMbps)
        put("message", message)
    }
}

data class StatsReport(
    val encoderFps: Double,
    val bitrateMbps: Double,
    val droppedFrames: Long,
    val timestampUnixMs: Long,
) : JsonPayload {
    override fun toJson(): JSONObject = JSONObject().apply {
        put("encoderFps", encoderFps)
        put("bitrateMbps", bitrateMbps)
        put("droppedFrames", droppedFrames)
        put("timestampUnixMs", timestampUnixMs)
    }
}

data class AudioConfigPayload(
    val codec: String = "pcm",
    val sampleRate: Int = 48_000,
    val channels: Int = 2,
    val bitsPerSample: Int = 16,
) : JsonPayload {
    override fun toJson(): JSONObject = JSONObject().apply {
        put("codec", codec)
        put("sampleRate", sampleRate)
        put("channels", channels)
        put("bitsPerSample", bitsPerSample)
    }
}
