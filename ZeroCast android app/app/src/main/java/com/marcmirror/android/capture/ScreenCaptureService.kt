package com.marcmirror.android.capture

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.RingtoneManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.marcmirror.android.R
import com.marcmirror.android.network.TcpMirrorClient
import com.marcmirror.android.protocol.ConfigureStream
import com.marcmirror.android.protocol.ConfigureStreamAck
import com.marcmirror.android.protocol.DeviceCapabilities
import com.marcmirror.android.protocol.HandshakeRequest
import com.marcmirror.android.protocol.MarcMirrorProtocol
import com.marcmirror.android.protocol.StatsReport
import com.marcmirror.android.protocol.StreamResolution
import com.marcmirror.android.protocol.VideoCodec
import com.marcmirror.android.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.roundToInt

enum class ConnectionStatus(val label: String) {
    DISCONNECTED("Disconnected"),
    CONNECTING("Connecting"),
    WAITING_FOR_APPROVAL("Waiting for PC approval"),
    STREAMING("Streaming"),
    ERROR("Error"),
}

data class MirrorUiState(
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val statusDetail: String? = null,
    val hostName: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double = 0.0,
    val bitrateMbps: Double = 0.0,
    val droppedFrames: Long = 0L,
    val codecLabel: String? = null,
) {
    val isActive: Boolean
        get() = status == ConnectionStatus.CONNECTING ||
            status == ConnectionStatus.WAITING_FOR_APPROVAL ||
            status == ConnectionStatus.STREAMING
}

