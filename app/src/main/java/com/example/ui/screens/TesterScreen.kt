package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.QueryHistoryEntity
import com.example.engine.DomainStrategy
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import com.example.engine.RoutingEngine
import com.example.engine.RoutingRule
import com.example.ui.TesterUiState
import com.example.ui.components.ActionBadge
import com.example.ui.components.ConsoleCard
import com.example.ui.components.MonoChip
import com.example.ui.components.displayRuleName
import com.example.ui.components.routeActionColor
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalRouteColors

@Composable
fun TesterScreen(
    state: TesterUiState,
    domainStrategy: DomainStrategy,
    history: List<QueryHistoryEntity>,
    onBack: () -> Unit,
    onInputChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onProtocolChange: (RouteProtocol) -> Unit,
    onDnsToggle: (Boolean) -> Unit,
    onRunTest: (String?) -> Unit,
    onClearHistory: () -> Unit,
    onCreateRuleFromQuery: (RoutingRule) -> Unit
) {
    val quickSamples = listOf(
        "ya.ru",
        "youtube.com",
        "192.168.1.10",
        "1.1.1.1",
        "doubleclick.net",
        "telegram.org"
    )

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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("tester_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back)
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.tester_title),
                        style = MaterialTheme.typography.headlineMedium
                    )
                    Text(
                        text = stringResource(R.string.tester_subtitle, domainStrategy.label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Input Card
        item {
            ConsoleCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    OutlinedTextField(
                        value = state.input,
                        onValueChange = onInputChange,
                        label = { Text(stringResource(R.string.tester_input_label)) },
                        placeholder = { Text(stringResource(R.string.tester_input_placeholder)) },
                        textStyle = TextStyle(
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { onRunTest(null) }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("tester_input")
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        quickSamples.forEach { sample ->
                            FilterChip(
                                selected = false,
                                onClick = { onRunTest(sample) },
                                label = {
                                    Text(
                                        sample,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily)
                                    )
                                }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = state.portText,
                            onValueChange = onPortChange,
                            label = { Text(stringResource(R.string.tester_port_label)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            textStyle = TextStyle(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            modifier = Modifier.width(104.dp)
                        )
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            RouteProtocol.entries.forEach { proto ->
                                FilterChip(
                                    selected = state.protocol == proto,
                                    onClick = { onProtocolChange(proto) },
                                    label = {
                                        Text(
                                            proto.label,
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily)
                                        )
                                    }
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.tester_dns_title), style = MaterialTheme.typography.titleSmall)
                            Text(
                                stringResource(R.string.tester_dns_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.allowDnsLookup,
                            onCheckedChange = onDnsToggle
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = { onRunTest(null) },
                        enabled = !state.isTesting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("run_route_test_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (state.isTesting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.tester_running))
                        } else {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.tester_run_button))
                        }
                    }
                }
            }
        }

        // Result Card
        item {
            AnimatedVisibility(visible = state.lastResult != null) {
                val res = state.lastResult ?: return@AnimatedVisibility
                val accent = routeActionColor(res.action)
                ConsoleCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                        .testTag("route_test_result_card"),
                    borderColor = accent.copy(alpha = 0.55f)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            ActionBadge(res.action)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Rounded.Speed,
                                    contentDescription = stringResource(R.string.cd_lookup_time),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "${res.latencyMicros} µs",
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = JetBrainsMonoFamily,
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = accent
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = res.matchedRule?.name?.let { displayRuleName(it) }
                                ?: stringResource(R.string.tester_default_action),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = res.matchedReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (res.matchedToken != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            MonoChip(
                                text = res.matchedToken,
                                tint = accent,
                                background = accent.copy(alpha = 0.14f)
                            )
                        }

                        if (res.resolvedIps.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.tester_dns_ips, res.resolvedIps.joinToString(", ")),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (res.dnsError != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "DNS: ${res.dnsError}",
                                style = MaterialTheme.typography.bodySmall,
                                color = LocalRouteColors.current.warning
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        // Create Rule Shortcut (inspired by TrustTunnelFlutterClient issue #65)
                        val ruleForTemplate = stringResource(R.string.tester_rule_for, "%1\$s")
                        Surface(
                            onClick = {
                                val target = RoutingEngine.extractTargetHost(res.input)
                                val matcher = if (res.inputIp != null) "${res.inputIp}/32" else "domain:$target"
                                val nextAction = when (res.action) {
                                    RouteAction.PROXY -> RouteAction.DIRECT
                                    RouteAction.DIRECT -> RouteAction.PROXY
                                    RouteAction.BLOCK -> RouteAction.DIRECT
                                }
                                onCreateRuleFromQuery(
                                    RoutingRule(
                                        name = String.format(ruleForTemplate, target),
                                        matchers = listOf(matcher),
                                        action = nextAction
                                    )
                                )
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, LocalRouteColors.current.borderSubtle),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    Icons.Rounded.AddCircleOutline,
                                    contentDescription = stringResource(R.string.tester_create_rule),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    stringResource(R.string.tester_create_rule),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        if (res.trace.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.tester_trace_title),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                res.trace.forEach { step ->
                                    val stepColor = if (step.matched) routeActionColor(step.action)
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(
                                                if (step.matched) stepColor.copy(alpha = 0.1f)
                                                else MaterialTheme.colorScheme.surfaceContainer,
                                                RoundedCornerShape(8.dp)
                                            )
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = if (step.matched) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                            contentDescription = null,
                                            tint = stepColor,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = displayRuleName(step.ruleName),
                                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                                color = if (step.matched) stepColor else MaterialTheme.colorScheme.onSurface
                                            )
                                            Text(
                                                text = step.detail,
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // History Header
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Rounded.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.tester_history_count, history.size), style = MaterialTheme.typography.titleSmall)
                }
                if (history.isNotEmpty()) {
                    IconButton(onClick = onClearHistory) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = stringResource(R.string.cd_clear_history))
                    }
                }
            }
        }

        if (history.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                        .padding(vertical = 18.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.tester_history_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(history, key = { it.id }) { item ->
                val action = RouteAction.entries.firstOrNull { it.name == item.action } ?: RouteAction.PROXY
                ConsoleCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 840.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.queryInput,
                                style = MaterialTheme.typography.labelLarge.copy(fontFamily = JetBrainsMonoFamily),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val historyLabel = item.matchedRuleName?.let { displayRuleName(it) }
                                ?: stringResource(R.string.tester_default_short)
                            Text(
                                text = "$historyLabel · ${item.latencyMicros} µs",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        ActionBadge(action, compact = true)
                        val historyRuleName = stringResource(R.string.tester_rule_for, "%1\$s")
                        IconButton(
                            onClick = {
                                val target = RoutingEngine.extractTargetHost(item.queryInput)
                                onCreateRuleFromQuery(
                                    RoutingRule(
                                        name = String.format(historyRuleName, target),
                                        matchers = listOf(if (':' in target || target.all { it.isDigit() || it == '.' }) target else "domain:$target"),
                                        action = if (action == RouteAction.PROXY) RouteAction.DIRECT else RouteAction.PROXY
                                    )
                                )
                            }
                        ) {
                            Icon(
                                Icons.Rounded.AddCircleOutline,
                                contentDescription = stringResource(R.string.cd_create_rule_history),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}
