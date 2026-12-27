package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.AppLanguage
import com.example.R
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalRouteColors
import com.example.update.UpdateChannel
import com.example.vpn.LogLevel
import com.example.vpn.LogSettings
import com.example.vpn.OperatingMode
import com.example.vpn.VpnDnsMode
import com.example.vpn.VpnDnsSettings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreMenuSheet(
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTester: () -> Unit,
    onOpenExport: () -> Unit,
    onOpenLogSettings: () -> Unit,
    onOpenChangelog: () -> Unit,
    onOpenAbout: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val routeColors = LocalRouteColors.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.more_menu_title),
                    style = MaterialTheme.typography.headlineSmall
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close))
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            MoreMenuRow(
                icon = Icons.Rounded.Radar,
                title = stringResource(R.string.tester_title),
                subtitle = stringResource(R.string.more_tester_subtitle),
                accent = routeColors.proxy,
                onClick = {
                    onDismiss()
                    onOpenTester()
                },
                modifier = Modifier.testTag("more_item_tester")
            )

            Spacer(modifier = Modifier.height(10.dp))

            MoreMenuRow(
                icon = Icons.Rounded.Code,
                title = stringResource(R.string.export_title),
                subtitle = stringResource(R.string.more_export_subtitle),
                accent = routeColors.direct,
                onClick = {
                    onDismiss()
                    onOpenExport()
                },
                modifier = Modifier.testTag("more_item_export")
            )

            Spacer(modifier = Modifier.height(10.dp))

            MoreMenuRow(
                icon = Icons.Rounded.Settings,
                title = stringResource(R.string.more_settings_title),
                subtitle = stringResource(R.string.more_settings_subtitle),
                accent = MaterialTheme.colorScheme.primary,
                onClick = {
                    onDismiss()
                    onOpenSettings()
                },
                modifier = Modifier.testTag("more_item_settings")
            )

            Spacer(modifier = Modifier.height(10.dp))

            MoreMenuRow(
                icon = Icons.Rounded.Tune,
                title = stringResource(R.string.more_logs_title),
                subtitle = stringResource(R.string.more_logs_subtitle),
                accent = routeColors.proxy,
                onClick = {
                    onDismiss()
                    onOpenLogSettings()
                },
                modifier = Modifier.testTag("more_item_logs")
            )

            Spacer(modifier = Modifier.height(10.dp))

            MoreMenuRow(
                icon = Icons.Rounded.History,
                title = stringResource(R.string.more_changelog_title),
                subtitle = stringResource(R.string.more_changelog_subtitle),
                accent = MaterialTheme.colorScheme.primary,
                onClick = {
                    onDismiss()
                    onOpenChangelog()
                },
                modifier = Modifier.testTag("more_item_changelog")
            )

            Spacer(modifier = Modifier.height(10.dp))

            MoreMenuRow(
                icon = Icons.Rounded.Info,
                title = stringResource(R.string.more_about_title),
                subtitle = stringResource(R.string.more_about_subtitle),
                accent = routeColors.direct,
                onClick = {
                    onDismiss()
                    onOpenAbout()
                },
                modifier = Modifier.testTag("more_item_about")
            )

            Spacer(modifier = Modifier.height(22.dp))
        }
    }
}

