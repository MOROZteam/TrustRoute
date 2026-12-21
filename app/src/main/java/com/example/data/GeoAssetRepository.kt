package com.example.data

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import com.example.LocaleHelper
import com.example.R
import com.example.engine.GeoCategorySummary
import com.example.engine.GeoIpDatabase
import com.example.engine.GeoSiteDatabase
import com.example.engine.V2RayDatParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class GeoSourcePreset(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val descRes: Int,
    val geoIpUrl: String,
    val geoSiteUrl: String
)

enum class GeoAssetType(val key: String, val fileName: String) {
    GEOIP("geoip", "geoip.dat"),
    GEOSITE("geosite", "geosite.dat")
}

sealed interface DownloadState {
    data object Idle : DownloadState
    data class Downloading(
        val type: GeoAssetType,
        val bytesRead: Long,
        val totalBytes: Long,
        val phase: String
    ) : DownloadState
    data class Error(val type: GeoAssetType, val message: String) : DownloadState
}

class GeoAssetRepository(
    private val context: Context,
    private val metaDao: GeoAssetMetaDao
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val geoDir: File
        get() = File(context.filesDir, "geo_assets").apply { mkdirs() }

    private fun assetFile(type: GeoAssetType): File = File(geoDir, type.fileName)

    suspend fun loadGeoIpFromDisk(): GeoIpDatabase? = withContext(Dispatchers.IO) {
        val file = assetFile(GeoAssetType.GEOIP)
        if (!file.exists() || file.length() == 0L) return@withContext null
        runCatching { V2RayDatParser.parseGeoIpFile(file) }.getOrNull()
    }

    suspend fun loadGeoSiteFromDisk(): GeoSiteDatabase? = withContext(Dispatchers.IO) {
        val file = assetFile(GeoAssetType.GEOSITE)
        if (!file.exists() || file.length() == 0L) return@withContext null
        runCatching { V2RayDatParser.parseGeoSiteFile(file) }.getOrNull()
    }

    suspend fun downloadAsset(
        type: GeoAssetType,
        url: String,
        sourceLabel: String,
        onProgress: (bytesRead: Long, totalBytes: Long, phase: String) -> Unit
    ): Result<Pair<GeoAssetMetaEntity, Any>> = withContext(Dispatchers.IO) {
        runCatching {
            val ru = LocaleHelper.isRussian()
            val trimmed = url.trim()
            require(trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
                if (ru) "URL должен начинаться с https:// или http://" else "URL must start with https:// or http://"
            }

            val tmpFile = File(geoDir, "${type.fileName}.tmp")
            val digest = MessageDigest.getInstance("SHA-256")
            var totalWritten = 0L

            val lCtx = LocaleHelper.wrapContext(context)
            onProgress(0L, -1L, lCtx.getString(R.string.dl_phase_connecting))
            val request = Request.Builder()
                .url(trimmed)
                .header("User-Agent", "TrustRoute/1.0")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    error("HTTP ${response.code}: ${response.message}")
                }
                val body = response.body ?: error(if (ru) "Пустой ответ от сервера" else "Empty response from server")
                val contentLength = body.contentLength()
                body.byteStream().use { input ->
                    tmpFile.outputStream().buffered(32 * 1024).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        var lastReport = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            totalWritten += read
                            val now = System.currentTimeMillis()
                            if (now - lastReport > 120) {
                                onProgress(totalWritten, contentLength, lCtx.getString(R.string.dl_phase_downloading))
                                lastReport = now
                            }
                        }
                    }
                }
            }

            onProgress(totalWritten, totalWritten, lCtx.getString(R.string.dl_phase_parsing))
            val parsed: Any
            val categoryCount: Int
            val totalEntries: Int
            val parseTimeMs: Long

            if (type == GeoAssetType.GEOIP) {
                val db = V2RayDatParser.parseGeoIpFile(tmpFile)
                require(db.groups.isNotEmpty()) {
                    if (ru) "Файл не содержит записей GeoIP" else "File contains no GeoIP entries"
                }
                parsed = db
                categoryCount = db.groups.size
                totalEntries = db.totalCidrs
                parseTimeMs = db.parseTimeMs
            } else {
                val db = V2RayDatParser.parseGeoSiteFile(tmpFile)
                require(db.groups.isNotEmpty()) {
                    if (ru) "Файл не содержит записей GeoSite" else "File contains no GeoSite entries"
                }
                parsed = db
                categoryCount = db.groups.size
                totalEntries = db.totalDomains
                parseTimeMs = db.parseTimeMs
            }

            val dest = assetFile(type)
            if (dest.exists()) dest.delete()
            check(tmpFile.renameTo(dest)) {
                if (ru) "Не удалось сохранить файл базы" else "Failed to save database file"
            }

            val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
            val meta = GeoAssetMetaEntity(
                assetType = type.key,
                sourceLabel = sourceLabel,
                sourceUrl = trimmed,
                fileSizeBytes = totalWritten,
                sha256 = shaHex,
                categoryCount = categoryCount,
                totalEntries = totalEntries,
                parseTimeMs = parseTimeMs,
                updatedAtMs = System.currentTimeMillis()
            )
            metaDao.upsert(meta)
            meta to parsed
        }
    }

    suspend fun importLocalAsset(
        type: GeoAssetType,
        uri: Uri,
        displayName: String
    ): Result<Pair<GeoAssetMetaEntity, Any>> = withContext(Dispatchers.IO) {
        runCatching {
            val ru = LocaleHelper.isRussian()
            val lCtx = LocaleHelper.wrapContext(context)
            val tmpFile = File(geoDir, "${type.fileName}.import")
            val digest = MessageDigest.getInstance("SHA-256")
            var totalWritten = 0L

            val inputStream = context.contentResolver.openInputStream(uri)
                ?: error(if (ru) "Не удалось открыть выбранный файл" else "Failed to open selected file")

            inputStream.use { input ->
                tmpFile.outputStream().buffered(32 * 1024).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        totalWritten += read
                    }
                }
            }

            require(totalWritten > 0L) {
                if (ru) "Выбран пустой файл" else "Selected file is empty"
            }

            val parsed: Any
            val categoryCount: Int
            val totalEntries: Int
            val parseTimeMs: Long

            if (type == GeoAssetType.GEOIP) {
                val db = V2RayDatParser.parseGeoIpFile(tmpFile)
                require(db.groups.isNotEmpty()) {
                    if (ru) "Некорректный формат geoip.dat" else "Invalid geoip.dat format"
                }
                parsed = db
                categoryCount = db.groups.size
                totalEntries = db.totalCidrs
                parseTimeMs = db.parseTimeMs
            } else {
                val db = V2RayDatParser.parseGeoSiteFile(tmpFile)
                require(db.groups.isNotEmpty()) {
                    if (ru) "Некорректный формат geosite.dat" else "Invalid geosite.dat format"
                }
                parsed = db
                categoryCount = db.groups.size
                totalEntries = db.totalDomains
                parseTimeMs = db.parseTimeMs
            }

            val dest = assetFile(type)
            if (dest.exists()) dest.delete()
            check(tmpFile.renameTo(dest)) {
                if (ru) "Не удалось сохранить импортированный файл" else "Failed to save imported file"
            }

            val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
            val meta = GeoAssetMetaEntity(
                assetType = type.key,
                sourceLabel = lCtx.getString(R.string.assets_local_prefix, displayName),
                sourceUrl = "local://$displayName",
                fileSizeBytes = totalWritten,
                sha256 = shaHex,
                categoryCount = categoryCount,
                totalEntries = totalEntries,
                parseTimeMs = parseTimeMs,
                updatedAtMs = System.currentTimeMillis()
            )
            metaDao.upsert(meta)
            meta to parsed
        }
    }

    suspend fun deleteAsset(type: GeoAssetType) = withContext(Dispatchers.IO) {
        assetFile(type).delete()
        metaDao.delete(type.key)
    }

    companion object {
        val SOURCE_PRESETS = listOf(
            GeoSourcePreset(
                id = "runetfreedom",
                titleRes = R.string.source_runetfreedom_title,
                descRes = R.string.source_runetfreedom_desc,
                geoIpUrl = "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geoip.dat",
                geoSiteUrl = "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geosite.dat"
            ),
            GeoSourcePreset(
                id = "loyalsoldier",
                titleRes = R.string.source_loyalsoldier_title,
                descRes = R.string.source_loyalsoldier_desc,
                geoIpUrl = "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geoip.dat",
                geoSiteUrl = "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat"
            ),
            GeoSourcePreset(
                id = "v2fly",
                titleRes = R.string.source_v2fly_title,
                descRes = R.string.source_v2fly_desc,
                geoIpUrl = "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat",
                geoSiteUrl = "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat"
            )
        )

        fun summarizeGeoIp(db: GeoIpDatabase?): List<GeoCategorySummary> {
            if (db == null) return emptyList()
            return db.groups.values
                .sortedByDescending { it.cidrs.size }
                .map { group ->
                    GeoCategorySummary(
                        tag = group.countryCode.lowercase(),
                        count = group.cidrs.size,
                        samples = group.cidrs.take(6).map { it.toCidrString() },
                        isGeoIp = true
                    )
                }
        }

        fun summarizeGeoSite(db: GeoSiteDatabase?): List<GeoCategorySummary> {
            if (db == null) return emptyList()
            return db.groups.values
                .sortedByDescending { it.domains.size }
                .map { group ->
                    GeoCategorySummary(
                        tag = group.category.lowercase(),
                        count = group.domains.size,
                        samples = group.domains.take(6).map { it.toPatternString() },
                        isGeoIp = false
                    )
                }
        }
    }
}
