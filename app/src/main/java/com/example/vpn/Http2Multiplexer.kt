package com.example.vpn

import com.example.LocaleHelper
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket

/**
 * Pool of persistent multiplexed HTTP/2 (RFC 7540) connections shared across concurrent
 * CONNECT TCP tunnels and DNS-over-TCP queries.
 *
 * Eliminates repeating TCP + TLS 1.3 handshakes and HTTP/2 prefaces on every single flow,
 * which drastically cuts CPU crypto load and cellular radio wakeups on battery.
 */
object Http2ConnectionPool {

    private data class PoolKey(
        val scopeKey: String,
        val host: String,
        val port: Int,
        val sni: String,
        val username: String,
        val skipVerification: Boolean,
        val certHash: Int,
        val ipv4Only: Boolean
    )

    private data class RejectedAuthorityKey(
        val poolKey: PoolKey,
        val authority: String
    )

    private val connections = ConcurrentHashMap<PoolKey, MutableList<Http2MultiplexedConnection>>()
    private val connectLocks = ConcurrentHashMap<PoolKey, Any>()
    private val nonH2Cache = ConcurrentHashMap<PoolKey, Long>()
    private val singleStreamOnlyCache = ConcurrentHashMap<PoolKey, Long>()
    private val rejectedAuthorityCache = ConcurrentHashMap<RejectedAuthorityKey, Long>()
    private val poolLock = Any()

