package com.example.engine

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Pure Kotlin wire-format Protobuf decoder compatible with V2Ray / Xray binary databases:
 *
 * GeoIPList {
 *   repeated GeoIP entry = 1;
 * }
 * GeoIP {
 *   string country_code = 1;
 *   repeated CIDR cidr = 2;
 *   bool inverse_match = 3;
 * }
 * CIDR {
 *   bytes ip = 1;
 *   uint32 prefix = 2;
 * }
 *
 * GeoSiteList {
 *   repeated GeoSite entry = 1;
 * }
 * GeoSite {
 *   string country_code = 1;
 *   repeated Domain domain = 2;
 * }
 * Domain {
 *   Type type = 1; // 0=Plain, 1=Regex, 2=RootDomain, 3=Full
 *   string value = 2;
 *   repeated Attribute attribute = 3;
 * }
 * Attribute {
 *   string key = 1;
 * }
 */
object V2RayDatParser {

    private const val WIRE_VARINT = 0
    private const val WIRE_64BIT = 1
    private const val WIRE_LENGTH_DELIMITED = 2
    private const val WIRE_32BIT = 5
    private const val MAX_MESSAGE_BYTES = 128 * 1024 * 1024

    fun parseGeoIpFile(file: File): GeoIpDatabase {
        val startMs = System.currentTimeMillis()
        file.inputStream().buffered(64 * 1024).use { stream ->
            return parseGeoIpStream(stream, startMs)
        }
    }

    fun parseGeoIpBytes(bytes: ByteArray): GeoIpDatabase {
        val startMs = System.currentTimeMillis()
        return parseGeoIpStream(ByteArrayInputStream(bytes), startMs)
    }

    fun parseGeoSiteFile(file: File): GeoSiteDatabase {
        val startMs = System.currentTimeMillis()
        file.inputStream().buffered(64 * 1024).use { stream ->
            return parseGeoSiteStream(stream, startMs)
        }
    }

    fun parseGeoSiteBytes(bytes: ByteArray): GeoSiteDatabase {
        val startMs = System.currentTimeMillis()
        return parseGeoSiteStream(ByteArrayInputStream(bytes), startMs)
    }

    private fun parseGeoIpStream(stream: InputStream, startMs: Long): GeoIpDatabase {
        val reader = ProtoReader(stream)
        val groups = LinkedHashMap<String, GeoIpGroup>()
        var totalCidrs = 0

        while (true) {
            val tag = reader.readTagOrEof() ?: break
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x7
            if (fieldNumber == 1 && wireType == WIRE_LENGTH_DELIMITED) {
                val entryBytes = reader.readLengthDelimitedBytes()
                val group = decodeGeoIpEntry(entryBytes)
                if (group.countryCode.isNotEmpty()) {
                    val key = group.countryCode.lowercase()
                    val existing = groups[key]
                    if (existing != null) {
                        val merged = existing.cidrs + group.cidrs
                        groups[key] = existing.copy(cidrs = merged)
                    } else {
                        groups[key] = group
                    }
                    totalCidrs += group.cidrs.size
                }
            } else {
                reader.skipField(wireType)
            }
        }

        val elapsed = System.currentTimeMillis() - startMs
        return GeoIpDatabase(groups = groups, totalCidrs = totalCidrs, parseTimeMs = elapsed)
    }

    private fun decodeGeoIpEntry(bytes: ByteArray): GeoIpGroup {
        val reader = SliceProtoReader(bytes)
        var countryCode = ""
        val cidrs = ArrayList<GeoDatCidr>()
        var inverseMatch = false

        while (!reader.isAtEnd()) {
            val tag = reader.readVarint32()
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x7
            when (fieldNumber) {
                1 -> if (wireType == WIRE_LENGTH_DELIMITED) {
                    countryCode = reader.readString()
                } else {
                    reader.skipField(wireType)
                }
                2 -> if (wireType == WIRE_LENGTH_DELIMITED) {
                    val len = reader.readVarint32()
                    val end = reader.position + len
                    decodeCidr(reader, end)?.let { cidrs.add(it) }
                    reader.position = end
                } else {
                    reader.skipField(wireType)
                }
                3 -> if (wireType == WIRE_VARINT) {
                    inverseMatch = reader.readVarint64() != 0L
                } else {
                    reader.skipField(wireType)
                }
                else -> reader.skipField(wireType)
            }
        }

        return GeoIpGroup(
            countryCode = countryCode.uppercase(),
            cidrs = cidrs,
            inverseMatch = inverseMatch
        )
    }

