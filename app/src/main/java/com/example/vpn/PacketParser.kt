package com.example.vpn

import java.nio.charset.StandardCharsets

data class ParsedIpv4Packet(
    val headerLength: Int,
    val totalLength: Int,
    val protocol: Int, // 6=TCP, 17=UDP, 1=ICMP
    val srcIp: ByteArray,
    val dstIp: ByteArray,
    val srcPort: Int,
    val dstPort: Int,
    // TCP fields
    val tcpSeq: Long = 0L,
    val tcpAck: Long = 0L,
    val tcpFlags: Int = 0,
    val tcpDataOffset: Int = 0,
    // Payload slice bounds in raw buffer
    val payloadOffset: Int = 0,
    val payloadLength: Int = 0
) {
    val dstIpString: String
        get() = "${dstIp[0].toInt() and 0xFF}.${dstIp[1].toInt() and 0xFF}.${dstIp[2].toInt() and 0xFF}.${dstIp[3].toInt() and 0xFF}"

    val srcIpString: String
        get() = "${srcIp[0].toInt() and 0xFF}.${srcIp[1].toInt() and 0xFF}.${srcIp[2].toInt() and 0xFF}.${srcIp[3].toInt() and 0xFF}"

    val isSyn: Boolean get() = (tcpFlags and TCP_SYN) != 0
    val isAck: Boolean get() = (tcpFlags and TCP_ACK) != 0
    val isFin: Boolean get() = (tcpFlags and TCP_FIN) != 0
    val isRst: Boolean get() = (tcpFlags and TCP_RST) != 0
}

/**
 * Reusable mutable IPv4 header view for zero-allocation hot-path packet dispatch.
 */
class MutableIpv4Packet {
    var headerLength: Int = 0
    var totalLength: Int = 0
    var protocol: Int = 0
    var srcIpInt: Int = 0
    var dstIpInt: Int = 0
    var srcPort: Int = 0
    var dstPort: Int = 0
    var tcpSeq: Long = 0L
    var tcpAck: Long = 0L
    var tcpFlags: Int = 0
    var tcpDataOffset: Int = 0
    var payloadOffset: Int = 0
    var payloadLength: Int = 0

    val isSyn: Boolean get() = (tcpFlags and TCP_SYN) != 0
    val isAck: Boolean get() = (tcpFlags and TCP_ACK) != 0
    val isFin: Boolean get() = (tcpFlags and TCP_FIN) != 0
    val isRst: Boolean get() = (tcpFlags and TCP_RST) != 0
    val isPsh: Boolean get() = (tcpFlags and TCP_PSH) != 0

    fun copySrcIp(buf: ByteArray): ByteArray = buf.copyOfRange(12, 16)
    fun copyDstIp(buf: ByteArray): ByteArray = buf.copyOfRange(16, 20)

    fun dstIpString(): String =
        "${(dstIpInt ushr 24) and 0xFF}.${(dstIpInt ushr 16) and 0xFF}.${(dstIpInt ushr 8) and 0xFF}.${dstIpInt and 0xFF}"
}

const val PROTO_ICMP = 1
const val PROTO_TCP = 6
const val PROTO_UDP = 17
const val PROTO_ICMPV6 = 58

const val TCP_FIN = 0x01
const val TCP_SYN = 0x02
const val TCP_RST = 0x04
const val TCP_PSH = 0x08
const val TCP_ACK = 0x10

/**
 * Pure-Kotlin IPv4 TCP/UDP packet parser, checksum builder (RFC 1071),
 * TLS ClientHello SNI extractor, and DNS query domain extractor.
 */
object PacketParser {

