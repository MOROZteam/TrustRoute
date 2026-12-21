package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.vpn.TrustTunnelProfile

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileEditorSheet(
    initialProfile: TrustTunnelProfile?,
    onDismiss: () -> Unit,
    onSave: (TrustTunnelProfile) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var name by remember(initialProfile) { mutableStateOf(initialProfile?.name ?: "") }
    var hostname by remember(initialProfile) { mutableStateOf(initialProfile?.hostname ?: "") }
    var address by remember(initialProfile) { mutableStateOf(initialProfile?.address ?: "") }
    var portText by remember(initialProfile) { mutableStateOf((initialProfile?.port ?: 443).toString()) }
    var customSni by remember(initialProfile) { mutableStateOf(initialProfile?.customSni ?: "") }
    var username by remember(initialProfile) { mutableStateOf(initialProfile?.username ?: "") }
    var password by remember(initialProfile) { mutableStateOf(initialProfile?.password ?: "") }
    var dnsServer by remember(initialProfile) { mutableStateOf(initialProfile?.dnsServer ?: "1.1.1.1") }
    var skipVerification by remember(initialProfile) { mutableStateOf(initialProfile?.skipVerification ?: false) }
    var usePadding by remember(initialProfile) { mutableStateOf(initialProfile?.usePadding ?: true) }
    var showPassword by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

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
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(if (initialProfile == null) R.string.profile_new_title else R.string.profile_edit_title),
                    style = MaterialTheme.typography.headlineSmall
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close))
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.profile_name_label)) },
                placeholder = { Text(stringResource(R.string.profile_name_placeholder)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = hostname,
                    onValueChange = {
                        hostname = it
                        errorText = null
                    },
                    label = { Text(stringResource(R.string.profile_hostname_label)) },
                    placeholder = { Text("vpn.example.com") },
                    textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 13.sp),
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("profile_hostname_input")
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                    label = { Text(stringResource(R.string.profile_port_label)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 13.sp),
                    singleLine = true,
                    modifier = Modifier.width(108.dp)
                )
            }
            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = address,
                onValueChange = {
                    address = it
                    errorText = null
                },
                label = { Text(stringResource(R.string.profile_address_label)) },
                placeholder = { Text("203.0.113.10:443") },
                textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 13.sp),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text(stringResource(R.string.profile_username_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text(stringResource(R.string.profile_password_label)) },
                singleLine = true,
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showPassword = !showPassword }) {
                        Icon(
                            if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = stringResource(R.string.cd_show_password)
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = customSni,
                    onValueChange = { customSni = it },
                    label = { Text(stringResource(R.string.profile_sni_label)) },
                    placeholder = { Text(stringResource(R.string.profile_optional_placeholder)) },
                    textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 13.sp),
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = dnsServer,
                    onValueChange = { dnsServer = it },
                    label = { Text("DNS") },
                    textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 13.sp),
                    singleLine = true,
                    modifier = Modifier.weight(0.65f)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.profile_padding_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.profile_padding_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(checked = usePadding, onCheckedChange = { usePadding = it })
            }

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.profile_skip_tls_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.profile_skip_tls_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(checked = skipVerification, onCheckedChange = { skipVerification = it })
            }

            if (errorText != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(errorText!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Spacer(modifier = Modifier.height(16.dp))

            val hostErrorMsg = stringResource(R.string.profile_error_host)
            Button(
                onClick = {
                    if (hostname.isBlank() && address.isBlank()) {
                        errorText = hostErrorMsg
                        return@Button
                    }
                    val parsedPort = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: 443
                    onSave(
                        (initialProfile ?: TrustTunnelProfile(name = "", hostname = "")).copy(
                            name = name.trim(),
                            hostname = hostname.trim(),
                            address = address.trim(),
                            port = parsedPort,
                            customSni = customSni.trim(),
                            username = username,
                            password = password,
                            dnsServer = dnsServer.trim().ifBlank { "1.1.1.1" },
                            skipVerification = skipVerification,
                            usePadding = usePadding
                        )
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("save_profile_button"),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(stringResource(R.string.profile_save_button), style = MaterialTheme.typography.labelLarge)
            }
            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}
