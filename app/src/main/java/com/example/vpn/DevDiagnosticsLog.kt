package com.example.vpn

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.example.LocaleHelper
import com.example.R
import com.example.update.UpdateChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class DevLogEntry(
    val id: Long,
    val timestampMs: Long,
    val tag: String,
    val message: String
)

/**
 * Lightweight, zero-overhead (when disabled) diagnostic ring buffer for Developer Mode.
 * Stores detailed HTTP/2, TLS, pool, DNS, and local proxy events and redacts any credentials.
 */
object DevDiagnosticsLog {
    private const val MAX_ENTRIES = 2_000
    private const val LOGS_DIR = "logs"
    private val BASIC_AUTH_REGEX = Regex("(?i)(proxy-authorization|authorization)\\s*[:=]\\s*\\S+(\\s+\\S+)?")
    private val BEARER_OR_BASIC_REGEX = Regex("(?i)\\b(basic|bearer)\\s+[A-Za-z0-9+/=._-]{8,}")

    @Volatile
    var enabled: Boolean = false

    private val lock = Any()
    private val ring = ArrayDeque<DevLogEntry>(128)
    private val idGen = AtomicLong(1L)

    private val _entries = MutableStateFlow<List<DevLogEntry>>(emptyList())
    val entries: StateFlow<List<DevLogEntry>> = _entries.asStateFlow()

    val count: Int
        get() = synchronized(lock) { ring.size }

    fun d(tag: String, message: String) {
        if (!enabled) return
        val safeMsg = redactSecrets(message).take(400)
        val entry = DevLogEntry(
            id = idGen.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            tag = tag,
            message = safeMsg
        )
        val snapshot = synchronized(lock) {
            ring.addLast(entry)
            while (ring.size > MAX_ENTRIES) {
                ring.removeFirst()
            }
            if (VpnRuntimeBus.isUiVisible) ArrayList(ring) else null
        }
        if (snapshot != null) {
            _entries.value = snapshot
        }
    }

    fun flushToUi() {
        val snapshot = synchronized(lock) { ArrayList(ring) }
        _entries.value = snapshot
    }

    fun clear() {
        synchronized(lock) { ring.clear() }
        _entries.value = emptyList()
    }

    fun snapshot(): List<DevLogEntry> = synchronized(lock) { ArrayList(ring) }

    internal fun redactSecrets(input: String): String {
        var out = BASIC_AUTH_REGEX.replace(input) { "${it.groupValues[1]}: [REDACTED]" }
        out = BEARER_OR_BASIC_REGEX.replace(out) { "${it.groupValues[1]} [REDACTED]" }
        return out
    }

    fun buildExportText(
        appVersion: String,
        updateChannel: UpdateChannel,
        operatingMode: OperatingMode,
        vpnDnsSettings: VpnDnsSettings,
        disableIpv6: Boolean,
        activeProfile: TrustTunnelProfile?,
        liveLogs: List<LiveConnectionLog>,
        devEntries: List<DevLogEntry> = snapshot()
    ): String {
        val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return buildString(8_192) {
            appendLine("=== TrustRoute Diagnostic Log ===")
            appendLine("Exported: ${tsFmt.format(Date())}")
            appendLine("App Version: $appVersion")
            appendLine("Update Channel: ${updateChannel.name}")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Operating Mode: ${operatingMode.name}")
            appendLine("Disable IPv6: $disableIpv6")
            appendLine("DNS Mode: ${vpnDnsSettings.dnsMode.name}")
            appendLine("Custom DNS: ${vpnDnsSettings.customDnsServer.ifBlank { "(profile)" }}")
            appendLine("Sniffing: ${vpnDnsSettings.sniffingEnabled}")
            appendLine("Resolve Via Server: ${vpnDnsSettings.resolveViaServer}")
            appendLine("Extended Logs Enabled: $enabled")
            if (activeProfile != null) {
                appendLine(
                    "Active Profile: ${activeProfile.name} | endpoint=${activeProfile.effectiveHost}:${activeProfile.effectivePort} | " +
                        "sni=${activeProfile.effectiveSni} | padding=${activeProfile.usePadding} | " +
                        "skipTls=${activeProfile.skipVerification} | dns=${activeProfile.dnsServer}"
                )
            } else {
                appendLine("Active Profile: (none)")
            }
            appendLine()

            appendLine("=== Extended Diagnostics (${devEntries.size}) ===")
            if (devEntries.isEmpty()) {
                appendLine("(empty)")
            } else {
                for (entry in devEntries) {
                    append('[')
                    append(tsFmt.format(Date(entry.timestampMs)))
                    append("] [")
                    append(entry.tag)
                    append("] ")
                    appendLine(entry.message)
                }
            }
            appendLine()

            appendLine("=== Live Connection Logs (${liveLogs.size}) ===")
            if (liveLogs.isEmpty()) {
                appendLine("(empty)")
            } else {
                for (log in liveLogs.asReversed()) {
                    append('[')
                    append(tsFmt.format(Date(log.timestampMs)))
                    append("] ")
                    append(log.protocol.name)
                    append(' ')
                    append(log.targetHost)
                    if (log.dstIp.isNotBlank() && log.dstIp != log.targetHost) {
                        append(" (").append(log.dstIp).append(')')
                    }
                    append(':').append(log.dstPort)
                    append(" -> ").append(log.action.name)
                    append(" | ").append(redactSecrets(log.matchedRule))
                    if (log.sniDetected) append(" [SNI]")
                    appendLine()
                }
            }
        }
    }

    fun exportAndShare(
        context: Context,
        exportText: String
    ): Result<File> = runCatching {
        val dir = File(context.cacheDir, LOGS_DIR).apply { mkdirs() }
        // Keep only recent exports in cache
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(3)?.forEach { it.delete() }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "TrustRoute-logs-$stamp.txt")
        file.writeText(exportText, Charsets.UTF_8)

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val lCtx = LocaleHelper.wrapContext(context)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, lCtx.getString(R.string.dev_export_logs_subject))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, lCtx.getString(R.string.dev_export_logs_title)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        file
    }
}
