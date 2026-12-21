package com.example.engine

/**
 * Memory-compact binary prefix trie (radix tree) for O(32) IPv4 and O(128) IPv6 CIDR matching.
 * Uses flat primitive IntArray storage (12 bytes per node, zero per-node objects or String labels).
 */
class IpRadixTree {
    private var left = IntArray(64) { -1 }
    private var right = IntArray(64) { -1 }
    private var matchedId = IntArray(64) { -1 }
    private val labels = ArrayList<String>()
    private val labelToId = HashMap<String, Int>()
    private var size = 1 // node 0 is root

    val nodeCount: Int get() = size

    fun insert(ipBytes: ByteArray, prefixLength: Int, label: String) {
        val id = labelToId.getOrPut(label) {
            labels.add(label)
            labels.lastIndex
        }
        insertId(ipBytes, prefixLength, id)
    }

    fun insertId(ipBytes: ByteArray, prefixLength: Int, id: Int) {
        val maxBits = ipBytes.size * 8
        val bits = prefixLength.coerceIn(0, maxBits)
        var current = 0

        for (i in 0 until bits) {
            val byteIndex = i ushr 3
            val bitIndex = 7 - (i and 7)
            val bit = (ipBytes[byteIndex].toInt() ushr bitIndex) and 1

            val next = if (bit == 0) left[current] else right[current]
            if (next == -1) {
                val created = allocateNode()
                if (bit == 0) left[current] = created else right[current] = created
                current = created
            } else {
                current = next
            }
        }

        if (matchedId[current] == -1) {
            matchedId[current] = id
        }
    }

    /**
     * Returns the longest-prefix matching integer ID, or -1 if no match.
     */
    fun matchId(ipBytes: ByteArray): Int {
        val totalBits = ipBytes.size * 8
        var current = 0
        var best = matchedId[0]

        for (i in 0 until totalBits) {
            val byteIndex = i ushr 3
            val bitIndex = 7 - (i and 7)
            val bit = (ipBytes[byteIndex].toInt() ushr bitIndex) and 1
            val next = if (bit == 0) left[current] else right[current]
            if (next == -1) break
            current = next
            val id = matchedId[current]
            if (id != -1) {
                best = id
            }
        }
        return best
    }

    fun match(ipBytes: ByteArray): String? {
        val id = matchId(ipBytes)
        return if (id in labels.indices) labels[id] else null
    }

    fun labelForId(id: Int): String? = if (id in labels.indices) labels[id] else null

    private fun allocateNode(): Int {
        if (size >= left.size) {
            val newCap = left.size * 2
            left = left.copyOf(newCap).also { it.fill(-1, size, newCap) }
            right = right.copyOf(newCap).also { it.fill(-1, size, newCap) }
            matchedId = matchedId.copyOf(newCap).also { it.fill(-1, size, newCap) }
        }
        return size++
    }
}

object IpParser {
    fun parseIpBytes(input: String): ByteArray? {
        val trimmed = input.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isEmpty()) return null
        return if (':' in trimmed) parseIpv6(trimmed) else parseIpv4(trimmed)
    }

    fun parseCidr(input: String): GeoDatCidr? {
        val trimmed = input.trim()
        val slash = trimmed.indexOf('/')
        return if (slash == -1) {
            val ip = parseIpBytes(trimmed) ?: return null
            GeoDatCidr(ip, ip.size * 8)
        } else {
            val ipPart = trimmed.substring(0, slash)
            val prefixPart = trimmed.substring(slash + 1)
            val ip = parseIpBytes(ipPart) ?: return null
            val prefix = prefixPart.toIntOrNull() ?: return null
            if (prefix < 0 || prefix > ip.size * 8) return null
            GeoDatCidr(ip, prefix)
        }
    }

    fun matchesCidr(ipBytes: ByteArray, cidr: GeoDatCidr): Boolean {
        if (ipBytes.size != cidr.ip.size) return false
        val fullBytes = cidr.prefixLength ushr 3
        val remBits = cidr.prefixLength and 7
        for (i in 0 until fullBytes) {
            if (ipBytes[i] != cidr.ip[i]) return false
        }
        if (remBits > 0) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            if ((ipBytes[fullBytes].toInt() and mask) != (cidr.ip[fullBytes].toInt() and mask)) {
                return false
            }
        }
        return true
    }

    private fun parseIpv4(text: String): ByteArray? {
        val len = text.length
        if (len < 7 || len > 15) return null
        val out = ByteArray(4)
        var octetIdx = 0
        var value = 0
        var digits = 0
        for (i in 0 until len) {
            val c = text[i]
            if (c in '0'..'9') {
                value = value * 10 + (c - '0')
                digits++
                if (digits > 3 || value > 255) return null
            } else if (c == '.') {
                if (digits == 0 || octetIdx >= 3) return null
                out[octetIdx++] = value.toByte()
                value = 0
                digits = 0
            } else {
                return null
            }
        }
        if (digits == 0 || octetIdx != 3) return null
        out[3] = value.toByte()
        return out
    }

    private fun parseIpv6(text: String): ByteArray? {
        val doubleColon = text.indexOf("::")
        if (doubleColon != -1 && text.indexOf("::", doubleColon + 2) != -1) return null

        val parts = if (doubleColon != -1) {
            val leftRaw = text.substring(0, doubleColon)
            val rightRaw = text.substring(doubleColon + 2)
            val left = if (leftRaw.isEmpty()) emptyList() else leftRaw.split(':')
            val right = if (rightRaw.isEmpty()) emptyList() else rightRaw.split(':')
            val missing = 8 - (left.size + right.size)
            if (missing < 0) return null
            left + List(missing) { "0" } + right
        } else {
            text.split(':')
        }

        if (parts.size != 8) return null
        val out = ByteArray(16)
        for (i in 0 until 8) {
            val group = parts[i].toIntOrNull(16) ?: return null
            if (group !in 0..0xFFFF) return null
            out[i * 2] = ((group ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (group and 0xFF).toByte()
        }
        return out
    }
}
