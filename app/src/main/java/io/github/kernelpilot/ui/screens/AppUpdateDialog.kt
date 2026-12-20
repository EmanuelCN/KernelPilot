package io.github.kernelpilot.ui.screens

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.github.kernelpilot.R
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.update.AppRelease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

internal val LocalOpenAppUpdate = staticCompositionLocalOf<(force: Boolean) -> Unit> { {} }

@Composable
internal fun AppUpdateDialog(force: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val updates = graph.appUpdates
    val scope = rememberCoroutineScope()
    var check by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<Result<AppRelease?>?>(null) }
    var downloaded by remember { mutableStateOf<File?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var installing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(check, force) {
        result = try {
            Result.success(updates.check(force = force || check > 0))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    val release = result?.getOrNull()
    fun install(apk: File) {
        if (release == null || installing) return
        installing = true
        scope.launch {
            try {
                if (!updates.installWithProfile(apk, release)) {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.app-update", apk)
                    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }
                onDismiss()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = R.string.app_update_install_failed
            } finally {
                installing = false
            }
        }
    }

    val allowInstalls = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Build.VERSION.SDK_INT >= 26 && context.packageManager.canRequestPackageInstalls()) {
            downloaded?.let(::install)
        } else {
            error = R.string.app_update_install_permission
        }
    }
    fun requestInstall(apk: File) {
        if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
            try {
                allowInstalls.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
            } catch (_: RuntimeException) {
                error = R.string.app_update_install_failed
            }
        } else {
            install(apk)
        }
    }

    val message = error ?: when {
        installing -> R.string.app_update_preparing
        downloading -> R.string.app_update_downloading
        result == null -> R.string.app_update_checking
        result?.isFailure == true -> R.string.app_update_check_failed
        release == null -> R.string.app_update_latest
        release.apk == null -> R.string.app_update_see_release
        downloaded != null -> R.string.app_update_ready
        else -> R.string.app_update_confirm
    }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (release != null) stringResource(R.string.app_update_version, release.version)
            else stringResource(R.string.app_updates)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(stringResource(message))
                if (downloading || installing || result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            when {
                downloading || installing -> Unit
                result?.isFailure == true -> Button(onClick = { result = null; check++ }) {
                    Text(stringResource(R.string.retry))
                }
                release?.apk != null -> Button(onClick = {
                    val apk = downloaded
                    error = null
                    if (apk != null) requestInstall(apk)
                    else {
                        downloading = true
                        scope.launch {
                            try {
                                val file = updates.download(release)
                                downloaded = file
                                requestInstall(file)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                error = R.string.app_update_download_failed
                            } finally {
                                downloading = false
                            }
                        }
                    }
                }) {
                    Text(stringResource(if (downloaded != null) R.string.app_update_install else R.string.app_update_action))
                }
                release != null -> Button(onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, release.page.toUri()))
                        onDismiss()
                    } catch (_: RuntimeException) {
                        error = R.string.app_update_open_failed
                    }
                }) { Text(stringResource(R.string.app_update_open_release)) }
                else -> Unit
            }
        },
    )
}
