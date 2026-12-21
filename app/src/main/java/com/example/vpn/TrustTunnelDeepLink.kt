package com.example.vpn

import com.example.LocaleHelper
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Spec-accurate parser and encoder for official TrustTunnel deep-link URIs:
 * tt://?<base64url-no-padding TLV payload>
 *
 * TLV Tags (from TrustTunnel/DEEP_LINK.md):
 *   0x00 version (varint)
 *   0x01 hostname (UTF-8 string)
 *   0x02 addresses (UTF-8 string, repeatable: ip:port)
 *   0x03 custom_sni (UTF-8 string)
 *   0x04 has_ipv6 (1-byte bool)
 *   0x05 username (UTF-8 string)
 *   0x06 password (UTF-8 string)
 *   0x07 skip_verification (1-byte bool)
 *   0x0B name / display_name (UTF-8 string)
 *   0x0E subscription_url (UTF-8 string)
 */
object TrustTunnelDeepLink {
    private const val TAG_VERSION = 0x00
    private const val TAG_HOSTNAME = 0x01
    private const val TAG_ADDRESS = 0x02
    private const val TAG_CUSTOM_SNI = 0x03
    private const val TAG_HAS_IPV6 = 0x04
    private const val TAG_USERNAME = 0x05
    private const val TAG_PASSWORD = 0x06
    private const val TAG_SKIP_VERIFICATION = 0x07
    private const val TAG_CERTIFICATE = 0x08
    private const val TAG_NAME = 0x0B

    fun parse(uriString: String): Result<TrustTunnelProfile> = runCatching {
        val trimmed = uriString.trim()
        require(trimmed.startsWith("tt://", ignoreCase = true)) {
            if (LocaleHelper.isRussian()) "Ссылка должна начинаться с tt://" else "Link must start with tt://"
        }
        val payloadPart = trimmed
            .substringAfter("://")
            .removePrefix("?")
            .trim()
        require(payloadPart.isNotEmpty()) {
            if (LocaleHelper.isRussian()) "Пустой payload в tt:// ссылке" else "Empty payload in tt:// link"
        }

        val normalizedB64 = payloadPart
            .replace('-', '+')
            .replace('_', '/')
        val padded = when (normalizedB64.length % 4) {
            2 -> "$normalizedB64=="
            3 -> "$normalizedB64="
            else -> normalizedB64
        }
        val bytes = Base64.getDecoder().decode(padded)

        var hostname = ""
        val addresses = ArrayList<String>()
        var customSni = ""
        var hasIpv6 = false
        var username = ""
        var password = ""
        var skipVerification = false
        var certificateDerBase64 = ""
        var displayName = ""

        var pos = 0
        while (pos < bytes.size) {
            val (tag, nextAfterTag) = readTlsVarint(bytes, pos)
            val (length, nextAfterLen) = readTlsVarint(bytes, nextAfterTag)
            val valueEnd = nextAfterLen + length
            require(length >= 0 && valueEnd <= bytes.size) {
                if (LocaleHelper.isRussian()) "Повреждённый TLV-блок в tt:// ссылке" else "Corrupted TLV block in tt:// link"
            }

            when (tag) {
                TAG_VERSION -> Unit // ignored safely
                TAG_HOSTNAME -> hostname = String(bytes, nextAfterLen, length, StandardCharsets.UTF_8)
                TAG_ADDRESS -> addresses.add(String(bytes, nextAfterLen, length, StandardCharsets.UTF_8))
                TAG_CUSTOM_SNI -> customSni = String(bytes, nextAfterLen, length, StandardCharsets.UTF_8)
                TAG_HAS_IPV6 -> if (length >= 1) hasIpv6 = bytes[nextAfterLen].toInt() != 0
                TAG_USERNAME -> username = String(bytes, nextAfterLen, length, StandardCharsets.UTF_8)
                TAG_PASSWORD -> password = String(bytes, nextAfterLen, length, StandardCharsets.UTF_8)
                TAG_SKIP_VERIFICATION -> if (length >= 1) skipVerification = bytes[nextAfterLen].toInt() != 0
                TAG_CERTIFICATE -> if (length > 0) {
                    val certBytes = bytes.copyOfRange(nextAfterLen, valueEnd)
                    certificateDerBase64 = Base64.getEncoder().encodeToString(certBytes)
                }
                TAG_NAME -> displayName = String(bytes, nextAfterLen, length, StandardCharsets.UTF_8)
                else -> Unit // skip unknown future tags safely
            }
            pos = valueEnd
        }

        require(hostname.isNotBlank() || addresses.isNotEmpty()) {
            if (LocaleHelper.isRussian()) "В tt:// ссылке отсутствуют hostname и addresses" else "Missing hostname and addresses in tt:// link"
        }

        val firstAddr = addresses.firstOrNull().orEmpty()
        val (parsedAddrHost, parsedPort) = TrustTunnelProtocolClient.parseHostAndPort(firstAddr, defaultPort = 443)
        val finalHost = hostname.ifBlank { parsedAddrHost }
        val finalName = displayName.ifBlank { finalHost }

        TrustTunnelProfile(
            name = finalName,
            hostname = finalHost,
            address = firstAddr,
            port = parsedPort,
            customSni = customSni,
            username = username,
            password = password,
            hasIpv6 = hasIpv6,
            skipVerification = skipVerification,
            certificateDerBase64 = certificateDerBase64
        )
    }

