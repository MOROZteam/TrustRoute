package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.AppLanguage
import com.example.LocaleHelper
import com.example.MainActivity
import com.example.R
import com.example.data.AppDatabase
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Android VpnService implementing TrustTunnel (HTTP/2 h2 & HTTP/1.1 CONNECT) with:
 * - Strict ordered, deduplicated user-space TCP proxy & proper FIN half-close
 * - Deferred TLS ClientHello SNI sniffing for GeoSite routing
 * - DNS-over-UDP with automatic fallback to DNS-over-TCP through TrustTunnel
 * - Real error reporting into LiveConnectionLog
 */
class TrustTunnelVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val relayDispatcher = Dispatchers.IO.limitedParallelism(512)
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunJob: Job? = null
    private var speedJob: Job? = null
    private var recoveryJob: Job? = null
    private val running = AtomicBoolean(false)
    private val tunWriteLock = Any()

    private class FlowKey(var srcIp: Int, var dstIp: Int, var ports: Int) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FlowKey) return false
            return srcIp == other.srcIp && dstIp == other.dstIp && ports == other.ports
        }

        override fun hashCode(): Int {
            var result = srcIp
            result = 31 * result + dstIp
            result = 31 * result + ports
            return result
        }

        fun immutableCopy(): FlowKey = FlowKey(srcIp, dstIp, ports)
    }

    // Reused strictly on the single-threaded TUN read loop for zero-alloc map lookups. Never insert into maps!
    private val lookupKey = FlowKey(0, 0, 0)

    private val tcpSessions = ConcurrentHashMap<FlowKey, TcpSession>()
    private val recentlyFinClosed = ConcurrentHashMap<FlowKey, FinClosedState>()
    private val udpSessions = ConcurrentHashMap<FlowKey, UdpSession>()
    private val proxiedUdpFlows = ConcurrentHashMap<FlowKey, Long>()
    private val dnsCache = ConcurrentHashMap<String, DnsCacheEntry>()
    private val dnsIpToDomain = ConcurrentHashMap<String, DnsReverseEntry>()
    @Volatile
    private var lastDnsConfigKey: String = ""
    @Volatile
    private var lastWorkingDirectDnsIp: ByteArray? = null
    private val inFlightDns = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()
    private val lastTcpPruneMs = AtomicLong(0L)
    private val lastFinPruneMs = AtomicLong(0L)
    private val lastUdpPruneMs = AtomicLong(0L)
    private val lastIcmpv4ReplyMs = AtomicLong(0L)
    private val lastIcmpv6ReplyMs = AtomicLong(0L)
    private val lastRstReplyMs = AtomicLong(0L)
    private val icmpv4ReplyCount = AtomicInteger(0)
    private val icmpv6ReplyCount = AtomicInteger(0)
    private val rstReplyCount = AtomicInteger(0)

    private var networkCallbackRegistered = false
    @Volatile
    private var lastUnderlyingNetwork: Network? = null
    private val underlyingNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!running.get()) return
            runCatching { setUnderlyingNetworks(arrayOf(network)) }
            val prev = lastUnderlyingNetwork
            lastUnderlyingNetwork = network
            if (prev != null && prev != network) {
                lastWorkingDirectDnsIp = null
                // Close stale pooled HTTP/2 sockets left half-open across Wi-Fi <-> cellular handovers
                Http2ConnectionPool.closeScope("vpn")
            }
        }

        override fun onLost(network: Network) {
            if (!running.get()) return
            if (lastUnderlyingNetwork == network) {
                lastWorkingDirectDnsIp = null
                runCatching { setUnderlyingNetworks(null) }
            }
        }
    }

    private data class DnsCacheEntry(val response: ByteArray, val expiresAtMs: Long)
    private data class DnsReverseEntry(val domain: String, val expiresAtMs: Long)
    private data class FinClosedState(val serverSeqAfterFin: Long, val expiresAtMs: Long)

    private fun effectiveVpnDns(profile: TrustTunnelProfile): String {
        val dnsSettings = VpnRuntimeBus.vpnDnsSettings
        val custom = if (dnsSettings.dnsMode == VpnDnsMode.OFF) "" else dnsSettings.customDnsServer.trim()
        val raw = if (custom.isNotEmpty() && VpnDnsSettings.isValidIpLiteral(custom)) {
            custom
        } else {
            profile.dnsServer.trim().ifBlank { "1.1.1.1" }
        }
        return if (VpnRuntimeBus.disableIpv6 && TrustTunnelProtocolClient.isIpv6Literal(raw)) {
            "1.1.1.1"
        } else {
            raw
        }
    }

    private fun resolveCustomDnsIpv4Bytes(overrideIp: String): ByteArray? {
        val trimmed = overrideIp.trim()
        if ('.' !in trimmed || ':' in trimmed || !VpnDnsSettings.isValidIpLiteral(trimmed)) return null
        val parts = trimmed.split('.')
        if (parts.size != 4) return null
        return ByteArray(4) { i -> parts[i].toInt().toByte() }
    }

    private fun getSystemIpv4DnsServers(): List<ByteArray> {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val network = lastUnderlyingNetwork ?: cm.activeNetwork ?: return emptyList()
        val servers = runCatching { cm.getLinkProperties(network)?.dnsServers }.getOrNull() ?: return emptyList()
        return filterSystemIpv4Dns(servers)
    }

    private fun formatIpv4(ip: ByteArray): String =
        "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}.${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"

    private val screenInteractive = AtomicBoolean(true)
    private var screenReceiverRegistered = false
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenInteractive.set(false)
                    VpnRuntimeBus.setScreenInteractive(false)
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenInteractive.set(true)
                    VpnRuntimeBus.setScreenInteractive(true)
                }
            }
        }
    }

    private var cachedNotificationManager: NotificationManager? = null
    private var cachedOpenIntent: PendingIntent? = null
    private var cachedStopIntent: PendingIntent? = null
    private var cachedLocalizedCtx: Context? = null
    private var cachedLanguage: AppLanguage? = null
    private var lastNotifTitle: String? = null
    private var lastNotifText: String? = null
    private var lastNotifBigText: String? = null

    @Volatile
    private var udp2Mux: Udp2Multiplexer? = null

    @Volatile
    private var activeProfile: TrustTunnelProfile? = null

    @Volatile
    private var tunOutputStream: FileOutputStream? = null

    private fun getLocalizedContext(): Context {
        val lang = LocaleHelper.currentLanguage
        val cached = cachedLocalizedCtx
        if (cached != null && cachedLanguage == lang) return cached
        val wrapped = LocaleHelper.wrapContext(this, lang)
        cachedLocalizedCtx = wrapped
        cachedLanguage = lang
        return wrapped
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val pm = getSystemService(PowerManager::class.java)
        val interactive = pm?.isInteractive != false
        screenInteractive.set(interactive)
        VpnRuntimeBus.setScreenInteractive(interactive)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        screenReceiverRegistered = true
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { unregisterReceiver(screenStateReceiver) }
        screenReceiverRegistered = false
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        lastUnderlyingNetwork = null
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, underlyingNetworkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        val cm = getSystemService(ConnectivityManager::class.java)
        runCatching { cm?.unregisterNetworkCallback(underlyingNetworkCallback) }
        networkCallbackRegistered = false
        lastUnderlyingNetwork = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                recoveryJob?.cancel()
                recoveryJob = null
                stopVpn()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val lCtx = getLocalizedContext()
                val profile = VpnRuntimeBus.activeProfile
                if (profile != null) {
                    recoveryJob?.cancel()
                    recoveryJob = null
                    startVpn(profile)
                } else {
                    recoveryJob?.cancel()
                    recoveryJob = scope.launch {
                        val recovered = restoreRuntimeFromStorage(applicationContext)
                        if (!isActive) return@launch
                        if (recovered != null) {
                            startVpn(recovered)
                        } else {
                            VpnRuntimeBus.setConnectionState(
                                VpnConnectionState.Error(lCtx.getString(R.string.err_select_server))
                            )
                            stopSelf()
                        }
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun startVpn(profile: TrustTunnelProfile) {
        if (running.get()) {
            stopVpn()
        }
        val lCtx = getLocalizedContext()
        activeProfile = profile
        VpnRuntimeBus.resetStats()
        VpnRuntimeBus.setConnectionState(VpnConnectionState.Connecting(profile.name, OperatingMode.VPN))
        ensureNotificationChannel()
        val notification = buildNotification(lCtx.getString(R.string.notif_connecting, profile.name))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        try {
            val dnsSettings = VpnRuntimeBus.vpnDnsSettings
            val hasValidCustomDns = dnsSettings.dnsMode != VpnDnsMode.OFF &&
                VpnDnsSettings.isValidIpLiteral(dnsSettings.customDnsServer)
            val dnsServer = effectiveVpnDns(profile)
            lastDnsConfigKey = "${dnsSettings.dnsMode.name}|${dnsSettings.customDnsServer.trim()}"
            val builder = Builder()
                .setSession("TrustRoute · ${profile.name}")
                .setMtu(1400)
                .setBlocking(true)
                .addAddress("10.233.233.1", 30)
                .addRoute("0.0.0.0", 0)
                .addDnsServer(dnsServer)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            // Capture IPv6 default route into TUN so dual-stack WebRTC STUN/ICE cannot leak real IPv6
            runCatching {
                builder.addAddress("fd00:233:233::1", 126)
                builder.addRoute("::", 0)
            }

            if (!hasValidCustomDns && dnsServer != "8.8.8.8") {
                runCatching { builder.addDnsServer("8.8.8.8") }
            }

            // Exclude TrustRoute itself so endpoint connects, DNS, and GeoIP downloads never loop
            runCatching { builder.addDisallowedApplication(packageName) }

            val pfd = builder.establish()
                ?: throw IllegalStateException(lCtx.getString(R.string.err_tun_failed))

            vpnInterface = pfd
            tunOutputStream = FileOutputStream(pfd.fileDescriptor)
            udp2Mux = Udp2Multiplexer(profile)
            running.set(true)
            registerScreenReceiver()
            registerNetworkCallback()

            val endpointLabel = "${profile.effectiveHost}:${profile.effectivePort}"
            VpnRuntimeBus.setConnectionState(
                VpnConnectionState.Connected(
                    profileName = profile.name,
                    endpoint = endpointLabel,
                    connectedSinceMs = System.currentTimeMillis(),
                    mode = OperatingMode.VPN
                )
            )
            if (VpnRuntimeBus.logSettings.showSpeedInNotification) {
                postSpeedNotification(lCtx, profile.name, VpnRuntimeBus.trafficStats.value, forceZero = true)
            } else {
                updateNotification(lCtx.getString(R.string.notif_connected_vpn, profile.name))
            }

            tunJob = scope.launch {
                runTunReadLoop(pfd)
            }
            startSpeedTicker(profile.name)
        } catch (e: Exception) {
            VpnRuntimeBus.setConnectionState(
                VpnConnectionState.Error(e.message ?: lCtx.getString(R.string.err_vpn_start))
            )
            stopVpn()
            stopSelf()
        }
    }

    private fun postSpeedNotification(
        lCtx: Context,
        profileName: String,
        stats: VpnTrafficStats,
        forceZero: Boolean = false
    ) {
        val pRxSpd = VpnRuntimeBus.formatSpeed(lCtx, if (forceZero) 0L else stats.proxyRxSpeed)
        val pTxSpd = VpnRuntimeBus.formatSpeed(lCtx, if (forceZero) 0L else stats.proxyTxSpeed)
        val dRxSpd = VpnRuntimeBus.formatSpeed(lCtx, if (forceZero) 0L else stats.directRxSpeed)
        val dTxSpd = VpnRuntimeBus.formatSpeed(lCtx, if (forceZero) 0L else stats.directTxSpeed)
        val compact = lCtx.getString(R.string.notif_speed_compact, pRxSpd, pTxSpd, dRxSpd, dTxSpd)
        val expanded = buildString(128) {
            appendLine(
                lCtx.getString(
                    R.string.notif_speed_expanded_proxy,
                    pRxSpd,
                    pTxSpd,
                    VpnRuntimeBus.formatBytesCompact(lCtx, stats.proxyRxBytes),
                    VpnRuntimeBus.formatBytesCompact(lCtx, stats.proxyTxBytes)
                )
            )
            append(
                lCtx.getString(
                    R.string.notif_speed_expanded_direct,
                    dRxSpd,
                    dTxSpd,
                    VpnRuntimeBus.formatBytesCompact(lCtx, stats.directRxBytes),
                    VpnRuntimeBus.formatBytesCompact(lCtx, stats.directTxBytes)
                )
            )
        }
        val title = lCtx.getString(R.string.notif_connected_vpn, profileName)
        if (title == lastNotifTitle && compact == lastNotifText && expanded == lastNotifBigText) {
            return
        }
        lastNotifTitle = title
        lastNotifText = compact
        lastNotifBigText = expanded
        updateNotification(
            title = title,
            text = compact,
            bigText = expanded
        )
    }

    private fun startSpeedTicker(profileName: String) {
        speedJob?.cancel()
        speedJob = scope.launch {
            var lastNotifKind = if (VpnRuntimeBus.logSettings.showSpeedInNotification) 1 else 0 // 0=plain, 1=zero, 2=active
            var lastLocale = LocaleHelper.resolveLocale()
            val pm = getSystemService(PowerManager::class.java)
            var ticksSincePmCheck = 0
            while (running.get() && isActive) {
                try {
                    val interactive = if (ticksSincePmCheck++ >= 10) {
                        ticksSincePmCheck = 0
                        (pm?.isInteractive ?: screenInteractive.get()).also {
                            screenInteractive.set(it)
                            VpnRuntimeBus.setScreenInteractive(it)
                        }
                    } else {
                        screenInteractive.get()
                    }

                    val showSpeed = VpnRuntimeBus.logSettings.showSpeedInNotification
                    val currentLocale = LocaleHelper.resolveLocale()
                    val localeChanged = currentLocale != lastLocale
                    lastLocale = currentLocale
                    if (!VpnRuntimeBus.shouldTickSpeed(interactive)) {
                        val lCtx = getLocalizedContext()
                        if (showSpeed) {
                            if (lastNotifKind != 1 || localeChanged) {
                                postSpeedNotification(lCtx, profileName, VpnRuntimeBus.trafficStats.value, forceZero = true)
                                lastNotifKind = 1
                            }
                        } else if (lastNotifKind != 0 || localeChanged) {
                            lastNotifTitle = null
                            lastNotifText = null
                            lastNotifBigText = null
                            updateNotification(
                                title = lCtx.getString(R.string.notif_channel_vpn_name),
                                text = lCtx.getString(R.string.notif_connected_vpn, profileName)
                            )
                            lastNotifKind = 0
                        }
                        // Sleep completely until screen turns on, UI opens, or settings change
                        VpnRuntimeBus.awaitWakeOnly()
                        ticksSincePmCheck = 10
                        continue
                    }

                    val stats = VpnRuntimeBus.tickSpeedAndPublish()
                    val lCtx = getLocalizedContext()
                    if (showSpeed) {
                        if (stats.hasActiveSpeed) {
                            postSpeedNotification(lCtx, profileName, stats, forceZero = false)
                            lastNotifKind = 2
                            delay(if (VpnRuntimeBus.isUiVisible) SPEED_TICK_INTERVAL_UI_MS else SPEED_TICK_INTERVAL_BG_MS)
                        } else {
                            if (lastNotifKind != 1 || localeChanged) {
                                postSpeedNotification(lCtx, profileName, stats, forceZero = true)
                                lastNotifKind = 1
                            }
                            // Traffic is idle — keep 0 speed shown and suspend until next packet (zero idle wakeups!)
                            VpnRuntimeBus.awaitActivity()
                            delay(IDLE_COALESCE_MS)
                        }
                    } else {
                        if (lastNotifKind != 0 || localeChanged) {
                            lastNotifTitle = null
                            lastNotifText = null
                            lastNotifBigText = null
                            updateNotification(
                                title = lCtx.getString(R.string.notif_channel_vpn_name),
                                text = lCtx.getString(R.string.notif_connected_vpn, profileName)
                            )
                            lastNotifKind = 0
                        }
                        VpnRuntimeBus.awaitActivity()
                        delay(IDLE_COALESCE_MS)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    delay(SPEED_TICK_INTERVAL_BG_MS)
                }
            }
        }
    }

    private fun stopVpn() {
        running.set(false)
        unregisterNetworkCallback()
        unregisterScreenReceiver()
        speedJob?.cancel()
        speedJob = null
        tunJob?.cancel()
        tunJob = null

        udp2Mux?.close()
        udp2Mux = null
        proxiedUdpFlows.clear()
        dnsCache.clear()
        dnsIpToDomain.clear()
        lastWorkingDirectDnsIp = null
        inFlightDns.values.forEach { it.cancel() }
        inFlightDns.clear()
        tcpSessions.values.forEach { it.close(asyncStreamClose = false) }
        tcpSessions.clear()
        recentlyFinClosed.clear()
        udpSessions.values.forEach { it.close() }
        udpSessions.clear()
        Http2ConnectionPool.closeScope("vpn")

        runCatching { vpnInterface?.close() }
        vpnInterface = null
        tunOutputStream = null
        lastNotifTitle = null
        lastNotifText = null
        lastNotifBigText = null

        if (VpnRuntimeBus.connectionState.value !is VpnConnectionState.Error) {
            VpnRuntimeBus.setConnectionState(VpnConnectionState.Disconnected)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onRevoke() {
        stopVpn()
        stopSelf()
        super.onRevoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (running.get()) {
            val interactive = getSystemService(PowerManager::class.java)?.isInteractive != false
            screenInteractive.set(interactive)
            VpnRuntimeBus.setScreenInteractive(interactive)
            VpnRuntimeBus.wakeTicker()
        }
    }

    override fun onDestroy() {
        stopVpn()
        scope.cancel()
        super.onDestroy()
    }

    private fun allowRateLimitedIcmp(lastWindowMs: AtomicLong, counter: AtomicInteger, maxPerSecond: Int): Boolean {
        val now = System.currentTimeMillis()
        val prev = lastWindowMs.get()
        if (now - prev >= 1_000L) {
            if (lastWindowMs.compareAndSet(prev, now)) {
                counter.set(1)
                return true
            }
        }
        return counter.incrementAndGet() <= maxPerSecond
    }

    private fun runTunReadLoop(pfd: ParcelFileDescriptor) {
        val input = FileInputStream(pfd.fileDescriptor)
        val buffer = ByteArray(32_767)
        val pkt = MutableIpv4Packet()

        while (running.get() && scope.isActive) {
            val read = try {
                input.read(buffer)
            } catch (_: Exception) {
                break
            }
            if (read < 0) break
            if (read == 0) continue

            if (!PacketParser.parseIpv4Into(buffer, read, pkt)) {
                val rst = PacketParser.buildIpv6TcpRstIfSyn(buffer, read)
                if (rst != null) {
                    writeTunPacket(rst)
                } else {
                    val orphanRst = PacketParser.buildIpv6TcpRstForOrphan(buffer, read)
                    if (orphanRst != null) {
                        if (allowRateLimitedIcmp(lastRstReplyMs, rstReplyCount, MAX_RST_PER_SEC)) {
                            writeTunPacket(orphanRst)
                        }
                    } else if (allowRateLimitedIcmp(lastIcmpv6ReplyMs, icmpv6ReplyCount, MAX_ICMP_PER_SEC)) {
                        PacketParser.buildIcmpv6PortUnreachableIfUdp(buffer, read)?.let { icmp ->
                            writeTunPacket(icmp)
                        }
                    }
                }
                continue
            }
            VpnRuntimeBus.recordRawTx(read.toLong())

            when (pkt.protocol) {
                PROTO_UDP -> handleUdpPacket(buffer, read, pkt)
                PROTO_TCP -> handleTcpPacket(buffer, pkt)
            }
        }
    }

    private fun populateLookupKey(pkt: MutableIpv4Packet): FlowKey {
        lookupKey.srcIp = pkt.srcIpInt
        lookupKey.dstIp = pkt.dstIpInt
        lookupKey.ports = (pkt.srcPort shl 16) or (pkt.dstPort and 0xFFFF)
        return lookupKey
    }

    private fun handleUdpPacket(raw: ByteArray, rawLen: Int, pkt: MutableIpv4Packet) {
        if (pkt.payloadLength <= 0) return
        val isDns = pkt.dstPort == 53
        if (!isDns && PacketParser.isMulticastOrBroadcastIpv4(pkt.dstIpInt)) return
        val queryKey = if (!isDns) populateLookupKey(pkt) else null

        // Fast path: reuse already-classified UDP flows without re-running RoutingEngine or SNI/STUN checks
        if (queryKey != null) {
            val existingDirect = udpSessions[queryKey]
            if (existingDirect != null) {
                existingDirect.send(raw.copyOfRange(pkt.payloadOffset, pkt.payloadOffset + pkt.payloadLength))
                return
            }
            if (proxiedUdpFlows.containsKey(queryKey)) {
                val mux = udp2Mux ?: return
                val payload = raw.copyOfRange(pkt.payloadOffset, pkt.payloadOffset + pkt.payloadLength)
                val now = System.currentTimeMillis()
                proxiedUdpFlows.replace(queryKey, now)
                maybePruneProxiedUdpFlows(now)
                mux.send(pkt.copySrcIp(raw), pkt.srcPort, pkt.copyDstIp(raw), pkt.dstPort, payload)
                VpnRuntimeBus.recordProxyTraffic(txDelta = payload.size.toLong())
                return
            }
        }
        val key = queryKey?.immutableCopy()

        val srcIp = pkt.copySrcIp(raw)
        val dstIp = pkt.copyDstIp(raw)
        val dstIpStr = pkt.dstIpString()
        val payload = raw.copyOfRange(pkt.payloadOffset, pkt.payloadOffset + pkt.payloadLength)
        val dnsDomain = if (isDns) PacketParser.extractDnsQueryDomain(payload) else null

        val target = dnsDomain ?: dstIpStr
        val match = VpnRuntimeBus.activeEngine.evaluateFast(
            rawInput = target,
            port = pkt.dstPort,
            protocol = RouteProtocol.UDP
        )

        if (match.action == RouteAction.BLOCK) {
            VpnRuntimeBus.incBlockedFlow()
            VpnRuntimeBus.addLog(
                targetHost = target,
                dstIp = dstIpStr,
                dstPort = pkt.dstPort,
                protocol = RouteProtocol.UDP,
                action = RouteAction.BLOCK,
                matchedRule = match.ruleName
            )
            return
        }

        // For DNS queries (UDP:53), check TTL cache first, then direct UDP -> DNS-over-TCP via TrustTunnel
        if (isDns) {
            handleDnsQuery(srcIp, pkt.srcPort, dstIp, pkt.dstPort, dstIpStr, payload, dnsDomain ?: dstIpStr, match.action, match.ruleName)
            return
        }

        // Reject QUIC (UDP:443) for both PROXY and DIRECT with ICMP Port Unreachable so HTTP/3 clients
        // fall back immediately to TCP:443 (HTTP/2 with MSS=1360), avoiding TUN MTU 1400 packet drops.
        if (pkt.dstPort == 443) {
            if (allowRateLimitedIcmp(lastIcmpv4ReplyMs, icmpv4ReplyCount, MAX_ICMP_PER_SEC)) {
                PacketParser.buildIcmpv4PortUnreachable(raw, rawLen)?.let { icmp ->
                    writeTunPacket(icmp)
                }
            }
            return
        }

        // Detect WebRTC STUN/TURN to public IPs and always tunnel through TrustTunnel _udp2 (no real IP leak)
        val isStun = !PacketParser.isPrivateIpv4(dstIp) &&
            PacketParser.isStunPacket(payload, pkt.dstPort)
        val forcedWebRtcProxy = isStun && match.action == RouteAction.DIRECT
        val effectiveAction = if (forcedWebRtcProxy) RouteAction.PROXY else match.action

        if (effectiveAction == RouteAction.PROXY && key != null) {
            val mux = udp2Mux ?: return
            val now = System.currentTimeMillis()
            proxiedUdpFlows[key] = now
            maybePruneProxiedUdpFlows(now, force = proxiedUdpFlows.size > 256)
            VpnRuntimeBus.incProxiedFlow()
            VpnRuntimeBus.setActiveUdpFlows(udpSessions.size + proxiedUdpFlows.size)
            if (VpnRuntimeBus.logSettings.enabled) {
                val ruleText = if (forcedWebRtcProxy) {
                    if (LocaleHelper.isRussian()) "WebRTC STUN → Прокси (_udp2)" else "WebRTC STUN → Proxy (_udp2)"
                } else {
                    "${match.ruleName} (_udp2)"
                }
                VpnRuntimeBus.addLog(
                    targetHost = target,
                    dstIp = dstIpStr,
                    dstPort = pkt.dstPort,
                    protocol = RouteProtocol.UDP,
                    action = RouteAction.PROXY,
                    matchedRule = ruleText
                )
            }
            mux.send(srcIp, pkt.srcPort, dstIp, pkt.dstPort, payload)
            VpnRuntimeBus.recordProxyTraffic(txDelta = payload.size.toLong())
            return
        }

        if (key == null) return
        if (udpSessions.size >= MAX_UDP_SESSIONS) {
            return
        }

        VpnRuntimeBus.incDirectFlow()
        VpnRuntimeBus.addLog(
            targetHost = target,
            dstIp = dstIpStr,
            dstPort = pkt.dstPort,
            protocol = RouteProtocol.UDP,
            action = RouteAction.DIRECT,
            matchedRule = match.ruleName
        )

        val session = UdpSession(
            key = key,
            clientIp = srcIp,
            clientPort = pkt.srcPort,
            dstIp = dstIp,
            dstPort = pkt.dstPort
        )
        udpSessions[key] = session
        VpnRuntimeBus.setActiveUdpFlows(udpSessions.size + proxiedUdpFlows.size)
        session.startAndSend(payload)
    }

    private fun maybePruneProxiedUdpFlows(now: Long, force: Boolean = false) {
        val interval = if (force) 10_000L else 60_000L
        val prevPrune = lastUdpPruneMs.get()
        if (now - prevPrune >= interval && lastUdpPruneMs.compareAndSet(prevPrune, now)) {
            val cutoff = now - 60_000L
            if (proxiedUdpFlows.entries.removeIf { it.value < cutoff }) {
                VpnRuntimeBus.setActiveUdpFlows(udpSessions.size + proxiedUdpFlows.size)
            }
        }
    }

    private fun handleDnsQuery(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        dstIpStr: String,
        queryPayload: ByteArray,
        domain: String,
        action: RouteAction,
        ruleName: String
    ) {
        val qtype = PacketParser.extractDnsQueryType(queryPayload)
        if (qtype == DNS_TYPE_AAAA) {
            val emptyResp = PacketParser.buildDnsEmptyResponse(queryPayload)
            if (emptyResp != null) {
                val replyPkt = PacketParser.buildIpv4UdpPacket(
                    srcIp = dstIp,
                    srcPort = dstPort,
                    dstIp = srcIp,
                    dstPort = srcPort,
                    payload = emptyResp,
                    payloadLength = emptyResp.size
                )
                writeTunPacket(replyPkt)
                return
            }
        }
        val dnsSettings = VpnRuntimeBus.vpnDnsSettings
        val dnsConfigKey = "${dnsSettings.dnsMode.name}|${dnsSettings.customDnsServer.trim()}"
        if (dnsConfigKey != lastDnsConfigKey) {
            lastDnsConfigKey = dnsConfigKey
            dnsCache.clear()
            dnsIpToDomain.clear()
            lastWorkingDirectDnsIp = null
        }
        val cacheKey = if (qtype > 0 && queryPayload.size >= 12) "$domain|$qtype" else null
        val now = System.currentTimeMillis()
        if (cacheKey != null) {
            val cached = dnsCache[cacheKey]
            if (cached != null) {
                if (cached.expiresAtMs > now && cached.response.size >= 2) {
                    val patched = cached.response.clone()
                    patched[0] = queryPayload[0]
                    patched[1] = queryPayload[1]
                    val replyPkt = PacketParser.buildIpv4UdpPacket(
                        srcIp = dstIp,
                        srcPort = dstPort,
                        dstIp = srcIp,
                        dstPort = srcPort,
                        payload = patched,
                        payloadLength = patched.size
                    )
                    writeTunPacket(replyPkt)
                    return
                } else {
                    dnsCache.remove(cacheKey)
                }
            }
        }

        val profile = activeProfile
        val isDnsResolverOff = dnsSettings.dnsMode == VpnDnsMode.OFF
        val effectiveDnsIp = if (profile != null) effectiveVpnDns(profile) else dstIpStr
        val customDnsIpv4 = if (isDnsResolverOff) null else resolveCustomDnsIpv4Bytes(dnsSettings.customDnsServer)
        val tryDirectFirst = when (dnsSettings.dnsMode) {
            VpnDnsMode.TUNNEL_ONLY -> profile == null
            VpnDnsMode.DIRECT_FIRST -> true
            VpnDnsMode.AUTO, VpnDnsMode.OFF -> action == RouteAction.DIRECT || profile == null
        }
        scope.launch(relayDispatcher) {
            var responseBytes: ByteArray? = null
            var usedTunnel = false
            var usedDirectDnsIpStr: String? = null
            var ownDeferred: CompletableDeferred<ByteArray?>? = null

            if (cacheKey != null) {
                val newDeferred = CompletableDeferred<ByteArray?>()
                val existingDeferred = inFlightDns.putIfAbsent(cacheKey, newDeferred)
                if (existingDeferred != null) {
                    val coalesced = runCatching { existingDeferred.await() }.getOrNull() ?: return@launch
                    if (coalesced.size >= 2) {
                        val patched = coalesced.clone()
                        patched[0] = queryPayload[0]
                        patched[1] = queryPayload[1]
                        writeTunPacket(
                            PacketParser.buildIpv4UdpPacket(
                                srcIp = dstIp,
                                srcPort = dstPort,
                                dstIp = srcIp,
                                dstPort = srcPort,
                                payload = patched,
                                payloadLength = patched.size
                            )
                        )
                    }
                    return@launch
                }
                ownDeferred = newDeferred
            }

            try {
                // 1. Try protected direct UDP first according to VPN DNS mode
                if (tryDirectFirst) {
                    val useLocalDirectFallback = action == RouteAction.DIRECT &&
                        dnsSettings.dnsMode != VpnDnsMode.TUNNEL_ONLY &&
                        !isDnsResolverOff &&
                        customDnsIpv4 == null
                    if (useLocalDirectFallback) {
                        val cachedWorking = lastWorkingDirectDnsIp
                        val candidates = ArrayList<ByteArray>(4)
                        if (cachedWorking != null) candidates.add(cachedWorking)
                        if (candidates.none { it.contentEquals(dstIp) }) candidates.add(dstIp)
                        for (sysDns in getSystemIpv4DnsServers()) {
                            if (candidates.none { it.contentEquals(sysDns) }) candidates.add(sysDns)
                        }
                        for (candidate in candidates) {
                            val timeout = if (candidates.size > 1 || profile != null) 700 else 1_200
                            val candidatePort = if (candidate.contentEquals(dstIp)) dstPort else 53
                            val resp = sendDirectDnsUdp(candidate, candidatePort, queryPayload, timeoutMs = timeout)
                            if (resp != null) {
                                responseBytes = resp
                                lastWorkingDirectDnsIp = candidate
                                usedDirectDnsIpStr = formatIpv4(candidate)
                                break
                            } else if (cachedWorking != null && candidate.contentEquals(cachedWorking)) {
                                lastWorkingDirectDnsIp = null
                            }
                        }
                    } else {
                        val directTargetIp = customDnsIpv4 ?: dstIp
                        val directTargetPort = if (customDnsIpv4 != null) 53 else dstPort
                        val timeout = if (profile != null) 1_000 else 1_200
                        responseBytes = sendDirectDnsUdp(directTargetIp, directTargetPort, queryPayload, timeoutMs = timeout)
                        if (responseBytes != null) {
                            usedDirectDnsIpStr = formatIpv4(directTargetIp)
                        }
                    }
                }

                // 2. Otherwise (or on direct UDP timeout), resolve DNS-over-TCP through TrustTunnel
                if (responseBytes == null && profile != null) {
                    usedTunnel = true
                    responseBytes = runCatching {
                        val disableIpv6 = VpnRuntimeBus.disableIpv6
                        TrustTunnelProtocolClient.resolveDnsOverTunnel(
                            profile = profile,
                            dnsServerIp = effectiveDnsIp,
                            queryPayload = queryPayload,
                            protectSocket = ::protect,
                            ipv4Only = disableIpv6
                        )
                    }.onFailure { err ->
                        if (VpnRuntimeBus.logSettings.enabled) {
                            VpnRuntimeBus.addLog(
                                targetHost = domain,
                                dstIp = effectiveDnsIp,
                                dstPort = 53,
                                protocol = RouteProtocol.UDP,
                                action = RouteAction.BLOCK,
                                matchedRule = "ERR DNS: ${TrustTunnelProtocolClient.friendlyTlsError(err).take(90)}"
                            )
                        }
                    }.getOrNull()
                }
            } finally {
                if (ownDeferred != null && cacheKey != null) {
                    inFlightDns.remove(cacheKey, ownDeferred)
                    ownDeferred.complete(responseBytes)
                }
            }

            val resp = responseBytes ?: return@launch
            val cachedAtMs = System.currentTimeMillis()
            val ttlSec = PacketParser.extractDnsCacheTtlSeconds(resp)
            if (cacheKey != null && ttlSec > 0L) {
                if (dnsCache.size > MAX_DNS_CACHE_ENTRIES) {
                    dnsCache.entries.removeIf { it.value.expiresAtMs <= cachedAtMs }
                    if (dnsCache.size > MAX_DNS_CACHE_ENTRIES) dnsCache.clear()
                }
                dnsCache[cacheKey] = DnsCacheEntry(resp, cachedAtMs + ttlSec * 1_000L)
            }
            if (!isDnsResolverOff && qtype == 1 && domain.isNotBlank()) {
                val answerIps = PacketParser.extractDnsAnswerIpv4s(resp)
                if (answerIps.isNotEmpty()) {
                    if (dnsIpToDomain.size > MAX_DNS_CACHE_ENTRIES) {
                        dnsIpToDomain.entries.removeIf { it.value.expiresAtMs <= cachedAtMs }
                        if (dnsIpToDomain.size > MAX_DNS_CACHE_ENTRIES) dnsIpToDomain.clear()
                    }
                    val revExpiry = cachedAtMs + (if (ttlSec > 0L) ttlSec else 120L) * 1_000L
                    for (ip in answerIps) {
                        if (ip == "0.0.0.0" || ip.startsWith("127.")) continue
                        dnsIpToDomain[ip] = DnsReverseEntry(domain, revExpiry)
                    }
                }
            }
            val replyPkt = PacketParser.buildIpv4UdpPacket(
                srcIp = dstIp,
                srcPort = dstPort,
                dstIp = srcIp,
                dstPort = srcPort,
                payload = resp,
                payloadLength = resp.size
            )
            writeTunPacket(replyPkt)

            if (usedTunnel) {
                VpnRuntimeBus.recordProxyTraffic(txDelta = queryPayload.size.toLong(), rxDelta = resp.size.toLong())
            } else {
                VpnRuntimeBus.recordDirectTraffic(txDelta = queryPayload.size.toLong(), rxDelta = resp.size.toLong())
            }

            if (action == RouteAction.PROXY) {
                VpnRuntimeBus.incProxiedFlow()
            } else {
                VpnRuntimeBus.incDirectFlow()
            }
            if (VpnRuntimeBus.logSettings.enabled && VpnRuntimeBus.logSettings.logDns) {
                val loggedDnsIp = when {
                    usedTunnel -> effectiveDnsIp
                    usedDirectDnsIpStr != null -> usedDirectDnsIpStr
                    customDnsIpv4 != null -> dnsSettings.customDnsServer.trim()
                    else -> dstIpStr
                }
                VpnRuntimeBus.addLog(
                    targetHost = domain,
                    dstIp = loggedDnsIp,
                    dstPort = 53,
                    protocol = RouteProtocol.UDP,
                    action = if (usedTunnel) RouteAction.PROXY else RouteAction.DIRECT,
                    matchedRule = "$ruleName (DNS)"
                )
            }
        }
    }

    private fun sendDirectDnsUdp(dstIp: ByteArray, dstPort: Int, payload: ByteArray, timeoutMs: Int): ByteArray? {
        return runCatching {
            DatagramSocket().use { ds ->
                protect(ds)
                ds.soTimeout = timeoutMs
                val addr = InetAddress.getByAddress(dstIp)
                ds.send(DatagramPacket(payload, payload.size, addr, dstPort))
                val recv = ByteArray(2048)
                val packet = DatagramPacket(recv, recv.size)
                ds.receive(packet)
                recv.copyOf(packet.length)
            }
        }.getOrNull()
    }

    private fun handleTcpPacket(raw: ByteArray, pkt: MutableIpv4Packet) {
        val queryKey = populateLookupKey(pkt)
        val existing = tcpSessions[queryKey]

        if (pkt.isRst) {
            existing?.close(asyncStreamClose = true)
            tcpSessions.remove(queryKey)
            VpnRuntimeBus.setActiveTcpFlows(tcpSessions.size)
            return
        }

        if (pkt.isSyn && !pkt.isAck) {
            if (existing != null && !existing.isClosed) {
                // Retransmitted SYN: resend SYN-ACK instead of tearing down active session
                existing.resendSynAck()
                return
            }
            recentlyFinClosed.remove(queryKey)
            if (tcpSessions.size > MAX_TCP_SESSIONS) {
                val now = System.currentTimeMillis()
                val prevPrune = lastTcpPruneMs.get()
                if (now - prevPrune >= 5_000L && lastTcpPruneMs.compareAndSet(prevPrune, now)) {
                    val cutoff = now - UNCONNECTED_TCP_TIMEOUT_MS
                    tcpSessions.entries.removeIf { (_, s) ->
                        val stale = s.isClosed || s.isStaleUnconnected(cutoff)
                        if (stale && !s.isClosed) s.close()
                        stale
                    }
                }
            }
            val ownedKey = queryKey.immutableCopy()
            val session = TcpSession(
                key = ownedKey,
                clientIp = pkt.copySrcIp(raw),
                clientPort = pkt.srcPort,
                dstIp = pkt.copyDstIp(raw),
                dstIpStr = pkt.dstIpString(),
                dstPort = pkt.dstPort,
                clientInitialSeq = pkt.tcpSeq
            )
            tcpSessions[ownedKey] = session
            VpnRuntimeBus.setActiveTcpFlows(tcpSessions.size)
            session.onSyn()
            return
        }

        if (existing == null || existing.isClosed) {
            if (existing != null) tcpSessions.remove(queryKey)
            val finState = recentlyFinClosed[queryKey]
            if (finState != null) {
                val now = System.currentTimeMillis()
                if (finState.expiresAtMs > now && pkt.payloadLength == 0) {
                    if (pkt.isFin) {
                        // Gracefully ACK the client's closing FIN instead of firing a disruptive RST
                        val ackPkt = PacketParser.buildIpv4TcpPacket(
                            srcIp = pkt.copyDstIp(raw),
                            srcPort = pkt.dstPort,
                            dstIp = pkt.copySrcIp(raw),
                            dstPort = pkt.srcPort,
                            seq = finState.serverSeqAfterFin,
                            ack = (pkt.tcpSeq + 1L) and 0xFFFFFFFFL,
                            flags = TCP_ACK,
                            windowSize = 65535
                        )
                        writeTunPacket(ackPkt)
                    }
                    return
                }
                recentlyFinClosed.remove(queryKey, finState)
            }
            if (allowRateLimitedIcmp(lastRstReplyMs, rstReplyCount, MAX_RST_PER_SEC)) {
                PacketParser.buildIpv4TcpRstForOrphan(raw, pkt)?.let { rst ->
                    writeTunPacket(rst)
                }
            }
            return
        }

        if (pkt.payloadLength > 0) {
            val payload = raw.copyOfRange(pkt.payloadOffset, pkt.payloadOffset + pkt.payloadLength)
            existing.onClientData(payload, pkt.tcpSeq, pkt.isFin)
        } else if (pkt.isFin) {
            existing.onClientFin(pkt.tcpSeq)
        } else {
            existing.onClientEmptyAck(pkt.tcpSeq)
        }
    }

    private fun writeTunPacket(bytes: ByteArray) {
        val out = tunOutputStream ?: return
        synchronized(tunWriteLock) {
            runCatching {
                out.write(bytes)
                VpnRuntimeBus.recordRawRx(bytes.size.toLong())
            }
        }
    }

    /**
     * Ordered, deduplicated user-space TCP proxy with:
     * - Single serialized outbound Channel writer (prevents packet reordering!)
     * - Out-of-order segment reassembly buffer & retransmit trimming
     * - Proper FIN half-close (shutdownOutput) so responses complete
     * - Deferred upstream connect for TLS ClientHello SNI sniffing
     */
    private inner class TcpSession(
        val key: FlowKey,
        val clientIp: ByteArray,
        val clientPort: Int,
        val dstIp: ByteArray,
        val dstIpStr: String,
        val dstPort: Int,
        clientInitialSeq: Long
    ) {
        private val closed = AtomicBoolean(false)
        private val connecting = AtomicBoolean(false)
        private val stateLock = Any()
        private val createdAtMs = System.currentTimeMillis()

        private val serverSeq = AtomicLong((System.nanoTime() and 0x7FFFFFFFL))
        @Volatile
        private var clientNextSeq: Long = (clientInitialSeq + 1L) and 0xFFFFFFFFL
        private var synAckSeq: Long = 0L
        private var clientFinPending = false
        private val outOfOrder = TreeMap<Long, ByteArray> { a, b -> PacketParser.seqCompare(a, b) }
        private val bufferedBeforeConnect = ArrayList<ByteArray>()
        private var bufferedBeforeConnectBytes = 0
        private var expectedTlsHelloBytes = 0
        private var tlsHelloCompleteSignal: CompletableDeferred<Unit>? = null
        private val writeChannel = Channel<WriteCommand>(capacity = Channel.UNLIMITED)
        private val queuedWriteBytes = AtomicLong(0L)
        private val ctrlPktBuf = ByteArray(44)

        @Volatile
        private var upstreamStream: TunnelStream? = null
        @Volatile
        private var isProxyRoute: Boolean = true
        @Volatile
        private var workerJob: Job? = null
        @Volatile
        private var writerJob: Job? = null

        val isClosed: Boolean get() = closed.get()
        fun isStaleUnconnected(cutoffMs: Long): Boolean =
            !connecting.get() && upstreamStream == null && createdAtMs < cutoffMs

        fun onSyn() {
            val seq = serverSeq.getAndIncrement()
            synAckSeq = seq
            resendSynAck()
        }

        fun resendSynAck() {
            val ackNow = synchronized(stateLock) { clientNextSeq }
            val out = tunOutputStream ?: return
            synchronized(tunWriteLock) {
                val len = PacketParser.writeIpv4TcpSynAckWithMssInto(
                    out = ctrlPktBuf,
                    srcIp = dstIp,
                    srcPort = dstPort,
                    dstIp = clientIp,
                    dstPort = clientPort,
                    seq = synAckSeq,
                    ack = ackNow,
                    windowSize = 65535,
                    mss = TCP_MSS
                )
                runCatching {
                    out.write(ctrlPktBuf, 0, len)
                    VpnRuntimeBus.recordRawRx(len.toLong())
                }
            }
        }

        private fun writeControlPacket(seq: Long, ack: Long, flags: Int, windowSize: Int) {
            val out = tunOutputStream ?: return
            synchronized(tunWriteLock) {
                val len = PacketParser.writeIpv4TcpPacketInto(
                    out = ctrlPktBuf,
                    srcIp = dstIp,
                    srcPort = dstPort,
                    dstIp = clientIp,
                    dstPort = clientPort,
                    seq = seq,
                    ack = ack,
                    flags = flags,
                    windowSize = windowSize
                )
                runCatching {
                    out.write(ctrlPktBuf, 0, len)
                    VpnRuntimeBus.recordRawRx(len.toLong())
                }
            }
        }

        private fun sendCurrentAck(ack: Long, windowSize: Int) {
            val out = tunOutputStream ?: return
            synchronized(tunWriteLock) {
                val seqNow = serverSeq.get() and 0xFFFFFFFFL
                val len = PacketParser.writeIpv4TcpPacketInto(
                    out = ctrlPktBuf,
                    srcIp = dstIp,
                    srcPort = dstPort,
                    dstIp = clientIp,
                    dstPort = clientPort,
                    seq = seqNow,
                    ack = ack,
                    flags = TCP_ACK,
                    windowSize = windowSize
                )
                runCatching {
                    out.write(ctrlPktBuf, 0, len)
                    VpnRuntimeBus.recordRawRx(len.toLong())
                }
            }
        }

        fun onClientData(payload: ByteArray, seq: Long, hasFin: Boolean) {
            if (closed.get()) return
            var startConnect = false
            var waitSignal: CompletableDeferred<Unit>? = null
            var signalToComplete: CompletableDeferred<Unit>? = null
            val ackToSend: Long

            var deferredAck: Long? = null

            synchronized(stateLock) {
                val orderedChunks = ArrayList<ByteArray>(2)
                var shouldHalfClose = false
                var deferredHalfClose = false
                val cmp = PacketParser.seqCompare(seq, clientNextSeq)
                if (cmp < 0) {
                    // Retransmit or partial overlap: trim already-accepted prefix
                    val overlap = (clientNextSeq - seq) and 0xFFFFFFFFL
                    if (overlap >= payload.size.toLong()) {
                        deferredAck = clientNextSeq
                        if (hasFin && !clientFinPending) {
                            clientFinPending = true
                            clientNextSeq = (clientNextSeq + 1L) and 0xFFFFFFFFL
                            deferredAck = clientNextSeq
                            if (upstreamStream != null) {
                                deferredHalfClose = true
                            } else {
                                signalToComplete = tlsHelloCompleteSignal
                                tlsHelloCompleteSignal = null
                            }
                        }
                    } else {
                        val trimmed = payload.copyOfRange(overlap.toInt(), payload.size)
                        orderedChunks.add(trimmed)
                        clientNextSeq = (clientNextSeq + trimmed.size.toLong()) and 0xFFFFFFFFL
                    }
                } else if (cmp == 0) {
                    orderedChunks.add(payload)
                    clientNextSeq = (clientNextSeq + payload.size.toLong()) and 0xFFFFFFFFL
                } else {
                    // Out-of-order segment: buffer until missing bytes arrive (capped to prevent RAM bloat)
                    val existingOoo = outOfOrder[seq]
                    if (existingOoo != null) {
                        if (payload.size > existingOoo.size) {
                            outOfOrder[seq] = payload
                        }
                    } else if (outOfOrder.size < 32) {
                        outOfOrder[seq] = payload
                    }
                    deferredAck = clientNextSeq
                }

                if (deferredAck == null) {
                    // Drain any contiguous out-of-order segments now ready
                    while (outOfOrder.isNotEmpty()) {
                        val firstEntry = outOfOrder.firstEntry() ?: break
                        val entryCmp = PacketParser.seqCompare(firstEntry.key, clientNextSeq)
                        if (entryCmp > 0) break
                        outOfOrder.pollFirstEntry()
                        val data = firstEntry.value
                        val skip = if (entryCmp < 0) ((clientNextSeq - firstEntry.key) and 0xFFFFFFFFL).toInt() else 0
                        if (skip < data.size) {
                            val slice = if (skip == 0) data else data.copyOfRange(skip, data.size)
                            orderedChunks.add(slice)
                            clientNextSeq = (clientNextSeq + slice.size.toLong()) and 0xFFFFFFFFL
                        }
                    }

                    if (hasFin && !clientFinPending) {
                        clientFinPending = true
                        clientNextSeq = (clientNextSeq + 1L) and 0xFFFFFFFFL
                        shouldHalfClose = true
                    }
                    ackToSend = clientNextSeq

                    if (upstreamStream == null) {
                        for (c in orderedChunks) {
                            bufferedBeforeConnect.add(c)
                            bufferedBeforeConnectBytes += c.size
                        }
                        if (connecting.compareAndSet(false, true)) {
                            val first = orderedChunks.firstOrNull()
                            if (first != null) {
                                if (VpnRuntimeBus.vpnDnsSettings.sniffingEnabled) {
                                    val expectedLen = PacketParser.expectedTlsClientHelloLength(first)
                                    if (expectedLen > bufferedBeforeConnectBytes && !clientFinPending) {
                                        expectedTlsHelloBytes = expectedLen.coerceAtMost(MAX_CLIENT_HELLO_SNIFF_BYTES)
                                        val sig = CompletableDeferred<Unit>()
                                        tlsHelloCompleteSignal = sig
                                        waitSignal = sig
                                    }
                                }
                                startConnect = true
                            }
                        } else {
                            val sig = tlsHelloCompleteSignal
                            if (sig != null && (bufferedBeforeConnectBytes >= expectedTlsHelloBytes || clientFinPending)) {
                                tlsHelloCompleteSignal = null
                                signalToComplete = sig
                            }
                        }
                    } else {
                        // Enqueue inside stateLock so chunks can never overtake connectAndRelay's initialChunks
                        for (chunk in orderedChunks) {
                            queuedWriteBytes.addAndGet(chunk.size.toLong())
                            writeChannel.trySend(WriteCommand.Data(chunk))
                        }
                        if (shouldHalfClose) {
                            writeChannel.trySend(WriteCommand.HalfClose)
                        }
                    }
                } else {
                    if (deferredHalfClose) {
                        writeChannel.trySend(WriteCommand.HalfClose)
                    }
                    ackToSend = clientNextSeq
                }
            }

            signalToComplete?.complete(Unit)

            // Send ACK strictly outside stateLock to prevent lock-inversion with tunWriteLock
            sendAck(deferredAck ?: ackToSend)

            if (startConnect) {
                workerJob = scope.launch(relayDispatcher) {
                    connectAndRelay(waitSignal)
                }
            }
        }

        fun onClientEmptyAck(seq: Long) {
            if (closed.get()) return
            val expected = clientNextSeq
            if (PacketParser.seqCompare(seq, expected) == 0) return
            // Reply to TCP keep-alive probes (seq = expected - 1), zero-window probes, or ACK gaps
            sendAck(expected)
        }

        fun onClientFin(finSeq: Long) {
            if (closed.get()) return
            var signalToComplete: CompletableDeferred<Unit>? = null
            val ackVal: Long
            synchronized(stateLock) {
                if (PacketParser.seqCompare(finSeq, clientNextSeq) == 0 && !clientFinPending) {
                    clientFinPending = true
                    clientNextSeq = (clientNextSeq + 1L) and 0xFFFFFFFFL
                    if (upstreamStream != null) {
                        writeChannel.trySend(WriteCommand.HalfClose)
                    } else {
                        signalToComplete = tlsHelloCompleteSignal
                        tlsHelloCompleteSignal = null
                    }
                }
                ackVal = clientNextSeq
            }
            signalToComplete?.complete(Unit)
            sendAck(ackVal)
            if (!connecting.get()) {
                // Client closed before ever sending payload
                sendFin()
                close(asyncStreamClose = true)
            }
        }

        private fun advertisedWindow(): Int {
            val queued = queuedWriteBytes.get()
            return if (queued >= MAX_QUEUED_WRITE_BYTES) {
                0
            } else {
                (MAX_QUEUED_WRITE_BYTES - queued).coerceAtMost(65_535L).toInt()
            }
        }

        private fun sendAck(ack: Long) {
            sendCurrentAck(ack = ack, windowSize = advertisedWindow())
        }

        private fun buildClientHelloSnapshot(): ByteArray? {
            synchronized(stateLock) {
                if (bufferedBeforeConnect.isEmpty()) return null
                if (bufferedBeforeConnect.size == 1) return bufferedBeforeConnect[0]
                val total = bufferedBeforeConnectBytes.coerceAtMost(MAX_CLIENT_HELLO_SNIFF_BYTES)
                val combined = ByteArray(total)
                var pos = 0
                for (chunk in bufferedBeforeConnect) {
                    if (pos >= total) break
                    val copy = minOf(chunk.size, total - pos)
                    System.arraycopy(chunk, 0, combined, pos, copy)
                    pos += copy
                }
                return combined
            }
        }

        private suspend fun connectAndRelay(waitSignal: CompletableDeferred<Unit>?) {
            if (waitSignal != null) {
                withTimeoutOrNull(TLS_HELLO_WAIT_TIMEOUT_MS) {
                    waitSignal.await()
                }
                synchronized(stateLock) {
                    if (tlsHelloCompleteSignal === waitSignal) {
                        tlsHelloCompleteSignal = null
                    }
                }
            }
            if (closed.get()) return
            val dnsSettings = VpnRuntimeBus.vpnDnsSettings
            val helloBytes = if (dnsSettings.sniffingEnabled) buildClientHelloSnapshot() else null
            val helloInfo = if (helloBytes != null) {
                PacketParser.extractTlsClientHelloInfo(helloBytes)
            } else {
                PacketParser.TlsClientHelloInfo(null, false)
            }
            val sniHost = helloInfo.sni
            val httpHost = if (dnsSettings.sniffingEnabled && sniHost == null && helloBytes != null) {
                PacketParser.extractHttpHostHeader(helloBytes)
            } else {
                null
            }
            val hasEch = helloInfo.hasEch
            val sniffedHost = sniHost ?: httpHost

            // Reverse-DNS fallback is used only when sniffing yielded no host (shared CDNs rely on SNI/Host first)
            val mappedDomain = if (sniffedHost == null && dnsSettings.dnsMode != VpnDnsMode.OFF && dnsSettings.resolveViaServer) {
                val entry = dnsIpToDomain[dstIpStr]
                if (entry != null && entry.expiresAtMs > System.currentTimeMillis()) {
                    entry.domain
                } else {
                    if (entry != null) dnsIpToDomain.remove(dstIpStr, entry)
                    null
                }
            } else {
                null
            }

            val profile = activeProfile ?: run {
                closeWithRst()
                return
            }
            val targetHost = sniffedHost ?: mappedDomain ?: dstIpStr
            val match = VpnRuntimeBus.activeEngine.evaluateFast(
                rawInput = targetHost,
                port = dstPort,
                protocol = RouteProtocol.TCP
            )

            val ruleLabel = when {
                hasEch -> "${match.ruleName} (ECH)"
                httpHost != null -> "${match.ruleName} (HTTP)"
                mappedDomain != null -> "${match.ruleName} (rDNS)"
                else -> match.ruleName
            }
            val isBenchmarkIp = PacketParser.isBenchmarkIpv4(dstIp)
            if (match.action == RouteAction.PROXY && isBenchmarkIp && sniffedHost == null && mappedDomain == null) {
                VpnRuntimeBus.incBlockedFlow()
                if (VpnRuntimeBus.logSettings.enabled) {
                    val label = if (LocaleHelper.isRussian()) {
                        "Зарезервированный IP (RFC 2544)"
                    } else {
                        "Reserved IP (RFC 2544)"
                    }
                    VpnRuntimeBus.addLog(targetHost, dstIpStr, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, label, false)
                }
                closeWithRst()
                return
            }

            when (match.action) {
                RouteAction.BLOCK -> {
                    VpnRuntimeBus.incBlockedFlow()
                    VpnRuntimeBus.addLog(targetHost, dstIpStr, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, ruleLabel, sniffedHost != null)
                    closeWithRst()
                    return
                }
                RouteAction.DIRECT -> {
                    VpnRuntimeBus.incDirectFlow()
                }
                RouteAction.PROXY -> {
                    VpnRuntimeBus.incProxiedFlow()
                }
            }

            // When TLS ECH (0xFE0D) is present, outer SNI may be a cover host, so prefer dstIpStr
            // unless dstIp is an unroutable RFC 2544 Fake-IP. When Resolve Server is enabled, send the
            // domain name so the remote TrustTunnel server resolves it instead of using local/poisoned IPs.
            val primaryConnectHost = when {
                hasEch && !isBenchmarkIp -> dstIpStr
                dnsSettings.resolveViaServer || isBenchmarkIp -> targetHost
                else -> dstIpStr
            }
            val secondaryConnectHost = when {
                isBenchmarkIp -> primaryConnectHost
                primaryConnectHost == dstIpStr -> targetHost
                else -> dstIpStr
            }
            var usedAlternateFallback = false

            val disableIpv6 = VpnRuntimeBus.disableIpv6
            val stream = try {
                if (match.action == RouteAction.DIRECT) {
                    TrustTunnelProtocolClient.openDirectTcp(
                        dstHost = dstIpStr,
                        dstPort = dstPort,
                        protectSocket = ::protect,
                        ipv4Only = disableIpv6
                    )
                } else {
                    try {
                        TrustTunnelProtocolClient.openTcpTunnel(
                            profile = profile,
                            dstHost = primaryConnectHost,
                            dstPort = dstPort,
                            protectSocket = ::protect,
                            ipv4Only = disableIpv6
                        )
                    } catch (firstErr: Exception) {
                        val canRetryAlternate = secondaryConnectHost != primaryConnectHost &&
                            !closed.get() &&
                            TrustTunnelProtocolClient.isRetryableConnectError(firstErr)
                        if (canRetryAlternate) {
                            usedAlternateFallback = true
                            TrustTunnelProtocolClient.openTcpTunnel(
                                profile = profile,
                                dstHost = secondaryConnectHost,
                                dstPort = dstPort,
                                protectSocket = ::protect,
                                ipv4Only = disableIpv6
                            )
                        } else {
                            throw firstErr
                        }
                    }
                }
            } catch (e: Exception) {
                if (VpnRuntimeBus.logSettings.enabled) {
                    VpnRuntimeBus.addLog(
                        targetHost = targetHost,
                        dstIp = dstIpStr,
                        dstPort = dstPort,
                        protocol = RouteProtocol.TCP,
                        action = RouteAction.BLOCK,
                        matchedRule = "ERR: ${TrustTunnelProtocolClient.friendlyTlsError(e).take(96)}",
                        sniDetected = sniffedHost != null
                    )
                }
                closeWithRst()
                return
            }

            val finalRuleLabel = when {
                usedAlternateFallback && secondaryConnectHost == dstIpStr -> "$ruleLabel (IP)"
                usedAlternateFallback && hasEch -> "$ruleLabel (SNI)"
                else -> ruleLabel
            }
            VpnRuntimeBus.addLog(
                targetHost = targetHost,
                dstIp = dstIpStr,
                dstPort = dstPort,
                protocol = RouteProtocol.TCP,
                action = match.action,
                matchedRule = finalRuleLabel,
                sniDetected = sniffedHost != null
            )

            // Enqueue all buffered ClientHello / initial payload strictly in order INSIDE stateLock
            // before exposing upstreamStream so concurrent onClientData chunks can never overtake them.
            val isProxy = match.action != RouteAction.DIRECT
            isProxyRoute = isProxy
            var abortedBeforeBind = false
            synchronized(stateLock) {
                if (closed.get()) {
                    abortedBeforeBind = true
                } else {
                    for (chunk in bufferedBeforeConnect) {
                        queuedWriteBytes.addAndGet(chunk.size.toLong())
                        writeChannel.trySend(WriteCommand.Data(chunk))
                    }
                    bufferedBeforeConnect.clear()
                    bufferedBeforeConnectBytes = 0
                    if (clientFinPending) {
                        writeChannel.trySend(WriteCommand.HalfClose)
                    }
                    upstreamStream = stream
                }
            }
            if (abortedBeforeBind) {
                stream.close()
                return
            }

            // Start single serialized writer coroutine with coalesced flushing (fewer TLS frames & radio wakeups)
            writerJob = scope.launch(relayDispatcher) {
                try {
                    val out = stream.outputStream
                    for (firstCmd in writeChannel) {
                        var cmd: WriteCommand? = firstCmd
                        var pendingHalfClose = false
                        var writtenBytes = 0L
                        while (cmd != null) {
                            when (cmd) {
                                is WriteCommand.Data -> {
                                    out.write(cmd.bytes)
                                    writtenBytes += cmd.bytes.size
                                }
                                WriteCommand.HalfClose -> {
                                    pendingHalfClose = true
                                }
                            }
                            cmd = writeChannel.tryReceive().getOrNull()
                        }
                        if (writtenBytes > 0L) {
                            val prevQueued = queuedWriteBytes.getAndAdd(-writtenBytes)
                            val remaining = prevQueued - writtenBytes
                            if (remaining < 0L) queuedWriteBytes.set(0L)
                            out.flush()
                            if (prevQueued >= MAX_QUEUED_WRITE_BYTES && remaining < MAX_QUEUED_WRITE_BYTES) {
                                sendAck(synchronized(stateLock) { clientNextSeq })
                            }
                            if (isProxyRoute) {
                                VpnRuntimeBus.recordProxyTraffic(txDelta = writtenBytes)
                            } else {
                                VpnRuntimeBus.recordDirectTraffic(txDelta = writtenBytes)
                            }
                        }
                        if (pendingHalfClose) {
                            stream.shutdownOutput()
                        }
                    }
                } catch (_: Exception) {
                    closeWithRst()
                }
            }

            // Read upstream in 16 KB batches -> slice into MTU-safe 1360 B TCP segments with zero per-packet allocations
            val readBuf = ByteArray(16_384)
            val segBuf = ByteArray(1400)
            try {
                val input = stream.inputStream
                while (!closed.get() && running.get()) {
                    val n = input.read(readBuf)
                    if (n == -1) break
                    val out = tunOutputStream ?: break
                    val ackNow = clientNextSeq
                    val winNow = advertisedWindow()
                    var totalWireBytes = 0L
                    // Advance serverSeq inside tunWriteLock so concurrent ACKs never emit a future seq ahead of data
                    synchronized(tunWriteLock) {
                        val baseSeq = serverSeq.getAndAdd(n.toLong()) and 0xFFFFFFFFL
                        var off = 0
                        while (off < n) {
                            val chunk = minOf(TCP_MSS, n - off)
                            val isLast = (off + chunk) >= n
                            val pktLen = PacketParser.writeIpv4TcpPacketInto(
                                out = segBuf,
                                srcIp = dstIp,
                                srcPort = dstPort,
                                dstIp = clientIp,
                                dstPort = clientPort,
                                seq = (baseSeq + off.toLong()) and 0xFFFFFFFFL,
                                ack = ackNow,
                                flags = if (isLast) (TCP_ACK or TCP_PSH) else TCP_ACK,
                                payload = readBuf,
                                payloadOffset = off,
                                payloadLength = chunk,
                                windowSize = winNow
                            )
                            runCatching { out.write(segBuf, 0, pktLen) }
                            totalWireBytes += pktLen.toLong()
                            off += chunk
                        }
                        VpnRuntimeBus.recordRawRx(totalWireBytes)
                    }
                    if (isProxyRoute) {
                        VpnRuntimeBus.recordProxyTraffic(rxDelta = n.toLong())
                    } else {
                        VpnRuntimeBus.recordDirectTraffic(rxDelta = n.toLong())
                    }
                }
                sendFin()
            } catch (_: Exception) {
                closeWithRst()
            } finally {
                close()
            }
        }

        private fun sendFin() {
            if (closed.get()) return
            val ackNow = synchronized(stateLock) { clientNextSeq }
            val out = tunOutputStream ?: return
            val nextSeqAfterFin: Long
            synchronized(tunWriteLock) {
                val seqNow = serverSeq.getAndIncrement() and 0xFFFFFFFFL
                nextSeqAfterFin = (seqNow + 1L) and 0xFFFFFFFFL
                val len = PacketParser.writeIpv4TcpPacketInto(
                    out = ctrlPktBuf,
                    srcIp = dstIp,
                    srcPort = dstPort,
                    dstIp = clientIp,
                    dstPort = clientPort,
                    seq = seqNow,
                    ack = ackNow,
                    flags = TCP_FIN or TCP_ACK,
                    windowSize = 65535
                )
                runCatching {
                    out.write(ctrlPktBuf, 0, len)
                    VpnRuntimeBus.recordRawRx(len.toLong())
                }
            }
            val now = System.currentTimeMillis()
            val prevPrune = lastFinPruneMs.get()
            if (recentlyFinClosed.size >= MAX_RECENT_FIN_FLOWS &&
                now - prevPrune >= 2_000L &&
                lastFinPruneMs.compareAndSet(prevPrune, now)
            ) {
                recentlyFinClosed.entries.removeIf { it.value.expiresAtMs <= now }
                if (recentlyFinClosed.size >= MAX_RECENT_FIN_FLOWS) recentlyFinClosed.clear()
            }
            recentlyFinClosed[key] = FinClosedState(
                serverSeqAfterFin = nextSeqAfterFin,
                expiresAtMs = now + RECENT_FIN_GRACE_MS
            )
        }

        private fun closeWithRst() {
            if (closed.compareAndSet(false, true)) {
                val ackNow = synchronized(stateLock) { clientNextSeq }
                val out = tunOutputStream
                if (out != null) {
                    synchronized(tunWriteLock) {
                        val seqNow = serverSeq.get() and 0xFFFFFFFFL
                        val len = PacketParser.writeIpv4TcpPacketInto(
                            out = ctrlPktBuf,
                            srcIp = dstIp,
                            srcPort = dstPort,
                            dstIp = clientIp,
                            dstPort = clientPort,
                            seq = seqNow,
                            ack = ackNow,
                            flags = TCP_RST or TCP_ACK,
                            windowSize = 65535
                        )
                        runCatching {
                            out.write(ctrlPktBuf, 0, len)
                            VpnRuntimeBus.recordRawRx(len.toLong())
                        }
                    }
                }
                cleanup()
            }
        }

        fun close(asyncStreamClose: Boolean = false) {
            if (closed.compareAndSet(false, true)) {
                cleanup(asyncStreamClose)
            }
        }

        private fun cleanup(asyncStreamClose: Boolean = false) {
            writeChannel.close()
            writerJob?.cancel()
            workerJob?.cancel()
            val streamToClose = upstreamStream
            upstreamStream = null
            val pendingHelloSignal: CompletableDeferred<Unit>?
            synchronized(stateLock) {
                pendingHelloSignal = tlsHelloCompleteSignal
                tlsHelloCompleteSignal = null
                bufferedBeforeConnect.clear()
                bufferedBeforeConnectBytes = 0
                outOfOrder.clear()
            }
            pendingHelloSignal?.cancel()
            if (streamToClose != null) {
                if (asyncStreamClose) {
                    scope.launch { runCatching { streamToClose.close() } }
                } else {
                    runCatching { streamToClose.close() }
                }
            }
            tcpSessions.remove(key)
            VpnRuntimeBus.setActiveTcpFlows(tcpSessions.size)
        }
    }

    private sealed interface WriteCommand {
        class Data(val bytes: ByteArray) : WriteCommand
        data object HalfClose : WriteCommand
    }

    /**
     * Persistent TrustTunnel _udp2 multiplexer for all PROXY UDP traffic (WebRTC STUN/TURN/ICE/media).
     * Never falls back to direct UDP so the real client IP can never leak.
     */
    private inner class Udp2Multiplexer(private val profile: TrustTunnelProfile) {
        private val closed = AtomicBoolean(false)
        private val outQueue = Channel<ByteArray>(
            capacity = 256,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        @Volatile
        private var currentStream: TunnelStream? = null

        @Volatile
        private var readerJob: Job? = null

        @Volatile
        private var backoffUntilMs: Long = 0L

        @Volatile
        private var streamOpenedAtMs: Long = 0L

        private val writerJob: Job = scope.launch(relayDispatcher) {
            var backoffMs = 1_000L
            var lastErrorMsg: String? = null
            var lastErrorLogMs = 0L
            for (firstFrame in outQueue) {
                if (closed.get() || !running.get()) break
                var stream = currentStream
                if (stream == null || stream.isClosed) {
                    val now = System.currentTimeMillis()
                    if (now < backoffUntilMs) {
                        // Drop queued datagrams while backing off so radio & CPU aren't hammered
                        continue
                    }
                    stream = try {
                        val opened = TrustTunnelProtocolClient.openUdp2Tunnel(
                            profile = profile,
                            protectSocket = ::protect,
                            ipv4Only = VpnRuntimeBus.disableIpv6
                        )
                        currentStream = opened
                        streamOpenedAtMs = System.currentTimeMillis()
                        backoffUntilMs = 0L
                        lastErrorMsg = null
                        startReader(opened)
                        opened
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        val msg = e.message.orEmpty()
                        val errNow = System.currentTimeMillis()
                        if (VpnRuntimeBus.logSettings.enabled && (msg != lastErrorMsg || errNow - lastErrorLogMs >= UDP2_ERROR_LOG_THROTTLE_MS)) {
                            lastErrorMsg = msg
                            lastErrorLogMs = errNow
                            VpnRuntimeBus.addLog(
                                targetHost = "_udp2",
                                dstIp = profile.effectiveHost,
                                dstPort = profile.effectivePort,
                                protocol = RouteProtocol.UDP,
                                action = RouteAction.BLOCK,
                                matchedRule = "ERR UDP2: ${TrustTunnelProtocolClient.friendlyTlsError(e).take(90)}"
                            )
                        }
                        val nextDelay = when {
                            msg.contains("-> 400") || msg.contains("-> 403") ||
                                msg.contains("-> 404") || msg.contains("-> 405") ||
                                msg.contains("-> 501") -> UDP2_MAX_BACKOFF_MS
                            msg.contains("-> 407") -> 60_000L
                            else -> backoffMs
                        }
                        backoffUntilMs = errNow + nextDelay
                        backoffMs = (backoffMs * 2L).coerceAtMost(UDP2_MAX_BACKOFF_MS)
                        continue
                    }
                }
                try {
                    val out = stream.outputStream
                    var frame: ByteArray? = firstFrame
                    while (frame != null) {
                        out.write(frame)
                        frame = outQueue.tryReceive().getOrNull()
                    }
                    out.flush()
                } catch (_: Exception) {
                    val livedMs = System.currentTimeMillis() - streamOpenedAtMs
                    if (livedMs < 10_000L) {
                        backoffUntilMs = System.currentTimeMillis() + backoffMs
                        backoffMs = (backoffMs * 2L).coerceAtMost(UDP2_MAX_BACKOFF_MS)
                    } else {
                        backoffMs = 1_000L
                    }
                    runCatching { stream.close() }
                    if (currentStream === stream) currentStream = null
                    readerJob?.cancel()
                }
            }
        }

        private fun isAllZero(bytes: ByteArray): Boolean {
            for (b in bytes) {
                if (b != 0.toByte()) return false
            }
            return true
        }

        private fun startReader(stream: TunnelStream) {
            readerJob?.cancel()
            readerJob = scope.launch(relayDispatcher) {
                val dis = DataInputStream(stream.inputStream)
                try {
                    while (!closed.get() && running.get() && !stream.isClosed) {
                        val frame = TrustTunnelProtocolClient.decodeUdp2Frame(dis) ?: break
                        val srcIp = frame.srcIpv4 ?: continue
                        val rawDst = frame.dstIpv4
                        val dstIp = if (rawDst == null || isAllZero(rawDst)) {
                            TUN_CLIENT_IPV4
                        } else {
                            rawDst
                        }
                        if (frame.payload.size <= 1372) {
                            val replyPkt = PacketParser.buildIpv4UdpPacket(
                                srcIp = srcIp,
                                srcPort = frame.srcPort,
                                dstIp = dstIp,
                                dstPort = frame.dstPort,
                                payload = frame.payload,
                                payloadLength = frame.payload.size
                            )
                            writeTunPacket(replyPkt)
                            VpnRuntimeBus.recordProxyTraffic(rxDelta = frame.payload.size.toLong())
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!closed.get() && running.get() && VpnRuntimeBus.logSettings.enabled) {
                        VpnRuntimeBus.addLog(
                            targetHost = "_udp2",
                            dstIp = profile.effectiveHost,
                            dstPort = profile.effectivePort,
                            protocol = RouteProtocol.UDP,
                            action = RouteAction.BLOCK,
                            matchedRule = "ERR UDP2 RX: ${TrustTunnelProtocolClient.friendlyTlsError(e).take(84)}"
                        )
                    }
                } finally {
                    val livedMs = System.currentTimeMillis() - streamOpenedAtMs
                    if (!closed.get() && livedMs < 3_000L && backoffUntilMs == 0L) {
                        backoffUntilMs = System.currentTimeMillis() + 1_500L
                    }
                    runCatching { stream.close() }
                    if (currentStream === stream) currentStream = null
                }
            }
        }

        fun send(
            srcIp: ByteArray,
            srcPort: Int,
            dstIp: ByteArray,
            dstPort: Int,
            payload: ByteArray
        ) {
            if (closed.get() || !running.get()) return
            if (currentStream == null && System.currentTimeMillis() < backoffUntilMs) return
            val encoded = TrustTunnelProtocolClient.encodeUdp2Frame(
                srcIp = srcIp,
                srcPort = srcPort,
                dstIp = dstIp,
                dstPort = dstPort,
                payload = payload
            )
            outQueue.trySend(encoded)
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                outQueue.close()
                writerJob.cancel()
                readerJob?.cancel()
                runCatching { currentStream?.close() }
                currentStream = null
            }
        }
    }

    private inner class UdpSession(
        val key: FlowKey,
        val clientIp: ByteArray,
        val clientPort: Int,
        val dstIp: ByteArray,
        val dstPort: Int
    ) {
        private var socket: DatagramSocket? = null
        private val closed = AtomicBoolean(false)
        private val targetAddr: InetAddress = InetAddress.getByAddress(dstIp)
        private val sendQueue = Channel<ByteArray>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        private var senderJob: Job? = null

        fun startAndSend(firstPayload: ByteArray) {
            scope.launch(relayDispatcher) {
                try {
                    val ds = DatagramSocket()
                    protect(ds)
                    ds.soTimeout = 60_000
                    socket = ds
                    ds.send(DatagramPacket(firstPayload, firstPayload.size, targetAddr, dstPort))
                    VpnRuntimeBus.recordDirectTraffic(txDelta = firstPayload.size.toLong())

                    senderJob = scope.launch(relayDispatcher) {
                        for (payload in sendQueue) {
                            if (closed.get() || !running.get()) break
                            runCatching {
                                ds.send(DatagramPacket(payload, payload.size, targetAddr, dstPort))
                                VpnRuntimeBus.recordDirectTraffic(txDelta = payload.size.toLong())
                            }
                        }
                    }

                    val recvBuf = ByteArray(2048)
                    val resp = DatagramPacket(recvBuf, recvBuf.size)
                    while (!closed.get() && running.get()) {
                        ds.receive(resp)
                        if (resp.length <= 1372) {
                            val replyPkt = PacketParser.buildIpv4UdpPacket(
                                srcIp = dstIp,
                                srcPort = dstPort,
                                dstIp = clientIp,
                                dstPort = clientPort,
                                payload = resp.data,
                                payloadLength = resp.length
                            )
                            writeTunPacket(replyPkt)
                            VpnRuntimeBus.recordDirectTraffic(rxDelta = resp.length.toLong())
                        }
                    }
                } catch (_: Exception) {
                    // Timeout or closed
                } finally {
                    close()
                }
            }
        }

        fun send(payload: ByteArray) {
            if (!closed.get()) {
                sendQueue.trySend(payload)
            }
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                sendQueue.close()
                senderJob?.cancel()
                senderJob = null
                runCatching { socket?.close() }
                socket = null
                udpSessions.remove(key)
                VpnRuntimeBus.setActiveUdpFlows(udpSessions.size + proxiedUdpFlows.size)
            }
        }
    }

    private fun ensureNotificationChannel() {
        val nm = cachedNotificationManager ?: getSystemService(NotificationManager::class.java).also {
            cachedNotificationManager = it
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val lCtx = getLocalizedContext()
            val channel = NotificationChannel(
                CHANNEL_ID,
                lCtx.getString(R.string.notif_channel_vpn_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = lCtx.getString(R.string.notif_channel_vpn_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        text: String,
        title: String? = null,
        bigText: String? = null
    ): Notification {
        val lCtx = getLocalizedContext()
        val openIntent = cachedOpenIntent ?: PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        ).also { cachedOpenIntent = it }
        val stopIntent = cachedStopIntent ?: PendingIntent.getService(
            this,
            1,
            Intent(this, TrustTunnelVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        ).also { cachedStopIntent = it }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title ?: lCtx.getString(R.string.notif_channel_vpn_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(0, lCtx.getString(R.string.action_disconnect), stopIntent)

        if (!bigText.isNullOrBlank()) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
        }
        return builder.build()
    }

    private fun updateNotification(text: String, title: String? = null, bigText: String? = null) {
        val nm = cachedNotificationManager ?: getSystemService(NotificationManager::class.java).also {
            cachedNotificationManager = it
        }
        nm.notify(NOTIFICATION_ID, buildNotification(text = text, title = title, bigText = bigText))
    }

    companion object {
        const val ACTION_START = "com.example.vpn.ACTION_START"
        const val ACTION_STOP = "com.example.vpn.ACTION_STOP"
        private const val CHANNEL_ID = "trustroute_vpn_channel"
        private const val NOTIFICATION_ID = 4201
        private const val SPEED_TICK_INTERVAL_UI_MS = 2_000L
        private const val SPEED_TICK_INTERVAL_BG_MS = 5_000L
        private const val IDLE_COALESCE_MS = 1_000L
        private const val MAX_DNS_CACHE_ENTRIES = 512
        private const val DNS_TYPE_AAAA = 28
        private const val MAX_TCP_SESSIONS = 256
        private const val MAX_RECENT_FIN_FLOWS = 128
        private const val RECENT_FIN_GRACE_MS = 5_000L
        private const val MAX_UDP_SESSIONS = 192
        private const val MAX_QUEUED_WRITE_BYTES = 256L * 1024L
        private const val UNCONNECTED_TCP_TIMEOUT_MS = 15_000L
        private const val MAX_CLIENT_HELLO_SNIFF_BYTES = 8_192
        private const val TLS_HELLO_WAIT_TIMEOUT_MS = 150L
        private const val TCP_MSS = 1360
        private const val MAX_ICMP_PER_SEC = 120
        private const val MAX_RST_PER_SEC = 20
        private const val UDP2_MAX_BACKOFF_MS = 5 * 60 * 1000L
        private const val UDP2_ERROR_LOG_THROTTLE_MS = 60_000L
        private val TUN_CLIENT_IPV4 = byteArrayOf(10, 233.toByte(), 233.toByte(), 1)

        internal fun filterSystemIpv4Dns(addresses: List<InetAddress>, maxCount: Int = 2): List<ByteArray> {
            val result = ArrayList<ByteArray>(maxCount)
            for (addr in addresses) {
                if (result.size >= maxCount) break
                if (addr !is Inet4Address) continue
                val b = addr.address
                if (b.size != 4) continue
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                val b2 = b[2].toInt() and 0xFF
                // Exclude unspecified (0.*), loopback (127.*), and our own TUN subnet (10.233.233.*)
                if (b0 == 0 || b0 == 127) continue
                if (b0 == 10 && b1 == 233 && b2 == 233) continue
                if (result.none { it.contentEquals(b) }) {
                    result.add(b)
                }
            }
            return result
        }

        internal suspend fun restoreRuntimeFromStorage(context: Context): TrustTunnelProfile? = runCatching {
            val prefs = context.getSharedPreferences("trustroute_prefs", Context.MODE_PRIVATE)
            LocaleHelper.currentLanguage = com.example.AppLanguage.fromCode(
                prefs.getString("app_language", com.example.AppLanguage.SYSTEM.code)
            )
            VpnRuntimeBus.disableIpv6 = prefs.getBoolean("disable_ipv6", false)
            val dnsModeName = prefs.getString("vpn_dns_mode", null)
            VpnRuntimeBus.vpnDnsSettings = VpnDnsSettings(
                dnsMode = VpnDnsMode.entries.firstOrNull { it.name == dnsModeName } ?: VpnDnsMode.AUTO,
                customDnsServer = prefs.getString("vpn_dns_custom_server", "") ?: "",
                sniffingEnabled = prefs.getBoolean("vpn_sniffing_enabled", true),
                resolveViaServer = prefs.getBoolean("vpn_resolve_via_server", true)
            )
            VpnRuntimeBus.proxyConfig = LocalProxyConfig(
                socksPort = prefs.getInt("proxy_socks_port", 10808),
                httpPort = prefs.getInt("proxy_http_port", 10809),
                allowLan = prefs.getBoolean("proxy_allow_lan", false)
            )
            val levelName = prefs.getString("log_level", null)
            VpnRuntimeBus.applyLogSettings(
                LogSettings(
                    enabled = prefs.getBoolean("log_enabled", true),
                    level = LogLevel.entries.firstOrNull { it.name == levelName } ?: LogLevel.ALL,
                    logDns = prefs.getBoolean("log_dns", true),
                    maxEntries = prefs.getInt("log_max_entries", 250),
                    showSpeedInNotification = prefs.getBoolean("notif_show_speed", true)
                )
            )
            val db = AppDatabase.getInstance(context)
            val profiles = db.tunnelProfileDao().getAll()
            val active = (profiles.firstOrNull { it.isActive } ?: profiles.firstOrNull())?.toDomain()
                ?: return@runCatching null
            VpnRuntimeBus.activeProfile = active
            if (VpnRuntimeBus.activeEngine.stats.compiledRules == 0) {
                val rules = db.routingRuleDao().getAll().map { it.toDomain() }
                if (rules.isNotEmpty()) {
                    val repo = com.example.data.GeoAssetRepository(context, db.geoAssetMetaDao())
                    val strategyName = prefs.getString("domain_strategy", null)
                    val defaultActionName = prefs.getString("default_action", null)
                    val strategy = com.example.engine.DomainStrategy.entries
                        .firstOrNull { it.name == strategyName }
                        ?: com.example.engine.DomainStrategy.IP_IF_NON_MATCH
                    val defaultAction = RouteAction.entries
                        .firstOrNull { it.name == defaultActionName }
                        ?: RouteAction.PROXY
                    VpnRuntimeBus.activeEngine = com.example.engine.RoutingEngine(
                        rules = rules,
                        geoIpDb = repo.loadGeoIpFromDisk(),
                        geoSiteDb = repo.loadGeoSiteFromDisk(),
                        domainStrategy = strategy,
                        defaultAction = defaultAction
                    )
                }
            }
            active
        }.getOrNull()

        fun start(context: Context) {
            val intent = Intent(context, TrustTunnelVpnService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TrustTunnelVpnService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