    fun parseIpv4(buf: ByteArray, length: Int): ParsedIpv4Packet? {
        if (length < 20) return null
        val version = (buf[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null
        val ihl = (buf[0].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl > length) return null

        val totalLen = (((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)).coerceAtMost(length)
        val proto = buf[9].toInt() and 0xFF
        if (proto != PROTO_TCP && proto != PROTO_UDP) return null
        val srcIp = buf.copyOfRange(12, 16)
        val dstIp = buf.copyOfRange(16, 20)

        return when (proto) {
            PROTO_TCP -> {
                if (totalLen < ihl + 20) return null
                val srcPort = readU16(buf, ihl)
                val dstPort = readU16(buf, ihl + 2)
                val seq = readU32(buf, ihl + 4)
                val ack = readU32(buf, ihl + 8)
                val dataOffset = ((buf[ihl + 12].toInt() ushr 4) and 0x0F) * 4
                if (dataOffset < 20 || ihl + dataOffset > totalLen) return null
                val flags = buf[ihl + 13].toInt() and 0x3F
                val payloadOffset = ihl + dataOffset
                val payloadLen = (totalLen - payloadOffset).coerceAtLeast(0)
                ParsedIpv4Packet(
                    headerLength = ihl,
                    totalLength = totalLen,
                    protocol = PROTO_TCP,
                    srcIp = srcIp,
                    dstIp = dstIp,
                    srcPort = srcPort,
                    dstPort = dstPort,
                    tcpSeq = seq,
                    tcpAck = ack,
                    tcpFlags = flags,
                    tcpDataOffset = dataOffset,
                    payloadOffset = payloadOffset,
                    payloadLength = payloadLen
                )
            }
            PROTO_UDP -> {
                if (totalLen < ihl + 8) return null
                val srcPort = readU16(buf, ihl)
                val dstPort = readU16(buf, ihl + 2)
                val udpLen = readU16(buf, ihl + 4)
                val payloadOffset = ihl + 8
                val maxPayload = (totalLen - payloadOffset).coerceAtLeast(0)
                val payloadLen = (udpLen - 8).coerceIn(0, maxPayload)
                ParsedIpv4Packet(
                    headerLength = ihl,
                    totalLength = totalLen,
                    protocol = PROTO_UDP,
                    srcIp = srcIp,
                    dstIp = dstIp,
                    srcPort = srcPort,
                    dstPort = dstPort,
                    payloadOffset = payloadOffset,
                    payloadLength = payloadLen
                )
            }
            else -> null
        }
    }

    /**
     * Fast zero-allocation check for empty TCP control ACKs (no SYN/FIN/RST, 0 payload bytes),
     * which can be ignored immediately in our user-space proxy without allocating ByteArrays or Strings.
     */
    fun isPureEmptyTcpAck(buf: ByteArray, length: Int): Boolean {
        if (length < 40) return false
        val version = (buf[0].toInt() ushr 4) and 0x0F
        if (version != 4) return false
        val proto = buf[9].toInt() and 0xFF
        if (proto != PROTO_TCP) return false
        val ihl = (buf[0].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl + 20 > length) return false
        val totalLen = (((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)).coerceAtMost(length)
        val dataOffset = ((buf[ihl + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOffset < 20 || ihl + dataOffset > totalLen) return false
        val flags = buf[ihl + 13].toInt() and 0x3F
        if ((flags and (TCP_SYN or TCP_FIN or TCP_RST)) != 0) return false
        return totalLen == ihl + dataOffset
    }

    /**
     * Zero-allocation IPv4 TCP/UDP parser populating [out] directly from [buf].
     */
    fun parseIpv4Into(buf: ByteArray, length: Int, out: MutableIpv4Packet): Boolean {
        if (length < 20) return false
        val version = (buf[0].toInt() ushr 4) and 0x0F
        if (version != 4) return false
        val ihl = (buf[0].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl > length) return false

        val totalLen = (((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)).coerceAtMost(length)
        val proto = buf[9].toInt() and 0xFF
        if (proto != PROTO_TCP && proto != PROTO_UDP) return false

        out.headerLength = ihl
        out.totalLength = totalLen
        out.protocol = proto
        out.srcIpInt = ipv4BytesToInt(buf, 12)
        out.dstIpInt = ipv4BytesToInt(buf, 16)

        return when (proto) {
            PROTO_TCP -> {
                if (totalLen < ihl + 20) return false
                val dataOffset = ((buf[ihl + 12].toInt() ushr 4) and 0x0F) * 4
                if (dataOffset < 20 || ihl + dataOffset > totalLen) return false
                out.srcPort = readU16(buf, ihl)
                out.dstPort = readU16(buf, ihl + 2)
                out.tcpSeq = readU32(buf, ihl + 4)
                out.tcpAck = readU32(buf, ihl + 8)
                out.tcpDataOffset = dataOffset
                out.tcpFlags = buf[ihl + 13].toInt() and 0x3F
                out.payloadOffset = ihl + dataOffset
                out.payloadLength = (totalLen - out.payloadOffset).coerceAtLeast(0)
                true
            }
            PROTO_UDP -> {
                if (totalLen < ihl + 8) return false
                out.srcPort = readU16(buf, ihl)
                out.dstPort = readU16(buf, ihl + 2)
                val udpLen = readU16(buf, ihl + 4)
                out.tcpSeq = 0L
                out.tcpAck = 0L
                out.tcpFlags = 0
                out.tcpDataOffset = 0
                out.payloadOffset = ihl + 8
                val maxPayload = (totalLen - out.payloadOffset).coerceAtLeast(0)
                out.payloadLength = (udpLen - 8).coerceIn(0, maxPayload)
                true
            }
            else -> false
        }
    }

    /**
     * Reads a 4-byte IPv4 address as a packed big-endian Int without allocation.
     */
    fun ipv4BytesToInt(ip: ByteArray, offset: Int = 0): Int =
        ((ip[offset].toInt() and 0xFF) shl 24) or
            ((ip[offset + 1].toInt() and 0xFF) shl 16) or
            ((ip[offset + 2].toInt() and 0xFF) shl 8) or
            (ip[offset + 3].toInt() and 0xFF)

    /**
     * Builds a valid IPv4 + UDP response packet with computed IPv4 & UDP checksums.
     */
    fun buildIpv4UdpPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        payload: ByteArray,
        payloadLength: Int = payload.size
    ): ByteArray {
        val out = ByteArray(28 + payloadLength)
        writeIpv4UdpPacketInto(out, srcIp, srcPort, dstIp, dstPort, payload, 0, payloadLength)
        return out
    }

    /**
     * Zero-allocation IPv4 + UDP packet writer. Returns total packet length written into [out].
     */
    fun writeIpv4UdpPacketInto(
        out: ByteArray,
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        payload: ByteArray,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size
    ): Int {
        val udpLen = 8 + payloadLength
        val totalLen = 20 + udpLen

        // IPv4 header
        out[0] = 0x45.toByte()
        out[1] = 0
        out[2] = ((totalLen ushr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[4] = 0; out[5] = 0
        out[6] = 0x40.toByte() // DF
        out[7] = 0
        out[8] = 64.toByte() // TTL
        out[9] = PROTO_UDP.toByte()
        out[10] = 0; out[11] = 0
        System.arraycopy(srcIp, 0, out, 12, 4)
        System.arraycopy(dstIp, 0, out, 16, 4)

        // UDP header
        out[20] = ((srcPort ushr 8) and 0xFF).toByte()
        out[21] = (srcPort and 0xFF).toByte()
        out[22] = ((dstPort ushr 8) and 0xFF).toByte()
        out[23] = (dstPort and 0xFF).toByte()
        out[24] = ((udpLen ushr 8) and 0xFF).toByte()
        out[25] = (udpLen and 0xFF).toByte()
        out[26] = 0; out[27] = 0
        if (payloadLength > 0) {
            System.arraycopy(payload, payloadOffset, out, 28, payloadLength)
        }

        val ipChecksum = internetChecksum(out, 0, 20)
        out[10] = ((ipChecksum ushr 8) and 0xFF).toByte()
        out[11] = (ipChecksum and 0xFF).toByte()

        var udpChecksum = transportChecksum(srcIp, dstIp, PROTO_UDP, out, 20, udpLen)
        if (udpChecksum == 0) udpChecksum = 0xFFFF
        out[26] = ((udpChecksum ushr 8) and 0xFF).toByte()
        out[27] = (udpChecksum and 0xFF).toByte()

        return totalLen
    }

    /**
     * Wrap-safe RFC 1982 comparison of unsigned 32-bit TCP sequence numbers.
     * Returns < 0 if a < b, 0 if a == b, > 0 if a > b.
     */
    fun seqCompare(a: Long, b: Long): Int = ((a - b) and 0xFFFFFFFFL).toInt()

    /**
     * Builds a valid IPv4 + TCP response packet with computed IPv4 & TCP checksums.
     */
    fun buildIpv4TcpPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        payload: ByteArray = EMPTY_BYTES,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size,
        windowSize: Int = 65535
    ): ByteArray {
        val out = ByteArray(40 + payloadLength)
        writeIpv4TcpPacketInto(out, srcIp, srcPort, dstIp, dstPort, seq, ack, flags, payload, payloadOffset, payloadLength, windowSize)
        return out
    }

    /**
     * Zero-allocation IPv4 + TCP packet writer. Returns total packet length written into [out].
     */
    fun writeIpv4TcpPacketInto(
        out: ByteArray,
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        payload: ByteArray = EMPTY_BYTES,
        payloadOffset: Int = 0,
        payloadLength: Int = 0,
        windowSize: Int = 65535
    ): Int {
        val tcpLen = 20 + payloadLength
        val totalLen = 20 + tcpLen
        val win = windowSize.coerceIn(0, 65535)

        // IPv4 header
        out[0] = 0x45.toByte()
        out[1] = 0
        out[2] = ((totalLen ushr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[4] = 0; out[5] = 0
        out[6] = 0x40.toByte()
        out[7] = 0
        out[8] = 64.toByte()
        out[9] = PROTO_TCP.toByte()
        out[10] = 0; out[11] = 0
        System.arraycopy(srcIp, 0, out, 12, 4)
        System.arraycopy(dstIp, 0, out, 16, 4)

        // TCP header (20 bytes, no options)
        out[20] = ((srcPort ushr 8) and 0xFF).toByte()
        out[21] = (srcPort and 0xFF).toByte()
        out[22] = ((dstPort ushr 8) and 0xFF).toByte()
        out[23] = (dstPort and 0xFF).toByte()
        out[24] = ((seq ushr 24) and 0xFF).toByte()
        out[25] = ((seq ushr 16) and 0xFF).toByte()
        out[26] = ((seq ushr 8) and 0xFF).toByte()
        out[27] = (seq and 0xFF).toByte()
        out[28] = ((ack ushr 24) and 0xFF).toByte()
        out[29] = ((ack ushr 16) and 0xFF).toByte()
        out[30] = ((ack ushr 8) and 0xFF).toByte()
        out[31] = (ack and 0xFF).toByte()
        out[32] = 0x50.toByte() // data offset = 5 (20 bytes)
        out[33] = (flags and 0x3F).toByte()
        out[34] = ((win ushr 8) and 0xFF).toByte()
        out[35] = (win and 0xFF).toByte()
        out[36] = 0; out[37] = 0
        out[38] = 0; out[39] = 0
        if (payloadLength > 0) {
            System.arraycopy(payload, payloadOffset, out, 40, payloadLength)
        }

        val ipChecksum = internetChecksum(out, 0, 20)
        out[10] = ((ipChecksum ushr 8) and 0xFF).toByte()
        out[11] = (ipChecksum and 0xFF).toByte()

        val tcpChecksum = transportChecksum(srcIp, dstIp, PROTO_TCP, out, 20, tcpLen)
        out[36] = ((tcpChecksum ushr 8) and 0xFF).toByte()
        out[37] = (tcpChecksum and 0xFF).toByte()

        return totalLen
    }

    /**
     * Zero-allocation IPv4 TCP SYN+ACK writer with MSS option (24-byte TCP header, 44-byte total).
     * Advertising MSS (e.g. 1360 for 1400 MTU) prevents clients from falling back to tiny 536-byte
     * segments, cutting upload packet/syscall overhead by ~2.5x.
     */
    fun writeIpv4TcpSynAckWithMssInto(
        out: ByteArray,
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        seq: Long,
        ack: Long,
        windowSize: Int = 65535,
        mss: Int = 1360
    ): Int {
        val tcpLen = 24
        val totalLen = 20 + tcpLen
        val win = windowSize.coerceIn(0, 65535)
        val clampedMss = mss.coerceIn(536, 1460)

        // IPv4 header
        out[0] = 0x45.toByte()
        out[1] = 0
        out[2] = ((totalLen ushr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[4] = 0; out[5] = 0
        out[6] = 0x40.toByte()
        out[7] = 0
        out[8] = 64.toByte()
        out[9] = PROTO_TCP.toByte()
        out[10] = 0; out[11] = 0
        System.arraycopy(srcIp, 0, out, 12, 4)
        System.arraycopy(dstIp, 0, out, 16, 4)

        // TCP header (20 bytes) + MSS option (4 bytes: Kind=2, Len=4, MSS)
        out[20] = ((srcPort ushr 8) and 0xFF).toByte()
        out[21] = (srcPort and 0xFF).toByte()
        out[22] = ((dstPort ushr 8) and 0xFF).toByte()
        out[23] = (dstPort and 0xFF).toByte()
        out[24] = ((seq ushr 24) and 0xFF).toByte()
        out[25] = ((seq ushr 16) and 0xFF).toByte()
        out[26] = ((seq ushr 8) and 0xFF).toByte()
        out[27] = (seq and 0xFF).toByte()
        out[28] = ((ack ushr 24) and 0xFF).toByte()
        out[29] = ((ack ushr 16) and 0xFF).toByte()
        out[30] = ((ack ushr 8) and 0xFF).toByte()
        out[31] = (ack and 0xFF).toByte()
        out[32] = 0x60.toByte() // data offset = 6 (24 bytes)
        out[33] = (TCP_SYN or TCP_ACK).toByte()
        out[34] = ((win ushr 8) and 0xFF).toByte()
        out[35] = (win and 0xFF).toByte()
        out[36] = 0; out[37] = 0
        out[38] = 0; out[39] = 0
        out[40] = 0x02 // TCP Option: Maximum Segment Size
        out[41] = 0x04 // Length: 4
        out[42] = ((clampedMss ushr 8) and 0xFF).toByte()
        out[43] = (clampedMss and 0xFF).toByte()

        val ipChecksum = internetChecksum(out, 0, 20)
        out[10] = ((ipChecksum ushr 8) and 0xFF).toByte()
        out[11] = (ipChecksum and 0xFF).toByte()

        val tcpChecksum = transportChecksum(srcIp, dstIp, PROTO_TCP, out, 20, tcpLen)
        out[36] = ((tcpChecksum ushr 8) and 0xFF).toByte()
        out[37] = (tcpChecksum and 0xFF).toByte()

        return totalLen
    }

    /**
     * Zero-alloc check for IPv4 multicast (224.0.0.0/4), limited broadcast (255.255.255.255),
     * or unspecified (0.0.0.0/8) destinations that should never open proxy/direct UDP sockets.
     */
    fun isMulticastOrBroadcastIpv4(ipInt: Int): Boolean {
        val first = (ipInt ushr 24) and 0xFF
        return first == 0 || first >= 224
    }

    /**
     * Builds a stateless RFC 793 §3.4 TCP RST (or RST+ACK) packet for an orphan non-SYN, non-RST
     * IPv4 TCP segment belonging to a closed or pre-VPN connection. Stops Android kernel retry storms.
     */
    fun buildIpv4TcpRstForOrphan(orig: ByteArray, pkt: MutableIpv4Packet): ByteArray? {
        if (pkt.protocol != PROTO_TCP || pkt.isRst || (pkt.isSyn && !pkt.isAck)) return null
        val srcIp = pkt.copyDstIp(orig) // swapped: remote -> local
        val dstIp = pkt.copySrcIp(orig)
        val seq: Long
        val ack: Long
        val flags: Int
        if (pkt.isAck) {
            seq = pkt.tcpAck and 0xFFFFFFFFL
            ack = 0L
            flags = TCP_RST
        } else {
            seq = 0L
            val segLen = pkt.payloadLength.toLong() + (if (pkt.isSyn) 1L else 0L) + (if (pkt.isFin) 1L else 0L)
            ack = (pkt.tcpSeq + segLen) and 0xFFFFFFFFL
            flags = TCP_RST or TCP_ACK
        }
        return buildIpv4TcpPacket(
            srcIp = srcIp,
            srcPort = pkt.dstPort,
            dstIp = dstIp,
            dstPort = pkt.srcPort,
            seq = seq,
            ack = ack,
            flags = flags,
            windowSize = 0
        )
    }

    data class TlsClientHelloInfo(
        val sni: String?,
        val hasEch: Boolean
    )

    /**
     * Extracts Server Name Indication (SNI) from a TLS ClientHello payload, or null if absent.
     * Used for real GeoSite domain routing before opening the upstream tunnel.
     */
    fun extractTlsSni(data: ByteArray, offset: Int = 0, length: Int = data.size): String? =
        extractTlsClientHelloInfo(data, offset, length).sni

    /**
     * If [data] begins with a TLS Handshake (0x16 0x03xx) ClientHello (0x01) record,
     * returns the total expected byte length (5 + recordPayloadLen). Returns 0 otherwise.
     */
    fun expectedTlsClientHelloLength(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        if (length < 6 || offset < 0 || offset + length > data.size) return 0
        if ((data[offset].toInt() and 0xFF) != 0x16) return 0
        if ((data[offset + 1].toInt() and 0xFF) != 0x03) return 0
        if ((data[offset + 5].toInt() and 0xFF) != 0x01) return 0
        val recLen = ((data[offset + 3].toInt() and 0xFF) shl 8) or (data[offset + 4].toInt() and 0xFF)
        if (recLen <= 0 || recLen > 16_384) return 0
        return 5 + recLen
    }

    /**
     * Parses TLS ClientHello extensions to extract SNI (0x0000) and detect
     * Encrypted Client Hello / ECH (0xFE0D), where the outer SNI is only a cover host.
     */
    fun extractTlsClientHelloInfo(data: ByteArray, offset: Int = 0, length: Int = data.size): TlsClientHelloInfo {
        if (length < 43 || offset + length > data.size) return TlsClientHelloInfo(null, false)
        val end = offset + length
        var pos = offset

        // TLS record header: type=0x16 (Handshake), version=0x03xx
        if ((data[pos].toInt() and 0xFF) != 0x16) return TlsClientHelloInfo(null, false)
        if ((data[pos + 1].toInt() and 0xFF) != 0x03) return TlsClientHelloInfo(null, false)
        pos += 5

        if (pos + 4 > end) return TlsClientHelloInfo(null, false)
        // Handshake type 0x01 = ClientHello
        if ((data[pos].toInt() and 0xFF) != 0x01) return TlsClientHelloInfo(null, false)
        pos += 4 // type (1) + length (3)

        // Legacy version (2) + random (32)
        pos += 34
        if (pos >= end) return TlsClientHelloInfo(null, false)

        // Session ID
        val sessionIdLen = data[pos].toInt() and 0xFF
        pos += 1 + sessionIdLen
        if (pos + 2 > end) return TlsClientHelloInfo(null, false)

        // Cipher suites
        val cipherLen = readU16(data, pos)
        pos += 2 + cipherLen
        if (pos + 1 > end) return TlsClientHelloInfo(null, false)

        // Compression methods
        val compLen = data[pos].toInt() and 0xFF
        pos += 1 + compLen
        if (pos + 2 > end) return TlsClientHelloInfo(null, false)

        // Extensions
        val extTotalLen = readU16(data, pos)
        pos += 2
        val extEnd = (pos + extTotalLen).coerceAtMost(end)

        var sni: String? = null
        var hasEch = false

        while (pos + 4 <= extEnd) {
            val extType = readU16(data, pos)
            val extLen = readU16(data, pos + 2)
            pos += 4
            if (pos + extLen > extEnd) break

            if (extType == 0x0000 && extLen >= 5 && sni == null) { // server_name
                val listLen = readU16(data, pos)
                var sPos = pos + 2
                val sEnd = (sPos + listLen).coerceAtMost(pos + extLen)
                while (sPos + 3 <= sEnd) {
                    val nameType = data[sPos].toInt() and 0xFF
                    val nameLen = readU16(data, sPos + 1)
                    sPos += 3
                    if (sPos + nameLen > sEnd) break
                    if (nameType == 0 && nameLen > 0) {
                        sni = String(data, sPos, nameLen, StandardCharsets.US_ASCII).lowercase()
                        break
                    }
                    sPos += nameLen
                }
            } else if (extType == 0xFE0D) { // encrypted_client_hello (ECH)
                hasEch = true
            }
            pos += extLen
        }
        return TlsClientHelloInfo(sni = sni, hasEch = hasEch)
    }

    private val HTTP_METHODS = arrayOf("GET ", "POST ", "HEAD ", "PUT ", "DELETE ", "OPTIONS ", "PATCH ")

    /**
     * Extracts the Host header value from a plain-text HTTP/1.x request payload (e.g. port 80).
     * Strips any optional :port suffix and trailing dot so GeoSite matching and CONNECT :authority
     * receive a clean lowercase hostname. Returns null for non-HTTP or malformed payloads.
     */
    fun extractHttpHostHeader(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): String? {
        if (length < 14 || offset < 0 || offset + length > data.size) return null
        val scanLen = length.coerceAtMost(4096)
        val firstLineEnd = run {
            val end = offset + scanLen
            var i = offset
            while (i < end && i < offset + 12) {
                if (data[i] == ' '.code.toByte()) return@run i + 1
                i++
            }
            return null
        }
        val method = String(data, offset, firstLineEnd - offset, StandardCharsets.US_ASCII)
        if (HTTP_METHODS.none { it == method }) return null

        val headerText = String(data, offset, scanLen, StandardCharsets.ISO_8859_1)
        val headerEndIdx = headerText.indexOf("\r\n\r\n").let {
            if (it >= 0) it else headerText.indexOf("\n\n").let { n -> if (n >= 0) n else headerText.length }
        }
        var lineStart = headerText.indexOf('\n')
        if (lineStart < 0 || lineStart >= headerEndIdx) return null
        lineStart += 1

        while (lineStart < headerEndIdx) {
            val nextNl = headerText.indexOf('\n', lineStart)
            val lineEnd = if (nextNl in lineStart..headerEndIdx) nextNl else headerEndIdx
            var rawEnd = lineEnd
            if (rawEnd > lineStart && headerText[rawEnd - 1] == '\r') rawEnd--
            if (rawEnd - lineStart > 5 &&
                headerText.regionMatches(lineStart, "host:", 0, 5, ignoreCase = true)
            ) {
                var value = headerText.substring(lineStart + 5, rawEnd).trim()
                if (value.isEmpty()) return null
                // Strip [ipv6]:port or host:port
                value = if (value.startsWith("[")) {
                    val closeIdx = value.indexOf(']')
                    if (closeIdx <= 1) return null
                    value.substring(1, closeIdx)
                } else {
                    val colonIdx = value.indexOf(':')
                    if (colonIdx >= 0) value.substring(0, colonIdx) else value
                }
                value = value.trim().trimEnd('.').lowercase()
                if (value.isEmpty() || value.length > 253) return null
                if (value.startsWith('-') || value.endsWith('-') || ".." in value) return null
                val validChars = value.all { ch ->
                    ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == ':'
                }
                return if (validChars) value else null
            }
            if (nextNl < 0) break
            lineStart = nextNl + 1
        }
        return null
    }

    /**
     * Extracts queried domain name from a DNS UDP packet question section (port 53).
     */
    fun extractDnsQueryDomain(data: ByteArray, offset: Int = 0, length: Int = data.size): String? {
        if (length < 13 || offset + length > data.size) return null
        val end = offset + length
        val qdCount = readU16(data, offset + 4)
        if (qdCount <= 0) return null

        var pos = offset + 12
        val labels = ArrayList<String>(4)
        var guard = 0
        while (pos < end && guard < 32) {
            guard++
            val labelLen = data[pos].toInt() and 0xFF
            if (labelLen == 0) break
            if ((labelLen and 0xC0) != 0) break // compression pointer
            pos++
            if (pos + labelLen > end) return null
            labels.add(String(data, pos, labelLen, StandardCharsets.US_ASCII).lowercase())
            pos += labelLen
        }
        return if (labels.isNotEmpty()) labels.joinToString(".") else null
    }

    /**
     * Extracts QTYPE from a single-question DNS packet for cache keying.
     */
    fun extractDnsQueryType(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
        if (length < 17 || offset + length > data.size) return 0
        val end = offset + length
        var pos = offset + 12
        var guard = 0
        while (pos < end && guard < 64) {
            guard++
            val labelLen = data[pos].toInt() and 0xFF
            if (labelLen == 0) {
                pos++
                break
            }
            if ((labelLen and 0xC0) != 0) {
                pos += 2
                break
            }
            pos += 1 + labelLen
        }
        return if (pos + 2 <= end) readU16(data, pos) else 0
    }

    /**
     * Builds a minimal RFC 1035 NOERROR / NODATA response (0 answers) preserving query ID,
     * RD bit, and the single question section (EDNS/additional records omitted).
     * Used for AAAA queries inside our IPv4-only VPN TUN so dual-stack clients immediately
     * use IPv4 through the tunnel without losing WebRTC IPv6 leak protection.
     */
    fun buildDnsEmptyResponse(query: ByteArray): ByteArray? {
        if (query.size < 17) return null
        val qdCount = readU16(query, 4)
        if (qdCount != 1) return null
        val afterName = skipDnsName(query, 12) ?: return null
        val qEnd = afterName + 4 // QTYPE + QCLASS
        if (qEnd > query.size) return null

        val out = ByteArray(qEnd)
        // Copy transaction ID
        out[0] = query[0]
        out[1] = query[1]
        // Flags: QR=1 (response), OPCODE=0, AA=0, TC=0, RD=copied from query, RA=1, Z=0, RCODE=0 (NOERROR)
        val rd = query[2].toInt() and 0x01
        out[2] = (0x80 or rd).toByte()
        out[3] = 0x80.toByte()
        // QDCOUNT = 1, ANCOUNT = 0, NSCOUNT = 0, ARCOUNT = 0
        out[4] = 0x00
        out[5] = 0x01
        // Copy question section verbatim
        System.arraycopy(query, 12, out, 12, qEnd - 12)
        return out
    }

    /**
     * Returns the minimum TTL (in seconds) across answer records in a DNS response,
     * clamped safely to [30, 1800] seconds for battery-saving DNS caching.
     * Empty NOERROR responses (e.g., unsupported HTTPS/SVCB qtype 65) are cached for 120s
     * to stop browsers and Android from repeating identical unanswerable queries.
     */
    fun extractDnsCacheTtlSeconds(resp: ByteArray): Long {
        if (resp.size < 12) return 0L
        val rcode = resp[3].toInt() and 0x0F
        if (rcode != 0) return 0L // do not cache NXDOMAIN/SERVFAIL
        val qdCount = readU16(resp, 4)
        val anCount = readU16(resp, 6)
        if (anCount <= 0) return 120L

        var pos = 12
        for (q in 0 until qdCount) {
            pos = skipDnsName(resp, pos) ?: return 0L
            pos += 4 // QTYPE + QCLASS
            if (pos > resp.size) return 0L
        }
        var minTtl = Long.MAX_VALUE
        for (a in 0 until anCount) {
            pos = skipDnsName(resp, pos) ?: break
            if (pos + 10 > resp.size) break
            val ttl = readU32(resp, pos + 4)
            val rdLen = readU16(resp, pos + 8)
            if (ttl in 1L..86400L && ttl < minTtl) minTtl = ttl
            pos += 10 + rdLen
            if (pos > resp.size) break
        }
        return if (minTtl == Long.MAX_VALUE) 120L else minTtl.coerceIn(30L, 1800L)
    }

    /**
     * Extracts IPv4 Type-A (class IN) answer addresses from a NOERROR DNS response so
     * Resolve-Server mode can recover the domain name when TLS/HTTP sniffing yields nothing.
     */
    fun extractDnsAnswerIpv4s(resp: ByteArray): List<String> {
        if (resp.size < 12) return emptyList()
        val rcode = resp[3].toInt() and 0x0F
        if (rcode != 0) return emptyList()
        val qdCount = readU16(resp, 4)
        val anCount = readU16(resp, 6)
        if (anCount <= 0) return emptyList()

        var pos = 12
        for (q in 0 until qdCount) {
            pos = skipDnsName(resp, pos) ?: return emptyList()
            pos += 4 // QTYPE + QCLASS
            if (pos > resp.size) return emptyList()
        }
        val result = ArrayList<String>(minOf(anCount, 8))
        for (a in 0 until anCount) {
            pos = skipDnsName(resp, pos) ?: break
            if (pos + 10 > resp.size) break
            val type = readU16(resp, pos)
            val qclass = readU16(resp, pos + 2)
            val rdLen = readU16(resp, pos + 8)
            val rdataStart = pos + 10
            val rdataEnd = rdataStart + rdLen
            if (rdataEnd > resp.size) break
            if (type == 1 && qclass == 1 && rdLen == 4) {
                val ip = "${resp[rdataStart].toInt() and 0xFF}.${resp[rdataStart + 1].toInt() and 0xFF}." +
                    "${resp[rdataStart + 2].toInt() and 0xFF}.${resp[rdataStart + 3].toInt() and 0xFF}"
                result.add(ip)
            }
            pos = rdataEnd
        }
        return result
    }

    /**
     * Builds a minimal RFC 1035 recursive DNS query (single question, class IN).
     * Returns null if [domain] is blank or contains invalid/oversized DNS labels.
     */
    fun buildDnsQuery(domain: String, qtype: Int = 1, txId: Int = 0): ByteArray? {
        val clean = domain.trim().trimEnd('.').lowercase()
        if (clean.isEmpty() || clean.length > 253) return null
        val labels = clean.split('.')
        var qnameLen = 1 // trailing zero byte
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            for (ch in label) {
                val ok = ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_'
                if (!ok) return null
            }
            qnameLen += 1 + label.length
        }
        val out = ByteArray(12 + qnameLen + 4)
        out[0] = ((txId ushr 8) and 0xFF).toByte()
        out[1] = (txId and 0xFF).toByte()
        out[2] = 0x01 // RD = 1
        out[5] = 0x01 // QDCOUNT = 1
        var pos = 12
        for (label in labels) {
            out[pos++] = label.length.toByte()
            for (i in label.indices) {
                out[pos++] = label[i].code.toByte()
            }
        }
        out[pos++] = 0x00
        out[pos++] = ((qtype ushr 8) and 0xFF).toByte()
        out[pos++] = (qtype and 0xFF).toByte()
        out[pos++] = 0x00
        out[pos] = 0x01 // QCLASS = IN
        return out
    }

    /**
     * Returns true only for globally routable unicast IPv4 literals (excludes loopback,
     * RFC 1918 private, link-local, multicast/reserved, and RFC 2544 Fake-IP 198.18.0.0/15).
     */
    fun isUsablePublicIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        val o = IntArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v !in 0..255) return false
            o[i] = v
        }
        return when {
            o[0] == 0 -> false
            o[0] == 10 -> false
            o[0] == 127 -> false
            o[0] == 169 && o[1] == 254 -> false
            o[0] == 172 && o[1] in 16..31 -> false
            o[0] == 192 && o[1] == 168 -> false
            o[0] == 198 && (o[1] == 18 || o[1] == 19) -> false
            o[0] >= 224 -> false
            else -> true
        }
    }

    private fun skipDnsName(data: ByteArray, start: Int): Int? {
        var pos = start
        var guard = 0
        while (pos < data.size && guard < 64) {
            guard++
            val len = data[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) != 0) return if (pos + 2 <= data.size) pos + 2 else null
            pos += 1 + len
        }
        return null
    }

    /**
     * Detects STUN/TURN packets (RFC 5389 magic cookie 0x2112A442 or classic STUN on standard ports)
     * so WebRTC ICE/STUN traffic can always be forced through the TrustTunnel proxy without leaking.
     */
    fun isStunPacket(data: ByteArray, dstPort: Int, offset: Int = 0, length: Int = data.size): Boolean {
        if (length < 20 || offset + length > data.size) return false
        val firstByte = data[offset].toInt() and 0xFF
        // RFC 5389 §6: most significant 2 bits of STUN message type MUST be 00
        if ((firstByte and 0xC0) != 0) return false
        val msgLen = readU16(data, offset + 2)
        if ((msgLen and 0x03) != 0 || 20 + msgLen != length) return false

        // Check RFC 5389 magic cookie: 0x21 0x12 0xA4 0x42
        val hasMagicCookie = (data[offset + 4].toInt() and 0xFF) == 0x21 &&
            (data[offset + 5].toInt() and 0xFF) == 0x12 &&
            (data[offset + 6].toInt() and 0xFF) == 0xA4 &&
            (data[offset + 7].toInt() and 0xFF) == 0x42
        if (hasMagicCookie) return true

        // Classic RFC 3489 STUN fallback on well-known STUN/TURN ports
        val isStunPort = dstPort == 3478 || dstPort == 5349 || dstPort in 19302..19309
        val msgType = readU16(data, offset)
        return isStunPort && (msgType == 0x0001 || msgType == 0x0003)
    }

    /**
     * Returns true for RFC 2544 benchmarking / Fake-IP range (198.18.0.0/15),
     * which is never routable on the public Internet.
     */
    fun isBenchmarkIpv4(ip: ByteArray): Boolean {
        if (ip.size != 4) return false
        val a = ip[0].toInt() and 0xFF
        val b = ip[1].toInt() and 0xFF
        return a == 198 && (b == 18 || b == 19)
    }

    /**
     * Returns true when [rawHost] is a dotted-quad IPv4 literal inside 198.18.0.0/15.
     */
    fun isBenchmarkIpv4Host(rawHost: String): Boolean {
        val parts = rawHost.trim().split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        val c = parts[2].toIntOrNull() ?: return false
        val d = parts[3].toIntOrNull() ?: return false
        return a == 198 && b in 18..19 && c in 0..255 && d in 0..255
    }

    /**
     * Returns true for loopback, link-local, RFC1918 private, RFC 2544 benchmark, or multicast IPv4 addresses.
     */
    fun isPrivateIpv4(ip: ByteArray): Boolean {
        if (ip.size != 4) return false
        val a = ip[0].toInt() and 0xFF
        val b = ip[1].toInt() and 0xFF
        return a == 0 ||
            a == 10 ||
            a == 127 ||
            (a == 100 && b in 64..127) ||
            (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 198 && (b == 18 || b == 19)) ||
            a >= 224
    }

    /**
     * Builds a stateless IPv6 TCP RST+ACK packet when a raw IPv6 TCP SYN enters the IPv4-only VPN TUN.
     * Lets direct IPv6 literal connections fail fast to IPv4 while keeping ::/0 captured against WebRTC leaks.
     */
    fun buildIpv6TcpRstIfSyn(buf: ByteArray, length: Int): ByteArray? {
        if (length < 60) return null
        val version = (buf[0].toInt() ushr 4) and 0x0F
        if (version != 6) return null
        val nextHeader = buf[6].toInt() and 0xFF
        if (nextHeader != PROTO_TCP) return null
        val payloadLen = readU16(buf, 4)
        if (payloadLen < 20 || 40 + payloadLen > length) return null

        val flags = buf[40 + 13].toInt() and 0x3F
        val isSyn = (flags and TCP_SYN) != 0
        val isAck = (flags and TCP_ACK) != 0
        val isRst = (flags and TCP_RST) != 0
        if (!isSyn || isAck || isRst) return null

        val origSrcIp = buf.copyOfRange(8, 24)
        val origDstIp = buf.copyOfRange(24, 40)
        val origSrcPort = readU16(buf, 40)
        val origDstPort = readU16(buf, 42)
        val clientSeq = readU32(buf, 44)
        val ack = (clientSeq + 1L) and 0xFFFFFFFFL

        val out = ByteArray(60)
        // IPv6 header (40 bytes)
        out[0] = 0x60.toByte()
        out[4] = 0x00
        out[5] = 20.toByte() // TCP header length
        out[6] = PROTO_TCP.toByte()
        out[7] = 64.toByte() // Hop limit
        System.arraycopy(origDstIp, 0, out, 8, 16)
        System.arraycopy(origSrcIp, 0, out, 24, 16)

        // TCP header (20 bytes)
        out[40] = ((origDstPort ushr 8) and 0xFF).toByte()
        out[41] = (origDstPort and 0xFF).toByte()
        out[42] = ((origSrcPort ushr 8) and 0xFF).toByte()
        out[43] = (origSrcPort and 0xFF).toByte()
        // Seq = 0, Ack = clientSeq + 1
        out[48] = ((ack ushr 24) and 0xFF).toByte()
        out[49] = ((ack ushr 16) and 0xFF).toByte()
        out[50] = ((ack ushr 8) and 0xFF).toByte()
        out[51] = (ack and 0xFF).toByte()
        out[52] = 0x50.toByte() // Data offset = 5 (20 bytes)
        out[53] = (TCP_RST or TCP_ACK).toByte()

        val checksum = ipv6TransportChecksum(origDstIp, origSrcIp, PROTO_TCP, out, 40, 20)
        out[56] = ((checksum ushr 8) and 0xFF).toByte()
        out[57] = (checksum and 0xFF).toByte()
        return out
    }

    /**
     * Builds a stateless ICMPv4 Destination Unreachable / Port Unreachable (Type 3, Code 3, RFC 792)
     * packet so apps attempting QUIC (UDP:443) fall back to TCP:443 immediately instead of retry-storming.
     */
    fun buildIcmpv4PortUnreachable(orig: ByteArray, origLength: Int): ByteArray? {
        if (origLength < 28) return null
        val version = (orig[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null
        val ihl = (orig[0].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl + 8 > origLength) return null
        if ((orig[9].toInt() and 0xFF) != PROTO_UDP) return null

        val quotedLen = (ihl + 8).coerceAtMost(origLength)
        val icmpLen = 8 + quotedLen
        val totalLen = 20 + icmpLen
        val out = ByteArray(totalLen)

        // Outer IPv4 header: swap orig dst -> src, orig src -> dst
        out[0] = 0x45.toByte()
        out[2] = ((totalLen ushr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[6] = 0x40.toByte()
        out[8] = 64.toByte()
        out[9] = PROTO_ICMP.toByte()
        System.arraycopy(orig, 16, out, 12, 4) // new src = orig dst
        System.arraycopy(orig, 12, out, 16, 4) // new dst = orig src

        // ICMP header: Type 3 (Dest Unreachable), Code 3 (Port Unreachable)
        out[20] = 3.toByte()
        out[21] = 3.toByte()
        System.arraycopy(orig, 0, out, 28, quotedLen)

        val ipSum = internetChecksum(out, 0, 20)
        out[10] = ((ipSum ushr 8) and 0xFF).toByte()
        out[11] = (ipSum and 0xFF).toByte()

        val icmpSum = internetChecksum(out, 20, icmpLen)
        out[22] = ((icmpSum ushr 8) and 0xFF).toByte()
        out[23] = (icmpSum and 0xFF).toByte()
        return out
    }

    /**
     * Builds a stateless RFC 793 §3.4 IPv6 TCP RST (or RST+ACK) packet for an orphan non-SYN, non-RST
     * IPv6 TCP segment entering the IPv4-only VPN TUN (e.g. pre-existing connections after VPN start).
     */
    fun buildIpv6TcpRstForOrphan(buf: ByteArray, length: Int): ByteArray? {
        if (length < 60) return null
        val version = (buf[0].toInt() ushr 4) and 0x0F
        if (version != 6) return null
        if ((buf[6].toInt() and 0xFF) != PROTO_TCP) return null
        val payloadLen = readU16(buf, 4)
        if (payloadLen < 20 || 40 + payloadLen > length) return null

        val dataOffset = ((buf[40 + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOffset < 20 || dataOffset > payloadLen) return null
        val flags = buf[40 + 13].toInt() and 0x3F
        if ((flags and TCP_RST) != 0) return null
        val isSyn = (flags and TCP_SYN) != 0
        val isAck = (flags and TCP_ACK) != 0
        val isFin = (flags and TCP_FIN) != 0
        if (isSyn && !isAck) return null // handled by buildIpv6TcpRstIfSyn

        val origSrcIp = buf.copyOfRange(8, 24)
        val origDstIp = buf.copyOfRange(24, 40)
        val origSrcPort = readU16(buf, 40)
        val origDstPort = readU16(buf, 42)
        val clientSeq = readU32(buf, 44)
        val clientAck = readU32(buf, 48)
        val tcpDataLen = (payloadLen - dataOffset).coerceAtLeast(0)

        val rstSeq: Long
        val rstAck: Long
        val rstFlags: Int
        if (isAck) {
            rstSeq = clientAck and 0xFFFFFFFFL
            rstAck = 0L
            rstFlags = TCP_RST
        } else {
            rstSeq = 0L
            val segLen = tcpDataLen.toLong() + (if (isSyn) 1L else 0L) + (if (isFin) 1L else 0L)
            rstAck = (clientSeq + segLen) and 0xFFFFFFFFL
            rstFlags = TCP_RST or TCP_ACK
        }

        val out = ByteArray(60)
        out[0] = 0x60.toByte()
        out[4] = 0x00
        out[5] = 20.toByte()
        out[6] = PROTO_TCP.toByte()
        out[7] = 64.toByte()
        System.arraycopy(origDstIp, 0, out, 8, 16)
        System.arraycopy(origSrcIp, 0, out, 24, 16)

        out[40] = ((origDstPort ushr 8) and 0xFF).toByte()
        out[41] = (origDstPort and 0xFF).toByte()
        out[42] = ((origSrcPort ushr 8) and 0xFF).toByte()
        out[43] = (origSrcPort and 0xFF).toByte()
        out[44] = ((rstSeq ushr 24) and 0xFF).toByte()
        out[45] = ((rstSeq ushr 16) and 0xFF).toByte()
        out[46] = ((rstSeq ushr 8) and 0xFF).toByte()
        out[47] = (rstSeq and 0xFF).toByte()
        out[48] = ((rstAck ushr 24) and 0xFF).toByte()
        out[49] = ((rstAck ushr 16) and 0xFF).toByte()
        out[50] = ((rstAck ushr 8) and 0xFF).toByte()
        out[51] = (rstAck and 0xFF).toByte()
        out[52] = 0x50.toByte()
        out[53] = rstFlags.toByte()

        val checksum = ipv6TransportChecksum(origDstIp, origSrcIp, PROTO_TCP, out, 40, 20)
        out[56] = ((checksum ushr 8) and 0xFF).toByte()
        out[57] = (checksum and 0xFF).toByte()
        return out
    }

    /**
     * Builds a stateless ICMPv6 Destination Unreachable / Port Unreachable (Type 1, Code 4, RFC 4443)
     * packet when IPv6 UDP enters the IPv4-only VPN TUN. Stops dual-stack apps from hammering the
     * TUN with IPv6 QUIC/STUN retries while keeping ::/0 captured against WebRTC leaks.
     */
    fun buildIcmpv6PortUnreachableIfUdp(orig: ByteArray, origLength: Int): ByteArray? {
        if (origLength < 48) return null
        val version = (orig[0].toInt() ushr 4) and 0x0F
        if (version != 6) return null
        val nextHeader = orig[6].toInt() and 0xFF
        if (nextHeader != PROTO_UDP) return null
        // Never reply to multicast (ff00::/8), link-local (fe80::/10), or unspecified (::) destinations
        val b0 = orig[24].toInt() and 0xFF
        val b1 = orig[25].toInt() and 0xFF
        if (b0 == 0xFF || (b0 == 0xFE && (b1 and 0xC0) == 0x80)) return null
        var dstAllZero = true
        for (i in 24 until 40) {
            if (orig[i] != 0.toByte()) {
                dstAllZero = false
                break
            }
        }
        if (dstAllZero) return null

        val quotedLen = origLength.coerceAtMost(1232) // keeps total IPv6 packet <= 1280 MTU
        val icmpLen = 8 + quotedLen
        val totalLen = 40 + icmpLen
        val out = ByteArray(totalLen)

        val origSrcIp = orig.copyOfRange(8, 24)
        val origDstIp = orig.copyOfRange(24, 40)

        // Outer IPv6 header
        out[0] = 0x60.toByte()
        out[4] = ((icmpLen ushr 8) and 0xFF).toByte()
        out[5] = (icmpLen and 0xFF).toByte()
        out[6] = PROTO_ICMPV6.toByte()
        out[7] = 64.toByte()
        System.arraycopy(origDstIp, 0, out, 8, 16)
        System.arraycopy(origSrcIp, 0, out, 24, 16)

        // ICMPv6 header: Type 1 (Dest Unreachable), Code 4 (Port Unreachable)
        out[40] = 1.toByte()
        out[41] = 4.toByte()
        System.arraycopy(orig, 0, out, 48, quotedLen)

        val checksum = ipv6TransportChecksum(origDstIp, origSrcIp, PROTO_ICMPV6, out, 40, icmpLen)
        out[42] = ((checksum ushr 8) and 0xFF).toByte()
        out[43] = (checksum and 0xFF).toByte()
        return out
    }

    private fun ipv6TransportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        nextHeader: Int,
        data: ByteArray,
        offset: Int,
        length: Int
    ): Int {
        var sum = 0L
        var idx = 0
        while (idx < 16) {
            sum += ((srcIp[idx].toInt() and 0xFF) shl 8) or (srcIp[idx + 1].toInt() and 0xFF)
            idx += 2
        }
        idx = 0
        while (idx < 16) {
            sum += ((dstIp[idx].toInt() and 0xFF) shl 8) or (dstIp[idx + 1].toInt() and 0xFF)
            idx += 2
        }
        sum += length.toLong()
        sum += nextHeader.toLong()

        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return sum.inv().toInt() and 0xFFFF
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)

    private fun internetChecksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return sum.inv().toInt() and 0xFFFF
    }

    private fun transportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        protocol: Int,
        data: ByteArray,
        offset: Int,
        length: Int
    ): Int {
        var sum = 0L
        // Pseudo-header
        sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
        sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
        sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
        sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
        sum += protocol.toLong()
        sum += length.toLong()

        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return sum.inv().toInt() and 0xFFFF
    }

    private val EMPTY_BYTES = ByteArray(0)
}
