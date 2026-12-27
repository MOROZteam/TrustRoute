package com.example.update

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.example.LocaleHelper
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ApkAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long
)

enum class UpdateChannel {
    STABLE,
    DEV
}

data class GitHubReleaseInfo(
    val tagName: String,
    val versionName: String,
    val releaseName: String,
    val notes: String,
    val htmlUrl: String,
    val publishedAt: String?,
    val apkAsset: ApkAsset?,
    val isPrerelease: Boolean = false
)

sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val currentVersion: String, val latestTag: String?) : AppUpdateState
    data class NoReleasesYet(val currentVersion: String) : AppUpdateState
    data class UpdateAvailable(
        val currentVersion: String,
        val release: GitHubReleaseInfo
    ) : AppUpdateState
    data class Downloading(
        val release: GitHubReleaseInfo,
        val bytesRead: Long,
        val totalBytes: Long
    ) : AppUpdateState
    data class ReadyToInstall(
        val release: GitHubReleaseInfo,
        val apkFile: File
    ) : AppUpdateState
    data class Error(
        val message: String,
        val release: GitHubReleaseInfo? = null
    ) : AppUpdateState
}

object AppUpdateManager {
    const val GITHUB_OWNER = "MOROZteam"
    const val GITHUB_REPO = "TrustRoute"
    const val RELEASES_PAGE_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val ALL_RELEASES_API_URL =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases?per_page=20"

    private const val UPDATES_DIR = "updates"
    private const val UPDATE_APK_FILE = "TrustRoute-update.apk"
    private const val UPDATE_TMP_FILE = "TrustRoute-update.apk.tmp"

    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun readAppVersion(context: Context): String {
        return runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "1.0"
    }

    suspend fun checkForUpdate(
        context: Context,
        currentVersion: String = readAppVersion(context),
        channel: UpdateChannel = UpdateChannel.STABLE
    ): AppUpdateState = withContext(Dispatchers.IO) {
        val lCtx = LocaleHelper.wrapContext(context)
        try {
            val apiUrl = if (channel == UpdateChannel.DEV) ALL_RELEASES_API_URL else LATEST_RELEASE_API_URL
            val request = Request.Builder()
                .url(apiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "TrustRoute/$currentVersion")
                .build()

            client.newCall(request).execute().use { response ->
                when (response.code) {
                    404 -> return@withContext AppUpdateState.NoReleasesYet(currentVersion)
                    403 -> {
                        val remaining = response.header("X-RateLimit-Remaining")
                        val msg = if (remaining == "0") {
                            lCtx.getString(R.string.update_err_rate_limit)
                        } else {
                            lCtx.getString(R.string.update_err_http, response.code)
                        }
                        return@withContext AppUpdateState.Error(msg)
                    }
                    else -> if (!response.isSuccessful) {
                        return@withContext AppUpdateState.Error(
                            lCtx.getString(R.string.update_err_http, response.code)
                        )
                    }
                }

                val bodyString = response.body?.string().orEmpty()
                if (bodyString.isBlank()) {
                    return@withContext AppUpdateState.Error(lCtx.getString(R.string.update_err_empty))
                }

                val release = if (channel == UpdateChannel.DEV) {
                    selectLatestReleaseForChannel(parseReleasesArrayJson(bodyString), channel)
                } else {
                    parseLatestReleaseJson(bodyString)
                } ?: return@withContext AppUpdateState.NoReleasesYet(currentVersion)

                if (isNewerVersion(release.versionName, currentVersion)) {
                    AppUpdateState.UpdateAvailable(currentVersion = currentVersion, release = release)
                } else {
                    AppUpdateState.UpToDate(currentVersion = currentVersion, latestTag = release.tagName)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                ?: lCtx.getString(R.string.update_err_network)
            AppUpdateState.Error(msg)
        }
    }

    suspend fun fetchReleasesChangelog(
        context: Context,
        includePrereleases: Boolean = false
    ): Result<List<GitHubReleaseInfo>> = withContext(Dispatchers.IO) {
        val lCtx = LocaleHelper.wrapContext(context)
        val currentVersion = readAppVersion(context)
        try {
            val request = Request.Builder()
                .url(ALL_RELEASES_API_URL)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "TrustRoute/$currentVersion")
                .build()

            client.newCall(request).execute().use { response ->
                when (response.code) {
                    404 -> return@withContext Result.success(emptyList())
                    403 -> {
                        val remaining = response.header("X-RateLimit-Remaining")
                        val msg = if (remaining == "0") {
                            lCtx.getString(R.string.update_err_rate_limit)
                        } else {
                            lCtx.getString(R.string.update_err_http, response.code)
                        }
                        return@withContext Result.failure(IllegalStateException(msg))
                    }
                    else -> if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            IllegalStateException(lCtx.getString(R.string.update_err_http, response.code))
                        )
                    }
                }

                val bodyString = response.body?.string().orEmpty()
                if (bodyString.isBlank()) {
                    return@withContext Result.failure(
                        IllegalStateException(lCtx.getString(R.string.update_err_empty))
                    )
                }

                val releases = parseReleasesArrayJson(bodyString)
                    .filter { includePrereleases || !it.isPrerelease }
                Result.success(releases)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                ?: lCtx.getString(R.string.update_err_network)
            Result.failure(IllegalStateException(msg, e))
        }
    }

