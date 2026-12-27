package com.example.vpn

import android.content.Context
import com.example.R
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import com.example.engine.RoutingEngine
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide reactive bridge between MainViewModel and TrustTunnelVpnService / LocalProxyService.
 * Uses lock-free atomic accumulators on packet hot paths so background traffic never causes
 * CAS contention, allocations, or Compose recomposition storms.
 */
object VpnRuntimeBus {
    @Volatile
    var activeProfile: TrustTunnelProfile? = null

    @Volatile
    var proxyConfig: LocalProxyConfig = LocalProxyConfig()

    @Volatile
    var operatingMode: OperatingMode = OperatingMode.VPN

    @Volatile
    var logSettings: LogSettings = LogSettings()

    @Volatile
    var disableIpv6: Boolean = false

    @Volatile
    var vpnDnsSettings: VpnDnsSettings = VpnDnsSettings()

    @Volatile
    var developerMode: Boolean = false

    @Volatile
    var extendedLogs: Boolean = false

    @Volatile
    var isUiVisible: Boolean = false
        private set

    @Volatile
    private var uiBackgrounded: Boolean = false

    @Volatile
    var activeEngine: RoutingEngine = RoutingEngine(
        rules = emptyList(),
        geoIpDb = null,
        geoSiteDb = null
    )

    private val _connectionState = MutableStateFlow<VpnConnectionState>(VpnConnectionState.Disconnected)
    val connectionState: StateFlow<VpnConnectionState> = _connectionState.asStateFlow()

    private val _trafficStats = MutableStateFlow(VpnTrafficStats())
    val trafficStats: StateFlow<VpnTrafficStats> = _trafficStats.asStateFlow()

    private val _liveLogs = MutableStateFlow<List<LiveConnectionLog>>(emptyList())
    val liveLogs: StateFlow<List<LiveConnectionLog>> = _liveLogs.asStateFlow()

    private val logLock = Any()
    private val logRing = ArrayDeque<LiveConnectionLog>(64)
    private var logsDirty = false
    private val logIdGen = AtomicLong(1L)

    // Lock-free accumulators updated from packet/socket I/O threads without allocations
    private val totalTxAcc = AtomicLong(0L)
    private val totalRxAcc = AtomicLong(0L)
    private val proxyTxAcc = AtomicLong(0L)
    private val proxyRxAcc = AtomicLong(0L)
    private val directTxAcc = AtomicLong(0L)
    private val directRxAcc = AtomicLong(0L)
    private val proxiedFlowsAcc = AtomicInteger(0)
    private val directFlowsAcc = AtomicInteger(0)
    private val blockedFlowsAcc = AtomicInteger(0)
    private val activeTcpFlowsAcc = AtomicInteger(0)
    private val activeUdpFlowsAcc = AtomicInteger(0)

    @Volatile
    private var screenInteractive: Boolean = true

    private val dirty = AtomicBoolean(false)
    private val signalQueued = AtomicBoolean(false)
    private val activitySignal: Channel<Unit> = Channel(Channel.CONFLATED)

    @Volatile private var lastProxyTx: Long = 0L
    @Volatile private var lastProxyRx: Long = 0L
    @Volatile private var lastDirectTx: Long = 0L
    @Volatile private var lastDirectRx: Long = 0L
    @Volatile private var lastTotalTx: Long = 0L
    @Volatile private var lastTotalRx: Long = 0L
    @Volatile private var lastSampleMs: Long = 0L
    @Volatile private var lastPublishedHadSpeed: Boolean = false

    fun wakeTicker() {
        signalQueued.set(true)
        activitySignal.trySend(Unit)
    }

    fun setScreenInteractive(interactive: Boolean) {
        val changed = screenInteractive != interactive
        screenInteractive = interactive
        if (!interactive) {
            clearLiveSpeeds()
        }
        if (changed) {
            wakeTicker()
        }
    }

    suspend fun awaitActivity() {
        signalQueued.set(false)
        if (dirty.get()) return
        activitySignal.receive()
        signalQueued.set(false)
    }

