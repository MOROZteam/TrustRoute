package com.example.vpn

import com.example.LocaleHelper
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure RFC 1928 SOCKS5 UDP request/response parser & builder (also used by unit tests).
 */
internal object Socks5UdpCodec {
    data class Datagram(
        val dstHost: String,
        val dstIpBytes: ByteArray?,
        val dstPort: Int,
        val payload: ByteArray,
        val isIpv6: Boolean
    )

    fun parse(buf: ByteArray, len: Int): Datagram? {
        if (len < 10) return null
        // RSV (2 bytes) + FRAG (1 byte): drop fragmented datagrams per RFC 1928 §7
        if (buf[2].toInt() != 0) return null
        val atyp = buf[3].toInt() and 0xFF
        var pos = 4
        val dstHost: String
        val dstIpBytes: ByteArray?
        val isIpv6: Boolean
        when (atyp) {
            0x01 -> { // IPv4
                if (len < pos + 4 + 2) return null
                val ip = buf.copyOfRange(pos, pos + 4)
                pos += 4
                dstIpBytes = ip
                dstHost = "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}.${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"
                isIpv6 = false
            }
            0x03 -> { // Domain name
                if (len < pos + 1) return null
                val dLen = buf[pos].toInt() and 0xFF
                pos += 1
                if (dLen <= 0 || len < pos + dLen + 2) return null
                val raw = String(buf, pos, dLen, StandardCharsets.US_ASCII)
                pos += dLen
                dstHost = TrustTunnelProtocolClient.normalizeConnectHost(raw)
                dstIpBytes = null
                isIpv6 = TrustTunnelProtocolClient.isIpv6Literal(dstHost)
            }
            0x04 -> { // IPv6
                if (len < pos + 16 + 2) return null
                val ip = buf.copyOfRange(pos, pos + 16)
                pos += 16
                dstIpBytes = ip
                dstHost = runCatching {
                    TrustTunnelProtocolClient.normalizeConnectHost(InetAddress.getByAddress(ip).hostAddress.orEmpty())
                }.getOrNull() ?: return null
                isIpv6 = true
            }
            else -> return null
        }
        val dstPort = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2
        val payload = buf.copyOfRange(pos, len)
        return Datagram(dstHost, dstIpBytes, dstPort, payload, isIpv6)
    }

    fun build(srcIp: ByteArray, srcPort: Int, payload: ByteArray): ByteArray? {
        val atyp = when (srcIp.size) {
            4 -> 0x01
            16 -> 0x04
            else -> return null
        }
        val out = ByteArray(4 + srcIp.size + 2 + payload.size)
        out[0] = 0
        out[1] = 0
        out[2] = 0
        out[3] = atyp.toByte()
        System.arraycopy(srcIp, 0, out, 4, srcIp.size)
        val portOffset = 4 + srcIp.size
        out[portOffset] = ((srcPort ushr 8) and 0xFF).toByte()
        out[portOffset + 1] = (srcPort and 0xFF).toByte()
        System.arraycopy(payload, 0, out, portOffset + 2, payload.size)
        return out
    }

    fun buildReplyHeader(rep: Int, bindAddr: InetAddress, bindPort: Int): ByteArray {
        val addrBytes = bindAddr.address
        val atyp = if (addrBytes.size == 16) 0x04 else 0x01
        val out = ByteArray(4 + addrBytes.size + 2)
        out[0] = 5
        out[1] = rep.toByte()
        out[2] = 0
        out[3] = atyp.toByte()
        System.arraycopy(addrBytes, 0, out, 4, addrBytes.size)
        val portOffset = 4 + addrBytes.size
        out[portOffset] = ((bindPort ushr 8) and 0xFF).toByte()
        out[portOffset + 1] = (bindPort and 0xFF).toByte()
        return out
    }

    /**
     * Converts 16-byte IPv4-mapped IPv6 addresses (::ffff:a.b.c.d) to 4-byte IPv4.
     * Android dual-stack UDP sockets may return mapped addresses even for IPv4 traffic.
     */
    fun normalizeIpv4MappedBytes(bytes: ByteArray): ByteArray {
        if (bytes.size == 16) {
            var isMapped = true
            for (i in 0..9) {
                if (bytes[i].toInt() != 0) {
                    isMapped = false
                    break
                }
            }
            if (isMapped && bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()) {
                return bytes.copyOfRange(12, 16)
            }
        }
        return bytes
    }

