package com.example.ui.screens

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.DownloadState
import com.example.data.GeoAssetMetaEntity
import com.example.data.GeoAssetRepository
import com.example.data.GeoAssetType
import com.example.engine.GeoCategorySummary
import com.example.engine.RouteAction
import com.example.engine.RoutingRule
import com.example.ui.components.ConsoleCard
import com.example.ui.components.MonoChip
import com.example.ui.components.formatBytes
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalRouteColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AssetsScreen(
    assetMetas: Map<String, GeoAssetMetaEntity>,
    geoIpCategories: List<GeoCategorySummary>,
    geoSiteCategories: List<GeoCategorySummary>,
    selectedSourceId: String,
    downloadState: DownloadState,
    autoUpdateGeoAssets: Boolean,
    onAutoUpdateGeoAssetsChange: (Boolean) -> Unit,
    onSelectSource: (String) -> Unit,
    onDownload: (GeoAssetType, String?) -> Unit,
    onImportLocal: (GeoAssetType, Uri, String) -> Unit,
    onDeleteAsset: (GeoAssetType) -> Unit,
    onCreateRuleFromCategory: (RoutingRule) -> Unit
) {
    val context = LocalContext.current
    var pendingImportType by remember { mutableStateOf<GeoAssetType?>(null) }
    var customUrlDialogType by remember { mutableStateOf<GeoAssetType?>(null) }
    var browseGeoIp by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val type = pendingImportType ?: return@rememberLauncherForActivityResult
        if (uri != null) {
            val displayName = resolveDisplayName(context.contentResolver, uri) ?: type.fileName
            onImportLocal(type, uri, displayName)
        }
    }

    val activeCategories = remember(browseGeoIp, geoIpCategories, geoSiteCategories, searchQuery) {
        val base = if (browseGeoIp) geoIpCategories else geoSiteCategories
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) base.take(80)
        else base.filter { it.tag.contains(q) }.take(80)
    }

    val glowColor = LocalRouteColors.current.proxy.copy(alpha = 0.11f)
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glowColor, glowColor.copy(alpha = 0f)),
                        center = Offset(size.width * 0.85f, 0f),
                        radius = size.width * 0.85f
                    ),
                    center = Offset(size.width * 0.85f, 0f),
                    radius = size.width * 0.85f
                )
            },
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp)
            ) {
                Text(
                    text = stringResource(R.string.assets_title),
                    style = MaterialTheme.typography.headlineMedium
                )
                Text(
                    text = stringResource(R.string.assets_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Source preset selector
        item {
            ConsoleCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(stringResource(R.string.assets_source_title), style = MaterialTheme.typography.titleSmall)
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GeoAssetRepository.SOURCE_PRESETS.forEach { preset ->
                            FilterChip(
                                selected = selectedSourceId == preset.id,
                                onClick = { onSelectSource(preset.id) },
                                label = { Text(stringResource(preset.titleRes)) }
                            )
                        }
                    }
                    val activePreset = GeoAssetRepository.SOURCE_PRESETS.firstOrNull { it.id == selectedSourceId }
                    if (activePreset != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(activePreset.descRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = LocalRouteColors.current.borderSubtle.copy(alpha = 0.5f))
                    Spacer(modifier = Modifier.height(8.dp))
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
                                text = stringResource(R.string.geo_auto_update_assets_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = autoUpdateGeoAssets,
                            onCheckedChange = onAutoUpdateGeoAssetsChange,
                            modifier = Modifier.testTag("assets_geo_auto_update_switch")
                        )
                    }
                }
            }
        }

        // GeoSite card
        item {
            GeoAssetCard(
                type = GeoAssetType.GEOSITE,
                meta = assetMetas[GeoAssetType.GEOSITE.key],
                downloadState = downloadState,
                onDownload = { onDownload(GeoAssetType.GEOSITE, null) },
                onCustomUrl = { customUrlDialogType = GeoAssetType.GEOSITE },
                onImport = {
                    pendingImportType = GeoAssetType.GEOSITE
                    openDocLauncher.launch(arrayOf("*/*"))
                },
                onDelete = { onDeleteAsset(GeoAssetType.GEOSITE) },
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp)
            )
        }

        // GeoIP card
        item {
            GeoAssetCard(
                type = GeoAssetType.GEOIP,
                meta = assetMetas[GeoAssetType.GEOIP.key],
                downloadState = downloadState,
                onDownload = { onDownload(GeoAssetType.GEOIP, null) },
                onCustomUrl = { customUrlDialogType = GeoAssetType.GEOIP },
                onImport = {
                    pendingImportType = GeoAssetType.GEOIP
                    openDocLauncher.launch(arrayOf("*/*"))
                },
                onDelete = { onDeleteAsset(GeoAssetType.GEOIP) },
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp)
            )
        }

        // Category Browser Header
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp)
            ) {
                Text(stringResource(R.string.assets_browse_title), style = MaterialTheme.typography.titleLarge)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !browseGeoIp,
                        onClick = { browseGeoIp = false },
                        label = { Text("GeoSite (${geoSiteCategories.size})") }
                    )
                    FilterChip(
                        selected = browseGeoIp,
                        onClick = { browseGeoIp = true },
                        label = { Text("GeoIP (${geoIpCategories.size})") }
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    placeholder = {
                        Text(
                            stringResource(
                                if (browseGeoIp) R.string.assets_search_geoip
                                else R.string.assets_search_geosite
                            )
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        if (activeCategories.isEmpty()) {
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
                            imageVector = Icons.Rounded.Storage,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(34.dp)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if ((browseGeoIp && geoIpCategories.isEmpty()) || (!browseGeoIp && geoSiteCategories.isEmpty()))
                                stringResource(R.string.assets_empty_load, if (browseGeoIp) "geoip.dat" else "geosite.dat")
                            else
                                stringResource(R.string.assets_empty_search, searchQuery),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(activeCategories, key = { "${it.isGeoIp}_${it.tag}" }) { cat ->
                val fullTag = if (cat.isGeoIp) "geoip:${cat.tag}" else "geosite:${cat.tag}"
                ConsoleCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = fullTag,
                                    style = MaterialTheme.typography.titleSmall.copy(fontFamily = JetBrainsMonoFamily),
                                    color = if (cat.isGeoIp) LocalRouteColors.current.direct else LocalRouteColors.current.proxy
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                MonoChip(text = "${cat.count}")
                            }
                            if (cat.samples.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = cat.samples.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        IconButton(
                            onClick = {
                                val defaultAct = if (cat.tag.contains("ads")) RouteAction.BLOCK
                                else if (cat.tag == "ru" || cat.tag == "private" || cat.tag == "category-ru") RouteAction.DIRECT
                                else RouteAction.PROXY
                                onCreateRuleFromCategory(
                                    RoutingRule(
                                        name = fullTag,
                                        matchers = listOf(fullTag),
                                        action = defaultAct
                                    )
                                )
                            }
                        ) {
                            Icon(
                                Icons.Rounded.AddCircleOutline,
                                contentDescription = stringResource(R.string.cd_add_rule_for, fullTag),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }

    customUrlDialogType?.let { type ->
        var urlText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { customUrlDialogType = null },
            title = { Text(stringResource(R.string.assets_custom_url_title, type.fileName)) },
            text = {
                OutlinedTextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    label = { Text(stringResource(R.string.assets_custom_url_label)) },
                    placeholder = { Text("https://.../${type.fileName}") },
                    textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 12.sp),
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (urlText.isNotBlank()) {
                            onDownload(type, urlText.trim())
                        }
                        customUrlDialogType = null
                    }
                ) {
                    Text(stringResource(R.string.action_download))
                }
            },
            dismissButton = {
                TextButton(onClick = { customUrlDialogType = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun GeoAssetCard(
    type: GeoAssetType,
    meta: GeoAssetMetaEntity?,
    downloadState: DownloadState,
    onDownload: () -> Unit,
    onCustomUrl: () -> Unit,
    onImport: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDownloading = downloadState is DownloadState.Downloading && downloadState.type == type
    val routeColors = LocalRouteColors.current
    val accent = if (type == GeoAssetType.GEOIP) routeColors.direct else routeColors.proxy
    val dateFmt = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }

    ConsoleCard(
        modifier = modifier,
        borderColor = if (meta != null) accent.copy(alpha = 0.35f) else routeColors.borderSubtle
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Icon(
                        imageVector = if (type == GeoAssetType.GEOIP) Icons.Rounded.Public else Icons.Rounded.Storage,
                        contentDescription = type.fileName,
                        tint = accent
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = type.fileName,
                            style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFamily)
                        )
                        Text(
                            text = if (meta != null) meta.sourceLabel else stringResource(R.string.assets_not_loaded),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (meta != null) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = stringResource(R.string.cd_delete_asset, type.fileName),
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            if (meta != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MonoChip(text = stringResource(R.string.assets_tags_count, meta.categoryCount), tint = accent)
                    MonoChip(text = stringResource(R.string.assets_entries_count, meta.totalEntries))
                    MonoChip(text = formatBytes(meta.fileSizeBytes))
                    MonoChip(text = "${meta.parseTimeMs} ${stringResource(R.string.unit_ms)}")
                    MonoChip(text = dateFmt.format(Date(meta.updatedAtMs)))
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "SHA-256: ${meta.sha256.take(20)}…",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = isDownloading) {
                val dl = downloadState as? DownloadState.Downloading
                if (dl != null) {
                    Column(modifier = Modifier.padding(top = 10.dp)) {
                        if (dl.totalBytes > 0) {
                            LinearProgressIndicator(
                                progress = { (dl.bytesRead.toFloat() / dl.totalBytes.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "${dl.phase} ${formatBytes(dl.bytesRead)} / ${formatBytes(dl.totalBytes)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "${dl.phase} ${formatBytes(dl.bytesRead)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onDownload,
                    enabled = downloadState !is DownloadState.Downloading,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("download_${type.key}_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        stringResource(if (meta != null) R.string.action_update else R.string.action_download),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = onImport,
                    enabled = downloadState !is DownloadState.Downloading,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, routeColors.borderSubtle),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier.testTag("import_${type.key}_button")
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.cd_import_file), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.action_file), maxLines = 1, softWrap = false)
                }
                TextButton(
                    onClick = onCustomUrl,
                    enabled = downloadState !is DownloadState.Downloading
                ) {
                    Text("URL", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

private fun resolveDisplayName(resolver: android.content.ContentResolver, uri: Uri): String? {
    return runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
}
