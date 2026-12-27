package com.example

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.engine.RoutingRule
import com.example.ui.AppDestination
import com.example.ui.MainViewModel
import com.example.ui.components.AboutSheet
import com.example.ui.components.ChangelogSheet
import com.example.ui.components.GeneralSettingsSheet
import com.example.ui.components.LogSettingsSheet
import com.example.ui.components.MissingGeoAssetsDialog
import com.example.ui.components.MoreMenuSheet
import com.example.ui.components.ProfileEditorSheet
import com.example.ui.components.RuleEditorSheet
import com.example.ui.screens.AssetsScreen
import com.example.ui.screens.ExportScreen
import com.example.ui.screens.RulesScreen
import com.example.ui.screens.TesterScreen
import com.example.ui.screens.VpnScreen
import com.example.ui.theme.TrustRouteTheme
import com.example.update.AppUpdateManager
import com.example.update.GitHubReleaseInfo
import com.example.vpn.OperatingMode
import com.example.vpn.TrustTunnelProfile
import com.example.vpn.VpnConnectionState
import com.example.vpn.VpnRuntimeBus
import java.io.File

private data class NavItem(
    val destination: AppDestination,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

private val primaryNavItems = listOf(
    NavItem(AppDestination.VPN, R.string.nav_vpn, Icons.Rounded.Shield, Icons.Outlined.Shield),
    NavItem(AppDestination.RULES, R.string.nav_rules, Icons.Rounded.Route, Icons.Outlined.Route),
    NavItem(AppDestination.ASSETS, R.string.nav_assets, Icons.Rounded.Storage, Icons.Outlined.Storage)
)

class MainActivity : ComponentActivity() {
    private lateinit var vm: MainViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        vm = ViewModelProvider(this)[MainViewModel::class.java]
        handleDeepLink(intent)

        setContent {
            val darkTheme by vm.darkTheme.collectAsStateWithLifecycle()
            val appLanguage by vm.appLanguage.collectAsStateWithLifecycle()
            val baseContext = LocalContext.current
            val localizedContext = remember(baseContext, appLanguage) {
                LocaleHelper.wrapContext(baseContext, appLanguage)
            }
            CompositionLocalProvider(
                LocalContext provides localizedContext,
                LocalConfiguration provides localizedContext.resources.configuration,
                LocalResources provides localizedContext.resources,
                LocalActivityResultRegistryOwner provides this@MainActivity,
                LocalOnBackPressedDispatcherOwner provides this@MainActivity
            ) {
                TrustRouteTheme(darkTheme = darkTheme) {
                    TrustRouteApp(vm = vm, darkTheme = darkTheme, appLanguage = appLanguage)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        VpnRuntimeBus.setUiVisible(true)
        vm.checkGeoAutoUpdateIfDue()
    }

    override fun onStop() {
        VpnRuntimeBus.setUiVisible(false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLink(intent)
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.dataString ?: return
        if (data.startsWith("tt://", ignoreCase = true)) {
            vm.importDeepLink(data)
        }
    }
}

@Composable
private fun TrustRouteApp(
    vm: MainViewModel,
    darkTheme: Boolean,
    appLanguage: AppLanguage
) {
    val context = LocalContext.current
    val connectionState by vm.connectionState.collectAsStateWithLifecycle()
    val trafficStats by vm.trafficStats.collectAsStateWithLifecycle()
    val operatingMode by vm.operatingMode.collectAsStateWithLifecycle()
    val proxyConfig by vm.proxyConfig.collectAsStateWithLifecycle()
    val logSettings by vm.logSettings.collectAsStateWithLifecycle()
    val disableIpv6 by vm.disableIpv6.collectAsStateWithLifecycle()
    val vpnDnsSettings by vm.vpnDnsSettings.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val probeResults by vm.probeResults.collectAsStateWithLifecycle()
    val probingProfileId by vm.probingProfileId.collectAsStateWithLifecycle()
    val liveLogs by vm.liveLogs.collectAsStateWithLifecycle()

    val rules by vm.rules.collectAsStateWithLifecycle()
    val engineStats by vm.engineStats.collectAsStateWithLifecycle()
    val domainStrategy by vm.domainStrategy.collectAsStateWithLifecycle()
    val defaultAction by vm.defaultAction.collectAsStateWithLifecycle()
    val testerState by vm.testerState.collectAsStateWithLifecycle()
    val history by vm.queryHistory.collectAsStateWithLifecycle()
    val assetMetas by vm.assetMetas.collectAsStateWithLifecycle()
    val geoIpDb by vm.geoIpDb.collectAsStateWithLifecycle()
    val geoSiteDb by vm.geoSiteDb.collectAsStateWithLifecycle()
    val geoIpCategories by vm.geoIpCategories.collectAsStateWithLifecycle()
    val geoSiteCategories by vm.geoSiteCategories.collectAsStateWithLifecycle()
    val selectedSourceId by vm.selectedSourceId.collectAsStateWithLifecycle()
    val downloadState by vm.downloadState.collectAsStateWithLifecycle()
    val snackbarMessage by vm.snackbarMessage.collectAsStateWithLifecycle()
    val pendingDraft by vm.pendingRuleDraft.collectAsStateWithLifecycle()
    val showMissingGeoPrompt by vm.showMissingGeoPrompt.collectAsStateWithLifecycle()
    val autoUpdateGeoAssets by vm.autoUpdateGeoAssets.collectAsStateWithLifecycle()
    val autoCheckUpdates by vm.autoCheckUpdates.collectAsStateWithLifecycle()
    val developerMode by vm.developerMode.collectAsStateWithLifecycle()
    val extendedLogs by vm.extendedLogs.collectAsStateWithLifecycle()
    val updateChannel by vm.updateChannel.collectAsStateWithLifecycle()
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val updateDownloadBytesRead by vm.updateDownloadBytesRead.collectAsStateWithLifecycle()
    val updateDownloadTotalBytes by vm.updateDownloadTotalBytes.collectAsStateWithLifecycle()
    val updateBannerDismissed by vm.updateBannerDismissed.collectAsStateWithLifecycle()
    val pendingApkInstall by vm.pendingApkInstall.collectAsStateWithLifecycle()

    var currentDest by rememberSaveable { mutableStateOf(AppDestination.VPN) }
    var editingRule by remember { mutableStateOf<RoutingRule?>(null) }
    var showRuleEditor by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<TrustTunnelProfile?>(null) }
    var showProfileEditor by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var showGeneralSettings by remember { mutableStateOf(false) }
    var showLogSettings by remember { mutableStateOf(false) }
    var showChangelog by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    var pendingInstallFile by remember { mutableStateOf<File?>(null) }
    var pendingInstallRelease by remember { mutableStateOf<GitHubReleaseInfo?>(null) }
    var pendingPermissionHint by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val resources = LocalResources.current

    val installPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        val file = pendingInstallFile
        val rel = pendingInstallRelease
        if (file != null && file.exists() && AppUpdateManager.canInstallPackages(context)) {
            pendingPermissionHint = false
            pendingInstallFile = null
            pendingInstallRelease = null
            AppUpdateManager.launchApkInstaller(context, file).onFailure { err ->
                val msg = err.localizedMessage ?: err::class.java.simpleName
                vm.reportUpdateInstallError(resources.getString(R.string.update_err_install, msg), rel)
            }
        }
    }

    fun startApkInstallFlow(apkFile: File, release: GitHubReleaseInfo) {
        if (!AppUpdateManager.canInstallPackages(context)) {
            pendingInstallFile = apkFile
            pendingInstallRelease = release
            pendingPermissionHint = true
            runCatching {
                installPermissionLauncher.launch(AppUpdateManager.buildUnknownSourcesSettingsIntent(context))
            }.onFailure { err ->
                val msg = err.localizedMessage ?: err::class.java.simpleName
                vm.reportUpdateInstallError(resources.getString(R.string.update_err_install, msg), release)
            }
            return
        }
        pendingPermissionHint = false
        pendingInstallFile = null
        pendingInstallRelease = null
        AppUpdateManager.launchApkInstaller(context, apkFile).onFailure { err ->
            val msg = err.localizedMessage ?: err::class.java.simpleName
            vm.reportUpdateInstallError(resources.getString(R.string.update_err_install, msg), release)
        }
    }

    val vpnDeniedMsg = stringResource(R.string.snackbar_vpn_denied)
    val addServerMsg = stringResource(R.string.snackbar_add_server_first)

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            vm.startVpnConnection()
        } else {
            vm.requestSnackbar(vpnDeniedMsg)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        if (operatingMode == OperatingMode.LOCAL_PROXY) {
            vm.startLocalProxyConnection()
        } else {
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent != null) {
                vpnPermissionLauncher.launch(prepareIntent)
            } else {
                vm.startVpnConnection()
            }
        }
    }

    fun requestToggleConnection() {
        val isActive = connectionState is VpnConnectionState.Connected ||
            connectionState is VpnConnectionState.Connecting
        if (isActive) {
            vm.stopActiveConnection()
            return
        }
        if (profiles.isEmpty()) {
            vm.requestSnackbar(addServerMsg)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        if (operatingMode == OperatingMode.LOCAL_PROXY) {
            vm.startLocalProxyConnection()
        } else {
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent != null) {
                vpnPermissionLauncher.launch(prepareIntent)
            } else {
                vm.startVpnConnection()
            }
        }
    }

    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        vm.clearSnackbar()
    }

    LaunchedEffect(pendingDraft) {
        val draft = pendingDraft ?: return@LaunchedEffect
        editingRule = draft
        showRuleEditor = true
        vm.consumePendingRuleDraft()
    }

    LaunchedEffect(pendingApkInstall) {
        val (apkFile, release) = pendingApkInstall ?: return@LaunchedEffect
        vm.consumePendingApkInstall()
        startApkInstallFlow(apkFile, release)
    }

    if (currentDest != AppDestination.VPN) {
        BackHandler {
            currentDest = AppDestination.VPN
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        windowInsets = WindowInsets.navigationBars
                    ) {
                        primaryNavItems.forEach { item ->
                            val selected = currentDest == item.destination
                            val label = stringResource(item.labelRes)
                            NavigationBarItem(
                                selected = selected,
                                onClick = { currentDest = item.destination },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label, maxLines = 1) },
                                modifier = Modifier.testTag("nav_${item.destination.route}")
                            )
                        }
                        val moreSelected = currentDest == AppDestination.TESTER || currentDest == AppDestination.EXPORT
                        val moreLabel = stringResource(R.string.nav_more)
                        NavigationBarItem(
                            selected = moreSelected,
                            onClick = { showMoreMenu = true },
                            icon = {
                                Icon(
                                    imageVector = if (moreSelected) Icons.Rounded.MoreHoriz else Icons.Outlined.MoreHoriz,
                                    contentDescription = moreLabel
                                )
                            },
                            label = { Text(moreLabel, maxLines = 1) },
                            modifier = Modifier.testTag("nav_more")
                        )
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)
                    ) {
                        primaryNavItems.forEach { item ->
                            val selected = currentDest == item.destination
                            val label = stringResource(item.labelRes)
                            NavigationRailItem(
                                selected = selected,
                                onClick = { currentDest = item.destination },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("rail_${item.destination.route}")
                            )
                        }
                        val moreSelected = currentDest == AppDestination.TESTER || currentDest == AppDestination.EXPORT
                        val moreLabel = stringResource(R.string.nav_more)
                        NavigationRailItem(
                            selected = moreSelected,
                            onClick = { showMoreMenu = true },
                            icon = {
                                Icon(
                                    imageVector = if (moreSelected) Icons.Rounded.MoreHoriz else Icons.Outlined.MoreHoriz,
                                    contentDescription = moreLabel
                                )
                            },
                            label = { Text(moreLabel) },
                            modifier = Modifier.testTag("rail_more")
                        )
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    when (currentDest) {
                        AppDestination.VPN -> VpnScreen(
                            connectionState = connectionState,
                            trafficStats = trafficStats,
                            operatingMode = operatingMode,
                            proxyConfig = proxyConfig,
                            logSettings = logSettings,
                            appLanguage = appLanguage,
                            profiles = profiles,
                            probeResults = probeResults,
                            probingProfileId = probingProfileId,
                            liveLogs = liveLogs,
                            darkTheme = darkTheme,
                            onToggleTheme = vm::toggleTheme,
                            onSelectLanguage = vm::setAppLanguage,
                            onModeChange = vm::setOperatingMode,
                            onSaveProxyConfig = vm::saveProxyConfig,
                            onToggleVpn = ::requestToggleConnection,
                            onAddProfile = {
                                editingProfile = null
                                showProfileEditor = true
                            },
                            onEditProfile = {
                                editingProfile = it
                                showProfileEditor = true
                            },
                            onSelectProfile = vm::selectActiveProfile,
                            onDeleteProfile = vm::deleteProfile,
                            onProbeProfile = vm::probeProfile,
                            onImportDeepLink = vm::importDeepLink,
                            onOpenLogSettings = { showLogSettings = true },
                            onClearLogs = vm::clearLiveLogs,
                            onCreateRuleFromLog = vm::requestCreateRuleDraft,
                            onNotify = vm::requestSnackbar,
                            updateState = updateState,
                            updateDownloadBytesRead = updateDownloadBytesRead,
                            updateDownloadTotalBytes = updateDownloadTotalBytes,
                            updateBannerDismissed = updateBannerDismissed,
                            onDownloadUpdate = vm::startUpdateDownload,
                            onCancelUpdateDownload = vm::cancelUpdateDownload,
                            onInstallUpdate = ::startApkInstallFlow,
                            onOpenUpdateDetails = { showAbout = true },
                            onDismissUpdateBanner = vm::dismissUpdateBanner,
                            developerMode = developerMode,
                            extendedLogs = extendedLogs,
                            onExportLogs = vm::exportDiagnosticLogs
                        )

                        AppDestination.RULES -> RulesScreen(
                            rules = rules,
                            engineStats = engineStats,
                            domainStrategy = domainStrategy,
                            defaultAction = defaultAction,
                            darkTheme = darkTheme,
                            appLanguage = appLanguage,
                            onToggleTheme = vm::toggleTheme,
                            onSelectLanguage = vm::setAppLanguage,
                            onDomainStrategyChange = vm::setDomainStrategy,
                            onDefaultActionChange = vm::setDefaultAction,
                            onAddRule = {
                                editingRule = null
                                showRuleEditor = true
                            },
                            onEditRule = {
                                editingRule = it
                                showRuleEditor = true
                            },
                            onToggleRule = vm::toggleRuleEnabled,
                            onDeleteRule = vm::deleteRule,
                            onMoveRule = vm::moveRule,
                            onApplyPreset = vm::applyPreset,
                            onGoToAssets = { currentDest = AppDestination.ASSETS }
                        )

                        AppDestination.TESTER -> TesterScreen(
                            state = testerState,
                            domainStrategy = domainStrategy,
                            history = history,
                            onBack = { currentDest = AppDestination.VPN },
                            onInputChange = vm::updateTesterInput,
                            onPortChange = vm::updateTesterPort,
                            onProtocolChange = vm::updateTesterProtocol,
                            onDnsToggle = vm::updateTesterDns,
                            onRunTest = vm::runRouteTest,
                            onClearHistory = vm::clearHistory,
                            onCreateRuleFromQuery = vm::requestCreateRuleDraft
                        )

                        AppDestination.ASSETS -> AssetsScreen(
                            assetMetas = assetMetas,
                            geoIpCategories = geoIpCategories,
                            geoSiteCategories = geoSiteCategories,
                            selectedSourceId = selectedSourceId,
                            downloadState = downloadState,
                            autoUpdateGeoAssets = autoUpdateGeoAssets,
                            onAutoUpdateGeoAssetsChange = vm::setAutoUpdateGeoAssets,
                            onSelectSource = vm::selectSourcePreset,
                            onDownload = vm::downloadGeoAsset,
                            onImportLocal = vm::importGeoAsset,
                            onDeleteAsset = vm::deleteGeoAsset,
                            onCreateRuleFromCategory = vm::requestCreateRuleDraft
                        )

                        AppDestination.EXPORT -> ExportScreen(
                            rules = rules,
                            domainStrategy = domainStrategy,
                            defaultAction = defaultAction,
                            geoIpDb = geoIpDb,
                            geoSiteDb = geoSiteDb,
                            onBack = { currentDest = AppDestination.VPN },
                            onNotify = vm::requestSnackbar
                        )
                    }
                }
            }
        }

        if (showRuleEditor) {
            RuleEditorSheet(
                initialRule = editingRule,
                onDismiss = {
                    showRuleEditor = false
                    editingRule = null
                },
                onSave = { rule ->
                    vm.saveRule(rule)
                    showRuleEditor = false
                    editingRule = null
                }
            )
        }

        if (showProfileEditor) {
            ProfileEditorSheet(
                initialProfile = editingProfile,
                onDismiss = {
                    showProfileEditor = false
                    editingProfile = null
                },
                onSave = { profile ->
                    vm.saveProfile(profile)
                    showProfileEditor = false
                    editingProfile = null
                }
            )
        }

        if (showMoreMenu) {
            MoreMenuSheet(
                onDismiss = { showMoreMenu = false },
                onOpenSettings = { showGeneralSettings = true },
                onOpenTester = { currentDest = AppDestination.TESTER },
                onOpenExport = { currentDest = AppDestination.EXPORT },
                onOpenLogSettings = { showLogSettings = true },
                onOpenChangelog = { showChangelog = true },
                onOpenAbout = { showAbout = true }
            )
        }

        if (showGeneralSettings) {
            GeneralSettingsSheet(
                disableIpv6 = disableIpv6,
                vpnDnsSettings = vpnDnsSettings,
                operatingMode = operatingMode,
                appLanguage = appLanguage,
                darkTheme = darkTheme,
                autoCheckUpdates = autoCheckUpdates,
                autoUpdateGeoAssets = autoUpdateGeoAssets,
                developerMode = developerMode,
                extendedLogs = extendedLogs,
                updateChannel = updateChannel,
                onDisableIpv6Change = vm::setDisableIpv6,
                onVpnDnsSettingsChange = vm::updateVpnDnsSettings,
                onOperatingModeChange = vm::setOperatingMode,
                onSelectLanguage = vm::setAppLanguage,
                onToggleTheme = vm::toggleTheme,
                onAutoCheckUpdatesChange = vm::setAutoCheckUpdates,
                onAutoUpdateGeoAssetsChange = vm::setAutoUpdateGeoAssets,
                onExtendedLogsChange = vm::setExtendedLogs,
                onUpdateChannelChange = vm::setUpdateChannel,
                onExportLogs = vm::exportDiagnosticLogs,
                onClearDevLogs = vm::clearDevLogs,
                onDisableDeveloperMode = vm::disableDeveloperMode,
                onDismiss = { showGeneralSettings = false }
            )
        }

        if (showLogSettings) {
            LogSettingsSheet(
                currentSettings = logSettings,
                developerMode = developerMode,
                extendedLogs = extendedLogs,
                onExtendedLogsChange = vm::setExtendedLogs,
                onExportLogs = vm::exportDiagnosticLogs,
                onDismiss = { showLogSettings = false },
                onSave = { settings ->
                    vm.saveLogSettings(settings)
                    showLogSettings = false
                },
                onClearLogs = vm::clearLiveLogs
            )
        }

        if (showChangelog) {
            ChangelogSheet(
                includePrereleases = updateChannel == com.example.update.UpdateChannel.DEV,
                onDismiss = { showChangelog = false }
            )
        }

        if (showAbout) {
            AboutSheet(
                updateState = updateState,
                downloadBytesRead = updateDownloadBytesRead,
                downloadTotalBytes = updateDownloadTotalBytes,
                autoCheckUpdates = autoCheckUpdates,
                pendingPermissionHint = pendingPermissionHint,
                developerMode = developerMode,
                updateChannel = updateChannel,
                onAutoCheckUpdatesChange = vm::setAutoCheckUpdates,
                onCheckUpdate = { vm.checkForUpdates(force = true) },
                onDownloadUpdate = vm::startUpdateDownload,
                onCancelDownload = vm::cancelUpdateDownload,
                onInstallApk = ::startApkInstallFlow,
                onEnableDeveloperMode = vm::enableDeveloperMode,
                onNotify = vm::requestSnackbar,
                onDismiss = { showAbout = false }
            )
        }

        if (showMissingGeoPrompt) {
            MissingGeoAssetsDialog(
                initialSourceId = selectedSourceId,
                initialAutoUpdate = autoUpdateGeoAssets,
                downloadState = downloadState,
                onDownloadBoth = vm::downloadBothGeoAssets,
                onDismiss = vm::dismissMissingGeoPrompt
            )
        }
    }
}
