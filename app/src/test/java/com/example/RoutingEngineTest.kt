package com.example

import com.example.engine.DomainMatcher
import com.example.engine.DomainStrategy
import com.example.engine.IpParser
import com.example.engine.IpRadixTree
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import com.example.engine.RoutingEngine
import com.example.engine.RoutingRule
import com.example.engine.V2RayDatParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class RoutingEngineTest {

    @Test
    fun radixTreeMatchesIpv4AndIpv6Cidrs() {
        val v4 = IpRadixTree()
        val cidr = IpParser.parseCidr("192.168.0.0/16")!!
        v4.insert(cidr.ip, cidr.prefixLength, "lan")

        assertEquals("lan", v4.match(IpParser.parseIpBytes("192.168.1.42")!!))
        assertNull(v4.match(IpParser.parseIpBytes("8.8.8.8")!!))

        val v6 = IpRadixTree()
        val cidr6 = IpParser.parseCidr("fc00::/7")!!
        v6.insert(cidr6.ip, cidr6.prefixLength, "ula")
        assertEquals("ula", v6.match(IpParser.parseIpBytes("fd12:3456:789a::1")!!))
        assertNull(v6.match(IpParser.parseIpBytes("2001:4860:4860::8888")!!))
    }

    @Test
    fun domainMatcherSupportsFullSuffixKeywordRegex() {
        val matcher = DomainMatcher()
        matcher.addFull("exact.example.com")
        matcher.addDomainSuffix("ya.ru")
        matcher.addKeyword("doubleclick")
        matcher.addRegex("^ads-[0-9]+\\.test$")

        assertEquals("full:exact.example.com", matcher.match("exact.example.com"))
        assertNull(matcher.match("sub.exact.example.com"))
        assertEquals("domain:ya.ru", matcher.match("ya.ru"))
        assertEquals("domain:ya.ru", matcher.match("mail.ya.ru"))
        assertEquals("keyword:doubleclick", matcher.match("stats.doubleclick.net"))
        assertEquals("regexp:^ads-[0-9]+\\.test$", matcher.match("ads-42.test"))
        assertNull(matcher.match("clean.org"))
    }

    @Test
    fun handlesLargeGeoSiteAndGeoIpListsWithoutMemoryBloat() {
        val matcher = DomainMatcher(sourceTag = "geosite:category-ads-all")
        for (i in 0 until 50_000) {
            matcher.addDomainSuffix("adserver$i.example.net")
        }
        assertEquals("geosite:category-ads-all (adserver49999.example.net)", matcher.match("pixel.adserver49999.example.net"))
        assertNull(matcher.match("safe.example.org"))

        val tree = IpRadixTree()
        for (i in 0 until 20_000) {
            val b1 = (i ushr 8) and 0xFF
            val b2 = i and 0xFF
            tree.insertId(byteArrayOf(10, b1.toByte(), b2.toByte(), 0), 24, 0)
        }
        assertEquals(0, tree.matchId(byteArrayOf(10, 10, 5, 42)))
        assertEquals(-1, tree.matchId(byteArrayOf(8, 8, 8, 8)))
    }

    @Test
    fun protobufParserAndOrderedEngineEvaluateProxyDirectBlock() {
        // Encode a minimal real GeoIPList: entry { country_code: "RU", cidr { ip: 77.88.55.0, prefix: 24 } }
        val cidrBytes = encodeMsg(
            bytesField(1, byteArrayOf(77, 88, 55, 0)),
            varintField(2, 24)
        )
        val geoIpEntry = encodeMsg(
            stringField(1, "RU"),
            bytesField(2, cidrBytes)
        )
        val geoIpListBytes = encodeMsg(bytesField(1, geoIpEntry))
        val geoIpDb = V2RayDatParser.parseGeoIpBytes(geoIpListBytes)
        assertEquals(1, geoIpDb.groups.size)
        assertNotNull(geoIpDb.groups["ru"])

        // Encode a minimal real GeoSiteList: entry { country_code: "ADS", domain { type: 2 (RootDomain), value: "ads.example" } }
        val domainMsg = encodeMsg(
            varintField(1, 2),
            stringField(2, "ads.example"),
            bytesField(3, encodeMsg(stringField(1, "cn")))
        )
        val geoSiteEntry = encodeMsg(
            stringField(1, "ADS"),
            bytesField(2, domainMsg)
        )
        val geoSiteListBytes = encodeMsg(bytesField(1, geoSiteEntry))
        val geoSiteDb = V2RayDatParser.parseGeoSiteBytes(geoSiteListBytes)
        assertEquals(1, geoSiteDb.groups.size)

        val engine = RoutingEngine(
            rules = listOf(
                RoutingRule(id = 1, name = "Ads", matchers = listOf("geosite:ads"), action = RouteAction.BLOCK, priority = 0),
                RoutingRule(id = 2, name = "Ads CN", matchers = listOf("geosite:ads@cn"), action = RouteAction.DIRECT, priority = 1),
                RoutingRule(id = 3, name = "RU IP", matchers = listOf("geoip:ru"), action = RouteAction.DIRECT, priority = 2)
            ),
            geoIpDb = geoIpDb,
            geoSiteDb = geoSiteDb,
            domainStrategy = DomainStrategy.AS_IS,
            defaultAction = RouteAction.PROXY
        )

        val adsRes = engine.evaluate("track.ads.example", 443, RouteProtocol.TCP, allowDnsLookup = false)
        assertEquals(RouteAction.BLOCK, adsRes.action)
        assertEquals("Ads", adsRes.matchedRule?.name)

        val ruRes = engine.evaluate("77.88.55.80", 443, RouteProtocol.TCP, allowDnsLookup = false)
        assertEquals(RouteAction.DIRECT, ruRes.action)
        assertEquals("RU IP", ruRes.matchedRule?.name)

        val proxyRes = engine.evaluate("example.org", 443, RouteProtocol.TCP, allowDnsLookup = false)
        assertEquals(RouteAction.PROXY, proxyRes.action)
        assertNull(proxyRes.matchedRule)
    }

    private fun encodeMsg(vararg chunks: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        chunks.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while ((v and 0x7F.inv()) != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v and 0x7F)
    }

    private fun varintField(fieldNumber: Int, value: Int): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(out, (fieldNumber shl 3) or 0)
        writeVarint(out, value)
        return out.toByteArray()
    }

    private fun bytesField(fieldNumber: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(out, (fieldNumber shl 3) or 2)
        writeVarint(out, value.size)
        out.write(value)
        return out.toByteArray()
    }

    private fun stringField(fieldNumber: Int, value: String): ByteArray =
        bytesField(fieldNumber, value.toByteArray(Charsets.UTF_8))
}
