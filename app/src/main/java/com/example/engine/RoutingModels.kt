package com.example.engine

enum class RouteAction(val label: String, val xrayOutbound: String) {
    PROXY("PROXY", "proxy"),
    DIRECT("DIRECT", "direct"),
    BLOCK("BLOCK", "block")
}

enum class RouteProtocol(val label: String) {
    ANY("ANY"),
    TCP("TCP"),
    UDP("UDP")
}

enum class DomainStrategy(val label: String, val description: String) {
    AS_IS("AsIs", "Matches domain only, without DNS resolution"),
    IP_IF_NON_MATCH("IPIfNonMatch", "Resolves IP if no domain rule matches"),
    IP_ON_DEMAND("IPOnDemand", "Resolves IP before each IP rule")
}

enum class GeoDatDomainType(val wireValue: Int, val prefix: String) {
    PLAIN(0, "keyword:"),
    REGEX(1, "regexp:"),
    ROOT_DOMAIN(2, "domain:"),
    FULL(3, "full:");

    companion object {
        fun fromWire(value: Int): GeoDatDomainType =
            entries.firstOrNull { it.wireValue == value } ?: ROOT_DOMAIN
    }
}

data class GeoDatCidr(
    val ip: ByteArray,
    val prefixLength: Int
) {
    fun toCidrString(): String = "${formatIpBytes(ip)}/$prefixLength"

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GeoDatCidr) return false
        return prefixLength == other.prefixLength && ip.contentEquals(other.ip)
    }

    override fun hashCode(): Int = 31 * ip.contentHashCode() + prefixLength
}

data class GeoDatDomainEntry(
    val type: GeoDatDomainType,
    val value: String,
    val attributes: Set<String> = emptySet()
) {
    fun toPatternString(): String {
        val attrSuffix = if (attributes.isNotEmpty()) " @${attributes.joinToString(" @")}" else ""
        return "${type.prefix}$value$attrSuffix"
    }
}

data class GeoIpGroup(
    val countryCode: String,
    val cidrs: List<GeoDatCidr>,
    val inverseMatch: Boolean = false
)

data class GeoSiteGroup(
    val category: String,
    val domains: List<GeoDatDomainEntry>
)

data class GeoIpDatabase(
    val groups: Map<String, GeoIpGroup>,
    val totalCidrs: Int,
    val parseTimeMs: Long
)

data class GeoSiteDatabase(
    val groups: Map<String, GeoSiteGroup>,
    val totalDomains: Int,
    val parseTimeMs: Long
)

data class GeoCategorySummary(
    val tag: String,
    val count: Int,
    val samples: List<String>,
    val isGeoIp: Boolean
)

data class RoutingRule(
    val id: Long = 0,
    val name: String,
    val matchers: List<String>,
    val action: RouteAction,
    val protocol: RouteProtocol = RouteProtocol.ANY,
    val ports: String = "",
    val enabled: Boolean = true,
    val priority: Int = 0
)

data class TraceStep(
    val ruleName: String,
    val action: RouteAction,
    val detail: String,
    val matched: Boolean
)

data class MatchResult(
    val input: String,
    val normalizedHost: String?,
    val inputIp: String?,
    val resolvedIps: List<String>,
    val port: Int?,
    val protocol: RouteProtocol,
    val action: RouteAction,
    val matchedRule: RoutingRule?,
    val matchedToken: String?,
    val matchedReason: String,
    val latencyMicros: Long,
    val trace: List<TraceStep>,
    val dnsError: String? = null
)

data class EngineStats(
    val compiledRules: Int = 0,
    val activeRules: Int = 0,
    val ipv4TrieNodes: Int = 0,
    val ipv6TrieNodes: Int = 0,
    val domainTrieNodes: Int = 0,
    val fullDomainEntries: Int = 0,
    val keywordEntries: Int = 0,
    val regexEntries: Int = 0,
    val compileTimeMs: Long = 0,
    val missingGeoIpTags: Set<String> = emptySet(),
    val missingGeoSiteTags: Set<String> = emptySet()
)

fun formatIpBytes(bytes: ByteArray): String {
    return if (bytes.size == 4) {
        "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}." +
            "${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
    } else if (bytes.size == 16) {
        val groups = IntArray(8) { i ->
            ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
        }
        // Compress longest run of zeros (RFC 5952)
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in groups.indices) {
            if (groups[i] == 0) {
                if (curStart == -1) curStart = i
                curLen++
                if (curLen > bestLen) {
                    bestLen = curLen
                    bestStart = curStart
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) {
            groups.joinToString(":") { it.toString(16) }
        } else {
            val left = groups.slice(0 until bestStart).joinToString(":") { it.toString(16) }
            val right = groups.slice((bestStart + bestLen) until 8).joinToString(":") { it.toString(16) }
            "${left}::${right}"
        }
    } else {
        bytes.joinToString("") { "%02x".format(it) }
    }
}
