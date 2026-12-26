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
    private val relayDispatcher = Dispatchers.IO.limitedParallelism(128)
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
        Http2ConnectionPool.closeScope("proxy")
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

        if (cmd != 0x01) { // Only TCP CONNECT supported cleanly here
            sendSocks5Reply(output, 0x07)
            return
        }

        val match = VpnRuntimeBus.activeEngine.evaluateFast(
            rawInput = targetHost,
            port = dstPort,
            protocol = RouteProtocol.TCP
        )
        val ruleLabel = match.ruleName

        if (match.action == RouteAction.BLOCK) {
            VpnRuntimeBus.incBlockedFlow()
            VpnRuntimeBus.addLog(targetHost, targetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, "$ruleLabel (SOCKS5)")
            sendSocks5Reply(output, 0x02) // Not allowed by ruleset
            return
        }

        val disableIpv6 = VpnRuntimeBus.disableIpv6
        val isIpv6Target = TrustTunnelProtocolClient.isIpv6Literal(targetHost)
        if (disableIpv6 && isIpv6Target) {
            VpnRuntimeBus.incBlockedFlow()
            if (VpnRuntimeBus.logSettings.enabled) {
                val label = if (LocaleHelper.isRussian()) "IPv6 отключён (SOCKS5)" else "IPv6 disabled (SOCKS5)"
                VpnRuntimeBus.addLog(targetHost, targetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, label)
            }
            sendSocks5Reply(output, 0x04)
            return
        }
        if (match.action == RouteAction.PROXY && PacketParser.isBenchmarkIpv4Host(targetHost)) {
            VpnRuntimeBus.incBlockedFlow()
            if (VpnRuntimeBus.logSettings.enabled) {
                val label = if (LocaleHelper.isRussian()) {
                    "Зарезервированный IP (RFC 2544)"
                } else {
                    "Reserved IP (RFC 2544)"
                }
                VpnRuntimeBus.addLog(targetHost, targetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, label)
            }
            sendSocks5Reply(output, 0x04)
            return
        }
        val upstream = try {
            if (match.action == RouteAction.DIRECT) {
                TrustTunnelProtocolClient.openDirectTcp(targetHost, dstPort, ipv4Only = disableIpv6)
            } else {
                TrustTunnelProtocolClient.openTcpTunnel(profile, targetHost, dstPort, ipv4Only = disableIpv6)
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
                    targetHost,
                    targetHost,
                    dstPort,
                    RouteProtocol.TCP,
                    RouteAction.BLOCK,
                    "ERR: $errText"
                )
            }
            sendSocks5Reply(output, if (isIpv6Rst) 0x04 else 0x05)
            return
        }

        upstream.use { tunnel ->
            if (match.action == RouteAction.DIRECT) {
                VpnRuntimeBus.incDirectFlow()
            } else {
                VpnRuntimeBus.incProxiedFlow()
            }
            VpnRuntimeBus.addLog(targetHost, targetHost, dstPort, RouteProtocol.TCP, match.action, "$ruleLabel (SOCKS5)")
            sendSocks5Reply(output, 0x00)
            relayStreams(client, tunnel, isProxy = match.action != RouteAction.DIRECT)
        }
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
        val match = VpnRuntimeBus.activeEngine.evaluateFast(
            rawInput = targetHost,
            port = dstPort,
            protocol = RouteProtocol.TCP
        )
        val ruleLabel = match.ruleName

        if (match.action == RouteAction.BLOCK) {
            VpnRuntimeBus.incBlockedFlow()
            VpnRuntimeBus.addLog(targetHost, targetHost, dstPort, RouteProtocol.TCP, RouteAction.BLOCK, "$ruleLabel (HTTP)")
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
        if (match.action == RouteAction.PROXY && PacketParser.isBenchmarkIpv4Host(targetHost)) {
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
        val upstream = try {
            if (match.action == RouteAction.DIRECT) {
                TrustTunnelProtocolClient.openDirectTcp(targetHost, dstPort, ipv4Only = disableIpv6)
            } else {
                TrustTunnelProtocolClient.openTcpTunnel(profile, targetHost, dstPort, ipv4Only = disableIpv6)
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
                    targetHost,
                    targetHost,
                    dstPort,
                    RouteProtocol.TCP,
                    RouteAction.BLOCK,
                    "ERR: $errText"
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
            VpnRuntimeBus.addLog(targetHost, targetHost, dstPort, RouteProtocol.TCP, match.action, "$ruleLabel (HTTP)")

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
