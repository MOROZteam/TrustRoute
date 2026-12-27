package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.AppLanguage
import com.example.R
import com.example.engine.RouteAction
import com.example.engine.RoutingRule
import com.example.ui.components.ActionBadge
import com.example.ui.components.ConsoleCard
import com.example.ui.components.LanguageMenuButton
import com.example.ui.components.MonoChip
import com.example.ui.components.QrScannerDialog
import com.example.ui.components.UpdateBannerPlate
import com.example.ui.components.displayRuleName
import com.example.ui.components.formatBytes
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalRouteColors
import com.example.update.AppUpdateState
import com.example.update.GitHubReleaseInfo
import com.example.vpn.EndpointProbeResult
import com.example.vpn.LiveConnectionLog
import com.example.vpn.LocalProxyConfig
import com.example.vpn.LogSettings
import com.example.vpn.OperatingMode
import com.example.vpn.QrCodeDecoder
import com.example.vpn.TrustTunnelDeepLink
import com.example.vpn.TrustTunnelProfile
import com.example.vpn.VpnConnectionState
import com.example.vpn.VpnRuntimeBus
import com.example.vpn.VpnTrafficStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun VpnScreen(
    connectionState: VpnConnectionState,
    trafficStats: VpnTrafficStats,
    operatingMode: OperatingMode,
    proxyConfig: LocalProxyConfig,
    logSettings: LogSettings,
    appLanguage: AppLanguage,
    profiles: List<TrustTunnelProfile>,
    probeResults: Map<Long, EndpointProbeResult>,
    probingProfileId: Long?,
    liveLogs: List<LiveConnectionLog>,
    darkTheme: Boolean,
    onToggleTheme: () -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit,
    onModeChange: (OperatingMode) -> Unit,
    onSaveProxyConfig: (LocalProxyConfig) -> Unit,
    onToggleVpn: () -> Unit,
    onAddProfile: () -> Unit,
    onEditProfile: (TrustTunnelProfile) -> Unit,
    onSelectProfile: (TrustTunnelProfile) -> Unit,
    onDeleteProfile: (TrustTunnelProfile) -> Unit,
    onProbeProfile: (TrustTunnelProfile) -> Unit,
    onImportDeepLink: (String) -> Unit,
    onOpenLogSettings: () -> Unit,
    onClearLogs: () -> Unit,
    onCreateRuleFromLog: (RoutingRule) -> Unit,
    onNotify: (String) -> Unit,
    updateState: AppUpdateState,
    updateDownloadBytesRead: Long,
    updateDownloadTotalBytes: Long,
    updateBannerDismissed: Boolean,
    onDownloadUpdate: (GitHubReleaseInfo) -> Unit,
    onCancelUpdateDownload: (GitHubReleaseInfo) -> Unit,
    onInstallUpdate: (File, GitHubReleaseInfo) -> Unit,
    onOpenUpdateDetails: () -> Unit,
    onDismissUpdateBanner: () -> Unit,
    developerMode: Boolean = false,
    extendedLogs: Boolean = false,
    onExportLogs: () -> Unit = {}
) {
    val routeColors = LocalRouteColors.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var showImportDialog by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }
    var showProxySettings by remember { mutableStateOf(false) }

    val qrInvalidTtMsg = stringResource(R.string.qr_scanner_invalid_tt)
    val qrNotFoundImageMsg = stringResource(R.string.qr_scanner_not_found_image)
    val qrImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = withContext(Dispatchers.Default) {
                runCatching { QrCodeDecoder.decodeFromUri(context, uri) }.getOrNull()
            }
            if (decoded == null) {
                onNotify(qrNotFoundImageMsg)
                return@launch
            }
            val ttLink = QrCodeDecoder.extractTtLink(decoded)
            if (ttLink != null) {
                showImportDialog = false
                onImportDeepLink(ttLink)
            } else {
                onNotify(qrInvalidTtMsg)
            }
        }
    }

    val isConnected = connectionState is VpnConnectionState.Connected
    val isConnecting = connectionState is VpnConnectionState.Connecting
    val heroAccent by animateColorAsState(
        targetValue = when (connectionState) {
            is VpnConnectionState.Connected -> routeColors.direct
            is VpnConnectionState.Connecting -> routeColors.warning
            is VpnConnectionState.Error -> routeColors.block
            is VpnConnectionState.Disconnected -> routeColors.proxy
        },
        label = "hero_accent"
    )

    val pulseRadius = if (isConnecting) {
        val pulse = rememberInfiniteTransition(label = "vpn_pulse")
        pulse.animateFloat(
            initialValue = 0.85f,
            targetValue = 1.15f,
            animationSpec = infiniteRepeatable(
                animation = tween(1800, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulse_r"
        ).value
    } else {
        1f
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(isConnected, lifecycleOwner) {
        if (!isConnected) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1000L)
            }
        }
    }

    val copiedEndpointTemplate = stringResource(R.string.proxy_endpoint_copied)
    val copiedTtTemplate = stringResource(R.string.snackbar_tt_copied)
    val unitMs = stringResource(R.string.unit_ms)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(heroAccent.copy(alpha = if (darkTheme) 0.18f else 0.10f), heroAccent.copy(alpha = 0f)),
                        center = Offset(size.width * 0.5f, 120.dp.toPx()),
                        radius = size.width * 0.65f * pulseRadius
                    ),
                    center = Offset(size.width * 0.5f, 120.dp.toPx()),
                    radius = size.width * 0.65f * pulseRadius
                )
            },
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Header (+ unobtrusive update banner with zero gap when hidden)
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.vpn_header_title),
                            style = MaterialTheme.typography.headlineMedium
                        )
                        Text(
                            text = stringResource(
                                if (operatingMode == OperatingMode.VPN) R.string.vpn_header_subtitle_vpn
                                else R.string.vpn_header_subtitle_proxy
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LanguageMenuButton(
                            currentLanguage = appLanguage,
                            onSelectLanguage = onSelectLanguage,
                            modifier = Modifier.testTag("language_menu_button")
                        )
                        IconButton(onClick = onToggleTheme) {
                            Icon(
                                if (darkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                                contentDescription = stringResource(R.string.cd_toggle_theme)
                            )
                        }
                    }
                }
                UpdateBannerPlate(
                    state = updateState,
                    downloadBytesRead = updateDownloadBytesRead,
                    downloadTotalBytes = updateDownloadTotalBytes,
                    dismissed = updateBannerDismissed,
                    onDownload = onDownloadUpdate,
                    onCancelDownload = onCancelUpdateDownload,
                    onInstall = onInstallUpdate,
                    onOpenDetails = onOpenUpdateDetails,
                    onDismiss = onDismissUpdateBanner
                )
            }
        }

        // Hero Power Toggle Card + Mode Selector
        item {
            ConsoleCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp),
                borderColor = heroAccent.copy(alpha = 0.4f)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 18.dp, horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Operating Mode Selector (VPN vs Local Proxy)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(12.dp))
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        ModeSegmentButton(
                            label = stringResource(R.string.mode_vpn),
                            icon = Icons.Rounded.Shield,
                            selected = operatingMode == OperatingMode.VPN,
                            accent = routeColors.proxy,
                            onClick = { onModeChange(OperatingMode.VPN) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mode_vpn_button")
                        )
                        ModeSegmentButton(
                            label = stringResource(R.string.mode_local_proxy),
                            icon = Icons.Rounded.Hub,
                            selected = operatingMode == OperatingMode.LOCAL_PROXY,
                            accent = routeColors.proxy,
                            onClick = { onModeChange(OperatingMode.LOCAL_PROXY) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mode_proxy_button")
                        )
                    }

                    Spacer(modifier = Modifier.height(18.dp))

                    Box(
                        modifier = Modifier
                            .size(116.dp)
                            .clip(CircleShape)
                            .background(heroAccent.copy(alpha = 0.14f))
                            .clickable(onClick = onToggleVpn)
                            .testTag("vpn_power_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = heroAccent.copy(alpha = if (isConnected) 0.28f else 0.2f),
                            border = BorderStroke(2.dp, heroAccent),
                            modifier = Modifier.size(90.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (isConnecting) {
                                    CircularProgressIndicator(
                                        color = heroAccent,
                                        strokeWidth = 3.dp,
                                        modifier = Modifier.size(36.dp)
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.PowerSettingsNew,
                                        contentDescription = stringResource(
                                            if (isConnected) R.string.cd_power_disconnect else R.string.cd_power_connect
                                        ),
                                        tint = heroAccent,
                                        modifier = Modifier.size(42.dp)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    val statusTitle = when (connectionState) {
                        is VpnConnectionState.Disconnected -> stringResource(R.string.status_disconnected)
                        is VpnConnectionState.Connecting -> stringResource(R.string.status_connecting)
                        is VpnConnectionState.Connected -> stringResource(
                            R.string.status_connected_uptime,
                            formatUptime(nowMs - connectionState.connectedSinceMs)
                        )
                        is VpnConnectionState.Error -> stringResource(R.string.status_error)
                    }
                    Text(
                        text = statusTitle,
                        style = MaterialTheme.typography.titleLarge,
                        color = heroAccent
                    )

                    val statusSubtitle = when (connectionState) {
                        is VpnConnectionState.Disconnected -> {
                            val active = profiles.firstOrNull { it.isActive } ?: profiles.firstOrNull()
                            if (active != null) {
                                stringResource(
                                    R.string.status_server_line,
                                    active.name,
                                    active.effectiveHost,
                                    active.effectivePort
                                )
                            } else {
                                stringResource(R.string.status_no_servers)
                            }
                        }
                        is VpnConnectionState.Connecting -> connectionState.profileName
                        is VpnConnectionState.Connected -> "${connectionState.profileName} · ${connectionState.endpoint}"
                        is VpnConnectionState.Error -> connectionState.message
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = statusSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    // Local Proxy Endpoints & Settings Row
                    AnimatedVisibility(visible = operatingMode == OperatingMode.LOCAL_PROXY) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ProxyEndpointChip(
                                    scheme = "SOCKS5",
                                    endpoint = proxyConfig.socksEndpoint,
                                    accent = routeColors.direct,
                                    onClick = {
                                        val uri = "socks5://${proxyConfig.socksEndpoint}"
                                        clipboard.setText(AnnotatedString(uri))
                                        onNotify(copiedEndpointTemplate.format(uri))
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                                ProxyEndpointChip(
                                    scheme = "HTTP",
                                    endpoint = proxyConfig.httpEndpoint,
                                    accent = routeColors.proxy,
                                    onClick = {
                                        val uri = "http://${proxyConfig.httpEndpoint}"
                                        clipboard.setText(AnnotatedString(uri))
                                        onNotify(copiedEndpointTemplate.format(uri))
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { showProxySettings = true },
                                    modifier = Modifier.testTag("proxy_settings_button")
                                ) {
                                    Icon(
                                        Icons.Rounded.Settings,
                                        contentDescription = stringResource(R.string.proxy_cd_settings)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // Live Traffic & Routing Counters
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatPill("↑ TX", formatBytes(trafficStats.txBytes), MaterialTheme.colorScheme.onSurface, Modifier.weight(1f))
                        StatPill("↓ RX", formatBytes(trafficStats.rxBytes), MaterialTheme.colorScheme.onSurface, Modifier.weight(1f))
                    }
                    AnimatedVisibility(visible = isConnected) {
                        val ctx = androidx.compose.ui.platform.LocalContext.current
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SpeedStatPill(
                                label = stringResource(R.string.speed_proxy_label),
                                download = VpnRuntimeBus.formatSpeed(ctx, trafficStats.proxyRxSpeed),
                                upload = VpnRuntimeBus.formatSpeed(ctx, trafficStats.proxyTxSpeed),
                                accent = routeColors.proxy,
                                modifier = Modifier.weight(1f)
                            )
                            SpeedStatPill(
                                label = stringResource(R.string.speed_direct_label),
                                download = VpnRuntimeBus.formatSpeed(ctx, trafficStats.directRxSpeed),
                                upload = VpnRuntimeBus.formatSpeed(ctx, trafficStats.directTxSpeed),
                                accent = routeColors.direct,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatPill("PROXY", "${trafficStats.proxiedFlows}", routeColors.proxy, Modifier.weight(1f))
                        StatPill("DIRECT", "${trafficStats.directFlows}", routeColors.direct, Modifier.weight(1f))
                        StatPill("BLOCK", "${trafficStats.blockedFlows}", routeColors.block, Modifier.weight(1f))
                    }
                }
            }
        }

        // Servers Header + Actions
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    stringResource(R.string.servers_count, profiles.size),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { showQrScanner = true },
                        modifier = Modifier.testTag("scan_qr_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.QrCodeScanner,
                            contentDescription = stringResource(R.string.cd_scan_qr),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    OutlinedButton(
                        onClick = { showImportDialog = true },
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.testTag("import_tt_button")
                    ) {
                        Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("tt://", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onAddProfile,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.testTag("add_profile_button")
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(3.dp))
                        Text(stringResource(R.string.action_add), maxLines = 1)
                    }
                }
            }
        }

        if (profiles.isEmpty()) {
            item {
                ConsoleCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Rounded.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(36.dp)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.no_servers_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            stringResource(R.string.no_servers_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(profiles, key = { "profile_${it.id}" }) { profile ->
                val probe = probeResults[profile.id]
                val isProbing = probingProfileId == profile.id
                ServerProfileCard(
                    profile = profile,
                    probe = probe,
                    isProbing = isProbing,
                    unitMs = unitMs,
                    onSelect = { onSelectProfile(profile) },
                    onProbe = { onProbeProfile(profile) },
                    onEdit = { onEditProfile(profile) },
                    onCopyLink = {
                        val link = TrustTunnelDeepLink.encode(profile)
                        clipboard.setText(AnnotatedString(link))
                        onNotify(copiedTtTemplate.format(profile.name))
                    },
                    onDelete = { onDeleteProfile(profile) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                )
            }
        }

        // Live Connection Logs
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    stringResource(R.string.live_logs_count, liveLogs.size),
                    style = MaterialTheme.typography.titleLarge
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onOpenLogSettings,
                        modifier = Modifier.testTag("log_settings_button")
                    ) {
                        Icon(
                            Icons.Rounded.Tune,
                            contentDescription = stringResource(R.string.cd_log_settings)
                        )
                    }
                    if (liveLogs.isNotEmpty() || (developerMode && extendedLogs)) {
                        IconButton(
                            onClick = onExportLogs,
                            modifier = Modifier.testTag("export_logs_button")
                        ) {
                            Icon(
                                Icons.Rounded.Share,
                                contentDescription = stringResource(R.string.cd_export_logs)
                            )
                        }
                    }
                    if (liveLogs.isNotEmpty()) {
                        IconButton(onClick = onClearLogs) {
                            Icon(
                                Icons.Rounded.DeleteSweep,
                                contentDescription = stringResource(R.string.cd_clear_logs)
                            )
                        }
                    }
                }
            }
        }

        if (liveLogs.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        stringResource(
                            if (logSettings.enabled) R.string.live_logs_empty
                            else R.string.logs_disabled_hint
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(liveLogs, key = { "log_${it.id}" }) { log ->
                ConsoleCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "${log.targetHost}:${log.dstPort}",
                                    style = MaterialTheme.typography.labelLarge.copy(fontFamily = JetBrainsMonoFamily),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (log.sniDetected) {
                                    Spacer(modifier = Modifier.width(6.dp))
                                    MonoChip(text = "SNI", tint = routeColors.proxy)
                                }
                            }
                            val formattedRule = if (log.matchedRule.endsWith(" (_udp2)")) {
                                val base = log.matchedRule.removeSuffix(" (_udp2)")
                                "${displayRuleName(base)} (_udp2)"
                            } else {
                                displayRuleName(log.matchedRule)
                            }
                            Text(
                                text = "${log.protocol.label} · $formattedRule",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (log.matchedRule.startsWith("ERR")) routeColors.block else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        ActionBadge(log.action, compact = true)
                        IconButton(
                            onClick = {
                                val matcher = if (log.targetHost.any { it.isLetter() }) "domain:${log.targetHost}"
                                else "${log.dstIp}/32"
                                onCreateRuleFromLog(
                                    RoutingRule(
                                        name = log.targetHost,
                                        matchers = listOf(matcher),
                                        action = if (log.action == RouteAction.PROXY) RouteAction.DIRECT else RouteAction.PROXY
                                    )
                                )
                            }
                        ) {
                            Icon(
                                Icons.Rounded.AddCircleOutline,
                                contentDescription = stringResource(R.string.cd_create_rule_from_log),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }

    if (showImportDialog) {
        var linkText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text(stringResource(R.string.import_tt_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = linkText,
                        onValueChange = { linkText = it },
                        label = { Text(stringResource(R.string.import_tt_label)) },
                        placeholder = { Text("tt://?...") },
                        textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 12.sp),
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                showImportDialog = false
                                showQrScanner = true
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("dialog_scan_qr_button")
                        ) {
                            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.qr_scanner_scan_button),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                qrImagePicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("dialog_pick_qr_image_button")
                        ) {
                            Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.qr_scanner_pick_image),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (linkText.isNotBlank()) {
                            onImportDeepLink(linkText.trim())
                        }
                        showImportDialog = false
                    }
                ) {
                    Text(stringResource(R.string.action_import))
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showQrScanner) {
        QrScannerDialog(
            onQrScanned = { ttLink ->
                showQrScanner = false
                onImportDeepLink(ttLink)
            },
            onDismiss = { showQrScanner = false }
        )
    }

    if (showProxySettings) {
        var socksText by remember(proxyConfig) { mutableStateOf(proxyConfig.socksPort.toString()) }
        var httpText by remember(proxyConfig) { mutableStateOf(proxyConfig.httpPort.toString()) }
        var allowLan by remember(proxyConfig) { mutableStateOf(proxyConfig.allowLan) }
        var errorText by remember { mutableStateOf<String?>(null) }
        val invalidPortsError = stringResource(R.string.proxy_error_ports)

        AlertDialog(
            onDismissRequest = { showProxySettings = false },
            title = { Text(stringResource(R.string.proxy_settings_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = socksText,
                        onValueChange = {
                            socksText = it.filter(Char::isDigit).take(5)
                            errorText = null
                        },
                        label = { Text(stringResource(R.string.proxy_socks_port)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 13.sp),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = httpText,
                        onValueChange = {
                            httpText = it.filter(Char::isDigit).take(5)
                            errorText = null
                        },
                        label = { Text(stringResource(R.string.proxy_http_port)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 13.sp),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.proxy_allow_lan),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                stringResource(R.string.proxy_allow_lan_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(checked = allowLan, onCheckedChange = { allowLan = it })
                    }
                    if (errorText != null) {
                        Text(
                            text = errorText!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val sp = socksText.toIntOrNull()
                        val hp = httpText.toIntOrNull()
                        if (sp == null || hp == null || sp !in 1024..65535 || hp !in 1024..65535 || sp == hp) {
                            errorText = invalidPortsError
                            return@TextButton
                        }
                        onSaveProxyConfig(LocalProxyConfig(sp, hp, allowLan))
                        showProxySettings = false
                    }
                ) {
                    Text(stringResource(R.string.action_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showProxySettings = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun ModeSegmentButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(9.dp),
        color = if (selected) accent.copy(alpha = 0.18f) else Color.Transparent,
        border = if (selected) BorderStroke(1.dp, accent.copy(alpha = 0.5f)) else null,
        modifier = modifier.height(48.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ProxyEndpointChip(
    scheme: String,
    endpoint: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = scheme,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = JetBrainsMonoFamily,
                        fontWeight = FontWeight.Bold
                    ),
                    color = accent
                )
                Text(
                    text = endpoint,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                Icons.Rounded.ContentCopy,
                contentDescription = stringResource(R.string.proxy_cd_copy),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

@Composable
private fun StatPill(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold
                ),
                color = valueColor,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun SpeedStatPill(
    label: String,
    download: String,
    upload: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold
                ),
                color = accent
            )
            Spacer(modifier = Modifier.height(3.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
            ) {
                Text(
                    text = "↓ $download",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                    color = accent,
                    maxLines = 1
                )
                Text(
                    text = "↑ $upload",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun ServerProfileCard(
    profile: TrustTunnelProfile,
    probe: EndpointProbeResult?,
    isProbing: Boolean,
    unitMs: String,
    onSelect: () -> Unit,
    onProbe: () -> Unit,
    onEdit: () -> Unit,
    onCopyLink: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val routeColors = LocalRouteColors.current
    ConsoleCard(
        modifier = modifier.clickable(onClick = onSelect),
        borderColor = if (profile.isActive) routeColors.proxy.copy(alpha = 0.65f) else routeColors.borderSubtle
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (profile.isActive) {
                    Icon(
                        Icons.Rounded.CheckCircle,
                        contentDescription = stringResource(R.string.cd_active_server),
                        tint = routeColors.proxy,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${profile.effectiveHost}:${profile.effectivePort}" +
                            if (profile.customSni.isNotBlank()) " · SNI ${profile.customSni}" else "",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (profile.certificateDerBase64.isNotBlank()) {
                        MonoChip(
                            text = "PIN",
                            tint = routeColors.direct,
                            background = routeColors.directContainer
                        )
                    } else if (profile.skipVerification) {
                        MonoChip(
                            text = "NO-TLS",
                            tint = routeColors.warning
                        )
                    }
                    if (probe != null) {
                        MonoChip(
                            text = if (probe.success) "${probe.rttMs} $unitMs" else stringResource(R.string.badge_error_short),
                            tint = if (probe.success) routeColors.direct else routeColors.block,
                            background = if (probe.success) routeColors.directContainer else routeColors.blockContainer
                        )
                    }
                }
                Spacer(modifier = Modifier.width(6.dp))
            }

            if (probe != null && (probe.tlsInfo.isNotBlank() || probe.error != null)) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (probe.success) probe.tlsInfo else (probe.error ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (probe.success) MaterialTheme.colorScheme.onSurfaceVariant else routeColors.block,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onProbe, enabled = !isProbing) {
                    if (isProbing) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    } else {
                        Icon(
                            Icons.Rounded.NetworkCheck,
                            contentDescription = stringResource(R.string.cd_probe_server),
                            tint = routeColors.direct,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                IconButton(onClick = onCopyLink) {
                    Icon(
                        Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.cd_copy_tt_link),
                        modifier = Modifier.size(19.dp)
                    )
                }
                IconButton(onClick = onEdit) {
                    Icon(
                        Icons.Rounded.Edit,
                        contentDescription = stringResource(R.string.cd_edit_server),
                        modifier = Modifier.size(19.dp)
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = stringResource(R.string.cd_delete_server),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

private fun formatUptime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
