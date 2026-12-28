package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.AppLanguage
import com.example.LocaleHelper
import com.example.MainActivity
import com.example.R
import com.example.engine.IpParser
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service exposing local SOCKS5 (RFC 1928) and HTTP/HTTPS CONNECT proxies
 * backed by the TrustTunnel protocol client and GeoIP/GeoSite RoutingEngine.
 * Runs without creating an Android TUN interface or requiring VPN permission.
 */
class LocalProxyService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val relayDispatcher = Dispatchers.IO.limitedParallelism(384)
    private val running = AtomicBoolean(false)
    private var socksServer: ServerSocket? = null
    private var httpServer: ServerSocket? = null
    private var acceptSocksJob: Job? = null
    private var acceptHttpJob: Job? = null
    private var speedJob: Job? = null
    private var recoveryJob: Job? = null
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()
    private val activeCount = AtomicInteger(0)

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
    private var activeProfile: TrustTunnelProfile? = null

    @Volatile
    private var udp2Relay: LocalProxyUdp2Relay? = null
    private val udp2RelayLock = Any()
    private val domainIpv4RetryCache = ConcurrentHashMap<String, CachedIpv4Fallback>()

    private data class CachedIpv4Fallback(
        val ipv4: String?,
        val expiresAtMs: Long
    )

    private fun getOrCreateUdp2Relay(profile: TrustTunnelProfile): LocalProxyUdp2Relay {
        udp2Relay?.let { return it }
        return synchronized(udp2RelayLock) {
            udp2Relay ?: LocalProxyUdp2Relay(
                scope = scope,
                dispatcher = relayDispatcher,
                isRunning = { running.get() },
                profile = profile
            ).also { udp2Relay = it }
        }
    }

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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                recoveryJob?.cancel()
                recoveryJob = null
                stopProxy()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val lCtx = getLocalizedContext()
                val profile = VpnRuntimeBus.activeProfile
                if (profile != null) {
                    recoveryJob?.cancel()
                    recoveryJob = null
                    startProxy(profile, VpnRuntimeBus.proxyConfig)
                } else {
                    recoveryJob?.cancel()
                    recoveryJob = scope.launch {
                        val recovered = TrustTunnelVpnService.restoreRuntimeFromStorage(applicationContext)
                        if (!isActive) return@launch
                        if (recovered != null) {
                            startProxy(recovered, VpnRuntimeBus.proxyConfig)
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

    private fun startProxy(profile: TrustTunnelProfile, config: LocalProxyConfig) {
        if (running.get()) stopProxy()
        val lCtx = getLocalizedContext()
        activeProfile = profile
        VpnRuntimeBus.resetStats()
        VpnRuntimeBus.setConnectionState(
            VpnConnectionState.Connecting(profile.name, OperatingMode.LOCAL_PROXY)
        )
        ensureNotificationChannel()
        val initNotif = buildNotification(lCtx.getString(R.string.notif_connecting, profile.name))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, initNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, initNotif)
        }

        try {
            val bindAddr = InetAddress.getByName(config.bindHost)
            val sSock = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, config.socksPort), 64)
            }
            val hSock = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, config.httpPort), 64)
            }
            socksServer = sSock
            httpServer = hSock
            running.set(true)
            registerScreenReceiver()

            val endpointSummary = "SOCKS5 ${config.socksPort} · HTTP ${config.httpPort}"
            VpnRuntimeBus.setConnectionState(
                VpnConnectionState.Connected(
                    profileName = profile.name,
                    endpoint = "${profile.effectiveHost}:${profile.effectivePort}",
                    connectedSinceMs = System.currentTimeMillis(),
                    mode = OperatingMode.LOCAL_PROXY,
                    socksEndpoint = config.socksEndpoint,
                    httpEndpoint = config.httpEndpoint
                )
            )
            if (VpnRuntimeBus.logSettings.showSpeedInNotification) {
                postSpeedNotification(lCtx, endpointSummary, VpnRuntimeBus.trafficStats.value, forceZero = true)
            } else {
                updateNotification(lCtx.getString(R.string.notif_connected_proxy, endpointSummary))
            }

            acceptSocksJob = scope.launch { acceptLoop(sSock, isSocks5 = true) }
            acceptHttpJob = scope.launch { acceptLoop(hSock, isSocks5 = false) }
            startSpeedTicker(endpointSummary)
        } catch (e: Exception) {
            VpnRuntimeBus.setConnectionState(
                VpnConnectionState.Error(e.message ?: lCtx.getString(R.string.err_proxy_start))
            )
            stopProxy()
            stopSelf()
        }
    }

    private fun postSpeedNotification(
        lCtx: Context,
        endpointSummary: String,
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
        val title = lCtx.getString(R.string.notif_connected_proxy, endpointSummary)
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

    private fun startSpeedTicker(endpointSummary: String) {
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
                                postSpeedNotification(lCtx, endpointSummary, VpnRuntimeBus.trafficStats.value, forceZero = true)
                                lastNotifKind = 1
                            }
                        } else if (lastNotifKind != 0 || localeChanged) {
                            lastNotifTitle = null
                            lastNotifText = null
                            lastNotifBigText = null
                            updateNotification(
                                title = lCtx.getString(R.string.notif_channel_proxy_name),
                                text = lCtx.getString(R.string.notif_connected_proxy, endpointSummary)
                            )
                            lastNotifKind = 0
                        }
                        VpnRuntimeBus.awaitWakeOnly()
                        ticksSincePmCheck = 10
                        continue
                    }

                    val stats = VpnRuntimeBus.tickSpeedAndPublish()
                    val lCtx = getLocalizedContext()
                    if (showSpeed) {
                        if (stats.hasActiveSpeed) {
                            postSpeedNotification(lCtx, endpointSummary, stats, forceZero = false)
                            lastNotifKind = 2
                            delay(SPEED_TICK_INTERVAL_MS)
                        } else {
                            if (lastNotifKind != 1 || localeChanged) {
                                postSpeedNotification(lCtx, endpointSummary, stats, forceZero = true)
                                lastNotifKind = 1
                            }
                            VpnRuntimeBus.awaitActivity()
                            delay(IDLE_COALESCE_MS)
                        }
                    } else {
                        if (lastNotifKind != 0 || localeChanged) {
                            lastNotifTitle = null
                            lastNotifText = null
                            lastNotifBigText = null
                            updateNotification(
                                title = lCtx.getString(R.string.notif_channel_proxy_name),
                                text = lCtx.getString(R.string.notif_connected_proxy, endpointSummary)
                            )
                            lastNotifKind = 0
                        }
                        VpnRuntimeBus.awaitActivity()
                        delay(IDLE_COALESCE_MS)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    delay(SPEED_TICK_INTERVAL_MS)
                }
            }
        }
    }

    private fun stopProxy() {
        running.set(false)
        unregisterScreenReceiver()
        speedJob?.cancel()
        speedJob = null
        acceptSocksJob?.cancel()
        acceptHttpJob?.cancel()
        acceptSocksJob = null
        acceptHttpJob = null
        runCatching { socksServer?.close() }
        runCatching { httpServer?.close() }
        socksServer = null
        httpServer = null
        activeClients.forEach { runCatching { it.close() } }
        activeClients.clear()
        synchronized(udp2RelayLock) {
            udp2Relay?.close()
            udp2Relay = null
        }
        Http2ConnectionPool.closeScope("proxy")
        domainIpv4RetryCache.clear()
        activeCount.set(0)
        VpnRuntimeBus.setActiveTcpFlows(0)
        lastNotifTitle = null
        lastNotifText = null
        lastNotifBigText = null
        if (VpnRuntimeBus.connectionState.value !is VpnConnectionState.Error) {
            VpnRuntimeBus.setConnectionState(VpnConnectionState.Disconnected)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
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
        stopProxy()
        scope.cancel()
        super.onDestroy()
    }

    private fun acceptLoop(server: ServerSocket, isSocks5: Boolean) {
        while (running.get() && scope.isActive && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            if (activeCount.get() >= MAX_ACTIVE_CLIENTS) {
                runCatching { client.close() }
                continue
            }
            activeClients.add(client)
            VpnRuntimeBus.setActiveTcpFlows(activeCount.incrementAndGet())
            scope.launch(relayDispatcher) {
                try {
                    client.tcpNoDelay = true
                    client.soTimeout = HANDSHAKE_TIMEOUT_MS
                    if (isSocks5) handleSocks5Client(client) else handleHttpProxyClient(client)
                } catch (_: Exception) {
                    // Client disconnected or handshake failed
                } finally {
                    runCatching { client.close() }
                    activeClients.remove(client)
                    VpnRuntimeBus.setActiveTcpFlows(activeCount.decrementAndGet())
                }
            }
        }
    }

    private fun handleSocks5Client(client: Socket) {
        val profile = activeProfile ?: return
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()

        // Greeting: [VER=5][NMETHODS][METHODS...]
        val ver = input.readUnsignedByte()
        if (ver != 5) return
        val nMethods = input.readUnsignedByte()
        val methods = ByteArray(nMethods)
        input.readFully(methods)
        if (!methods.contains(0.toByte())) {
            output.write(byteArrayOf(5, 0xFF.toByte()))
            output.flush()
            return
        }
        output.write(byteArrayOf(5, 0x00))
        output.flush()

        // Request: [VER=5][CMD][RSV][ATYP][DST.ADDR][DST.PORT]
        val reqVer = input.readUnsignedByte()
        val cmd = input.readUnsignedByte()
        input.readUnsignedByte() // RSV
        val atyp = input.readUnsignedByte()
        if (reqVer != 5) return

        val rawTargetHost = when (atyp) {
            0x01 -> { // IPv4
                val b = ByteArray(4)
                input.readFully(b)
                InetAddress.getByAddress(b).hostAddress ?: return
            }
            0x03 -> { // Domain
                val len = input.readUnsignedByte()
                val b = ByteArray(len)
                input.readFully(b)
                String(b, StandardCharsets.US_ASCII)
            }
            0x04 -> { // IPv6
                val b = ByteArray(16)
                input.readFully(b)
                InetAddress.getByAddress(b).hostAddress ?: return
            }
            else -> {
                sendSocks5Reply(output, 0x08) // Address type not supported
                return
            }
        }
        val targetHost = TrustTunnelProtocolClient.normalizeConnectHost(rawTargetHost)
        val dstPort = input.readUnsignedShort()

        if (cmd == 0x03) { // RFC 1928 UDP ASSOCIATE (AdGuard DNS-over-UDP, DoQ:853, QUIC:443, WebRTC)
            handleSocks5UdpAssociate(
                client = client,
                output = output,
                requestedClientHost = targetHost,
                profile = profile,
                scope = scope,
                dispatcher = relayDispatcher,
                isRunning = { running.get() },
                udp2RelayProvider = { getOrCreateUdp2Relay(profile) }
            )
            return
        }

        if (cmd != 0x01) { // Only TCP CONNECT and UDP ASSOCIATE supported
            sendSocks5Reply(output, 0x07)
            return
        }

        connectAndRelayTcp(
            client = client,
            profile = profile,
            initialTargetHost = targetHost,
            dstPort = dstPort,
            protocolTag = "SOCKS5",
            sendSuccess = { sendSocks5Reply(output, 0x00) },
            sendBlocked = { sendSocks5Reply(output, 0x02) },
            sendUnreachable = { sendSocks5Reply(output, 0x04) },
            sendFailure = { sendSocks5Reply(output, 0x05) }
        )
    }

    private data class SniffedClientHead(
        val bufferedBytes: ByteArray,
        val sniHost: String?,
        val httpHost: String?,
        val hasEch: Boolean
    )

    private fun shouldSniffIpTarget(host: String, port: Int): Boolean {
        if (!VpnRuntimeBus.vpnDnsSettings.sniffingEnabled) return false
        if (IpParser.parseIpBytes(host) == null) return false
        // Skip well-known server-speaks-first plaintext protocols
        return port != 22 && port != 25 && port != 110 && port != 143 && port != 587 && port != 465
    }

    private fun peekInitialClientHost(client: Socket, maxBytes: Int = 4_096, timeoutMs: Int = 150): SniffedClientHead {
        val prevTimeout = runCatching { client.soTimeout }.getOrDefault(HANDSHAKE_TIMEOUT_MS)
        val out = ByteArrayOutputStream(512)
        var sniHost: String? = null
        var httpHost: String? = null
        var hasEch = false
        try {
            client.soTimeout = timeoutMs
            val input = client.getInputStream()
            val chunk = ByteArray(1_024)
            while (out.size() < maxBytes) {
                val n = input.read(chunk)
                if (n <= 0) break
                out.write(chunk, 0, n)
                val data = out.toByteArray()
                val first = data[0].toInt() and 0xFF
                if (first == 0x16) {
                    val info = PacketParser.extractTlsClientHelloInfo(data)
                    sniHost = info.sni
                    hasEch = info.hasEch
                    if (sniHost != null) break
                    // Stop waiting once the full TLS handshake record has arrived
                    if (data.size >= 5) {
                        val recLen = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
                        if (data.size >= 5 + recLen) break
                    }
                } else if (first in 'A'.code..'Z'.code) {
                    httpHost = PacketParser.extractHttpHostHeader(data)
                    if (httpHost != null) break
                    if (data.size >= 4) {
                        var hasEnd = false
                        for (i in 0..data.size - 4) {
                            if (data[i] == '\r'.code.toByte() && data[i + 1] == '\n'.code.toByte() &&
                                data[i + 2] == '\r'.code.toByte() && data[i + 3] == '\n'.code.toByte()
                            ) {
                                hasEnd = true
                                break
                            }
                        }
                        if (hasEnd) break
                    }
                } else {
                    // Binary / non-TLS / non-HTTP protocol: return immediately without waiting
                    break
                }
            }
        } catch (_: SocketTimeoutException) {
            // Client waited for server or sent nothing within peek window
        } catch (_: Exception) {
            // Closed
        } finally {
            runCatching { client.soTimeout = prevTimeout }
        }
        return SniffedClientHead(
            bufferedBytes = out.toByteArray(),
            sniHost = sniHost,
            httpHost = httpHost,
            hasEch = hasEch
        )
    }

    private fun connectAndRelayTcp(
        client: Socket,
        profile: TrustTunnelProfile,
        initialTargetHost: String,
        dstPort: Int,
        protocolTag: String,
        sendSuccess: () -> Unit,
        sendBlocked: () -> Unit,
        sendUnreachable: () -> Unit,
        sendFailure: () -> Unit
    ) {
        val disableIpv6 = VpnRuntimeBus.disableIpv6
        val isIpv6Target = TrustTunnelProtocolClient.isIpv6Literal(initialTargetHost)
        if (disableIpv6 && isIpv6Target) {
            VpnRuntimeBus.incBlockedFlow()
            if (VpnRuntimeBus.logSettings.enabled) {
                val label = if (LocaleHelper.isRussian()) "IPv6 отключён ($protocolTag)" else "IPv6 disabled ($protocolTag)"
                VpnRuntimeBus.addLog(initialTargetHost, initialTargetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, label)
            }
            sendUnreachable()
            return
        }

        val doSniff = shouldSniffIpTarget(initialTargetHost, dstPort)
        val dnsSettings = VpnRuntimeBus.vpnDnsSettings
        val isBenchmarkIp = PacketParser.isBenchmarkIpv4Host(initialTargetHost)
        var effectiveHost = initialTargetHost
        var sniffedHost: String? = null
        var hasEch = false
        var bufferedBytes = EMPTY_BYTES
        var successSent = false

        if (doSniff) {
            // Acknowledge local SOCKS5/HTTP CONNECT so the client emits its TLS ClientHello or HTTP request
            sendSuccess()
            successSent = true
            val head = peekInitialClientHost(client)
            bufferedBytes = head.bufferedBytes
            sniffedHost = head.sniHost ?: head.httpHost
            hasEch = head.hasEch
            if (sniffedHost != null) {
                effectiveHost = sniffedHost
            }
        }

        val match = VpnRuntimeBus.activeEngine.evaluateFast(
            rawInput = effectiveHost,
            port = dstPort,
            protocol = RouteProtocol.TCP
        )
        val ruleLabel = when {
            hasEch && sniffedHost != null -> "${match.ruleName} ($protocolTag ECH)"
            sniffedHost != null -> "${match.ruleName} ($protocolTag SNI)"
            else -> "${match.ruleName} ($protocolTag)"
        }

        if (match.action == RouteAction.BLOCK) {
            VpnRuntimeBus.incBlockedFlow()
            VpnRuntimeBus.addLog(effectiveHost, initialTargetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, ruleLabel, sniffedHost != null)
            if (!successSent) sendBlocked()
            return
        }

        if (match.action == RouteAction.PROXY && isBenchmarkIp && sniffedHost == null) {
            VpnRuntimeBus.incBlockedFlow()
            if (VpnRuntimeBus.logSettings.enabled) {
                val label = if (LocaleHelper.isRussian()) {
                    "Зарезервированный IP (RFC 2544)"
                } else {
                    "Reserved IP (RFC 2544)"
                }
                VpnRuntimeBus.addLog(initialTargetHost, initialTargetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, label)
            }
            if (!successSent) sendUnreachable()
            return
        }

        // Prefer sniffed domain for TrustTunnel CONNECT when resolveViaServer is on or when IP is Fake-IP (198.18.0.0/15)
        val primaryProxyHost = when {
            hasEch && !isBenchmarkIp -> initialTargetHost
            (dnsSettings.resolveViaServer || isBenchmarkIp) && sniffedHost != null -> sniffedHost
            else -> initialTargetHost
        }
        val secondaryProxyHost = when {
            isBenchmarkIp -> primaryProxyHost
            primaryProxyHost == initialTargetHost -> effectiveHost
            else -> initialTargetHost
        }

        var usedIpFallback = false
        val upstream = try {
            if (match.action == RouteAction.DIRECT) {
                val directTarget = if (isBenchmarkIp && sniffedHost != null) sniffedHost else initialTargetHost
                TrustTunnelProtocolClient.openDirectTcp(directTarget, dstPort, ipv4Only = disableIpv6)
            } else {
                val (stream, didFallbackIp) = openProxyTunnelWithRetry(
                    profile = profile,
                    primaryHost = primaryProxyHost,
                    secondaryHost = secondaryProxyHost,
                    dstPort = dstPort,
                    disableIpv6 = disableIpv6
                )
                usedIpFallback = didFallbackIp
                stream
            }
        } catch (e: Exception) {
            val isIpv6Rst = isIpv6Target && TrustTunnelProtocolClient.isRstStreamError(e)
            if (VpnRuntimeBus.logSettings.enabled) {
                val errText = if (isIpv6Rst) {
                    if (LocaleHelper.isRussian()) "IPv6 отклонён сервером (HTTP/2 RST_STREAM)"
                    else "IPv6 rejected by endpoint (HTTP/2 RST_STREAM)"
                } else {
                    TrustTunnelProtocolClient.friendlyTlsError(e).take(90)
                }
                VpnRuntimeBus.addLog(
                    effectiveHost,
                    initialTargetHost,
                    dstPort,
                    RouteProtocol.TCP,
                    RouteAction.BLOCK,
                    "ERR: $errText",
                    sniffedHost != null
                )
            }
            if (!successSent) {
                if (isIpv6Rst) sendUnreachable() else sendFailure()
            }
            return
        }

        val finalRuleLabel = if (usedIpFallback) "$ruleLabel (IP)" else ruleLabel
        upstream.use { tunnel ->
            if (match.action == RouteAction.DIRECT) {
                VpnRuntimeBus.incDirectFlow()
            } else {
                VpnRuntimeBus.incProxiedFlow()
            }
            VpnRuntimeBus.addLog(effectiveHost, initialTargetHost, dstPort, RouteProtocol.TCP, match.action, finalRuleLabel, sniffedHost != null)
            if (!successSent) sendSuccess()
            if (bufferedBytes.isNotEmpty()) {
                tunnel.outputStream.write(bufferedBytes)
                tunnel.outputStream.flush()
                if (match.action != RouteAction.DIRECT) {
                    VpnRuntimeBus.recordProxyTraffic(txDelta = bufferedBytes.size.toLong())
                } else {
                    VpnRuntimeBus.recordDirectTraffic(txDelta = bufferedBytes.size.toLong())
                }
            }
            relayStreams(client, tunnel, isProxy = match.action != RouteAction.DIRECT)
        }
    }

    private fun openProxyTunnelWithRetry(
        profile: TrustTunnelProfile,
        primaryHost: String,
        secondaryHost: String,
        dstPort: Int,
        disableIpv6: Boolean
    ): Pair<TunnelStream, Boolean> {
        val isDomainPrimary = IpParser.parseIpBytes(primaryHost) == null && !PacketParser.isBenchmarkIpv4Host(primaryHost)
        val cacheKey = primaryHost.trim().trimEnd('.').lowercase()

        if (isDomainPrimary) {
            val cached = domainIpv4RetryCache[cacheKey]
            if (cached != null) {
                if (cached.expiresAtMs > System.currentTimeMillis() && cached.ipv4 != null) {
                    val preferredIp = if (secondaryHost != primaryHost && PacketParser.isUsablePublicIpv4(secondaryHost)) {
                        secondaryHost
                    } else {
                        cached.ipv4
                    }
                    DevDiagnosticsLog.d("PROXY", "retry-cache hit $primaryHost:$dstPort -> $preferredIp")
                    try {
                        val stream = TrustTunnelProtocolClient.openTcpTunnel(profile, preferredIp, dstPort, ipv4Only = disableIpv6)
                        return stream to true
                    } catch (cachedErr: Exception) {
                        DevDiagnosticsLog.d("PROXY", "retry-cache fail $primaryHost -> $preferredIp: ${cachedErr.message}")
                        if (!TrustTunnelProtocolClient.isRetryableConnectError(cachedErr)) throw cachedErr
                        domainIpv4RetryCache.remove(cacheKey, cached)
                    }
                } else if (cached.expiresAtMs <= System.currentTimeMillis()) {
                    domainIpv4RetryCache.remove(cacheKey, cached)
                }
            }
        }

        val firstErr = try {
            val stream = TrustTunnelProtocolClient.openTcpTunnel(profile, primaryHost, dstPort, ipv4Only = disableIpv6)
            return stream to false
        } catch (e: Exception) {
            DevDiagnosticsLog.d("PROXY", "connect fail $primaryHost:$dstPort: ${e.message}")
            e
        }

        if (!TrustTunnelProtocolClient.isRetryableConnectError(firstErr)) throw firstErr

        if (secondaryHost != primaryHost) {
            DevDiagnosticsLog.d("PROXY", "retry alt $primaryHost -> $secondaryHost:$dstPort")
            val stream = TrustTunnelProtocolClient.openTcpTunnel(profile, secondaryHost, dstPort, ipv4Only = disableIpv6)
            val secondaryIsIp = IpParser.parseIpBytes(secondaryHost) != null
            if (isDomainPrimary && PacketParser.isUsablePublicIpv4(secondaryHost)) {
                cacheDomainIpv4Fallback(cacheKey, secondaryHost, ALT_IP_FALLBACK_CACHE_TTL_MS)
            }
            return stream to secondaryIsIp
        }

        if (!isDomainPrimary) throw firstErr

        val now = System.currentTimeMillis()
        val negCached = domainIpv4RetryCache[cacheKey]
        if (negCached != null && negCached.ipv4 == null && negCached.expiresAtMs > now) {
            DevDiagnosticsLog.d("PROXY", "neg-cache skip ipv4 fallback for $primaryHost")
            throw firstErr
        }

        val (candidates, ttlSec) = resolveFallbackIpv4s(profile, primaryHost, disableIpv6)
        DevDiagnosticsLog.d("PROXY", "ipv4 fallback $primaryHost candidates=$candidates ttl=${ttlSec}s")
        var lastErr: Exception = firstErr
        for (ip in candidates.take(MAX_FALLBACK_IPV4_ATTEMPTS)) {
            try {
                val stream = TrustTunnelProtocolClient.openTcpTunnel(profile, ip, dstPort, ipv4Only = disableIpv6)
                cacheDomainIpv4Fallback(cacheKey, ip, ttlSec.coerceIn(30L, 300L) * 1_000L)
                DevDiagnosticsLog.d("PROXY", "ipv4 fallback ok $primaryHost -> $ip:$dstPort")
                return stream to true
            } catch (e: Exception) {
                DevDiagnosticsLog.d("PROXY", "ipv4 fallback fail $primaryHost -> $ip:$dstPort: ${e.message}")
                lastErr = e
                if (!TrustTunnelProtocolClient.isRetryableConnectError(e)) break
            }
        }
        cacheDomainIpv4Fallback(cacheKey, null, NEGATIVE_FALLBACK_CACHE_TTL_MS)
        throw lastErr
    }

    private fun cacheDomainIpv4Fallback(cacheKey: String, ipv4: String?, ttlMs: Long) {
        val now = System.currentTimeMillis()
        if (domainIpv4RetryCache.size >= MAX_FALLBACK_CACHE_ENTRIES) {
            domainIpv4RetryCache.entries.removeIf { it.value.expiresAtMs <= now }
            if (domainIpv4RetryCache.size >= MAX_FALLBACK_CACHE_ENTRIES) {
                domainIpv4RetryCache.clear()
            }
        }
        domainIpv4RetryCache[cacheKey] = CachedIpv4Fallback(ipv4, now + ttlMs)
    }

    private fun resolveFallbackIpv4s(
        profile: TrustTunnelProfile,
        domain: String,
        disableIpv6: Boolean
    ): Pair<List<String>, Long> {
        val dnsSettings = VpnRuntimeBus.vpnDnsSettings
        val custom = if (dnsSettings.dnsMode != VpnDnsMode.OFF) dnsSettings.customDnsServer.trim() else ""
        val customIpv4 = custom.takeIf { PacketParser.isUsablePublicIpv4(it) }
        val dnsServers = buildList {
            if (customIpv4 != null) add(customIpv4)
            add("1.1.1.1")
            add("8.8.8.8")
        }.distinct()

        for (dnsIp in dnsServers) {
            val resolved = runCatching {
                TrustTunnelProtocolClient.resolveDomainIpv4sOverTunnel(
                    profile = profile,
                    domain = domain,
                    dnsServerIp = dnsIp,
                    ipv4Only = disableIpv6
                )
            }.getOrNull()
            if (resolved != null && resolved.first.isNotEmpty()) {
                return resolved
            }
        }

        // Strict privacy: never fall back to local OS DNS in TUNNEL_ONLY mode
        if (dnsSettings.dnsMode != VpnDnsMode.TUNNEL_ONLY) {
            val osIpv4s = runCatching {
                InetAddress.getAllByName(domain)
                    .mapNotNull { it.hostAddress }
                    .filter { PacketParser.isUsablePublicIpv4(it) }
                    .distinct()
            }.getOrDefault(emptyList())
            if (osIpv4s.isNotEmpty()) {
                return osIpv4s to 60L
            }
        }
        return emptyList<String>() to 0L
    }

    private fun sendSocks5Reply(out: OutputStream, rep: Int) {
        out.write(byteArrayOf(5, rep.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun handleHttpProxyClient(client: Socket) {
        val profile = activeProfile ?: return
        val input = client.getInputStream()
        val output = client.getOutputStream()

        val headerBytes = readHttpHeaders(input) ?: return
        val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
        val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
        val requestLine = lines.firstOrNull() ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 3) return

        val method = parts[0].uppercase()
        val targetUri = parts[1]
        val version = parts[2]

        val isConnect = method == "CONNECT"
        val (rawTargetHost, dstPort, forwardRequestBytes) = if (isConnect) {
            val hostPort = parseHostPort(targetUri, defaultPort = 443) ?: return
            Triple(hostPort.first, hostPort.second, null)
        } else {
            val parsed = parseAbsoluteHttpUri(targetUri, lines) ?: return
            val isUpgrade = lines.any { it.startsWith("Upgrade:", ignoreCase = true) }
            val rebuilt = buildString {
                append(method).append(' ').append(parsed.third).append(' ').append(version).append("\r\n")
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    if (line.startsWith("Proxy-Connection:", ignoreCase = true) ||
                        line.startsWith("Proxy-Authorization:", ignoreCase = true) ||
                        (!isUpgrade && line.startsWith("Connection:", ignoreCase = true))
                    ) continue
                    append(line).append("\r\n")
                }
                if (!isUpgrade) {
                    append("Connection: close\r\n")
                }
                append("\r\n")
            }.toByteArray(StandardCharsets.ISO_8859_1)
            Triple(parsed.first, parsed.second, rebuilt)
        }

        val targetHost = TrustTunnelProtocolClient.normalizeConnectHost(rawTargetHost)
        if (isConnect) {
            connectAndRelayTcp(
                client = client,
                profile = profile,
                initialTargetHost = targetHost,
                dstPort = dstPort,
                protocolTag = "HTTP",
                sendSuccess = {
                    output.write(HTTP_200_ESTABLISHED)
                    output.flush()
                },
                sendBlocked = {
                    output.write(HTTP_403_FORBIDDEN)
                    output.flush()
                },
                sendUnreachable = {
                    output.write(HTTP_502_BAD_GATEWAY)
                    output.flush()
                },
                sendFailure = {
                    output.write(HTTP_502_BAD_GATEWAY)
                    output.flush()
                }
            )
            return
        }

        // Plain HTTP: if URI uses an IP literal (e.g. AdGuard pre-resolved DNS), prefer Host header for routing
        val headerHost = if (VpnRuntimeBus.vpnDnsSettings.sniffingEnabled && IpParser.parseIpBytes(targetHost) != null) {
            lines.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.let { parseHostPort(it, dstPort)?.first }
                ?.let { TrustTunnelProtocolClient.normalizeConnectHost(it) }
                ?.takeIf { it.isNotBlank() && IpParser.parseIpBytes(it) == null }
        } else null
        val effectiveHost = headerHost ?: targetHost
        val isBenchmarkIp = PacketParser.isBenchmarkIpv4Host(targetHost)

        val match = VpnRuntimeBus.activeEngine.evaluateFast(
            rawInput = effectiveHost,
            port = dstPort,
            protocol = RouteProtocol.TCP
        )
        val ruleLabel = if (headerHost != null) "${match.ruleName} (HTTP Host)" else "${match.ruleName} (HTTP)"

        if (match.action == RouteAction.BLOCK) {
            VpnRuntimeBus.incBlockedFlow()
            VpnRuntimeBus.addLog(effectiveHost, targetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, ruleLabel, headerHost != null)
            output.write(HTTP_403_FORBIDDEN)
            output.flush()
            return
        }

        val disableIpv6 = VpnRuntimeBus.disableIpv6
        val isIpv6Target = TrustTunnelProtocolClient.isIpv6Literal(targetHost)
        if (disableIpv6 && isIpv6Target) {
            VpnRuntimeBus.incBlockedFlow()
            if (VpnRuntimeBus.logSettings.enabled) {
                val label = if (LocaleHelper.isRussian()) "IPv6 отключён (HTTP)" else "IPv6 disabled (HTTP)"
                VpnRuntimeBus.addLog(targetHost, targetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, label)
            }
            output.write(HTTP_403_FORBIDDEN)
            output.flush()
            return
        }
        if (match.action == RouteAction.PROXY && isBenchmarkIp && headerHost == null) {
            VpnRuntimeBus.incBlockedFlow()
            if (VpnRuntimeBus.logSettings.enabled) {
                val label = if (LocaleHelper.isRussian()) {
                    "Зарезервированный IP (RFC 2544)"
                } else {
                    "Reserved IP (RFC 2544)"
                }
                VpnRuntimeBus.addLog(targetHost, targetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, label)
            }
            output.write(HTTP_502_BAD_GATEWAY)
            output.flush()
            return
        }
        val connectHost = when {
            match.action == RouteAction.DIRECT -> if (isBenchmarkIp && headerHost != null) headerHost else targetHost
            (VpnRuntimeBus.vpnDnsSettings.resolveViaServer || isBenchmarkIp) && headerHost != null -> headerHost
            else -> targetHost
        }
        val upstream = try {
            if (match.action == RouteAction.DIRECT) {
                TrustTunnelProtocolClient.openDirectTcp(connectHost, dstPort, ipv4Only = disableIpv6)
            } else {
                val secondaryHttpHost = if (isBenchmarkIp) connectHost else if (connectHost == targetHost) effectiveHost else targetHost
                openProxyTunnelWithRetry(
                    profile = profile,
                    primaryHost = connectHost,
                    secondaryHost = secondaryHttpHost,
                    dstPort = dstPort,
                    disableIpv6 = disableIpv6
                ).first
            }
        } catch (e: Exception) {
            val isIpv6Rst = isIpv6Target && TrustTunnelProtocolClient.isRstStreamError(e)
            if (VpnRuntimeBus.logSettings.enabled) {
                val errText = if (isIpv6Rst) {
                    if (LocaleHelper.isRussian()) "IPv6 отклонён сервером (HTTP/2 RST_STREAM)"
                    else "IPv6 rejected by endpoint (HTTP/2 RST_STREAM)"
                } else {
                    TrustTunnelProtocolClient.friendlyTlsError(e).take(90)
                }
                VpnRuntimeBus.addLog(
                    effectiveHost,
                    targetHost,
                    dstPort,
                    RouteProtocol.TCP,
                    RouteAction.BLOCK,
                    "ERR: $errText",
                    headerHost != null
                )
            }
            output.write(HTTP_502_BAD_GATEWAY)
            output.flush()
            return
        }

        upstream.use { tunnel ->
            if (match.action == RouteAction.DIRECT) {
                VpnRuntimeBus.incDirectFlow()
            } else {
                VpnRuntimeBus.incProxiedFlow()
            }
            VpnRuntimeBus.addLog(effectiveHost, targetHost, dstPort, RouteProtocol.TCP, match.action, ruleLabel, headerHost != null)

            if (isConnect) {
                output.write(HTTP_200_ESTABLISHED)
                output.flush()
            } else if (forwardRequestBytes != null) {
                tunnel.outputStream.write(forwardRequestBytes)
                tunnel.outputStream.flush()
                if (match.action != RouteAction.DIRECT) {
                    VpnRuntimeBus.recordProxyTraffic(txDelta = forwardRequestBytes.size.toLong())
                } else {
                    VpnRuntimeBus.recordDirectTraffic(txDelta = forwardRequestBytes.size.toLong())
                }
            }
            relayStreams(client, tunnel, isProxy = match.action != RouteAction.DIRECT)
        }
    }

    private fun relayStreams(client: Socket, tunnel: TunnelStream, isProxy: Boolean) {
        // Bump read timeout for established keep-alive tunnels so idle connections aren't dropped every 15-30s
        runCatching { client.soTimeout = TrustTunnelProtocolClient.DEFAULT_STREAM_READ_TIMEOUT_MS }
        val cIn = client.getInputStream()
        val cOut = client.getOutputStream()
        val tIn = tunnel.inputStream
        val tOut = tunnel.outputStream

        val uploadJob = scope.launch(relayDispatcher) {
            val buf = ByteArray(16_384)
            try {
                while (running.get() && !client.isClosed && !tunnel.isClosed) {
                    val n = cIn.read(buf)
                    if (n == -1) break
                    tOut.write(buf, 0, n)
                    tOut.flush()
                    if (isProxy) {
                        VpnRuntimeBus.recordProxyTraffic(txDelta = n.toLong())
                    } else {
                        VpnRuntimeBus.recordDirectTraffic(txDelta = n.toLong())
                    }
                }
                tunnel.shutdownOutput()
            } catch (_: Exception) {
                // Closed
            }
        }

        val buf = ByteArray(16_384)
        try {
            while (running.get() && !client.isClosed && !tunnel.isClosed) {
                val n = tIn.read(buf)
                if (n == -1) break
                cOut.write(buf, 0, n)
                cOut.flush()
                if (isProxy) {
                    VpnRuntimeBus.recordProxyTraffic(rxDelta = n.toLong())
                } else {
                    VpnRuntimeBus.recordDirectTraffic(rxDelta = n.toLong())
                }
            }
            runCatching {
                if (!client.isClosed && !client.isOutputShutdown) client.shutdownOutput()
            }
        } catch (_: Exception) {
            // Closed
        } finally {
            // Close both sockets so the blocking sibling upload read() exits immediately instead of leaking a thread
            runCatching { client.close() }
            runCatching { tunnel.close() }
            uploadJob.cancel()
        }
    }

    private fun readHttpHeaders(input: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 16 * 1024) {
            val b = input.read()
            if (b == -1) return null
            buf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return buf.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun parseHostPort(authority: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = authority.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1) return null
            val host = trimmed.substring(1, closeIdx)
            val port = if (closeIdx + 1 < trimmed.length && trimmed[closeIdx + 1] == ':') {
                trimmed.substring(closeIdx + 2).toIntOrNull() ?: defaultPort
            } else defaultPort
            host to port
        } else {
            val colon = trimmed.lastIndexOf(':')
            if (colon > 0) {
                val host = trimmed.substring(0, colon)
                val port = trimmed.substring(colon + 1).toIntOrNull() ?: defaultPort
                host to port
            } else {
                trimmed to defaultPort
            }
        }
    }

    private fun parseAbsoluteHttpUri(uri: String, headers: List<String>): Triple<String, Int, String>? {
        if (uri.startsWith("http://", ignoreCase = true)) {
            val rest = uri.substring(7)
            val slashIdx = rest.indexOf('/')
            val authority = if (slashIdx == -1) rest else rest.substring(0, slashIdx)
            val path = if (slashIdx == -1) "/" else rest.substring(slashIdx)
            val (host, port) = parseHostPort(authority, defaultPort = 80) ?: return null
            return Triple(host, port, path)
        }
        val hostHeader = headers.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
            ?.substringAfter(':')?.trim() ?: return null
        val (host, port) = parseHostPort(hostHeader, defaultPort = 80) ?: return null
        val path = if (uri.startsWith("/")) uri else "/$uri"
        return Triple(host, port, path)
    }

    private fun ensureNotificationChannel() {
        val nm = cachedNotificationManager ?: getSystemService(NotificationManager::class.java).also {
            cachedNotificationManager = it
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val lCtx = getLocalizedContext()
            val channel = NotificationChannel(
                CHANNEL_ID,
                lCtx.getString(R.string.notif_channel_proxy_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = lCtx.getString(R.string.notif_channel_proxy_desc)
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
            2,
            Intent(this, LocalProxyService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        ).also { cachedStopIntent = it }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title ?: lCtx.getString(R.string.notif_channel_proxy_name))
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
        const val ACTION_START = "com.example.vpn.LOCAL_PROXY_START"
        const val ACTION_STOP = "com.example.vpn.LOCAL_PROXY_STOP"
        private const val CHANNEL_ID = "trustroute_proxy_channel"
        private const val NOTIFICATION_ID = 4202
        private const val SPEED_TICK_INTERVAL_MS = 2_000L
        private const val IDLE_COALESCE_MS = 1_000L
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val MAX_ACTIVE_CLIENTS = 192
        private const val MAX_FALLBACK_IPV4_ATTEMPTS = 2
        private const val MAX_FALLBACK_CACHE_ENTRIES = 256
        private const val NEGATIVE_FALLBACK_CACHE_TTL_MS = 20_000L
        private const val ALT_IP_FALLBACK_CACHE_TTL_MS = 120_000L
        private val EMPTY_BYTES = ByteArray(0)
        private val HTTP_200_ESTABLISHED = "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
        private val HTTP_403_FORBIDDEN = "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
        private val HTTP_502_BAD_GATEWAY = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)

        fun start(context: Context) {
            val intent = Intent(context, LocalProxyService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, LocalProxyService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }
}