/**
 * Foreground Service managing MediaProjection screen capture, VirtualDisplay,
 * MediaCodec H.264/H.265 Annex-B encoding, and the framed TCP mirror client.
 *
 * Strictly view-only: captures screen pixels only, with no accessibility or input injection.
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val encoderMutex = Mutex()
    private val stopping = AtomicBoolean(false)
    private val encodedFramesSinceTick = AtomicLong(0L)
    private val lastSyncRequestMs = AtomicLong(0L)

    @Volatile
    private var tcpClient: TcpMirrorClient? = null
    private var sessionJob: Job? = null
    private var encoderJob: Job? = null
    private var statsJob: Job? = null
    private var orientationJob: Job? = null

    private var displayManager: DisplayManager? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionThread: HandlerThread? = null
    private var projectionHandler: Handler? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var mediaCodec: MediaCodec? = null

    @Volatile
    private var inputSurface: Surface? = null

    private var cachedCapabilities: DeviceCapabilities? = null
    @Volatile
    private var lastStreamConfig: ConfigureStream? = null

    @Volatile
    private var activeCodec: VideoCodec? = null

    @Volatile
    private var activeWidth: Int = 0

    @Volatile
    private var activeHeight: Int = 0

    private var activeFps: Int = 0
    private var activeBitrateMbps: Int = 0
    private var initialNativeWidth: Int = 0
    private var initialNativeHeight: Int = 0
    private var initialDisplayRotation: Int = Surface.ROTATION_0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && !stopping.get()) {
                scheduleOrientationCheck()
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system or user")
            requestShutdown(
                sendDisconnect = true,
                disconnectReason = "Screen capture ended on device",
                finalStatus = ConnectionStatus.DISCONNECTED,
                detail = "Screen capture stopped",
            )
        }
    }

    private var audioCaptureManager: AudioCaptureManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                requestShutdown(
                    sendDisconnect = true,
                    disconnectReason = "Stopped by user",
                    finalStatus = ConnectionStatus.DISCONNECTED,
                    detail = null,
                )
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty().trim()
                val fallbackHost = intent.getStringExtra(EXTRA_FALLBACK_HOST)?.trim()?.takeIf { it.isNotEmpty() }
                val port = intent.getIntExtra(EXTRA_PORT, MarcMirrorProtocol.DEFAULT_PORT)
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = extractResultData(intent)

                if (host.isEmpty() || port !in 1..65535 || resultCode != Activity.RESULT_OK || resultData == null) {
                    updateState {
                        it.copy(
                            status = ConnectionStatus.ERROR,
                            statusDetail = "Invalid start parameters or missing capture permission",
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }

                // Step 1: Enter foreground with mediaProjection type BEFORE calling getMediaProjection (Android 14+ requirement)
                if (!promoteToForeground("Connecting to $host:$port")) {
                    updateState {
                        it.copy(
                            status = ConnectionStatus.ERROR,
                            statusDetail = "Unable to start foreground capture service",
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }

                // Reset previous session state if any and prevent duplicate active sessions
                if (sessionJob?.isActive == true && !stopping.get()) {
                    Log.w(TAG, "Mirroring session already active; ignoring duplicate START intent")
                    return START_NOT_STICKY
                }
                stopping.set(false)
                startMirrorSession(host, port, resultCode, resultData, fallbackHost)
                return START_NOT_STICKY
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!stopping.get() && activeCodec != null) {
            scheduleOrientationCheck()
        }
    }

    override fun onDestroy() {
        serviceScope.launch {
            releaseAllResources(sendDisconnect = false, reason = null)
            serviceScope.cancel()
        }
        super.onDestroy()
    }

    private fun startMirrorSession(
        host: String,
        port: Int,
        resultCode: Int,
        resultData: Intent,
        fallbackHost: String? = null,
    ) {
        updateState {
            MirrorUiState(
                status = ConnectionStatus.CONNECTING,
                statusDetail = "$host:$port",
            )
        }

        // Obtain MediaProjection strictly after startForeground()
        val projection = try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            manager.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to obtain MediaProjection", e)
            null
        }

        if (projection == null) {
            requestShutdown(
                sendDisconnect = false,
                disconnectReason = null,
                finalStatus = ConnectionStatus.ERROR,
                detail = "MediaProjection permission denied or unavailable",
            )
            return
        }

        val thread = HandlerThread("ZeroCastProjection").apply { start() }
        val handler = Handler(thread.looper)
        projectionThread = thread
        projectionHandler = handler
        mediaProjection = projection

        // Mandatory on Android 14+ before createVirtualDisplay()
        projection.registerCallback(projectionCallback, handler)

        // Capture baseline display size and rotation using the phone's real current orientation
        val (initW, initH) = queryNativeDisplaySize()
        initialNativeWidth = initW
        initialNativeHeight = initH
        initialDisplayRotation = queryCurrentDisplayRotation()

        // Monitor orientation/rotation changes even while a fullscreen game is in front
        val dm = getSystemService(DisplayManager::class.java)
        displayManager = dm
        dm?.registerDisplayListener(displayListener, handler)

        val capabilities = detectDeviceCapabilities()
        cachedCapabilities = capabilities
        Log.i(TAG, "Detected capabilities (rot=$initialDisplayRotation): $capabilities")

        val handshake = buildHandshakeRequest()
        val client = TcpMirrorClient(
            host = host,
            port = port,
            fallbackHost = fallbackHost,
            listener = object : TcpMirrorClient.Listener {
                override fun onConnecting() {
                    updateNotification("Connecting to $host:$port")
                    updateState {
                        it.copy(
                            status = ConnectionStatus.CONNECTING,
                            statusDetail = "$host:$port",
                        )
                    }
                }

                override fun onWaitingForApproval() {
                    updateNotification("Waiting for PC approval...")
                    updateState {
                        it.copy(
                            status = ConnectionStatus.WAITING_FOR_APPROVAL,
                            statusDetail = "Accept the connection on $host",
                        )
                    }
                }

                override fun onConnected(
                    sessionId: Long,
                    hostName: String,
                    hostVersion: String,
                    viewOnly: Boolean,
                    hostSupportsAudio: Boolean,
                ) {
                    val hostLabel = hostName.ifBlank { host }
                    Log.i(
                        TAG,
                        "Handshake accepted by $hostLabel ($hostVersion), sessionId=$sessionId, " +
                            "viewOnly=$viewOnly, hostSupportsAudio=$hostSupportsAudio",
                    )
                    triggerConnectedAlertIfEnabled()
                    updateNotification("Connected to $hostLabel • Preparing stream")
                    updateState {
                        it.copy(
                            status = ConnectionStatus.WAITING_FOR_APPROVAL,
                            hostName = hostLabel,
                            statusDetail = "Connected to $hostLabel • Waiting for stream config",
                        )
                    }
                    serviceScope.launch {
                        try {
                            tcpClient?.sendCapabilities(capabilities)
                            if (hostSupportsAudio && shouldShareAudio()) {
                                startInternalAudioCapture(projection)
                            } else if (!hostSupportsAudio && shouldShareAudio()) {
                                Log.i(TAG, "Windows host did not advertise supportsAudio=true; keeping video-only")
                            } else {
                                Log.i(TAG, "Internal audio sharing disabled or RECORD_AUDIO not granted")
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to send DeviceCapabilities / start audio", e)
                        }
                    }
                }

                override fun onRejected(reason: String) {
                    requestShutdown(
                        sendDisconnect = false,
                        disconnectReason = null,
                        finalStatus = ConnectionStatus.ERROR,
                        detail = "Rejected: $reason",
                    )
                }

                override fun onConfigureStream(config: ConfigureStream) {
                    serviceScope.launch {
                        applyStreamConfiguration(config)
                    }
                }

                override fun onRequestKeyFrame() {
                    requestSyncFrame(force = true)
                }

                override fun onRemoteDisconnect(reason: String) {
                    requestShutdown(
                        sendDisconnect = false,
                        disconnectReason = null,
                        finalStatus = ConnectionStatus.DISCONNECTED,
                        detail = reason,
                    )
                }

                override fun onRemoteError(code: String, message: String) {
                    Log.w(TAG, "Host error [$code]: $message")
                    updateState {
                        it.copy(statusDetail = message.ifBlank { code })
                    }
                }

                override fun onDisconnected(reason: String?, isError: Boolean) {
                    if (!stopping.get()) {
                        requestShutdown(
                            sendDisconnect = false,
                            disconnectReason = null,
                            finalStatus = if (isError) ConnectionStatus.ERROR else ConnectionStatus.DISCONNECTED,
                            detail = reason,
                        )
                    }
                }

                override fun onFrameDropped(totalDropped: Long) {
                    // Request a keyframe (throttled) so decoder recovers quickly after a dropped frame
                    requestSyncFrame(force = false)
                }
            },
        )
        tcpClient = client

        sessionJob = serviceScope.launch {
            client.runSession(serviceScope, handshake)
        }
    }

    private fun scheduleOrientationCheck() {
        orientationJob?.cancel()
        orientationJob = serviceScope.launch {
            delay(ORIENTATION_DEBOUNCE_MS)
            if (stopping.get() || activeCodec == null) return@launch

            val (currentNativeW, currentNativeH, rotation) = queryRotatedNativeSize()
            val activeIsLandscape = activeWidth > activeHeight
            val currentIsLandscape = currentNativeW > currentNativeH

            if (activeWidth == 0 || activeHeight == 0 || activeIsLandscape == currentIsLandscape) {
                return@launch
            }

            val config = lastStreamConfig ?: return@launch
            Log.i(
                TAG,
                "Orientation changed (rot=$rotation, native=${currentNativeW}x${currentNativeH}, " +
                    "previous=${activeWidth}x${activeHeight}); reconfiguring encoder",
            )
            applyStreamConfiguration(
                requested = config,
                reasonMessage = "Orientation changed",
                overrideNativeSize = currentNativeW to currentNativeH,
                preferSwapDimensions = true,
            )
        }
    }

    private suspend fun applyStreamConfiguration(
        requested: ConfigureStream,
        reasonMessage: String? = null,
        overrideNativeSize: Pair<Int, Int>? = null,
        preferSwapDimensions: Boolean = false,
    ) {
        encoderMutex.withLock {
            if (stopping.get()) return
            val client = tcpClient ?: return
            val projection = mediaProjection ?: return
            val caps = cachedCapabilities ?: detectDeviceCapabilities()

            lastStreamConfig = requested

            val previousW = activeWidth
            val previousH = activeHeight
            val (currentNativeW, currentNativeH) = overrideNativeSize
                ?: queryRotatedNativeSize().let { (w, h, _) -> w to h }

            // Release previous encoder/surface while keeping VirtualDisplay alive to reuse MediaProjection
            stopEncoderOnlyLocked()

            val orderedCodecs = buildList {
                if (caps.supportedCodecs.contains(requested.codec)) {
                    add(requested.codec)
                }
                caps.supportedCodecs.forEach { if (!contains(it)) add(it) }
                if (isEmpty()) add(VideoCodec.H264)
            }

            var lastError: String? = null
            for (codecType in orderedCodecs) {
                if (stopping.get()) return

                val encoderInfo = selectEncoderInfo(codecType.mimeType)
                val videoCaps = try {
                    encoderInfo?.getCapabilitiesForType(codecType.mimeType)?.videoCapabilities
                } catch (_: Exception) {
                    null
                }

                val (targetW, targetH) = if (
                    preferSwapDimensions &&
                    previousW > 0 &&
                    previousH > 0 &&
                    (videoCaps == null || videoCaps.isSizeSupported(previousH, previousW))
                ) {
                    makeEven(previousH) to makeEven(previousW)
                } else {
                    computeAlignedSize(
                        nativeWidth = currentNativeW,
                        nativeHeight = currentNativeH,
                        resolution = requested.resolution,
                        videoCaps = videoCaps,
                    )
                }
                val targetFps = clampFps(requested.fps, videoCaps)
                val targetBitrateMbps = clampBitrateMbps(
                    requestedMbps = requested.bitrateMbps,
                    maxCapMbps = caps.maxBitrateMbps,
                    videoCaps = videoCaps,
                )

                try {
                    val format = MediaFormat.createVideoFormat(codecType.mimeType, targetW, targetH).apply {
                        setInteger(
                            MediaFormat.KEY_COLOR_FORMAT,
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                        )
                        setInteger(MediaFormat.KEY_BIT_RATE, targetBitrateMbps * 1_000_000)
                        setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SECONDS)
                        setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_FRAME_AFTER_US)
                        setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime
                        setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
                        setInteger(MediaFormat.KEY_LATENCY, 0)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        if (videoCaps == null || encoderInfo == null) {
                            setInteger(
                                MediaFormat.KEY_BITRATE_MODE,
                                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                            )
                        } else {
                            val encCaps = encoderInfo.getCapabilitiesForType(codecType.mimeType).encoderCapabilities
                            // Prefer VBR for sharper frames and cleaner motion on mobile hardware encoders
                            if (encCaps != null && encCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                                setInteger(
                                    MediaFormat.KEY_BITRATE_MODE,
                                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                                )
                            } else if (encCaps != null && encCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                                setInteger(
                                    MediaFormat.KEY_BITRATE_MODE,
                                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                                )
                            }
                        }
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }

                    val codec = if (encoderInfo != null) {
                        MediaCodec.createByCodecName(encoderInfo.name)
                    } else {
                        MediaCodec.createEncoderByType(codecType.mimeType)
                    }

                    try {
                        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    } catch (e: Exception) {
                        Log.w(TAG, "Retrying ${codecType.displayName} configure without optional latency hints", e)
                        val safeFormat = MediaFormat.createVideoFormat(codecType.mimeType, targetW, targetH).apply {
                            setInteger(
                                MediaFormat.KEY_COLOR_FORMAT,
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                            )
                            setInteger(MediaFormat.KEY_BIT_RATE, targetBitrateMbps * 1_000_000)
                            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SECONDS)
                            setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_FRAME_AFTER_US)
                            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        }
                        codec.configure(safeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    }
                    val surface = codec.createInputSurface()
                    val densityDpi = resources.displayMetrics.densityDpi

                    val existingDisplay = virtualDisplay
                    val display = if (existingDisplay != null) {
                        try {
                            existingDisplay.resize(targetW, targetH, densityDpi)
                            existingDisplay.setSurface(surface)
                            existingDisplay
                        } catch (e: Exception) {
                            // Android 14+ forbids calling MediaProjection.createVirtualDisplay() twice on the same token.
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                Log.w(TAG, "VirtualDisplay resize failed on Android 14+; reusing surface without recreating", e)
                                try {
                                    existingDisplay.setSurface(surface)
                                } catch (_: Exception) {
                                }
                                existingDisplay
                            } else {
                                Log.w(TAG, "VirtualDisplay resize failed, recreating", e)
                                try {
                                    existingDisplay.release()
                                } catch (_: Exception) {
                                }
                                virtualDisplay = null
                                projection.createVirtualDisplay(
                                    VIRTUAL_DISPLAY_NAME,
                                    targetW,
                                    targetH,
                                    densityDpi,
                                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                                    surface,
                                    null,
                                    projectionHandler,
                                )
                            }
                        }
                    } else {
                        projection.createVirtualDisplay(
                            VIRTUAL_DISPLAY_NAME,
                            targetW,
                            targetH,
                            densityDpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            surface,
                            null,
                            projectionHandler,
                        )
                    }

                    if (stopping.get()) {
                        try { codec.release() } catch (_: Exception) {}
                        try { surface.release() } catch (_: Exception) {}
                        try { display?.release() } catch (_: Exception) {}
                        virtualDisplay = null
                        return
                    }

                    codec.start()

                    mediaCodec = codec
                    inputSurface = surface
                    virtualDisplay = display
                    activeCodec = codecType
                    activeWidth = targetW
                    activeHeight = targetH
                    activeFps = targetFps
                    activeBitrateMbps = targetBitrateMbps
                    encodedFramesSinceTick.set(0L)
                    client.getAndResetBytesSent()

                    val ackMessage = reasonMessage ?: if (codecType != requested.codec) {
                        "Fell back to ${codecType.displayName}"
                    } else {
                        "Stream configured"
                    }

                    client.sendConfigureStreamAck(
                        ConfigureStreamAck(
                            applied = true,
                            appliedWidth = targetW,
                            appliedHeight = targetH,
                            appliedFps = targetFps,
                            appliedCodec = codecType,
                            appliedBitrateMbps = targetBitrateMbps,
                            message = ackMessage,
                        )
                    )

                    val hostLabel = _uiState.value.hostName
                    updateNotification(
                        if (!hostLabel.isNullOrBlank()) {
                            "Mirroring to $hostLabel • ${targetW}×$targetH"
                        } else {
                            "Mirroring screen • ${targetW}×$targetH"
                        }
                    )
                    updateState {
                        it.copy(
                            status = ConnectionStatus.STREAMING,
                            statusDetail = hostLabel?.let { name -> "Mirroring to $name (view-only)" },
                            width = targetW,
                            height = targetH,
                            fps = if (reasonMessage != null) it.fps else 0.0,
                            bitrateMbps = if (reasonMessage != null) it.bitrateMbps else 0.0,
                            droppedFrames = client.totalDroppedFrames(),
                            codecLabel = codecType.displayName,
                        )
                    }

                    startEncoderDrainLoop(codec, client)
                    startStatsLoop(client)
                    requestSyncFrame(force = true)
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to configure ${codecType.displayName} ${targetW}x${targetH}", e)
                    lastError = e.message ?: "Encoder initialization failed"
                    // Keep VirtualDisplay alive across codec fallback retries (Android 14+ single-capture rule)
                    stopEncoderOnlyLocked()
                }
            }

            client.sendConfigureStreamAck(
                ConfigureStreamAck(
                    applied = false,
                    appliedWidth = 0,
                    appliedHeight = 0,
                    appliedFps = 0,
                    appliedCodec = requested.codec,
                    appliedBitrateMbps = 0,
                    message = lastError ?: "No compatible video encoder available",
                )
            )
            updateState {
                it.copy(
                    status = ConnectionStatus.ERROR,
                    statusDetail = lastError ?: "Failed to start video encoder",
                )
            }
        }
    }

    private fun startEncoderDrainLoop(codec: MediaCodec, client: TcpMirrorClient) {
        encoderJob?.cancel()
        encoderJob = serviceScope.launch(Dispatchers.IO) {
            val previousPriority = try {
                Process.getThreadPriority(Process.myTid())
            } catch (_: Exception) {
                Process.THREAD_PRIORITY_DEFAULT
            }
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Exception) {
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var cachedConfig: ByteArray? = null
            var configSent = false

            try {
                while (isActive && !stopping.get()) {
                    val outputIndex = try {
                        codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
                    } catch (e: IllegalStateException) {
                        if (!stopping.get()) {
                            Log.w(TAG, "Encoder stopped unexpectedly during dequeue", e)
                        }
                        break
                    }

                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            // Keep polling
                        }

                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val extracted = extractAnnexBCsd(codec.outputFormat)
                            if (extracted != null && extracted.isNotEmpty()) {
                                cachedConfig = extracted
                                client.sendVideoConfig(extracted)
                                configSent = true
                            }
                        }

                        outputIndex >= 0 -> {
                            try {
                                val outputBuffer = codec.getOutputBuffer(outputIndex)
                                if (outputBuffer != null && bufferInfo.size > 0) {
                                    outputBuffer.position(bufferInfo.offset)
                                    outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                    val data = ByteArray(bufferInfo.size)
                                    outputBuffer.get(data)

                                    val isCodecConfig =
                                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                    val isKeyFrame =
                                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    val isEos =
                                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                                    if (isCodecConfig) {
                                        val annexBConfig = ensureAnnexBStartCode(data)
                                        cachedConfig = annexBConfig
                                        client.sendVideoConfig(annexBConfig)
                                        configSent = true
                                    } else {
                                        if (!configSent && cachedConfig != null) {
                                            client.sendVideoConfig(cachedConfig)
                                            configSent = true
                                        }
                                        val annexBFrame = ensureAnnexBStartCode(data)
                                        val queued = client.enqueueVideoFrame(
                                            annexBFrame = annexBFrame,
                                            isKeyFrame = isKeyFrame,
                                            isEndOfStream = isEos,
                                        )
                                        if (queued) {
                                            encodedFramesSinceTick.incrementAndGet()
                                        }
                                        if (isEos) break
                                    }
                                }
                            } finally {
                                try {
                                    codec.releaseOutputBuffer(outputIndex, false)
                                } catch (_: IllegalStateException) {
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!stopping.get()) {
                    Log.e(TAG, "Encoder drain loop error", e)
                }
            } finally {
                try {
                    Process.setThreadPriority(previousPriority)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startStatsLoop(client: TcpMirrorClient) {
        statsJob?.cancel()
        statsJob = serviceScope.launch(Dispatchers.IO) {
            var lastTickMs = SystemClock.elapsedRealtime()
            while (isActive && !stopping.get()) {
                delay(STATS_INTERVAL_MS)
                val nowMs = SystemClock.elapsedRealtime()
                val elapsedSec = ((nowMs - lastTickMs).coerceAtLeast(1L)) / 1000.0
                lastTickMs = nowMs

                val frames = encodedFramesSinceTick.getAndSet(0L)
                val bytes = client.getAndResetBytesSent()
                val dropped = client.totalDroppedFrames()

                val fps = (frames / elapsedSec * 10.0).roundToInt() / 10.0
                val bitrateMbps = ((bytes * 8.0) / elapsedSec / 1_000_000.0 * 100.0).roundToInt() / 100.0

                updateState { state ->
                    if (state.status == ConnectionStatus.STREAMING) {
                        state.copy(
                            fps = fps,
                            bitrateMbps = bitrateMbps,
                            droppedFrames = dropped,
                        )
                    } else {
                        state
                    }
                }

                try {
                    client.sendStatsReport(
                        StatsReport(
                            encoderFps = fps,
                            bitrateMbps = bitrateMbps,
                            droppedFrames = dropped,
                            timestampUnixMs = System.currentTimeMillis(),
                        )
                    )
                } catch (_: Exception) {
                    // Connection loop will handle teardown
                }
            }
        }
    }

    private fun requestSyncFrame(force: Boolean) {
        val codec = mediaCodec ?: return
        val now = SystemClock.elapsedRealtime()
        val prev = lastSyncRequestMs.get()
        if (!force && now - prev < SYNC_FRAME_THROTTLE_MS) return
        if (!lastSyncRequestMs.compareAndSet(prev, now)) return

        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Unable to request sync frame", e)
        }
    }

    private fun requestShutdown(
        sendDisconnect: Boolean,
        disconnectReason: String?,
        finalStatus: ConnectionStatus,
        detail: String?,
    ) {
        if (!stopping.compareAndSet(false, true)) return

        serviceScope.launch {
            releaseAllResources(sendDisconnect, disconnectReason)
            updateState {
                MirrorUiState(
                    status = finalStatus,
                    statusDetail = detail,
                )
            }
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            stopSelf()
        }
    }

    private fun startInternalAudioCapture(projection: MediaProjection) {
        val client = tcpClient ?: return
        if (audioCaptureManager != null) return

        val manager = AudioCaptureManager(
            context = this,
            onAudioFrame = { pcm ->
                tcpClient?.enqueueAudioFrame(pcm)
            },
        )
        if (!manager.hasPermission()) return

        var configSent = false
        val started = manager.start(
            mediaProjection = projection,
            onBeforeStreaming = {
                // Strictly enqueue AudioConfig (0x22) before captureThread emits the first AudioFrame (0x23)
                val queued = client.enqueueAudioConfig(manager.audioConfig)
                configSent = queued
                Log.i(TAG, "AudioConfig enqueued before streaming: $queued")
            },
        )
        if (started && configSent) {
            audioCaptureManager = manager
            Log.i(TAG, "Internal audio capture streaming to PC (phone volume untouched)")
        } else {
            manager.stop()
            Log.w(TAG, "Internal audio capture did not start cleanly; stopped")
        }
    }

    private fun shouldShareAudio(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val enabled = prefs.getBoolean(KEY_SHARE_AUDIO, true)
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        return enabled && granted
    }

    private suspend fun releaseAllResources(sendDisconnect: Boolean, reason: String?) {
        orientationJob?.cancel()
        orientationJob = null

        try {
            audioCaptureManager?.stop()
        } catch (_: Exception) {
        }
        audioCaptureManager = null

        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        displayManager = null

        statsJob?.cancel()
        statsJob = null

        val client = tcpClient
        tcpClient = null

        if (client != null) {
            if (sendDisconnect) {
                client.sendDisconnectAndClose(reason ?: "Disconnected")
            } else {
                client.close()
            }
        }

        encoderJob?.cancel()
        encoderJob = null

        encoderMutex.withLock {
            stopEncoderLocked()
        }

        sessionJob?.cancel()
        sessionJob = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        try {
            projectionThread?.quitSafely()
        } catch (_: Exception) {
        }
        projectionThread = null
        projectionHandler = null
        lastStreamConfig = null
        initialNativeWidth = 0
        initialNativeHeight = 0
        initialDisplayRotation = Surface.ROTATION_0
    }

    private fun stopEncoderOnlyLocked() {
        statsJob?.cancel()
        statsJob = null
        encoderJob?.cancel()
        encoderJob = null

        try {
            virtualDisplay?.setSurface(null)
        } catch (_: Exception) {
        }

        try {
            mediaCodec?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaCodec?.release()
        } catch (_: Exception) {
        }
        mediaCodec = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null
    }

    private fun stopEncoderLocked() {
        stopEncoderOnlyLocked()

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        activeCodec = null
        activeWidth = 0
        activeHeight = 0
        activeFps = 0
        activeBitrateMbps = 0
    }

    @SuppressLint("HardwareIds")
    private fun buildHandshakeRequest(): HandshakeRequest {
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() }
            ?: "unknown-${Build.MODEL}"
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val deviceName = if (model.startsWith(manufacturer, ignoreCase = true)) {
            model
        } else {
            "$manufacturer $model".trim()
        }.ifBlank { "Android Device" }

        val appVersion = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }

        return HandshakeRequest(
            deviceId = deviceId,
            deviceName = deviceName,
            manufacturer = manufacturer,
            model = model,
            androidVersion = Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString(),
            appVersion = appVersion,
            transportMode = MarcMirrorProtocol.TRANSPORT_MODE_USB_TCP,
            supportsAudio = shouldShareAudio(),
        )
    }

    private fun detectDeviceCapabilities(): DeviceCapabilities {
        val (nativeW, nativeH) = queryNativeDisplaySize()

        val supportedCodecs = mutableListOf<VideoCodec>()
        var primaryCaps: MediaCodecInfo.VideoCapabilities? = null

        for (codec in listOf(VideoCodec.H264, VideoCodec.H265)) {
            val info = selectEncoderInfo(codec.mimeType) ?: continue
            val videoCaps = try {
                info.getCapabilitiesForType(codec.mimeType).videoCapabilities
            } catch (_: Exception) {
                null
            }
            if (videoCaps != null) {
                supportedCodecs.add(codec)
                if (primaryCaps == null) primaryCaps = videoCaps
            }
        }

        if (supportedCodecs.isEmpty()) {
            supportedCodecs.add(VideoCodec.H264)
        }

        val supportedResolutions = mutableListOf<StreamResolution>()
        val shortSide = min(nativeW, nativeH)

        StreamResolution.entries.forEach { res ->
            val limit = res.shortSideLimit
            if (limit != null && limit > shortSide) return@forEach

            val (w, h) = computeAlignedSize(nativeW, nativeH, res, primaryCaps)
            val isSupported = primaryCaps == null ||
                primaryCaps.isSizeSupported(w, h) ||
                primaryCaps.isSizeSupported(h, w)
            if (isSupported) {
                supportedResolutions.add(res)
            }
        }
        if (supportedResolutions.isEmpty()) {
            supportedResolutions.add(StreamResolution.NATIVE)
        }

        val supportedFrameRates = mutableListOf<Int>()
        val checkRes = if (supportedResolutions.contains(StreamResolution.P1080)) {
            StreamResolution.P1080
        } else {
            supportedResolutions.first()
        }
        val (checkW, checkH) = computeAlignedSize(nativeW, nativeH, checkRes, primaryCaps)
        if (primaryCaps == null || supportsRate(primaryCaps, checkW, checkH, 30.0)) {
            supportedFrameRates.add(30)
        }
        if (primaryCaps != null && supportsRate(primaryCaps, checkW, checkH, 60.0)) {
            supportedFrameRates.add(60)
        }
        if (supportedFrameRates.isEmpty()) {
            supportedFrameRates.add(30)
        }

        val rawMaxMbps = primaryCaps?.bitrateRange?.upper?.div(1_000_000) ?: DEFAULT_MAX_BITRATE_MBPS
        val maxBitrateMbps = rawMaxMbps.coerceIn(4, HARD_MAX_BITRATE_MBPS)

        return DeviceCapabilities(
            nativeWidth = nativeW,
            nativeHeight = nativeH,
            supportedCodecs = supportedCodecs,
            supportedFrameRates = supportedFrameRates,
            supportedResolutions = supportedResolutions,
            maxBitrateMbps = maxBitrateMbps,
        )
    }

    private fun supportsRate(
        caps: MediaCodecInfo.VideoCapabilities,
        width: Int,
        height: Int,
        fps: Double,
    ): Boolean = try {
        caps.areSizeAndRateSupported(width, height, fps) ||
            caps.areSizeAndRateSupported(height, width, fps)
    } catch (_: Exception) {
        false
    }

    private fun queryCurrentDisplayRotation(): Int {
        val dm = getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        return display?.rotation ?: Surface.ROTATION_0
    }

    private fun queryRotatedNativeSize(): Triple<Int, Int, Int> {
        val rotation = queryCurrentDisplayRotation()
        val (rawW, rawH) = queryNativeDisplaySize()
        val baseW = initialNativeWidth
        val baseH = initialNativeHeight
        val baseRot = initialDisplayRotation

        val (w, h) = if (baseW > 0 && baseH > 0) {
            val sameParity = (rotation % 2) == (baseRot % 2)
            val expectedW = if (sameParity) baseW else baseH
            val expectedH = if (sameParity) baseH else baseW
            // Prefer exact OS-reported dimensions if their orientation agrees with display.rotation;
            // fall back to swapping the baseline size on OEM ROMs where Service WindowMetrics lags.
            if ((rawW >= rawH) == (expectedW >= expectedH)) {
                rawW to rawH
            } else {
                expectedW to expectedH
            }
        } else {
            rawW to rawH
        }
        return Triple(makeEven(w.coerceAtLeast(2)), makeEven(h.coerceAtLeast(2)), rotation)
    }

    private fun queryNativeDisplaySize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val (rawW, rawH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val size = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(size)
            size.x to size.y
        }
        return makeEven(rawW.coerceAtLeast(2)) to makeEven(rawH.coerceAtLeast(2))
    }

    private fun selectEncoderInfo(mimeType: String): MediaCodecInfo? {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
            }
        if (infos.isEmpty()) return null

        // Prefer real hardware encoders over software encoders
        return infos.firstOrNull { info ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                !info.name.startsWith("OMX.google.", ignoreCase = true) &&
                    !info.name.startsWith("c2.android.", ignoreCase = true)
            }
        } ?: infos.first()
    }

    private fun computeAlignedSize(
        nativeWidth: Int,
        nativeHeight: Int,
        resolution: StreamResolution,
        videoCaps: MediaCodecInfo.VideoCapabilities?,
    ): Pair<Int, Int> {
        val limit = resolution.shortSideLimit
        val shortSide = min(nativeWidth, nativeHeight).toDouble()
        val scale = if (limit != null && shortSide > limit) {
            limit / shortSide
        } else {
            1.0
        }

        val wAlign = (videoCaps?.widthAlignment ?: 2).coerceAtLeast(2)
        val hAlign = (videoCaps?.heightAlignment ?: 2).coerceAtLeast(2)

        var w = alignDown((nativeWidth * scale).roundToInt(), wAlign)
        var h = alignDown((nativeHeight * scale).roundToInt(), hAlign)

        if (videoCaps != null) {
            val maxW = videoCaps.supportedWidths.upper
            val maxH = videoCaps.supportedHeights.upper
            if (w > maxW || h > maxH) {
                val capScale = min(maxW.toDouble() / w, maxH.toDouble() / h)
                w = alignDown((w * capScale).roundToInt(), wAlign)
                h = alignDown((h * capScale).roundToInt(), hAlign)
            }
            w = w.coerceIn(videoCaps.supportedWidths.lower.coerceAtLeast(wAlign), maxW)
            h = h.coerceIn(videoCaps.supportedHeights.lower.coerceAtLeast(hAlign), maxH)
        }

        return makeEven(w.coerceAtLeast(2)) to makeEven(h.coerceAtLeast(2))
    }

    private fun clampFps(requested: Int, videoCaps: MediaCodecInfo.VideoCapabilities?): Int {
        val range = videoCaps?.supportedFrameRates
        return if (range != null) {
            requested.coerceIn(range.lower.coerceAtLeast(1), range.upper.coerceAtMost(120))
        } else {
            requested.coerceIn(15, 60)
        }
    }

    private fun clampBitrateMbps(
        requestedMbps: Int,
        maxCapMbps: Int,
        videoCaps: MediaCodecInfo.VideoCapabilities?,
    ): Int {
        val upperMbps = (videoCaps?.bitrateRange?.upper?.div(1_000_000) ?: maxCapMbps)
            .coerceIn(1, maxCapMbps)
        return requestedMbps.coerceIn(1, upperMbps)
    }

    private fun extractAnnexBCsd(format: MediaFormat): ByteArray? {
        val out = ByteArrayOutputStream()
        for (key in listOf("csd-0", "csd-1", "csd-2")) {
            val buffer = format.getByteBuffer(key) ?: continue
            val dup = buffer.duplicate()
            if (dup.remaining() <= 0) continue
            val chunk = ByteArray(dup.remaining())
            dup.get(chunk)
            val annexB = ensureAnnexBStartCode(chunk)
            out.write(annexB)
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    private fun ensureAnnexBStartCode(data: ByteArray): ByteArray {
        if (hasAnnexBStartCode(data)) return data
        val prefixed = ByteArray(START_CODE_4.size + data.size)
        System.arraycopy(START_CODE_4, 0, prefixed, 0, START_CODE_4.size)
        System.arraycopy(data, 0, prefixed, START_CODE_4.size, data.size)
        return prefixed
    }

    private fun hasAnnexBStartCode(data: ByteArray): Boolean {
        if (data.size >= 4 &&
            data[0] == 0.toByte() &&
            data[1] == 0.toByte() &&
            data[2] == 0.toByte() &&
            data[3] == 1.toByte()
        ) {
            return true
        }
        if (data.size >= 3 &&
            data[0] == 0.toByte() &&
            data[1] == 0.toByte() &&
            data[2] == 1.toByte()
        ) {
            return true
        }
        return false
    }

    private fun alignDown(value: Int, alignment: Int): Int {
        val aligned = (value / alignment) * alignment
        return aligned.coerceAtLeast(alignment)
    }

    private fun makeEven(value: Int): Int = (value and 1.inv()).coerceAtLeast(2)

    private fun extractResultData(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_zerocast_logo)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(0, getString(R.string.action_stop), stopPendingIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun promoteToForeground(statusText: String): Boolean {
        return try {
            val notification = buildNotification(statusText)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to promote service to foreground", e)
            false
        }
    }

    private fun triggerConnectedAlertIfEnabled() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_CONNECTED_ALERT, true)) return

        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(70L, VibrationEffect.DEFAULT_AMPLITUDE),
                )
            }
        } catch (_: Exception) {
        }

        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(applicationContext, uri)?.play()
        } catch (_: Exception) {
        }
    }

    private fun updateNotification(statusText: String) {
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, buildNotification(statusText))
        } catch (_: Exception) {
        }
    }

    private fun updateState(transform: (MirrorUiState) -> MirrorUiState) {
        _uiState.update(transform)
    }

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val NOTIFICATION_CHANNEL_ID = "zerocast_capture"
        private const val NOTIFICATION_ID = 4580
        private const val VIRTUAL_DISPLAY_NAME = "ZeroCastDisplay"

        private const val I_FRAME_INTERVAL_SECONDS = 1
        private const val REPEAT_FRAME_AFTER_US = 100_000
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val STATS_INTERVAL_MS = 1_000L
        private const val SYNC_FRAME_THROTTLE_MS = 250L
        private const val ORIENTATION_DEBOUNCE_MS = 120L
        private const val DEFAULT_MAX_BITRATE_MBPS = 30
        private const val HARD_MAX_BITRATE_MBPS = 50

        private val START_CODE_4 = byteArrayOf(0x00, 0x00, 0x00, 0x01)

        const val ACTION_START = "com.marcmirror.android.action.START"
        const val ACTION_STOP = "com.marcmirror.android.action.STOP"

        const val PREFS_NAME = "marcmirror_prefs"
        const val KEY_AUTO_START_USB = "auto_start_usb"
        const val KEY_KEEP_SCREEN_AWAKE = "keep_screen_awake"
        const val KEY_CONNECTED_ALERT = "connected_alert"
        const val KEY_SHARE_AUDIO = "share_audio"

        const val EXTRA_HOST = "extra_host"
        const val EXTRA_FALLBACK_HOST = "extra_fallback_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private val _uiState = MutableStateFlow(MirrorUiState())
        val uiState: StateFlow<MirrorUiState> = _uiState.asStateFlow()

        fun start(
            context: Context,
            host: String,
            port: Int,
            resultCode: Int,
            resultData: Intent,
            fallbackHost: String? = null,
        ) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_HOST, host)
                if (!fallbackHost.isNullOrBlank()) {
                    putExtra(EXTRA_FALLBACK_HOST, fallbackHost.trim())
                }
                putExtra(EXTRA_PORT, port)
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
