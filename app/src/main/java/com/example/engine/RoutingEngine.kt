package com.example.engine

import com.example.LocaleHelper
import java.net.InetAddress

/**
 * Full ordered Xray/V2Ray-style routing engine with PROXY / DIRECT / BLOCK outbounds,
 * compact GeoIP radix trees (integer IDs), zero-overhead GeoSite HashSet matchers,
 * protocol/port filtering, and domain strategy.
 */
class RoutingEngine(
    rules: List<RoutingRule>,
    private val geoIpDb: GeoIpDatabase?,
    private val geoSiteDb: GeoSiteDatabase?,
    val domainStrategy: DomainStrategy = DomainStrategy.IP_IF_NON_MATCH,
    val defaultAction: RouteAction = RouteAction.PROXY
) {
    private class IpSourceMatcher(
        val label: String,
        val group: GeoIpGroup? // non-null for geoip:<tag> so we can find the exact CIDR on match without storing strings in tree
    )

    private class CompiledRule(
        val rule: RoutingRule,
        val portRanges: List<IntRange>,
        val domainMatchers: List<DomainMatcher>,
        val hasIpMatchers: Boolean,
        val ipv4Tree: IpRadixTree,
        val ipv6Tree: IpRadixTree,
        val ipSources: List<IpSourceMatcher>
    ) {
        val hasDomainMatchers: Boolean get() = domainMatchers.isNotEmpty()

        fun matchesProtocol(proto: RouteProtocol): Boolean =
            rule.protocol == RouteProtocol.ANY || proto == RouteProtocol.ANY || rule.protocol == proto

        fun matchesPort(port: Int?): Boolean {
            if (portRanges.isEmpty()) return true
            if (port == null) return false
            return portRanges.any { port in it }
        }

        fun matchDomain(host: String): String? {
            for (i in domainMatchers.indices) {
                val res = domainMatchers[i].match(host)
                if (res != null) return res
            }
            return null
        }

        fun matchIp(bytes: ByteArray): String? {
            if (!hasIpMatchers) return null
            val id = if (bytes.size == 4) ipv4Tree.matchId(bytes) else ipv6Tree.matchId(bytes)
            if (id < 0 || id !in ipSources.indices) return null
            val src = ipSources[id]
            val group = src.group
            if (group != null) {
                val matchedCidr = group.cidrs.firstOrNull { IpParser.matchesCidr(bytes, it) }
                if (matchedCidr != null) {
                    return "${src.label} (${matchedCidr.toCidrString()})"
                }
            }
            return src.label
        }
    }

    private val compiledRules: List<CompiledRule>
    val stats: EngineStats

    init {
        val startMs = System.currentTimeMillis()
        val missingGeoIp = linkedSetOf<String>()
        val missingGeoSite = linkedSetOf<String>()
        var totalV4Nodes = 0
        var totalV6Nodes = 0
        var totalDomainEntries = 0
        var totalFull = 0
        var totalKeyword = 0
        var totalRegex = 0

        val sortedActive = rules.filter { it.enabled }.sortedBy { it.priority }
        compiledRules = sortedActive.map { rule ->
            val inlineDomainMatcher = DomainMatcher()
            val domainMatchers = ArrayList<DomainMatcher>()
            val ipv4Tree = IpRadixTree()
            val ipv6Tree = IpRadixTree()
            val ipSources = ArrayList<IpSourceMatcher>()
            var hasIp = false

            for (raw in rule.matchers) {
                val token = raw.trim()
                if (token.isEmpty()) continue
                val lower = token.lowercase()

                when {
                    lower.startsWith("geosite:") -> {
                        val spec = token.substringAfter(":")
                        val tag = spec.substringBefore("@").trim().lowercase()
                        val attr = if ('@' in spec) spec.substringAfter("@").trim().lowercase() else null
                        val group = geoSiteDb?.groups?.get(tag)
                        if (group == null) {
                            missingGeoSite.add(if (attr != null) "$tag@$attr" else tag)
                        } else {
                            val sourceLabel = if (attr != null) "geosite:$tag@$attr" else "geosite:$tag"
                            val tagMatcher = DomainMatcher(sourceTag = sourceLabel)
                            for (entry in group.domains) {
                                if (attr != null && attr !in entry.attributes) continue
                                when (entry.type) {
                                    GeoDatDomainType.ROOT_DOMAIN -> tagMatcher.addDomainSuffix(entry.value)
                                    GeoDatDomainType.FULL -> tagMatcher.addFull(entry.value)
                                    GeoDatDomainType.PLAIN -> tagMatcher.addKeyword(entry.value)
                                    GeoDatDomainType.REGEX -> tagMatcher.addRegex(entry.value)
                                }
                            }
                            if (!tagMatcher.isEmpty) {
                                domainMatchers.add(tagMatcher)
                                totalDomainEntries += tagMatcher.trieNodeCount
                                totalFull += tagMatcher.fullCount
                                totalKeyword += tagMatcher.keywordCount
                                totalRegex += tagMatcher.regexCount
                            }
                        }
                    }

                    lower.startsWith("geoip:") -> {
                        val tag = token.substringAfter(":").trim().lowercase()
                        if (tag == "private") {
                            hasIp = true
                            PRIVATE_CIDRS.forEach { cidr ->
                                val parsed = IpParser.parseCidr(cidr) ?: return@forEach
                                val srcId = ipSources.size
                                ipSources.add(IpSourceMatcher("geoip:private ($cidr)", group = null))
                                if (parsed.ip.size == 4) ipv4Tree.insertId(parsed.ip, parsed.prefixLength, srcId)
                                else ipv6Tree.insertId(parsed.ip, parsed.prefixLength, srcId)
                            }
                        } else {
                            val group = geoIpDb?.groups?.get(tag)
                            if (group == null) {
                                missingGeoIp.add(tag)
                            } else {
                                // Single shared source ID per geoip:<tag> — zero String allocations per CIDR!
                                val srcId = ipSources.size
                                ipSources.add(IpSourceMatcher("geoip:$tag", group = group))
                                for (cidr in group.cidrs) {
                                    hasIp = true
                                    if (cidr.ip.size == 4) ipv4Tree.insertId(cidr.ip, cidr.prefixLength, srcId)
                                    else ipv6Tree.insertId(cidr.ip, cidr.prefixLength, srcId)
                                }
                            }
                        }
                    }

                    lower.startsWith("domain:") -> {
                        inlineDomainMatcher.addDomainSuffix(token.substringAfter(":"))
                    }

                    lower.startsWith("full:") -> {
                        inlineDomainMatcher.addFull(token.substringAfter(":"))
                    }

                    lower.startsWith("keyword:") -> {
                        inlineDomainMatcher.addKeyword(token.substringAfter(":"))
                    }

                    lower.startsWith("regexp:") -> {
                        inlineDomainMatcher.addRegex(token.substringAfter(":"))
                    }

                    lower.startsWith("*.") -> {
                        inlineDomainMatcher.addDomainSuffix(token.removePrefix("*."))
                    }

                    else -> {
                        val parsedCidr = IpParser.parseCidr(token)
                        if (parsedCidr != null) {
                            hasIp = true
                            val lbl = if ('/' in token) "CIDR $token" else "IP $token"
                            val srcId = ipSources.size
                            ipSources.add(IpSourceMatcher(lbl, group = null))
                            if (parsedCidr.ip.size == 4) ipv4Tree.insertId(parsedCidr.ip, parsedCidr.prefixLength, srcId)
                            else ipv6Tree.insertId(parsedCidr.ip, parsedCidr.prefixLength, srcId)
                        } else {
                            inlineDomainMatcher.addDomainSuffix(token)
                        }
                    }
                }
            }

            if (!inlineDomainMatcher.isEmpty) {
                domainMatchers.add(0, inlineDomainMatcher)
                totalDomainEntries += inlineDomainMatcher.trieNodeCount
                totalFull += inlineDomainMatcher.fullCount
                totalKeyword += inlineDomainMatcher.keywordCount
                totalRegex += inlineDomainMatcher.regexCount
            }

            totalV4Nodes += ipv4Tree.nodeCount
            totalV6Nodes += ipv6Tree.nodeCount

            CompiledRule(
                rule = rule,
                portRanges = parsePorts(rule.ports),
                domainMatchers = domainMatchers,
                hasIpMatchers = hasIp,
                ipv4Tree = ipv4Tree,
                ipv6Tree = ipv6Tree,
                ipSources = ipSources
            )
        }

        stats = EngineStats(
            compiledRules = rules.size,
            activeRules = compiledRules.size,
            ipv4TrieNodes = totalV4Nodes,
            ipv6TrieNodes = totalV6Nodes,
            domainTrieNodes = totalDomainEntries,
            fullDomainEntries = totalFull,
            keywordEntries = totalKeyword,
            regexEntries = totalRegex,
            compileTimeMs = System.currentTimeMillis() - startMs,
            missingGeoIpTags = missingGeoIp,
            missingGeoSiteTags = missingGeoSite
        )
    }

    data class FastRouteDecision(
        val action: RouteAction,
        val ruleName: String
    )

    /**
     * Zero-trace fast path for VPN and LocalProxy packet/flow hot paths.
     * Avoids allocating TraceStep lists, localized explanation strings, or DNS lookups.
     */
    fun evaluateFast(
        rawInput: String,
        port: Int?,
        protocol: RouteProtocol
    ): FastRouteDecision {
        val target = extractTargetHost(rawInput)
        val parsedIp = IpParser.parseIpBytes(target)
        val host = if (parsedIp == null) {
            var hasUpper = false
            for (i in target.indices) {
                if (target[i] in 'A'..'Z') {
                    hasUpper = true
                    break
                }
            }
            if (hasUpper) target.lowercase() else target
        } else null

        for (i in compiledRules.indices) {
            val compiled = compiledRules[i]
            if (!compiled.matchesProtocol(protocol)) continue
            if (!compiled.matchesPort(port)) continue

            if (host != null && compiled.hasDomainMatchers) {
                if (compiled.matchDomain(host) != null) {
                    return FastRouteDecision(compiled.rule.action, compiled.rule.name)
                }
            }
            if (parsedIp != null && compiled.hasIpMatchers) {
                val id = if (parsedIp.size == 4) {
                    compiled.ipv4Tree.matchId(parsedIp)
                } else {
                    compiled.ipv6Tree.matchId(parsedIp)
                }
                if (id >= 0) {
                    return FastRouteDecision(compiled.rule.action, compiled.rule.name)
                }
            }
        }
        return FastRouteDecision(defaultAction, "Default")
    }

    /**
     * Evaluate a domain, URL, or IPv4/IPv6 query against the compiled rules.
     * Call from a background dispatcher when [allowDnsLookup] is true.
     */
    fun evaluate(
        rawInput: String,
        port: Int?,
        protocol: RouteProtocol,
        allowDnsLookup: Boolean = true
    ): MatchResult {
        val startNs = System.nanoTime()
        val trace = ArrayList<TraceStep>()

        val target = extractTargetHost(rawInput)
        val parsedIp = IpParser.parseIpBytes(target)
        val host = if (parsedIp == null) target.lowercase() else null
        var resolvedIps: List<ByteArray> = if (parsedIp != null) listOf(parsedIp) else emptyList()
        var dnsPerformed = parsedIp != null
        var dnsError: String? = null

        fun ensureDnsResolved() {
            if (dnsPerformed || !allowDnsLookup || host == null) return
            dnsPerformed = true
            if (domainStrategy == DomainStrategy.AS_IS) return
            runCatching {
                InetAddress.getAllByName(host).mapNotNull { addr ->
                    val b = addr.address
                    if (b.size == 4 || b.size == 16) b else null
                }
            }.onSuccess { resolvedIps = it }
                .onFailure { dnsError = it.message ?: if (LocaleHelper.isRussian()) "Ошибка DNS-резолва" else "DNS lookup failed" }
        }

        fun finish(
            action: RouteAction,
            rule: RoutingRule?,
            token: String?,
            reason: String
        ): MatchResult {
            val elapsedMicros = (System.nanoTime() - startNs) / 1_000L
            return MatchResult(
                input = rawInput.trim(),
                normalizedHost = host,
                inputIp = if (parsedIp != null) formatIpBytes(parsedIp) else null,
                resolvedIps = if (parsedIp != null) emptyList() else resolvedIps.map { formatIpBytes(it) },
                port = port,
                protocol = protocol,
                action = action,
                matchedRule = rule,
                matchedToken = token,
                matchedReason = reason,
                latencyMicros = elapsedMicros,
                trace = trace,
                dnsError = dnsError
            )
        }

        val ru = LocaleHelper.isRussian()
        // First pass: check rules in priority order
        for (compiled in compiledRules) {
            if (!compiled.matchesProtocol(protocol)) {
                trace.add(
                    TraceStep(
                        compiled.rule.name,
                        compiled.rule.action,
                        if (ru) "Пропущено: протокол ${compiled.rule.protocol.label}" else "Skipped: protocol ${compiled.rule.protocol.label}",
                        false
                    )
                )
                continue
            }
            if (!compiled.matchesPort(port)) {
                trace.add(
                    TraceStep(
                        compiled.rule.name,
                        compiled.rule.action,
                        if (ru) "Пропущено: порт ${compiled.rule.ports}" else "Skipped: port ${compiled.rule.ports}",
                        false
                    )
                )
                continue
            }

            if (host != null && compiled.hasDomainMatchers) {
                val match = compiled.matchDomain(host)
                if (match != null) {
                    trace.add(
                        TraceStep(
                            compiled.rule.name,
                            compiled.rule.action,
                            if (ru) "Совпало: $match" else "Matched: $match",
                            true
                        )
                    )
                    return finish(
                        compiled.rule.action,
                        compiled.rule,
                        match,
                        if (ru) "Совпадение по доменному правилу" else "Matched by domain rule"
                    )
                }
            }

            if (compiled.hasIpMatchers) {
                if (domainStrategy == DomainStrategy.IP_ON_DEMAND && !dnsPerformed) {
                    ensureDnsResolved()
                }
                for (ipBytes in resolvedIps) {
                    val match = compiled.matchIp(ipBytes)
                    if (match != null) {
                        val ipStr = formatIpBytes(ipBytes)
                        trace.add(
                            TraceStep(
                                compiled.rule.name,
                                compiled.rule.action,
                                if (ru) "Совпало IP $ipStr → $match" else "Matched IP $ipStr → $match",
                                true
                            )
                        )
                        return finish(
                            compiled.rule.action,
                            compiled.rule,
                            match,
                            if (ru) "Совпадение по IP/CIDR ($ipStr)" else "Matched by IP/CIDR ($ipStr)"
                        )
                    }
                }
            }

            trace.add(
                TraceStep(
                    compiled.rule.name,
                    compiled.rule.action,
                    if (ru) "Не совпало" else "No match",
                    false
                )
            )
        }

        // Second pass for IPIfNonMatch strategy: resolve domain and re-check IP rules
        if (domainStrategy == DomainStrategy.IP_IF_NON_MATCH && host != null && !dnsPerformed && allowDnsLookup) {
            ensureDnsResolved()
            if (resolvedIps.isNotEmpty()) {
                for (compiled in compiledRules) {
                    if (!compiled.hasIpMatchers || !compiled.matchesProtocol(protocol) || !compiled.matchesPort(port)) {
                        continue
                    }
                    for (ipBytes in resolvedIps) {
                        val match = compiled.matchIp(ipBytes)
                        if (match != null) {
                            val ipStr = formatIpBytes(ipBytes)
                            trace.add(
                                TraceStep(
                                    compiled.rule.name,
                                    compiled.rule.action,
                                    if (ru) "IPIfNonMatch → IP $ipStr совпал с $match" else "IPIfNonMatch → IP $ipStr matched $match",
                                    true
                                )
                            )
                            return finish(
                                compiled.rule.action,
                                compiled.rule,
                                match,
                                if (ru) "IPIfNonMatch: совпадение после DNS ($ipStr)" else "IPIfNonMatch: matched after DNS ($ipStr)"
                            )
                        }
                    }
                }
            }
        }

        return finish(
            action = defaultAction,
            rule = null,
            token = null,
            reason = if (ru) "Ни одно правило не совпало — применено действие по умолчанию" else "No rule matched — default action applied"
        )
    }

    companion object {
        val PRIVATE_CIDRS = listOf(
            "0.0.0.0/8",
            "10.0.0.0/8",
            "100.64.0.0/10",
            "127.0.0.0/8",
            "169.254.0.0/16",
            "172.16.0.0/12",
            "192.0.0.0/24",
            "192.168.0.0/16",
            "224.0.0.0/4",
            "240.0.0.0/4",
            "::1/128",
            "fc00::/7",
            "fe80::/10"
        )

        fun extractTargetHost(raw: String): String {
            val len = raw.length
            if (len > 0 && raw[0] > ' ' && raw[len - 1] > ' ' && raw[len - 1] != '.') {
                var needsSlowPath = false
                for (i in 0 until len) {
                    val c = raw[i]
                    if (c == ':' || c == '/' || c == '?' || c == '#' || c == '[') {
                        needsSlowPath = true
                        break
                    }
                }
                if (!needsSlowPath) return raw
            }
            var s = raw.trim()
            val schemeIdx = s.indexOf("://")
            if (schemeIdx != -1) {
                s = s.substring(schemeIdx + 3)
            }
            s = s.substringBefore('/').substringBefore('?').substringBefore('#')
            if (s.startsWith("[")) {
                return s.substringAfter("[").substringBefore("]")
            }
            val colonCount = s.count { it == ':' }
            if (colonCount == 1) {
                s = s.substringBefore(':')
            }
            return s.trimEnd('.')
        }

        fun parsePorts(spec: String): List<IntRange> {
            val cleaned = spec.trim()
            if (cleaned.isEmpty()) return emptyList()
            val ranges = ArrayList<IntRange>()
            for (part in cleaned.split(',', ';')) {
                val p = part.trim()
                if (p.isEmpty()) continue
                if ('-' in p) {
                    val start = p.substringBefore('-').trim().toIntOrNull()
                    val end = p.substringAfter('-').trim().toIntOrNull()
                    if (start != null && end != null && start in 1..65535 && end in start..65535) {
                        ranges.add(start..end)
                    }
                } else {
                    val single = p.toIntOrNull()
                    if (single != null && single in 1..65535) {
                        ranges.add(single..single)
                    }
                }
            }
            return ranges
        }
    }
}