    fun addressesMatch(expected: InetAddress, actual: InetAddress): Boolean {
        return normalizeIpv4MappedBytes(expected.address)
            .contentEquals(normalizeIpv4MappedBytes(actual.address))
    }

    fun directFlowKey(sender: InetSocketAddress, dstHost: String, dstPort: Int): String {
        val senderIp = sender.address?.let {
            runCatching { InetAddress.getByAddress(normalizeIpv4MappedBytes(it.address)).hostAddress }.getOrNull()
        } ?: sender.hostString.orEmpty()
        return "$senderIp:${sender.port}|$dstHost:$dstPort"
    }
}

/**
 * Shared lazy TrustTunnel _udp2 relay for LocalProxyService SOCKS5 UDP ASSOCIATE sessions.
 * Allows AdGuard (DNS-over-UDP, DoQ UDP:853, HTTP/3 QUIC UDP:443, WebRTC) to tunnel UDP
 * without creating an Android TUN interface.
 */
internal class LocalProxyUdp2Relay(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val isRunning: () -> Boolean,
    private val profile: TrustTunnelProfile
) {
    private data class ReplyTarget(
        val sendToClient: (srcIp: ByteArray, srcPort: Int, payload: ByteArray) -> Unit,
        val lastActiveMs: Long
    )

    private val closed = AtomicBoolean(false)
    private val nextVirtualPort = AtomicInteger(10_000)
    private val replyTargets = ConcurrentHashMap<Int, ReplyTarget>()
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

    private val writerJob: Job = scope.launch(dispatcher) {
        var backoffMs = 1_000L
        var lastErrorMsg: String? = null
        var lastErrorLogMs = 0L
        for (firstFrame in outQueue) {
            if (closed.get() || !isRunning()) break
            var stream = currentStream
            if (stream == null || stream.isClosed) {
                val now = System.currentTimeMillis()
                if (now < backoffUntilMs) continue
                stream = try {
                    val opened = TrustTunnelProtocolClient.openUdp2Tunnel(
                        profile = profile,
                        protectSocket = null,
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
                    if (VpnRuntimeBus.logSettings.enabled && (msg != lastErrorMsg || errNow - lastErrorLogMs >= ERROR_LOG_THROTTLE_MS)) {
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
                            msg.contains("-> 501") -> MAX_BACKOFF_MS
                        msg.contains("-> 407") -> 60_000L
                        else -> backoffMs
                    }
                    backoffUntilMs = errNow + nextDelay
                    backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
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
                    backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
                } else {
                    backoffMs = 1_000L
                }
                runCatching { stream.close() }
                if (currentStream === stream) currentStream = null
                readerJob?.cancel()
            }
        }
    }

    fun allocateVirtualPort(): Int {
        while (true) {
            val candidate = nextVirtualPort.getAndUpdate { cur ->
                if (cur >= 60_000) 10_000 else cur + 1
            }
            if (!replyTargets.containsKey(candidate)) return candidate
        }
    }

    fun releaseVirtualPort(vPort: Int) {
        replyTargets.remove(vPort)
    }

    fun send(
        virtualSrcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        payload: ByteArray,
        onReply: (srcIp: ByteArray, srcPort: Int, payload: ByteArray) -> Unit
    ) {
        if (closed.get() || !isRunning()) return
        val now = System.currentTimeMillis()
        replyTargets[virtualSrcPort] = ReplyTarget(onReply, now)
        val srcIp = if (dstIp.size == 16) ZERO_IPV6 else ZERO_IPV4
        val frame = TrustTunnelProtocolClient.encodeUdp2Frame(
            srcIp = srcIp,
            srcPort = virtualSrcPort,
            dstIp = dstIp,
            dstPort = dstPort,
            payload = payload
        )
        outQueue.trySend(frame)
        VpnRuntimeBus.recordProxyTraffic(txDelta = payload.size.toLong())
    }

    private fun startReader(stream: TunnelStream) {
        readerJob?.cancel()
        readerJob = scope.launch(dispatcher) {
            try {
                val dis = DataInputStream(stream.inputStream)
                while (!closed.get() && isRunning() && !stream.isClosed) {
                    val frame = TrustTunnelProtocolClient.decodeUdp2Frame(dis) ?: break
                    val target = replyTargets[frame.dstPort] ?: continue
                    val srcIp = frame.srcIpv4 ?: frame.srcIp16
                    target.sendToClient(srcIp, frame.srcPort, frame.payload)
                    VpnRuntimeBus.recordProxyTraffic(rxDelta = frame.payload.size.toLong())
                }
            } catch (_: Exception) {
                // Stream closed
            } finally {
                runCatching { stream.close() }
                if (currentStream === stream) currentStream = null
            }
        }
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            outQueue.close()
            writerJob.cancel()
            readerJob?.cancel()
            runCatching { currentStream?.close() }
            currentStream = null
            replyTargets.clear()
        }
    }

    companion object {
        private const val MAX_BACKOFF_MS = 5 * 60 * 1000L
        private const val ERROR_LOG_THROTTLE_MS = 60_000L
        private val ZERO_IPV4 = ByteArray(4)
        private val ZERO_IPV6 = ByteArray(16)
    }
}

