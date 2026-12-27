package com.example.vpn

import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket

/**
 * Pure-Kotlin RFC 4648 Base64 helper compatible with Android API 24+ (no java.util.Base64 API 26 requirement)
 * and plain JVM unit tests (no android.util.Base64 stub errors).
 */
internal object Base64Compat {
    private const val STD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private val DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in STD_ALPHABET.indices) {
            this[STD_ALPHABET[i].code] = i
        }
        this['-'.code] = 62
        this['_'.code] = 63
    }

    fun encode(data: ByteArray): String = encodeInternal(data, STD_ALPHABET, pad = true)

    fun encodeUrlNoPadding(data: ByteArray): String = encodeInternal(data, URL_ALPHABET, pad = false)

    private fun encodeInternal(data: ByteArray, alphabet: String, pad: Boolean): String {
        if (data.isEmpty()) return ""
        val outLen = ((data.size + 2) / 3) * 4
        val sb = StringBuilder(outLen)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val hasB1 = i + 1 < data.size
            val hasB2 = i + 2 < data.size
            val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(alphabet[(triple ushr 18) and 0x3F])
            sb.append(alphabet[(triple ushr 12) and 0x3F])
            if (hasB1) {
                sb.append(alphabet[(triple ushr 6) and 0x3F])
            } else if (pad) {
                sb.append('=')
            }
            if (hasB2) {
                sb.append(alphabet[triple and 0x3F])
            } else if (pad) {
                sb.append('=')
            }
            i += 3
        }
        return sb.toString()
    }

    fun decode(input: String): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        val clean = ArrayList<Int>(input.length)
        var sawPadding = false
        for (ch in input) {
            when {
                ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t' -> continue
                ch == '=' -> {
                    sawPadding = true
                }
                else -> {
                    if (sawPadding || ch.code >= 128) {
                        throw IllegalArgumentException("Invalid Base64 character")
                    }
                    val v = DECODE_TABLE[ch.code]
                    if (v < 0) {
                        throw IllegalArgumentException("Invalid Base64 character")
                    }
                    clean.add(v)
                }
            }
        }
        if (clean.isEmpty()) return ByteArray(0)
        val rem = clean.size % 4
        if (rem == 1) {
            throw IllegalArgumentException("Invalid Base64 length")
        }
        val out = ByteArrayOutputStream((clean.size * 3) / 4)
        var i = 0
        while (i + 4 <= clean.size) {
            val n = (clean[i] shl 18) or (clean[i + 1] shl 12) or (clean[i + 2] shl 6) or clean[i + 3]
            out.write((n ushr 16) and 0xFF)
            out.write((n ushr 8) and 0xFF)
            out.write(n and 0xFF)
            i += 4
        }
        when (rem) {
            2 -> {
                val n = (clean[i] shl 18) or (clean[i + 1] shl 12)
                out.write((n ushr 16) and 0xFF)
            }
            3 -> {
                val n = (clean[i] shl 18) or (clean[i + 1] shl 12) or (clean[i + 2] shl 6)
                out.write((n ushr 16) and 0xFF)
                out.write((n ushr 8) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

/**
 * ALPN compatibility helper for Android API 24-28 (where SSLParameters.setApplicationProtocols
 * and SSLSocket.getApplicationProtocol were not yet added to the public SDK) and API 29+.
 */
internal object TlsAlpnCompat {
    fun setApplicationProtocols(params: SSLParameters, socket: SSLSocket, protocols: Array<String>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            params.applicationProtocols = protocols
            return
        }
        // Try standard Java 9+ API via reflection first (covers Android 9 / JVM unit tests)
        val setOnParamsOk = runCatching {
            val m = params.javaClass.getMethod("setApplicationProtocols", Array<String>::class.java)
            m.invoke(params, protocols)
        }.isSuccess
        if (setOnParamsOk) return

        // Conscrypt fallback for Android 7.0-8.1 (length-prefixed ALPN wire list)
        runCatching {
            val wire = encodeAlpnWire(protocols)
            val m = socket.javaClass.getMethod("setAlpnProtocols", ByteArray::class.java)
            m.invoke(socket, wire)
        }
    }

    fun getApplicationProtocol(socket: SSLSocket): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return socket.applicationProtocol.orEmpty()
        }
        runCatching {
            val m = socket.javaClass.getMethod("getApplicationProtocol")
            val res = m.invoke(socket) as? String
            if (!res.isNullOrEmpty()) return res
        }
        runCatching {
            val m = socket.javaClass.getMethod("getAlpnSelectedProtocol")
            val bytes = m.invoke(socket) as? ByteArray
            if (bytes != null && bytes.isNotEmpty()) {
                return String(bytes, StandardCharsets.US_ASCII)
            }
        }
        return ""
    }

    private fun encodeAlpnWire(protocols: Array<String>): ByteArray {
        val out = ByteArrayOutputStream()
        for (proto in protocols) {
            val bytes = proto.toByteArray(StandardCharsets.US_ASCII)
            if (bytes.isEmpty() || bytes.size > 255) continue
            out.write(bytes.size)
            out.write(bytes)
        }
        return out.toByteArray()
    }
}