    private fun decodeCidr(reader: SliceProtoReader, end: Int): GeoDatCidr? {
        var ip: ByteArray? = null
        var prefix = -1

        while (reader.position < end) {
            val tag = reader.readVarint32()
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x7
            when (fieldNumber) {
                1 -> if (wireType == WIRE_LENGTH_DELIMITED) {
                    ip = reader.readBytes()
                } else {
                    reader.skipField(wireType)
                }
                2 -> if (wireType == WIRE_VARINT) {
                    prefix = reader.readVarint32()
                } else {
                    reader.skipField(wireType)
                }
                else -> reader.skipField(wireType)
            }
        }

        val resolvedIp = ip ?: return null
        if (resolvedIp.size != 4 && resolvedIp.size != 16) return null
        val maxPrefix = resolvedIp.size * 8
        val clampedPrefix = if (prefix < 0) maxPrefix else prefix.coerceIn(0, maxPrefix)
        return GeoDatCidr(resolvedIp, clampedPrefix)
    }

    private fun parseGeoSiteStream(stream: InputStream, startMs: Long): GeoSiteDatabase {
        val reader = ProtoReader(stream)
        val groups = LinkedHashMap<String, GeoSiteGroup>()
        var totalDomains = 0

        while (true) {
            val tag = reader.readTagOrEof() ?: break
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x7
            if (fieldNumber == 1 && wireType == WIRE_LENGTH_DELIMITED) {
                val entryBytes = reader.readLengthDelimitedBytes()
                val group = decodeGeoSiteEntry(entryBytes)
                if (group.category.isNotEmpty()) {
                    val key = group.category.lowercase()
                    val existing = groups[key]
                    if (existing != null) {
                        groups[key] = existing.copy(domains = existing.domains + group.domains)
                    } else {
                        groups[key] = group
                    }
                    totalDomains += group.domains.size
                }
            } else {
                reader.skipField(wireType)
            }
        }

        val elapsed = System.currentTimeMillis() - startMs
        return GeoSiteDatabase(groups = groups, totalDomains = totalDomains, parseTimeMs = elapsed)
    }

    private fun decodeGeoSiteEntry(bytes: ByteArray): GeoSiteGroup {
        val reader = SliceProtoReader(bytes)
        var category = ""
        val domains = ArrayList<GeoDatDomainEntry>()

        while (!reader.isAtEnd()) {
            val tag = reader.readVarint32()
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x7
            when (fieldNumber) {
                1 -> if (wireType == WIRE_LENGTH_DELIMITED) {
                    category = reader.readString()
                } else {
                    reader.skipField(wireType)
                }
                2 -> if (wireType == WIRE_LENGTH_DELIMITED) {
                    val len = reader.readVarint32()
                    val end = reader.position + len
                    decodeDomain(reader, end)?.let { domains.add(it) }
                    reader.position = end
                } else {
                    reader.skipField(wireType)
                }
                else -> reader.skipField(wireType)
            }
        }

        return GeoSiteGroup(category = category.uppercase(), domains = domains)
    }

    private fun decodeDomain(reader: SliceProtoReader, end: Int): GeoDatDomainEntry? {
        var type = GeoDatDomainType.ROOT_DOMAIN
        var value = ""
        var attrs: MutableSet<String>? = null

        while (reader.position < end) {
            val tag = reader.readVarint32()
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x7
            when (fieldNumber) {
                1 -> if (wireType == WIRE_VARINT) {
                    type = GeoDatDomainType.fromWire(reader.readVarint32())
                } else {
                    reader.skipField(wireType)
                }
                2 -> if (wireType == WIRE_LENGTH_DELIMITED) {
                    value = reader.readString()
                } else {
                    reader.skipField(wireType)
                }
                3 -> if (wireType == WIRE_LENGTH_DELIMITED) {
                    val attrLen = reader.readVarint32()
                    val attrEnd = reader.position + attrLen
                    val key = decodeAttributeKey(reader, attrEnd)
                    if (key.isNotEmpty()) {
                        if (attrs == null) attrs = HashSet(2)
                        attrs.add(key.lowercase())
                    }
                    reader.position = attrEnd
                } else {
                    reader.skipField(wireType)
                }
                else -> reader.skipField(wireType)
            }
        }

        if (value.isEmpty()) return null
        val normalizedValue = if (type == GeoDatDomainType.REGEX) value else value.lowercase()
        return GeoDatDomainEntry(type, normalizedValue, attrs ?: emptySet())
    }

