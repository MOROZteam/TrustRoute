package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AltRoute
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.AppLanguage
import com.example.R
import com.example.engine.RouteAction
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalRouteColors

@Composable
fun routeActionColor(action: RouteAction): Color {
    val c = LocalRouteColors.current
    return when (action) {
        RouteAction.PROXY -> c.proxy
        RouteAction.DIRECT -> c.direct
        RouteAction.BLOCK -> c.block
    }
}

@Composable
fun routeActionContainerColor(action: RouteAction): Color {
    val c = LocalRouteColors.current
    return when (action) {
        RouteAction.PROXY -> c.proxyContainer
        RouteAction.DIRECT -> c.directContainer
        RouteAction.BLOCK -> c.blockContainer
    }
}

fun routeActionIcon(action: RouteAction): ImageVector = when (action) {
    RouteAction.PROXY -> Icons.Rounded.Public
    RouteAction.DIRECT -> Icons.Rounded.AltRoute
    RouteAction.BLOCK -> Icons.Rounded.Block
}

fun routeActionRuLabel(action: RouteAction): String = when (action) {
    RouteAction.PROXY -> "PROXY"
    RouteAction.DIRECT -> "DIRECT"
    RouteAction.BLOCK -> "BLOCK"
}

@Composable
fun displayRuleName(rawName: String): String = when (rawName) {
    "Default", "По умолчанию" -> stringResource(R.string.tester_default_short)
    "Ads & Trackers", "Реклама и трекеры" -> stringResource(R.string.preset_rule_ads)
    "Private Networks (RFC1918)", "Локальные сети (RFC1918)" -> stringResource(R.string.preset_rule_private)
    "RU Domains", "Домены RU" -> stringResource(R.string.preset_rule_ru_domains)
    "RU IP Ranges", "IP-адреса RU" -> stringResource(R.string.preset_rule_ru_ips)
    "Block QUIC (optional)", "Блок QUIC (необязательно)" -> stringResource(R.string.preset_rule_block_quic)
    "YouTube / Google / AI" -> stringResource(R.string.preset_rule_google_ai)
    "Telegram IP & Domains", "Telegram (IP и домены)" -> stringResource(R.string.preset_rule_telegram)
    "Direct DNS", "Прямой DNS" -> stringResource(R.string.preset_rule_direct_dns)
    else -> rawName
}

@Composable
fun LanguageMenuButton(
    currentLanguage: AppLanguage,
    onSelectLanguage: (AppLanguage) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        IconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = Icons.Rounded.Translate,
                contentDescription = stringResource(R.string.cd_change_language)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            listOf(
                AppLanguage.SYSTEM to R.string.lang_system,
                AppLanguage.EN to R.string.lang_en,
                AppLanguage.RU to R.string.lang_ru
            ).forEach { (lang, labelRes) ->
                val isSelected = currentLanguage == lang
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(labelRes),
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelectLanguage(lang)
                    }
                )
            }
        }
    }
}

@Composable
fun ActionBadge(
    action: RouteAction,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    val fg = routeActionColor(action)
    val bg = routeActionContainerColor(action)
    Surface(
        modifier = modifier,
        color = bg,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, fg.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (compact) 7.dp else 10.dp,
                vertical = if (compact) 3.dp else 5.dp
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = routeActionIcon(action),
                contentDescription = action.label,
                tint = fg,
                modifier = Modifier.size(if (compact) 12.dp else 14.dp)
            )
            Spacer(modifier = Modifier.width(if (compact) 4.dp else 5.dp))
            Text(
                text = routeActionRuLabel(action),
                color = fg,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold
                )
            )
        }
    }
}

@Composable
fun ConsoleCard(
    modifier: Modifier = Modifier,
    borderColor: Color = LocalRouteColors.current.borderSubtle,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 1.dp,
        content = content
    )
}

@Composable
fun MonoChip(
    text: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    background: Color = MaterialTheme.colorScheme.surfaceContainer
) {
    Box(
        modifier = modifier
            .background(background, RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp)
    ) {
        Text(
            text = text,
            color = tint,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
            maxLines = 1
        )
    }
}

@Composable
fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 ${stringResource(R.string.unit_b)}"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f ${stringResource(R.string.unit_kb)}".format(kb)
    val mb = kb / 1024.0
    return "%.2f ${stringResource(R.string.unit_mb)}".format(mb)
}