    fun encode(profile: TrustTunnelProfile): String {
        val out = ByteArrayOutputStream()
        writeTlvVarint(out, TAG_VERSION, 1)
        if (profile.hostname.isNotBlank()) {
            writeTlvString(out, TAG_HOSTNAME, profile.hostname.trim())
        }
        val addrValue = profile.address.trim().ifBlank {
            "${profile.hostname.trim()}:${profile.port}"
        }
        writeTlvString(out, TAG_ADDRESS, addrValue)
        if (profile.customSni.isNotBlank()) {
            writeTlvString(out, TAG_CUSTOM_SNI, profile.customSni.trim())
        }
        writeTlvBool(out, TAG_HAS_IPV6, profile.hasIpv6)
        if (profile.username.isNotBlank()) {
            writeTlvString(out, TAG_USERNAME, profile.username)
        }
        if (profile.password.isNotBlank()) {
            writeTlvString(out, TAG_PASSWORD, profile.password)
        }
        if (profile.skipVerification) {
            writeTlvBool(out, TAG_SKIP_VERIFICATION, true)
        }
        if (profile.certificateDerBase64.isNotBlank()) {
            runCatching { Base64.getDecoder().decode(profile.certificateDerBase64) }.getOrNull()?.let { derBytes ->
                if (derBytes.isNotEmpty()) {
                    writeTlsVarint(out, TAG_CERTIFICATE)
                    writeTlsVarint(out, derBytes.size)
                    out.write(derBytes)
                }
            }
        }
        if (profile.name.isNotBlank()) {
            writeTlvString(out, TAG_NAME, profile.name.trim())
        }

        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
        return "tt://?$b64"
    }

    private fun writeTlvString(out: ByteArrayOutputStream, tag: Int, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        writeTlsVarint(out, tag)
        writeTlsVarint(out, bytes.size)
        out.write(bytes)
    }

    private fun writeTlvBool(out: ByteArrayOutputStream, tag: Int, value: Boolean) {
        writeTlsVarint(out, tag)
        writeTlsVarint(out, 1)
        out.write(if (value) 1 else 0)
    }

    private fun writeTlvVarint(out: ByteArrayOutputStream, tag: Int, value: Int) {
        val tmp = ByteArrayOutputStream()
        writeTlsVarint(tmp, value)
        val bytes = tmp.toByteArray()
        writeTlsVarint(out, tag)
        writeTlsVarint(out, bytes.size)
        out.write(bytes)
    }

    /**
     * QUIC/TLS-style variable-length integer (RFC 9000 Section 16).
     */
    private fun writeTlsVarint(out: ByteArrayOutputStream, value: Int) {
        require(value >= 0)
        when {
            value < 64 -> out.write(value)
            value < 16384 -> {
                out.write(0x40 or ((value ushr 8) and 0x3F))
                out.write(value and 0xFF)
            }
            else -> {
                out.write(0x80 or ((value ushr 24) and 0x3F))
                out.write((value ushr 16) and 0xFF)
                out.write((value ushr 8) and 0xFF)
                out.write(value and 0xFF)
            }
        }
    }

    private fun readTlsVarint(data: ByteArray, offset: Int): Pair<Int, Int> {
        require(offset < data.size) {
            if (LocaleHelper.isRussian()) "Неожиданный конец TLV-данных" else "Unexpected end of TLV data"
        }
        val first = data[offset].toInt() and 0xFF
        val prefix = first ushr 6
        return when (prefix) {
            0 -> (first and 0x3F) to (offset + 1)
            1 -> {
                require(offset + 1 < data.size) {
                    if (LocaleHelper.isRussian()) "Обрезанный 2-байтный varint" else "Truncated 2-byte varint"
                }
                val value = ((first and 0x3F) shl 8) or (data[offset + 1].toInt() and 0xFF)
                value to (offset + 2)
            }
            2 -> {
                require(offset + 3 < data.size) {
                    if (LocaleHelper.isRussian()) "Обрезанный 4-байтный varint" else "Truncated 4-byte varint"
                }
                val value = ((first and 0x3F) shl 24) or
                    ((data[offset + 1].toInt() and 0xFF) shl 16) or
                    ((data[offset + 2].toInt() and 0xFF) shl 8) or
                    (data[offset + 3].toInt() and 0xFF)
                value to (offset + 4)
            }
            else -> {
                require(offset + 7 < data.size) {
                    if (LocaleHelper.isRussian()) "Обрезанный 8-байтный varint" else "Truncated 8-byte varint"
                }
                var value = (first and 0x3F).toLong()
                for (i in 1..7) {
                    value = (value shl 8) or (data[offset + i].toLong() and 0xFFL)
                }
                value.toInt() to (offset + 8)
            }
        }
    }
}