private const val MAX_DIRECT_UDP_SOCKETS = 96
private const val UDP_SOCKET_BUFFER_BYTES = 256 * 1024
private const val UDP_FLOW_LOG_THROTTLE_MS = 60_000L

private class DirectUdpSession(
    val socket: DatagramSocket,
    val sender: InetSocketAddress,
    initialTimeMs: Long
) {
    val lastActiveMs = AtomicLong(initialTimeMs)
}

/**
 * Handles a single RFC 1928 SOCKS5 UDP ASSOCIATE control connection & relay socket.
 */
internal fun handleSocks5UdpAssociate(
    client: Socket,
    output: OutputStream,
    requestedClientHost: String,
    profile: TrustTunnelProfile,
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    isRunning: () -> Boolean,
    udp2RelayProvider: () -> LocalProxyUdp2Relay
) {
    val bindAddr = client.localAddress?.takeUnless { it.isAnyLocalAddress }
        ?: InetAddress.getLoopbackAddress()
    val relaySocket = try {
        DatagramSocket(0, bindAddr).apply {
            soTimeout = 0
            runCatching { receiveBufferSize = UDP_SOCKET_BUFFER_BYTES }
            runCatching { sendBufferSize = UDP_SOCKET_BUFFER_BYTES }
        }
    } catch (e: Exception) {
        DevDiagnosticsLog.d("PROXY-UDP", "bind relay failed: ${e.message}")
        output.write(Socks5UdpCodec.buildReplyHeader(0x01, bindAddr, 0))
        output.flush()
        return
    }

    val expectedClientAddr: InetAddress? = runCatching {
        val parsed = InetAddress.getByName(requestedClientHost)
        if (parsed.isAnyLocalAddress) null else parsed
    }.getOrNull()

    val closed = AtomicBoolean(false)
    val directSockets = ConcurrentHashMap<String, DirectUdpSession>()
    val virtualPorts = ConcurrentHashMap<String, Int>()
    val dnsCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()
    val flowLogTimestamps = ConcurrentHashMap<String, Long>()
    val udp2Relay by lazy { udp2RelayProvider() }

    fun shouldLogFlow(flowKey: String, nowMs: Long): Boolean {
        val prev = flowLogTimestamps[flowKey]
        if (prev != null && (nowMs - prev) < UDP_FLOW_LOG_THROTTLE_MS) return false
        if (flowLogTimestamps.size > 256) {
            flowLogTimestamps.entries.removeIf { (nowMs - it.value) >= UDP_FLOW_LOG_THROTTLE_MS }
            if (flowLogTimestamps.size > 256) flowLogTimestamps.clear()
        }
        flowLogTimestamps[flowKey] = nowMs
        return true
    }

    fun sendBack(clientTarget: InetSocketAddress, srcIp: ByteArray, srcPort: Int, payload: ByteArray) {
        if (closed.get() || relaySocket.isClosed) return
        val normalizedSrcIp = Socks5UdpCodec.normalizeIpv4MappedBytes(srcIp)
        val wrapped = Socks5UdpCodec.build(normalizedSrcIp, srcPort, payload) ?: return
        runCatching {
            relaySocket.send(DatagramPacket(wrapped, wrapped.size, clientTarget))
        }.onFailure { e ->
            if (!closed.get() && !relaySocket.isClosed) {
                DevDiagnosticsLog.d("PROXY-UDP", "sendBack fail to $clientTarget: ${e.message}")
            }
        }
    }

    fun resolveHostForUdp(host: String, ipv4Only: Boolean): ByteArray? {
        val now = System.currentTimeMillis()
        dnsCache[host]?.let { (bytes, exp) ->
            if (exp > now) return bytes
            dnsCache.remove(host)
        }
        val resolved = runCatching {
            val all = InetAddress.getAllByName(host)
            val chosen = if (ipv4Only) {
                all.firstOrNull { it is Inet4Address }
            } else {
                all.firstOrNull { it is Inet4Address } ?: all.firstOrNull { it is Inet6Address }
            }
            chosen?.address
        }.getOrNull()
        if (resolved != null) {
            if (dnsCache.size > 128) dnsCache.clear()
            dnsCache[host] = resolved to (now + 60_000L)
        }
        return resolved
    }

    // Send RFC 1928 success reply with actual bound relay IP & ephemeral port
    output.write(Socks5UdpCodec.buildReplyHeader(0x00, bindAddr, relaySocket.localPort))
    output.flush()

    val relayJob = scope.launch(dispatcher) {
        val recvBuf = ByteArray(65_535)
        val packet = DatagramPacket(recvBuf, recvBuf.size)
        try {
            while (!closed.get() && isRunning() && !relaySocket.isClosed) {
                packet.length = recvBuf.size
                relaySocket.receive(packet)
                val sender = packet.socketAddress as? InetSocketAddress ?: continue
                val actualAddr = sender.address
                if (expectedClientAddr != null && actualAddr != null &&
                    !Socks5UdpCodec.addressesMatch(expectedClientAddr, actualAddr)
                ) {
                    continue
                }

                val parsed = Socks5UdpCodec.parse(packet.data, packet.length) ?: continue
                val nowMs = System.currentTimeMillis()
                val disableIpv6 = VpnRuntimeBus.disableIpv6
                val flowKey = Socks5UdpCodec.directFlowKey(sender, parsed.dstHost, parsed.dstPort)
                if (disableIpv6 && parsed.isIpv6) {
                    if (shouldLogFlow("blk6|$flowKey", nowMs)) {
                        VpnRuntimeBus.incBlockedFlow()
                        if (VpnRuntimeBus.logSettings.enabled) {
                            val label = if (LocaleHelper.isRussian()) "IPv6 отключён (SOCKS5 UDP)" else "IPv6 disabled (SOCKS5 UDP)"
                            VpnRuntimeBus.addLog(parsed.dstHost, parsed.dstHost, parsed.dstPort, RouteProtocol.UDP, RouteAction.BLOCK, label)
                        }
                    }
                    continue
                }

                val match = VpnRuntimeBus.activeEngine.evaluateFast(
                    rawInput = parsed.dstHost,
                    port = parsed.dstPort,
                    protocol = RouteProtocol.UDP
                )
                if (match.action == RouteAction.BLOCK) {
                    if (shouldLogFlow("blk|$flowKey", nowMs)) {
                        VpnRuntimeBus.incBlockedFlow()
                        VpnRuntimeBus.addLog(parsed.dstHost, parsed.dstHost, parsed.dstPort, RouteProtocol.UDP, RouteAction.BLOCK, "${match.ruleName} (SOCKS5 UDP)")
                    }
                    continue
                }

                val isBenchmark = PacketParser.isBenchmarkIpv4Host(parsed.dstHost)
                if (match.action == RouteAction.PROXY && isBenchmark) {
                    if (shouldLogFlow("bm|$flowKey", nowMs)) {
                        VpnRuntimeBus.incBlockedFlow()
                    }
                    continue
                }

                if (match.action == RouteAction.DIRECT) {
                    val dstBytes = parsed.dstIpBytes ?: resolveHostForUdp(parsed.dstHost, disableIpv6) ?: continue
                    val existing = directSockets[flowKey]
                    val session = if (existing != null && !existing.socket.isClosed) {
                        existing.lastActiveMs.set(nowMs)
                        existing
                    } else {
                        if (directSockets.size >= MAX_DIRECT_UDP_SOCKETS) {
                            val lru = directSockets.entries.minByOrNull { it.value.lastActiveMs.get() }
                            if (lru != null && directSockets.remove(lru.key, lru.value)) {
                                DevDiagnosticsLog.d("PROXY-UDP", "evict LRU direct flow=${lru.key}")
                                runCatching { lru.value.socket.close() }
                            }
                        }
                        val created = try {
                            DatagramSocket().apply {
                                soTimeout = 30_000
                                runCatching { receiveBufferSize = UDP_SOCKET_BUFFER_BYTES }
                                runCatching { sendBufferSize = UDP_SOCKET_BUFFER_BYTES }
                            }
                        } catch (e: Exception) {
                            DevDiagnosticsLog.d("PROXY-UDP", "create direct socket fail $flowKey: ${e.message}")
                            continue
                        }
                        val newSession = DirectUdpSession(created, sender, nowMs)
                        directSockets[flowKey] = newSession
                        VpnRuntimeBus.incDirectFlow()
                        if (VpnRuntimeBus.logSettings.enabled) {
                            VpnRuntimeBus.addLog(parsed.dstHost, parsed.dstHost, parsed.dstPort, RouteProtocol.UDP, RouteAction.DIRECT, "${match.ruleName} (SOCKS5 UDP)")
                        }
                        scope.launch(dispatcher) {
                            val rBuf = ByteArray(65_535)
                            val rPkt = DatagramPacket(rBuf, rBuf.size)
                            try {
                                while (!closed.get() && isRunning() && !created.isClosed) {
                                    rPkt.length = rBuf.size
                                    created.receive(rPkt)
                                    newSession.lastActiveMs.set(System.currentTimeMillis())
                                    val srcIp = rPkt.address?.address ?: dstBytes
                                    val data = rPkt.data.copyOf(rPkt.length)
                                    sendBack(sender, srcIp, rPkt.port, data)
                                    VpnRuntimeBus.recordDirectTraffic(rxDelta = data.size.toLong())
                                }
                            } catch (e: Exception) {
                                if (!closed.get() && e !is java.net.SocketTimeoutException) {
                                    DevDiagnosticsLog.d("PROXY-UDP", "direct rx exit $flowKey: ${e.javaClass.simpleName}: ${e.message}")
                                }
                            } finally {
                                directSockets.remove(flowKey, newSession)
                                runCatching { created.close() }
                            }
                        }
                        newSession
                    }
                    runCatching {
                        val target = InetAddress.getByAddress(Socks5UdpCodec.normalizeIpv4MappedBytes(dstBytes))
                        session.socket.send(DatagramPacket(parsed.payload, parsed.payload.size, target, parsed.dstPort))
                        VpnRuntimeBus.recordDirectTraffic(txDelta = parsed.payload.size.toLong())
                    }.onFailure { e ->
                        DevDiagnosticsLog.d("PROXY-UDP", "direct tx fail $flowKey: ${e.message}")
                        directSockets.remove(flowKey, session)
                        runCatching { session.socket.close() }
                    }
                } else {
                    // PROXY UDP: for plain DNS (UDP:53), prefer reliable TCP:53 over pooled TrustTunnel
                    if (parsed.dstPort == 53 && parsed.payload.size >= 12) {
                        val dnsServerIp = parsed.dstHost.takeIf { parsed.dstIpBytes != null }
                            ?: profile.dnsServer.trim().ifBlank { "1.1.1.1" }
                        scope.launch(dispatcher) {
                            val domainHint = PacketParser.extractDnsQueryDomain(parsed.payload) ?: parsed.dstHost
                            val resp = try {
                                TrustTunnelProtocolClient.resolveDnsOverTunnel(
                                    profile = profile,
                                    dnsServerIp = dnsServerIp,
                                    queryPayload = parsed.payload,
                                    protectSocket = null,
                                    ipv4Only = disableIpv6
                                )
                            } catch (firstErr: Exception) {
                                val msg = firstErr.message.orEmpty()
                                val shouldRetryDedicated = msg.contains("HTTP/2 connection closed", ignoreCase = true) ||
                                    msg.contains("Connection reset", ignoreCase = true) ||
                                    msg.contains("broken pipe", ignoreCase = true) ||
                                    TrustTunnelProtocolClient.isRstStreamError(firstErr)
                                if (shouldRetryDedicated) {
                                    DevDiagnosticsLog.d("PROXY-DNS", "pooled fail $dnsServerIp ($domainHint): $msg -> retry dedicated")
                                    runCatching {
                                        TrustTunnelProtocolClient.resolveDnsOverTunnel(
                                            profile = profile,
                                            dnsServerIp = dnsServerIp,
                                            queryPayload = parsed.payload,
                                            protectSocket = null,
                                            ipv4Only = disableIpv6,
                                            poolScopeKey = null
                                        )
                                    }.onFailure { err2 ->
                                        DevDiagnosticsLog.d("PROXY-DNS", "dedicated retry fail $dnsServerIp ($domainHint): ${err2.message}")
                                        if (VpnRuntimeBus.logSettings.enabled) {
                                            VpnRuntimeBus.addLog(
                                                targetHost = parsed.dstHost,
                                                dstIp = dnsServerIp,
                                                dstPort = 53,
                                                protocol = RouteProtocol.UDP,
                                                action = RouteAction.BLOCK,
                                                matchedRule = "ERR DNS: ${TrustTunnelProtocolClient.friendlyTlsError(err2).take(90)}"
                                            )
                                        }
                                    }.getOrNull()
                                } else {
                                    DevDiagnosticsLog.d("PROXY-DNS", "fail $dnsServerIp ($domainHint): $msg")
                                    if (VpnRuntimeBus.logSettings.enabled) {
                                        VpnRuntimeBus.addLog(
                                            targetHost = parsed.dstHost,
                                            dstIp = dnsServerIp,
                                            dstPort = 53,
                                            protocol = RouteProtocol.UDP,
                                            action = RouteAction.BLOCK,
                                            matchedRule = "ERR DNS: ${TrustTunnelProtocolClient.friendlyTlsError(firstErr).take(90)}"
                                        )
                                    }
                                    null
                                }
                            } ?: return@launch
                            val replySrcIp = parsed.dstIpBytes ?: runCatching { InetAddress.getByName(dnsServerIp).address }.getOrNull()
                                ?: byteArrayOf(1, 1, 1, 1)
                            sendBack(sender, replySrcIp, parsed.dstPort, resp)
                            VpnRuntimeBus.recordProxyTraffic(txDelta = parsed.payload.size.toLong(), rxDelta = resp.size.toLong())
                            VpnRuntimeBus.incProxiedFlow()
                            if (VpnRuntimeBus.logSettings.enabled && VpnRuntimeBus.logSettings.logDns) {
                                VpnRuntimeBus.addLog(parsed.dstHost, dnsServerIp, 53, RouteProtocol.UDP, RouteAction.PROXY, "${match.ruleName} (SOCKS5 DNS)")
                            }
                        }
                    } else {
                        val dstBytes = parsed.dstIpBytes ?: resolveHostForUdp(parsed.dstHost, disableIpv6) ?: continue
                        val isNewFlow = !virtualPorts.containsKey(flowKey)
                        val vPort = virtualPorts.computeIfAbsent(flowKey) { udp2Relay.allocateVirtualPort() }
                        udp2Relay.send(vPort, dstBytes, parsed.dstPort, parsed.payload) { srcIp, srcPort, data ->
                            sendBack(sender, srcIp, srcPort, data)
                        }
                        if (isNewFlow || shouldLogFlow("udp2|$flowKey", nowMs)) {
                            VpnRuntimeBus.incProxiedFlow()
                            if (VpnRuntimeBus.logSettings.enabled) {
                                VpnRuntimeBus.addLog(parsed.dstHost, parsed.dstHost, parsed.dstPort, RouteProtocol.UDP, RouteAction.PROXY, "${match.ruleName} (SOCKS5 _udp2)")
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (!closed.get()) {
                DevDiagnosticsLog.d("PROXY-UDP", "relay loop exit: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    // Per RFC 1928 §7, the UDP association stays alive as long as the TCP control socket remains open
    try {
        client.soTimeout = 0
        val controlIn = client.getInputStream()
        val drain = ByteArray(128)
        while (!closed.get() && isRunning() && !client.isClosed) {
            if (controlIn.read(drain) == -1) break
        }
    } catch (_: Exception) {
        // TCP control socket closed
    } finally {
        closed.set(true)
        relayJob.cancel()
        runCatching { relaySocket.close() }
        directSockets.values.forEach { runCatching { it.socket.close() } }
        directSockets.clear()
        flowLogTimestamps.clear()
        if (virtualPorts.isNotEmpty()) {
            virtualPorts.values.forEach { udp2Relay.releaseVirtualPort(it) }
            virtualPorts.clear()
        }
    }
}
