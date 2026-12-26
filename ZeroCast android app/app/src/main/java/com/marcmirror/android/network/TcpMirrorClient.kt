package com.marcmirror.android.network

import android.util.Log
import com.marcmirror.android.protocol.AudioConfigPayload
import com.marcmirror.android.protocol.ConfigureStream
import com.marcmirror.android.protocol.ConfigureStreamAck
import com.marcmirror.android.protocol.DeviceCapabilities
import com.marcmirror.android.protocol.DisconnectPayload
import com.marcmirror.android.protocol.ErrorPayload
import com.marcmirror.android.protocol.HandshakeRequest
import com.marcmirror.android.protocol.HandshakeResponse
import com.marcmirror.android.protocol.MarcMirrorProtocol
import com.marcmirror.android.protocol.MarcMirrorProtocol.MessageType
import com.marcmirror.android.protocol.StatsReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Asynchronous framed TCP client for the MARC MIRROR v1 wire protocol.
 * Handles handshake, keepalive ping/pong, control messaging, and backpressure-aware video streaming.
 */
class TcpMirrorClient(
    private val host: String,
    private val port: Int,
    private val listener: Listener,
    private val fallbackHost: String? = null,
) {
    interface Listener {
        fun onConnecting()
        fun onWaitingForApproval()
        fun onConnected(
            sessionId: Long,
            hostName: String,
            hostVersion: String,
            viewOnly: Boolean,
            hostSupportsAudio: Boolean,
        )
        fun onRejected(reason: String)
        fun onConfigureStream(config: ConfigureStream)
        fun onRequestKeyFrame()
        fun onRemoteDisconnect(reason: String)
        fun onRemoteError(code: String, message: String)
        fun onDisconnected(reason: String?, isError: Boolean)
        fun onFrameDropped(totalDropped: Long)
    }

    private data class OutgoingPacket(
        val type: MessageType,
        val payload: ByteArray,
        val flags: Int,
        val onSentBytes: Int = 0,
    )

    private val closed = AtomicBoolean(false)
    private val disconnectNotified = AtomicBoolean(false)
    private val writeMutex = Mutex()
    private val headerWriteBuffer = ByteArray(MarcMirrorProtocol.HEADER_SIZE)
    private val droppedFrames = AtomicLong(0L)
    private val bytesSent = AtomicLong(0L)

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var inputStream: BufferedInputStream? = null

    @Volatile
    private var outputStream: BufferedOutputStream? = null

    @Volatile
    var sessionId: Long = 0L
        private set

    private var videoChannel: Channel<OutgoingPacket>? = null
    private var audioChannel: Channel<OutgoingPacket>? = null
    private var writerJob: Job? = null
    private var audioWriterJob: Job? = null

    fun getAndResetBytesSent(): Long = bytesSent.getAndSet(0L)

    fun totalDroppedFrames(): Long = droppedFrames.get()

    suspend fun runSession(
        scope: CoroutineScope,
        handshakeRequest: HandshakeRequest,
    ) = withContext(Dispatchers.IO) {
        var disconnectReason: String? = null
        var isError = false
        var suppressDisconnectCallback = false

        try {
            listener.onConnecting()

            val tcpSocket = connectWithFallback()

            if (closed.get()) {
                tcpSocket.close()
                return@withContext
            }

            socket = tcpSocket
            inputStream = BufferedInputStream(tcpSocket.getInputStream(), READ_BUFFER_BYTES)
            outputStream = BufferedOutputStream(tcpSocket.getOutputStream(), WRITE_BUFFER_BYTES)

            // Step 2: Send HandshakeRequest with sessionId = 0
            sessionId = 0L
            sendFrameRaw(
                type = MessageType.HANDSHAKE_REQUEST,
                payload = handshakeRequest.toUtf8Bytes(),
                flags = MarcMirrorProtocol.FLAG_NONE,
                overrideSessionId = 0L,
            )

            listener.onWaitingForApproval()

            // Step 3: Wait for HandshakeResponse
            val response = awaitHandshakeResponse()
            if (response == null) {
                suppressDisconnectCallback = true
                return@withContext
            }

            if (!response.accepted) {
                val reason = response.reason.ifBlank { "Rejected by host" }
                suppressDisconnectCallback = true
                listener.onRejected(reason)
                closeSocketQuietly()
                return@withContext
            }

            sessionId = response.sessionId
            // Remove handshake read timeout for steady-state streaming
            tcpSocket.soTimeout = 0

            // Start bounded video writer coroutine so encoder thread never blocks on TCP stalls
            val channel = Channel<OutgoingPacket>(capacity = VIDEO_QUEUE_CAPACITY)
            videoChannel = channel
            writerJob = scope.launch(Dispatchers.IO) {
                drainQueue(channel, countBytes = true)
            }

            // Separate bounded audio writer coroutine so audio never stalls behind video frames
            val aChannel = Channel<OutgoingPacket>(capacity = AUDIO_QUEUE_CAPACITY)
            audioChannel = aChannel
            audioWriterJob = scope.launch(Dispatchers.IO) {
                drainQueue(aChannel, countBytes = false)
            }

            // Step 4: Notify listener (Service sends DeviceCapabilities immediately)
            listener.onConnected(
                sessionId = response.sessionId,
                hostName = response.hostName,
                hostVersion = response.hostVersion,
                viewOnly = response.viewOnly,
                hostSupportsAudio = response.supportsAudio,
            )

            // Step 5: Listen asynchronously for control messages
            val headerBuffer = ByteArray(MarcMirrorProtocol.HEADER_SIZE)
            while (isActive && !closed.get()) {
                val input = inputStream ?: break
                MarcMirrorProtocol.readFully(input, headerBuffer)
                val header = MarcMirrorProtocol.decodeHeader(headerBuffer)
                val payload = if (header.payloadLength > 0) {
                    ByteArray(header.payloadLength).also {
                        MarcMirrorProtocol.readFully(input, it)
                    }
                } else {
                    EMPTY_BYTES
                }

                when (header.type) {
                    MessageType.PING -> {
                        // Echo exact payload back as Pong
                        sendFrameRaw(MessageType.PONG, payload, MarcMirrorProtocol.FLAG_NONE)
                    }

                    MessageType.PONG -> {
                        // Keepalive acknowledged
                    }

                    MessageType.CONFIGURE_STREAM -> {
                        try {
                            val config = ConfigureStream.fromUtf8Bytes(payload)
                            listener.onConfigureStream(config)
                        } catch (e: JSONException) {
                            Log.w(TAG, "Invalid ConfigureStream payload", e)
                            sendError("invalid_config", "Malformed ConfigureStream JSON: ${e.message}")
                        }
                    }

                    MessageType.REQUEST_KEY_FRAME -> {
                        listener.onRequestKeyFrame()
                    }

                    MessageType.DISCONNECT -> {
                        val disconnect = DisconnectPayload.fromUtf8Bytes(payload)
                        val reason = disconnect.reason.ifBlank { "Host disconnected" }
                        disconnectReason = reason
                        isError = false
                        suppressDisconnectCallback = true
                        listener.onRemoteDisconnect(reason)
                        break
                    }

                    MessageType.ERROR -> {
                        val error = ErrorPayload.fromUtf8Bytes(payload)
                        disconnectReason = error.message.ifBlank { error.code }
                        isError = true
                        listener.onRemoteError(error.code, disconnectReason)
                    }

                    else -> {
                        Log.d(TAG, "Ignoring unexpected message type: ${header.type}")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            if (!closed.get()) {
                disconnectReason = "Timed out waiting for PC response"
                isError = true
            }
        } catch (e: EOFException) {
            if (!closed.get()) {
                disconnectReason = "Connection closed by host"
                isError = true
            }
        } catch (e: MarcMirrorProtocol.ProtocolException) {
            if (!closed.get()) {
                Log.e(TAG, "Protocol error", e)
                disconnectReason = e.message ?: "Protocol error"
                isError = true
            }
        } catch (e: IOException) {
            if (!closed.get()) {
                Log.e(TAG, "Network error", e)
                disconnectReason = e.message ?: "Network error"
                isError = true
            }
        } finally {
            closeResources()
            if (!suppressDisconnectCallback && disconnectNotified.compareAndSet(false, true)) {
                listener.onDisconnected(disconnectReason, isError)
            }
        }
    }

    private fun connectWithFallback(): Socket {
        val candidates = buildList {
            add(host)
            val fb = fallbackHost?.trim()
            if (!fb.isNullOrEmpty() && fb != host) {
                add(fb)
            }
        }
        var lastError: IOException? = null
        for ((index, candidateHost) in candidates.withIndex()) {
            if (closed.get()) throw IOException("Connection cancelled")
            val targetEndpoint = InetSocketAddress(candidateHost, port)
            val candidateSocket = Socket()
            try {
                candidateSocket.tcpNoDelay = true
                // IPTOS_LOWDELAY hints Wi-Fi/OS drivers to prioritize real-time video packets
                try {
                    candidateSocket.trafficClass = 0x10
                } catch (_: Exception) {
                }
                candidateSocket.sendBufferSize = SEND_BUFFER_BYTES
                candidateSocket.receiveBufferSize = RECEIVE_BUFFER_BYTES
                candidateSocket.connect(targetEndpoint, CONNECT_TIMEOUT_MS)
                candidateSocket.soTimeout = HANDSHAKE_TIMEOUT_MS
                if (index > 0) {
                    Log.i(TAG, "Connected via fallback host $candidateHost:$port")
                }
                return candidateSocket
            } catch (e: IOException) {
                try {
                    candidateSocket.close()
                } catch (_: Exception) {
                }
                lastError = e
                if (index < candidates.lastIndex) {
                    Log.w(TAG, "Primary host $candidateHost:$port failed (${e.message}); trying fallback")
                }
            }
        }
        throw lastError ?: IOException("Unable to connect to $host:$port")
    }

    private suspend fun awaitHandshakeResponse(): HandshakeResponse? {
        val headerBuffer = ByteArray(MarcMirrorProtocol.HEADER_SIZE)
        val input = inputStream ?: return null

        while (!closed.get()) {
            MarcMirrorProtocol.readFully(input, headerBuffer)
            val header = MarcMirrorProtocol.decodeHeader(headerBuffer)
            val payload = if (header.payloadLength > 0) {
                ByteArray(header.payloadLength).also {
                    MarcMirrorProtocol.readFully(input, it)
                }
            } else {
                EMPTY_BYTES
            }

            when (header.type) {
                MessageType.HANDSHAKE_RESPONSE -> {
                    return HandshakeResponse.fromUtf8Bytes(payload)
                }

                MessageType.PING -> {
                    sendFrameRaw(MessageType.PONG, payload, MarcMirrorProtocol.FLAG_NONE, overrideSessionId = 0L)
                }

                MessageType.DISCONNECT -> {
                    val reason = DisconnectPayload.fromUtf8Bytes(payload).reason.ifBlank {
                        "Host closed connection during handshake"
                    }
                    listener.onRejected(reason)
                    return null
                }

                MessageType.ERROR -> {
                    val error = ErrorPayload.fromUtf8Bytes(payload)
                    val reason = error.message.ifBlank { error.code }
                    listener.onRejected(reason)
                    return null
                }

                else -> {
                    Log.w(TAG, "Ignoring message ${header.type} while awaiting HandshakeResponse")
                }
            }
        }
        return null
    }

    private suspend fun drainQueue(channel: Channel<OutgoingPacket>, countBytes: Boolean) {
        try {
            for (packet in channel) {
                if (closed.get()) break
                sendFrameRaw(packet.type, packet.payload, packet.flags)
                if (countBytes && packet.onSentBytes > 0) {
                    bytesSent.addAndGet(packet.onSentBytes.toLong())
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (!closed.get()) {
                Log.e(TAG, "Stream writer failed", e)
                closeSocketQuietly()
            }
        }
    }

    suspend fun sendCapabilities(capabilities: DeviceCapabilities) {
        sendFrameRaw(MessageType.DEVICE_CAPABILITIES, capabilities.toUtf8Bytes(), MarcMirrorProtocol.FLAG_NONE)
    }

    suspend fun sendConfigureStreamAck(ack: ConfigureStreamAck) {
        sendFrameRaw(MessageType.CONFIGURE_STREAM_ACK, ack.toUtf8Bytes(), MarcMirrorProtocol.FLAG_NONE)
    }

    suspend fun sendAudioConfig(config: AudioConfigPayload) {
        sendFrameRaw(MessageType.AUDIO_CONFIG, config.toUtf8Bytes(), MarcMirrorProtocol.FLAG_CODEC_CONFIG)
    }

    /**
     * Enqueues AudioConfig (0x22) into the audio FIFO channel so it is strictly guaranteed
     * to be transmitted before the first AudioFrame (0x23).
     */
    fun enqueueAudioConfig(config: AudioConfigPayload): Boolean {
        if (closed.get()) return false
        val channel = audioChannel ?: return false
        return channel.trySend(
            OutgoingPacket(
                type = MessageType.AUDIO_CONFIG,
                payload = config.toUtf8Bytes(),
                flags = MarcMirrorProtocol.FLAG_CODEC_CONFIG,
                onSentBytes = 0,
            )
        ).isSuccess
    }

    /**
     * Non-blocking enqueue for raw 16-bit PCM audio frames.
     * Drops oldest/overflow chunk when congested so audio stays live with zero delay buildup.
     */
    fun enqueueAudioFrame(pcmData: ByteArray) {
        if (closed.get() || pcmData.isEmpty()) return
        val channel = audioChannel ?: return
        channel.trySend(
            OutgoingPacket(
                type = MessageType.AUDIO_FRAME,
                payload = pcmData,
                flags = MarcMirrorProtocol.FLAG_NONE,
                onSentBytes = 0,
            )
        )
    }

    suspend fun sendStatsReport(stats: StatsReport) {
        sendFrameRaw(MessageType.STATS_REPORT, stats.toUtf8Bytes(), MarcMirrorProtocol.FLAG_NONE)
    }

    suspend fun sendError(code: String, message: String) {
        try {
            sendFrameRaw(
                MessageType.ERROR,
                ErrorPayload(code = code, message = message).toUtf8Bytes(),
                MarcMirrorProtocol.FLAG_NONE,
            )
        } catch (_: IOException) {
            // Best-effort
        }
    }

    /**
     * Suspends until the VideoConfig (SPS/PPS or VPS/SPS/PPS) packet is enqueued,
     * preserving strict FIFO ordering before subsequent video frames without dropping config data.
     */
    suspend fun sendVideoConfig(annexBConfig: ByteArray) {
        if (closed.get() || annexBConfig.isEmpty()) return
        val channel = videoChannel ?: return
        val packet = OutgoingPacket(
            type = MessageType.VIDEO_CONFIG,
            payload = annexBConfig,
            flags = MarcMirrorProtocol.FLAG_CODEC_CONFIG,
            onSentBytes = annexBConfig.size,
        )
        try {
            channel.send(packet)
        } catch (_: Exception) {
            // Channel closed during shutdown
        }
    }

    private val waitingForKeyFrame = AtomicBoolean(false)

    /**
     * Non-blocking enqueue for encoded Annex-B video frames.
     * On drop, drops all subsequent P-frames until the next clean IDR keyframe arrives
     * so the decoder never displays smeared/macroblock-corrupted frames.
     *
     * @return true if enqueued, false if dropped.
     */
    fun enqueueVideoFrame(annexBFrame: ByteArray, isKeyFrame: Boolean, isEndOfStream: Boolean = false): Boolean {
        if (closed.get() || annexBFrame.isEmpty()) return false
        val channel = videoChannel ?: return false

        // If we recently dropped a frame, discard broken P-frames until a clean IDR keyframe arrives
        if (waitingForKeyFrame.get()) {
            if (!isKeyFrame && !isEndOfStream) {
                val total = droppedFrames.incrementAndGet()
                listener.onFrameDropped(total)
                return false
            }
            waitingForKeyFrame.set(false)
        }

        var flags = MarcMirrorProtocol.FLAG_NONE
        if (isKeyFrame) flags = flags or MarcMirrorProtocol.FLAG_KEY_FRAME
        if (isEndOfStream) flags = flags or MarcMirrorProtocol.FLAG_END_OF_STREAM

        val packet = OutgoingPacket(
            type = MessageType.VIDEO_FRAME,
            payload = annexBFrame,
            flags = flags,
            onSentBytes = annexBFrame.size,
        )
        val sent = channel.trySend(packet).isSuccess
        if (!sent) {
            if (!isEndOfStream) {
                waitingForKeyFrame.set(true)
            }
            val total = droppedFrames.incrementAndGet()
            listener.onFrameDropped(total)
        }
        return sent
    }

    suspend fun sendFrameRaw(
        type: MessageType,
        payload: ByteArray,
        flags: Int,
        overrideSessionId: Long? = null,
    ) {
        if (closed.get()) return
        if (payload.size > MarcMirrorProtocol.MAX_PAYLOAD_LENGTH) {
            throw MarcMirrorProtocol.ProtocolException(
                "Outgoing payload exceeds max size: ${payload.size}"
            )
        }
        writeMutex.withLock {
            val out = outputStream ?: throw IOException("Socket output stream is closed")
            val header = MarcMirrorProtocol.FrameHeader(
                type = type,
                sessionId = overrideSessionId ?: sessionId,
                payloadLength = payload.size,
                flags = flags,
            )
            MarcMirrorProtocol.encodeHeader(header, headerWriteBuffer, 0)
            out.write(headerWriteBuffer, 0, MarcMirrorProtocol.HEADER_SIZE)
            if (payload.isNotEmpty()) {
                out.write(payload)
            }
            out.flush()
        }
    }

    suspend fun sendDisconnectAndClose(reason: String) {
        if (closed.get()) return
        try {
            withContext(Dispatchers.IO) {
                val out = outputStream
                if (out != null && !closed.get()) {
                    writeMutex.withLock {
                        val payload = DisconnectPayload(reason).toUtf8Bytes()
                        val header = MarcMirrorProtocol.FrameHeader(
                            type = MessageType.DISCONNECT,
                            sessionId = sessionId,
                            payloadLength = payload.size,
                            flags = MarcMirrorProtocol.FLAG_NONE,
                        )
                        MarcMirrorProtocol.encodeHeader(header, headerWriteBuffer, 0)
                        out.write(headerWriteBuffer, 0, MarcMirrorProtocol.HEADER_SIZE)
                        out.write(payload)
                        out.flush()
                    }
                }
            }
        } catch (_: Exception) {
            // Best-effort disconnect notification
        } finally {
            closeResources()
        }
    }

    fun close() {
        closeResources()
    }

    private fun closeResources() {
        if (!closed.compareAndSet(false, true)) return
        videoChannel?.close()
        videoChannel = null
        audioChannel?.close()
        audioChannel = null
        writerJob?.cancel()
        writerJob = null
        audioWriterJob?.cancel()
        audioWriterJob = null
        closeSocketQuietly()
    }

    private fun closeSocketQuietly() {
        try {
            socket?.shutdownInput()
        } catch (_: Exception) {
        }
        try {
            socket?.shutdownOutput()
        } catch (_: Exception) {
        }
        try {
            inputStream?.close()
        } catch (_: Exception) {
        }
        try {
            outputStream?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        inputStream = null
        outputStream = null
        socket = null
    }

    companion object {
        private const val TAG = "TcpMirrorClient"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val HANDSHAKE_TIMEOUT_MS = 60_000
        private const val READ_BUFFER_BYTES = 32 * 1024
        private const val WRITE_BUFFER_BYTES = 128 * 1024
        // Balanced buffers: enough headroom to prevent Wi-Fi micro-burst drops without huge lag
        private const val SEND_BUFFER_BYTES = 1024 * 1024
        private const val RECEIVE_BUFFER_BYTES = 64 * 1024
        private const val VIDEO_QUEUE_CAPACITY = 18
        private const val AUDIO_QUEUE_CAPACITY = 20
        private val EMPTY_BYTES = ByteArray(0)
    }
}