@Composable
private fun MoreMenuRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, LocalRouteColors.current.borderSubtle),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = accent.copy(alpha = 0.14f),
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = accent,
                    modifier = Modifier.padding(9.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogSettingsSheet(
    currentSettings: LogSettings,
    developerMode: Boolean = false,
    extendedLogs: Boolean = false,
    onExtendedLogsChange: (Boolean) -> Unit = {},
    onExportLogs: () -> Unit = {},
    onDismiss: () -> Unit,
    onSave: (LogSettings) -> Unit,
    onClearLogs: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var enabled by remember(currentSettings) { mutableStateOf(currentSettings.enabled) }
    var level by remember(currentSettings) { mutableStateOf(currentSettings.level) }
    var logDns by remember(currentSettings) { mutableStateOf(currentSettings.logDns) }
    var maxEntries by remember(currentSettings) { mutableIntStateOf(currentSettings.maxEntries) }
    var showSpeedInNotification by remember(currentSettings) { mutableStateOf(currentSettings.showSpeedInNotification) }

    val bufferChoices = listOf(100, 250, 500, 1000)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.logs_settings_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close))
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Enable live log
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.logs_enabled_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.logs_enabled_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                    modifier = Modifier.testTag("log_enabled_switch")
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Log level selector
            Text(stringResource(R.string.logs_level_label), style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = level == LogLevel.ALL,
                    onClick = { level = LogLevel.ALL },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.logs_level_all)) },
                    modifier = Modifier.testTag("log_level_all_chip")
                )
                FilterChip(
                    selected = level == LogLevel.PROXY_ONLY,
                    onClick = { level = LogLevel.PROXY_ONLY },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.logs_level_proxy)) },
                    modifier = Modifier.testTag("log_level_proxy_chip")
                )
                FilterChip(
                    selected = level == LogLevel.ERRORS_ONLY,
                    onClick = { level = LogLevel.ERRORS_ONLY },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.logs_level_errors)) },
                    modifier = Modifier.testTag("log_level_errors_chip")
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Log DNS queries
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.logs_dns_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.logs_dns_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = logDns,
                    onCheckedChange = { logDns = it },
                    enabled = enabled,
                    modifier = Modifier.testTag("log_dns_switch")
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Max entries selector
            Text(stringResource(R.string.logs_max_entries_label), style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                bufferChoices.forEach { count ->
                    FilterChip(
                        selected = maxEntries == count,
                        onClick = { maxEntries = count },
                        label = {
                            Text(
                                text = count.toString(),
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFamily)
                            )
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = LocalRouteColors.current.borderSubtle.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(12.dp))

            // Live speed in notification bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.logs_notif_speed_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.logs_notif_speed_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = showSpeedInNotification,
                    onCheckedChange = { showSpeedInNotification = it },
                    modifier = Modifier.testTag("notif_speed_switch")
                )
            }

            if (developerMode) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.dev_extended_logs_title),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            stringResource(R.string.dev_extended_logs_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = extendedLogs,
                        onCheckedChange = onExtendedLogsChange,
                        modifier = Modifier.testTag("log_settings_extended_switch")
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            OutlinedButton(
                onClick = onExportLogs,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("export_logs_settings_button")
            ) {
                Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.dev_export_logs_button))
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedButton(
                onClick = onClearLogs,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("clear_logs_settings_button")
            ) {
                Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.logs_clear_button))
            }

            Spacer(modifier = Modifier.height(10.dp))

            Button(
                onClick = {
                    onSave(
                        LogSettings(
                            enabled = enabled,
                            level = level,
                            logDns = logDns,
                            maxEntries = maxEntries,
                            showSpeedInNotification = showSpeedInNotification
                        )
                    )
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("save_log_settings_button")
            ) {
                Text(stringResource(R.string.action_save), style = MaterialTheme.typography.labelLarge)
            }

            Spacer(modifier = Modifier.height(22.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GeneralSettingsSheet(
    disableIpv6: Boolean,
    vpnDnsSettings: VpnDnsSettings,
    operatingMode: OperatingMode,
    appLanguage: AppLanguage,
    darkTheme: Boolean,
    autoCheckUpdates: Boolean,
    autoUpdateGeoAssets: Boolean,
    developerMode: Boolean = false,
    extendedLogs: Boolean = false,
    updateChannel: UpdateChannel = UpdateChannel.STABLE,
    onDisableIpv6Change: (Boolean) -> Unit,
    onVpnDnsSettingsChange: (VpnDnsSettings) -> Unit,
    onOperatingModeChange: (OperatingMode) -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit,
    onToggleTheme: () -> Unit,
    onAutoCheckUpdatesChange: (Boolean) -> Unit,
    onAutoUpdateGeoAssetsChange: (Boolean) -> Unit,
    onExtendedLogsChange: (Boolean) -> Unit = {},
    onUpdateChannelChange: (UpdateChannel) -> Unit = {},
    onExportLogs: () -> Unit = {},
    onClearDevLogs: () -> Unit = {},
    onDisableDeveloperMode: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var customDnsText by remember(vpnDnsSettings.customDnsServer) {
        mutableStateOf(vpnDnsSettings.customDnsServer)
    }
    val customDnsTrimmed = customDnsText.trim()
    val customDnsError = customDnsTrimmed.isNotEmpty() && !VpnDnsSettings.isValidIpLiteral(customDnsTrimmed)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close))
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Network section
            Text(
                text = stringResource(R.string.settings_section_network),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_disable_ipv6_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = stringResource(R.string.settings_disable_ipv6_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = disableIpv6,
                    onCheckedChange = onDisableIpv6Change,
                    modifier = Modifier.testTag("disable_ipv6_switch")
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = LocalRouteColors.current.borderSubtle.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(12.dp))

            // VPN DNS & Sniffing section
            Text(
                text = stringResource(R.string.settings_section_vpn_dns),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.settings_dns_mode_label),
                style = MaterialTheme.typography.titleSmall
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = vpnDnsSettings.dnsMode == VpnDnsMode.AUTO,
                    onClick = { onVpnDnsSettingsChange(vpnDnsSettings.copy(dnsMode = VpnDnsMode.AUTO)) },
                    label = { Text(stringResource(R.string.settings_dns_mode_auto)) },
                    modifier = Modifier.testTag("settings_dns_mode_auto_chip")
                )
                FilterChip(
                    selected = vpnDnsSettings.dnsMode == VpnDnsMode.TUNNEL_ONLY,
                    onClick = { onVpnDnsSettingsChange(vpnDnsSettings.copy(dnsMode = VpnDnsMode.TUNNEL_ONLY)) },
                    label = { Text(stringResource(R.string.settings_dns_mode_tunnel)) },
                    modifier = Modifier.testTag("settings_dns_mode_tunnel_chip")
                )
                FilterChip(
                    selected = vpnDnsSettings.dnsMode == VpnDnsMode.DIRECT_FIRST,
                    onClick = { onVpnDnsSettingsChange(vpnDnsSettings.copy(dnsMode = VpnDnsMode.DIRECT_FIRST)) },
                    label = { Text(stringResource(R.string.settings_dns_mode_direct)) },
                    modifier = Modifier.testTag("settings_dns_mode_direct_chip")
                )
                FilterChip(
                    selected = vpnDnsSettings.dnsMode == VpnDnsMode.OFF,
                    onClick = { onVpnDnsSettingsChange(vpnDnsSettings.copy(dnsMode = VpnDnsMode.OFF)) },
                    label = { Text(stringResource(R.string.settings_dns_mode_off)) },
                    modifier = Modifier.testTag("settings_dns_mode_off_chip")
                )
            }
            Text(
                text = when (vpnDnsSettings.dnsMode) {
                    VpnDnsMode.AUTO -> stringResource(R.string.settings_dns_mode_auto_hint)
                    VpnDnsMode.TUNNEL_ONLY -> stringResource(R.string.settings_dns_mode_tunnel_hint)
                    VpnDnsMode.DIRECT_FIRST -> stringResource(R.string.settings_dns_mode_direct_hint)
                    VpnDnsMode.OFF -> stringResource(R.string.settings_dns_mode_off_hint)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val dnsOverrideEnabled = vpnDnsSettings.dnsMode != VpnDnsMode.OFF
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.settings_dns_server_label),
                style = MaterialTheme.typography.titleSmall
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = vpnDnsSettings.customDnsServer.isBlank(),
                    enabled = dnsOverrideEnabled,
                    onClick = {
                        customDnsText = ""
                        onVpnDnsSettingsChange(vpnDnsSettings.copy(customDnsServer = ""))
                    },
                    label = { Text(stringResource(R.string.settings_dns_preset_profile)) },
                    modifier = Modifier.testTag("settings_dns_preset_profile_chip")
                )
                VpnDnsSettings.PRESET_SERVERS.forEach { preset ->
                    FilterChip(
                        selected = vpnDnsSettings.customDnsServer == preset,
                        enabled = dnsOverrideEnabled,
                        onClick = {
                            customDnsText = preset
                            onVpnDnsSettingsChange(vpnDnsSettings.copy(customDnsServer = preset))
                        },
                        label = { Text(preset, fontFamily = JetBrainsMonoFamily) },
                        modifier = Modifier.testTag("settings_dns_preset_${preset.replace('.', '_')}_chip")
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = customDnsText,
                onValueChange = { input ->
                    customDnsText = input
                    val trimmed = input.trim()
                    if (trimmed.isEmpty() || VpnDnsSettings.isValidIpLiteral(trimmed)) {
                        onVpnDnsSettingsChange(vpnDnsSettings.copy(customDnsServer = trimmed))
                    }
                },
                enabled = dnsOverrideEnabled,
                singleLine = true,
                isError = dnsOverrideEnabled && customDnsError,
                label = { Text(stringResource(R.string.settings_dns_custom_label)) },
                placeholder = { Text(stringResource(R.string.settings_dns_custom_placeholder)) },
                supportingText = {
                    Text(
                        text = if (dnsOverrideEnabled && customDnsError) {
                            stringResource(R.string.settings_dns_custom_error)
                        } else {
                            stringResource(R.string.settings_dns_reconnect_hint)
                        }
                    )
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_dns_custom_input")
            )

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_sniffing_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = stringResource(R.string.settings_sniffing_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = vpnDnsSettings.sniffingEnabled,
                    onCheckedChange = { onVpnDnsSettingsChange(vpnDnsSettings.copy(sniffingEnabled = it)) },
                    modifier = Modifier.testTag("vpn_sniffing_switch")
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_resolve_server_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = stringResource(R.string.settings_resolve_server_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = vpnDnsSettings.resolveViaServer,
                    onCheckedChange = { onVpnDnsSettingsChange(vpnDnsSettings.copy(resolveViaServer = it)) },
                    modifier = Modifier.testTag("vpn_resolve_server_switch")
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = LocalRouteColors.current.borderSubtle.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(12.dp))

            // Operating mode section
            Text(
                text = stringResource(R.string.settings_section_mode),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = operatingMode == OperatingMode.VPN,
                    onClick = { onOperatingModeChange(OperatingMode.VPN) },
                    label = { Text(stringResource(R.string.mode_vpn)) },
                    modifier = Modifier.testTag("settings_mode_vpn_chip")
                )
                FilterChip(
                    selected = operatingMode == OperatingMode.LOCAL_PROXY,
                    onClick = { onOperatingModeChange(OperatingMode.LOCAL_PROXY) },
                    label = { Text(stringResource(R.string.mode_local_proxy)) },
                    modifier = Modifier.testTag("settings_mode_proxy_chip")
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = LocalRouteColors.current.borderSubtle.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(12.dp))

            // Appearance section
            Text(
                text = stringResource(R.string.settings_section_appearance),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.settings_language_label),
                style = MaterialTheme.typography.titleSmall
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = appLanguage == AppLanguage.SYSTEM,
                    onClick = { onSelectLanguage(AppLanguage.SYSTEM) },
                    label = { Text(stringResource(R.string.lang_system)) },
                    modifier = Modifier.testTag("settings_lang_system_chip")
                )
                FilterChip(
                    selected = appLanguage == AppLanguage.EN,
                    onClick = { onSelectLanguage(AppLanguage.EN) },
                    label = { Text(stringResource(R.string.lang_en)) },
                    modifier = Modifier.testTag("settings_lang_en_chip")
                )
                FilterChip(
                    selected = appLanguage == AppLanguage.RU,
                    onClick = { onSelectLanguage(AppLanguage.RU) },
                    label = { Text(stringResource(R.string.lang_ru)) },
                    modifier = Modifier.testTag("settings_lang_ru_chip")
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_dark_theme_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = stringResource(R.string.settings_dark_theme_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = darkTheme,
                    onCheckedChange = { onToggleTheme() },
                    modifier = Modifier.testTag("settings_dark_theme_switch")
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = LocalRouteColors.current.borderSubtle.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(12.dp))

            // Updates section
            Text(
                text = stringResource(R.string.settings_section_updates),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_auto_update_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = stringResource(R.string.settings_auto_update_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = autoCheckUpdates,
                    onCheckedChange = onAutoCheckUpdatesChange,
                    modifier = Modifier.testTag("settings_auto_update_switch")
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.geo_auto_update_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = stringResource(R.string.geo_auto_update_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = autoUpdateGeoAssets,
                    onCheckedChange = onAutoUpdateGeoAssetsChange,
                    modifier = Modifier.testTag("settings_geo_auto_update_switch")
                )
            }

            if (developerMode) {
                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider(color = LocalRouteColors.current.borderSubtle.copy(alpha = 0.5f))
                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = stringResource(R.string.settings_section_developer),
                    style = MaterialTheme.typography.labelLarge,
                    color = LocalRouteColors.current.proxy
                )
                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = stringResource(R.string.settings_update_channel_label),
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = updateChannel == UpdateChannel.STABLE,
                        onClick = { onUpdateChannelChange(UpdateChannel.STABLE) },
                        label = { Text(stringResource(R.string.update_channel_stable)) },
                        modifier = Modifier.testTag("settings_channel_stable_chip")
                    )
                    FilterChip(
                        selected = updateChannel == UpdateChannel.DEV,
                        onClick = { onUpdateChannelChange(UpdateChannel.DEV) },
                        label = { Text(stringResource(R.string.update_channel_dev)) },
                        modifier = Modifier.testTag("settings_channel_dev_chip")
                    )
                }
                Text(
                    text = stringResource(
                        if (updateChannel == UpdateChannel.DEV) R.string.update_channel_dev_hint
                        else R.string.update_channel_stable_hint
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.dev_extended_logs_title),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = stringResource(R.string.dev_extended_logs_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = extendedLogs,
                        onCheckedChange = onExtendedLogsChange,
                        modifier = Modifier.testTag("settings_extended_logs_switch")
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onExportLogs,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("settings_export_logs_button")
                ) {
                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.dev_export_logs_button))
                }

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onClearDevLogs,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("settings_clear_dev_logs_button")
                ) {
                    Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.dev_clear_logs_button))
                }

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onDisableDeveloperMode,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("settings_disable_dev_mode_button")
                ) {
                    Text(
                        text = stringResource(R.string.dev_mode_disable_button),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("close_general_settings_button")
            ) {
                Text(stringResource(R.string.action_close), style = MaterialTheme.typography.labelLarge)
            }

            Spacer(modifier = Modifier.height(22.dp))
        }
    }
}
