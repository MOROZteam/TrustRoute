package com.example.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.AppLanguage
import com.example.LocaleHelper
import com.example.R
import com.example.data.AppDatabase
import com.example.data.DownloadState
import com.example.data.GeoAssetMetaEntity
import com.example.data.GeoAssetRepository
import com.example.data.GeoAssetType
import com.example.data.GeoAssetsAutoUpdater
import com.example.data.GeoAssetsUpdateScheduler
import com.example.data.PresetRules
import com.example.data.QueryHistoryEntity
import com.example.data.RulePreset
import com.example.data.RoutingRuleEntity
import com.example.data.TrustTunnelProfileEntity
import com.example.engine.DomainStrategy
import com.example.engine.EngineStats
import com.example.engine.GeoCategorySummary
import com.example.engine.GeoIpDatabase
import com.example.engine.GeoSiteDatabase
import com.example.engine.MatchResult
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import com.example.engine.RoutingEngine
import com.example.engine.RoutingRule
import com.example.update.AppUpdateManager
import com.example.update.AppUpdateState
import com.example.update.GitHubReleaseInfo
import com.example.update.UpdateChannel
import com.example.vpn.DevDiagnosticsLog
import com.example.vpn.EndpointProbeResult
import com.example.vpn.LiveConnectionLog
import com.example.vpn.LocalProxyConfig
import com.example.vpn.LocalProxyService
import com.example.vpn.LogLevel
import com.example.vpn.LogSettings
import com.example.vpn.OperatingMode
import com.example.vpn.TrustTunnelDeepLink
import com.example.vpn.TrustTunnelProfile
import com.example.vpn.TrustTunnelProtocolClient
import com.example.vpn.VpnDnsMode
import com.example.vpn.VpnDnsSettings
import com.example.vpn.TrustTunnelVpnService
import com.example.vpn.VpnConnectionState
import com.example.vpn.VpnRuntimeBus
import com.example.vpn.VpnTrafficStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class AppDestination(val route: String) {
    VPN("vpn"),
    RULES("rules"),
    TESTER("tester"),
    ASSETS("assets"),
    EXPORT("export")
}