    private val idleScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "tt-h2-idle").apply { isDaemon = true }
    }

    private const val NON_H2_CACHE_TTL_MS = 10 * 60 * 1000L
    private const val SINGLE_STREAM_CACHE_TTL_MS = 10 * 60 * 1000L
    private const val REJECTED_AUTHORITY_TTL_MS = 5 * 60 * 1000L
    private const val MAX_REJECTED_AUTHORITY_ENTRIES = 256
    private const val IDLE_CONNECTION_TIMEOUT_MS = 60_000L
    private const val MAX_CONNECTIONS_PER_KEY = 4

    fun openConnectStream(
        scopeKey: String,
        profile: TrustTunnelProfile,
        authority: String,
        authHeader: String?,
        paddingHeader: String?,
        protectSocket: ((Socket) -> Boolean)?,
        ipv4Only: Boolean,
        readTimeoutMs: Int,
        socketOpener: () -> SSLSocket
    ): TunnelStream? {
        val key = PoolKey(
            scopeKey = scopeKey,
            host = profile.effectiveHost,
            port = profile.effectivePort,
            sni = profile.effectiveSni,
            username = profile.username,
            skipVerification = profile.skipVerification,
            certHash = profile.certificateDerBase64.hashCode(),
            ipv4Only = ipv4Only
        )
        val now = System.currentTimeMillis()
        nonH2Cache[key]?.let { expires ->
            if (now < expires) return null // Caller uses HTTP/1.1 directly
            nonH2Cache.remove(key)
        }
        singleStreamOnlyCache[key]?.let { expires ->
            if (now < expires) return null // Caller uses dedicated single-stream socket
            singleStreamOnlyCache.remove(key)
        }

        // Fast path: reuse an existing healthy multiplexed h2 connection
        val triedConns = HashSet<Http2MultiplexedConnection>(2)
        val existing = pickHealthyConnection(key)
        if (existing != null) {
            DevDiagnosticsLog.d("H2-POOL", "reuse scope=$scopeKey auth=$authority active=${existing.activeStreamCount}")
            try {
                val stream = existing.openStream(authority, authHeader, paddingHeader, readTimeoutMs, isReused = true)
                if (stream != null) {
                    clearAuthorityRejected(key, authority)
                    return stream
                }
            } catch (e: StreamRejectedOnReusedConnectionException) {
                DevDiagnosticsLog.d("H2-POOL", "reused rejected auth=$authority refusedMux=${e.isRefusedMultiplex} err=${e.cause?.message ?: e.message}")
                // Server rejected a multiplexed stream (>1): fall back cleanly for this endpoint
                if (e.isRefusedMultiplex) {
                    singleStreamOnlyCache[key] = System.currentTimeMillis() + SINGLE_STREAM_CACHE_TTL_MS
                }
                throw e.cause ?: IOException(e.message)
            } catch (e: ConnectionUnavailableException) {
                DevDiagnosticsLog.d("H2-POOL", "reused unavailable auth=$authority closeConn=${e.shouldCloseConnection} err=${e.cause?.message ?: e.message}")
                if (e.shouldCloseConnection) {
                    removeConnection(key, existing)
                    runCatching { existing.close("reused stream unavailable: ${e.cause?.message ?: e.message}") }
                } else if (e.isAuthorityRejectionCandidate && isAuthorityRejected(key, authority, System.currentTimeMillis())) {
                    // Server already rejected this authority even on a brand-new HTTP/2 socket recently.
                    // Avoid opening another redundant TLS socket and let caller fall back immediately.
                    DevDiagnosticsLog.d("H2-POOL", "skip fresh socket for rejected auth=$authority")
                    throw e.cause ?: IOException(e.message)
                }
            }
            triedConns.add(existing)
        }

        // Slow path: hold connectLock ONLY while picking an alternate connection or establishing
        // a new TLS+h2 socket. Never await HTTP/2 HEADERS inside connectLock so waiting callers
        // multiplex onto the newly created socket in parallel without head-of-line serialization.
        val connectLock = connectLocks.computeIfAbsent(key) { Any() }
        for (attempt in 0 until 2) {
            val (conn, isReusedConn) = synchronized(connectLock) {
                val retryNow = System.currentTimeMillis()
                nonH2Cache[key]?.let { expires ->
                    if (retryNow < expires) return null
                    nonH2Cache.remove(key)
                }
                singleStreamOnlyCache[key]?.let { expires ->
                    if (retryNow < expires) return null
                    singleStreamOnlyCache.remove(key)
                }

                val raced = pickHealthyConnection(key, exclude = triedConns)
                if (raced != null) {
                    raced to true
                } else {
                    DevDiagnosticsLog.d("H2-POOL", "new socket scope=$scopeKey host=${key.host}:${key.port} sni=${key.sni} auth=$authority")
                    val sslSocket = socketOpener()
                    val alpn = TlsAlpnCompat.getApplicationProtocol(sslSocket)
                    DevDiagnosticsLog.d("H2-POOL", "tls ready host=${key.host}:${key.port} alpn=$alpn proto=${sslSocket.session?.protocol}")
                    if (alpn != "h2") {
                        nonH2Cache[key] = System.currentTimeMillis() + NON_H2_CACHE_TTL_MS
                        throw NonH2NegotiatedException(sslSocket)
                    }

                    val created = try {
                        Http2MultiplexedConnection(
                            socket = sslSocket,
                            onBecameIdle = { scheduleIdleClose(key, it) },
                            onClosed = { removeConnection(key, it) }
                        ).also { it.start() }
                    } catch (e: Exception) {
                        runCatching { sslSocket.close() }
                        throw e
                    }

                    addConnection(key, created)
                    created to false
                }
            }

            if (isReusedConn) {
                DevDiagnosticsLog.d("H2-POOL", "reuse-after-wait scope=$scopeKey auth=$authority active=${conn.activeStreamCount}")
                try {
                    val stream = conn.openStream(authority, authHeader, paddingHeader, readTimeoutMs, isReused = true)
                    if (stream != null) {
                        clearAuthorityRejected(key, authority)
                        return stream
                    }
                } catch (e: StreamRejectedOnReusedConnectionException) {
                    if (e.isRefusedMultiplex) {
                        singleStreamOnlyCache[key] = System.currentTimeMillis() + SINGLE_STREAM_CACHE_TTL_MS
                    }
                    throw e.cause ?: IOException(e.message)
                } catch (e: ConnectionUnavailableException) {
                    DevDiagnosticsLog.d("H2-POOL", "reuse-after-wait unavailable auth=$authority closeConn=${e.shouldCloseConnection} err=${e.cause?.message ?: e.message}")
                    if (e.shouldCloseConnection) {
                        removeConnection(key, conn)
                        runCatching { conn.close("reused stream unavailable: ${e.cause?.message ?: e.message}") }
                    } else if (e.isAuthorityRejectionCandidate) {
                        if (triedConns.isNotEmpty() || isAuthorityRejected(key, authority, System.currentTimeMillis())) {
                            // Rejected on two distinct live connections (or already known rejected): do not open another TLS socket.
                            markAuthorityRejected(key, authority)
                            throw e.cause ?: IOException(e.message)
                        }
                    }
                } catch (e: Http2MultiplexedConnection.RstStreamException) {
                    if (Http2MultiplexedConnection.isAuthorityRejectionRstCode(e.code)) {
                        markAuthorityRejected(key, authority)
                    }
                    throw e
                }
                triedConns.add(conn)
                continue
            }

            return try {
                val stream = conn.openStream(authority, authHeader, paddingHeader, readTimeoutMs, isReused = false)
                    ?: throw IOException("HTTP/2 connection closed before stream opened")
                clearAuthorityRejected(key, authority)
                stream
            } catch (e: Exception) {
                if (e is Http2MultiplexedConnection.RstStreamException &&
                    Http2MultiplexedConnection.isAuthorityRejectionRstCode(e.code)
                ) {
                    markAuthorityRejected(key, authority)
                    throw e
                }
                if (e is ConnectionUnavailableException) {
                    removeConnection(key, conn)
                    conn.close("new stream open failed: ${e.cause?.message ?: e.message}")
                    throw e.cause ?: IOException("HTTP/2 stream open failed")
                }
                if (e is StreamRejectedOnReusedConnectionException) {
                    throw e.cause ?: IOException(e.message)
                }
                throw e
            }
        }
        throw IOException("HTTP/2 connection closed before stream opened")
    }

    fun closeScope(scopeKey: String) {
        val toClose = ArrayList<Http2MultiplexedConnection>()
        synchronized(poolLock) {
            val it = connections.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.scopeKey == scopeKey) {
                    toClose.addAll(entry.value)
                    it.remove()
                }
            }
            connectLocks.keys.removeIf { it.scopeKey == scopeKey }
            nonH2Cache.keys.removeIf { it.scopeKey == scopeKey }
            singleStreamOnlyCache.keys.removeIf { it.scopeKey == scopeKey }
            rejectedAuthorityCache.keys.removeIf { it.poolKey.scopeKey == scopeKey }
        }
        toClose.forEach { runCatching { it.close() } }
    }

    private fun isAuthorityRejected(key: PoolKey, authority: String, now: Long): Boolean {
        val rk = RejectedAuthorityKey(key, authority)
        val expires = rejectedAuthorityCache[rk] ?: return false
        if (now < expires) return true
        rejectedAuthorityCache.remove(rk, expires)
        return false
    }

    private fun markAuthorityRejected(key: PoolKey, authority: String) {
        val now = System.currentTimeMillis()
        if (rejectedAuthorityCache.size >= MAX_REJECTED_AUTHORITY_ENTRIES) {
            rejectedAuthorityCache.entries.removeIf { it.value <= now }
            if (rejectedAuthorityCache.size >= MAX_REJECTED_AUTHORITY_ENTRIES) {
                rejectedAuthorityCache.clear()
            }
        }
        rejectedAuthorityCache[RejectedAuthorityKey(key, authority)] = now + REJECTED_AUTHORITY_TTL_MS
    }

    private fun clearAuthorityRejected(key: PoolKey, authority: String) {
        rejectedAuthorityCache.remove(RejectedAuthorityKey(key, authority))
    }

    private fun pickHealthyConnection(
        key: PoolKey,
        exclude: Set<Http2MultiplexedConnection> = emptySet()
    ): Http2MultiplexedConnection? {
        synchronized(poolLock) {
            val list = connections[key] ?: return null
            val it = list.iterator()
            while (it.hasNext()) {
                val c = it.next()
                if (!c.isAlive) {
                    it.remove()
                    continue
                }
                if (c in exclude) continue
                if (c.canAcceptNewStream()) {
                    c.cancelIdleClose()
                    return c
                }
            }
            return null
        }
    }

    private fun addConnection(key: PoolKey, conn: Http2MultiplexedConnection) {
        var overflow: Http2MultiplexedConnection? = null
        synchronized(poolLock) {
            val list = connections.getOrPut(key) { ArrayList(2) }
            list.removeAll { !it.isAlive }
            if (list.size >= MAX_CONNECTIONS_PER_KEY) {
                // Only evict connections that have already been idle so a brand-new connection
                // is never closed before its creator opens stream #1.
                overflow = list.firstOrNull { it.activeStreamCount == 0 && it.isIdleFor(500L) }
                if (overflow != null) list.remove(overflow)
            }
            list.add(conn)
        }
        overflow?.let { runCatching { it.close() } }
    }

    private fun removeConnection(key: PoolKey, conn: Http2MultiplexedConnection) {
        synchronized(poolLock) {
            val list = connections[key] ?: return
            list.remove(conn)
            if (list.isEmpty()) connections.remove(key)
        }
    }

    private fun scheduleIdleClose(key: PoolKey, conn: Http2MultiplexedConnection) {
        if (!conn.isAlive) return
        val future = runCatching {
            idleScheduler.schedule({
                if (conn.isAlive && conn.activeStreamCount == 0 && conn.isIdleFor(IDLE_CONNECTION_TIMEOUT_MS - 500L)) {
                    removeConnection(key, conn)
                    conn.close()
                }
            }, IDLE_CONNECTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrNull()
        conn.setIdleCloseFuture(future)
    }

    internal class NonH2NegotiatedException(val socket: SSLSocket) : Exception()
    internal class ConnectionUnavailableException(
        cause: Throwable? = null,
        val shouldCloseConnection: Boolean = true,
        val isAuthorityRejectionCandidate: Boolean = false
    ) : Exception(cause)
    internal class StreamRejectedOnReusedConnectionException(
        val isRefusedMultiplex: Boolean,
        cause: Throwable?
    ) : Exception(cause)
}

/**
 * Thread-safe multi-stream HTTP/2 (RFC 7540) client connection over a single socket.
 *
 * Uses one dedicated reader thread (blocked cleanly in kernel read(), 0% CPU when idle)
 * and per-stream bounded read queues with true stream-level WINDOW_UPDATE backpressure.
 */
internal class Http2MultiplexedConnection(
    private val socket: Socket,
    private val onBecameIdle: (Http2MultiplexedConnection) -> Unit = {},
    private val onClosed: (Http2MultiplexedConnection) -> Unit = {}
) {
    private val rawIn = DataInputStream(BufferedInputStream(socket.inputStream, 32_768))
    private val rawOut = BufferedOutputStream(socket.outputStream, 32_768)
    private val writeLock = Any()
    private val flowLock = Object()
    private val frameHeaderIn = ByteArray(9)
    private val frameHeaderOut = ByteArray(9)
    private val windowUpdateOut = ByteArray(4)

    private val nextStreamId = AtomicInteger(1)
    private val closed = AtomicBoolean(false)
    private val draining = AtomicBoolean(false)
    private val lastIdleAtMs = AtomicLong(0L)
    private var idleCloseFuture: ScheduledFuture<*>? = null

    private val streams = ConcurrentHashMap<Int, MultiplexedStream>()
    @Volatile
    private var closeReason: String = "HTTP/2 connection closed"

    @Volatile
    private var maxConcurrentStreams = 100
    @Volatile
    private var peerInitialWindowSize = DEFAULT_INITIAL_WINDOW
    @Volatile
    private var peerMaxFrameSize = MAX_FRAME_SIZE
    private var connSendWindow = DEFAULT_INITIAL_WINDOW
    private var pendingConnRecvWindow = 0

    private var readerThread: Thread? = null

    val isAlive: Boolean get() = !closed.get() && !draining.get() && !socket.isClosed
    val activeStreamCount: Int get() = streams.size

    fun canAcceptNewStream(): Boolean {
        if (!isAlive) return false
        return streams.size < maxConcurrentStreams && nextStreamId.get() < MAX_STREAM_ID
    }

    fun isIdleFor(thresholdMs: Long): Boolean {
        val idleAt = lastIdleAtMs.get()
        return idleAt > 0L && (System.currentTimeMillis() - idleAt) >= thresholdMs
    }

    fun setIdleCloseFuture(future: ScheduledFuture<*>?) {
        synchronized(writeLock) {
            idleCloseFuture?.cancel(false)
            idleCloseFuture = future
        }
    }

    fun cancelIdleClose() {
        lastIdleAtMs.set(0L)
        synchronized(writeLock) {
            idleCloseFuture?.cancel(false)
            idleCloseFuture = null
        }
    }

    fun start() {
        socket.soTimeout = 0 // Reader thread blocks cleanly in kernel until frame arrives or socket closes
        synchronized(writeLock) {
            rawOut.write(CLIENT_PREFACE)
            // SETTINGS: ENABLE_PUSH=0, INITIAL_WINDOW_SIZE=4MB
            val settings = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                .putShort(0x0002) // SETTINGS_ENABLE_PUSH
                .putInt(0)
                .putShort(0x0004) // SETTINGS_INITIAL_WINDOW_SIZE
                .putInt(LOCAL_STREAM_WINDOW)
                .array()
            sendFrameLocked(TYPE_SETTINGS, 0, 0, settings, 0, settings.size)
            sendWindowUpdateLocked(0, LOCAL_CONN_WINDOW - DEFAULT_INITIAL_WINDOW)
            rawOut.flush()
        }
        val t = Thread({ readLoop() }, "tt-h2-rx").apply { isDaemon = true }
        readerThread = t
        t.start()
    }

    fun openStream(
        authority: String,
        proxyAuthHeader: String?,
        paddingHeader: String?,
        readTimeoutMs: Int,
        userAgent: String = "TrustRoute/Android",
        isReused: Boolean = false
    ): TunnelStream? {
        if (!isAlive) return null
        cancelIdleClose()

        val hpack = ByteArrayOutputStream(160)
        encodeHpackHeader(hpack, ":method", "CONNECT")
        encodeHpackHeader(hpack, ":authority", authority)
        encodeHpackHeader(hpack, "user-agent", userAgent)
        if (!proxyAuthHeader.isNullOrBlank()) {
            encodeHpackHeader(hpack, "proxy-authorization", proxyAuthHeader)
        }
        if (!paddingHeader.isNullOrBlank()) {
            encodeHpackHeader(hpack, "x-padding", paddingHeader)
        }
        val headerBlock = hpack.toByteArray()

        // RFC 9113 §5.1.1: client stream IDs MUST be transmitted in strictly increasing order.
        // Allocate sId, register the stream, and write HEADERS atomically under writeLock.
        val sId: Int
        val stream: MultiplexedStream
        try {
            synchronized(writeLock) {
                if (!isAlive) return null
                if (streams.size >= maxConcurrentStreams) return null
                val allocated = nextStreamId.getAndAdd(2)
                if (allocated <= 0 || allocated >= MAX_STREAM_ID) {
                    draining.set(true)
                    throw Http2ConnectionPool.ConnectionUnavailableException()
                }
                sId = allocated
                stream = MultiplexedStream(sId, peerInitialWindowSize, readTimeoutMs)
                streams[sId] = stream
                try {
                    sendFrameLocked(TYPE_HEADERS, FLAG_END_HEADERS, sId, headerBlock, 0, headerBlock.size)
                    rawOut.flush()
                } catch (e: IOException) {
                    streams.remove(sId)
                    throw e
                }
            }
        } catch (e: Http2ConnectionPool.ConnectionUnavailableException) {
            throw e
        } catch (e: IOException) {
            close()
            throw Http2ConnectionPool.ConnectionUnavailableException(e)
        }

        DevDiagnosticsLog.d("H2", "-> HEADERS sId=$sId auth=$authority reused=$isReused pad=${!paddingHeader.isNullOrBlank()}")
        val headersTimeoutMs = if (isReused && sId > 1) REUSED_HANDSHAKE_TIMEOUT_MS else HANDSHAKE_TIMEOUT_MS
        val status = try {
            stream.awaitHeaders(headersTimeoutMs)
        } catch (e: Exception) {
            removeStream(sId)
            DevDiagnosticsLog.d("H2", "<- OPEN_ERR sId=$sId auth=$authority reused=$isReused err=${e.javaClass.simpleName}: ${e.message}")
            if (e is Http2ConnectionPool.ConnectionUnavailableException) throw e
            val isRefused = e is RstStreamException && (e.code == ERR_REFUSED_STREAM || e.code == ERR_ENHANCE_YOUR_CALM)
            val isRetryableReusedReset = isReused && sId > 1 && e is RstStreamException &&
                isAuthorityRejectionRstCode(e.code)
            val isConnClosedOnReused = isReused && sId > 1 && (closed.get() || draining.get() || e.message?.contains("HTTP/2 connection closed") == true)
            if (isReused && sId > 1 && (e is java.net.SocketTimeoutException || isConnClosedOnReused)) {
                // Dead/dropped/server-closed reused connection: evict and transparently retry on a fresh socket
                throw Http2ConnectionPool.ConnectionUnavailableException(e, shouldCloseConnection = true)
            }
            if (isRetryableReusedReset) {
                // Endpoint closed/rejected the stream on a reused connection before headers:
                // allow pool to probe another socket once (unless this authority was already rejected).
                throw Http2ConnectionPool.ConnectionUnavailableException(
                    cause = e,
                    shouldCloseConnection = false,
                    isAuthorityRejectionCandidate = true
                )
            }
            if (sId > 1 && isRefused) {
                // Per RFC 7540 §8.1.4 REFUSED_STREAM means the server did not process the stream;
                // retry on a fresh socket without tearing down other active streams on this connection.
                if (isReused) {
                    throw Http2ConnectionPool.ConnectionUnavailableException(e, shouldCloseConnection = false)
                }
                throw Http2ConnectionPool.StreamRejectedOnReusedConnectionException(true, e)
            }
            throw e
        }
        DevDiagnosticsLog.d("H2", "<- HEADERS sId=$sId auth=$authority status=$status")

        if (status != "200") {
            removeStream(sId)
            stream.markClosedSilently()
            throw Http2ConnectionPool.StreamRejectedOnReusedConnectionException(
                isRefusedMultiplex = false,
                cause = IOException("TrustTunnel h2 CONNECT $authority -> $status")
            )
        }
        return stream
    }

    private fun readLoop() {
        var contStreamId = -1
        var contFlags = 0
        val contBuf = ByteArrayOutputStream()
        var exitReason = "EOF"
        try {
            while (!closed.get()) {
                val frame = readFrame() ?: break
                if (contStreamId != -1) {
                    if (frame.type == TYPE_CONTINUATION && frame.streamId == contStreamId) {
                        contBuf.write(frame.payload)
                        if ((frame.flags and FLAG_END_HEADERS) != 0) {
                            val block = contBuf.toByteArray()
                            val sid = contStreamId
                            val fl = contFlags
                            contStreamId = -1
                            contBuf.reset()
                            handleHeadersComplete(sid, block, fl)
                        }
                        continue
                    } else {
                        exitReason = "continuation protocol error (got type=${frame.type} sid=${frame.streamId})"
                        break
                    }
                }
                when (frame.type) {
                    TYPE_HEADERS -> {
                        if ((frame.flags and FLAG_END_HEADERS) != 0) {
                            handleHeadersComplete(frame.streamId, frame.payload, frame.flags)
                        } else {
                            contStreamId = frame.streamId
                            contFlags = frame.flags
                            contBuf.reset()
                            contBuf.write(frame.payload)
                        }
                    }
                    TYPE_DATA -> {
                        val s = streams[frame.streamId]
                        val data = stripPadding(frame.payload, frame.flags)
                        if (s != null) {
                            s.onDataReceived(
                                data = data,
                                wireLen = frame.payload.size,
                                endStream = (frame.flags and FLAG_END_STREAM) != 0
                            )
                        } else if (frame.payload.isNotEmpty()) {
                            // Stream already closed locally: still replenish connection window
                            replenishConnWindow(frame.payload.size)
                        }
                    }
                    TYPE_WINDOW_UPDATE -> {
                        if (frame.payload.size >= 4) {
                            val inc = ByteBuffer.wrap(frame.payload).order(ByteOrder.BIG_ENDIAN).int and 0x7FFFFFFF
                            if (inc > 0) {
                                if (frame.streamId == 0) {
                                    synchronized(flowLock) {
                                        connSendWindow = (connSendWindow + inc).coerceAtLeast(connSendWindow)
                                        flowLock.notifyAll()
                                    }
                                } else {
                                    streams[frame.streamId]?.addSendWindow(inc)
                                }
                            }
                        }
                    }
                    TYPE_SETTINGS -> {
                        if ((frame.flags and FLAG_ACK) == 0) {
                            applyPeerSettings(frame.payload)
                            DevDiagnosticsLog.d("H2", "<- SETTINGS maxConc=$maxConcurrentStreams initWin=$peerInitialWindowSize")
                            runCatching { sendFrameAndFlush(TYPE_SETTINGS, FLAG_ACK, 0, EMPTY, 0, 0) }
                        }
                    }
                    TYPE_PING -> {
                        if ((frame.flags and FLAG_ACK) == 0) {
                            runCatching { sendFrameAndFlush(TYPE_PING, FLAG_ACK, 0, frame.payload, 0, frame.payload.size) }
                        }
                    }
                    TYPE_RST_STREAM -> {
                        val code = if (frame.payload.size >= 4) {
                            ByteBuffer.wrap(frame.payload).order(ByteOrder.BIG_ENDIAN).int
                        } else -1
                        DevDiagnosticsLog.d("H2", "<- RST_STREAM sId=${frame.streamId} code=$code")
                        streams[frame.streamId]?.onRemoteReset(code)
                    }
                    TYPE_GOAWAY -> {
                        val lastStream = if (frame.payload.size >= 4) {
                            ByteBuffer.wrap(frame.payload).order(ByteOrder.BIG_ENDIAN).int and 0x7FFFFFFF
                        } else 0
                        val errCode = if (frame.payload.size >= 8) {
                            ByteBuffer.wrap(frame.payload, 4, 4).order(ByteOrder.BIG_ENDIAN).int
                        } else 0
                        DevDiagnosticsLog.d("H2", "<- GOAWAY lastStream=$lastStream errCode=$errCode active=${streams.size}")
                        draining.set(true)
                        // Fail only streams strictly above lastStreamId; active streams <= lastStreamId finish normally
                        for ((sid, st) in streams) {
                            if (sid > lastStream) {
                                st.onConnectionFailed(Http2ConnectionPool.ConnectionUnavailableException(IOException("HTTP/2 GOAWAY (last=$lastStream, code=$errCode)")))
                            }
                        }
                        if (streams.isEmpty()) {
                            exitReason = "GOAWAY(last=$lastStream, code=$errCode)"
                            break
                        }
                    }
                }
            }
        } catch (e: Exception) {
            exitReason = "${e.javaClass.simpleName}: ${e.message}"
        } finally {
            DevDiagnosticsLog.d("H2", "readLoop exit reason=$exitReason active=${streams.size}")
            close(exitReason)
        }
    }

    private fun handleHeadersComplete(streamId: Int, block: ByteArray, flags: Int) {
        val status = extractStatusFromHpack(block, flags)
        val endStream = (flags and FLAG_END_STREAM) != 0
        streams[streamId]?.onHeadersReceived(status, endStream)
    }

    private fun applyPeerSettings(payload: ByteArray) {
        var i = 0
        while (i + 6 <= payload.size) {
            val id = ((payload[i].toInt() and 0xFF) shl 8) or (payload[i + 1].toInt() and 0xFF)
            val value = ((payload[i + 2].toInt() and 0xFF) shl 24) or
                ((payload[i + 3].toInt() and 0xFF) shl 16) or
                ((payload[i + 4].toInt() and 0xFF) shl 8) or
                (payload[i + 5].toInt() and 0xFF)
            when (id) {
                0x0003 -> maxConcurrentStreams = value.coerceIn(1, 256)
                0x0004 -> {
                    val delta = value - peerInitialWindowSize
                    peerInitialWindowSize = value.coerceAtLeast(0)
                    if (delta != 0) {
                        for (st in streams.values) {
                            st.addSendWindow(delta)
                        }
                    }
                }
                0x0005 -> peerMaxFrameSize = value.coerceIn(MAX_FRAME_SIZE, MAX_FRAME_SIZE)
            }
            i += 6
        }
    }

    private fun replenishConnWindow(bytes: Int) {
        if (bytes <= 0) return
        synchronized(writeLock) {
            if (closed.get()) return
            pendingConnRecvWindow += bytes
            if (pendingConnRecvWindow < WINDOW_UPDATE_THRESHOLD) return
            val inc = pendingConnRecvWindow
            pendingConnRecvWindow = 0
            runCatching {
                sendWindowUpdateLocked(0, inc)
                rawOut.flush()
            }
        }
    }

    private fun replenishWindows(streamId: Int, connBytes: Int, streamBytes: Int) {
        synchronized(writeLock) {
            if (closed.get()) return
            pendingConnRecvWindow += connBytes
            var flushed = false
            if (pendingConnRecvWindow >= WINDOW_UPDATE_THRESHOLD) {
                val cInc = pendingConnRecvWindow
                pendingConnRecvWindow = 0
                runCatching { sendWindowUpdateLocked(0, cInc) }
                flushed = true
            }
            if (streamBytes > 0) {
                runCatching { sendWindowUpdateLocked(streamId, streamBytes) }
                flushed = true
            }
            if (flushed) runCatching { rawOut.flush() }
        }
    }

    private fun removeStream(streamId: Int) {
        streams.remove(streamId)
        if (streams.isEmpty() && isAlive) {
            lastIdleAtMs.set(System.currentTimeMillis())
            onBecameIdle(this)
        }
    }

    fun close(reason: String = "HTTP/2 connection closed") {
        if (closed.compareAndSet(false, true)) {
            closeReason = reason
            draining.set(true)
            synchronized(writeLock) {
                idleCloseFuture?.cancel(false)
                idleCloseFuture = null
            }
            runCatching { socket.close() }
            synchronized(flowLock) { flowLock.notifyAll() }
            val err = IOException("HTTP/2 connection closed ($reason)")
            for (st in streams.values) {
                st.onConnectionFailed(err)
            }
            streams.clear()
            onClosed(this)
        }
    }

    private data class H2Frame(val type: Int, val flags: Int, val streamId: Int, val payload: ByteArray)

    private fun readFrame(): H2Frame? {
        return try {
            rawIn.readFully(frameHeaderIn)
            val length = ((frameHeaderIn[0].toInt() and 0xFF) shl 16) or
                ((frameHeaderIn[1].toInt() and 0xFF) shl 8) or
                (frameHeaderIn[2].toInt() and 0xFF)
            if (length > MAX_ALLOWED_FRAME_SIZE) {
                throw IOException("HTTP/2 frame too large: $length")
            }
            val type = frameHeaderIn[3].toInt() and 0xFF
            val flags = frameHeaderIn[4].toInt() and 0xFF
            val sId = ((frameHeaderIn[5].toInt() and 0x7F) shl 24) or
                ((frameHeaderIn[6].toInt() and 0xFF) shl 16) or
                ((frameHeaderIn[7].toInt() and 0xFF) shl 8) or
                (frameHeaderIn[8].toInt() and 0xFF)
            val payload = if (length > 0) {
                ByteArray(length).also { rawIn.readFully(it) }
            } else {
                EMPTY
            }
            H2Frame(type, flags, sId, payload)
        } catch (_: IOException) {
            null
        }
    }

    private fun sendFrameAndFlush(type: Int, flags: Int, sId: Int, data: ByteArray, off: Int, len: Int) {
        synchronized(writeLock) {
            if (closed.get()) throw IOException("HTTP/2 closed")
            sendFrameLocked(type, flags, sId, data, off, len)
            rawOut.flush()
        }
    }

    private fun sendFrameLocked(type: Int, flags: Int, sId: Int, data: ByteArray, off: Int, len: Int) {
        frameHeaderOut[0] = ((len ushr 16) and 0xFF).toByte()
        frameHeaderOut[1] = ((len ushr 8) and 0xFF).toByte()
        frameHeaderOut[2] = (len and 0xFF).toByte()
        frameHeaderOut[3] = type.toByte()
        frameHeaderOut[4] = flags.toByte()
        frameHeaderOut[5] = ((sId ushr 24) and 0x7F).toByte()
        frameHeaderOut[6] = ((sId ushr 16) and 0xFF).toByte()
        frameHeaderOut[7] = ((sId ushr 8) and 0xFF).toByte()
        frameHeaderOut[8] = (sId and 0xFF).toByte()
        rawOut.write(frameHeaderOut)
        if (len > 0) rawOut.write(data, off, len)
    }

    private fun sendWindowUpdateLocked(sId: Int, increment: Int) {
        val inc = increment and 0x7FFFFFFF
        windowUpdateOut[0] = ((inc ushr 24) and 0xFF).toByte()
        windowUpdateOut[1] = ((inc ushr 16) and 0xFF).toByte()
        windowUpdateOut[2] = ((inc ushr 8) and 0xFF).toByte()
        windowUpdateOut[3] = (inc and 0xFF).toByte()
        sendFrameLocked(TYPE_WINDOW_UPDATE, 0, sId, windowUpdateOut, 0, 4)
    }

    private inner class MultiplexedStream(
        private val streamId: Int,
        initialSendWindow: Int,
        private val readTimeoutMs: Int
    ) : TunnelStream {

        private val lock = Object()
        private val dataQueue = ArrayDeque<DataChunk>()
        private var currentChunk: ByteArray? = null
        private var currentOffset = 0
        private var responseStatus: String? = null
        private var headersReady = false
        private var remoteEnded = false
        private var localClosed = false
        private var streamError: Throwable? = null
        private var sendWindow = initialSendWindow
        private var pendingStreamWindow = 0

        override val isClosed: Boolean
            get() = localClosed || closed.get()

        fun awaitHeaders(timeoutMs: Long): String {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (!headersReady && streamError == null && !localClosed && !closed.get()) {
                    val waitMs = deadline - System.currentTimeMillis()
                    if (waitMs <= 0L) {
                        throw java.net.SocketTimeoutException(
                            if (LocaleHelper.isRussian()) "Таймаут ответа HTTP/2" else "HTTP/2 response timeout"
                        )
                    }
                    lock.wait(waitMs)
                }
                streamError?.let { err ->
                    if (closed.get() && err !is Http2ConnectionPool.ConnectionUnavailableException && err !is RstStreamException) {
                        throw Http2ConnectionPool.ConnectionUnavailableException(err, shouldCloseConnection = true)
                    }
                    throw err
                }
                if (closed.get() || localClosed) {
                    throw Http2ConnectionPool.ConnectionUnavailableException(IOException(closeReason))
                }
                return responseStatus.orEmpty()
            }
        }

        fun onHeadersReceived(status: String, endStream: Boolean) {
            synchronized(lock) {
                if (status.isNotEmpty() && responseStatus == null) {
                    responseStatus = status
                    headersReady = true
                }
                if (endStream) remoteEnded = true
                lock.notifyAll()
            }
        }

        fun onDataReceived(data: ByteArray, wireLen: Int, endStream: Boolean) {
            synchronized(lock) {
                if (localClosed) {
                    if (wireLen > 0) replenishConnWindow(wireLen)
                    return
                }
                if (data.isNotEmpty() || wireLen > 0) {
                    dataQueue.addLast(DataChunk(data, wireLen))
                }
                if (endStream) remoteEnded = true
                lock.notifyAll()
            }
        }

        fun onRemoteReset(code: Int) {
            synchronized(lock) {
                // Per TrustTunnel PROTOCOL.md §10, NO_ERROR (0) after headers have been received
                // denotes normal stream closure rather than a connection/protocol error.
                if (headersReady && code == ERR_NO_ERROR) {
                    remoteEnded = true
                } else {
                    streamError = RstStreamException(code)
                    remoteEnded = true
                }
                lock.notifyAll()
            }
        }

        fun onConnectionFailed(err: Throwable) {
            synchronized(lock) {
                if (streamError == null) streamError = err
                remoteEnded = true
                lock.notifyAll()
            }
        }

        fun addSendWindow(delta: Int) {
            synchronized(flowLock) {
                sendWindow += delta
                flowLock.notifyAll()
            }
        }

        fun markClosedSilently() {
            val discardedWire: Int
            synchronized(lock) {
                localClosed = true
                discardedWire = drainQueueWireLenLocked()
                lock.notifyAll()
            }
            if (discardedWire > 0) replenishConnWindow(discardedWire)
        }

        private fun drainQueueWireLenLocked(): Int {
            var total = 0
            while (dataQueue.isNotEmpty()) {
                total += dataQueue.removeFirst().wireLen
            }
            currentChunk = null
            currentOffset = 0
            return total
        }

        override val inputStream: InputStream = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n == -1) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len <= 0) return 0
                var toReplenishWire = 0
                val copied: Int
                synchronized(lock) {
                    while (currentChunk == null || currentOffset >= currentChunk!!.size) {
                        if (dataQueue.isNotEmpty()) {
                            val next = dataQueue.removeFirst()
                            currentChunk = next.data
                            currentOffset = 0
                            toReplenishWire += next.wireLen
                            if (next.data.isNotEmpty()) break
                        } else {
                            if (toReplenishWire > 0) {
                                flushReadWindowLocked(toReplenishWire)
                                toReplenishWire = 0
                            }
                            if (localClosed || closed.get()) return -1
                            streamError?.let { throw if (it is IOException) it else IOException(it) }
                            if (remoteEnded) return -1
                            val waitMs = if (readTimeoutMs > 0) readTimeoutMs.toLong() else 0L
                            try {
                                if (waitMs > 0L) {
                                    val before = System.currentTimeMillis()
                                    lock.wait(waitMs)
                                    if (dataQueue.isEmpty() && !remoteEnded && !localClosed && !closed.get() && streamError == null) {
                                        if (System.currentTimeMillis() - before >= waitMs) {
                                            throw java.net.SocketTimeoutException("HTTP/2 stream read timeout")
                                        }
                                    }
                                } else {
                                    lock.wait()
                                }
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return -1
                            }
                        }
                    }
                    val cur = currentChunk!!
                    val avail = cur.size - currentOffset
                    copied = minOf(len, avail)
                    System.arraycopy(cur, currentOffset, b, off, copied)
                    currentOffset += copied
                    if (currentOffset >= cur.size) {
                        currentChunk = null
                        currentOffset = 0
                    }
                }
                if (toReplenishWire > 0) {
                    flushReadWindow(toReplenishWire)
                }
                return copied
            }
        }

        private fun flushReadWindowLocked(wireBytes: Int) {
            pendingStreamWindow += wireBytes
            val sendStream = if (pendingStreamWindow >= WINDOW_UPDATE_THRESHOLD) {
                val inc = pendingStreamWindow
                pendingStreamWindow = 0
                inc
            } else {
                0
            }
            replenishWindows(streamId, wireBytes, sendStream)
        }

        private fun flushReadWindow(wireBytes: Int) {
            val sendStream = synchronized(lock) {
                pendingStreamWindow += wireBytes
                if (pendingStreamWindow >= WINDOW_UPDATE_THRESHOLD) {
                    val inc = pendingStreamWindow
                    pendingStreamWindow = 0
                    inc
                } else {
                    0
                }
            }
            replenishWindows(streamId, wireBytes, sendStream)
        }

        override val outputStream: OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (isClosed) throw IOException("HTTP/2 stream closed")
                var offset = off
                var remaining = len
                while (remaining > 0) {
                    val chunk: Int
                    synchronized(flowLock) {
                        while (!isClosed && !remoteEnded && (connSendWindow <= 0 || sendWindow <= 0)) {
                            try {
                                flowLock.wait(2_000L)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                throw IOException("HTTP/2 write interrupted")
                            }
                            if (streamError != null) throw IOException(streamError)
                        }
                        if (isClosed) throw IOException("HTTP/2 stream closed")
                        streamError?.let { throw if (it is IOException) it else IOException(it) }
                        if (remoteEnded) throw IOException("HTTP/2 stream ended by peer")
                        chunk = minOf(remaining, peerMaxFrameSize, connSendWindow, sendWindow)
                        if (chunk <= 0) throw IOException("HTTP/2 send window unavailable")
                        connSendWindow -= chunk
                        sendWindow -= chunk
                    }
                    synchronized(writeLock) {
                        if (isClosed) throw IOException("HTTP/2 stream closed")
                        sendFrameLocked(TYPE_DATA, 0, streamId, b, offset, chunk)
                    }
                    offset += chunk
                    remaining -= chunk
                }
            }

            override fun flush() {
                synchronized(writeLock) {
                    if (!closed.get()) rawOut.flush()
                }
            }
        }

        override fun shutdownOutput() {
            synchronized(writeLock) {
                if (isClosed) return
                runCatching {
                    sendFrameLocked(TYPE_DATA, FLAG_END_STREAM, streamId, EMPTY, 0, 0)
                    rawOut.flush()
                }
            }
        }

        override fun close() {
            val needReset: Boolean
            val discardedWire: Int
            synchronized(lock) {
                if (localClosed) return
                localClosed = true
                needReset = !remoteEnded && !closed.get()
                discardedWire = drainQueueWireLenLocked()
                lock.notifyAll()
            }
            synchronized(flowLock) { flowLock.notifyAll() }
            if (discardedWire > 0) replenishConnWindow(discardedWire)
            if (needReset) {
                runCatching {
                    sendFrameAndFlush(TYPE_RST_STREAM, 0, streamId, RST_NO_ERROR_PAYLOAD, 0, 4)
                }
            }
            removeStream(streamId)
        }
    }

    private class DataChunk(val data: ByteArray, val wireLen: Int)

    internal class RstStreamException(val code: Int) : IOException("HTTP/2 RST_STREAM (code $code)")

    companion object {
        private val CLIENT_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
        private val EMPTY = ByteArray(0)
        private val RST_NO_ERROR_PAYLOAD = ByteArray(4)

        private const val DEFAULT_INITIAL_WINDOW = 65_535
        private const val LOCAL_STREAM_WINDOW = 4 * 1024 * 1024
        private const val LOCAL_CONN_WINDOW = 8 * 1024 * 1024
        private const val WINDOW_UPDATE_THRESHOLD = 512 * 1024
        private const val MAX_FRAME_SIZE = 16_384
        private const val MAX_ALLOWED_FRAME_SIZE = 1_048_576
        private const val MAX_STREAM_ID = 0x7FFF_F000
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val REUSED_HANDSHAKE_TIMEOUT_MS = 5_000L

        private const val TYPE_DATA = 0x0
        private const val TYPE_HEADERS = 0x1
        private const val TYPE_RST_STREAM = 0x3
        private const val TYPE_SETTINGS = 0x4
        private const val TYPE_PING = 0x6
        private const val TYPE_GOAWAY = 0x7
        private const val TYPE_WINDOW_UPDATE = 0x8
        private const val TYPE_CONTINUATION = 0x9

        private const val FLAG_END_STREAM = 0x1
        private const val FLAG_ACK = 0x1
        private const val FLAG_END_HEADERS = 0x4
        private const val FLAG_PADDED = 0x8
        private const val FLAG_PRIORITY = 0x20

        private const val ERR_NO_ERROR = 0
        private const val ERR_INTERNAL_ERROR = 2
        private const val ERR_REFUSED_STREAM = 7
        private const val ERR_CANCEL = 8
        private const val ERR_ENHANCE_YOUR_CALM = 11

        internal fun isAuthorityRejectionRstCode(code: Int): Boolean =
            code == ERR_NO_ERROR || code == ERR_INTERNAL_ERROR || code == ERR_CANCEL

        private fun stripPadding(payload: ByteArray, flags: Int): ByteArray {
            if ((flags and FLAG_PADDED) == 0 || payload.isEmpty()) return payload
            val padLen = payload[0].toInt() and 0xFF
            val end = (payload.size - padLen).coerceAtLeast(1)
            return payload.copyOfRange(1, end)
        }

        private fun encodeHpackHeader(out: ByteArrayOutputStream, name: String, value: String) {
            out.write(0x10)
            val nameBytes = name.toByteArray(StandardCharsets.ISO_8859_1)
            writeHpackInt(out, nameBytes.size, 7)
            out.write(nameBytes)
            val valueBytes = value.toByteArray(StandardCharsets.ISO_8859_1)
            writeHpackInt(out, valueBytes.size, 7)
            out.write(valueBytes)
        }

        private fun writeHpackInt(out: ByteArrayOutputStream, value: Int, prefixBits: Int) {
            val maxPrefix = (1 shl prefixBits) - 1
            if (value < maxPrefix) {
                out.write(value)
            } else {
                out.write(maxPrefix)
                var v = value - maxPrefix
                while (v >= 128) {
                    out.write((v and 0x7F) or 0x80)
                    v = v ushr 7
                }
                out.write(v)
            }
        }

        internal fun extractStatusFromHpack(payload: ByteArray, flags: Int): String {
            var pos = 0
            var end = payload.size
            if ((flags and FLAG_PADDED) != 0 && payload.isNotEmpty()) {
                val padLen = payload[0].toInt() and 0xFF
                pos = 1
                end = (payload.size - padLen).coerceAtLeast(pos)
            }
            if ((flags and FLAG_PRIORITY) != 0) {
                pos += 5
            }

            while (pos < end) {
                val b = payload[pos].toInt() and 0xFF
                when {
                    (b and 0x80) != 0 -> {
                        val (idx, next) = readHpackInt(payload, pos, end, 7)
                        pos = next
                        when (idx) {
                            8 -> return "200"
                            9 -> return "204"
                            10 -> return "206"
                            11 -> return "304"
                            12 -> return "400"
                            13 -> return "404"
                            14 -> return "500"
                        }
                    }
                    (b and 0x40) != 0 || (b and 0xF0) == 0x00 || (b and 0xF0) == 0x10 -> {
                        val prefix = if ((b and 0x40) != 0) 6 else 4
                        val (nameIdx, nextAfterIdx) = readHpackInt(payload, pos, end, prefix)
                        pos = nextAfterIdx
                        val name = if (nameIdx == 0) {
                            val (s, np) = readHpackString(payload, pos, end)
                            pos = np
                            s
                        } else if (nameIdx in 8..14) {
                            ":status"
                        } else {
                            ""
                        }
                        val (value, np2) = readHpackString(payload, pos, end)
                        pos = np2
                        if (name == ":status") return value
                    }
                    (b and 0xE0) == 0x20 -> {
                        val (_, next) = readHpackInt(payload, pos, end, 5)
                        pos = next
                    }
                    else -> break
                }
            }
            return ""
        }

        private fun readHpackInt(data: ByteArray, offset: Int, end: Int, prefixBits: Int): Pair<Int, Int> {
            val maxPrefix = (1 shl prefixBits) - 1
            var value = data[offset].toInt() and maxPrefix
            var pos = offset + 1
            if (value < maxPrefix) return value to pos
            var shift = 0
            while (pos < end) {
                val b = data[pos++].toInt() and 0xFF
                value += (b and 0x7F) shl shift
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return value to pos
        }

        private fun readHpackString(data: ByteArray, offset: Int, end: Int): Pair<String, Int> {
            if (offset >= end) return "" to offset
            val isHuffman = (data[offset].toInt() and 0x80) != 0
            val (len, start) = readHpackInt(data, offset, end, 7)
            val finish = (start + len).coerceAtMost(end)
            if (isHuffman) {
                return decodeSimpleHuffmanDigits(data, start, finish) to finish
            }
            return String(data, start, finish - start, StandardCharsets.ISO_8859_1) to finish
        }

        private fun decodeSimpleHuffmanDigits(data: ByteArray, start: Int, end: Int): String {
            var bitBuf = 0L
            var bitCount = 0
            val sb = StringBuilder()
            for (i in start until end) {
                bitBuf = (bitBuf shl 8) or (data[i].toLong() and 0xFFL)
                bitCount += 8
                while (bitCount >= 5) {
                    val top5 = ((bitBuf ushr (bitCount - 5)) and 0x1FL).toInt()
                    val digit = when {
                        top5 == 0 -> { bitCount -= 5; '0' }
                        top5 == 1 -> { bitCount -= 5; '1' }
                        top5 == 2 -> { bitCount -= 5; '2' }
                        bitCount >= 6 -> {
                            val top6 = ((bitBuf ushr (bitCount - 6)) and 0x3FL).toInt()
                            when (top6) {
                                0x0C -> { bitCount -= 6; '3' }
                                0x0D -> { bitCount -= 6; '4' }
                                0x0E -> { bitCount -= 6; '5' }
                                0x0F -> { bitCount -= 6; '6' }
                                0x10 -> { bitCount -= 6; '7' }
                                0x11 -> { bitCount -= 6; '8' }
                                0x12 -> { bitCount -= 6; '9' }
                                else -> return sb.toString()
                            }
                        }
                        else -> break
                    }
                    sb.append(digit)
                }
            }
            return sb.toString()
        }
    }
}