    suspend fun awaitWakeOnly() {
        activitySignal.receive()
        signalQueued.set(false)
    }

    fun setUiVisible(visible: Boolean) {
        isUiVisible = visible
        uiBackgrounded = !visible
        if (visible) {
            flushLogsIfDirty()
            if (DevDiagnosticsLog.enabled) {
                DevDiagnosticsLog.flushToUi()
            }
            // Immediately publish latest accumulated counters when returning to foreground
            publishSnapshotIfDirty()
            wakeTicker()
        }
    }

    private fun flushLogsIfDirty() {
        val snapshot = synchronized(logLock) {
            if (!logsDirty) return
            logsDirty = false
            ArrayList(logRing)
        }
        _liveLogs.value = snapshot
    }

    fun setConnectionState(state: VpnConnectionState) {
        _connectionState.value = state
    }

    fun applyLogSettings(settings: LogSettings) {
        val prevShowSpeed = logSettings.showSpeedInNotification
        logSettings = settings
        val limit = settings.maxEntries.coerceIn(20, 2000)
        val trimmedSnapshot = synchronized(logLock) {
            var changed = false
            while (logRing.size > limit) {
                logRing.removeLast()
                changed = true
            }
            if (changed && !uiBackgrounded) {
                logsDirty = false
                ArrayList(logRing)
            } else {
                if (changed) logsDirty = true
                null
            }
        }
        if (trimmedSnapshot != null) {
            _liveLogs.value = trimmedSnapshot
        }
        if (settings.showSpeedInNotification != prevShowSpeed || settings.showSpeedInNotification) {
            wakeTicker()
        }
    }

    fun resetStats() {
        totalTxAcc.set(0L)
        totalRxAcc.set(0L)
        proxyTxAcc.set(0L)
        proxyRxAcc.set(0L)
        directTxAcc.set(0L)
        directRxAcc.set(0L)
        proxiedFlowsAcc.set(0)
        directFlowsAcc.set(0)
        blockedFlowsAcc.set(0)
        activeTcpFlowsAcc.set(0)
        activeUdpFlowsAcc.set(0)
        lastProxyTx = 0L
        lastProxyRx = 0L
        lastDirectTx = 0L
        lastDirectRx = 0L
        lastTotalTx = 0L
        lastTotalRx = 0L
        lastSampleMs = System.currentTimeMillis()
        lastPublishedHadSpeed = false
        dirty.set(false)
        signalQueued.set(false)
        _trafficStats.value = VpnTrafficStats()
    }

    private fun markDirtyAndWake() {
        if (dirty.get() || !dirty.compareAndSet(false, true)) return
        if (shouldTickSpeed(screenInteractive) && signalQueued.compareAndSet(false, true)) {
            activitySignal.trySend(Unit)
        }
    }

    fun recordRawTx(bytes: Long) {
        if (bytes > 0L) {
            totalTxAcc.addAndGet(bytes)
            markDirtyAndWake()
        }
    }

    fun recordRawRx(bytes: Long) {
        if (bytes > 0L) {
            totalRxAcc.addAndGet(bytes)
            markDirtyAndWake()
        }
    }

    fun recordProxyTraffic(txDelta: Long = 0L, rxDelta: Long = 0L) {
        var changed = false
        if (txDelta > 0L) {
            proxyTxAcc.addAndGet(txDelta)
            changed = true
        }
        if (rxDelta > 0L) {
            proxyRxAcc.addAndGet(rxDelta)
            changed = true
        }
        if (changed) markDirtyAndWake()
    }

    fun recordDirectTraffic(txDelta: Long = 0L, rxDelta: Long = 0L) {
        var changed = false
        if (txDelta > 0L) {
            directTxAcc.addAndGet(txDelta)
            changed = true
        }
        if (rxDelta > 0L) {
            directRxAcc.addAndGet(rxDelta)
            changed = true
        }
        if (changed) markDirtyAndWake()
    }