data class TesterUiState(
    val input: String = "",
    val portText: String = "443",
    val protocol: RouteProtocol = RouteProtocol.TCP,
    val allowDnsLookup: Boolean = true,
    val isTesting: Boolean = false,
    val lastResult: MatchResult? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("trustroute_prefs", Context.MODE_PRIVATE)
    private val db = AppDatabase.getInstance(application)
    private val ruleDao = db.routingRuleDao()
    private val historyDao = db.queryHistoryDao()
    private val metaDao = db.geoAssetMetaDao()
    private val profileDao = db.tunnelProfileDao()
    private val assetRepo = GeoAssetRepository(application, metaDao)

    private val _darkTheme = MutableStateFlow(prefs.getBoolean("dark_theme", true))
    val darkTheme: StateFlow<Boolean> = _darkTheme.asStateFlow()

    private val _appLanguage = MutableStateFlow(
        AppLanguage.fromCode(prefs.getString("app_language", AppLanguage.SYSTEM.code))
    )
    val appLanguage: StateFlow<AppLanguage> = _appLanguage.asStateFlow()

    private val _operatingMode = MutableStateFlow(
        OperatingMode.entries.firstOrNull { it.name == prefs.getString("operating_mode", null) }
            ?: OperatingMode.VPN
    )
    val operatingMode: StateFlow<OperatingMode> = _operatingMode.asStateFlow()

    private val _proxyConfig = MutableStateFlow(
        LocalProxyConfig(
            socksPort = prefs.getInt("proxy_socks_port", 10808),
            httpPort = prefs.getInt("proxy_http_port", 10809),
            allowLan = prefs.getBoolean("proxy_allow_lan", false)
        )
    )
    val proxyConfig: StateFlow<LocalProxyConfig> = _proxyConfig.asStateFlow()

    private val _logSettings = MutableStateFlow(
        LogSettings(
            enabled = prefs.getBoolean("log_enabled", true),
            level = LogLevel.entries.firstOrNull { it.name == prefs.getString("log_level", null) }
                ?: LogLevel.ALL,
            logDns = prefs.getBoolean("log_dns", true),
            maxEntries = prefs.getInt("log_max_entries", 250),
            showSpeedInNotification = prefs.getBoolean("notif_show_speed", true)
        )
    )
    val logSettings: StateFlow<LogSettings> = _logSettings.asStateFlow()

    private val _disableIpv6 = MutableStateFlow(prefs.getBoolean("disable_ipv6", false))
    val disableIpv6: StateFlow<Boolean> = _disableIpv6.asStateFlow()

    private val _vpnDnsSettings = MutableStateFlow(
        VpnDnsSettings(
            dnsMode = VpnDnsMode.entries.firstOrNull { it.name == prefs.getString("vpn_dns_mode", null) }
                ?: VpnDnsMode.AUTO,
            customDnsServer = prefs.getString("vpn_dns_custom_server", "") ?: "",
            sniffingEnabled = prefs.getBoolean("vpn_sniffing_enabled", true),
            resolveViaServer = prefs.getBoolean("vpn_resolve_via_server", true)
        )
    )
    val vpnDnsSettings: StateFlow<VpnDnsSettings> = _vpnDnsSettings.asStateFlow()

    private val _domainStrategy = MutableStateFlow(
        DomainStrategy.entries.firstOrNull { it.name == prefs.getString("domain_strategy", null) }
            ?: DomainStrategy.IP_IF_NON_MATCH
    )
    val domainStrategy: StateFlow<DomainStrategy> = _domainStrategy.asStateFlow()

    private val _defaultAction = MutableStateFlow(
        RouteAction.entries.firstOrNull { it.name == prefs.getString("default_action", null) }
            ?: RouteAction.PROXY
    )
    val defaultAction: StateFlow<RouteAction> = _defaultAction.asStateFlow()

    private fun s(resId: Int, vararg args: Any): String =
        LocaleHelper.wrapContext(getApplication(), _appLanguage.value).getString(resId, *args)

    val rules: StateFlow<List<RoutingRule>> = ruleDao.observeAll()
        .map { list -> list.map { it.toDomain() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val profiles: StateFlow<List<TrustTunnelProfile>> = profileDao.observeAll()
        .map { list -> list.map { it.toDomain() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val queryHistory: StateFlow<List<QueryHistoryEntity>> = historyDao.observeRecent()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val assetMetas: StateFlow<Map<String, GeoAssetMetaEntity>> = metaDao.observeAll()
        .map { list -> list.associateBy { it.assetType } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    // Live VPN Runtime state from TrustTunnelVpnService
    val connectionState: StateFlow<VpnConnectionState> = VpnRuntimeBus.connectionState
    val trafficStats: StateFlow<VpnTrafficStats> = VpnRuntimeBus.trafficStats
    val liveLogs: StateFlow<List<LiveConnectionLog>> = VpnRuntimeBus.liveLogs

    private val _probeResults = MutableStateFlow<Map<Long, EndpointProbeResult>>(emptyMap())
    val probeResults: StateFlow<Map<Long, EndpointProbeResult>> = _probeResults.asStateFlow()

    private val _probingProfileId = MutableStateFlow<Long?>(null)
    val probingProfileId: StateFlow<Long?> = _probingProfileId.asStateFlow()

    private val _geoIpDb = MutableStateFlow<GeoIpDatabase?>(null)
    val geoIpDb: StateFlow<GeoIpDatabase?> = _geoIpDb.asStateFlow()

    private val _geoSiteDb = MutableStateFlow<GeoSiteDatabase?>(null)
    val geoSiteDb: StateFlow<GeoSiteDatabase?> = _geoSiteDb.asStateFlow()

    private val _geoIpCategories = MutableStateFlow<List<GeoCategorySummary>>(emptyList())
    val geoIpCategories: StateFlow<List<GeoCategorySummary>> = _geoIpCategories.asStateFlow()

    private val _geoSiteCategories = MutableStateFlow<List<GeoCategorySummary>>(emptyList())
    val geoSiteCategories: StateFlow<List<GeoCategorySummary>> = _geoSiteCategories.asStateFlow()

    private val _engineStats = MutableStateFlow(EngineStats())
    val engineStats: StateFlow<EngineStats> = _engineStats.asStateFlow()

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

    private val _selectedSourceId = MutableStateFlow(
        prefs.getString("geo_source", GeoAssetRepository.SOURCE_PRESETS.first().id)
            ?: GeoAssetRepository.SOURCE_PRESETS.first().id
    )
    val selectedSourceId: StateFlow<String> = _selectedSourceId.asStateFlow()

    private val _testerState = MutableStateFlow(TesterUiState())
    val testerState: StateFlow<TesterUiState> = _testerState.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _pendingRuleDraft = MutableStateFlow<RoutingRule?>(null)
    val pendingRuleDraft: StateFlow<RoutingRule?> = _pendingRuleDraft.asStateFlow()

    private val _showMissingGeoPrompt = MutableStateFlow(false)
    val showMissingGeoPrompt: StateFlow<Boolean> = _showMissingGeoPrompt.asStateFlow()

    private val _autoUpdateGeoAssets = MutableStateFlow(
        prefs.getBoolean(GeoAssetsAutoUpdater.PREF_AUTO_UPDATE_GEO, false)
    )
    val autoUpdateGeoAssets: StateFlow<Boolean> = _autoUpdateGeoAssets.asStateFlow()

    private val _autoCheckUpdates = MutableStateFlow(prefs.getBoolean("auto_check_updates", true))
    val autoCheckUpdates: StateFlow<Boolean> = _autoCheckUpdates.asStateFlow()

    private val _developerMode = MutableStateFlow(prefs.getBoolean("developer_mode", false))
    val developerMode: StateFlow<Boolean> = _developerMode.asStateFlow()

    private val _extendedLogs = MutableStateFlow(prefs.getBoolean("extended_logs", false))
    val extendedLogs: StateFlow<Boolean> = _extendedLogs.asStateFlow()

    private val _updateChannel = MutableStateFlow(
        UpdateChannel.entries.firstOrNull { it.name == prefs.getString("update_channel", null) }
            ?: UpdateChannel.STABLE
    )
    val updateChannel: StateFlow<UpdateChannel> = _updateChannel.asStateFlow()

    private val _updateState = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val updateState: StateFlow<AppUpdateState> = _updateState.asStateFlow()

    private val _updateDownloadBytesRead = MutableStateFlow(0L)
    val updateDownloadBytesRead: StateFlow<Long> = _updateDownloadBytesRead.asStateFlow()

    private val _updateDownloadTotalBytes = MutableStateFlow(-1L)
    val updateDownloadTotalBytes: StateFlow<Long> = _updateDownloadTotalBytes.asStateFlow()

    private val _updateBannerDismissed = MutableStateFlow(false)
    val updateBannerDismissed: StateFlow<Boolean> = _updateBannerDismissed.asStateFlow()

    private val _pendingApkInstall = MutableStateFlow<Pair<File, GitHubReleaseInfo>?>(null)
    val pendingApkInstall: StateFlow<Pair<File, GitHubReleaseInfo>?> = _pendingApkInstall.asStateFlow()

    val appVersion: String = AppUpdateManager.readAppVersion(application)

    private var updateJob: Job? = null
    private var startupUpdateChecked = false
    private var rebuildJob: Job? = null

    @Volatile
    private var compiledEngine: RoutingEngine = RoutingEngine(
        rules = emptyList(),
        geoIpDb = null,
        geoSiteDb = null,
        domainStrategy = _domainStrategy.value,
        defaultAction = _defaultAction.value
    )

    init {
        LocaleHelper.currentLanguage = _appLanguage.value
        VpnRuntimeBus.operatingMode = _operatingMode.value
        VpnRuntimeBus.proxyConfig = _proxyConfig.value
        VpnRuntimeBus.applyLogSettings(_logSettings.value)
        VpnRuntimeBus.disableIpv6 = _disableIpv6.value
        VpnRuntimeBus.vpnDnsSettings = _vpnDnsSettings.value
        VpnRuntimeBus.developerMode = _developerMode.value
        VpnRuntimeBus.extendedLogs = _extendedLogs.value
        DevDiagnosticsLog.enabled = _developerMode.value && _extendedLogs.value

        viewModelScope.launch {
            if (!prefs.getBoolean("rules_initialized", false)) {
                prefs.edit().putBoolean("rules_initialized", true).apply()
                applyPreset(PresetRules.ruDirectAndAdsBlock, notify = false)
            }

            val loadedIp = assetRepo.loadGeoIpFromDisk()
            val loadedSite = assetRepo.loadGeoSiteFromDisk()
            _geoIpDb.value = loadedIp
            _geoSiteDb.value = loadedSite
            withContext(Dispatchers.Default) {
                _geoIpCategories.value = GeoAssetRepository.summarizeGeoIp(loadedIp)
                _geoSiteCategories.value = GeoAssetRepository.summarizeGeoSite(loadedSite)
            }
            rebuildEngine()

            if (loadedIp == null &&
                loadedSite == null &&
                !prefs.getBoolean("hide_missing_geo_prompt", false)
            ) {
                _showMissingGeoPrompt.value = true
            }

            GeoAssetsUpdateScheduler.syncSchedule(getApplication(), _autoUpdateGeoAssets.value)
            if (_autoUpdateGeoAssets.value && (loadedIp != null || loadedSite != null)) {
                GeoAssetsAutoUpdater.updateDueAssets(getApplication())
            }
        }

        viewModelScope.launch {
            GeoAssetsAutoUpdater.updatedEvents.collect {
                val refreshedIp = assetRepo.loadGeoIpFromDisk()
                val refreshedSite = assetRepo.loadGeoSiteFromDisk()
                _geoIpDb.value = refreshedIp
                _geoSiteDb.value = refreshedSite
                withContext(Dispatchers.Default) {
                    _geoIpCategories.value = GeoAssetRepository.summarizeGeoIp(refreshedIp)
                    _geoSiteCategories.value = GeoAssetRepository.summarizeGeoSite(refreshedSite)
                }
                rebuildEngine()
                _snackbarMessage.value = s(R.string.msg_geo_auto_updated)
            }
        }

        viewModelScope.launch {
            ruleDao.observeAll().collect {
                rebuildEngine()
            }
        }

        viewModelScope.launch {
            profileDao.observeAll().collect { list ->
                val active = list.firstOrNull { it.isActive } ?: list.firstOrNull()
                VpnRuntimeBus.activeProfile = active?.toDomain()
            }
        }

        if (_autoCheckUpdates.value) {
            checkForUpdates(force = false)
        }
    }

    private fun rebuildEngine() {
        rebuildJob?.cancel()
        rebuildJob = viewModelScope.launch(Dispatchers.Default) {
            val currentRules = ruleDao.getAll().map { it.toDomain() }
            try {
                val engine = RoutingEngine(
                    rules = currentRules,
                    geoIpDb = _geoIpDb.value,
                    geoSiteDb = _geoSiteDb.value,
                    domainStrategy = _domainStrategy.value,
                    defaultAction = _defaultAction.value
                )
                compiledEngine = engine
                VpnRuntimeBus.activeEngine = engine
                _engineStats.value = engine.stats
            } catch (_: OutOfMemoryError) {
                _snackbarMessage.value = s(R.string.msg_oom_index)
            }
        }
    }

    // ---- TrustTunnel Server Profile Management ----

    fun saveProfile(profile: TrustTunnelProfile) {
        viewModelScope.launch {
            if (profile.hostname.isBlank() && profile.address.isBlank()) {
                _snackbarMessage.value = s(R.string.profile_error_host)
                return@launch
            }
            val clean = profile.copy(
                name = profile.name.trim().ifBlank { profile.hostname.trim().ifBlank { profile.address.trim() } },
                hostname = profile.hostname.trim(),
                address = profile.address.trim(),
                customSni = profile.customSni.trim(),
                dnsServer = profile.dnsServer.trim().ifBlank { "1.1.1.1" }
            )
            if (clean.id == 0L) {
                val hasAny = profileDao.getAll().isNotEmpty()
                val newId = profileDao.insert(
                    TrustTunnelProfileEntity.fromDomain(clean.copy(isActive = !hasAny))
                )
                if (!hasAny) {
                    VpnRuntimeBus.activeProfile = clean.copy(id = newId, isActive = true)
                }
                _snackbarMessage.value = s(R.string.msg_server_added, clean.name)
            } else {
                profileDao.update(TrustTunnelProfileEntity.fromDomain(clean))
                if (clean.isActive) {
                    VpnRuntimeBus.activeProfile = clean
                }
                _snackbarMessage.value = s(R.string.msg_server_updated, clean.name)
            }
        }
    }

    fun selectActiveProfile(profile: TrustTunnelProfile) {
        viewModelScope.launch {
            profileDao.setActive(profile.id)
            VpnRuntimeBus.activeProfile = profile.copy(isActive = true)
            _snackbarMessage.value = s(R.string.msg_server_selected, profile.name)
        }
    }

    fun deleteProfile(profile: TrustTunnelProfile) {
        viewModelScope.launch {
            profileDao.deleteById(profile.id)
            val remaining = profileDao.getAll()
            if (profile.isActive && remaining.isNotEmpty()) {
                profileDao.setActive(remaining.first().id)
            }
            _snackbarMessage.value = s(R.string.msg_server_deleted, profile.name)
        }
    }

    fun importDeepLink(uriString: String) {
        TrustTunnelDeepLink.parse(uriString)
            .onSuccess { profile ->
                saveProfile(profile)
            }
            .onFailure { err ->
                _snackbarMessage.value = s(R.string.msg_deeplink_error, err.message ?: "")
            }
    }

    fun probeProfile(profile: TrustTunnelProfile) {
        if (_probingProfileId.value != null) return
        _probingProfileId.value = profile.id
        viewModelScope.launch {
            val result = TrustTunnelProtocolClient.probeEndpoint(profile)
            _probeResults.update { it + (profile.id to result) }
            _probingProfileId.value = null
            if (result.success) {
                _snackbarMessage.value = s(R.string.msg_probe_ok, profile.name, result.rttMs)
            } else {
                _snackbarMessage.value = "${profile.name}: ${result.error ?: s(R.string.msg_probe_err)}"
            }
        }
    }

    fun setOperatingMode(mode: OperatingMode) {
        if (_operatingMode.value == mode) return
        val wasActive = connectionState.value is VpnConnectionState.Connected ||
            connectionState.value is VpnConnectionState.Connecting
        if (wasActive) {
            stopActiveConnection()
        }
        _operatingMode.value = mode
        VpnRuntimeBus.operatingMode = mode
        prefs.edit().putString("operating_mode", mode.name).apply()
        _snackbarMessage.value = if (mode == OperatingMode.VPN) {
            s(R.string.snackbar_mode_switched_vpn)
        } else {
            s(R.string.snackbar_mode_switched_proxy)
        }
    }

    fun saveProxyConfig(config: LocalProxyConfig) {
        _proxyConfig.value = config
        VpnRuntimeBus.proxyConfig = config
        prefs.edit()
            .putInt("proxy_socks_port", config.socksPort)
            .putInt("proxy_http_port", config.httpPort)
            .putBoolean("proxy_allow_lan", config.allowLan)
            .apply()
        _snackbarMessage.value = s(R.string.snackbar_proxy_saved)
    }

    fun startVpnConnection() {
        val active = profiles.value.firstOrNull { it.isActive } ?: profiles.value.firstOrNull()
        if (active == null) {
            _snackbarMessage.value = s(R.string.snackbar_add_server_first)
            return
        }
        VpnRuntimeBus.activeProfile = active
        VpnRuntimeBus.activeEngine = compiledEngine
        VpnRuntimeBus.operatingMode = OperatingMode.VPN
        TrustTunnelVpnService.start(getApplication())
    }

    fun startLocalProxyConnection() {
        val active = profiles.value.firstOrNull { it.isActive } ?: profiles.value.firstOrNull()
        if (active == null) {
            _snackbarMessage.value = s(R.string.snackbar_add_server_first)
            return
        }
        VpnRuntimeBus.activeProfile = active
        VpnRuntimeBus.activeEngine = compiledEngine
        VpnRuntimeBus.proxyConfig = _proxyConfig.value
        VpnRuntimeBus.operatingMode = OperatingMode.LOCAL_PROXY
        LocalProxyService.start(getApplication())
    }

    fun stopActiveConnection() {
        val state = connectionState.value
        val activeMode = when (state) {
            is VpnConnectionState.Connected -> state.mode
            is VpnConnectionState.Connecting -> state.mode
            else -> _operatingMode.value
        }
        if (activeMode == OperatingMode.LOCAL_PROXY) {
            LocalProxyService.stop(getApplication())
        } else {
            TrustTunnelVpnService.stop(getApplication())
        }
    }

    fun stopVpnConnection() {
        stopActiveConnection()
    }

    fun saveLogSettings(settings: LogSettings) {
        _logSettings.value = settings
        VpnRuntimeBus.applyLogSettings(settings)
        prefs.edit()
            .putBoolean("log_enabled", settings.enabled)
            .putString("log_level", settings.level.name)
            .putBoolean("log_dns", settings.logDns)
            .putInt("log_max_entries", settings.maxEntries)
            .putBoolean("notif_show_speed", settings.showSpeedInNotification)
            .apply()
        _snackbarMessage.value = s(R.string.snackbar_log_settings_saved)
    }

    fun setDisableIpv6(disabled: Boolean) {
        _disableIpv6.value = disabled
        VpnRuntimeBus.disableIpv6 = disabled
        prefs.edit().putBoolean("disable_ipv6", disabled).apply()
    }

    fun updateVpnDnsSettings(settings: VpnDnsSettings) {
        val sanitized = settings.copy(customDnsServer = settings.customDnsServer.trim())
        _vpnDnsSettings.value = sanitized
        VpnRuntimeBus.vpnDnsSettings = sanitized
        prefs.edit()
            .putString("vpn_dns_mode", sanitized.dnsMode.name)
            .putString("vpn_dns_custom_server", sanitized.customDnsServer)
            .putBoolean("vpn_sniffing_enabled", sanitized.sniffingEnabled)
            .putBoolean("vpn_resolve_via_server", sanitized.resolveViaServer)
            .apply()
    }

    fun clearLiveLogs() {
        VpnRuntimeBus.clearLogs()
        _snackbarMessage.value = s(R.string.snackbar_logs_cleared)
    }

    // ---- Developer Mode & Extended Logs ----

    fun enableDeveloperMode() {
        if (_developerMode.value) {
            _snackbarMessage.value = s(R.string.dev_mode_already_enabled)
            return
        }
        _developerMode.value = true
        VpnRuntimeBus.developerMode = true
        DevDiagnosticsLog.enabled = _extendedLogs.value
        prefs.edit().putBoolean("developer_mode", true).apply()
        _snackbarMessage.value = s(R.string.dev_mode_enabled)
    }

    fun disableDeveloperMode() {
        _developerMode.value = false
        _extendedLogs.value = false
        val channelChanged = _updateChannel.value != UpdateChannel.STABLE
        _updateChannel.value = UpdateChannel.STABLE
        VpnRuntimeBus.developerMode = false
        VpnRuntimeBus.extendedLogs = false
        DevDiagnosticsLog.enabled = false
        prefs.edit()
            .putBoolean("developer_mode", false)
            .putBoolean("extended_logs", false)
            .putString("update_channel", UpdateChannel.STABLE.name)
            .apply()
        _snackbarMessage.value = s(R.string.dev_mode_disabled)
        if (channelChanged && _autoCheckUpdates.value) {
            checkForUpdates(force = true)
        }
    }

    fun setExtendedLogs(enabled: Boolean) {
        _extendedLogs.value = enabled
        VpnRuntimeBus.extendedLogs = enabled
        DevDiagnosticsLog.enabled = _developerMode.value && enabled
        prefs.edit().putBoolean("extended_logs", enabled).apply()
    }

    fun clearDevLogs() {
        DevDiagnosticsLog.clear()
        _snackbarMessage.value = s(R.string.dev_logs_cleared)
    }

    fun setUpdateChannel(channel: UpdateChannel) {
        if (_updateChannel.value == channel) return
        _updateChannel.value = channel
        prefs.edit().putString("update_channel", channel.name).apply()
        checkForUpdates(force = true)
    }

    fun exportDiagnosticLogs() {
        viewModelScope.launch {
            val activeProfile = profiles.value.firstOrNull { it.isActive } ?: VpnRuntimeBus.activeProfile
            val exportText = withContext(Dispatchers.Default) {
                DevDiagnosticsLog.buildExportText(
                    appVersion = appVersion,
                    updateChannel = _updateChannel.value,
                    operatingMode = _operatingMode.value,
                    vpnDnsSettings = _vpnDnsSettings.value,
                    disableIpv6 = _disableIpv6.value,
                    activeProfile = activeProfile,
                    liveLogs = VpnRuntimeBus.liveLogs.value
                )
            }
            val result = withContext(Dispatchers.IO) {
                DevDiagnosticsLog.exportAndShare(getApplication(), exportText)
            }
            result.onFailure { err ->
                val msg = err.localizedMessage?.takeIf { it.isNotBlank() } ?: err::class.java.simpleName
                _snackbarMessage.value = s(R.string.dev_export_logs_error, msg)
            }
        }
    }

    // ---- Theme, Language & Strategy ----

    fun setAppLanguage(language: AppLanguage) {
        _appLanguage.value = language
        LocaleHelper.currentLanguage = language
        prefs.edit().putString("app_language", language.code).apply()
        VpnRuntimeBus.wakeTicker()
    }

    fun toggleTheme() {
        val next = !_darkTheme.value
        _darkTheme.value = next
        prefs.edit().putBoolean("dark_theme", next).apply()
    }

    fun setDomainStrategy(strategy: DomainStrategy) {
        _domainStrategy.value = strategy
        prefs.edit().putString("domain_strategy", strategy.name).apply()
        rebuildEngine()
    }

    fun setDefaultAction(action: RouteAction) {
        _defaultAction.value = action
        prefs.edit().putString("default_action", action.name).apply()
        rebuildEngine()
    }

    fun selectSourcePreset(id: String) {
        _selectedSourceId.value = id
        prefs.edit().putString("geo_source", id).apply()
    }

    // ---- Rules ----

    fun saveRule(rule: RoutingRule) {
        viewModelScope.launch {
            val cleanMatchers = rule.matchers.map { it.trim() }.filter { it.isNotEmpty() }
            if (cleanMatchers.isEmpty()) {
                _snackbarMessage.value = s(R.string.rule_error_matchers)
                return@launch
            }
            if (rule.id == 0L) {
                val maxPriority = ruleDao.getAll().maxOfOrNull { it.priority } ?: -1
                ruleDao.insert(
                    RoutingRuleEntity.fromDomain(
                        rule.copy(matchers = cleanMatchers, priority = maxPriority + 1)
                    )
                )
                _snackbarMessage.value = s(R.string.msg_rule_added, rule.name)
            } else {
                ruleDao.update(RoutingRuleEntity.fromDomain(rule.copy(matchers = cleanMatchers)))
                _snackbarMessage.value = s(R.string.msg_rule_updated, rule.name)
            }
        }
    }

    fun toggleRuleEnabled(rule: RoutingRule) {
        viewModelScope.launch {
            ruleDao.update(RoutingRuleEntity.fromDomain(rule.copy(enabled = !rule.enabled)))
        }
    }

    fun deleteRule(rule: RoutingRule) {
        viewModelScope.launch {
            ruleDao.deleteById(rule.id)
            _snackbarMessage.value = s(R.string.msg_rule_deleted, rule.name)
        }
    }

    fun moveRule(rule: RoutingRule, moveUp: Boolean) {
        viewModelScope.launch {
            val list = ruleDao.getAll().toMutableList()
            val index = list.indexOfFirst { it.id == rule.id }
            if (index == -1) return@launch
            val target = if (moveUp) index - 1 else index + 1
            if (target !in list.indices) return@launch
            val item = list.removeAt(index)
            list.add(target, item)
            val reindexed = list.mapIndexed { idx, entity -> entity.copy(priority = idx) }
            ruleDao.updateAll(reindexed)
        }
    }

    fun applyPreset(preset: RulePreset, notify: Boolean = true) {
        viewModelScope.launch {
            ruleDao.deleteAll()
            ruleDao.insertAll(
                preset.rules.map { template ->
                    RoutingRuleEntity.fromDomain(template.toRoutingRule(s(template.nameRes)))
                }
            )
            setDefaultAction(preset.defaultAction)
            if (notify) {
                _snackbarMessage.value = s(R.string.msg_preset_applied, s(preset.titleRes))
            }
        }
    }

    fun requestCreateRuleDraft(draft: RoutingRule) {
        _pendingRuleDraft.value = draft
    }

    fun consumePendingRuleDraft() {
        _pendingRuleDraft.value = null
    }

    // ---- Tester ----

    fun updateTesterInput(value: String) {
        _testerState.update { it.copy(input = value) }
    }

    fun updateTesterPort(value: String) {
        val filtered = value.filter { it.isDigit() }.take(5)
        _testerState.update { it.copy(portText = filtered) }
    }

    fun updateTesterProtocol(protocol: RouteProtocol) {
        _testerState.update { it.copy(protocol = protocol) }
    }

    fun updateTesterDns(enabled: Boolean) {
        _testerState.update { it.copy(allowDnsLookup = enabled) }
    }

    fun runRouteTest(overrideInput: String? = null) {
        val current = _testerState.value
        val query = (overrideInput ?: current.input).trim()
        if (query.isEmpty()) {
            _snackbarMessage.value = s(R.string.msg_tester_empty)
            return
        }
        val port = current.portText.toIntOrNull()?.takeIf { it in 1..65535 }

        _testerState.update { it.copy(input = query, isTesting = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val result = compiledEngine.evaluate(
                rawInput = query,
                port = port,
                protocol = current.protocol,
                allowDnsLookup = current.allowDnsLookup
            )
            historyDao.insert(
                QueryHistoryEntity(
                    queryInput = result.input,
                    port = result.port,
                    protocol = result.protocol.name,
                    action = result.action.name,
                    matchedRuleName = result.matchedRule?.name,
                    matchedToken = result.matchedToken,
                    latencyMicros = result.latencyMicros,
                    timestampMs = System.currentTimeMillis()
                )
            )
            _testerState.update { it.copy(isTesting = false, lastResult = result) }
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            historyDao.clearAll()
        }
    }

    // ---- Geo Assets ----

    fun downloadGeoAsset(type: GeoAssetType, customUrl: String? = null) {
        val preset = GeoAssetRepository.SOURCE_PRESETS.firstOrNull { it.id == _selectedSourceId.value }
            ?: GeoAssetRepository.SOURCE_PRESETS.first()
        val url = customUrl?.takeIf { it.isNotBlank() }
            ?: if (type == GeoAssetType.GEOIP) preset.geoIpUrl else preset.geoSiteUrl
        val label = if (!customUrl.isNullOrBlank()) s(R.string.assets_custom_url_label_meta) else s(preset.titleRes)

        if (_downloadState.value is DownloadState.Downloading) return

        viewModelScope.launch {
            _downloadState.value = DownloadState.Downloading(type, 0L, -1L, s(R.string.dl_phase_connecting))
            val result = assetRepo.downloadAsset(type, url, label) { read, total, phase ->
                _downloadState.value = DownloadState.Downloading(type, read, total, phase)
            }
            result.onSuccess { (meta, parsed) ->
                if (parsed is GeoIpDatabase) {
                    _geoIpDb.value = parsed
                    _geoIpCategories.value = withContext(Dispatchers.Default) {
                        GeoAssetRepository.summarizeGeoIp(parsed)
                    }
                } else if (parsed is GeoSiteDatabase) {
                    _geoSiteDb.value = parsed
                    _geoSiteCategories.value = withContext(Dispatchers.Default) {
                        GeoAssetRepository.summarizeGeoSite(parsed)
                    }
                }
                _downloadState.value = DownloadState.Idle
                rebuildEngine()
                _snackbarMessage.value = s(
                    R.string.msg_asset_downloaded,
                    type.fileName,
                    meta.categoryCount,
                    meta.totalEntries,
                    meta.parseTimeMs
                )
            }.onFailure { err ->
                val msg = err.message ?: s(R.string.msg_dl_error_generic)
                _downloadState.value = DownloadState.Error(type, msg)
                _snackbarMessage.value = s(R.string.msg_asset_dl_error, type.fileName, msg)
            }
        }
    }

    fun setAutoUpdateGeoAssets(enabled: Boolean) {
        _autoUpdateGeoAssets.value = enabled
        prefs.edit().putBoolean(GeoAssetsAutoUpdater.PREF_AUTO_UPDATE_GEO, enabled).apply()
        GeoAssetsUpdateScheduler.syncSchedule(getApplication(), enabled)
        if (enabled) {
            checkGeoAutoUpdateIfDue()
        }
    }

    fun checkGeoAutoUpdateIfDue() {
        if (!_autoUpdateGeoAssets.value) return
        if (_downloadState.value is DownloadState.Downloading) return
        viewModelScope.launch {
            GeoAssetsAutoUpdater.updateDueAssets(getApplication())
        }
    }

    fun dismissMissingGeoPrompt(dontShowAgain: Boolean, enableAutoUpdate: Boolean = false) {
        if (dontShowAgain) {
            prefs.edit().putBoolean("hide_missing_geo_prompt", true).apply()
        }
        if (enableAutoUpdate != _autoUpdateGeoAssets.value) {
            _autoUpdateGeoAssets.value = enableAutoUpdate
            prefs.edit().putBoolean(GeoAssetsAutoUpdater.PREF_AUTO_UPDATE_GEO, enableAutoUpdate).apply()
            GeoAssetsUpdateScheduler.syncSchedule(getApplication(), enableAutoUpdate)
        }
        _showMissingGeoPrompt.value = false
    }

    fun downloadBothGeoAssets(
        sourceId: String,
        dontShowAgain: Boolean = false,
        enableAutoUpdate: Boolean = false
    ) {
        if (dontShowAgain) {
            prefs.edit().putBoolean("hide_missing_geo_prompt", true).apply()
        }
        if (enableAutoUpdate != _autoUpdateGeoAssets.value) {
            _autoUpdateGeoAssets.value = enableAutoUpdate
            prefs.edit().putBoolean(GeoAssetsAutoUpdater.PREF_AUTO_UPDATE_GEO, enableAutoUpdate).apply()
            GeoAssetsUpdateScheduler.syncSchedule(getApplication(), enableAutoUpdate)
        }
        selectSourcePreset(sourceId)
        val preset = GeoAssetRepository.SOURCE_PRESETS.firstOrNull { it.id == sourceId }
            ?: GeoAssetRepository.SOURCE_PRESETS.first()
        val label = s(preset.titleRes)

        if (_downloadState.value is DownloadState.Downloading) return

        viewModelScope.launch {
            val targets = listOf(
                GeoAssetType.GEOSITE to preset.geoSiteUrl,
                GeoAssetType.GEOIP to preset.geoIpUrl
            )
            var allSucceeded = true
            for ((type, url) in targets) {
                _downloadState.value = DownloadState.Downloading(type, 0L, -1L, s(R.string.dl_phase_connecting))
                val result = assetRepo.downloadAsset(type, url, label) { read, total, phase ->
                    _downloadState.value = DownloadState.Downloading(type, read, total, phase)
                }
                result.onSuccess { (_, parsed) ->
                    if (parsed is GeoIpDatabase) {
                        _geoIpDb.value = parsed
                        _geoIpCategories.value = withContext(Dispatchers.Default) {
                            GeoAssetRepository.summarizeGeoIp(parsed)
                        }
                    } else if (parsed is GeoSiteDatabase) {
                        _geoSiteDb.value = parsed
                        _geoSiteCategories.value = withContext(Dispatchers.Default) {
                            GeoAssetRepository.summarizeGeoSite(parsed)
                        }
                    }
                }.onFailure { err ->
                    allSucceeded = false
                    val msg = err.message ?: s(R.string.msg_dl_error_generic)
                    _downloadState.value = DownloadState.Error(type, msg)
                    _snackbarMessage.value = s(R.string.msg_asset_dl_error, type.fileName, msg)
                }
                if (!allSucceeded) break
            }

            if (allSucceeded) {
                _downloadState.value = DownloadState.Idle
                _showMissingGeoPrompt.value = false
                rebuildEngine()
                _snackbarMessage.value = s(R.string.msg_geo_both_downloaded)
            }
        }
    }

    fun importGeoAsset(type: GeoAssetType, uri: Uri, displayName: String) {
        if (_downloadState.value is DownloadState.Downloading) return
        viewModelScope.launch {
            _downloadState.value = DownloadState.Downloading(type, 0L, -1L, s(R.string.dl_phase_reading_local))
            val result = assetRepo.importLocalAsset(type, uri, displayName)
            result.onSuccess { (meta, parsed) ->
                if (parsed is GeoIpDatabase) {
                    _geoIpDb.value = parsed
                    _geoIpCategories.value = withContext(Dispatchers.Default) {
                        GeoAssetRepository.summarizeGeoIp(parsed)
                    }
                } else if (parsed is GeoSiteDatabase) {
                    _geoSiteDb.value = parsed
                    _geoSiteCategories.value = withContext(Dispatchers.Default) {
                        GeoAssetRepository.summarizeGeoSite(parsed)
                    }
                }
                _downloadState.value = DownloadState.Idle
                rebuildEngine()
                _snackbarMessage.value = s(
                    R.string.msg_asset_imported,
                    type.fileName,
                    meta.categoryCount,
                    meta.totalEntries
                )
            }.onFailure { err ->
                val msg = err.message ?: s(R.string.msg_import_error_generic)
                _downloadState.value = DownloadState.Error(type, msg)
                _snackbarMessage.value = s(R.string.msg_asset_import_error, type.fileName, msg)
            }
        }
    }

    fun deleteGeoAsset(type: GeoAssetType) {
        viewModelScope.launch {
            assetRepo.deleteAsset(type)
            if (type == GeoAssetType.GEOIP) {
                _geoIpDb.value = null
                _geoIpCategories.value = emptyList()
            } else {
                _geoSiteDb.value = null
                _geoSiteCategories.value = emptyList()
            }
            rebuildEngine()
            _snackbarMessage.value = s(R.string.msg_asset_deleted, type.fileName)
        }
    }

    // ---- App Updates ----

    fun setAutoCheckUpdates(enabled: Boolean) {
        _autoCheckUpdates.value = enabled
        prefs.edit().putBoolean("auto_check_updates", enabled).apply()
        if (!enabled) {
            val current = _updateState.value
            if (current is AppUpdateState.UpdateAvailable) {
                _updateBannerDismissed.value = true
            }
        } else if (_updateState.value is AppUpdateState.Idle) {
            checkForUpdates(force = false)
        }
    }

    fun checkForUpdates(force: Boolean = true) {
        if (!force && (!_autoCheckUpdates.value || startupUpdateChecked)) return
        val current = _updateState.value
        if (current is AppUpdateState.Downloading || current is AppUpdateState.ReadyToInstall) return
        startupUpdateChecked = true
        updateJob?.cancel()
        _updateState.value = AppUpdateState.Checking
        updateJob = viewModelScope.launch {
            val result = AppUpdateManager.checkForUpdate(
                context = getApplication(),
                currentVersion = appVersion,
                channel = _updateChannel.value
            )
            _updateState.value = result
            if (result is AppUpdateState.UpdateAvailable) {
                _updateBannerDismissed.value = false
            }
        }
    }

    fun startUpdateDownload(release: GitHubReleaseInfo) {
        updateJob?.cancel()
        val total = release.apkAsset?.sizeBytes ?: -1L
        _updateDownloadBytesRead.value = 0L
        _updateDownloadTotalBytes.value = total
        _updateBannerDismissed.value = false
        _updateState.value = AppUpdateState.Downloading(
            release = release,
            bytesRead = 0L,
            totalBytes = total
        )
        updateJob = viewModelScope.launch {
            val result = AppUpdateManager.downloadUpdateApk(
                context = getApplication(),
                release = release,
                onProgress = { read, totalBytes ->
                    withContext(Dispatchers.Main.immediate) {
                        _updateDownloadBytesRead.value = read
                        _updateDownloadTotalBytes.value = totalBytes
                    }
                }
            )
            result.onSuccess { file ->
                _updateState.value = AppUpdateState.ReadyToInstall(release = release, apkFile = file)
                _pendingApkInstall.value = file to release
            }.onFailure { err ->
                _updateState.value = AppUpdateState.Error(
                    message = err.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: s(R.string.update_err_network),
                    release = release
                )
            }
        }
    }

    fun cancelUpdateDownload(release: GitHubReleaseInfo) {
        updateJob?.cancel()
        _updateDownloadBytesRead.value = 0L
        _updateDownloadTotalBytes.value = -1L
        _updateState.value = AppUpdateState.UpdateAvailable(
            currentVersion = appVersion,
            release = release
        )
    }

    fun dismissUpdateBanner() {
        _updateBannerDismissed.value = true
    }

    fun reportUpdateInstallError(message: String, release: GitHubReleaseInfo?) {
        _updateState.value = AppUpdateState.Error(
            message = message,
            release = release
        )
    }

    fun consumePendingApkInstall() {
        _pendingApkInstall.value = null
    }

    fun requestSnackbar(message: String) {
        _snackbarMessage.value = message
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }
}