    private fun decodeAttributeKey(reader: SliceProtoReader, end: Int): String {
        var key = ""
        while (reader.position < end) {
            val tag = reader.readVarint32()
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x7
            if (fieldNumber == 1 && wireType == WIRE_LENGTH_DELIMITED) {
                key = reader.readString()
            } else {
                reader.skipField(wireType)
            }
        }
        return key
    }

    private class ProtoReader(private val input: InputStream) {
        fun readTagOrEof(): Int? {
            val first = input.read()
            if (first == -1) return null
            if ((first and 0x80) == 0) return first
            var result = first and 0x7F
            var shift = 7
            while (shift < 32) {
                val b = input.read()
                if (b == -1) throw EOFException("Unexpected end of Protobuf file")
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            while (true) {
                val b = input.read()
                if (b == -1) throw EOFException("Unexpected end of Protobuf file")
                if ((b and 0x80) == 0) return result
            }
        }

        fun readVarint32(): Int {
            var result = 0
            var shift = 0
            while (shift < 32) {
                val b = input.read()
                if (b == -1) throw EOFException("Unexpected end of Protobuf file")
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            while (true) {
                val b = input.read()
                if (b == -1) throw EOFException("Unexpected end of Protobuf file")
                if ((b and 0x80) == 0) return result
            }
        }

        fun readLengthDelimitedBytes(): ByteArray {
            val len = readVarint32()
            if (len < 0 || len > MAX_MESSAGE_BYTES) {
                throw IOException("Invalid Protobuf message size: $len")
            }
            val buf = ByteArray(len)
            var offset = 0
            while (offset < len) {
                val read = input.read(buf, offset, len - offset)
                if (read == -1) throw EOFException("File truncated while reading Protobuf entry")
                offset += read
            }
            return buf
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> {
                    while (true) {
                        val b = input.read()
                        if (b == -1) throw EOFException("Unexpected end of file")
                        if ((b and 0x80) == 0) break
                    }
                }
                WIRE_64BIT -> skipExactly(8)
                WIRE_LENGTH_DELIMITED -> skipExactly(readVarint32().toLong())
                WIRE_32BIT -> skipExactly(4)
                else -> throw IOException("Unsupported Protobuf wireType: $wireType")
            }
        }

        private fun skipExactly(count: Long) {
            var remaining = count
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped > 0) {
                    remaining -= skipped
                } else if (input.read() == -1) {
                    throw EOFException("Unexpected end of file while skipping field")
                } else {
                    remaining -= 1
                }
            }
        }
    }

    private class SliceProtoReader(private val data: ByteArray) {
        var position: Int = 0
        private val limit: Int = data.size

        fun isAtEnd(): Boolean = position >= limit

        fun readVarint32(): Int {
            var result = 0
            var shift = 0
            while (shift < 32) {
                if (position >= limit) throw EOFException("Unexpected end of entry")
                val b = data[position++].toInt() and 0xFF
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            while (true) {
                if (position >= limit) throw EOFException("Unexpected end of entry")
                val b = data[position++].toInt() and 0xFF
                if ((b and 0x80) == 0) return result
            }
        }

        fun readVarint64(): Long {
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (position >= limit) throw EOFException("Unexpected end of entry")
                val b = data[position++].toLong() and 0xFFL
                result = result or ((b and 0x7FL) shl shift)
                if ((b and 0x80L) == 0L) return result
                shift += 7
            }
            throw IOException("Invalid varint64")
        }

        fun readBytes(): ByteArray {
            val len = readVarint32()
            if (len < 0 || position + len > limit) {
                throw IOException("Protobuf buffer out of bounds: $len")
            }
            val copy = data.copyOfRange(position, position + len)
            position += len
            return copy
        }

        fun readString(): String {
            val len = readVarint32()
            if (len < 0 || position + len > limit) {
                throw IOException("Protobuf string out of bounds: $len")
            }
            val str = String(data, position, len, StandardCharsets.UTF_8)
            position += len
            return str
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> {
                    while (position < limit) {
                        val b = data[position++].toInt() and 0xFF
                        if ((b and 0x80) == 0) break
                    }
                }
                WIRE_64BIT -> position = (position + 8).coerceAtMost(limit)
                WIRE_LENGTH_DELIMITED -> {
                    val len = readVarint32()
                    position = (position + len).coerceAtMost(limit)
                }
                WIRE_32BIT -> position = (position + 4).coerceAtMost(limit)
                else -> throw IOException("Unsupported wireType: $wireType")
            }
        }
    }
}
