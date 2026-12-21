package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import com.example.engine.RoutingRule
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalRouteColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleEditorSheet(
    initialRule: RoutingRule?,
    onDismiss: () -> Unit,
    onSave: (RoutingRule) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var name by remember(initialRule) { mutableStateOf(initialRule?.name ?: "") }
    var matchersText by remember(initialRule) {
        mutableStateOf(initialRule?.matchers?.joinToString("\n") ?: "")
    }
    var action by remember(initialRule) { mutableStateOf(initialRule?.action ?: RouteAction.DIRECT) }
    var protocol by remember(initialRule) { mutableStateOf(initialRule?.protocol ?: RouteProtocol.ANY) }
    var ports by remember(initialRule) { mutableStateOf(initialRule?.ports ?: "") }
    var validationError by remember { mutableStateOf<String?>(null) }

    val quickSnippets = listOf(
        "geoip:ru",
        "geoip:private",
        "geosite:category-ru",
        "geosite:category-ads-all",
        "geosite:youtube",
        "domain:",
        "full:",
        "keyword:",
        "regexp:"
    )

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
                .imePadding()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(if (initialRule == null || initialRule.id == 0L) R.string.rule_new_title else R.string.rule_edit_title),
                    style = MaterialTheme.typography.headlineSmall
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_close_editor))
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    validationError = null
                },
                label = { Text(stringResource(R.string.rule_name_label)) },
                placeholder = { Text(stringResource(R.string.rule_name_placeholder)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("rule_name_input")
            )

            Spacer(modifier = Modifier.height(14.dp))

            Text(stringResource(R.string.rule_action_label), style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                RouteAction.entries.forEach { candidate ->
                    val selected = action == candidate
                    val fg = routeActionColor(candidate)
                    val bg = routeActionContainerColor(candidate)
                    Surface(
                        onClick = { action = candidate },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("rule_action_${candidate.name.lowercase()}"),
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) bg else MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(
                            width = if (selected) 1.5.dp else 1.dp,
                            color = if (selected) fg else LocalRouteColors.current.borderSubtle
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(vertical = 12.dp, horizontal = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = routeActionIcon(candidate),
                                contentDescription = candidate.label,
                                tint = if (selected) fg else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = candidate.label,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                color = if (selected) fg else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(stringResource(R.string.rule_matchers_label), style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                quickSnippets.forEach { snippet ->
                    FilterChip(
                        selected = false,
                        onClick = {
                            matchersText = if (matchersText.isBlank()) snippet
                            else "${matchersText.trimEnd()}\n$snippet"
                            validationError = null
                        },
                        label = {
                            Text(
                                snippet,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily)
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            OutlinedTextField(
                value = matchersText,
                onValueChange = {
                    matchersText = it
                    validationError = null
                },
                placeholder = {
                    Text(
                        "geosite:category-ru\ngeoip:ru\ndomain:example.com\n192.168.0.0/16",
                        style = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 12.sp)
                    )
                },
                textStyle = TextStyle(
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface
                ),
                minLines = 4,
                maxLines = 8,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("rule_matchers_input")
            )

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.rule_protocol_label), style = MaterialTheme.typography.titleSmall)
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        RouteProtocol.entries.forEach { p ->
                            FilterChip(
                                selected = protocol == p,
                                onClick = { protocol = p },
                                label = {
                                    Text(
                                        p.label,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily)
                                    )
                                }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = ports,
                onValueChange = { ports = it },
                label = { Text(stringResource(R.string.rule_ports_label)) },
                placeholder = { Text(stringResource(R.string.rule_ports_placeholder)) },
                textStyle = TextStyle(
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface
                ),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (validationError != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = validationError!!,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            val matchersErrorMsg = stringResource(R.string.rule_error_matchers)
            Button(
                onClick = {
                    val matchers = matchersText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    if (matchers.isEmpty()) {
                        validationError = matchersErrorMsg
                        return@Button
                    }
                    val finalName = name.trim().ifEmpty {
                        matchers.first().take(32)
                    }
                    onSave(
                        (initialRule ?: RoutingRule(
                            name = finalName,
                            matchers = matchers,
                            action = action
                        )).copy(
                            name = finalName,
                            matchers = matchers,
                            action = action,
                            protocol = protocol,
                            ports = ports.trim()
                        )
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("save_rule_button"),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(stringResource(R.string.rule_save_button), style = MaterialTheme.typography.labelLarge)
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}
