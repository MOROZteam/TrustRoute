package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.AppLanguage
import com.example.R
import com.example.data.PresetRules
import com.example.data.RulePreset
import com.example.engine.DomainStrategy
import com.example.engine.EngineStats
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import com.example.engine.RoutingRule
import com.example.ui.components.ActionBadge
import com.example.ui.components.ConsoleCard
import com.example.ui.components.LanguageMenuButton
import com.example.ui.components.MonoChip
import com.example.ui.components.displayRuleName
import com.example.ui.components.routeActionColor
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalRouteColors

@Composable
fun RulesScreen(
    rules: List<RoutingRule>,
    engineStats: EngineStats,
    domainStrategy: DomainStrategy,
    defaultAction: RouteAction,
    darkTheme: Boolean,
    appLanguage: AppLanguage,
    onToggleTheme: () -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit,
    onDomainStrategyChange: (DomainStrategy) -> Unit,
    onDefaultActionChange: (RouteAction) -> Unit,
    onAddRule: () -> Unit,
    onEditRule: (RoutingRule) -> Unit,
    onToggleRule: (RoutingRule) -> Unit,
    onDeleteRule: (RoutingRule) -> Unit,
    onMoveRule: (RoutingRule, Boolean) -> Unit,
    onApplyPreset: (RulePreset) -> Unit,
    onGoToAssets: () -> Unit
) {
    var actionFilter by remember { mutableStateOf<RouteAction?>(null) }
    var showPresetsDialog by remember { mutableStateOf(false) }

    val filteredRules = remember(rules, actionFilter) {
        if (actionFilter == null) rules else rules.filter { it.action == actionFilter }
    }

    val routeColors = LocalRouteColors.current
    val glowColor = routeColors.proxy.copy(alpha = if (darkTheme) 0.14f else 0.08f)

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(glowColor, glowColor.copy(alpha = 0f)),
                            center = Offset(size.width * 0.85f, 0f),
                            radius = size.width * 0.9f
                        ),
                        center = Offset(size.width * 0.85f, 0f),
                        radius = size.width * 0.9f
                    )
                },
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Header
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.nav_rules),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = stringResource(R.string.rules_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { showPresetsDialog = true },
                            modifier = Modifier.testTag("presets_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = stringResource(R.string.cd_presets),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        LanguageMenuButton(
                            currentLanguage = appLanguage,
                            onSelectLanguage = onSelectLanguage
                        )
                        IconButton(
                            onClick = onToggleTheme,
                            modifier = Modifier.testTag("theme_toggle_button")
                        ) {
                            Icon(
                                imageVector = if (darkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                                contentDescription = stringResource(R.string.cd_toggle_theme)
                            )
                        }
                    }
                }
            }

            // Engine Telemetry Card
            item {
                ConsoleCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Rounded.Memory,
                                    contentDescription = stringResource(R.string.cd_engine),
                                    tint = routeColors.proxy,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.engine_index_title),
                                    style = MaterialTheme.typography.titleSmall
                                )
                            }
                            MonoChip(
                                text = "${engineStats.compileTimeMs} ${stringResource(R.string.unit_ms)}",
                                tint = routeColors.direct,
                                background = routeColors.directContainer
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            MetricTile(
                                label = stringResource(R.string.metric_rules),
                                value = "${engineStats.activeRules}/${engineStats.compiledRules}",
                                modifier = Modifier.weight(1f)
                            )
                            MetricTile(
                                label = stringResource(R.string.metric_ip_nodes),
                                value = "${engineStats.ipv4TrieNodes + engineStats.ipv6TrieNodes}",
                                modifier = Modifier.weight(1f)
                            )
                            MetricTile(
                                label = stringResource(R.string.metric_domain_nodes),
                                value = "${engineStats.domainTrieNodes + engineStats.fullDomainEntries}",
                                modifier = Modifier.weight(1f)
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        // Strategy + Default Outbound controls
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.label_default),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            listOf(RouteAction.PROXY, RouteAction.DIRECT, RouteAction.BLOCK).forEach { act ->
                                val selected = defaultAction == act
                                val fg = routeActionColor(act)
                                FilterChip(
                                    selected = selected,
                                    onClick = { onDefaultActionChange(act) },
                                    label = {
                                        Text(
                                            act.label,
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily)
                                        )
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedLabelColor = fg,
                                        selectedContainerColor = fg.copy(alpha = 0.16f)
                                    )
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.label_dns),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DomainStrategy.entries.forEach { st ->
                                FilterChip(
                                    selected = domainStrategy == st,
                                    onClick = { onDomainStrategyChange(st) },
                                    label = {
                                        Text(
                                            st.label,
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily)
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Missing Geo Assets Warning Banner
            val missingCount = engineStats.missingGeoIpTags.size + engineStats.missingGeoSiteTags.size
            item {
                AnimatedVisibility(visible = missingCount > 0) {
                    Surface(
                        onClick = onGoToAssets,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 840.dp)
                            .testTag("missing_assets_banner"),
                        shape = RoundedCornerShape(14.dp),
                        color = routeColors.warningContainer,
                        border = BorderStroke(1.dp, routeColors.warning.copy(alpha = 0.45f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = stringResource(R.string.cd_missing_assets),
                                tint = routeColors.warning
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.missing_assets_title, missingCount),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = routeColors.warning
                                )
                                val preview = (engineStats.missingGeoSiteTags.map { "geosite:$it" } +
                                    engineStats.missingGeoIpTags.map { "geoip:$it" })
                                    .take(4)
                                    .joinToString(", ")
                                Text(
                                    text = stringResource(R.string.missing_assets_subtitle, preview),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // Action Filter Row
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = actionFilter == null,
                        onClick = { actionFilter = null },
                        label = { Text(stringResource(R.string.filter_all, rules.size)) }
                    )
                    RouteAction.entries.forEach { act ->
                        val count = rules.count { it.action == act }
                        FilterChip(
                            selected = actionFilter == act,
                            onClick = { actionFilter = if (actionFilter == act) null else act },
                            label = { Text("${act.label} ($count)") }
                        )
                    }
                }
            }

            // Empty State
            if (filteredRules.isEmpty()) {
                item {
                    ConsoleCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 840.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Route,
                                contentDescription = stringResource(R.string.cd_no_rules),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(40.dp)
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.rules_empty_title),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.rules_empty_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                itemsIndexed(filteredRules, key = { _, rule -> rule.id }) { index, rule ->
                    RuleCard(
                        rule = rule,
                        positionLabel = "#${index + 1}",
                        canMoveUp = actionFilter == null && index > 0,
                        canMoveDown = actionFilter == null && index < filteredRules.lastIndex,
                        onClick = { onEditRule(rule) },
                        onToggle = { onToggleRule(rule) },
                        onMoveUp = { onMoveRule(rule, true) },
                        onMoveDown = { onMoveRule(rule, false) },
                        onDelete = { onDeleteRule(rule) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 840.dp)
                    )
                }
            }
        }

        FloatingActionButton(
            onClick = onAddRule,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .testTag("add_rule_fab"),
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            shape = RoundedCornerShape(16.dp)
        ) {
            Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.cd_add_rule))
        }
    }

    if (showPresetsDialog) {
        AlertDialog(
            onDismissRequest = { showPresetsDialog = false },
            title = { Text(stringResource(R.string.presets_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PresetRules.all.forEach { preset ->
                        Surface(
                            onClick = {
                                onApplyPreset(preset)
                                showPresetsDialog = false
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, routeColors.borderSubtle),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(preset.titleRes),
                                        style = MaterialTheme.typography.titleSmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    ActionBadge(preset.defaultAction, compact = true)
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = stringResource(preset.subtitleRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPresetsDialog = false }) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Column {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold
                ),
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun RuleCard(
    rule: RoutingRule,
    positionLabel: String,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onClick: () -> Unit,
    onToggle: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = routeActionColor(rule.action)
    ConsoleCard(
        modifier = modifier
            .alpha(if (rule.enabled) 1f else 0.55f)
            .clickable(onClick = onClick)
            .testTag("rule_card_${rule.id}"),
        borderColor = if (rule.enabled) accent.copy(alpha = 0.28f) else LocalRouteColors.current.borderSubtle
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MonoChip(
                    text = positionLabel,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = displayRuleName(rule.name),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                ActionBadge(rule.action, compact = true)
                Spacer(modifier = Modifier.width(6.dp))
                Switch(
                    checked = rule.enabled,
                    onCheckedChange = { onToggle() },
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = accent.copy(alpha = 0.45f),
                        checkedThumbColor = accent
                    )
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Matcher chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 6.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                rule.matchers.take(6).forEach { token ->
                    MonoChip(
                        text = token,
                        tint = if (token.startsWith("geo", ignoreCase = true)) accent
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (rule.matchers.size > 6) {
                    MonoChip(text = "+${rule.matchers.size - 6}")
                }
                if (rule.protocol != RouteProtocol.ANY) {
                    MonoChip(
                        text = rule.protocol.label,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                if (rule.ports.isNotBlank()) {
                    MonoChip(text = ":${rule.ports}")
                }
            }

            // Reorder & Delete row (full 48.dp touch targets)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End
            ) {
                IconButton(onClick = onMoveUp, enabled = canMoveUp) {
                    Icon(
                        Icons.Rounded.ArrowUpward,
                        contentDescription = stringResource(R.string.cd_move_up),
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = onMoveDown, enabled = canMoveDown) {
                    Icon(
                        Icons.Rounded.ArrowDownward,
                        contentDescription = stringResource(R.string.cd_move_down),
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = stringResource(R.string.cd_delete_rule),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}
