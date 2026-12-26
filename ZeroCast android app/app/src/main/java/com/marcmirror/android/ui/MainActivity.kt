package com.marcmirror.android.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.marcmirror.android.R
import com.marcmirror.android.capture.ConnectionStatus
import com.marcmirror.android.capture.MirrorUiState
import com.marcmirror.android.capture.ScreenCaptureService
import com.marcmirror.android.network.ConnectRequestEvent
import com.marcmirror.android.network.DiscoveredHost
import com.marcmirror.android.network.LanDiscoveryManager
import com.marcmirror.android.protocol.MarcMirrorProtocol
import com.marcmirror.android.ui.theme.GlassCtaText
import com.marcmirror.android.ui.theme.GlassFillHigh
import com.marcmirror.android.ui.theme.GlassFillLow
import com.marcmirror.android.ui.theme.GlassFillMid
import com.marcmirror.android.ui.theme.GlassInnerFill
import com.marcmirror.android.ui.theme.GlassRimBottom
import com.marcmirror.android.ui.theme.GlassRimFocused
import com.marcmirror.android.ui.theme.GlassRimMid
import com.marcmirror.android.ui.theme.GlassRimTop
import com.marcmirror.android.ui.theme.GlassStopText
import com.marcmirror.android.ui.theme.GlassTextDisabled
import com.marcmirror.android.ui.theme.GlassTextPrimary
import com.marcmirror.android.ui.theme.GlassTextSecondary
import com.marcmirror.android.ui.theme.GlassTextTertiary
import com.marcmirror.android.ui.theme.LiquidGlassBackdrop
import com.marcmirror.android.ui.theme.LiquidGlassButton
import com.marcmirror.android.ui.theme.LiquidGlassCard
import com.marcmirror.android.ui.theme.LiquidGlassPill
import com.marcmirror.android.ui.theme.LiquidGlassToggle
import com.marcmirror.android.ui.theme.MarcMirrorAndroidTheme
import com.marcmirror.android.ui.theme.StatusErrorDot
import com.marcmirror.android.ui.theme.StatusIdleDot
import com.marcmirror.android.ui.theme.StatusPendingDot
import com.marcmirror.android.ui.theme.StatusStreamingDot
import com.marcmirror.android.ui.theme.liquidPressScale
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var hostInput by mutableStateOf("")
    private var portInput by mutableStateOf(MarcMirrorProtocol.DEFAULT_PORT.toString())
    private var inputError by mutableStateOf<String?>(null)
    private var manualExpanded by mutableStateOf(false)
    private var showSettings by mutableStateOf(false)
    private var selectedTransport by mutableStateOf(LanDiscoveryManager.TRANSPORT_USB)
    private var autoStartUsb by mutableStateOf(true)
    private var keepScreenAwake by mutableStateOf(true)
    private var connectedAlert by mutableStateOf(true)
    private var shareAudio by mutableStateOf(true)

    private var autoStartedForCurrentTether = false
    private var pendingHost: String? = null
    private var pendingFallbackHost: String? = null
    private var pendingPort: Int? = null

    private val prefs by lazy {
        getSharedPreferences(ScreenCaptureService.PREFS_NAME, MODE_PRIVATE)
    }

    private val discoveryManager by lazy {
        LanDiscoveryManager(
            context = this,
            isMirroringActive = { ScreenCaptureService.uiState.value.isActive },
        )
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        requestAudioOrProjectionPermission()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Proceed to screen capture even if audio permission is denied
        launchScreenCapturePrompt()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val host = pendingHost
        val fallbackHost = pendingFallbackHost
        val port = pendingPort
        pendingHost = null
        pendingFallbackHost = null
        pendingPort = null

        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && host != null && port != null) {
            ScreenCaptureService.start(
                context = this,
                host = host,
                port = port,
                resultCode = result.resultCode,
                resultData = data,
                fallbackHost = fallbackHost,
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )

        hostInput = prefs.getString(KEY_HOST_IP, "").orEmpty()
        portInput = prefs.getInt(KEY_PORT, MarcMirrorProtocol.DEFAULT_PORT).toString()
        selectedTransport = prefs.getString(KEY_TRANSPORT_MODE, LanDiscoveryManager.TRANSPORT_USB)
            .takeIf { it == LanDiscoveryManager.TRANSPORT_USB || it == LanDiscoveryManager.TRANSPORT_WIFI }
            ?: LanDiscoveryManager.TRANSPORT_USB
        autoStartUsb = prefs.getBoolean(ScreenCaptureService.KEY_AUTO_START_USB, true)
        keepScreenAwake = prefs.getBoolean(ScreenCaptureService.KEY_KEEP_SCREEN_AWAKE, true)
        connectedAlert = prefs.getBoolean(ScreenCaptureService.KEY_CONNECTED_ALERT, true)
        shareAudio = prefs.getBoolean(ScreenCaptureService.KEY_SHARE_AUDIO, true)
        applyKeepScreenAwake(keepScreenAwake)

        setContent {
            MarcMirrorAndroidTheme {
                val mirrorState by ScreenCaptureService.uiState.collectAsState()
                val discoveredHosts by discoveryManager.discoveredHosts.collectAsState()
                val currentWifiName by discoveryManager.currentWifiName.collectAsState()
                val wifiConnected by discoveryManager.wifiConnected.collectAsState()
                val usbTetheringActive by discoveryManager.usbTetheringActive.collectAsState()
                val pendingRequest by discoveryManager.pendingConnectRequest.collectAsState()

                val appVersion = try {
                    packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
                } catch (_: Exception) {
                    "1.0"
                }

                // Auto-start once per USB tethering session when a USB host beacon is discovered
                LaunchedEffect(usbTetheringActive, discoveredHosts, autoStartUsb, mirrorState.isActive) {
                    if (!usbTetheringActive) {
                        autoStartedForCurrentTether = false
                        return@LaunchedEffect
                    }
                    if (autoStartUsb && !autoStartedForCurrentTether && !mirrorState.isActive) {
                        val usbHost = discoveredHosts.firstOrNull {
                            it.transport == LanDiscoveryManager.TRANSPORT_USB
                        } ?: return@LaunchedEffect
                        autoStartedForCurrentTether = true
                        initiateConnection(
                            host = usbHost.hostIp,
                            port = usbHost.tcpPort,
                            fallbackHost = null,
                        )
                    }
                }

                BackHandler(enabled = showSettings) {
                    showSettings = false
                }

                AnimatedContent(
                    targetState = showSettings,
                    transitionSpec = {
                        if (targetState) {
                            (slideInHorizontally(tween(240)) { it / 4 } + fadeIn(tween(200))) togetherWith
                                (slideOutHorizontally(tween(200)) { -it / 6 } + fadeOut(tween(140)))
                        } else {
                            (slideInHorizontally(tween(240)) { -it / 6 } + fadeIn(tween(200))) togetherWith
                                (slideOutHorizontally(tween(200)) { it / 4 } + fadeOut(tween(140)))
                        }
                    },
                    label = "screenTransition",
                ) { inSettings ->
                    if (inSettings) {
                        ZeroCastSettingsScreen(
                            appVersion = appVersion,
                            autoStartUsb = autoStartUsb,
                            keepScreenAwake = keepScreenAwake,
                            connectedAlert = connectedAlert,
                            shareAudio = shareAudio,
                            onBackClick = { showSettings = false },
                            onAutoStartUsbChanged = { enabled ->
                                autoStartUsb = enabled
                                prefs.edit { putBoolean(ScreenCaptureService.KEY_AUTO_START_USB, enabled) }
                            },
                            onKeepScreenAwakeChanged = { enabled ->
                                keepScreenAwake = enabled
                                prefs.edit { putBoolean(ScreenCaptureService.KEY_KEEP_SCREEN_AWAKE, enabled) }
                                applyKeepScreenAwake(enabled)
                            },
                            onConnectedAlertChanged = { enabled ->
                                connectedAlert = enabled
                                prefs.edit { putBoolean(ScreenCaptureService.KEY_CONNECTED_ALERT, enabled) }
                            },
                            onShareAudioChanged = { enabled ->
                                shareAudio = enabled
                                prefs.edit { putBoolean(ScreenCaptureService.KEY_SHARE_AUDIO, enabled) }
                            },
                        )
                    } else {
                        ZeroCastScreen(
                            appVersion = appVersion,
                            hostIp = hostInput,
                            port = portInput,
                            inputError = inputError,
                            manualExpanded = manualExpanded,
                            selectedTransport = selectedTransport,
                            mirrorState = mirrorState,
                            discoveredHosts = discoveredHosts,
                            currentWifiName = currentWifiName,
                            wifiConnected = wifiConnected,
                            usbTetheringActive = usbTetheringActive,
                            onSettingsClick = { showSettings = true },
                            onTransportSelected = { mode ->
                                selectedTransport = mode
                                inputError = null
                                prefs.edit { putString(KEY_TRANSPORT_MODE, mode) }
                            },
                            onOpenTetheringSettings = ::openTetheringSettings,
                            onToggleManual = {
                                manualExpanded = !manualExpanded
                                inputError = null
                            },
                            onHostIpChanged = { value ->
                                hostInput = value
                                inputError = null
                                prefs.edit { putString(KEY_HOST_IP, value.trim()) }
                            },
                            onPortChanged = { value ->
                                val digitsOnly = value.filter { it.isDigit() }.take(5)
                                portInput = digitsOnly
                                inputError = null
                                digitsOnly.toIntOrNull()?.takeIf { it in 1..65535 }?.let { validPort ->
                                    prefs.edit { putInt(KEY_PORT, validPort) }
                                }
                            },
                            onHostSelected = { host ->
                                initiateConnection(
                                    host = host.hostIp,
                                    port = host.tcpPort,
                                    fallbackHost = null,
                                )
                            },
                            onStartClick = {
                                onSmartStartRequested(
                                    selectedTransport = selectedTransport,
                                    discoveredHosts = discoveredHosts,
                                    usbTetheringActive = usbTetheringActive,
                                )
                            },
                            onManualConnectClick = ::onManualStartRequested,
                            onStopClick = {
                                ScreenCaptureService.stop(this@MainActivity)
                            },
                        )
                    }
                }

                val request = pendingRequest
                if (request != null && !mirrorState.isActive) {
                    ConnectRequestDialog(
                        request = request,
                        onAccept = {
                            val accepted = discoveryManager.consumeConnectRequest() ?: return@ConnectRequestDialog
                            initiateConnection(
                                host = accepted.hostIp,
                                port = accepted.tcpPort,
                                fallbackHost = null,
                            )
                        },
                        onDecline = {
                            discoveryManager.declineConnectRequest(request)
                        },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        discoveryManager.start()
    }

    override fun onResume() {
        super.onResume()
        discoveryManager.refreshNetworkState()
    }

    override fun onStop() {
        discoveryManager.stop()
        super.onStop()
    }

    private fun onSmartStartRequested(
        selectedTransport: String,
        discoveredHosts: List<DiscoveredHost>,
        usbTetheringActive: Boolean,
    ) {
        val matchingHost = discoveredHosts.firstOrNull { it.transport == selectedTransport }
        if (matchingHost != null) {
            initiateConnection(
                host = matchingHost.hostIp,
                port = matchingHost.tcpPort,
                fallbackHost = null,
            )
            return
        }

        if (selectedTransport == LanDiscoveryManager.TRANSPORT_USB && !usbTetheringActive) {
            openTetheringSettings()
            return
        }

        val savedHost = hostInput.trim()
        val savedPort = portInput.trim().toIntOrNull()
        if (savedHost.isNotEmpty() && savedPort != null && savedPort in 1..65535) {
            initiateConnection(host = savedHost, port = savedPort, fallbackHost = null)
            return
        }

        manualExpanded = true
        inputError = if (selectedTransport == LanDiscoveryManager.TRANSPORT_USB) {
            "No PC found on USB tethering yet — open ZeroCast on Windows or enter an IP below"
        } else {
            "No PC found on Wi-Fi yet — open ZeroCast on Windows or enter an IP below"
        }
    }

    private fun openTetheringSettings() {
        val tetherIntent = Intent(ACTION_TETHER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(tetherIntent)
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            } catch (_: Exception) {
                inputError = "Open phone Settings → USB tethering manually"
            }
        }
    }

    private fun onManualStartRequested() {
        val host = hostInput.trim()
        if (host.isEmpty()) {
            inputError = "Enter the host PC IP address"
            return
        }

        val port = portInput.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            inputError = "Enter a valid TCP port (1–65535)"
            return
        }

        prefs.edit {
            putString(KEY_HOST_IP, host)
            putInt(KEY_PORT, port)
        }

        initiateConnection(host = host, port = port, fallbackHost = null)
    }

    private fun initiateConnection(
        host: String,
        port: Int,
        fallbackHost: String?,
    ) {
        inputError = null
        pendingHost = host
        pendingFallbackHost = fallbackHost
        pendingPort = port

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        requestAudioOrProjectionPermission()
    }

    private fun requestAudioOrProjectionPermission() {
        if (shareAudio) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
        }
        launchScreenCapturePrompt()
    }

    private fun applyKeepScreenAwake(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun launchScreenCapturePrompt() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    companion object {
        private const val KEY_HOST_IP = "host_ip"
        private const val KEY_PORT = "tcp_port"
        private const val KEY_TRANSPORT_MODE = "selected_transport_mode"
        private const val ACTION_TETHER_SETTINGS = "android.settings.TETHER_SETTINGS"
    }
}

@Composable
private fun ZeroCastScreen(
    appVersion: String,
    hostIp: String,
    port: String,
    inputError: String?,
    manualExpanded: Boolean,
    selectedTransport: String,
    mirrorState: MirrorUiState,
    discoveredHosts: List<DiscoveredHost>,
    currentWifiName: String,
    wifiConnected: Boolean,
    usbTetheringActive: Boolean,
    onSettingsClick: () -> Unit,
    onTransportSelected: (String) -> Unit,
    onOpenTetheringSettings: () -> Unit,
    onToggleManual: () -> Unit,
    onHostIpChanged: (String) -> Unit,
    onPortChanged: (String) -> Unit,
    onHostSelected: (DiscoveredHost) -> Unit,
    onStartClick: () -> Unit,
    onManualConnectClick: () -> Unit,
    onStopClick: () -> Unit,
) {
    val isActive = mirrorState.isActive
    val scrollState = rememberScrollState()

    LiquidGlassBackdrop {
        Scaffold(
            containerColor = Color.Transparent,
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .imePadding()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        LiquidGlassPill(
                            modifier = Modifier.size(44.dp),
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.ic_zerocast_logo),
                                contentDescription = "ZeroCast logo",
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                text = "ZeroCast",
                                style = MaterialTheme.typography.headlineMedium,
                                color = GlassTextPrimary,
                            )
                            Text(
                                text = "Windows Companion",
                                style = MaterialTheme.typography.bodySmall,
                                color = GlassTextSecondary,
                            )
                        }
                    }

                    LiquidGlassPill(
                        modifier = Modifier
                            .size(42.dp)
                            .liquidPressScale(onClick = onSettingsClick),
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_settings),
                            contentDescription = "Settings",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(2.dp))

                // Glass Status Card
                StatusCard(mirrorState = mirrorState)

                // Mode Switcher: Wired (USB) vs Wireless (Wi-Fi)
                TransportModeSwitcher(
                    selectedTransport = selectedTransport,
                    enabled = !isActive,
                    onSelected = onTransportSelected,
                )

                // Zero-IP Nearby PCs Card (strictly filtered by selected mode)
                NearbyHostsCard(
                    selectedTransport = selectedTransport,
                    hosts = discoveredHosts.filter { it.transport == selectedTransport },
                    currentWifiName = currentWifiName,
                    wifiConnected = wifiConnected,
                    usbTetheringActive = usbTetheringActive,
                    enabled = !isActive,
                    onHostSelected = onHostSelected,
                    onOpenTetheringSettings = onOpenTetheringSettings,
                )

                // Live Stream Counters (animated reveal when streaming)
                AnimatedVisibility(
                    visible = mirrorState.status == ConnectionStatus.STREAMING,
                    enter = fadeIn(tween(260)) + expandVertically(
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioLowBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                    ),
                    exit = fadeOut(tween(180)) + shrinkVertically(tween(220)),
                ) {
                    LiveCountersCard(mirrorState = mirrorState)
                }

                // Collapsible Advanced / Manual IP fallback
                ManualConnectionCard(
                    expanded = manualExpanded,
                    enabled = !isActive,
                    hostIp = hostIp,
                    port = port,
                    inputError = inputError,
                    onToggleExpanded = onToggleManual,
                    onHostIpChanged = onHostIpChanged,
                    onPortChanged = onPortChanged,
                    onConnectClick = onManualConnectClick,
                )

                // About ZeroCast hero card
                AboutZeroCastCard(appVersion = appVersion)

                Spacer(modifier = Modifier.weight(1f))

                // Primary Liquid Glass Capsule CTA
                LiquidGlassButton(
                    onClick = if (isActive) onStopClick else onStartClick,
                    destructive = isActive,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                ) {
                    AnimatedContent(
                        targetState = isActive,
                        transitionSpec = {
                            fadeIn(tween(180)) togetherWith fadeOut(tween(140))
                        },
                        label = "ctaLabelTransition",
                    ) { active ->
                        Text(
                            text = if (active) "Stop Mirroring" else "Start Mirroring",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = (-0.1).sp,
                            ),
                            color = if (active) GlassStopText else GlassCtaText,
                        )
                    }
                }

                Text(
                    text = "View-only local stream • No remote control",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                    color = GlassTextTertiary,
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusCard(mirrorState: MirrorUiState) {
    val targetDotColor = when (mirrorState.status) {
        ConnectionStatus.DISCONNECTED -> StatusIdleDot
        ConnectionStatus.CONNECTING,
        ConnectionStatus.WAITING_FOR_APPROVAL,
        -> StatusPendingDot
        ConnectionStatus.STREAMING -> StatusStreamingDot
        ConnectionStatus.ERROR -> StatusErrorDot
    }
    val dotColor by animateColorAsState(
        targetValue = targetDotColor,
        animationSpec = tween(durationMillis = 320),
        label = "statusDotColor",
    )

    val pulseActive = mirrorState.status == ConnectionStatus.CONNECTING ||
        mirrorState.status == ConnectionStatus.WAITING_FOR_APPROVAL ||
        mirrorState.status == ConnectionStatus.STREAMING

    val pulseTransition = rememberInfiniteTransition(label = "statusPulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (pulseActive) 2.2f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseScale",
    )
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = if (pulseActive) 0.45f else 0f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseAlpha",
    )

    LiquidGlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = 0.78f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "STATUS",
                style = MaterialTheme.typography.labelSmall,
                color = GlassTextTertiary,
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.size(18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (pulseActive) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .graphicsLayer {
                                    scaleX = pulseScale
                                    scaleY = pulseScale
                                    alpha = pulseAlpha
                                }
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                }

                Spacer(modifier = Modifier.width(10.dp))

                AnimatedContent(
                    targetState = mirrorState.status.label,
                    transitionSpec = {
                        fadeIn(tween(200)) togetherWith fadeOut(tween(150))
                    },
                    label = "statusLabel",
                ) { label ->
                    Text(
                        text = label,
                        style = MaterialTheme.typography.headlineSmall,
                        color = GlassTextPrimary,
                    )
                }
            }

            mirrorState.statusDetail?.takeIf { it.isNotBlank() }?.let { detail ->
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (mirrorState.status == ConnectionStatus.ERROR) {
                        StatusErrorDot
                    } else {
                        GlassTextSecondary
                    },
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun TransportModeSwitcher(
    selectedTransport: String,
    enabled: Boolean,
    onSelected: (String) -> Unit,
) {
    LiquidGlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 18.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ModeSegment(
                label = "Wired (USB)",
                selected = selectedTransport == LanDiscoveryManager.TRANSPORT_USB,
                enabled = enabled,
                onClick = { onSelected(LanDiscoveryManager.TRANSPORT_USB) },
                modifier = Modifier.weight(1f),
            )
            ModeSegment(
                label = "Wireless (Wi-Fi)",
                selected = selectedTransport == LanDiscoveryManager.TRANSPORT_WIFI,
                enabled = enabled,
                onClick = { onSelected(LanDiscoveryManager.TRANSPORT_WIFI) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ModeSegment(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(13.dp)
    val bgBrush = if (selected) {
        Brush.verticalGradient(
            colors = listOf(Color.White.copy(alpha = 0.18f), Color.White.copy(alpha = 0.09f)),
        )
    } else {
        Brush.verticalGradient(colors = listOf(Color.Transparent, Color.Transparent))
    }
    val borderBrush = if (selected) {
        Brush.linearGradient(listOf(GlassRimTop.copy(alpha = 0.65f), GlassRimBottom))
    } else {
        Brush.linearGradient(listOf(Color.Transparent, Color.Transparent))
    }

    Box(
        modifier = modifier
            .height(40.dp)
            .liquidPressScale(enabled = enabled, onClick = onClick)
            .clip(shape)
            .background(bgBrush, shape)
            .border(0.8.dp, borderBrush, shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = when {
                !enabled -> GlassTextDisabled
                selected -> GlassTextPrimary
                else -> GlassTextSecondary
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun NearbyHostsCard(
    selectedTransport: String,
    hosts: List<DiscoveredHost>,
    currentWifiName: String,
    wifiConnected: Boolean,
    usbTetheringActive: Boolean,
    enabled: Boolean,
    onHostSelected: (DiscoveredHost) -> Unit,
    onOpenTetheringSettings: () -> Unit,
) {
    val isUsbMode = selectedTransport == LanDiscoveryManager.TRANSPORT_USB

    LiquidGlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = 0.78f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isUsbMode) "WIRED PCS" else "NEARBY PCS",
                    style = MaterialTheme.typography.labelSmall,
                    color = GlassTextTertiary,
                    modifier = Modifier.padding(start = 2.dp),
                )

                // Hide Wi-Fi SSID chip completely in Wired (USB) mode
                if (!isUsbMode) {
                    LiquidGlassPill {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (wifiConnected) StatusStreamingDot else StatusIdleDot),
                            )
                            Text(
                                text = currentWifiName,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    letterSpacing = 0.3.sp,
                                ),
                                color = GlassTextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (isUsbMode && !usbTetheringActive) {
                UsbTetheringPrompt(
                    enabled = enabled,
                    onOpenTetheringSettings = onOpenTetheringSettings,
                )
            } else if (hosts.isEmpty()) {
                ScanningPlaceholder(
                    title = if (isUsbMode) "Listening on USB tethering…" else "Listening for PCs on Wi-Fi…",
                    subtitle = if (isUsbMode) {
                        "Open ZeroCast on your Windows PC to connect over USB."
                    } else {
                        "Open ZeroCast on Windows over the same Wi-Fi network."
                    },
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    hosts.forEach { host ->
                        val isUsb = host.transport == LanDiscoveryManager.TRANSPORT_USB
                        HostGlassTile(
                            title = host.name,
                            subtitle = buildString {
                                if (isUsb) {
                                    append("USB Tethering")
                                } else {
                                    append(host.wifiName.ifBlank { "Same Wi-Fi" })
                                }
                                append(" · Port ${host.tcpPort}")
                            },
                            badge = if (isUsb) "USB" else "WI-FI",
                            enabled = enabled,
                            onClick = { onHostSelected(host) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UsbTetheringPrompt(
    enabled: Boolean,
    onOpenTetheringSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(GlassInnerFill)
            .border(0.8.dp, GlassRimBottom, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Turn on USB Tethering in Settings to connect without USB debugging",
            style = MaterialTheme.typography.bodyMedium,
            color = GlassTextPrimary,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .liquidPressScale(enabled = enabled, onClick = onOpenTetheringSettings)
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(listOf(GlassFillHigh, GlassFillMid)),
                    CircleShape,
                )
                .border(
                    0.9.dp,
                    Brush.linearGradient(listOf(GlassRimTop.copy(alpha = 0.6f), GlassRimBottom)),
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Open Tethering Settings",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (enabled) GlassTextPrimary else GlassTextDisabled,
            )
        }
    }
}

@Composable
private fun ScanningPlaceholder(
    title: String,
    subtitle: String,
) {
    val scanTransition = rememberInfiniteTransition(label = "radarScan")
    val alpha by scanTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "scanDotAlpha",
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(GlassInnerFill)
            .border(0.8.dp, GlassRimBottom, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .graphicsLayer { this.alpha = alpha }
                        .clip(CircleShape)
                        .background(GlassTextSecondary),
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = GlassTextPrimary,
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = GlassTextSecondary,
            )
        }
    }
}

@Composable
private fun HostGlassTile(
    title: String,
    subtitle: String,
    badge: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .liquidPressScale(enabled = enabled, onClick = onClick)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = if (enabled) 0.11f else 0.04f),
                        Color.White.copy(alpha = if (enabled) 0.045f else 0.02f),
                    ),
                ),
                shape,
            )
            .border(
                width = 0.8.dp,
                brush = Brush.linearGradient(
                    colors = listOf(GlassRimTop.copy(alpha = 0.55f), GlassRimBottom),
                ),
                shape = shape,
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = if (enabled) GlassTextPrimary else GlassTextDisabled,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) GlassTextSecondary else GlassTextDisabled,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        LiquidGlassPill {
            Text(
                text = badge,
                style = MaterialTheme.typography.labelSmall,
                color = if (enabled) GlassTextPrimary else GlassTextDisabled,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
private fun ManualConnectionCard(
    expanded: Boolean,
    enabled: Boolean,
    hostIp: String,
    port: String,
    inputError: String?,
    onToggleExpanded: () -> Unit,
    onHostIpChanged: (String) -> Unit,
    onPortChanged: (String) -> Unit,
    onConnectClick: () -> Unit,
) {
    LiquidGlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = 0.78f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .liquidPressScale(enabled = true, onClick = onToggleExpanded)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Advanced / Manual IP",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = GlassTextSecondary,
                )
                LiquidGlassPill {
                    Text(
                        text = if (expanded) "HIDE" else "SHOW",
                        style = MaterialTheme.typography.labelSmall,
                        color = GlassTextSecondary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(tween(200)) + expandVertically(tween(240)),
                exit = fadeOut(tween(140)) + shrinkVertically(tween(200)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HorizontalDivider(thickness = 0.8.dp, color = GlassRimMid)

                    val fieldColors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = GlassTextPrimary,
                        unfocusedTextColor = GlassTextPrimary,
                        disabledTextColor = GlassTextDisabled,
                        focusedContainerColor = Color.White.copy(alpha = 0.07f),
                        unfocusedContainerColor = Color.White.copy(alpha = 0.045f),
                        disabledContainerColor = Color.White.copy(alpha = 0.02f),
                        focusedBorderColor = GlassRimFocused,
                        unfocusedBorderColor = GlassRimMid,
                        disabledBorderColor = GlassRimBottom,
                        focusedLabelColor = GlassTextSecondary,
                        unfocusedLabelColor = GlassTextTertiary,
                        disabledLabelColor = GlassTextDisabled,
                        cursorColor = GlassTextPrimary,
                        focusedPlaceholderColor = GlassTextTertiary,
                        unfocusedPlaceholderColor = GlassTextTertiary,
                    )

                    OutlinedTextField(
                        value = hostIp,
                        onValueChange = onHostIpChanged,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = enabled,
                        singleLine = true,
                        label = { Text("Host IP address") },
                        placeholder = { Text("192.168.1.100") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        shape = RoundedCornerShape(14.dp),
                        colors = fieldColors,
                    )

                    OutlinedTextField(
                        value = port,
                        onValueChange = onPortChanged,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = enabled,
                        singleLine = true,
                        label = { Text("TCP port") },
                        placeholder = { Text(MarcMirrorProtocol.DEFAULT_PORT.toString()) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(14.dp),
                        colors = fieldColors,
                    )

                    inputError?.let { errorText ->
                        Text(
                            text = errorText,
                            style = MaterialTheme.typography.bodySmall,
                            color = StatusErrorDot,
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .liquidPressScale(enabled = enabled, onClick = onConnectClick)
                            .clip(CircleShape)
                            .background(
                                Brush.verticalGradient(listOf(GlassFillHigh, GlassFillMid)),
                                CircleShape,
                            )
                            .border(
                                0.9.dp,
                                Brush.linearGradient(listOf(GlassRimTop.copy(alpha = 0.6f), GlassRimBottom)),
                                CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Connect Manually",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (enabled) GlassTextPrimary else GlassTextDisabled,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectRequestDialog(
    request: ConnectRequestEvent,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDecline,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        LiquidGlassCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            cornerRadius = 26.dp,
            fillBrush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xE6222630),
                    Color(0xE813161C),
                ),
            ),
            borderBrush = Brush.linearGradient(
                colors = listOf(
                    GlassRimTop.copy(alpha = 0.78f),
                    GlassRimMid,
                    GlassRimBottom,
                    GlassRimMid,
                ),
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LiquidGlassPill {
                    Text(
                        text = "INCOMING REQUEST",
                        style = MaterialTheme.typography.labelSmall,
                        color = StatusPendingDot,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }

                Text(
                    text = "${request.name} wants to view your screen.",
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp),
                    color = GlassTextPrimary,
                )

                val meta = buildString {
                    if (request.wifiName.isNotBlank()) {
                        append(request.wifiName)
                        append(" · ")
                    }
                    append("ZeroCast · View-only · No remote control")
                }
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = GlassTextSecondary,
                )

                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .liquidPressScale(onClick = onDecline)
                            .clip(CircleShape)
                            .background(
                                Brush.verticalGradient(listOf(GlassFillMid, GlassFillLow)),
                                CircleShape,
                            )
                            .border(0.9.dp, GlassRimMid, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Decline",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = GlassTextSecondary,
                        )
                    }

                    LiquidGlassButton(
                        onClick = onAccept,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                    ) {
                        Text(
                            text = "Accept",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = GlassCtaText,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveCountersCard(mirrorState: MirrorUiState) {
    val resolutionText = if (mirrorState.width > 0 && mirrorState.height > 0) {
        "${mirrorState.width} × ${mirrorState.height}"
    } else {
        "—"
    }
    val fpsText = String.format(Locale.US, "%.1f", mirrorState.fps)
    val bitrateText = String.format(Locale.US, "%.2f Mbps", mirrorState.bitrateMbps)
    val droppedText = mirrorState.droppedFrames.toString()

    LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "LIVE METRICS",
                    style = MaterialTheme.typography.labelSmall,
                    color = GlassTextTertiary,
                    modifier = Modifier.padding(start = 2.dp),
                )
                mirrorState.codecLabel?.takeIf { it.isNotBlank() }?.let { codec ->
                    LiquidGlassPill {
                        Text(
                            text = codec,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                            color = GlassTextSecondary,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricGlassTile(
                    label = "RESOLUTION",
                    value = resolutionText,
                    modifier = Modifier.weight(1f),
                )
                MetricGlassTile(
                    label = "FPS",
                    value = fpsText,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricGlassTile(
                    label = "BITRATE",
                    value = bitrateText,
                    modifier = Modifier.weight(1f),
                )
                MetricGlassTile(
                    label = "DROPPED",
                    value = droppedText,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun MetricGlassTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(GlassInnerFill, shape)
            .border(0.8.dp, GlassRimBottom, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = GlassTextTertiary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = GlassTextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AboutZeroCastCard(appVersion: String) {
    LiquidGlassCard(
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF101114))
                    .border(
                        width = 0.9.dp,
                        brush = Brush.linearGradient(listOf(GlassRimTop.copy(alpha = 0.6f), GlassRimBottom)),
                        shape = RoundedCornerShape(14.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_zerocast_logo),
                    contentDescription = "ZeroCast",
                    modifier = Modifier.size(28.dp),
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "ZeroCast",
                style = MaterialTheme.typography.titleMedium,
                color = GlassTextPrimary,
            )
            Text(
                text = "Version $appVersion · View-only screen casting for Windows",
                style = MaterialTheme.typography.bodySmall,
                color = GlassTextSecondary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun ZeroCastSettingsScreen(
    appVersion: String,
    autoStartUsb: Boolean,
    keepScreenAwake: Boolean,
    connectedAlert: Boolean,
    shareAudio: Boolean,
    onBackClick: () -> Unit,
    onAutoStartUsbChanged: (Boolean) -> Unit,
    onKeepScreenAwakeChanged: (Boolean) -> Unit,
    onConnectedAlertChanged: (Boolean) -> Unit,
    onShareAudioChanged: (Boolean) -> Unit,
) {
    var infoDialogContent by remember { mutableStateOf<Pair<String, String>?>(null) }

    LiquidGlassBackdrop {
        Scaffold(
            containerColor = Color.Transparent,
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Header: < Settings
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LiquidGlassPill(
                        modifier = Modifier
                            .size(40.dp)
                            .liquidPressScale(onClick = onBackClick),
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_chevron_left),
                            contentDescription = "Back",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.headlineMedium,
                        color = GlassTextPrimary,
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))

                // USB MIRRORING card
                LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            text = "USB MIRRORING",
                            style = MaterialTheme.typography.labelSmall,
                            color = GlassTextTertiary,
                        )

                        SettingsToggleRow(
                            title = "Auto-start on USB connect",
                            checked = autoStartUsb,
                            onCheckedChange = onAutoStartUsbChanged,
                            onInfoClick = {
                                infoDialogContent = "Auto-start on USB connect" to
                                    "Automatically begins connecting and prompts for screen capture when you plug in a USB data cable to your Windows PC."
                            },
                        )
                    }
                }

                // GENERAL card
                LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            text = "GENERAL",
                            style = MaterialTheme.typography.labelSmall,
                            color = GlassTextTertiary,
                        )

                        SettingsToggleRow(
                            title = "Keep screen awake",
                            checked = keepScreenAwake,
                            onCheckedChange = onKeepScreenAwakeChanged,
                            onInfoClick = {
                                infoDialogContent = "Keep screen awake" to
                                    "Prevents your phone display from dimming or turning off while ZeroCast is open."
                            },
                        )

                        HorizontalDivider(thickness = 0.8.dp, color = GlassRimMid)

                        SettingsToggleRow(
                            title = "Connected alert",
                            checked = connectedAlert,
                            onCheckedChange = onConnectedAlertChanged,
                            onInfoClick = {
                                infoDialogContent = "Connected alert" to
                                    "Plays a short chime and vibration when your PC accepts the mirroring connection."
                            },
                        )

                        HorizontalDivider(thickness = 0.8.dp, color = GlassRimMid)

                        SettingsToggleRow(
                            title = "Share phone audio",
                            checked = shareAudio,
                            onCheckedChange = onShareAudioChanged,
                            onInfoClick = {
                                infoDialogContent = "Share phone audio" to
                                    "Streams internal phone audio (48 kHz stereo PCM) to your PC while mirroring. ZeroCast never uses your microphone. Some apps or games may block internal capture."
                            },
                        )

                        Text(
                            text = "Internal audio only (no microphone). Some apps may restrict capture.",
                            style = MaterialTheme.typography.bodySmall,
                            color = GlassTextTertiary,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = "ZeroCast $appVersion",
                    style = MaterialTheme.typography.bodySmall,
                    color = GlassTextTertiary,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }

    val dialogData = infoDialogContent
    if (dialogData != null) {
        Dialog(
            onDismissRequest = { infoDialogContent = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            LiquidGlassCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp),
                cornerRadius = 24.dp,
                fillBrush = Brush.verticalGradient(
                    colors = listOf(Color(0xE8222630), Color(0xEB13161C)),
                ),
                borderBrush = Brush.linearGradient(
                    colors = listOf(GlassRimTop.copy(alpha = 0.72f), GlassRimMid, GlassRimBottom, GlassRimMid),
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = dialogData.first,
                        style = MaterialTheme.typography.titleMedium,
                        color = GlassTextPrimary,
                    )
                    Text(
                        text = dialogData.second,
                        style = MaterialTheme.typography.bodyMedium,
                        color = GlassTextSecondary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    LiquidGlassButton(
                        onClick = { infoDialogContent = null },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                    ) {
                        Text(
                            text = "Got it",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = GlassCtaText,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onInfoClick: () -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
            color = if (enabled) GlassTextPrimary else GlassTextDisabled,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        Spacer(modifier = Modifier.width(10.dp))

        Box(
            modifier = Modifier
                .size(32.dp)
                .liquidPressScale(onClick = onInfoClick),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_info_outline),
                contentDescription = "Info about $title",
                modifier = Modifier.size(20.dp),
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        LiquidGlassToggle(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Preview(name = "ZeroCast — Wired (USB)", showBackground = true, backgroundColor = 0xFF060709)
@Composable
private fun ZeroCastUsbPreview() {
    MarcMirrorAndroidTheme {
        ZeroCastScreen(
            appVersion = "1.0",
            hostIp = "",
            port = "45800",
            inputError = null,
            manualExpanded = false,
            selectedTransport = LanDiscoveryManager.TRANSPORT_USB,
            mirrorState = MirrorUiState(status = ConnectionStatus.DISCONNECTED),
            discoveredHosts = emptyList(),
            currentWifiName = "HomeWiFi",
            wifiConnected = true,
            usbTetheringActive = false,
            onSettingsClick = {},
            onTransportSelected = {},
            onOpenTetheringSettings = {},
            onToggleManual = {},
            onHostIpChanged = {},
            onPortChanged = {},
            onHostSelected = {},
            onStartClick = {},
            onManualConnectClick = {},
            onStopClick = {},
        )
    }
}

@Preview(name = "ZeroCast — Wireless (Wi-Fi)", showBackground = true, backgroundColor = 0xFF060709)
@Composable
private fun ZeroCastDisconnectedPreview() {
    MarcMirrorAndroidTheme {
        ZeroCastScreen(
            appVersion = "1.0",
            hostIp = "",
            port = "45800",
            inputError = null,
            manualExpanded = false,
            selectedTransport = LanDiscoveryManager.TRANSPORT_WIFI,
            mirrorState = MirrorUiState(status = ConnectionStatus.DISCONNECTED),
            discoveredHosts = listOf(
                DiscoveredHost(
                    hostIp = "192.168.1.42",
                    name = "DESKTOP-MAIN",
                    tcpPort = 45800,
                    wifiName = "HomeWiFi",
                    transport = "wifi",
                    lastSeenMs = 0L,
                ),
            ),
            currentWifiName = "HomeWiFi",
            wifiConnected = true,
            usbTetheringActive = false,
            onSettingsClick = {},
            onTransportSelected = {},
            onOpenTetheringSettings = {},
            onToggleManual = {},
            onHostIpChanged = {},
            onPortChanged = {},
            onHostSelected = {},
            onStartClick = {},
            onManualConnectClick = {},
            onStopClick = {},
        )
    }
}

@Preview(name = "ZeroCast — Settings", showBackground = true, backgroundColor = 0xFF060709)
@Composable
private fun ZeroCastSettingsPreview() {
    MarcMirrorAndroidTheme {
        ZeroCastSettingsScreen(
            appVersion = "1.0",
            autoStartUsb = true,
            keepScreenAwake = true,
            connectedAlert = true,
            shareAudio = true,
            onBackClick = {},
            onAutoStartUsbChanged = {},
            onKeepScreenAwakeChanged = {},
            onConnectedAlertChanged = {},
            onShareAudioChanged = {},
        )
    }
}

@Preview(name = "ZeroCast — Streaming", showBackground = true, backgroundColor = 0xFF060709)
@Composable
private fun ZeroCastStreamingPreview() {
    MarcMirrorAndroidTheme {
        ZeroCastScreen(
            appVersion = "1.0",
            hostIp = "192.168.1.42",
            port = "45800",
            inputError = null,
            manualExpanded = false,
            selectedTransport = LanDiscoveryManager.TRANSPORT_WIFI,
            mirrorState = MirrorUiState(
                status = ConnectionStatus.STREAMING,
                statusDetail = "Mirroring to DESKTOP-MAIN (view-only)",
                hostName = "DESKTOP-MAIN",
                width = 1080,
                height = 2400,
                fps = 59.8,
                bitrateMbps = 11.42,
                droppedFrames = 0,
                codecLabel = "H.264",
            ),
            discoveredHosts = listOf(
                DiscoveredHost(
                    hostIp = "192.168.1.42",
                    name = "DESKTOP-MAIN",
                    tcpPort = 45800,
                    wifiName = "HomeWiFi",
                    transport = "wifi",
                    lastSeenMs = 0L,
                ),
            ),
            currentWifiName = "HomeWiFi",
            wifiConnected = true,
            usbTetheringActive = false,
            onSettingsClick = {},
            onTransportSelected = {},
            onOpenTetheringSettings = {},
            onToggleManual = {},
            onHostIpChanged = {},
            onPortChanged = {},
            onHostSelected = {},
            onStartClick = {},
            onManualConnectClick = {},
            onStopClick = {},
        )
    }
}