    fun incProxiedFlow() {
        proxiedFlowsAcc.incrementAndGet()
        markDirtyAndWake()
    }

    fun incDirectFlow() {
        directFlowsAcc.incrementAndGet()
        markDirtyAndWake()
    }

    fun incBlockedFlow() {
        blockedFlowsAcc.incrementAndGet()
        markDirtyAndWake()
    }

    fun setActiveTcpFlows(count: Int) {
        val next = count.coerceAtLeast(0)
        if (activeTcpFlowsAcc.getAndSet(next) != next) {
            markDirtyAndWake()
        }
    }

    fun setActiveUdpFlows(count: Int) {
        val next = count.coerceAtLeast(0)
        if (activeUdpFlowsAcc.getAndSet(next) != next) {
            markDirtyAndWake()
        }
    }

    fun shouldTickSpeed(screenInteractive: Boolean): Boolean {
        if (!screenInteractive) return false
        return isUiVisible || logSettings.showSpeedInNotification
    }

    /**
     * Publishes a snapshot immediately only if counters changed since last publish
     * (used when returning to foreground so UI doesn't wait a full tick).
     */
    fun publishSnapshotIfDirty() {
        if (!dirty.get()) return
        val pTx = proxyTxAcc.get()
        val pRx = proxyRxAcc.get()
        val dTx = directTxAcc.get()
        val dRx = directRxAcc.get()
        val rawTx = maxOf(totalTxAcc.get(), pTx + dTx)
        val rawRx = maxOf(totalRxAcc.get(), pRx + dRx)
        _trafficStats.value = _trafficStats.value.copy(
            txBytes = rawTx,
            rxBytes = rawRx,
            proxyTxBytes = pTx,
            proxyRxBytes = pRx,
            directTxBytes = dTx,
            directRxBytes = dRx,
            proxiedFlows = proxiedFlowsAcc.get(),
            directFlows = directFlowsAcc.get(),
            blockedFlows = blockedFlowsAcc.get(),
            activeTcpFlows = activeTcpFlowsAcc.get(),
            activeUdpFlows = activeUdpFlowsAcc.get()
        )
    }

    /**
     * Samples atomic accumulators, computes per-second speeds, and publishes only when changed
     * (or once when speed drops back to 0). Returns the latest stats snapshot.
     */
    fun tickSpeedAndPublish(): VpnTrafficStats {
        val now = System.currentTimeMillis()
        val prevSample = lastSampleMs
        val elapsedMs = if (prevSample <= 0L) 1_000L else (now - prevSample).coerceAtLeast(250L)
        lastSampleMs = now

        val pTx = proxyTxAcc.get()
        val pRx = proxyRxAcc.get()
        val dTx = directTxAcc.get()
        val dRx = directRxAcc.get()
        val rawTx = maxOf(totalTxAcc.get(), pTx + dTx)
        val rawRx = maxOf(totalRxAcc.get(), pRx + dRx)

        val pTxSpd = ((pTx - lastProxyTx).coerceAtLeast(0L) * 1000L) / elapsedMs
        val pRxSpd = ((pRx - lastProxyRx).coerceAtLeast(0L) * 1000L) / elapsedMs
        val dTxSpd = ((dTx - lastDirectTx).coerceAtLeast(0L) * 1000L) / elapsedMs
        val dRxSpd = ((dRx - lastDirectRx).coerceAtLeast(0L) * 1000L) / elapsedMs

        val changed = dirty.getAndSet(false) ||
            rawTx != lastTotalTx ||
            rawRx != lastTotalRx ||
            lastPublishedHadSpeed

        lastProxyTx = pTx
        lastProxyRx = pRx
        lastDirectTx = dTx
        lastDirectRx = dRx
        lastTotalTx = rawTx
        lastTotalRx = rawRx

        if (!changed) {
            return _trafficStats.value
        }

        val snapshot = VpnTrafficStats(
            txBytes = rawTx,
            rxBytes = rawRx,
            proxyTxBytes = pTx,
            proxyRxBytes = pRx,
            directTxBytes = dTx,
            directRxBytes = dRx,
            proxyTxSpeed = pTxSpd,
            proxyRxSpeed = pRxSpd,
            directTxSpeed = dTxSpd,
            directRxSpeed = dRxSpd,
            proxiedFlows = proxiedFlowsAcc.get(),
            directFlows = directFlowsAcc.get(),
            blockedFlows = blockedFlowsAcc.get(),
            activeTcpFlows = activeTcpFlowsAcc.get(),
            activeUdpFlows = activeUdpFlowsAcc.get()
        )
        lastPublishedHadSpeed = snapshot.hasActiveSpeed
        _trafficStats.value = snapshot
        return snapshot
    }

