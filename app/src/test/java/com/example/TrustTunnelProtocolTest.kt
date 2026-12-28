package com.example

import com.example.vpn.PROTO_TCP
import com.example.vpn.PROTO_UDP
import com.example.vpn.PacketParser
import com.example.vpn.TCP_ACK
import com.example.vpn.TCP_SYN
import com.example.vpn.TrustTunnelDeepLink
import com.example.vpn.TrustTunnelProfile
import com.example.vpn.TrustTunnelProtocolClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.async
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.CertPathValidatorException
import java.util.Base64

class TrustTunnelProtocolTest {

    @Test
    fun deepLinkRoundTripPreservesFields() {
        val sampleCertB64 = Base64.getEncoder().encodeToString(byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x05))
        val original = TrustTunnelProfile(
            name = "EU Frankfurt",
            hostname = "vpn.example.org",
            address = "203.0.113.10:8443",
            port = 8443,
            customSni = "cdn.example.org",
            username = "alice",
            password = "secret!password",
            hasIpv6 = true,
            skipVerification = true,
            certificateDerBase64 = sampleCertB64
        )
        val uri = TrustTunnelDeepLink.encode(original)
        assertTrue(uri.startsWith("tt://?"))

        val decoded = TrustTunnelDeepLink.parse(uri).getOrThrow()
        assertEquals(original.name, decoded.name)
        assertEquals(original.hostname, decoded.hostname)
        assertEquals(original.address, decoded.address)
        assertEquals(original.port, decoded.port)
        assertEquals(original.customSni, decoded.customSni)
        assertEquals(original.username, decoded.username)
        assertEquals(original.password, decoded.password)
        assertEquals(original.hasIpv6, decoded.hasIpv6)
        assertEquals(original.skipVerification, decoded.skipVerification)
        assertEquals(original.certificateDerBase64, decoded.certificateDerBase64)
    }

    @Test
    fun packetBuilderAndParserRoundTripUdpAndTcp() {
        val src = byteArrayOf(10, 233.toByte(), 233.toByte(), 1)
        val dst = byteArrayOf(1, 1, 1, 1)
        val payload = "hello-trusttunnel".toByteArray()

        val udpRaw = PacketParser.buildIpv4UdpPacket(src, 51234, dst, 53, payload)
        val udpParsed = PacketParser.parseIpv4(udpRaw, udpRaw.size)!!
        assertEquals(PROTO_UDP, udpParsed.protocol)
        assertEquals("1.1.1.1", udpParsed.dstIpString)
        assertEquals(53, udpParsed.dstPort)
        assertEquals(payload.size, udpParsed.payloadLength)

        val tcpRaw = PacketParser.buildIpv4TcpPacket(src, 44444, dst, 443, 100L, 200L, TCP_SYN or TCP_ACK)
        val tcpParsed = PacketParser.parseIpv4(tcpRaw, tcpRaw.size)!!
        assertEquals(PROTO_TCP, tcpParsed.protocol)
        assertEquals(443, tcpParsed.dstPort)
        assertTrue(tcpParsed.isSyn && tcpParsed.isAck)
        assertEquals(100L, tcpParsed.tcpSeq)
        assertEquals(200L, tcpParsed.tcpAck)
    }

    @Test
    fun extractTlsSniReadsClientHelloServerName() {
        val sni = "youtube.com".toByteArray(Charsets.US_ASCII)
        // Build minimal TLS ClientHello with SNI extension
        val serverNameExt = ByteArrayOutputStream().apply {
            val listLen = 3 + sni.size
            write(0x00); write(0x00) // ext type: server_name
            write((listLen + 2) ushr 8); write((listLen + 2) and 0xFF)
            write(listLen ushr 8); write(listLen and 0xFF)
            write(0x00) // host_name
            write(sni.size ushr 8); write(sni.size and 0xFF)
            write(sni)
        }.toByteArray()

        val body = ByteArrayOutputStream().apply {
            write(0x03); write(0x03) // TLS 1.2 legacy version
            write(ByteArray(32)) // random
            write(0x00) // session id len
            write(0x00); write(0x02); write(0x13); write(0x01) // cipher suite
            write(0x01); write(0x00) // compression
            write(serverNameExt.size ushr 8); write(serverNameExt.size and 0xFF)
            write(serverNameExt)
        }.toByteArray()

        val record = ByteArrayOutputStream().apply {
            write(0x16); write(0x03); write(0x01) // Handshake record
            val hsLen = 4 + body.size
            write(hsLen ushr 8); write(hsLen and 0xFF)
            write(0x01) // ClientHello
            write((body.size ushr 16) and 0xFF)
            write((body.size ushr 8) and 0xFF)
            write(body.size and 0xFF)
            write(body)
        }.toByteArray()

        assertEquals("youtube.com", PacketParser.extractTlsSni(record))
    }

    @Test
    fun extractDnsQueryDomainParsesQuestionLabels() {
        val dns = ByteArrayOutputStream().apply {
            write(ByteArray(4)) // tx id + flags
            write(0x00); write(0x01) // QDCOUNT = 1
            write(ByteArray(6)) // AN/NS/AR counts
            write(2); write("ya".toByteArray())
            write(2); write("ru".toByteArray())
            write(0)
            write(0x00); write(0x01) // QTYPE A
            write(0x00); write(0x01) // QCLASS IN
        }.toByteArray()

        assertEquals("ya.ru", PacketParser.extractDnsQueryDomain(dns))
    }

    @Test
    fun udp2FrameUsesBigEndianProtocolLayout() {
        val payload = byteArrayOf(1, 2, 3, 4)
        val frame = TrustTunnelProtocolClient.encodeUdp2Frame(
            srcIp = byteArrayOf(10, 0, 0, 2),
            srcPort = 50000,
            dstIp = byteArrayOf(8, 8, 8, 8),
            dstPort = 53,
            payload = payload
        )
        val buf = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
        val bodyLen = buf.int
        assertEquals(16 + 2 + 16 + 2 + 1 + payload.size, bodyLen)
        assertEquals(frame.size, 4 + bodyLen)
    }

    @Test
    fun seqCompareHandlesWrapAroundAndOrder() {
        assertTrue(PacketParser.seqCompare(100L, 200L) < 0)
        assertEquals(0, PacketParser.seqCompare(500L, 500L))
        assertTrue(PacketParser.seqCompare(300L, 100L) > 0)
        // 32-bit wraparound: 0xFFFFFFFF comes immediately before 0x00000005
        assertTrue(PacketParser.seqCompare(0xFFFFFFFFL, 5L) < 0)
        assertTrue(PacketParser.seqCompare(5L, 0xFFFFFFFFL) > 0)
    }

    @Test
    fun friendlyTlsErrorExplainsCertPathValidatorFailure() {
        val ex = javax.net.ssl.SSLHandshakeException("Chain validation failed").apply {
            initCause(CertPathValidatorException("Trust anchor for certification path not found."))
        }
        val msgRu = TrustTunnelProtocolClient.friendlyTlsError(ex, russian = true)
        assertTrue(msgRu.contains("TLS", ignoreCase = true))
        assertTrue(msgRu.contains("сертификат", ignoreCase = true))

        val msgEn = TrustTunnelProtocolClient.friendlyTlsError(ex, russian = false)
        assertTrue(msgEn.contains("TLS", ignoreCase = true))
        assertTrue(msgEn.contains("certificate", ignoreCase = true))
    }

    @Test
    fun decodeUdp2FrameParsesZeroPaddedAndIpv4MappedWithoutAppName() {
        val payload = byteArrayOf(0x01, 0x01, 0x00, 0x00)
        val bodyLen = 16 + 2 + 16 + 2 + payload.size

        // Zero-padded IPv4 src (74.125.250.129) and ::ffff:-mapped IPv4 dst (10.233.233.1)
        val srcIp16 = ByteArray(16).apply {
            this[12] = 74; this[13] = 125; this[14] = 250.toByte(); this[15] = 129.toByte()
        }
        val dstIp16 = ByteArray(16).apply {
            this[10] = 0xFF.toByte(); this[11] = 0xFF.toByte()
            this[12] = 10; this[13] = 233.toByte(); this[14] = 233.toByte(); this[15] = 1
        }
        val raw = ByteBuffer.allocate(4 + bodyLen).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(bodyLen)
            put(srcIp16)
            putShort(19302.toShort())
            put(dstIp16)
            putShort(54321.toShort())
            put(payload)
        }.array()

        val decoded = TrustTunnelProtocolClient.decodeUdp2Frame(DataInputStream(ByteArrayInputStream(raw)))
        assertNotNull(decoded)
        assertArrayEquals(byteArrayOf(74, 125, 250.toByte(), 129.toByte()), decoded!!.srcIpv4)
        assertEquals(19302, decoded.srcPort)
        assertArrayEquals(byteArrayOf(10, 233.toByte(), 233.toByte(), 1), decoded.dstIpv4)
        assertEquals(54321, decoded.dstPort)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun isStunPacketDetectsRfc5389AndRejectsRandomUdp() {
        // Minimal RFC 5389 STUN Binding Request (20 bytes, magic cookie 0x2112A442)
        val stunReq = byteArrayOf(
            0x00, 0x01, 0x00, 0x00,
            0x21, 0x12, 0xA4.toByte(), 0x42,
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12
        )
        assertTrue(PacketParser.isStunPacket(stunReq, dstPort = 40000))
        assertTrue(PacketParser.isStunPacket(stunReq, dstPort = 3478))

        val randomUdp = ByteArray(24) { 0x7A }
        assertFalse(PacketParser.isStunPacket(randomUdp, dstPort = 443))

        assertTrue(PacketParser.isPrivateIpv4(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)))
        assertTrue(PacketParser.isPrivateIpv4(byteArrayOf(10, 0, 0, 5)))
        assertFalse(PacketParser.isPrivateIpv4(byteArrayOf(74, 125, 250.toByte(), 129.toByte())))
    }

    @Test
    fun extractTlsClientHelloInfoDetectsEchAfterSni() {
        val host = "tls-outer.browserleaks.com".toByteArray(Charsets.US_ASCII)
        val sniExtBody = ByteBuffer.allocate(2 + 1 + 2 + host.size).order(ByteOrder.BIG_ENDIAN).apply {
            putShort((1 + 2 + host.size).toShort())
            put(0)
            putShort(host.size.toShort())
            put(host)
        }.array()
        val echExtBody = ByteArray(12) { 0x42 }

        fun buildClientHello(includeEch: Boolean): ByteArray {
            val extsSize = 4 + sniExtBody.size + if (includeEch) 4 + echExtBody.size else 0
            val hsBodySize = 2 + 32 + 1 + 2 + 2 + 1 + 1 + 2 + extsSize
            val recSize = 4 + hsBodySize
            return ByteBuffer.allocate(5 + recSize).order(ByteOrder.BIG_ENDIAN).apply {
                put(0x16); put(0x03); put(0x01); putShort(recSize.toShort())
                put(0x01); put(0x00); putShort(hsBodySize.toShort())
                putShort(0x0303); put(ByteArray(32))
                put(0) // session id len
                putShort(2); putShort(0x1301) // cipher suite
                put(1); put(0) // compression
                putShort(extsSize.toShort())
                putShort(0x0000); putShort(sniExtBody.size.toShort()); put(sniExtBody)
                if (includeEch) {
                    putShort(0xFE0D.toShort()); putShort(echExtBody.size.toShort()); put(echExtBody)
                }
            }.array()
        }

        val withEch = PacketParser.extractTlsClientHelloInfo(buildClientHello(includeEch = true))
        assertEquals("tls-outer.browserleaks.com", withEch.sni)
        assertTrue(withEch.hasEch)

        val withoutEch = PacketParser.extractTlsClientHelloInfo(buildClientHello(includeEch = false))
        assertEquals("tls-outer.browserleaks.com", withoutEch.sni)
        assertFalse(withoutEch.hasEch)
    }

    @Test
    fun formatAuthorityNormalizesIpv6AndUnwrapsIpv4Mapped() {
        assertEquals("[2606:4700:4700::1111]:443", TrustTunnelProtocolClient.formatAuthority("2606:4700:4700:0:0:0:0:1111", 443))
        assertEquals("[2001:db8::1]:443", TrustTunnelProtocolClient.formatAuthority("[2001:db8::1]", 443))
        assertEquals("[fe80::1]:443", TrustTunnelProtocolClient.formatAuthority("fe80::1%wlan0", 443))
        assertEquals("192.0.2.1:443", TrustTunnelProtocolClient.formatAuthority("::ffff:192.0.2.1", 443))
        assertEquals("192.0.2.1:443", TrustTunnelProtocolClient.formatAuthority("0:0:0:0:0:ffff:c000:0201", 443))
        assertEquals("1.1.1.1:443", TrustTunnelProtocolClient.formatAuthority("1.1.1.1", 443))
        assertEquals("example.com:443", TrustTunnelProtocolClient.formatAuthority("example.com", 443))

        assertTrue(TrustTunnelProtocolClient.isIpv6Literal("2606:4700:4700:0:0:0:0:1111"))
        assertTrue(TrustTunnelProtocolClient.isIpv6Literal("[2001:db8::1]"))
        assertFalse(TrustTunnelProtocolClient.isIpv6Literal("::ffff:192.0.2.1"))
        assertFalse(TrustTunnelProtocolClient.isIpv6Literal("1.1.1.1"))
    }

    @Test
    fun parseHostAndPortAndProfileEffectiveHostSupportIpv6() {
        val bracketed = TrustTunnelProfile(name = "v6", hostname = "v6.example", address = "[2001:db8::1]:8443", port = 443)
        assertEquals("2001:db8::1", bracketed.effectiveHost)
        assertEquals(8443, bracketed.effectivePort)

        val bare = TrustTunnelProfile(name = "v6-bare", hostname = "v6.example", address = "2001:db8:0:0:0:0:0:2", port = 8443)
        assertEquals("2001:db8::2", bare.effectiveHost)
        assertEquals(8443, bare.effectivePort)

        val v4 = TrustTunnelProfile(name = "v4", hostname = "moroz.endpoint", address = "81.5.96.8:8443", port = 443)
        assertEquals("81.5.96.8", v4.effectiveHost)
        assertEquals(8443, v4.effectivePort)
    }

    @Test
    fun buildDnsEmptyResponseReturnsNoErrorNoDataForAaaa() {
        val query = ByteArrayOutputStream().apply {
            write(0x12); write(0x34) // tx id
            write(0x01); write(0x00) // flags: RD=1
            write(0x00); write(0x01) // QDCOUNT=1
            write(ByteArray(6)) // AN/NS/AR=0
            write(7); write("example".toByteArray(Charsets.US_ASCII))
            write(3); write("com".toByteArray(Charsets.US_ASCII))
            write(0)
            write(0x00); write(28) // QTYPE = AAAA
            write(0x00); write(1) // QCLASS = IN
        }.toByteArray()

        val resp = PacketParser.buildDnsEmptyResponse(query)!!
        assertEquals(query.size, resp.size)
        assertEquals(0x12, resp[0].toInt() and 0xFF)
        assertEquals(0x34, resp[1].toInt() and 0xFF)
        assertEquals(0x81, resp[2].toInt() and 0xFF) // QR=1, RD=1
        assertEquals(0x80, resp[3].toInt() and 0xFF) // RA=1, RCODE=0 (NOERROR)
        assertEquals(1, ((resp[4].toInt() and 0xFF) shl 8) or (resp[5].toInt() and 0xFF)) // QDCOUNT=1
        assertEquals(0, ((resp[6].toInt() and 0xFF) shl 8) or (resp[7].toInt() and 0xFF)) // ANCOUNT=0
        assertEquals(28, PacketParser.extractDnsQueryType(resp))
    }

    @Test
    fun buildIpv6TcpRstIfSynBuildsValidSwappedRstAck() {
        val syn = ByteArray(60)
        syn[0] = 0x60.toByte() // IPv6
        syn[5] = 20.toByte() // Payload len = 20
        syn[6] = PROTO_TCP.toByte()
        syn[7] = 64.toByte()
        // src: fd00:233:233::1
        syn[8] = 0xFD.toByte(); syn[11] = 0x33; syn[13] = 0x33; syn[23] = 1
        // dst: 2606:4700:4700::1111
        syn[24] = 0x26; syn[25] = 0x06; syn[26] = 0x47; syn[28] = 0x47; syn[38] = 0x11; syn[39] = 0x11
        // ports 51234 -> 443
        syn[40] = (51234 ushr 8).toByte(); syn[41] = (51234 and 0xFF).toByte()
        syn[42] = (443 ushr 8).toByte(); syn[43] = (443 and 0xFF).toByte()
        // seq = 100
        syn[47] = 100
        syn[52] = 0x50.toByte()
        syn[53] = TCP_SYN.toByte()

        val rst = PacketParser.buildIpv6TcpRstIfSyn(syn, syn.size)
        assertNotNull(rst)
        rst!!
        assertEquals(60, rst.size)
        assertEquals(6, (rst[0].toInt() ushr 4) and 0x0F)
        assertEquals(PROTO_TCP, rst[6].toInt() and 0xFF)
        // Swapped src/dst
        assertArrayEquals(syn.copyOfRange(24, 40), rst.copyOfRange(8, 24))
        assertArrayEquals(syn.copyOfRange(8, 24), rst.copyOfRange(24, 40))
        // Ack = 101, Flags = RST|ACK (0x14)
        assertEquals(101, rst[51].toInt() and 0xFF)
        assertEquals(0x14, rst[53].toInt() and 0xFF)
    }

    @Test
    fun errorsOnlyLogLevelExcludesIpv6DisabledAndBlocks() {
        val prevSettings = com.example.vpn.VpnRuntimeBus.logSettings
        try {
            com.example.vpn.VpnRuntimeBus.clearLogs()
            com.example.vpn.VpnRuntimeBus.applyLogSettings(
                com.example.vpn.LogSettings(
                    enabled = true,
                    level = com.example.vpn.LogLevel.ERRORS_ONLY,
                    logDns = true,
                    maxEntries = 100
                )
            )
            com.example.vpn.VpnRuntimeBus.addLog(
                targetHost = "2606:4700:4700::1111",
                dstIp = "2606:4700:4700::1111",
                dstPort = 443,
                protocol = com.example.engine.RouteProtocol.TCP,
                action = com.example.engine.RouteAction.BLOCK,
                matchedRule = "IPv6 disabled (SOCKS5)"
            )
            com.example.vpn.VpnRuntimeBus.addLog(
                targetHost = "ads.example.com",
                dstIp = "1.2.3.4",
                dstPort = 443,
                protocol = com.example.engine.RouteProtocol.TCP,
                action = com.example.engine.RouteAction.BLOCK,
                matchedRule = "Ads & Trackers"
            )
            assertTrue(com.example.vpn.VpnRuntimeBus.liveLogs.value.isEmpty())

            com.example.vpn.VpnRuntimeBus.addLog(
                targetHost = "example.com",
                dstIp = "93.184.216.34",
                dstPort = 443,
                protocol = com.example.engine.RouteProtocol.TCP,
                action = com.example.engine.RouteAction.BLOCK,
                matchedRule = "ERR: connection timed out"
            )
            assertEquals(1, com.example.vpn.VpnRuntimeBus.liveLogs.value.size)
            assertEquals("example.com", com.example.vpn.VpnRuntimeBus.liveLogs.value.first().targetHost)
        } finally {
            com.example.vpn.VpnRuntimeBus.clearLogs()
            com.example.vpn.VpnRuntimeBus.applyLogSettings(prevSettings)
        }
    }

    @Test
    fun activeFlowUpdateDoesNotDeadlockBackgroundSpeedTicker() = kotlinx.coroutines.runBlocking {
        val bus = com.example.vpn.VpnRuntimeBus
        val prevSettings = bus.logSettings
        val prevUiVisible = bus.isUiVisible
        try {
            bus.applyLogSettings(prevSettings.copy(showSpeedInNotification = true))
            bus.setUiVisible(false)
            bus.setScreenInteractive(true)
            bus.resetStats()

            // Idle tick clears dirty
            bus.tickSpeedAndPublish()

            // Previously setActiveTcpFlows(1) set dirty=true without signaling, permanently
            // blocking subsequent markDirtyAndWake() calls when the app ran in background.
            bus.setActiveTcpFlows(1)
            val wokeAfterFlow = kotlinx.coroutines.withTimeoutOrNull(250L) {
                bus.awaitActivity()
                true
            }
            assertEquals(true, wokeAfterFlow)

            // Traffic arriving after a flow change must wake the background ticker and yield >0 speed
            bus.tickSpeedAndPublish()
            val waiter = async {
                kotlinx.coroutines.withTimeoutOrNull(500L) {
                    bus.awaitActivity()
                    true
                }
            }
            kotlinx.coroutines.delay(25L)
            bus.recordProxyTraffic(rxDelta = 4096L)
            assertEquals(true, waiter.await())

            val stats = bus.tickSpeedAndPublish()
            assertTrue(stats.hasActiveSpeed)

            // Screen off: traffic must not wake awaitWakeOnly()
            bus.setScreenInteractive(false)
            bus.tickSpeedAndPublish()
            val drain = kotlinx.coroutines.withTimeoutOrNull(50L) { bus.awaitWakeOnly() }
            assertEquals(Unit, drain) // consumes wake from setScreenInteractive(false)
            val sleeper = async {
                kotlinx.coroutines.withTimeoutOrNull(150L) {
                    bus.awaitWakeOnly()
                    true
                }
            }
            kotlinx.coroutines.delay(25L)
            bus.recordProxyTraffic(rxDelta = 2048L)
            assertEquals(null, sleeper.await())
        } finally {
            bus.setScreenInteractive(true)
            bus.setUiVisible(prevUiVisible)
            bus.applyLogSettings(prevSettings)
            bus.resetStats()
        }
    }

    @Test
    fun benchmarkIpv4DetectionAndRstStreamMessage() {
        assertTrue(PacketParser.isBenchmarkIpv4(byteArrayOf(198.toByte(), 18, 53, 53)))
        assertTrue(PacketParser.isBenchmarkIpv4(byteArrayOf(198.toByte(), 19, 255.toByte(), 255.toByte())))
        assertFalse(PacketParser.isBenchmarkIpv4(byteArrayOf(198.toByte(), 17, 255.toByte(), 255.toByte())))
        assertFalse(PacketParser.isBenchmarkIpv4(byteArrayOf(198.toByte(), 20, 0, 1)))
        assertFalse(PacketParser.isBenchmarkIpv4(byteArrayOf(1, 1, 1, 1)))
        assertTrue(PacketParser.isPrivateIpv4(byteArrayOf(198.toByte(), 18, 53, 53)))

        assertTrue(PacketParser.isBenchmarkIpv4Host("198.18.53.53"))
        assertTrue(PacketParser.isBenchmarkIpv4Host("198.19.0.1"))
        assertFalse(PacketParser.isBenchmarkIpv4Host("198.17.53.53"))
        assertFalse(PacketParser.isBenchmarkIpv4Host("198.20.53.53"))
        assertFalse(PacketParser.isBenchmarkIpv4Host("dns.cloudflare.com"))

        val rstEx = java.io.IOException("HTTP/2 RST_STREAM (code 0)")
        val ru = TrustTunnelProtocolClient.friendlyTlsError(rstEx, russian = true)
        val en = TrustTunnelProtocolClient.friendlyTlsError(rstEx, russian = false)
        assertTrue(ru.contains("RST_STREAM"))
        assertTrue(ru.contains("отклонил", ignoreCase = true))
        assertTrue(en.contains("RST_STREAM"))
        assertTrue(en.contains("rejected", ignoreCase = true))
    }

    @Test
    fun backgroundLogBatchingSkipsEmissionsUntilForeground() {
        val bus = com.example.vpn.VpnRuntimeBus
        val prevSettings = bus.logSettings
        val prevUiVisible = bus.isUiVisible
        try {
            bus.applyLogSettings(
                com.example.vpn.LogSettings(
                    enabled = true,
                    level = com.example.vpn.LogLevel.ALL,
                    logDns = true,
                    maxEntries = 20
                )
            )
            bus.clearLogs()
            bus.setUiVisible(false)

            bus.addLog(
                targetHost = "bg-test.example",
                dstIp = "93.184.216.34",
                dstPort = 443,
                protocol = com.example.engine.RouteProtocol.TCP,
                action = com.example.engine.RouteAction.PROXY,
                matchedRule = "Default"
            )
            assertTrue(bus.liveLogs.value.isEmpty())

            bus.setUiVisible(true)
            assertEquals(1, bus.liveLogs.value.size)
            assertEquals("bg-test.example", bus.liveLogs.value.first().targetHost)
        } finally {
            bus.clearLogs()
            bus.setUiVisible(prevUiVisible)
            bus.applyLogSettings(prevSettings)
        }
    }

    @Test
    fun pureEmptyTcpAckAndFastParsersBehaveAccurately() {
        val src = byteArrayOf(10, 233.toByte(), 233.toByte(), 1)
        val dst = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)

        val emptyAck = PacketParser.buildIpv4TcpPacket(src, 50000, dst, 443, 1L, 2L, TCP_ACK)
        assertTrue(PacketParser.isPureEmptyTcpAck(emptyAck, emptyAck.size))

        val synAck = PacketParser.buildIpv4TcpPacket(src, 50000, dst, 443, 1L, 2L, TCP_SYN or TCP_ACK)
        assertFalse(PacketParser.isPureEmptyTcpAck(synAck, synAck.size))

        val dataAck = PacketParser.buildIpv4TcpPacket(
            src, 50000, dst, 443, 1L, 2L, TCP_ACK,
            payload = byteArrayOf(0x01, 0x02, 0x03)
        )
        assertFalse(PacketParser.isPureEmptyTcpAck(dataAck, dataAck.size))

        assertEquals(0x0AE9E901, PacketParser.ipv4BytesToInt(src))
        assertEquals(0x5DB8D822, PacketParser.ipv4BytesToInt(dst))

        // Zero-alloc IPv4 parser accepts valid dotted-quads and rejects malformed / domain strings
        assertArrayEquals(byteArrayOf(192.toByte(), 168.toByte(), 1, 1), com.example.engine.IpParser.parseIpBytes("192.168.1.1"))
        assertEquals(null, com.example.engine.IpParser.parseIpBytes("192.168.1.256"))
        assertEquals(null, com.example.engine.IpParser.parseIpBytes("192.168.1"))
        assertEquals(null, com.example.engine.IpParser.parseIpBytes("www.example.com"))

        // extractTargetHost fast path returns clean inputs directly and strips URLs/ports properly
        val cleanHost = "api.github.com"
        assertTrue(com.example.engine.RoutingEngine.extractTargetHost(cleanHost) === cleanHost)
        assertEquals("example.com", com.example.engine.RoutingEngine.extractTargetHost("https://example.com:8443/path?a=1"))
    }

    @Test
    fun zeroAllocPacketWritersAndParserMatchBuilders() {
        val src = byteArrayOf(10, 233.toByte(), 233.toByte(), 1)
        val dst = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)
        val payload = "battery-fix-payload-123456".toByteArray()

        val expectedTcp = PacketParser.buildIpv4TcpPacket(src, 41234, dst, 443, 1000L, 2000L, TCP_ACK or 0x08, payload, 0, payload.size, 32768)
        val tcpBuf = ByteArray(1400) { 0x5A } // dirty buffer verifies header fields are cleared
        val tcpLen = PacketParser.writeIpv4TcpPacketInto(tcpBuf, src, 41234, dst, 443, 1000L, 2000L, TCP_ACK or 0x08, payload, 0, payload.size, 32768)
        assertEquals(expectedTcp.size, tcpLen)
        assertArrayEquals(expectedTcp, tcpBuf.copyOfRange(0, tcpLen))

        val mut = com.example.vpn.MutableIpv4Packet()
        assertTrue(PacketParser.parseIpv4Into(tcpBuf, tcpLen, mut))
        assertEquals(PROTO_TCP, mut.protocol)
        assertEquals(41234, mut.srcPort)
        assertEquals(443, mut.dstPort)
        assertEquals(1000L, mut.tcpSeq)
        assertEquals(2000L, mut.tcpAck)
        assertEquals("93.184.216.34", mut.dstIpString())
        assertEquals(payload.size, mut.payloadLength)

        val expectedUdp = PacketParser.buildIpv4UdpPacket(src, 53000, dst, 53, payload)
        val udpBuf = ByteArray(1400) { 0x7E }
        val udpLen = PacketParser.writeIpv4UdpPacketInto(udpBuf, src, 53000, dst, 53, payload, 0, payload.size)
        assertEquals(expectedUdp.size, udpLen)
        assertArrayEquals(expectedUdp, udpBuf.copyOfRange(0, udpLen))

        assertTrue(PacketParser.parseIpv4Into(udpBuf, udpLen, mut))
        assertEquals(PROTO_UDP, mut.protocol)
        assertEquals(53000, mut.srcPort)
        assertEquals(53, mut.dstPort)
        assertEquals(payload.size, mut.payloadLength)
    }

    @Test
    fun icmpv4AndIcmpv6PortUnreachableStopRetryStormsSafely() {
        val src = byteArrayOf(10, 233.toByte(), 233.toByte(), 1)
        val dst = byteArrayOf(142.toByte(), 250.toByte(), 185.toByte(), 78)
        val quicPkt = PacketParser.buildIpv4UdpPacket(src, 55555, dst, 443, ByteArray(64))

        val icmp4 = PacketParser.buildIcmpv4PortUnreachable(quicPkt, quicPkt.size)
        assertNotNull(icmp4)
        icmp4!!
        assertEquals(56, icmp4.size) // 20 outer IP + 8 ICMP + 20 inner IP + 8 inner UDP
        assertEquals(com.example.vpn.PROTO_ICMP, icmp4[9].toInt() and 0xFF)
        assertEquals(3, icmp4[20].toInt() and 0xFF) // Type 3: Destination Unreachable
        assertEquals(3, icmp4[21].toInt() and 0xFF) // Code 3: Port Unreachable
        assertArrayEquals(dst, icmp4.copyOfRange(12, 16))
        assertArrayEquals(src, icmp4.copyOfRange(16, 20))
        assertArrayEquals(quicPkt.copyOfRange(0, 28), icmp4.copyOfRange(28, 56))

        // IPv6 UDP unicast -> ICMPv6 Type 1 Code 4
        val v6Udp = ByteArray(68)
        v6Udp[0] = 0x60.toByte()
        v6Udp[5] = 28.toByte()
        v6Udp[6] = PROTO_UDP.toByte()
        v6Udp[7] = 64.toByte()
        v6Udp[8] = 0xFD.toByte(); v6Udp[23] = 1
        v6Udp[24] = 0x26; v6Udp[25] = 0x06; v6Udp[39] = 1
        val icmp6 = PacketParser.buildIcmpv6PortUnreachableIfUdp(v6Udp, v6Udp.size)
        assertNotNull(icmp6)
        icmp6!!
        assertEquals(com.example.vpn.PROTO_ICMPV6, icmp6[6].toInt() and 0xFF)
        assertEquals(1, icmp6[40].toInt() and 0xFF) // Type 1: Destination Unreachable
        assertEquals(4, icmp6[41].toInt() and 0xFF) // Code 4: Port Unreachable
        assertArrayEquals(v6Udp.copyOfRange(24, 40), icmp6.copyOfRange(8, 24))
        assertArrayEquals(v6Udp.copyOfRange(8, 24), icmp6.copyOfRange(24, 40))

        // Multicast IPv6 UDP must be ignored
        val v6Mcast = v6Udp.clone().apply { this[24] = 0xFF.toByte() }
        assertEquals(null, PacketParser.buildIcmpv6PortUnreachableIfUdp(v6Mcast, v6Mcast.size))
    }

    @Test
    fun dnsCacheTtlCachesEmptyNoErrorAndClampsTo1800s() {
        val emptyNoError = ByteArray(12).apply {
            this[2] = 0x81.toByte()
            this[3] = 0x80.toByte() // NOERROR
            this[5] = 1 // QDCOUNT=1, ANCOUNT=0
        }
        assertEquals(120L, PacketParser.extractDnsCacheTtlSeconds(emptyNoError))

        val nxDomain = emptyNoError.clone().apply { this[3] = 0x83.toByte() }
        assertEquals(0L, PacketParser.extractDnsCacheTtlSeconds(nxDomain))

        // Minimal A-record response with TTL = 3600s should clamp to 1800s
        val longTtlResp = ByteArrayOutputStream().apply {
            write(0x12); write(0x34)
            write(0x81); write(0x80)
            write(0x00); write(0x01) // QDCOUNT=1
            write(0x00); write(0x01) // ANCOUNT=1
            write(ByteArray(4))
            write(1); write('a'.code); write(0)
            write(0x00); write(0x01) // QTYPE A
            write(0x00); write(0x01) // QCLASS IN
            write(0xC0); write(0x0C) // pointer to name
            write(0x00); write(0x01) // TYPE A
            write(0x00); write(0x01) // CLASS IN
            write(0x00); write(0x00); write(0x0E); write(0x10) // TTL = 3600
            write(0x00); write(0x04) // RDLENGTH = 4
            write(byteArrayOf(1, 2, 3, 4))
        }.toByteArray()
        assertEquals(1800L, PacketParser.extractDnsCacheTtlSeconds(longTtlResp))
    }

    @Test
    fun http2MultiplexerSharesSingleSocketAcrossConcurrentStreams() {
        val server = java.net.ServerSocket(0)
        val serverThread = Thread {
            server.accept().use { sock ->
                val ins = DataInputStream(sock.getInputStream())
                val outs = sock.getOutputStream()
                val outLock = Any()

                fun writeFrame(type: Int, flags: Int, sid: Int, payload: ByteArray) {
                    val hdr = byteArrayOf(
                        ((payload.size ushr 16) and 0xFF).toByte(),
                        ((payload.size ushr 8) and 0xFF).toByte(),
                        (payload.size and 0xFF).toByte(),
                        type.toByte(),
                        flags.toByte(),
                        ((sid ushr 24) and 0x7F).toByte(),
                        ((sid ushr 16) and 0xFF).toByte(),
                        ((sid ushr 8) and 0xFF).toByte(),
                        (sid and 0xFF).toByte()
                    )
                    synchronized(outLock) {
                        outs.write(hdr)
                        if (payload.isNotEmpty()) outs.write(payload)
                        outs.flush()
                    }
                }

                // Read HTTP/2 preface
                val preface = ByteArray(24)
                ins.readFully(preface)
                // Send server SETTINGS ACK-less empty frame
                writeFrame(0x4, 0x0, 0, ByteArray(0))

                val hdr = ByteArray(9)
                while (true) {
                    try {
                        ins.readFully(hdr)
                    } catch (_: Exception) {
                        break
                    }
                    val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    val type = hdr[3].toInt() and 0xFF
                    val flags = hdr[4].toInt() and 0xFF
                    val sid = ((hdr[5].toInt() and 0x7F) shl 24) or ((hdr[6].toInt() and 0xFF) shl 16) or ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
                    val payload = ByteArray(len).also { if (len > 0) ins.readFully(it) }

                    when (type) {
                        0x4 -> if ((flags and 0x1) == 0) writeFrame(0x4, 0x1, 0, ByteArray(0)) // SETTINGS ACK
                        0x1 -> {
                            // Reply :status 200 (HPACK static index 8 = 0x88)
                            writeFrame(0x1, 0x4, sid, byteArrayOf(0x88.toByte()))
                        }
                        0x0 -> {
                            // Echo DATA back with END_STREAM
                            writeFrame(0x0, 0x1, sid, payload)
                        }
                        0x6 -> if ((flags and 0x1) == 0) writeFrame(0x6, 0x1, 0, payload) // PING ACK
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val clientSock = java.net.Socket("127.0.0.1", server.localPort)
        val conn = com.example.vpn.Http2MultiplexedConnection(clientSock)
        try {
            conn.start()
            val s1 = conn.openStream("a.example:443", null, null, 5_000)!!
            val s2 = conn.openStream("b.example:443", null, null, 5_000)!!
            assertEquals(2, conn.activeStreamCount)

            val m1 = "stream-one".toByteArray()
            val m2 = "stream-two".toByteArray()
            s1.outputStream.write(m1); s1.outputStream.flush()
            s2.outputStream.write(m2); s2.outputStream.flush()

            val r1 = ByteArray(m1.size); DataInputStream(s1.inputStream).readFully(r1)
            val r2 = ByteArray(m2.size); DataInputStream(s2.inputStream).readFully(r2)
            assertArrayEquals(m1, r1)
            assertArrayEquals(m2, r2)

            s1.close()
            s2.close()
            assertEquals(0, conn.activeStreamCount)
        } finally {
            conn.close()
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun tunFixesSynAckMssMulticastAndOrphanRstBehaveCorrectly() {
        val src = byteArrayOf(10, 233.toByte(), 233.toByte(), 1)
        val dst = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)

        // 1. SYN+ACK with MSS = 1360 option (44-byte packet, data offset 6)
        val buf = ByteArray(64)
        val len = PacketParser.writeIpv4TcpSynAckWithMssInto(
            out = buf,
            srcIp = dst,
            srcPort = 443,
            dstIp = src,
            dstPort = 54321,
            seq = 1000L,
            ack = 2001L,
            windowSize = 65535,
            mss = 1360
        )
        assertEquals(44, len)
        assertEquals(0x60, buf[32].toInt() and 0xFF) // 24-byte TCP header
        assertEquals(TCP_SYN or TCP_ACK, buf[33].toInt() and 0x3F)
        assertEquals(0x02, buf[40].toInt() and 0xFF) // MSS kind
        assertEquals(0x04, buf[41].toInt() and 0xFF) // MSS length
        assertEquals(1360, ((buf[42].toInt() and 0xFF) shl 8) or (buf[43].toInt() and 0xFF))
        val parsedSynAck = PacketParser.parseIpv4(buf, len)!!
        assertEquals(24, parsedSynAck.tcpDataOffset)
        assertEquals(0, parsedSynAck.payloadLength)
        assertTrue(parsedSynAck.isSyn && parsedSynAck.isAck)

        // 2. Multicast / broadcast / unspecified IPv4 drop helper
        assertTrue(PacketParser.isMulticastOrBroadcastIpv4(PacketParser.ipv4BytesToInt(byteArrayOf(224.toByte(), 0, 0, 251.toByte()))))
        assertTrue(PacketParser.isMulticastOrBroadcastIpv4(PacketParser.ipv4BytesToInt(byteArrayOf(239.toByte(), 255.toByte(), 255.toByte(), 250.toByte()))))
        assertTrue(PacketParser.isMulticastOrBroadcastIpv4(PacketParser.ipv4BytesToInt(byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()))))
        assertTrue(PacketParser.isMulticastOrBroadcastIpv4(PacketParser.ipv4BytesToInt(byteArrayOf(0, 0, 0, 0))))
        assertFalse(PacketParser.isMulticastOrBroadcastIpv4(PacketParser.ipv4BytesToInt(byteArrayOf(1, 1, 1, 1))))
        assertFalse(PacketParser.isMulticastOrBroadcastIpv4(PacketParser.ipv4BytesToInt(byteArrayOf(192.toByte(), 168.toByte(), 1, 1))))

        // 3. IPv4 orphan TCP RST (RFC 793 §3.4)
        val mut = com.example.vpn.MutableIpv4Packet()
        val orphanAck = PacketParser.buildIpv4TcpPacket(src, 50001, dst, 443, 500L, 900L, TCP_ACK)
        assertTrue(PacketParser.parseIpv4Into(orphanAck, orphanAck.size, mut))
        val rstFromAck = PacketParser.buildIpv4TcpRstForOrphan(orphanAck, mut)!!
        val parsedRstAck = PacketParser.parseIpv4(rstFromAck, rstFromAck.size)!!
        assertTrue(parsedRstAck.isRst && !parsedRstAck.isAck)
        assertEquals(900L, parsedRstAck.tcpSeq)
        assertEquals(0L, parsedRstAck.tcpAck)

        val orphanFin = PacketParser.buildIpv4TcpPacket(src, 50001, dst, 443, 500L, 0L, 0x01) // FIN without ACK
        assertTrue(PacketParser.parseIpv4Into(orphanFin, orphanFin.size, mut))
        val rstFromFin = PacketParser.buildIpv4TcpRstForOrphan(orphanFin, mut)!!
        val parsedRstFin = PacketParser.parseIpv4(rstFromFin, rstFromFin.size)!!
        assertTrue(parsedRstFin.isRst && parsedRstFin.isAck)
        assertEquals(0L, parsedRstFin.tcpSeq)
        assertEquals(501L, parsedRstFin.tcpAck)

        val plainSyn = PacketParser.buildIpv4TcpPacket(src, 50001, dst, 443, 500L, 0L, TCP_SYN)
        assertTrue(PacketParser.parseIpv4Into(plainSyn, plainSyn.size, mut))
        assertEquals(null, PacketParser.buildIpv4TcpRstForOrphan(plainSyn, mut))

        val plainRst = PacketParser.buildIpv4TcpPacket(src, 50001, dst, 443, 500L, 0L, 0x04)
        assertTrue(PacketParser.parseIpv4Into(plainRst, plainRst.size, mut))
        assertEquals(null, PacketParser.buildIpv4TcpRstForOrphan(plainRst, mut))

        // 4. IPv6 orphan TCP RST (RFC 793 §3.4)
        val v6Ack = ByteArray(60).apply {
            this[0] = 0x60.toByte()
            this[5] = 20.toByte()
            this[6] = PROTO_TCP.toByte()
            this[7] = 64.toByte()
            this[8] = 0xFD.toByte(); this[23] = 1
            this[24] = 0x26; this[25] = 0x06; this[39] = 1
            this[40] = 0xC0.toByte(); this[41] = 0x01 // srcPort 49153
            this[42] = 0x01; this[43] = 0xBB.toByte() // dstPort 443
            this[47] = 50 // seq = 50
            this[51] = 77 // ack = 77
            this[52] = 0x50.toByte()
            this[53] = TCP_ACK.toByte()
        }
        val v6Rst = PacketParser.buildIpv6TcpRstForOrphan(v6Ack, v6Ack.size)!!
        assertEquals(0x04, v6Rst[53].toInt() and 0x3F) // RST only
        assertEquals(77, v6Rst[47].toInt() and 0xFF) // seq = orig ack

        val v6Fin = v6Ack.clone().apply { this[51] = 0; this[53] = 0x01 }
        val v6RstAck = PacketParser.buildIpv6TcpRstForOrphan(v6Fin, v6Fin.size)!!
        assertEquals(0x14, v6RstAck[53].toInt() and 0x3F) // RST|ACK
        assertEquals(51, v6RstAck[51].toInt() and 0xFF) // ack = seq + 1

        // 5. ICMPv6 skips link-local (fe80::/10) and unspecified (::)
        val v6LinkLocalUdp = ByteArray(68).apply {
            this[0] = 0x60.toByte()
            this[5] = 28.toByte()
            this[6] = PROTO_UDP.toByte()
            this[7] = 64.toByte()
            this[8] = 0xFD.toByte(); this[23] = 1
            this[24] = 0xFE.toByte(); this[25] = 0x80.toByte(); this[39] = 1
        }
        assertEquals(null, PacketParser.buildIcmpv6PortUnreachableIfUdp(v6LinkLocalUdp, v6LinkLocalUdp.size))
        val v6UnspecUdp = v6LinkLocalUdp.clone().apply { this[24] = 0; this[25] = 0; this[39] = 0 }
        assertEquals(null, PacketParser.buildIcmpv6PortUnreachableIfUdp(v6UnspecUdp, v6UnspecUdp.size))
    }

    @Test(timeout = 5_000)
    fun http2MultiplexerWriteThrowsInsteadOfSpinningWhenRemoteEndedWithZeroWindow() {
        val server = java.net.ServerSocket(0)
        val serverThread = Thread {
            server.accept().use { sock ->
                val ins = DataInputStream(sock.getInputStream())
                val outs = sock.getOutputStream()
                val outLock = Any()

                fun writeFrame(type: Int, flags: Int, sid: Int, payload: ByteArray) {
                    val hdr = byteArrayOf(
                        ((payload.size ushr 16) and 0xFF).toByte(),
                        ((payload.size ushr 8) and 0xFF).toByte(),
                        (payload.size and 0xFF).toByte(),
                        type.toByte(),
                        flags.toByte(),
                        ((sid ushr 24) and 0x7F).toByte(),
                        ((sid ushr 16) and 0xFF).toByte(),
                        ((sid ushr 8) and 0xFF).toByte(),
                        (sid and 0xFF).toByte()
                    )
                    synchronized(outLock) {
                        outs.write(hdr)
                        if (payload.isNotEmpty()) outs.write(payload)
                        outs.flush()
                    }
                }

                ins.readFully(ByteArray(24)) // preface
                // Send SETTINGS with INITIAL_WINDOW_SIZE (0x04) = 0
                writeFrame(0x4, 0x0, 0, byteArrayOf(0x00, 0x04, 0x00, 0x00, 0x00, 0x00))

                val hdr = ByteArray(9)
                while (true) {
                    try {
                        ins.readFully(hdr)
                    } catch (_: Exception) {
                        break
                    }
                    val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    val type = hdr[3].toInt() and 0xFF
                    val flags = hdr[4].toInt() and 0xFF
                    val sid = ((hdr[5].toInt() and 0x7F) shl 24) or ((hdr[6].toInt() and 0xFF) shl 16) or ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
                    if (len > 0) ins.readFully(ByteArray(len))

                    when (type) {
                        0x4 -> if ((flags and 0x1) == 0) writeFrame(0x4, 0x1, 0, ByteArray(0))
                        0x1 -> {
                            // Reply :status 200 with END_HEADERS | END_STREAM (0x05)
                            writeFrame(0x1, 0x5, sid, byteArrayOf(0x88.toByte()))
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val clientSock = java.net.Socket("127.0.0.1", server.localPort)
        val conn = com.example.vpn.Http2MultiplexedConnection(clientSock)
        try {
            conn.start()
            val stream = conn.openStream("ended.example:443", null, null, 5_000)!!
            var threw = false
            try {
                stream.outputStream.write(ByteArray(16))
            } catch (_: java.io.IOException) {
                threw = true
            }
            assertTrue("Expected IOException instead of busy-loop when remoteEnded && window==0", threw)
            stream.close()
        } finally {
            conn.close()
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun http400FixesRetryableStatusTrailingDotAndSplitClientHello() {
        // 1. Trailing dot stripped on hostnames
        assertEquals("example.com", TrustTunnelProtocolClient.normalizeConnectHost("example.com."))
        assertEquals("example.com:443", TrustTunnelProtocolClient.formatAuthority("example.com.", 443))

        // 2. isRetryableConnectError matches both h2 and HTTP/1.1/1.0 40x/50x and RST_STREAM
        assertTrue(TrustTunnelProtocolClient.isRetryableConnectError(java.io.IOException("TrustTunnel h2 CONNECT example.com:443 -> 400")))
        assertTrue(TrustTunnelProtocolClient.isRetryableConnectError(java.io.IOException("TrustTunnel h2 CONNECT example.com:443 -> 502")))
        assertTrue(TrustTunnelProtocolClient.isRetryableConnectError(java.io.IOException("TrustTunnel http/1.1 CONNECT example.com:443 -> HTTP/1.1 400 Bad Request")))
        assertTrue(TrustTunnelProtocolClient.isRetryableConnectError(java.io.IOException("TrustTunnel http/1.1 CONNECT example.com:443 -> HTTP/1.1 502 Bad Gateway")))
        assertTrue(TrustTunnelProtocolClient.isRetryableConnectError(java.io.IOException("TrustTunnel http/1.1 CONNECT example.com:443 -> HTTP/1.0 404 Not Found")))
        assertTrue(TrustTunnelProtocolClient.isRetryableConnectError(java.io.IOException("HTTP/2 RST_STREAM (code 0)")))
        assertFalse(TrustTunnelProtocolClient.isRetryableConnectError(java.io.IOException("Connection timed out")))
        assertFalse(TrustTunnelProtocolClient.isRetryableConnectError(java.io.IOException("TrustTunnel http/1.1 CONNECT example.com:443 -> HTTP/1.1 200 OK")))

        // 3. expectedTlsClientHelloLength detects truncated post-quantum ClientHello records
        val splitHello = ByteArray(1360).apply {
            this[0] = 0x16.toByte() // Handshake
            this[1] = 0x03.toByte() // TLS 1.x
            this[2] = 0x01.toByte()
            // record length = 1800 (0x0708)
            this[3] = 0x07.toByte()
            this[4] = 0x08.toByte()
            this[5] = 0x01.toByte() // ClientHello
        }
        assertEquals(1805, PacketParser.expectedTlsClientHelloLength(splitHello))

        val plainHttp = "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n".toByteArray(Charsets.US_ASCII)
        assertEquals(0, PacketParser.expectedTlsClientHelloLength(plainHttp))
        assertEquals(0, PacketParser.expectedTlsClientHelloLength(ByteArray(3)))
    }

    @Test
    fun vpnDnsSniffingAndResolveServerHelpersWorkProperly() {
        // 1. Plain HTTP Host header sniffing
        assertEquals(
            "example.com",
            PacketParser.extractHttpHostHeader("GET /index.html HTTP/1.1\r\nHost: Example.COM\r\nUser-Agent: test\r\n\r\n".toByteArray())
        )
        assertEquals(
            "sub.example.org",
            PacketParser.extractHttpHostHeader("POST /api HTTP/1.1\r\nUser-Agent: curl\r\nhost: sub.example.org:8080\r\n\r\n".toByteArray())
        )
        assertEquals(
            "trail.example.net",
            PacketParser.extractHttpHostHeader("HEAD / HTTP/1.1\r\nHost: trail.example.net.\r\n\r\n".toByteArray())
        )
        assertEquals(
            null,
            PacketParser.extractHttpHostHeader(byteArrayOf(0x16, 0x03, 0x01, 0x00, 0x10, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
        )
        assertEquals(
            null,
            PacketParser.extractHttpHostHeader("GET / HTTP/1.1\r\nHost: bad host!\r\n\r\n".toByteArray())
        )

        // 2. DNS Type-A answer extraction (skips CNAME and AAAA)
        val dnsResp = ByteArrayOutputStream().apply {
            write(0x12); write(0x34) // ID
            write(0x81); write(0x80) // NOERROR
            write(0x00); write(0x01) // QDCOUNT = 1
            write(0x00); write(0x03) // ANCOUNT = 3
            write(ByteArray(4))
            // Question: test.com A IN
            write(4); write("test".toByteArray()); write(3); write("com".toByteArray()); write(0)
            write(0x00); write(0x01); write(0x00); write(0x01)
            // Answer 1: CNAME (type 5)
            write(0xC0); write(0x0C)
            write(0x00); write(0x05); write(0x00); write(0x01)
            write(0x00); write(0x00); write(0x00); write(0x3C)
            write(0x00); write(0x02); write(0xC0); write(0x0C)
            // Answer 2: A (type 1) -> 93.184.216.34
            write(0xC0); write(0x0C)
            write(0x00); write(0x01); write(0x00); write(0x01)
            write(0x00); write(0x00); write(0x00); write(0x3C)
            write(0x00); write(0x04)
            write(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))
            // Answer 3: AAAA (type 28) -> skipped
            write(0xC0); write(0x0C)
            write(0x00); write(0x1C); write(0x00); write(0x01)
            write(0x00); write(0x00); write(0x00); write(0x3C)
            write(0x00); write(0x10); write(ByteArray(16))
        }.toByteArray()
        assertEquals(listOf("93.184.216.34"), PacketParser.extractDnsAnswerIpv4s(dnsResp))

        val nxResp = dnsResp.clone().apply { this[3] = 0x83.toByte() }
        assertTrue(PacketParser.extractDnsAnswerIpv4s(nxResp).isEmpty())

        // 3. VpnDnsSettings defaults, modes, and IP validation
        val defaults = com.example.vpn.VpnDnsSettings()
        assertEquals(com.example.vpn.VpnDnsMode.AUTO, defaults.dnsMode)
        assertEquals("", defaults.customDnsServer)
        assertTrue(defaults.sniffingEnabled)
        assertTrue(defaults.resolveViaServer)
        assertEquals(4, com.example.vpn.VpnDnsMode.entries.size)
        assertTrue(com.example.vpn.VpnDnsSettings.isValidIpLiteral("1.1.1.1"))
        assertTrue(com.example.vpn.VpnDnsSettings.isValidIpLiteral("77.88.88.8"))
        assertTrue(com.example.vpn.VpnDnsSettings.isValidIpLiteral("2606:4700:4700::1111"))
        assertFalse(com.example.vpn.VpnDnsSettings.isValidIpLiteral("999.1.1.1"))
        assertFalse(com.example.vpn.VpnDnsSettings.isValidIpLiteral("1.1.1."))
        assertFalse(com.example.vpn.VpnDnsSettings.isValidIpLiteral("dns.google"))
    }

    @Test(timeout = 5_000)
    fun http2ReusedStreamRefusedPreservesActiveStreamAndRetries() {
        val server = java.net.ServerSocket(0)
        val serverThread = Thread {
            server.accept().use { sock ->
                val ins = DataInputStream(sock.getInputStream())
                val outs = sock.getOutputStream()
                val outLock = Any()

                fun writeFrame(type: Int, flags: Int, sid: Int, payload: ByteArray) {
                    val hdr = byteArrayOf(
                        ((payload.size ushr 16) and 0xFF).toByte(),
                        ((payload.size ushr 8) and 0xFF).toByte(),
                        (payload.size and 0xFF).toByte(),
                        type.toByte(),
                        flags.toByte(),
                        ((sid ushr 24) and 0x7F).toByte(),
                        ((sid ushr 16) and 0xFF).toByte(),
                        ((sid ushr 8) and 0xFF).toByte(),
                        (sid and 0xFF).toByte()
                    )
                    synchronized(outLock) {
                        outs.write(hdr)
                        if (payload.isNotEmpty()) outs.write(payload)
                        outs.flush()
                    }
                }

                ins.readFully(ByteArray(24)) // preface
                writeFrame(0x4, 0x0, 0, ByteArray(0))

                val hdr = ByteArray(9)
                while (true) {
                    try {
                        ins.readFully(hdr)
                    } catch (_: Exception) {
                        break
                    }
                    val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    val type = hdr[3].toInt() and 0xFF
                    val flags = hdr[4].toInt() and 0xFF
                    val sid = ((hdr[5].toInt() and 0x7F) shl 24) or ((hdr[6].toInt() and 0xFF) shl 16) or ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
                    val payload = ByteArray(len).also { if (len > 0) ins.readFully(it) }

                    when (type) {
                        0x4 -> if ((flags and 0x1) == 0) writeFrame(0x4, 0x1, 0, ByteArray(0))
                        0x1 -> {
                            if (sid == 1) {
                                writeFrame(0x1, 0x4, sid, byteArrayOf(0x88.toByte())) // 200 OK
                            } else {
                                // Send RST_STREAM with REFUSED_STREAM (7) on reused stream 3
                                writeFrame(0x3, 0x0, sid, byteArrayOf(0x00, 0x00, 0x00, 0x07))
                            }
                        }
                        0x0 -> writeFrame(0x0, 0x1, sid, payload)
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val clientSock = java.net.Socket("127.0.0.1", server.localPort)
        val conn = com.example.vpn.Http2MultiplexedConnection(clientSock)
        try {
            conn.start()
            val s1 = conn.openStream("first.example:443", null, null, 5_000, isReused = false)!!
            var refusedEx: com.example.vpn.Http2ConnectionPool.ConnectionUnavailableException? = null
            try {
                conn.openStream("second.example:443", null, null, 5_000, isReused = true)
            } catch (e: com.example.vpn.Http2ConnectionPool.ConnectionUnavailableException) {
                refusedEx = e
            }
            assertNotNull("Expected ConnectionUnavailableException for REFUSED_STREAM", refusedEx)
            assertFalse("REFUSED_STREAM must not tear down active stream 1", refusedEx!!.shouldCloseConnection)
            assertTrue("Connection should remain alive for active stream 1", conn.isAlive)

            val msg = "still-alive".toByteArray()
            s1.outputStream.write(msg); s1.outputStream.flush()
            val echo = ByteArray(msg.size)
            DataInputStream(s1.inputStream).readFully(echo)
            assertArrayEquals(msg, echo)
            s1.close()
        } finally {
            conn.close()
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun filterSystemIpv4DnsExcludesInvalidAndTunAddresses() {
        val addrs = listOf(
            java.net.InetAddress.getByName("2001:4860:4860::8888"),
            java.net.InetAddress.getByName("0.0.0.0"),
            java.net.InetAddress.getByName("127.0.0.1"),
            java.net.InetAddress.getByName("10.233.233.1"),
            java.net.InetAddress.getByName("10.233.233.2"),
            java.net.InetAddress.getByName("192.168.1.1"),
            java.net.InetAddress.getByName("192.168.1.1"),
            java.net.InetAddress.getByName("77.88.8.8"),
            java.net.InetAddress.getByName("1.1.1.1")
        )
        val filtered = com.example.vpn.TrustTunnelVpnService.filterSystemIpv4Dns(addrs)
        assertEquals(2, filtered.size)
        assertArrayEquals(byteArrayOf(192.toByte(), 168.toByte(), 1, 1), filtered[0])
        assertArrayEquals(byteArrayOf(77, 88, 8, 8), filtered[1])
    }

    @Test
    fun base64CompatMatchesStandardAndHandlesEdgeCases() {
        val samples = listOf(
            ByteArray(0),
            byteArrayOf(0),
            "f".toByteArray(),
            "fo".toByteArray(),
            "foo".toByteArray(),
            "foob".toByteArray(),
            "fooba".toByteArray(),
            "foobar".toByteArray(),
            byteArrayOf(0xFB.toByte(), 0xEF.toByte(), 0xFF.toByte(), 0x00, 0x7F, 0x80.toByte())
        )
        for (raw in samples) {
            val std = com.example.vpn.Base64Compat.encode(raw)
            val expectedStd = java.util.Base64.getEncoder().encodeToString(raw)
            assertEquals(expectedStd, std)
            assertArrayEquals(raw, com.example.vpn.Base64Compat.decode(std))

            val urlNoPad = com.example.vpn.Base64Compat.encodeUrlNoPadding(raw)
            val expectedUrl = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
            assertEquals(expectedUrl, urlNoPad)
            assertArrayEquals(raw, com.example.vpn.Base64Compat.decode(urlNoPad))
        }
        assertArrayEquals("foobar".toByteArray(), com.example.vpn.Base64Compat.decode("Zm9v\n YmFy\r\n"))
        var threw = false
        try {
            com.example.vpn.Base64Compat.decode("abcde")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Invalid length (mod 4 == 1) must throw", threw)
    }

    @Test
    fun vpnDnsModeOffIsSelectableAndDoesNotChangeDefault() {
        val defaults = com.example.vpn.VpnDnsSettings()
        assertEquals(com.example.vpn.VpnDnsMode.AUTO, defaults.dnsMode)

        val offMode = com.example.vpn.VpnDnsMode.entries.firstOrNull { it.name == "OFF" }
        assertNotNull(offMode)
        assertEquals(com.example.vpn.VpnDnsMode.OFF, offMode)

        val updated = defaults.copy(dnsMode = com.example.vpn.VpnDnsMode.OFF, customDnsServer = "9.9.9.9")
        assertEquals(com.example.vpn.VpnDnsMode.OFF, updated.dnsMode)
        assertEquals(3, com.example.vpn.VpnDnsMode.OFF.ordinal)
    }

    @Test
    fun socks5UdpCodecHandlesIpv4DomainIpv6AndRejectsFragmented() {
        val dnsPayload = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00)
        val ipv4Bytes = byteArrayOf(1, 1, 1, 1)
        val builtV4 = com.example.vpn.Socks5UdpCodec.build(ipv4Bytes, 53, dnsPayload)!!
        val parsedV4 = com.example.vpn.Socks5UdpCodec.parse(builtV4, builtV4.size)!!
        assertEquals("1.1.1.1", parsedV4.dstHost)
        assertArrayEquals(ipv4Bytes, parsedV4.dstIpBytes)
        assertEquals(53, parsedV4.dstPort)
        assertFalse(parsedV4.isIpv6)
        assertArrayEquals(dnsPayload, parsedV4.payload)

        // Fragmented datagram (FRAG != 0) must be rejected per RFC 1928
        val frag = builtV4.clone().apply { this[2] = 0x01 }
        assertEquals(null, com.example.vpn.Socks5UdpCodec.parse(frag, frag.size))

        // Domain ATYP=0x03
        val domainBytes = "dns.adguard-dns.com".toByteArray()
        val domainPkt = ByteArray(4 + 1 + domainBytes.size + 2 + dnsPayload.size).apply {
            this[3] = 0x03
            this[4] = domainBytes.size.toByte()
            System.arraycopy(domainBytes, 0, this, 5, domainBytes.size)
            val portOff = 5 + domainBytes.size
            this[portOff] = 0x03
            this[portOff + 1] = 0x55 // 853 (DoQ)
            System.arraycopy(dnsPayload, 0, this, portOff + 2, dnsPayload.size)
        }
        val parsedDomain = com.example.vpn.Socks5UdpCodec.parse(domainPkt, domainPkt.size)!!
        assertEquals("dns.adguard-dns.com", parsedDomain.dstHost)
        assertEquals(null, parsedDomain.dstIpBytes)
        assertEquals(853, parsedDomain.dstPort)
        assertFalse(parsedDomain.isIpv6)
        assertArrayEquals(dnsPayload, parsedDomain.payload)

        // IPv6 ATYP=0x04
        val v6Bytes = java.net.InetAddress.getByName("2606:4700:4700::1111").address
        val builtV6 = com.example.vpn.Socks5UdpCodec.build(v6Bytes, 443, dnsPayload)!!
        val parsedV6 = com.example.vpn.Socks5UdpCodec.parse(builtV6, builtV6.size)!!
        assertEquals("2606:4700:4700::1111", parsedV6.dstHost)
        assertEquals(443, parsedV6.dstPort)
        assertTrue(parsedV6.isIpv6)
        assertArrayEquals(dnsPayload, parsedV6.payload)

        // Reply header encodes bind IP and port big-endian
        val reply = com.example.vpn.Socks5UdpCodec.buildReplyHeader(0x00, java.net.InetAddress.getByName("127.0.0.1"), 41234)
        assertEquals(10, reply.size)
        assertEquals(5, reply[0].toInt())
        assertEquals(0, reply[1].toInt())
        assertEquals(1, reply[3].toInt())
        assertEquals(127, reply[4].toInt() and 0xFF)
        assertEquals(41234, ((reply[8].toInt() and 0xFF) shl 8) or (reply[9].toInt() and 0xFF))
    }

    @Test(timeout = 5_000)
    fun http2ReusedStreamNoErrorRetriesWithoutClosingConnection() {
        val server = java.net.ServerSocket(0)
        val serverThread = Thread {
            server.accept().use { sock ->
                val ins = DataInputStream(sock.getInputStream())
                val outs = sock.getOutputStream()
                val outLock = Any()

                fun writeFrame(type: Int, flags: Int, sid: Int, payload: ByteArray) {
                    val hdr = byteArrayOf(
                        ((payload.size ushr 16) and 0xFF).toByte(),
                        ((payload.size ushr 8) and 0xFF).toByte(),
                        (payload.size and 0xFF).toByte(),
                        type.toByte(),
                        flags.toByte(),
                        ((sid ushr 24) and 0x7F).toByte(),
                        ((sid ushr 16) and 0xFF).toByte(),
                        ((sid ushr 8) and 0xFF).toByte(),
                        (sid and 0xFF).toByte()
                    )
                    synchronized(outLock) {
                        outs.write(hdr)
                        if (payload.isNotEmpty()) outs.write(payload)
                        outs.flush()
                    }
                }

                ins.readFully(ByteArray(24)) // preface
                writeFrame(0x4, 0x0, 0, ByteArray(0))

                val hdr = ByteArray(9)
                while (true) {
                    try {
                        ins.readFully(hdr)
                    } catch (_: Exception) {
                        break
                    }
                    val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    val type = hdr[3].toInt() and 0xFF
                    val flags = hdr[4].toInt() and 0xFF
                    val sid = ((hdr[5].toInt() and 0x7F) shl 24) or ((hdr[6].toInt() and 0xFF) shl 16) or ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
                    val payload = ByteArray(len).also { if (len > 0) ins.readFully(it) }

                    when (type) {
                        0x4 -> if ((flags and 0x1) == 0) writeFrame(0x4, 0x1, 0, ByteArray(0))
                        0x1 -> {
                            if (sid == 1) {
                                writeFrame(0x1, 0x4, sid, byteArrayOf(0x88.toByte())) // 200 OK
                            } else {
                                // Send RST_STREAM with NO_ERROR (0) on reused stream 3 before headers
                                writeFrame(0x3, 0x0, sid, byteArrayOf(0x00, 0x00, 0x00, 0x00))
                            }
                        }
                        0x0 -> writeFrame(0x0, 0x1, sid, payload)
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val clientSock = java.net.Socket("127.0.0.1", server.localPort)
        val conn = com.example.vpn.Http2MultiplexedConnection(clientSock)
        try {
            conn.start()
            val s1 = conn.openStream("first.example:443", null, null, 5_000, isReused = false)!!
            var retryEx: com.example.vpn.Http2ConnectionPool.ConnectionUnavailableException? = null
            try {
                conn.openStream("dns.cloudflare.com:443", null, null, 5_000, isReused = true)
            } catch (e: com.example.vpn.Http2ConnectionPool.ConnectionUnavailableException) {
                retryEx = e
            }
            assertNotNull("Expected ConnectionUnavailableException for reused NO_ERROR RST_STREAM", retryEx)
            assertFalse("NO_ERROR RST_STREAM on reused stream must not close active connection", retryEx!!.shouldCloseConnection)
            assertTrue("Connection must stay alive for active stream 1", conn.isAlive)
            s1.close()
        } finally {
            conn.close()
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test(timeout = 5_000)
    fun http2NoErrorAfterHeadersReturnsCleanEof() {
        val server = java.net.ServerSocket(0)
        val serverThread = Thread {
            server.accept().use { sock ->
                val ins = DataInputStream(sock.getInputStream())
                val outs = sock.getOutputStream()

                fun writeFrame(type: Int, flags: Int, sid: Int, payload: ByteArray) {
                    outs.write(byteArrayOf(
                        ((payload.size ushr 16) and 0xFF).toByte(),
                        ((payload.size ushr 8) and 0xFF).toByte(),
                        (payload.size and 0xFF).toByte(),
                        type.toByte(),
                        flags.toByte(),
                        ((sid ushr 24) and 0x7F).toByte(),
                        ((sid ushr 16) and 0xFF).toByte(),
                        ((sid ushr 8) and 0xFF).toByte(),
                        (sid and 0xFF).toByte()
                    ))
                    if (payload.isNotEmpty()) outs.write(payload)
                    outs.flush()
                }

                ins.readFully(ByteArray(24))
                writeFrame(0x4, 0x0, 0, ByteArray(0))

                val hdr = ByteArray(9)
                while (true) {
                    try {
                        ins.readFully(hdr)
                    } catch (_: Exception) {
                        break
                    }
                    val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    val type = hdr[3].toInt() and 0xFF
                    val flags = hdr[4].toInt() and 0xFF
                    val sid = ((hdr[5].toInt() and 0x7F) shl 24) or ((hdr[6].toInt() and 0xFF) shl 16) or ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
                    if (len > 0) ins.readFully(ByteArray(len))

                    when (type) {
                        0x4 -> if ((flags and 0x1) == 0) writeFrame(0x4, 0x1, 0, ByteArray(0))
                        0x1 -> {
                            writeFrame(0x1, 0x4, sid, byteArrayOf(0x88.toByte())) // 200 OK
                            writeFrame(0x0, 0x0, sid, "ok".toByteArray())
                            // Graceful close via RST_STREAM NO_ERROR (0)
                            writeFrame(0x3, 0x0, sid, byteArrayOf(0x00, 0x00, 0x00, 0x00))
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val clientSock = java.net.Socket("127.0.0.1", server.localPort)
        val conn = com.example.vpn.Http2MultiplexedConnection(clientSock)
        try {
            conn.start()
            val stream = conn.openStream("dns.cloudflare.com:443", null, null, 5_000, isReused = false)!!
            val buf = ByteArray(16)
            val n1 = stream.inputStream.read(buf)
            assertEquals("ok", String(buf, 0, n1))
            val eof = stream.inputStream.read(buf)
            assertEquals(-1, eof)
            stream.close()
        } finally {
            conn.close()
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun buildDnsQueryAndPublicIpv4Validation() {
        val q = PacketParser.buildDnsQuery("DNS.Cloudflare.com.", qtype = 1, txId = 0x1234)!!
        assertEquals(0x12, q[0].toInt() and 0xFF)
        assertEquals(0x34, q[1].toInt() and 0xFF)
        assertEquals(0x01, q[2].toInt() and 0xFF)
        assertEquals("dns.cloudflare.com", PacketParser.extractDnsQueryDomain(q))
        assertEquals(1, PacketParser.extractDnsQueryType(q))
        assertEquals(null, PacketParser.buildDnsQuery(""))
        assertEquals(null, PacketParser.buildDnsQuery("bad..domain"))
        assertEquals(null, PacketParser.buildDnsQuery("a".repeat(64) + ".com"))
        assertEquals(null, PacketParser.buildDnsQuery("evil/host.com"))

        assertTrue(PacketParser.isUsablePublicIpv4("104.16.248.249"))
        assertTrue(PacketParser.isUsablePublicIpv4("1.1.1.1"))
        assertFalse(PacketParser.isUsablePublicIpv4("0.0.0.0"))
        assertFalse(PacketParser.isUsablePublicIpv4("127.0.0.1"))
        assertFalse(PacketParser.isUsablePublicIpv4("10.0.0.1"))
        assertFalse(PacketParser.isUsablePublicIpv4("169.254.1.1"))
        assertFalse(PacketParser.isUsablePublicIpv4("172.16.0.1"))
        assertFalse(PacketParser.isUsablePublicIpv4("192.168.1.1"))
        assertFalse(PacketParser.isUsablePublicIpv4("198.18.0.15"))
        assertFalse(PacketParser.isUsablePublicIpv4("198.19.255.1"))
        assertFalse(PacketParser.isUsablePublicIpv4("224.0.0.1"))
        assertFalse(PacketParser.isUsablePublicIpv4("dns.cloudflare.com"))
    }

    @Test(timeout = 5_000)
    fun http2ReusedStreamServerCloseTriggersRetryableUnavailable() {
        val server = java.net.ServerSocket(0)
        val serverThread = Thread {
            server.accept().use { sock ->
                val ins = DataInputStream(sock.getInputStream())
                val outs = sock.getOutputStream()
                ins.readFully(ByteArray(24)) // client preface
                // Send empty SETTINGS frame
                outs.write(byteArrayOf(0, 0, 0, 0x4, 0, 0, 0, 0, 0))
                outs.flush()
                // Wait for HEADERS frame then abruptly close the TCP socket
                val hdr = ByteArray(9)
                while (true) {
                    try {
                        ins.readFully(hdr)
                        val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                        val type = hdr[3].toInt() and 0xFF
                        if (len > 0) ins.readFully(ByteArray(len))
                        if (type == 0x1) {
                            break // Abruptly drop socket before sending response headers
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val clientSock = java.net.Socket("127.0.0.1", server.localPort)
        val conn = com.example.vpn.Http2MultiplexedConnection(clientSock)
        try {
            conn.start()
            var unavailable: com.example.vpn.Http2ConnectionPool.ConnectionUnavailableException? = null
            try {
                conn.openStream("1.1.1.1:53", null, null, 5_000, isReused = true)
            } catch (e: com.example.vpn.Http2ConnectionPool.ConnectionUnavailableException) {
                unavailable = e
            }
            assertNotNull(
                "Abrupt EOF while awaiting headers must throw ConnectionUnavailableException for pool retry",
                unavailable
            )
            assertTrue("Closed connection must be evicted from pool", unavailable!!.shouldCloseConnection)
        } finally {
            conn.close()
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun devDiagnosticsLogRedactsSecretsAndExportsSafeSummary() {
        val raw1 = "CONNECT example.com:443 Proxy-Authorization: Basic dXNlcjpzZWNyZXQ= done"
        val safe1 = com.example.vpn.DevDiagnosticsLog.redactSecrets(raw1)
        assertFalse(safe1.contains("dXNlcjpzZWNyZXQ="))
        assertTrue(safe1.contains("[REDACTED]"))

        val raw2 = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secret"
        val safe2 = com.example.vpn.DevDiagnosticsLog.redactSecrets(raw2)
        assertFalse(safe2.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(safe2.contains("[REDACTED]"))

        val profile = com.example.vpn.TrustTunnelProfile(
            name = "Test",
            hostname = "vpn.example.com",
            address = "1.2.3.4",
            port = 443,
            username = "super_secret_user",
            password = "super_secret_password",
            certificateDerBase64 = "CERTDATA_SHOULD_NOT_EXPORT"
        )
        val export = com.example.vpn.DevDiagnosticsLog.buildExportText(
            appVersion = "1.4.5",
            updateChannel = com.example.update.UpdateChannel.DEV,
            operatingMode = com.example.vpn.OperatingMode.LOCAL_PROXY,
            vpnDnsSettings = com.example.vpn.VpnDnsSettings(),
            disableIpv6 = false,
            activeProfile = profile,
            liveLogs = emptyList(),
            devEntries = listOf(
                com.example.vpn.DevLogEntry(1L, 1_700_000_000_000L, "H2", "test event")
            )
        )
        assertTrue(export.contains("Update Channel: DEV"))
        assertTrue(export.contains("[H2] test event"))
        assertFalse(export.contains("super_secret_user"))
        assertFalse(export.contains("super_secret_password"))
        assertFalse(export.contains("CERTDATA_SHOULD_NOT_EXPORT"))
    }

    @Test(timeout = 10_000)
    fun http2MultiplexerSendsStrictlyIncreasingStreamIdsUnderConcurrency() {
        val server = java.net.ServerSocket(0)
        val outOfOrderError = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val seenIds = java.util.Collections.synchronizedList(ArrayList<Int>())

        val serverThread = Thread {
            server.accept().use { sock ->
                val ins = DataInputStream(sock.getInputStream())
                val outs = sock.getOutputStream()
                val outLock = Any()

                fun writeFrame(type: Int, flags: Int, sid: Int, payload: ByteArray) {
                    val hdr = byteArrayOf(
                        ((payload.size ushr 16) and 0xFF).toByte(),
                        ((payload.size ushr 8) and 0xFF).toByte(),
                        (payload.size and 0xFF).toByte(),
                        type.toByte(),
                        flags.toByte(),
                        ((sid ushr 24) and 0x7F).toByte(),
                        ((sid ushr 16) and 0xFF).toByte(),
                        ((sid ushr 8) and 0xFF).toByte(),
                        (sid and 0xFF).toByte()
                    )
                    synchronized(outLock) {
                        outs.write(hdr)
                        if (payload.isNotEmpty()) outs.write(payload)
                        outs.flush()
                    }
                }

                ins.readFully(ByteArray(24)) // preface
                writeFrame(0x4, 0x0, 0, ByteArray(0))

                var lastClientSid = 0
                val hdr = ByteArray(9)
                while (true) {
                    try {
                        ins.readFully(hdr)
                    } catch (_: Exception) {
                        break
                    }
                    val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    val type = hdr[3].toInt() and 0xFF
                    val flags = hdr[4].toInt() and 0xFF
                    val sid = ((hdr[5].toInt() and 0x7F) shl 24) or ((hdr[6].toInt() and 0xFF) shl 16) or ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
                    if (len > 0) ins.readFully(ByteArray(len))

                    when (type) {
                        0x4 -> if ((flags and 0x1) == 0) writeFrame(0x4, 0x1, 0, ByteArray(0))
                        0x1 -> {
                            seenIds.add(sid)
                            if (sid <= lastClientSid) {
                                outOfOrderError.compareAndSet(null, "Received sId=$sid after lastClientSid=$lastClientSid")
                                val goaway = ByteArray(8).apply {
                                    this[0] = ((lastClientSid ushr 24) and 0x7F).toByte()
                                    this[1] = ((lastClientSid ushr 16) and 0xFF).toByte()
                                    this[2] = ((lastClientSid ushr 8) and 0xFF).toByte()
                                    this[3] = (lastClientSid and 0xFF).toByte()
                                    this[7] = 1 // PROTOCOL_ERROR
                                }
                                writeFrame(0x7, 0x0, 0, goaway)
                                break
                            }
                            lastClientSid = sid
                            writeFrame(0x1, 0x4, sid, byteArrayOf(0x88.toByte())) // :status 200
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val clientSock = java.net.Socket("127.0.0.1", server.localPort)
        val conn = com.example.vpn.Http2MultiplexedConnection(clientSock)
        try {
            conn.start()
            val threadCount = 16
            val startGate = java.util.concurrent.CountDownLatch(1)
            val doneGate = java.util.concurrent.CountDownLatch(threadCount)
            val failures = java.util.Collections.synchronizedList(ArrayList<Throwable>())
            val openedStreams = java.util.Collections.synchronizedList(ArrayList<com.example.vpn.TunnelStream>())

            repeat(threadCount) { idx ->
                Thread {
                    try {
                        startGate.await()
                        val st = conn.openStream("h$idx.example:443", null, null, 5_000, isReused = true)
                        assertNotNull(st)
                        openedStreams.add(st!!)
                    } catch (t: Throwable) {
                        failures.add(t)
                    } finally {
                        doneGate.countDown()
                    }
                }.start()
            }
            startGate.countDown()
            assertTrue("Timed out waiting for concurrent openStream calls", doneGate.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("Expected no out-of-order stream ID GOAWAY", null, outOfOrderError.get())
            assertTrue("Expected no failures, got: $failures", failures.isEmpty())
            assertEquals(threadCount, seenIds.size)
            for (i in 1 until seenIds.size) {
                assertTrue("Stream IDs not strictly increasing: $seenIds", seenIds[i] > seenIds[i - 1])
            }
            openedStreams.forEach { it.close() }
        } finally {
            conn.close()
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun socks5UdpNormalizesIpv4MappedAddressesAndKeysDirectFlowsBySenderPort() {
        val mapped = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(),
            127, 0, 0, 1
        )
        assertArrayEquals(
            byteArrayOf(127, 0, 0, 1),
            com.example.vpn.Socks5UdpCodec.normalizeIpv4MappedBytes(mapped)
        )
        val ipv4Addr = java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val mappedAddr = java.net.InetAddress.getByAddress(mapped)
        assertTrue(com.example.vpn.Socks5UdpCodec.addressesMatch(ipv4Addr, mappedAddr))
        assertFalse(
            com.example.vpn.Socks5UdpCodec.addressesMatch(
                ipv4Addr,
                java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2))
            )
        )

        val senderA = java.net.InetSocketAddress(ipv4Addr, 40001)
        val senderB = java.net.InetSocketAddress(ipv4Addr, 40002)
        val keyA = com.example.vpn.Socks5UdpCodec.directFlowKey(senderA, "185.73.193.69", 443)
        val keyB = com.example.vpn.Socks5UdpCodec.directFlowKey(senderB, "185.73.193.69", 443)
        assertTrue("Distinct client ephemeral ports targeting the same destination must not collide", keyA != keyB)
    }

    @Test(timeout = 10_000)
    fun socks5UdpDirectAssociateRoutesRepliesToDistinctClientPorts() {
        // Save and restore global bus state touched by handleSocks5UdpAssociate
        val prevEngine = com.example.vpn.VpnRuntimeBus.activeEngine
        val prevDisableIpv6 = com.example.vpn.VpnRuntimeBus.disableIpv6
        val loopback = java.net.InetAddress.getLoopbackAddress()
        val echoServer = java.net.DatagramSocket(0, loopback)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val controlServer = java.net.ServerSocket(0, 4, loopback)
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        )

        val echoThread = Thread {
            val buf = ByteArray(1024)
            val pkt = java.net.DatagramPacket(buf, buf.size)
            while (running.get() && !echoServer.isClosed) {
                try {
                    pkt.length = buf.size
                    echoServer.receive(pkt)
                    echoServer.send(java.net.DatagramPacket(pkt.data.copyOf(pkt.length), pkt.length, pkt.socketAddress))
                } catch (_: Exception) {
                    break
                }
            }
        }.apply { isDaemon = true; start() }

        val handlerThread = Thread {
            try {
                controlServer.accept().use { accepted ->
                    com.example.vpn.handleSocks5UdpAssociate(
                        client = accepted,
                        output = accepted.getOutputStream(),
                        requestedClientHost = "127.0.0.1",
                        profile = com.example.vpn.TrustTunnelProfile(
                            name = "Test",
                            hostname = "vpn.example.com",
                            address = "127.0.0.1",
                            port = 443
                        ),
                        scope = scope,
                        dispatcher = kotlinx.coroutines.Dispatchers.IO,
                        isRunning = { running.get() },
                        udp2RelayProvider = { throw AssertionError("DIRECT UDP must not initialize _udp2 relay") }
                    )
                }
            } catch (_: Exception) {
                // Closed at end of test
            }
        }.apply { isDaemon = true; start() }

        try {
            com.example.vpn.VpnRuntimeBus.disableIpv6 = true
            com.example.vpn.VpnRuntimeBus.activeEngine = com.example.engine.RoutingEngine(
                rules = listOf(
                    com.example.engine.RoutingRule(
                        id = 1L,
                        name = "Direct Loopback",
                        matchers = listOf("127.0.0.1/32"),
                        action = com.example.engine.RouteAction.DIRECT,
                        protocol = com.example.engine.RouteProtocol.UDP
                    )
                ),
                geoIpDb = null,
                geoSiteDb = null
            )

            java.net.Socket(loopback, controlServer.localPort).use { ctrl ->
                val ins = DataInputStream(ctrl.getInputStream())
                val reply = ByteArray(10)
                ins.readFully(reply)
                assertEquals(5, reply[0].toInt() and 0xFF)
                assertEquals(0, reply[1].toInt() and 0xFF)
                val relayPort = ((reply[8].toInt() and 0xFF) shl 8) or (reply[9].toInt() and 0xFF)
                val relayAddr = java.net.InetSocketAddress(loopback, relayPort)

                val client1 = java.net.DatagramSocket(0, loopback).apply { soTimeout = 2_000 }
                val client2 = java.net.DatagramSocket(0, loopback).apply { soTimeout = 2_000 }
                try {
                    val dstBytes = byteArrayOf(127, 0, 0, 1)
                    val msg1 = "quic-flow-one".toByteArray()
                    val msg2 = "quic-flow-two".toByteArray()
                    val d1 = com.example.vpn.Socks5UdpCodec.build(dstBytes, echoServer.localPort, msg1)!!
                    val d2 = com.example.vpn.Socks5UdpCodec.build(dstBytes, echoServer.localPort, msg2)!!

                    client1.send(java.net.DatagramPacket(d1, d1.size, relayAddr))
                    client2.send(java.net.DatagramPacket(d2, d2.size, relayAddr))

                    val r1 = java.net.DatagramPacket(ByteArray(1024), 1024)
                    val r2 = java.net.DatagramPacket(ByteArray(1024), 1024)
                    client1.receive(r1)
                    client2.receive(r2)

                    val p1 = com.example.vpn.Socks5UdpCodec.parse(r1.data, r1.length)!!
                    val p2 = com.example.vpn.Socks5UdpCodec.parse(r2.data, r2.length)!!
                    assertArrayEquals(msg1, p1.payload)
                    assertArrayEquals(msg2, p2.payload)
                } finally {
                    client1.close()
                    client2.close()
                }
            }
        } finally {
            running.set(false)
            com.example.vpn.VpnRuntimeBus.activeEngine = prevEngine
            com.example.vpn.VpnRuntimeBus.disableIpv6 = prevDisableIpv6
            echoServer.close()
            controlServer.close()
            kotlinx.coroutines.runBlocking { scope.coroutineContext[kotlinx.coroutines.Job]?.let { it.cancel() } }
            echoThread.join(1_000)
            handlerThread.join(1_000)
        }
    }

    class LoopbackH2SslSocket(private val delegate: java.net.Socket) : javax.net.ssl.SSLSocket() {
        override fun getApplicationProtocol(): String = "h2"
        override fun getInputStream(): java.io.InputStream = delegate.getInputStream()
        override fun getOutputStream(): java.io.OutputStream = delegate.getOutputStream()
        override fun close() = delegate.close()
        override fun isClosed(): Boolean = delegate.isClosed
        override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
        override fun getSoTimeout(): Int = delegate.soTimeout
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun getEnabledCipherSuites(): Array<String> = emptyArray()
        override fun setEnabledCipherSuites(suites: Array<out String>?) {}
        override fun getSupportedProtocols(): Array<String> = emptyArray()
        override fun getEnabledProtocols(): Array<String> = emptyArray()
        override fun setEnabledProtocols(protocols: Array<out String>?) {}
        override fun getSession(): javax.net.ssl.SSLSession? = null
        override fun addHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener?) {}
        override fun removeHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener?) {}
        override fun startHandshake() {}
        override fun setUseClientMode(mode: Boolean) {}
        override fun getUseClientMode(): Boolean = true
        override fun setNeedClientAuth(need: Boolean) {}
        override fun getNeedClientAuth(): Boolean = false
        override fun setWantClientAuth(want: Boolean) {}
        override fun getWantClientAuth(): Boolean = false
        override fun setEnableSessionCreation(flag: Boolean) {}
        override fun getEnableSessionCreation(): Boolean = true
    }

    @Test(timeout = 10_000)
    fun http2PoolMultiplexesWaitingCallersInParallelWithoutSerializingOnConnectLock() {
        val scopeKey = "test-pool-parallel-${System.nanoTime()}"
        val server = java.net.ServerSocket(0)
        val socketOpens = java.util.concurrent.atomic.AtomicInteger(0)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val scheduler = java.util.concurrent.Executors.newScheduledThreadPool(2)

        val acceptThread = Thread {
            while (running.get() && !server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    sock.use { s ->
                        val ins = DataInputStream(s.getInputStream())
                        val outs = s.getOutputStream()
                        val outLock = Any()

                        fun writeFrame(type: Int, flags: Int, sid: Int, payload: ByteArray) {
                            val hdr = byteArrayOf(
                                ((payload.size ushr 16) and 0xFF).toByte(),
                                ((payload.size ushr 8) and 0xFF).toByte(),
                                (payload.size and 0xFF).toByte(),
                                type.toByte(),
                                flags.toByte(),
                                ((sid ushr 24) and 0x7F).toByte(),
                                ((sid ushr 16) and 0xFF).toByte(),
                                ((sid ushr 8) and 0xFF).toByte(),
                                (sid and 0xFF).toByte()
                            )
                            synchronized(outLock) {
                                outs.write(hdr)
                                if (payload.isNotEmpty()) outs.write(payload)
                                outs.flush()
                            }
                        }

                        try {
                            ins.readFully(ByteArray(24))
                            writeFrame(0x4, 0x0, 0, ByteArray(0))
                            val hdr = ByteArray(9)
                            while (running.get()) {
                                ins.readFully(hdr)
                                val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                                val type = hdr[3].toInt() and 0xFF
                                val flags = hdr[4].toInt() and 0xFF
                                val sid = ((hdr[5].toInt() and 0x7F) shl 24) or ((hdr[6].toInt() and 0xFF) shl 16) or ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
                                if (len > 0) ins.readFully(ByteArray(len))
                                when (type) {
                                    0x4 -> if ((flags and 0x1) == 0) writeFrame(0x4, 0x1, 0, ByteArray(0))
                                    0x1 -> {
                                        // Simulate 220ms server RTT concurrently per stream
                                        scheduler.schedule({
                                            runCatching { writeFrame(0x1, 0x4, sid, byteArrayOf(0x88.toByte())) }
                                        }, 220L, java.util.concurrent.TimeUnit.MILLISECONDS)
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            // Socket closed
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val profile = TrustTunnelProfile(
            name = "PoolParallel",
            hostname = "pool.example.com",
            address = "127.0.0.1:${server.localPort}",
            port = server.localPort
        )
        try {
            val callers = 6
            val startGate = java.util.concurrent.CountDownLatch(1)
            val doneGate = java.util.concurrent.CountDownLatch(callers)
            val failures = java.util.Collections.synchronizedList(ArrayList<Throwable>())
            val opened = java.util.Collections.synchronizedList(ArrayList<com.example.vpn.TunnelStream>())

            repeat(callers) { idx ->
                Thread {
                    try {
                        startGate.await()
                        val st = com.example.vpn.Http2ConnectionPool.openConnectStream(
                            scopeKey = scopeKey,
                            profile = profile,
                            authority = "s$idx.example.com:443",
                            authHeader = null,
                            paddingHeader = null,
                            protectSocket = null,
                            ipv4Only = true,
                            readTimeoutMs = 5_000,
                            socketOpener = {
                                socketOpens.incrementAndGet()
                                Thread.sleep(60L) // Simulate TLS handshake so followers queue on connectLock
                                LoopbackH2SslSocket(java.net.Socket("127.0.0.1", server.localPort))
                            }
                        )
                        assertNotNull(st)
                        opened.add(st!!)
                    } catch (t: Throwable) {
                        failures.add(t)
                    } finally {
                        doneGate.countDown()
                    }
                }.start()
            }

            val startNs = System.nanoTime()
            startGate.countDown()
            assertTrue("Timed out waiting for parallel callers", doneGate.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertTrue("Expected no failures, got: $failures", failures.isEmpty())
            assertEquals("Expected all callers to share 1 TLS socket", 1, socketOpens.get())
            assertEquals(callers, opened.size)
            // Serialized openStream inside connectLock would take 60 + 6*220 = 1380ms+; parallel takes ~280ms
            assertTrue("Waiting callers appear serialized on connectLock (elapsed=${elapsedMs}ms)", elapsedMs < 950L)
            opened.forEach { it.close() }
        } finally {
            running.set(false)
            com.example.vpn.Http2ConnectionPool.closeScope(scopeKey)
            server.close()
            scheduler.shutdownNow()
            acceptThread.join(1_000)
        }
    }

    @Test(timeout = 10_000)
    fun http2PoolSkipsDuplicateSameConnRetryAndCachesServerRejectedAuthority() {
        val scopeKey = "test-pool-reject-${System.nanoTime()}"
        val server = java.net.ServerSocket(0)
        val socketOpens = java.util.concurrent.atomic.AtomicInteger(0)
        val blockedHeadersSeen = java.util.concurrent.atomic.AtomicInteger(0)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)

        val acceptThread = Thread {
            while (running.get() && !server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    sock.use { s ->
                        val ins = DataInputStream(s.getInputStream())
                        val outs = s.getOutputStream()
                        val outLock = Any()

                        fun writeFrame(type: Int, flags: Int, sid: Int, payload: ByteArray) {
                            val hdr = byteArrayOf(
                                ((payload.size ushr 16) and 0xFF).toByte(),
                                ((payload.size ushr 8) and 0xFF).toByte(),
                                (payload.size and 0xFF).toByte(),
                                type.toByte(),
                                flags.toByte(),
                                ((sid ushr 24) and 0x7F).toByte(),
                                ((sid ushr 16) and 0xFF).toByte(),
                                ((sid ushr 8) and 0xFF).toByte(),
                                (sid and 0xFF).toByte()
                            )
                            synchronized(outLock) {
                                outs.write(hdr)
                                if (payload.isNotEmpty()) outs.write(payload)
                                outs.flush()
                            }
                        }

                        try {
                            ins.readFully(ByteArray(24))
                            writeFrame(0x4, 0x0, 0, ByteArray(0))
                            val hdr = ByteArray(9)
                            while (running.get()) {
                                ins.readFully(hdr)
                                val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                                val type = hdr[3].toInt() and 0xFF
                                val flags = hdr[4].toInt() and 0xFF
                                val sid = ((hdr[5].toInt() and 0x7F) shl 24) or ((hdr[6].toInt() and 0xFF) shl 16) or ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
                                val payload = ByteArray(len).also { if (len > 0) ins.readFully(it) }
                                when (type) {
                                    0x4 -> if ((flags and 0x1) == 0) writeFrame(0x4, 0x1, 0, ByteArray(0))
                                    0x1 -> {
                                        val ascii = String(payload, Charsets.ISO_8859_1)
                                        if (ascii.contains("blocked.telemetry.example:443")) {
                                            blockedHeadersSeen.incrementAndGet()
                                            writeFrame(0x3, 0x0, sid, byteArrayOf(0, 0, 0, 0)) // RST_STREAM NO_ERROR
                                        } else {
                                            writeFrame(0x1, 0x4, sid, byteArrayOf(0x88.toByte())) // :status 200
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            // Socket closed
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val profile = TrustTunnelProfile(
            name = "PoolReject",
            hostname = "pool-reject.example.com",
            address = "127.0.0.1:${server.localPort}",
            port = server.localPort
        )
        fun open(auth: String) = com.example.vpn.Http2ConnectionPool.openConnectStream(
            scopeKey = scopeKey,
            profile = profile,
            authority = auth,
            authHeader = null,
            paddingHeader = null,
            protectSocket = null,
            ipv4Only = true,
            readTimeoutMs = 5_000,
            socketOpener = {
                socketOpens.incrementAndGet()
                LoopbackH2SslSocket(java.net.Socket("127.0.0.1", server.localPort))
            }
        )

        try {
            val good1 = open("good.example:443")!!
            assertEquals(1, socketOpens.get())

            // First rejected request probes existing socket once + 1 fresh socket (NO duplicate retry on existing!)
            var firstErr: Exception? = null
            try {
                open("blocked.telemetry.example:443")
            } catch (e: Exception) {
                firstErr = e
            }
            assertNotNull("Expected RST_STREAM failure", firstErr)
            assertEquals("Expected exactly 2 sockets total (initial + 1 fresh probe)", 2, socketOpens.get())
            assertEquals("Expected 2 HEADERS frames (no duplicate retry on same socket)", 2, blockedHeadersSeen.get())

            // Subsequent rejected requests must NOT open new TLS sockets
            repeat(3) {
                var err: Exception? = null
                try {
                    open("blocked.telemetry.example:443")
                } catch (e: Exception) {
                    err = e
                }
                assertNotNull(err)
            }
            assertEquals("Rejected authority cache must prevent additional TLS sockets", 2, socketOpens.get())
            assertEquals("Each cached rejection should only try once on existing socket", 5, blockedHeadersSeen.get())

            // Healthy domains keep working seamlessly on pooled sockets
            val good2 = open("good.example:443")!!
            assertEquals(2, socketOpens.get())
            good1.close()
            good2.close()
        } finally {
            running.set(false)
            com.example.vpn.Http2ConnectionPool.closeScope(scopeKey)
            server.close()
            acceptThread.join(1_000)
        }
    }
}
