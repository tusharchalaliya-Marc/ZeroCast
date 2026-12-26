package com.marcmirror.android.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.marcmirror.android.protocol.MarcMirrorProtocol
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
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredHost(
    val hostIp: String,
    val name: String,
    val tcpPort: Int,
    val wifiName: String,
    val transport: String,
    val lastSeenMs: Long,
) {
    val key: String get() = "$transport:$hostIp:$tcpPort"
}

data class ConnectRequestEvent(
    val hostIp: String,
    val name: String,
    val tcpPort: Int,
    val wifiName: String,
    val transport: String,
    val receivedAtMs: Long,
)

private data class ActiveSubnet(
    val interfaceName: String,
    val localIp: Inet4Address,
    val broadcastIp: Inet4Address,
    val prefixLength: Int,
    val transport: String,
)

/**
 * Zero-IP UDP discovery manager on port 45801 with strict separation between
 * Wired USB Tethering (`rndis*`, `usb*`, `eth*`, `ncm*`) and Wireless Wi-Fi (`wlan*`).
 *
 * No ADB or USB debugging required.
 */
class LanDiscoveryManager(
    context: Context,
    private val isMirroringActive: () -> Boolean,
) {
    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)

    private var scope: CoroutineScope? = null
    private var socket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var listenJob: Job? = null
    private var announceJob: Job? = null
    private var tetherReceiverRegistered = false

    private val hostsByKey = ConcurrentHashMap<String, DiscoveredHost>()
    private val declinedCooldownByKey = ConcurrentHashMap<String, Long>()

    private val _discoveredHosts = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val discoveredHosts: StateFlow<List<DiscoveredHost>> = _discoveredHosts.asStateFlow()

    private val _pendingConnectRequest = MutableStateFlow<ConnectRequestEvent?>(null)
    val pendingConnectRequest: StateFlow<ConnectRequestEvent?> = _pendingConnectRequest.asStateFlow()

    private val _currentWifiName = MutableStateFlow("Not connected")
    val currentWifiName: StateFlow<String> = _currentWifiName.asStateFlow()

    private val _usbTetheringActive = MutableStateFlow(false)
    val usbTetheringActive: StateFlow<Boolean> = _usbTetheringActive.asStateFlow()

    private val _wifiConnected = MutableStateFlow(false)
    val wifiConnected: StateFlow<Boolean> = _wifiConnected.asStateFlow()

    private val deviceId: String by lazy { resolveDeviceId() }
    private val deviceModel: String = Build.MODEL.orEmpty().ifBlank { "Android" }
    private val deviceDisplayName: String = run {
        val mfr = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        if (model.startsWith(mfr, ignoreCase = true)) model else "$mfr $model".trim()
    }.ifBlank { "Android Device" }

    private val networkStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val subnets = scanActiveSubnets()
            updateInterfaceStates(subnets)
            scope?.launch(Dispatchers.IO) {
                sendAnnouncementsByInterface(subnets)
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope

        val initialSubnets = scanActiveSubnets()
        updateInterfaceStates(initialSubnets)
        registerNetworkReceiver()
        updateMulticastLock()

        newScope.launch {
            val udpSocket = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 0
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to bind UDP discovery socket on port $DISCOVERY_PORT", e)
                running.set(false)
                releaseMulticastLock()
                unregisterNetworkReceiver()
                return@launch
            }

            if (!running.get()) {
                udpSocket.close()
                return@launch
            }
            socket = udpSocket

            listenJob = launch { listenLoop(udpSocket) }
            announceJob = launch { announceLoop() }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        unregisterNetworkReceiver()

        listenJob?.cancel()
        listenJob = null
        announceJob?.cancel()
        announceJob = null

        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null

        scope?.cancel()
        scope = null

        releaseMulticastLock()
    }

    fun declineConnectRequest(request: ConnectRequestEvent) {
        val key = "${request.transport}:${request.hostIp}:${request.tcpPort}"
        declinedCooldownByKey[key] = System.currentTimeMillis()
        val current = _pendingConnectRequest.value
        if (current != null &&
            current.hostIp == request.hostIp &&
            current.tcpPort == request.tcpPort &&
            current.transport == request.transport
        ) {
            _pendingConnectRequest.value = null
        }
    }

    fun consumeConnectRequest(): ConnectRequestEvent? {
        val req = _pendingConnectRequest.value
        _pendingConnectRequest.value = null
        return req
    }

    fun refreshNetworkState() {
        val subnets = scanActiveSubnets()
        updateInterfaceStates(subnets)
        if (running.get()) {
            updateMulticastLock()
        }
    }

    private suspend fun listenLoop(udpSocket: DatagramSocket) {
        val buffer = ByteArray(MAX_PACKET_BYTES)
        while (running.get()) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                udpSocket.receive(packet)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!running.get()) break
                Log.w(TAG, "UDP receive error", e)
                delay(250L)
                continue
            }

            val senderAddr = packet.address as? Inet4Address ?: continue
            val senderIp = senderAddr.hostAddress?.substringBefore('%').orEmpty().trim()
            if (senderIp.isEmpty() || packet.length <= 0) continue

            val text = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
            handleIncomingPacket(senderAddr, senderIp, text)
        }
    }

    private fun handleIncomingPacket(senderAddr: Inet4Address, senderIp: String, text: String) {
        val json = try {
            JSONObject(text)
        } catch (_: JSONException) {
            return
        }

        val type = json.optString("type", "")
        if (type != TYPE_HOST_BEACON && type != TYPE_CONNECT_REQUEST) {
            return
        }

        // Strictly classify sender by matching its IPv4 subnet to USB tethering vs Wi-Fi interface
        val subnets = scanActiveSubnets()
        val matchedSubnet = matchSubnetForSender(senderAddr, subnets) ?: return
        val transport = matchedSubnet.transport

        val tcpPort = json.optInt("tcpPort", MarcMirrorProtocol.DEFAULT_PORT)
            .takeIf { it in 1..65535 }
            ?: MarcMirrorProtocol.DEFAULT_PORT
        val hostName = json.optString("name", "").trim().ifBlank { "Windows PC ($senderIp)" }
        val wifiName = if (transport == TRANSPORT_WIFI) {
            json.optString("wifiName", "").trim()
        } else {
            ""
        }
        val now = System.currentTimeMillis()

        val host = DiscoveredHost(
            hostIp = senderIp,
            name = hostName,
            tcpPort = tcpPort,
            wifiName = wifiName,
            transport = transport,
            lastSeenMs = now,
        )
        hostsByKey[host.key] = host
        publishHosts(now, subnets)

        if (type == TYPE_CONNECT_REQUEST) {
            if (isMirroringActive()) return

            val lastDeclined = declinedCooldownByKey[host.key] ?: 0L
            if (now - lastDeclined < DECLINE_COOLDOWN_MS) return

            val current = _pendingConnectRequest.value
            if (current == null ||
                current.hostIp != senderIp ||
                current.tcpPort != tcpPort ||
                current.transport != transport
            ) {
                _pendingConnectRequest.value = ConnectRequestEvent(
                    hostIp = senderIp,
                    name = hostName,
                    tcpPort = tcpPort,
                    wifiName = wifiName,
                    transport = transport,
                    receivedAtMs = now,
                )
            }
        }
    }

    private suspend fun announceLoop() {
        while (running.get()) {
            val subnets = scanActiveSubnets()
            updateInterfaceStates(subnets)
            updateMulticastLock()
            sendAnnouncementsByInterface(subnets)
            publishHosts(System.currentTimeMillis(), subnets)
            delay(ANNOUNCE_INTERVAL_MS)
        }
    }

    private fun sendAnnouncementsByInterface(subnets: List<ActiveSubnet>) {
        val udpSocket = socket ?: return
        if (udpSocket.isClosed) return

        for (subnet in subnets) {
            val payloadJson = JSONObject().apply {
                put("type", TYPE_PHONE_ANNOUNCE)
                put("deviceId", deviceId)
                put("name", deviceDisplayName)
                put("model", deviceModel)
                put("transport", subnet.transport)
                put("tcpPort", MarcMirrorProtocol.DEFAULT_PORT)
            }
            val data = payloadJson.toString().toByteArray(StandardCharsets.UTF_8)
            try {
                val packet = DatagramPacket(data, data.size, subnet.broadcastIp, DISCOVERY_PORT)
                udpSocket.send(packet)
            } catch (_: Exception) {
                // Best-effort per interface subnet
            }
        }
    }

    private fun publishHosts(nowMs: Long, activeSubnets: List<ActiveSubnet>) {
        val usbActive = activeSubnets.any { it.transport == TRANSPORT_USB }
        val wifiActive = activeSubnets.any { it.transport == TRANSPORT_WIFI }

        val iterator = hostsByKey.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val host = entry.value
            val expired = nowMs - host.lastSeenMs > HOST_EXPIRY_MS
            val interfaceDown = (host.transport == TRANSPORT_USB && !usbActive) ||
                (host.transport == TRANSPORT_WIFI && !wifiActive)
            if (expired || interfaceDown) {
                iterator.remove()
            }
        }

        _discoveredHosts.value = hostsByKey.values.sortedWith(
            compareBy<DiscoveredHost>(
                { if (it.transport == TRANSPORT_USB) 0 else 1 },
                { it.name.lowercase() },
            )
        )
    }

    private fun updateInterfaceStates(subnets: List<ActiveSubnet>) {
        val hasUsb = subnets.any { it.transport == TRANSPORT_USB }
        val hasWifi = subnets.any { it.transport == TRANSPORT_WIFI } || isWifiTransportActive()
        _usbTetheringActive.value = hasUsb
        _wifiConnected.value = hasWifi
        _currentWifiName.value = queryCurrentWifiLabel(hasWifi)
    }

    /**
     * Scans network interfaces separately for USB tethering (`rndis*`, `usb*`, `eth*`, `ncm*`)
     * and Wi-Fi (`wlan*`), computing each interface's directed IPv4 broadcast address.
     */
    private fun scanActiveSubnets(): List<ActiveSubnet> {
        val result = mutableListOf<ActiveSubnet>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue

                val lowerName = nif.name.lowercase()
                val transport = when {
                    isUsbInterfaceName(lowerName) -> TRANSPORT_USB
                    isWifiInterfaceName(lowerName) -> TRANSPORT_WIFI
                    else -> continue
                }

                for (ifaceAddr in nif.interfaceAddresses) {
                    val addr = ifaceAddr.address as? Inet4Address ?: continue
                    if (addr.isLoopbackAddress) continue

                    val prefix = ifaceAddr.networkPrefixLength.toInt().coerceIn(8, 30)
                    val broadcast = ifaceAddr.broadcast as? Inet4Address
                        ?: computeDirectedBroadcast(addr, prefix)
                        ?: continue

                    result.add(
                        ActiveSubnet(
                            interfaceName = nif.name,
                            localIp = addr,
                            broadcastIp = broadcast,
                            prefixLength = prefix,
                            transport = transport,
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error scanning network interfaces", e)
        }
        return result
    }

    private fun matchSubnetForSender(
        senderAddr: Inet4Address,
        subnets: List<ActiveSubnet>,
    ): ActiveSubnet? {
        // Ignore our own loopback/self-broadcast packets
        if (senderAddr.isLoopbackAddress) return null
        if (subnets.any { it.localIp == senderAddr }) return null

        // Check USB tethering subnets first so USB traffic is never misclassified as Wi-Fi
        val senderInt = ipv4ToInt(senderAddr)
        val ordered = subnets.sortedBy { if (it.transport == TRANSPORT_USB) 0 else 1 }
        return ordered.firstOrNull { subnet ->
            val mask = prefixToMask(subnet.prefixLength)
            (senderInt and mask) == (ipv4ToInt(subnet.localIp) and mask)
        }
    }

    private fun isUsbInterfaceName(lowerName: String): Boolean =
        lowerName.startsWith("rndis") ||
            lowerName.startsWith("usb") ||
            lowerName.startsWith("eth") ||
            lowerName.startsWith("ncm")

    private fun isWifiInterfaceName(lowerName: String): Boolean =
        lowerName.startsWith("wlan") || lowerName.startsWith("wifi")

    private fun ipv4ToInt(addr: Inet4Address): Int {
        val b = addr.address
        return ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
    }

    private fun prefixToMask(prefixLength: Int): Int =
        if (prefixLength <= 0) 0 else (-1 shl (32 - prefixLength))

    private fun computeDirectedBroadcast(addr: Inet4Address, prefixLength: Int): Inet4Address? {
        val mask = prefixToMask(prefixLength)
        val bcast = ipv4ToInt(addr) or mask.inv()
        val bytes = byteArrayOf(
            ((bcast ushr 24) and 0xFF).toByte(),
            ((bcast ushr 16) and 0xFF).toByte(),
            ((bcast ushr 8) and 0xFF).toByte(),
            (bcast and 0xFF).toByte(),
        )
        return try {
            InetAddress.getByAddress(bytes) as? Inet4Address
        } catch (_: Exception) {
            null
        }
    }

    private fun updateMulticastLock() {
        val shouldHold = running.get() && isWifiTransportActive()
        if (shouldHold) {
            if (multicastLock == null) {
                val wifiManager = appContext.getSystemService(WifiManager::class.java) ?: return
                multicastLock = wifiManager.createMulticastLock("ZeroCastDiscovery").apply {
                    setReferenceCounted(false)
                }
            }
            try {
                if (multicastLock?.isHeld == false) {
                    multicastLock?.acquire()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire MulticastLock", e)
            }
        } else {
            releaseMulticastLock()
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun registerNetworkReceiver() {
        if (tetherReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(ACTION_TETHER_STATE_CHANGED)
                addAction(ACTION_USB_STATE)
            }
            ContextCompat.registerReceiver(
                appContext,
                networkStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            tetherReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register tether/USB receiver", e)
        }
    }

    private fun unregisterNetworkReceiver() {
        if (!tetherReceiverRegistered) return
        try {
            appContext.unregisterReceiver(networkStateReceiver)
        } catch (_: Exception) {
        }
        tetherReceiverRegistered = false
    }

    private fun isWifiTransportActive(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    @SuppressLint("HardwareIds")
    private fun queryCurrentWifiLabel(hasWifi: Boolean): String {
        if (!hasWifi) return "Not connected"

        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val ssid = if (caps != null) readWifiSsid(caps) else null
        return ssid ?: "Connected network"
    }

    @Suppress("DEPRECATION")
    private fun readWifiSsid(caps: NetworkCapabilities): String? {
        val hasLocation = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasLocation) return null

        val info = (caps.transportInfo as? WifiInfo)
            ?: appContext.getSystemService(WifiManager::class.java)?.connectionInfo

        val raw = info?.ssid?.trim()?.removeSurrounding("\"") ?: return null
        if (raw.isEmpty() || raw.equals("<unknown ssid>", ignoreCase = true) || raw == "0x") {
            return null
        }
        return raw
    }

    @SuppressLint("HardwareIds")
    private fun resolveDeviceId(): String =
        Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() }
            ?: "unknown-${Build.MODEL}"

    companion object {
        private const val TAG = "LanDiscoveryManager"
        const val DISCOVERY_PORT = 45801
        const val TRANSPORT_WIFI = "wifi"
        const val TRANSPORT_USB = "usb"

        private const val ANNOUNCE_INTERVAL_MS = 2_500L
        private const val HOST_EXPIRY_MS = 10_000L
        private const val DECLINE_COOLDOWN_MS = 15_000L
        private const val MAX_PACKET_BYTES = 4_096

        private const val TYPE_PHONE_ANNOUNCE = "phone_announce"
        private const val TYPE_HOST_BEACON = "host_beacon"
        private const val TYPE_CONNECT_REQUEST = "connect_request"

        private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
        private const val ACTION_TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
    }
}