    /**
     * Resets live speed values to 0 without waking timers (called when screen turns off).
     */
    fun clearLiveSpeeds() {
        lastProxyTx = proxyTxAcc.get()
        lastProxyRx = proxyRxAcc.get()
        lastDirectTx = directTxAcc.get()
        lastDirectRx = directRxAcc.get()
        lastSampleMs = System.currentTimeMillis()
        if (lastPublishedHadSpeed) {
            lastPublishedHadSpeed = false
            _trafficStats.update {
                it.copy(
                    proxyTxSpeed = 0L,
                    proxyRxSpeed = 0L,
                    directTxSpeed = 0L,
                    directRxSpeed = 0L
                )
            }
        }
    }

    fun updateStats(transform: (VpnTrafficStats) -> VpnTrafficStats) {
        _trafficStats.update(transform)
    }

    fun addLog(
        targetHost: String,
        dstIp: String,
        dstPort: Int,
        protocol: RouteProtocol,
        action: RouteAction,
        matchedRule: String,
        sniDetected: Boolean = false
    ) {
        val settings = logSettings
        if (!settings.enabled) return
        val isError = matchedRule.startsWith("ERR", ignoreCase = true)
        if (!settings.logDns && dstPort == 53 && !isError) return
        when (settings.level) {
            LogLevel.ALL -> Unit
            LogLevel.PROXY_ONLY -> {
                if (action == RouteAction.DIRECT && !isError) return
            }
            LogLevel.ERRORS_ONLY -> {
                if (!isError) return
            }
        }
        val entry = LiveConnectionLog(
            id = logIdGen.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            targetHost = targetHost,
            dstIp = dstIp,
            dstPort = dstPort,
            protocol = protocol,
            action = action,
            matchedRule = matchedRule,
            sniDetected = sniDetected
        )
        val maxItems = settings.maxEntries.coerceIn(20, 2000)
        val snapshot = synchronized(logLock) {
            logRing.addFirst(entry)
            while (logRing.size > maxItems) {
                logRing.removeLast()
            }
            if (uiBackgrounded) {
                logsDirty = true
                null
            } else {
                logsDirty = false
                ArrayList(logRing)
            }
        }
        if (snapshot != null) {
            _liveLogs.value = snapshot
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            logRing.clear()
            logsDirty = false
        }
        _liveLogs.value = emptyList()
    }

    fun formatSpeed(lCtx: Context, bytesPerSec: Long): String {
        val b = bytesPerSec.coerceAtLeast(0L)
        return when {
            b < 1024L -> "$b ${lCtx.getString(R.string.unit_bps)}"
            b < 1024L * 1024L -> "${b / 1024L} ${lCtx.getString(R.string.unit_kbps)}"
            else -> "%.1f %s".format(b / (1024f * 1024f), lCtx.getString(R.string.unit_mbps))
        }
    }

    fun formatBytesCompact(lCtx: Context, bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b < 1024L -> "$b ${lCtx.getString(R.string.unit_b)}"
            b < 1024L * 1024L -> "${b / 1024L} ${lCtx.getString(R.string.unit_kb)}"
            else -> "%.1f %s".format(b / (1024f * 1024f), lCtx.getString(R.string.unit_mb))
        }
    }
}