    suspend fun downloadUpdateApk(
        context: Context,
        release: GitHubReleaseInfo,
        onProgress: suspend (bytesRead: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val lCtx = LocaleHelper.wrapContext(context)
        try {
            val asset = release.apkAsset
                ?: return@withContext Result.failure(
                    IllegalStateException(lCtx.getString(R.string.update_err_no_apk))
                )

            if (!isAllowedHttpsUrl(asset.downloadUrl)) {
                return@withContext Result.failure(
                    SecurityException(lCtx.getString(R.string.update_err_untrusted_url))
                )
            }

            val updatesDir = File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }
            val tmpFile = File(updatesDir, UPDATE_TMP_FILE)
            val targetFile = File(updatesDir, UPDATE_APK_FILE)

            // Clean up any stale downloads before starting a fresh one.
            tmpFile.delete()
            targetFile.delete()

            val request = Request.Builder()
                .url(asset.downloadUrl)
                .header("Accept", "application/octet-stream")
                .header("User-Agent", "TrustRoute/${readAppVersion(context)}")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    error(lCtx.getString(R.string.update_err_http, response.code))
                }
                val finalUrl = response.request.url.toString()
                if (!isAllowedHttpsUrl(finalUrl)) {
                    throw SecurityException(lCtx.getString(R.string.update_err_untrusted_url))
                }
                val body = response.body ?: error(lCtx.getString(R.string.update_err_empty))
                val totalBytes = if (body.contentLength() > 0L) body.contentLength() else asset.sizeBytes

                onProgress(0L, totalBytes)
                var bytesRead = 0L
                var lastReportMs = 0L

                body.byteStream().use { input ->
                    tmpFile.outputStream().buffered(32 * 1024).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count == -1) break
                            output.write(buffer, 0, count)
                            bytesRead += count
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 100L) {
                                onProgress(bytesRead, totalBytes)
                                lastReportMs = now
                            }
                        }
                    }
                }
                onProgress(bytesRead, totalBytes)
            }

            if (!isValidApkHeader(tmpFile)) {
                tmpFile.delete()
                error(lCtx.getString(R.string.update_err_invalid_apk))
            }

            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }

            Result.success(targetFile)
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching { File(File(context.cacheDir, UPDATES_DIR), UPDATE_TMP_FILE).delete() }
            throw e
        } catch (e: Exception) {
            runCatching { File(File(context.cacheDir, UPDATES_DIR), UPDATE_TMP_FILE).delete() }
            Result.failure(e)
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    fun buildUnknownSourcesSettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = "package:${context.packageName}".toUri()
            }
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Result<Unit> = runCatching {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    internal fun parseLatestReleaseJson(jsonText: String): GitHubReleaseInfo? {
        return parseReleaseObject(JSONObject(jsonText))
    }

    internal fun parseReleasesArrayJson(jsonText: String): List<GitHubReleaseInfo> {
        val array = JSONArray(jsonText)
        val result = mutableListOf<GitHubReleaseInfo>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            parseReleaseObject(obj)?.let(result::add)
        }
        return result
    }

    private fun parseReleaseObject(obj: JSONObject): GitHubReleaseInfo? {
        if (obj.optBoolean("draft", false)) return null
        val tagName = obj.optString("tag_name", "").trim()
        if (tagName.isEmpty()) return null

        val normalizedVersion = normalizeVersion(tagName)
        val releaseName = obj.optString("name", "").trim().ifEmpty { tagName }
        val notes = obj.optString("body", "").trim()
        val rawHtmlUrl = obj.optString("html_url", "").trim()
        val htmlUrl = if (isAllowedHttpsUrl(rawHtmlUrl)) rawHtmlUrl else RELEASES_PAGE_URL
        val publishedAt = obj.optString("published_at", "").trim().ifEmpty { null }

        val assetsArray = obj.optJSONArray("assets")
        val apkCandidates = mutableListOf<ApkAsset>()
        if (assetsArray != null) {
            for (i in 0 until assetsArray.length()) {
                val assetObj = assetsArray.optJSONObject(i) ?: continue
                val name = assetObj.optString("name", "").trim()
                val downloadUrl = assetObj.optString("browser_download_url", "").trim()
                val size = assetObj.optLong("size", 0L)
                if (name.endsWith(".apk", ignoreCase = true) && isAllowedHttpsUrl(downloadUrl)) {
                    apkCandidates.add(ApkAsset(name = name, downloadUrl = downloadUrl, sizeBytes = size))
                }
            }
        }

        val preferredApk = selectPreferredApk(apkCandidates)

        val isPrerelease = obj.optBoolean("prerelease", false) ||
            tagName.contains("-dev", ignoreCase = true) ||
            tagName.contains("-alpha", ignoreCase = true) ||
            tagName.contains("-beta", ignoreCase = true) ||
            tagName.contains("-rc", ignoreCase = true)

        return GitHubReleaseInfo(
            tagName = tagName,
            versionName = normalizedVersion,
            releaseName = releaseName,
            notes = notes,
            htmlUrl = htmlUrl,
            publishedAt = publishedAt,
            apkAsset = preferredApk,
            isPrerelease = isPrerelease
        )
    }

    internal fun selectLatestReleaseForChannel(
        releases: List<GitHubReleaseInfo>,
        channel: UpdateChannel
    ): GitHubReleaseInfo? {
        val candidates = when (channel) {
            UpdateChannel.STABLE -> releases.filter { !it.isPrerelease }
            UpdateChannel.DEV -> releases
        }
        if (candidates.isEmpty()) return null
        return candidates.reduce { best, candidate ->
            when {
                isNewerVersion(candidate.versionName, best.versionName) -> candidate
                isNewerVersion(best.versionName, candidate.versionName) -> best
                (candidate.publishedAt ?: "") > (best.publishedAt ?: "") -> candidate
                else -> best
            }
        }
    }

    internal fun selectPreferredApk(candidates: List<ApkAsset>): ApkAsset? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.first()

        fun score(asset: ApkAsset): Int {
            val lower = asset.name.lowercase()
            var s = 0
            if (lower.contains("release")) s += 40
            if (lower.contains("debug")) s -= 30
            if (lower.contains("universal")) s += 15
            if (lower.contains("arm64")) s += 10
            if (lower.contains("unsigned")) s -= 50
            return s
        }

        return candidates.maxByOrNull { score(it) }
    }

    internal fun isAllowedHttpsUrl(url: String): Boolean {
        if (!url.startsWith("https://", ignoreCase = true)) return false
        val withoutScheme = url.substringAfter("://")
        val hostPort = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val host = hostPort.substringAfterLast('@').substringBefore(':').lowercase()
        return host in ALLOWED_HOSTS
    }

    internal fun normalizeVersion(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V").trim()
    }

    internal fun isNewerVersion(remoteRaw: String, currentRaw: String): Boolean {
        val remote = parseVersion(remoteRaw) ?: return false
        val current = parseVersion(currentRaw) ?: return false

        val maxLen = maxOf(remote.core.size, current.core.size)
        for (i in 0 until maxLen) {
            val r = remote.core.getOrElse(i) { 0 }
            val c = current.core.getOrElse(i) { 0 }
            if (r != c) return r > c
        }

        // Same numeric core: stable (no prerelease) is newer than prerelease.
        if (remote.preRelease == null && current.preRelease != null) return true
        if (remote.preRelease != null && current.preRelease == null) return false
        if (remote.preRelease == null && current.preRelease == null) return false

        return comparePreRelease(remote.preRelease!!, current.preRelease!!) > 0
    }

    private data class ParsedVersion(val core: List<Int>, val preRelease: String?)

    private fun parseVersion(raw: String): ParsedVersion? {
        val cleaned = normalizeVersion(raw).substringBefore('+')
        if (cleaned.isEmpty()) return null
        val dashIdx = cleaned.indexOf('-')
        val coreStr = if (dashIdx >= 0) cleaned.substring(0, dashIdx) else cleaned
        val preRelease = if (dashIdx >= 0) cleaned.substring(dashIdx + 1).takeIf { it.isNotBlank() } else null
        val parts = coreStr.split('.')
        if (parts.isEmpty()) return null
        val nums = mutableListOf<Int>()
        for (part in parts) {
            val n = part.toIntOrNull() ?: return null
            nums.add(n)
        }
        return ParsedVersion(nums, preRelease)
    }

    private fun comparePreRelease(a: String, b: String): Int {
        val aParts = a.split('.')
        val bParts = b.split('.')
        val minLen = minOf(aParts.size, bParts.size)
        for (i in 0 until minLen) {
            val ap = aParts[i]
            val bp = bParts[i]
            if (ap == bp) continue
            val an = ap.toIntOrNull()
            val bn = bp.toIntOrNull()
            return when {
                an != null && bn != null -> an.compareTo(bn)
                an != null -> -1
                bn != null -> 1
                else -> ap.compareTo(bp, ignoreCase = true)
            }
        }
        return aParts.size.compareTo(bParts.size)
    }

    private fun isValidApkHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(4)
                val read = input.read(header)
                read == 4 &&
                    header[0] == 0x50.toByte() && // 'P'
                    header[1] == 0x4B.toByte() && // 'K'
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }
}
