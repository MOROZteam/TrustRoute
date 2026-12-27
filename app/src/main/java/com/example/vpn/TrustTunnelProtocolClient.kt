package com.example.vpn

import android.annotation.SuppressLint
import com.example.LocaleHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.random.Random

/**
 * Unified bidirectional byte stream abstraction for both HTTP/1.1 CONNECT sockets,
 * direct bypassed sockets, and HTTP/2 (h2) CONNECT streams.
 */
interface TunnelStream : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
    fun shutdownOutput()
    val isClosed: Boolean
}

class SocketTunnelStream(private val socket: Socket) : TunnelStream {
    override val inputStream: InputStream get() = socket.inputStream
    override val outputStream: OutputStream get() = socket.outputStream
    override val isClosed: Boolean get() = socket.isClosed

    override fun shutdownOutput() {
        runCatching {
            if (!socket.isClosed && !socket.isOutputShutdown) {
                socket.shutdownOutput()
            }
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }
}

/**
 * Minimal, spec-compliant single-stream HTTP/2 (RFC 7540) CONNECT tunnel over SSLSocket.
 * Required by official TrustTunnel endpoints that strictly negotiate ALPN "h2".
 */
class Http2ConnectTunnelStream(
    private val socket: SSLSocket,
    private val streamId: Int = 1
) : TunnelStream {

    private val rawIn = DataInputStream(BufferedInputStream(socket.inputStream, 32_768))
    private val rawOut = BufferedOutputStream(socket.outputStream, 32_768)
    private val writeLock = Any()
    @Volatile
    private var closed = false
    @Volatile
    private var remoteEnded = false
    private val pendingReadBuf = ByteArrayOutputStream()
    private var pendingReadPos = 0
    private var pendingBytes = ByteArray(0)
    private val frameHeaderIn = ByteArray(9)
    private val frameHeaderOut = ByteArray(9)
    private val windowUpdateOut = ByteArray(4)
    private var pendingConnWindow = 0
    private var pendingStreamWindow = 0

    override val isClosed: Boolean get() = closed || socket.isClosed

    override val inputStream: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n == -1) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            while (pendingReadPos >= pendingBytes.size) {
                if (remoteEnded || isClosed) return -1
                if (!readNextDataChunk()) return -1
            }
            val avail = pendingBytes.size - pendingReadPos
            val copy = minOf(len, avail)
            System.arraycopy(pendingBytes, pendingReadPos, b, off, copy)
            pendingReadPos += copy
            return copy
        }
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
                val chunk = minOf(remaining, MAX_FRAME_SIZE)
                sendFrame(TYPE_DATA, 0, streamId, b, offset, chunk)
                offset += chunk
                remaining -= chunk
            }
        }

        override fun flush() {
            synchronized(writeLock) {
                if (!isClosed) rawOut.flush()
            }
        }
    }

    /**
     * Performs HTTP/2 client preface, SETTINGS exchange, sends CONNECT HEADERS,
     * and returns the HTTP :status string (e.g., "200" or "407").
     */
    fun handshake(
        authority: String,
        proxyAuthHeader: String?,
        paddingHeader: String?,
        userAgent: String = "TrustRoute/Android"
    ): String {
        synchronized(writeLock) {
            // 1. Client connection preface
            rawOut.write(CLIENT_PREFACE)
            // 2. SETTINGS frame: initial window size 4 MB
            val settings = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
                .putShort(0x0004) // SETTINGS_INITIAL_WINDOW_SIZE
                .putInt(4 * 1024 * 1024)
                .array()
            sendFrameLocked(TYPE_SETTINGS, 0, 0, settings, 0, settings.size)
            // 3. Connection-level WINDOW_UPDATE (+4 MB)
            sendWindowUpdateLocked(0, 4 * 1024 * 1024)

            // 4. HPACK literal-without-indexing CONNECT headers (RFC 7540 §8.3: no :scheme, no :path)
            val hpack = ByteArrayOutputStream()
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
            sendFrameLocked(TYPE_HEADERS, FLAG_END_HEADERS, streamId, headerBlock, 0, headerBlock.size)
            rawOut.flush()
        }

        // Wait for server response HEADERS on streamId (with optional CONTINUATION reassembly)
        val headerBlock = ByteArrayOutputStream()
        var initialHeaderFlags = 0
        var waitingForContinuation = false
        while (!isClosed) {
            val frame = readFrame() ?: throw IOException(
                if (LocaleHelper.isRussian()) "Соединение HTTP/2 закрыто сервером" else "HTTP/2 connection closed by server"
            )
            when (frame.type) {
                TYPE_SETTINGS -> {
                    if ((frame.flags and FLAG_ACK) == 0) {
                        sendFrameAndFlush(TYPE_SETTINGS, FLAG_ACK, 0, EMPTY, 0, 0)
                    }
                }
                TYPE_PING -> {
                    if ((frame.flags and FLAG_ACK) == 0) {
                        sendFrameAndFlush(TYPE_PING, FLAG_ACK, 0, frame.payload, 0, frame.payload.size)
                    }
                }
                TYPE_GOAWAY -> {
                    throw IOException(
                        if (LocaleHelper.isRussian()) "Сервер HTTP/2 отправил GOAWAY" else "HTTP/2 server sent GOAWAY"
                    )
                }
                TYPE_RST_STREAM -> {
                    if (frame.streamId == streamId) {
                        val errCode = if (frame.payload.size >= 4) {
                            ByteBuffer.wrap(frame.payload).order(ByteOrder.BIG_ENDIAN).int
                        } else -1
                        throw IOException("HTTP/2 RST_STREAM (code $errCode)")
                    }
                }
                TYPE_HEADERS -> {
                    if (frame.streamId == streamId) {
                        headerBlock.reset()
                        initialHeaderFlags = frame.flags
                        headerBlock.write(frame.payload)
                        if ((frame.flags and FLAG_END_HEADERS) != 0) {
                            waitingForContinuation = false
                            val status = extractStatusFromHpack(headerBlock.toByteArray(), initialHeaderFlags)
                            if (status.isNotEmpty()) {
                                return status
                            }
                        } else {
                            waitingForContinuation = true
                        }
                    }
                }
                TYPE_CONTINUATION -> {
                    if (frame.streamId == streamId && waitingForContinuation) {
                        headerBlock.write(frame.payload)
                        if ((frame.flags and FLAG_END_HEADERS) != 0) {
                            waitingForContinuation = false
                            val status = extractStatusFromHpack(headerBlock.toByteArray(), initialHeaderFlags)
                            if (status.isNotEmpty()) {
                                return status
                            }
                        }
                    }
                }
                TYPE_DATA -> {
                    if (frame.streamId == streamId && frame.payload.isNotEmpty()) {
                        pendingReadBuf.write(frame.payload)
                        replenishWindow(frame.payload.size)
                    }
                }
            }
        }
        throw IOException(
            if (LocaleHelper.isRussian()) "HTTP/2 handshake прерван" else "HTTP/2 handshake interrupted"
        )
    }

    private fun readNextDataChunk(): Boolean {
        if (pendingReadBuf.size() > 0) {
            pendingBytes = pendingReadBuf.toByteArray()
            pendingReadBuf.reset()
            pendingReadPos = 0
            return true
        }
        while (!isClosed && !remoteEnded) {
            val frame = readFrame() ?: run {
                remoteEnded = true
                return false
            }
            when (frame.type) {
                TYPE_DATA -> {
                    if (frame.streamId == streamId) {
                        val data = stripPadding(frame.payload, frame.flags)
                        if (data.isNotEmpty()) {
                            pendingBytes = data
                            pendingReadPos = 0
                            replenishWindow(frame.payload.size)
                        }
                        if ((frame.flags and FLAG_END_STREAM) != 0) {
                            remoteEnded = true
                        }
                        if (data.isNotEmpty()) return true
                        if (remoteEnded) return false
                    }
                }
                TYPE_PING -> {
                    if ((frame.flags and FLAG_ACK) == 0) {
                        runCatching { sendFrameAndFlush(TYPE_PING, FLAG_ACK, 0, frame.payload, 0, frame.payload.size) }
                    }
                }
                TYPE_SETTINGS -> {
                    if ((frame.flags and FLAG_ACK) == 0) {
                        runCatching { sendFrameAndFlush(TYPE_SETTINGS, FLAG_ACK, 0, EMPTY, 0, 0) }
                    }
                }
                TYPE_RST_STREAM -> {
                    if (frame.streamId == streamId) {
                        remoteEnded = true
                        return false
                    }
                }
                TYPE_GOAWAY -> {
                    remoteEnded = true
                    return false
                }
            }
        }
        return false
    }

    private fun replenishWindow(bytesConsumed: Int) {
        if (bytesConsumed <= 0) return
        synchronized(writeLock) {
            if (isClosed) return
            pendingConnWindow += bytesConsumed
            pendingStreamWindow += bytesConsumed
            if (pendingConnWindow < WINDOW_UPDATE_THRESHOLD && pendingStreamWindow < WINDOW_UPDATE_THRESHOLD) {
                return
            }
            val connInc = pendingConnWindow
            val streamInc = pendingStreamWindow
            pendingConnWindow = 0
            pendingStreamWindow = 0
            runCatching {
                if (connInc > 0) sendWindowUpdateLocked(0, connInc)
                if (streamInc > 0) sendWindowUpdateLocked(streamId, streamInc)
                rawOut.flush()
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
        if (!closed) {
            closed = true
            if (!remoteEnded && !socket.isClosed) {
                runCatching {
                    synchronized(writeLock) {
                        sendFrameLocked(TYPE_RST_STREAM, 0, streamId, RST_NO_ERROR_PAYLOAD, 0, 4)
                        rawOut.flush()
                    }
                }
            }
            runCatching { socket.close() }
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
            val sId = (((frameHeaderIn[5].toInt() and 0x7F) shl 24) or
                ((frameHeaderIn[6].toInt() and 0xFF) shl 16) or
                ((frameHeaderIn[7].toInt() and 0xFF) shl 8) or
                (frameHeaderIn[8].toInt() and 0xFF))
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

    private fun sendFrame(type: Int, flags: Int, sId: Int, data: ByteArray, off: Int, len: Int) {
        synchronized(writeLock) {
            if (isClosed) throw IOException("HTTP/2 closed")
            sendFrameLocked(type, flags, sId, data, off, len)
        }
    }

    private fun sendFrameAndFlush(type: Int, flags: Int, sId: Int, data: ByteArray, off: Int, len: Int) {
        synchronized(writeLock) {
            if (isClosed) throw IOException("HTTP/2 closed")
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

    private fun stripPadding(payload: ByteArray, flags: Int): ByteArray {
        if ((flags and FLAG_PADDED) == 0 || payload.isEmpty()) return payload
        val padLen = payload[0].toInt() and 0xFF
        val end = (payload.size - padLen).coerceAtLeast(1)
        return payload.copyOfRange(1, end)
    }

    private fun encodeHpackHeader(out: ByteArrayOutputStream, name: String, value: String) {
        // Literal Header Field Never Indexed (0001 0000 = 0x10) with literal name & value (no Huffman)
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

    /**
     * Extracts HTTP :status from an HPACK response header block (supports static indices 8..14 & literal).
     */
    private fun extractStatusFromHpack(payload: ByteArray, flags: Int): String {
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
                // Indexed Header Field (1xxxxxxx)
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
                // Literal with Incremental Indexing (01xxxxxx) or Never/Without (0000xxxx / 0001xxxx)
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
                // Dynamic Table Size Update (001xxxxx)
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
            // Best-effort status digits aren't usually Huffman-encoded; skip safely
            return decodeSimpleHuffmanDigits(data, start, finish) to finish
        }
        return String(data, start, finish - start, StandardCharsets.ISO_8859_1) to finish
    }

    private fun decodeSimpleHuffmanDigits(data: ByteArray, start: Int, end: Int): String {
        // RFC 7541 Appendix B Huffman codes for ASCII digits 0..9 (used by :status on some servers)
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

    companion object {
        private val CLIENT_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
        private val EMPTY = ByteArray(0)
        private val RST_NO_ERROR_PAYLOAD = ByteArray(4)
        private const val MAX_FRAME_SIZE = 16_384
        private const val MAX_ALLOWED_FRAME_SIZE = 1_048_576 // 1 MB guard against corrupt frames
        private const val WINDOW_UPDATE_THRESHOLD = 512 * 1024 // batch until 512 KB (1/8th of 4 MB window)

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
    }
}

/**
 * Pure-Kotlin TrustTunnel wire-protocol client implementing:
 * - TLS transport with ALPN ("h2", "http/1.1"), custom SNI, and optional self-signed bypass
 * - Real HTTP/2 (h2) AND HTTP/1.1 CONNECT tunneling with Proxy-Authorization: Basic
 * - Optional randomized X-Padding header for DPI obfuscation
 * - DNS-over-TCP fallback inside TrustTunnel when UDP:53 is blocked
 * - _udp2 binary datagram framing per TrustTunnel PROTOCOL.md
 */
object TrustTunnelProtocolClient {

    private val insecureSocketFactory: SSLSocketFactory by lazy {
        val trustAll = arrayOf<TrustManager>(
            @SuppressLint("CustomX509TrustManager")
            object : X509ExtendedTrustManager() {
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) = Unit
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) = Unit
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) = Unit
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        )
        SSLContext.getInstance("TLS").apply {
            init(null, trustAll, SecureRandom())
            configureTlsSessionCache(this)
        }.socketFactory
    }

    private val defaultSocketFactory: SSLSocketFactory by lazy {
        runCatching {
            SSLContext.getInstance("TLS").apply {
                init(null, null, SecureRandom())
                configureTlsSessionCache(this)
            }.socketFactory
        }.getOrElse { SSLSocketFactory.getDefault() as SSLSocketFactory }
    }

    private fun configureTlsSessionCache(ctx: SSLContext) {
        runCatching {
            ctx.clientSessionContext?.apply {
                sessionCacheSize = 64
                sessionTimeout = 3600
            }
        }
    }

    private val pinnedFactoryCache = java.util.concurrent.ConcurrentHashMap<String, SSLSocketFactory>()

    private fun socketFactoryFor(profile: TrustTunnelProfile): SSLSocketFactory {
        if (profile.skipVerification) return insecureSocketFactory
        val certB64 = profile.certificateDerBase64
        if (certB64.isBlank()) return defaultSocketFactory

        return pinnedFactoryCache.getOrPut(certB64) {
            runCatching {
                val derBytes = Base64Compat.decode(certB64)
                val cf = CertificateFactory.getInstance("X.509")
                val certs = cf.generateCertificates(ByteArrayInputStream(derBytes))
                if (certs.isEmpty()) return@runCatching defaultSocketFactory

                val ks = KeyStore.getInstance(KeyStore.getDefaultType())
                ks.load(null, null)
                certs.forEachIndexed { idx, cert ->
                    ks.setCertificateEntry("tt_cert_$idx", cert)
                }
                val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                tmf.init(ks)
                SSLContext.getInstance("TLS").apply {
                    init(null, tmf.trustManagers, SecureRandom())
                    configureTlsSessionCache(this)
                }.socketFactory
            }.getOrDefault(defaultSocketFactory)
        }
    }

    suspend fun probeEndpoint(profile: TrustTunnelProfile): EndpointProbeResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        var stream: TunnelStream? = null
        try {
            val sslSocket = openTlsSocket(
                profile = profile,
                protectSocket = null,
                connectTimeoutMs = 8_000,
                readTimeoutMs = 8_000
            )
            val alpn = TlsAlpnCompat.getApplicationProtocol(sslSocket).ifBlank { "http/1.1" }
            val cipher = sslSocket.session.cipherSuite ?: ""
            val protocol = sslSocket.session.protocol ?: "TLS"
            val authHeader = buildProxyAuthHeader(profile)
            val padding = if (profile.usePadding) randomPadding(16, 40) else null

            val statusText: String
            if (alpn == "h2") {
                val h2 = Http2ConnectTunnelStream(sslSocket)
                stream = h2
                val code = h2.handshake("1.1.1.1:443", authHeader, padding)
                statusText = "HTTP/2 $code"
            } else {
                stream = SocketTunnelStream(sslSocket)
                statusText = sendHttp1ConnectHandshake(sslSocket, "1.1.1.1:443", authHeader, padding)
            }

            val rtt = System.currentTimeMillis() - startMs
            val ok = statusText.contains(" 200") || statusText == "200"
            EndpointProbeResult(
                success = ok,
                rttMs = rtt,
                statusLine = statusText,
                tlsInfo = "$protocol · $alpn · $cipher",
                error = when {
                    ok -> null
                    statusText.contains("407") -> if (LocaleHelper.isRussian()) {
                        "Неверный логин или пароль (407)"
                    } else {
                        "Invalid username or password (407)"
                    }
                    else -> if (LocaleHelper.isRussian()) {
                        "Ответ сервера: $statusText"
                    } else {
                        "Server response: $statusText"
                    }
                }
            )
        } catch (e: Exception) {
            val friendly = friendlyTlsError(e)
            EndpointProbeResult(
                success = false,
                rttMs = System.currentTimeMillis() - startMs,
                statusLine = "",
                error = friendly
            )
        } finally {
            stream?.close()
        }
    }

    /**
     * Opens a protected TrustTunnel TCP stream (multiplexes HTTP/2 h2 streams over persistent
     * pooled connections, falling back transparently to dedicated h2 or HTTP/1.1 CONNECT).
     */
    fun openTcpTunnel(
        profile: TrustTunnelProfile,
        dstHost: String,
        dstPort: Int,
        protectSocket: ((Socket) -> Boolean)? = null,
        ipv4Only: Boolean = false,
        readTimeoutMs: Int = DEFAULT_STREAM_READ_TIMEOUT_MS,
        poolScopeKey: String? = if (protectSocket != null) "vpn" else "proxy"
    ): TunnelStream {
        val authority = formatAuthority(dstHost, dstPort)
        val authHeader = buildProxyAuthHeader(profile)
        val padding = if (profile.usePadding) randomPadding(16, 40) else null

        if (poolScopeKey != null) {
            try {
                val pooled = Http2ConnectionPool.openConnectStream(
                    scopeKey = poolScopeKey,
                    profile = profile,
                    authority = authority,
                    authHeader = authHeader,
                    paddingHeader = padding,
                    protectSocket = protectSocket,
                    ipv4Only = ipv4Only,
                    readTimeoutMs = readTimeoutMs,
                    socketOpener = {
                        openTlsSocket(
                            profile = profile,
                            protectSocket = protectSocket,
                            connectTimeoutMs = 8_000,
                            readTimeoutMs = HANDSHAKE_READ_TIMEOUT_MS,
                            ipv4Only = ipv4Only
                        )
                    }
                )
                if (pooled != null) return pooled
            } catch (nonH2: Http2ConnectionPool.NonH2NegotiatedException) {
                val sslSocket = nonH2.socket
                return try {
                    val statusLine = sendHttp1ConnectHandshake(sslSocket, authority, authHeader, padding)
                    if (!statusLine.contains(" 200 ") && !statusLine.endsWith(" 200")) {
                        sslSocket.close()
                        throw IOException("TrustTunnel http/1.1 CONNECT $authority -> $statusLine")
                    }
                    sslSocket.soTimeout = readTimeoutMs
                    SocketTunnelStream(sslSocket)
                } catch (e: Exception) {
                    runCatching { sslSocket.close() }
                    throw e
                }
            }
        }

        val sslSocket = openTlsSocket(
            profile = profile,
            protectSocket = protectSocket,
            connectTimeoutMs = 8_000,
            readTimeoutMs = HANDSHAKE_READ_TIMEOUT_MS,
            ipv4Only = ipv4Only
        )
        val alpn = TlsAlpnCompat.getApplicationProtocol(sslSocket)

        return try {
            if (alpn == "h2") {
                DevDiagnosticsLog.d("TT-TCP", "dedicated h2 CONNECT $authority")
                val h2 = Http2ConnectTunnelStream(sslSocket)
                val status = h2.handshake(authority, authHeader, padding)
                DevDiagnosticsLog.d("TT-TCP", "dedicated h2 CONNECT $authority -> $status")
                if (status != "200") {
                    h2.close()
                    throw IOException("TrustTunnel h2 CONNECT $authority -> $status")
                }
                sslSocket.soTimeout = readTimeoutMs
                h2
            } else {
                DevDiagnosticsLog.d("TT-TCP", "http/1.1 CONNECT $authority (alpn=$alpn)")
                val statusLine = sendHttp1ConnectHandshake(sslSocket, authority, authHeader, padding)
                DevDiagnosticsLog.d("TT-TCP", "http/1.1 CONNECT $authority -> $statusLine")
                if (!statusLine.contains(" 200 ") && !statusLine.endsWith(" 200")) {
                    sslSocket.close()
                    throw IOException("TrustTunnel http/1.1 CONNECT $authority -> $statusLine")
                }
                sslSocket.soTimeout = readTimeoutMs
                SocketTunnelStream(sslSocket)
            }
        } catch (e: Exception) {
            runCatching { sslSocket.close() }
            throw e
        }
    }

    /**
     * Normalizes a destination host for TrustTunnel CONNECT:
     * - Trims whitespace, strips surrounding brackets and IPv6 zone IDs (e.g. %wlan0)
     * - Unwraps IPv4-mapped IPv6 literals (::ffff:a.b.c.d) to plain IPv4
     * - Compresses pure IPv6 literals to canonical RFC 5952 lowercase form
     */
    fun normalizeConnectHost(rawHost: String): String {
        var host = rawHost.trim()
        if (host.startsWith('[') && host.endsWith(']') && host.length > 2) {
            host = host.substring(1, host.length - 1).trim()
        }
        val zoneIdx = host.indexOf('%')
        if (zoneIdx > 0) {
            host = host.substring(0, zoneIdx)
        }
        if (':' !in host) return host.trimEnd('.')

        val bytes = parseIpv6Bytes(host) ?: return host
        // Unwrap IPv4-mapped IPv6 (::ffff:0:0/96) to plain IPv4 for IPv4-only endpoints
        var isV4Mapped = true
        for (i in 0 until 10) {
            if (bytes[i] != 0.toByte()) {
                isV4Mapped = false
                break
            }
        }
        if (isV4Mapped && bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()) {
            return "${bytes[12].toInt() and 0xFF}.${bytes[13].toInt() and 0xFF}.${bytes[14].toInt() and 0xFF}.${bytes[15].toInt() and 0xFF}"
        }
        return formatIpv6Canonical(bytes)
    }

    /**
     * Returns true when [rawHost] represents a pure IPv6 literal (not IPv4-mapped).
     */
    fun isIpv6Literal(rawHost: String): Boolean {
        val normalized = normalizeConnectHost(rawHost)
        return ':' in normalized && parseIpv6Bytes(normalized) != null
    }

    /**
     * Formats an RFC 3986 / TrustTunnel CONNECT :authority header value (never double-brackets IPv6).
     */
    fun formatAuthority(dstHost: String, dstPort: Int): String {
        val cleanHost = normalizeConnectHost(dstHost)
        return if (':' in cleanHost) "[$cleanHost]:$dstPort" else "$cleanHost:$dstPort"
    }

    /**
     * Safely parses [host]:port, [ipv6]:port, bare ipv6, or bare host strings.
     */
    fun parseHostAndPort(rawAddress: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = rawAddress.trim()
        if (trimmed.isEmpty()) return "" to defaultPort
        if (trimmed.startsWith('[')) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx > 1) {
                val host = normalizeConnectHost(trimmed.substring(1, closeIdx))
                val port = if (closeIdx + 1 < trimmed.length && trimmed[closeIdx + 1] == ':') {
                    trimmed.substring(closeIdx + 2).toIntOrNull() ?: defaultPort
                } else {
                    defaultPort
                }
                return host to port
            }
        }
        val firstColon = trimmed.indexOf(':')
        val lastColon = trimmed.lastIndexOf(':')
        return when {
            firstColon == -1 -> trimmed to defaultPort
            firstColon == lastColon -> {
                val host = trimmed.substring(0, lastColon)
                val port = trimmed.substring(lastColon + 1).toIntOrNull() ?: defaultPort
                host to port
            }
            else -> normalizeConnectHost(trimmed) to defaultPort
        }
    }

    fun isRstStreamError(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur.message?.contains("RST_STREAM", ignoreCase = true) == true) return true
            cur = cur.cause
        }
        return false
    }

    /**
     * Returns true when a CONNECT error (HTTP/2 or HTTP/1.1) warrants retrying with the
     * alternate target host (e.g. destination IP instead of SNI, or vice versa).
     */
    fun isRetryableConnectError(error: Throwable): Boolean {
        val msg = error.message ?: return false
        if (msg.contains("RST_STREAM", ignoreCase = true)) return true
        if (msg.contains("-> 40") || msg.contains("-> 50")) return true
        return HTTP1_RETRYABLE_STATUS_REGEX.containsMatchIn(msg)
    }

    private val HTTP1_RETRYABLE_STATUS_REGEX = Regex("-> HTTP/1\\.[01] [45]0\\d\\b", RegexOption.IGNORE_CASE)

    private fun parseIpv6Bytes(text: String): ByteArray? {
        val input = text.trim().lowercase()
        if (input.isEmpty() || ':' !in input) return null
        val halves = input.split("::")
        if (halves.size > 2) return null

        fun parseGroups(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val tokens = part.split(':')
            val groups = ArrayList<Int>(8)
            for (i in tokens.indices) {
                val token = tokens[i]
                if ('.' in token) {
                    if (i != tokens.lastIndex) return null
                    val octets = token.split('.')
                    if (octets.size != 4) return null
                    val b = IntArray(4)
                    for (j in 0 until 4) {
                        val v = octets[j].toIntOrNull() ?: return null
                        if (v !in 0..255) return null
                        b[j] = v
                    }
                    groups.add((b[0] shl 8) or b[1])
                    groups.add((b[2] shl 8) or b[3])
                } else {
                    if (token.isEmpty() || token.length > 4) return null
                    val v = token.toIntOrNull(16) ?: return null
                    if (v !in 0..0xFFFF) return null
                    groups.add(v)
                }
            }
            return groups
        }

        val groups = if (halves.size == 2) {
            val left = parseGroups(halves[0]) ?: return null
            val right = parseGroups(halves[1]) ?: return null
            val missing = 8 - (left.size + right.size)
            if (missing < 1) return null
            ArrayList<Int>(8).apply {
                addAll(left)
                repeat(missing) { add(0) }
                addAll(right)
            }
        } else {
            val full = parseGroups(halves[0]) ?: return null
            if (full.size != 8) return null
            full
        }

        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
        return out
    }

    private fun formatIpv6Canonical(bytes: ByteArray): String {
        val groups = IntArray(8) { i ->
            ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
        }
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in 0 until 8) {
            if (groups[i] == 0) {
                if (curStart == -1) {
                    curStart = i
                    curLen = 1
                } else {
                    curLen++
                }
                if (curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) {
            return groups.joinToString(":") { it.toString(16) }
        }
        val sb = StringBuilder()
        for (i in 0 until bestStart) {
            if (i > 0) sb.append(':')
            sb.append(groups[i].toString(16))
        }
        sb.append("::")
        val after = bestStart + bestLen
        for (i in after until 8) {
            if (i > after) sb.append(':')
            sb.append(groups[i].toString(16))
        }
        return sb.toString()
    }

    /**
     * Sends a raw DNS query over TCP (RFC 1035 2-byte length prefix) through the TrustTunnel endpoint.
     */
    fun resolveDnsOverTunnel(
        profile: TrustTunnelProfile,
        dnsServerIp: String,
        queryPayload: ByteArray,
        protectSocket: ((Socket) -> Boolean)? = null,
        ipv4Only: Boolean = false,
        poolScopeKey: String? = if (protectSocket != null) "vpn" else "proxy"
    ): ByteArray {
        val effectiveDns = if (ipv4Only && isIpv6Literal(dnsServerIp)) "1.1.1.1" else dnsServerIp
        val startedAt = System.currentTimeMillis()
        openTcpTunnel(
            profile = profile,
            dstHost = effectiveDns,
            dstPort = 53,
            protectSocket = protectSocket,
            ipv4Only = ipv4Only,
            readTimeoutMs = DNS_READ_TIMEOUT_MS,
            poolScopeKey = poolScopeKey
        ).use { stream ->
            val frame = ByteArray(2 + queryPayload.size)
            frame[0] = ((queryPayload.size ushr 8) and 0xFF).toByte()
            frame[1] = (queryPayload.size and 0xFF).toByte()
            System.arraycopy(queryPayload, 0, frame, 2, queryPayload.size)
            stream.outputStream.write(frame)
            stream.outputStream.flush()

            val dis = DataInputStream(stream.inputStream)
            val respLen = dis.readUnsignedShort()
            val resp = ByteArray(respLen)
            dis.readFully(resp)
            DevDiagnosticsLog.d("TT-DNS", "tcp:53 $effectiveDns ok ${resp.size}B in ${System.currentTimeMillis() - startedAt}ms pooled=${poolScopeKey != null}")
            return resp
        }
    }

    /**
     * Resolves public IPv4 (A) records for [domain] over the encrypted TrustTunnel TCP:53 stream.
     * Returns filtered IPv4 addresses paired with the clamped DNS TTL in seconds.
     */
    fun resolveDomainIpv4sOverTunnel(
        profile: TrustTunnelProfile,
        domain: String,
        dnsServerIp: String,
        protectSocket: ((Socket) -> Boolean)? = null,
        ipv4Only: Boolean = false
    ): Pair<List<String>, Long> {
        val txId = Random.nextInt(1, 0xFFFF)
        val query = PacketParser.buildDnsQuery(domain, qtype = 1, txId = txId) ?: return emptyList<String>() to 0L
        val resp = resolveDnsOverTunnel(
            profile = profile,
            dnsServerIp = dnsServerIp,
            queryPayload = query,
            protectSocket = protectSocket,
            ipv4Only = ipv4Only
        )
        val ips = PacketParser.extractDnsAnswerIpv4s(resp).filter { PacketParser.isUsablePublicIpv4(it) }.distinct()
        val ttl = PacketParser.extractDnsCacheTtlSeconds(resp)
        return ips to ttl
    }

    /**
     * Opens a protected direct TCP socket bypassing the VPN interface.
     */
    fun openDirectTcp(
        dstHost: String,
        dstPort: Int,
        protectSocket: ((Socket) -> Boolean)? = null,
        ipv4Only: Boolean = false
    ): TunnelStream {
        val socket = Socket()
        return try {
            protectSocket?.invoke(socket)
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = DEFAULT_STREAM_READ_TIMEOUT_MS
            val endpoint = resolveSocketAddress(dstHost, dstPort, ipv4Only)
            socket.connect(endpoint, 8_000)
            SocketTunnelStream(socket)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /**
     * Opens a persistent TrustTunnel _udp2 multiplexed UDP datagram stream.
     * Uses a bounded handshake timeout, then infinite read timeout + TCP keep-alive so long-lived WebRTC sessions stay open.
     */
    fun openUdp2Tunnel(
        profile: TrustTunnelProfile,
        protectSocket: ((Socket) -> Boolean)? = null,
        ipv4Only: Boolean = false
    ): TunnelStream {
        val sslSocket = openTlsSocket(
            profile = profile,
            protectSocket = protectSocket,
            connectTimeoutMs = 8_000,
            readTimeoutMs = HANDSHAKE_READ_TIMEOUT_MS,
            ipv4Only = ipv4Only
        )
        val alpn = TlsAlpnCompat.getApplicationProtocol(sslSocket)
        val authHeader = buildProxyAuthHeader(profile)
        val padding = if (profile.usePadding) randomPadding(16, 40) else null
        val ua = "TrustRoute/Android"

        return try {
            if (alpn == "h2") {
                val h2 = Http2ConnectTunnelStream(sslSocket)
                val status = h2.handshake("_udp2", authHeader, padding, userAgent = ua)
                if (status != "200") {
                    h2.close()
                    throw IOException("TrustTunnel h2 CONNECT _udp2 -> $status")
                }
                sslSocket.soTimeout = 0
                h2
            } else {
                val statusLine = sendHttp1ConnectHandshake(sslSocket, "_udp2", authHeader, padding, userAgent = ua)
                if (!statusLine.contains(" 200 ") && !statusLine.endsWith(" 200")) {
                    sslSocket.close()
                    throw IOException("TrustTunnel http/1.1 CONNECT _udp2 -> $statusLine")
                }
                sslSocket.soTimeout = 0
                SocketTunnelStream(sslSocket)
            }
        } catch (e: Exception) {
            runCatching { sslSocket.close() }
            throw e
        }
    }

    /**
     * Decoded incoming UDP datagram frame from TrustTunnel _udp2 (Endpoint -> Client).
     * Per PROTOCOL.md, incoming frames omit the App Name fields.
     */
    data class Udp2Frame(
        val srcIp16: ByteArray,
        val srcPort: Int,
        val dstIp16: ByteArray,
        val dstPort: Int,
        val payload: ByteArray
    ) {
        val srcIpv4: ByteArray? get() = extractIpv4From16(srcIp16)
        val dstIpv4: ByteArray? get() = extractIpv4From16(dstIp16)
    }

    /**
     * Reads one incoming _udp2 frame (big-endian):
     * [Length:4][SrcIP:16][SrcPort:2][DstIP:16][DstPort:2][Payload:Length-36]
     */
    fun decodeUdp2Frame(input: DataInputStream): Udp2Frame? {
        val bodyLength = try {
            input.readInt()
        } catch (_: IOException) {
            return null
        }
        if (bodyLength < UDP2_INCOMING_HEADER_LEN || bodyLength > UDP2_MAX_FRAME_BODY) {
            throw IOException(
                if (LocaleHelper.isRussian()) "Некорректная длина _udp2 кадра: $bodyLength"
                else "Invalid _udp2 frame length: $bodyLength"
            )
        }
        val body = ByteArray(bodyLength)
        input.readFully(body)
        val srcIp16 = body.copyOfRange(0, 16)
        val srcPort = ((body[16].toInt() and 0xFF) shl 8) or (body[17].toInt() and 0xFF)
        val dstIp16 = body.copyOfRange(18, 34)
        val dstPort = ((body[34].toInt() and 0xFF) shl 8) or (body[35].toInt() and 0xFF)
        val payload = body.copyOfRange(UDP2_INCOMING_HEADER_LEN, bodyLength)
        return Udp2Frame(srcIp16, srcPort, dstIp16, dstPort, payload)
    }

    /**
     * Extracts IPv4 bytes from a 16-byte TrustTunnel address (accepts both zero-padded and ::ffff: IPv4-mapped).
     */
    fun extractIpv4From16(ip16: ByteArray): ByteArray? {
        if (ip16.size == 4) return ip16
        if (ip16.size != 16) return null
        for (i in 0 until 10) {
            if (ip16[i] != 0.toByte()) return null
        }
        val isZeroPadded = ip16[10] == 0.toByte() && ip16[11] == 0.toByte()
        val isV4Mapped = ip16[10] == 0xFF.toByte() && ip16[11] == 0xFF.toByte()
        if (!isZeroPadded && !isV4Mapped) return null
        return ip16.copyOfRange(12, 16)
    }

    /**
     * Encodes an outgoing TrustTunnel _udp2 binary datagram frame (big-endian).
     */
    fun encodeUdp2Frame(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        payload: ByteArray,
        appName: String = ""
    ): ByteArray {
        val rawApp = if (appName.isEmpty()) EMPTY_BYTES else appName.toByteArray(StandardCharsets.UTF_8)
        val appLen = rawApp.size.coerceAtMost(255)
        val bodyLength = 16 + 2 + 16 + 2 + 1 + appLen + payload.size
        val buf = ByteBuffer.allocate(4 + bodyLength).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(bodyLength)
        putIp16(buf, srcIp)
        buf.putShort(srcPort.toShort())
        putIp16(buf, dstIp)
        buf.putShort(dstPort.toShort())
        buf.put(appLen.toByte())
        if (appLen > 0) buf.put(rawApp, 0, appLen)
        buf.put(payload)
        return buf.array()
    }

    private fun putIp16(buf: ByteBuffer, ip: ByteArray) {
        if (ip.size == 16) {
            buf.put(ip)
        } else {
            buf.putLong(0L)
            buf.putInt(0)
            if (ip.size == 4) buf.put(ip) else buf.putInt(0)
        }
    }

    private val EMPTY_BYTES = ByteArray(0)

    private const val UDP2_INCOMING_HEADER_LEN = 16 + 2 + 16 + 2 // 36 bytes
    private const val UDP2_MAX_FRAME_BODY = 65_600

    const val DEFAULT_STREAM_READ_TIMEOUT_MS = 300_000
    private const val HANDSHAKE_READ_TIMEOUT_MS = 10_000
    private const val DNS_READ_TIMEOUT_MS = 5_000

    private fun openTlsSocket(
        profile: TrustTunnelProfile,
        protectSocket: ((Socket) -> Boolean)?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        ipv4Only: Boolean = false
    ): SSLSocket {
        val rawSocket = Socket()
        var sslSocket: SSLSocket? = null
        return try {
            rawSocket.tcpNoDelay = true
            rawSocket.keepAlive = true
            protectSocket?.invoke(rawSocket)
            val connectHost = profile.effectiveHost
            val connectPort = profile.effectivePort
            val endpoint = resolveSocketAddress(connectHost, connectPort, ipv4Only)
            rawSocket.connect(endpoint, connectTimeoutMs)

            val factory = socketFactoryFor(profile)
            val sni = profile.effectiveSni.ifBlank { connectHost }
            val created = factory.createSocket(rawSocket, sni, connectPort, true) as SSLSocket
            sslSocket = created
            created.soTimeout = readTimeoutMs

            val params: SSLParameters = created.sslParameters
            if (sni.isNotBlank() && sni.any { it.isLetter() }) {
                params.serverNames = listOf(SNIHostName(sni))
            }
            // Advertise both h2 and http/1.1 so official TrustTunnelEndpoint (h2-only) & HTTP/1.1 proxies both work
            TlsAlpnCompat.setApplicationProtocols(params, created, arrayOf("h2", "http/1.1"))
            if (!profile.skipVerification && profile.certificateDerBase64.isBlank()) {
                params.endpointIdentificationAlgorithm = "HTTPS"
            }
            created.sslParameters = params
            created.startHandshake()
            created
        } catch (e: Exception) {
            runCatching { sslSocket?.close() }
            runCatching { rawSocket.close() }
            throw e
        }
    }

    private fun resolveSocketAddress(host: String, port: Int, ipv4Only: Boolean): InetSocketAddress {
        val cleanHost = normalizeConnectHost(host)
        if (!ipv4Only) {
            return InetSocketAddress(cleanHost, port)
        }
        if (isIpv6Literal(cleanHost)) {
            throw IOException(
                if (LocaleHelper.isRussian()) "IPv6 отключён в настройках" else "IPv6 is disabled in settings"
            )
        }
        val ipv4 = InetAddress.getAllByName(cleanHost).firstOrNull { it is Inet4Address }
            ?: throw IOException(
                if (LocaleHelper.isRussian()) "IPv4-адрес не найден для $cleanHost" else "No IPv4 address found for $cleanHost"
            )
        return InetSocketAddress(ipv4, port)
    }

    fun friendlyTlsError(e: Throwable, russian: Boolean = LocaleHelper.isRussian()): String {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is CertPathValidatorException || cur.message?.contains("CertPathValidator") == true) {
                return if (russian) {
                    "Недоверенный TLS-сертификат (self-signed). Включите «Пропустить TLS» в настройках сервера."
                } else {
                    "Untrusted TLS certificate (self-signed). Enable “Skip TLS” in server settings."
                }
            }
            if (cur.message?.contains("HTTP/2 RST_STREAM (code 0)", ignoreCase = true) == true) {
                return if (russian) {
                    "Сервер отклонил поток (HTTP/2 RST_STREAM, code 0)"
                } else {
                    "Endpoint rejected stream (HTTP/2 RST_STREAM, code 0)"
                }
            }
            cur = cur.cause
        }
        return e.message ?: e.javaClass.simpleName
    }

    @Volatile
    private var cachedAuthPair: Pair<String, String>? = null

    private fun buildProxyAuthHeader(profile: TrustTunnelProfile): String? {
        if (profile.username.isBlank() && profile.password.isBlank()) return null
        val creds = "${profile.username}:${profile.password}"
        val cached = cachedAuthPair
        if (cached != null && cached.first == creds) return cached.second
        val encoded = Base64Compat.encode(creds.toByteArray(StandardCharsets.UTF_8))
        val header = "Basic $encoded"
        cachedAuthPair = creds to header
        return header
    }

    private fun sendHttp1ConnectHandshake(
        socket: SSLSocket,
        authority: String,
        authHeader: String?,
        paddingHeader: String?,
        userAgent: String = "TrustRoute/Android"
    ): String {
        val req = buildString {
            append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
            append("Host: ").append(authority).append("\r\n")
            append("User-Agent: ").append(userAgent).append("\r\n")
            if (!authHeader.isNullOrBlank()) {
                append("Proxy-Authorization: ").append(authHeader).append("\r\n")
            }
            if (!paddingHeader.isNullOrBlank()) {
                append("X-Padding: ").append(paddingHeader).append("\r\n")
            }
            append("Connection: keep-alive\r\n")
            append("\r\n")
        }
        val out = socket.outputStream
        out.write(req.toByteArray(StandardCharsets.ISO_8859_1))
        out.flush()

        val input = socket.inputStream
        val headerBuf = ByteArrayOutputStream()
        var state = 0
        while (headerBuf.size() < 16 * 1024) {
            val b = input.read()
            if (b == -1) throw IOException(
                if (LocaleHelper.isRussian()) "Соединение закрыто сервером до ответа CONNECT"
                else "Connection closed by server before CONNECT response"
            )
            headerBuf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> break
                b == '\r'.code -> 1
                else -> 0
            }
        }
        val responseText = headerBuf.toString(StandardCharsets.ISO_8859_1.name())
        return responseText.lineSequence().firstOrNull()?.trim().orEmpty()
    }

    private fun randomPadding(minLen: Int, maxLen: Int): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val len = Random.nextInt(minLen, maxLen + 1)
        val sb = StringBuilder(len)
        repeat(len) { sb.append(alphabet[Random.nextInt(alphabet.length)]) }
        return sb.toString()
    }
}
