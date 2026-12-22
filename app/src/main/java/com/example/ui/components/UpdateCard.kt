package com.example.ui.components

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.InstallMobile
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.example.R
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalRouteColors
import com.example.update.AppUpdateManager
import com.example.update.AppUpdateState
import com.example.update.GitHubReleaseInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun GitHubUpdateCard(
    appVersion: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val routeColors = LocalRouteColors.current
    val scope = rememberCoroutineScope()

    var state by remember { mutableStateOf<AppUpdateState>(AppUpdateState.Idle) }
    var downloadBytesRead by remember { mutableLongStateOf(0L) }
    var downloadTotalBytes by remember { mutableLongStateOf(-1L) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var pendingInstallFile by remember { mutableStateOf<File?>(null) }
    var pendingPermissionHint by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        val file = pendingInstallFile
        val currentState = state
        if (file != null && file.exists() && AppUpdateManager.canInstallPackages(context)) {
            pendingPermissionHint = false
            pendingInstallFile = null
            val release = (currentState as? AppUpdateState.ReadyToInstall)?.release
            AppUpdateManager.launchApkInstaller(context, file).onFailure { err ->
                val msg = err.localizedMessage ?: err::class.java.simpleName
                state = AppUpdateState.Error(
                    message = context.getString(R.string.update_err_install, msg),
                    release = release
                )
            }
        }
    }

    fun startInstallFlow(apkFile: File, release: GitHubReleaseInfo) {
        if (!AppUpdateManager.canInstallPackages(context)) {
            pendingInstallFile = apkFile
            pendingPermissionHint = true
            runCatching {
                permissionLauncher.launch(AppUpdateManager.buildUnknownSourcesSettingsIntent(context))
            }.onFailure { err ->
                val msg = err.localizedMessage ?: err::class.java.simpleName
                state = AppUpdateState.Error(
                    message = context.getString(R.string.update_err_install, msg),
                    release = release
                )
            }
            return
        }
        pendingPermissionHint = false
        pendingInstallFile = null
        AppUpdateManager.launchApkInstaller(context, apkFile).onFailure { err ->
            val msg = err.localizedMessage ?: err::class.java.simpleName
            state = AppUpdateState.Error(
                message = context.getString(R.string.update_err_install, msg),
                release = release
            )
        }
    }

    fun startCheck() {
        activeJob?.cancel()
        pendingPermissionHint = false
        state = AppUpdateState.Checking
        activeJob = scope.launch {
            state = AppUpdateManager.checkForUpdate(context, appVersion)
        }
    }

    fun startDownload(release: GitHubReleaseInfo) {
        activeJob?.cancel()
        pendingPermissionHint = false
        val total = release.apkAsset?.sizeBytes ?: -1L
        downloadBytesRead = 0L
        downloadTotalBytes = total
        state = AppUpdateState.Downloading(release = release, bytesRead = 0L, totalBytes = total)
        activeJob = scope.launch {
            val result = AppUpdateManager.downloadUpdateApk(
                context = context,
                release = release,
                onProgress = { read, totalBytes ->
                    // Update separate primitive state strictly on the main thread
                    // so the panel itself never recreates or blinks.
                    withContext(Dispatchers.Main.immediate) {
                        downloadBytesRead = read
                        downloadTotalBytes = totalBytes
                    }
                }
            )
            result.onSuccess { file ->
                state = AppUpdateState.ReadyToInstall(release = release, apkFile = file)
                startInstallFlow(file, release)
            }.onFailure { err ->
                state = AppUpdateState.Error(
                    message = err.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.update_err_network),
                    release = release
                )
            }
        }
    }

    // Automatically check GitHub Releases when About is opened.
    LaunchedEffect(Unit) {
        startCheck()
    }

    DisposableEffect(Unit) {
        onDispose {
            activeJob?.cancel()
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("about_update_card"),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = 1.dp,
            color = when (state) {
                is AppUpdateState.UpdateAvailable,
                is AppUpdateState.ReadyToInstall -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                else -> routeColors.borderSubtle
            }
        )
    ) {
        val current = state
        when (current) {
                is AppUpdateState.Idle,
                is AppUpdateState.Checking -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.5.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Text(
                            text = stringResource(R.string.update_checking),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                is AppUpdateState.UpToDate -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = routeColors.direct.copy(alpha = 0.14f),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = routeColors.direct,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.update_up_to_date),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (!current.latestTag.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(R.string.update_up_to_date_sub, current.latestTag),
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = JetBrainsMonoFamily
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        IconButton(
                            onClick = { startCheck() },
                            modifier = Modifier.testTag("update_refresh_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.cd_refresh_update)
                            )
                        }
                    }
                }

                is AppUpdateState.NoReleasesYet -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.update_no_releases),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.update_no_releases_sub),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(
                            onClick = { openUrl(context, AppUpdateManager.RELEASES_PAGE_URL) },
                            modifier = Modifier.testTag("update_open_releases_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.OpenInNew,
                                contentDescription = stringResource(R.string.cd_open_releases_page),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        IconButton(
                            onClick = { startCheck() },
                            modifier = Modifier.testTag("update_refresh_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.cd_refresh_update)
                            )
                        }
                    }
                }

                is AppUpdateState.UpdateAvailable -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.SystemUpdate,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(
                                        R.string.update_available_title,
                                        current.release.tagName
                                    ),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                val diffLabel = stringResource(
                                    R.string.update_version_diff,
                                    "v${current.currentVersion.removePrefix("v")}",
                                    current.release.tagName
                                )
                                val sizePart = current.release.apkAsset
                                    ?.takeIf { it.sizeBytes > 0L }
                                    ?.let { " · ${formatBytes(it.sizeBytes)}" }
                                    .orEmpty()
                                Text(
                                    text = diffLabel + sizePart,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = JetBrainsMonoFamily
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (current.release.notes.isNotBlank()) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = current.release.notes,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 6,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }

                        if (current.release.apkAsset == null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.update_no_apk_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (current.release.apkAsset != null) {
                                Button(
                                    onClick = { startDownload(current.release) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("update_download_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Download,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = stringResource(R.string.update_download_install),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(
                                    onClick = { openUrl(context, current.release.htmlUrl) },
                                    modifier = Modifier.testTag("update_open_release_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.OpenInNew,
                                        contentDescription = stringResource(R.string.cd_open_releases_page),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            } else {
                                Button(
                                    onClick = { openUrl(context, current.release.htmlUrl) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("update_open_release_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(text = stringResource(R.string.update_open_release))
                                }
                            }
                        }
                    }
                }

                is AppUpdateState.Downloading -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.update_downloading,
                                    current.release.tagName
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    activeJob?.cancel()
                                    state = AppUpdateState.UpdateAvailable(
                                        currentVersion = appVersion,
                                        release = current.release
                                    )
                                },
                                modifier = Modifier.testTag("update_cancel_download_button")
                            ) {
                                Text(text = stringResource(R.string.action_cancel))
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        if (downloadTotalBytes > 0L) {
                            val targetProgress = (downloadBytesRead.toFloat() / downloadTotalBytes.toFloat())
                                .coerceIn(0f, 1f)
                            val animatedProgress by animateFloatAsState(
                                targetValue = targetProgress,
                                label = "update_download_progress"
                            )
                            val percent = (targetProgress * 100f).toInt()
                            LinearProgressIndicator(
                                progress = { animatedProgress },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = stringResource(
                                    R.string.update_downloading_progress,
                                    formatBytes(downloadBytesRead),
                                    formatBytes(downloadTotalBytes),
                                    percent
                                ),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFamily,
                                    fontFeatureSettings = "tnum"
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = stringResource(
                                    R.string.update_downloading_bytes,
                                    formatBytes(downloadBytesRead)
                                ),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFamily,
                                    fontFeatureSettings = "tnum"
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                is AppUpdateState.ReadyToInstall -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = routeColors.direct.copy(alpha = 0.14f),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.InstallMobile,
                                        contentDescription = null,
                                        tint = routeColors.direct,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.update_ready_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = routeColors.direct
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(
                                        R.string.update_ready_subtitle,
                                        current.release.tagName
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (pendingPermissionHint) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.update_install_permission_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = { startInstallFlow(current.apkFile, current.release) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("update_install_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.InstallMobile,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(text = stringResource(R.string.update_install))
                            }
                            IconButton(
                                onClick = { openUrl(context, current.release.htmlUrl) },
                                modifier = Modifier.testTag("update_open_release_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.OpenInNew,
                                    contentDescription = stringResource(R.string.cd_open_releases_page),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }

                is AppUpdateState.Error -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = current.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val rel = current.release
                                    if (rel?.apkAsset != null) {
                                        startDownload(rel)
                                    } else {
                                        startCheck()
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("update_retry_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(text = stringResource(R.string.update_retry))
                            }
                            if (current.release != null) {
                                IconButton(
                                    onClick = { openUrl(context, current.release.htmlUrl) },
                                    modifier = Modifier.testTag("update_open_release_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.OpenInNew,
                                        contentDescription = stringResource(R.string.cd_open_releases_page),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

private fun openUrl(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}
