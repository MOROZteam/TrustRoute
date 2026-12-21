package com.example.engine

/**
 * Memory-compact multi-strategy domain matcher mirroring Xray/V2Ray geosite evaluation semantics:
 * - full:       O(1) HashSet exact match (zero per-entry label String allocation)
 * - domain:     O(labels) dot-walk suffix HashSet (avoids HashMap-per-TrieNode heap bloat on 100k+ entries)
 * - keyword:    Substring scan
 * - regexp:     Pre-compiled Kotlin Regex
 *
 * When a rule belongs to a source tag (e.g., "geosite:category-ads-all"), pass the single shared
 * [sourceTag] instead of creating a unique formatted String per domain entry.
 */
class DomainMatcher(private val sourceTag: String? = null) {
    private var domainSuffixes: HashSet<String>? = null
    private var exactMatches: HashSet<String>? = null
    private var keywords: ArrayList<String>? = null
    private var regexes: ArrayList<Pair<String, Regex>>? = null

    val trieNodeCount: Int get() = domainSuffixes?.size ?: 0
    val fullCount: Int get() = exactMatches?.size ?: 0
    val keywordCount: Int get() = keywords?.size ?: 0
    val regexCount: Int get() = regexes?.size ?: 0

    val isEmpty: Boolean
        get() = domainSuffixes.isNullOrEmpty() &&
            exactMatches.isNullOrEmpty() &&
            keywords.isNullOrEmpty() &&
            regexes.isNullOrEmpty()

    fun addDomainSuffix(domain: String, @Suppress("UNUSED_PARAMETER") label: String = "") {
        val clean = normalizeDomain(domain)
        if (clean.isEmpty()) return
        val set = domainSuffixes ?: HashSet<String>().also { domainSuffixes = it }
        set.add(clean)
    }

    fun addFull(domain: String, @Suppress("UNUSED_PARAMETER") label: String = "") {
        val clean = normalizeDomain(domain)
        if (clean.isEmpty()) return
        val set = exactMatches ?: HashSet<String>().also { exactMatches = it }
        set.add(clean)
    }

    fun addKeyword(keyword: String, @Suppress("UNUSED_PARAMETER") label: String = "") {
        val clean = keyword.trim().let { if (it.any { ch -> ch.isUpperCase() }) it.lowercase() else it }
        if (clean.isEmpty()) return
        val list = keywords ?: ArrayList<String>().also { keywords = it }
        list.add(clean)
    }

    fun addRegex(pattern: String, @Suppress("UNUSED_PARAMETER") label: String = "") {
        val clean = pattern.trim()
        if (clean.isEmpty()) return
        runCatching { Regex(clean, RegexOption.IGNORE_CASE) }.getOrNull()?.let { regex ->
            val list = regexes ?: ArrayList<Pair<String, Regex>>().also { regexes = it }
            list.add(clean to regex)
        }
    }

    fun match(host: String): String? {
        val clean = normalizeDomain(host)
        if (clean.isEmpty()) return null

        // 1. Exact full match O(1)
        exactMatches?.let { set ->
            if (set.contains(clean)) {
                return formatMatch("full:$clean", clean)
            }
        }

        // 2. Suffix match by walking dot boundaries left-to-right (O(labels), no TrieNode bloat)
        domainSuffixes?.let { set ->
            var dotIdx = -1
            while (true) {
                val candidate = if (dotIdx == -1) clean else clean.substring(dotIdx + 1)
                if (set.contains(candidate)) {
                    return formatMatch("domain:$candidate", candidate)
                }
                dotIdx = clean.indexOf('.', dotIdx + 1)
                if (dotIdx == -1) break
            }
        }

        // 3. Keyword substring
        keywords?.let { list ->
            for (i in list.indices) {
                val kw = list[i]
                if (clean.contains(kw)) {
                    return formatMatch("keyword:$kw", kw)
                }
            }
        }

        // 4. Compiled regex
        regexes?.let { list ->
            for (i in list.indices) {
                val (raw, re) = list[i]
                if (re.containsMatchIn(clean)) {
                    return formatMatch("regexp:$raw", raw)
                }
            }
        }

        return null
    }

    private fun formatMatch(defaultLabel: String, matchedValue: String): String {
        return if (sourceTag != null) "$sourceTag ($matchedValue)" else defaultLabel
    }

    private fun normalizeDomain(input: String): String {
        var start = 0
        var end = input.length
        while (start < end && (input[start] == ' ' || input[start] == '.')) start++
        while (end > start && (input[end - 1] == ' ' || input[end - 1] == '.')) end--
        if (start >= end) return ""
        val sliced = if (start == 0 && end == input.length) input else input.substring(start, end)
        for (i in sliced.indices) {
            if (sliced[i] in 'A'..'Z') return sliced.lowercase()
        }
        return sliced
    }
}
