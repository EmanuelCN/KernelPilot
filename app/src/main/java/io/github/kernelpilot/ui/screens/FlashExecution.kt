package io.github.kernelpilot.ui.screens

import android.content.ClipData
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.flash.FlashLog
import io.github.kernelpilot.flash.FlashOps
import io.github.kernelpilot.flash.FlashStep
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.IconAction
import io.github.kernelpilot.ui.components.LocalNav
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class ExecutionStatus { RUNNING, SUCCEEDED, FAILED }

private val rawSteps = listOf(FlashStep.INSPECT, FlashStep.BACKUP, FlashStep.VERIFY_BACKUP, FlashStep.WRITE, FlashStep.VERIFY_WRITE)
private val rawDirectSteps = listOf(FlashStep.INSPECT, FlashStep.WRITE, FlashStep.VERIFY_WRITE)
private val installerSteps = listOf(FlashStep.INSPECT, FlashStep.BACKUP, FlashStep.INSTALL)
private val installerDirectSteps = listOf(FlashStep.INSPECT, FlashStep.INSTALL)

private fun FlashStep.label() = when (this) {
    FlashStep.INSPECT -> R.string.flash_step_inspect
    FlashStep.BACKUP -> R.string.flash_step_backup
    FlashStep.VERIFY_BACKUP -> R.string.flash_step_verify_backup
    FlashStep.WRITE -> R.string.flash_step_write
    FlashStep.VERIFY_WRITE -> R.string.flash_step_verify_write
    FlashStep.INSTALL -> R.string.flash_step_install
}

@Composable
internal fun FlashOperation(op: FlashOps.Op, vm: FlashViewModel) {
    val nav = LocalNav.current
    val target = op.manualTarget
    val showLogs by graph.settings.flow(Settings.flashShowLogs).collectAsStateWithLifecycle(true)
    var rebootAsk by remember(op.log) { mutableStateOf(false) }
    val status = when {
        op.running -> ExecutionStatus.RUNNING
        op.ok == true -> ExecutionStatus.SUCCEEDED
        else -> ExecutionStatus.FAILED
    }

    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        ExecutionSummary(op, status)
        ExecutionSteps(op, status)
        if (showLogs || !op.running) FlashLogView(op.log)
        if (op.running) FlashNote(Icons.Rounded.Info, stringResource(R.string.flash_in_progress))
        else FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            OutlinedButton(onClick = { vm.reset(); nav.back() }) { Text(stringResource(R.string.done)) }
            if (op.ok == true) {
                Button(onClick = { rebootAsk = true }, modifier = Modifier.padding(start = Space.s)) {
                    Icon(Icons.Rounded.RestartAlt, null)
                    Text(stringResource(R.string.reboot), Modifier.padding(start = Space.s))
                }
            }
        }
        if (rebootAsk && op.ok == true) AppDialog(
            onDismissRequest = { rebootAsk = false }, title = { Text(stringResource(R.string.reboot_now)) },
            text = if (op.recoveryImage) {
                {
                    OutlinedButton(onClick = { rebootAsk = false; vm.reboot("recovery") }) {
                        Text(stringResource(R.string.reboot_to_recovery))
                    }
                }
            } else if (target?.anyKernel == true) {
                { Text(stringResource(R.string.flash_ak3_finished)) }
            } else null,
            confirmButton = { Button(onClick = { rebootAsk = false; vm.reboot() }) { Text(stringResource(R.string.reboot)) } },
            dismissButton = { TextButton(onClick = { rebootAsk = false }) { Text(stringResource(R.string.later)) } },
        )
    }
}

@Composable
private fun ExecutionSummary(op: FlashOps.Op, status: ExecutionStatus) {
    val execution by op.log.execution.collectAsStateWithLifecycle()
    val scheme = MaterialTheme.colorScheme
    val transition = motion
    AnimatedContent(status, transitionSpec = { transition.fadeThrough() }, label = "Flash result") { stage ->
        val color = when (stage) {
            ExecutionStatus.RUNNING -> scheme.secondaryContainer
            ExecutionStatus.SUCCEEDED -> scheme.tertiaryContainer
            ExecutionStatus.FAILED -> scheme.errorContainer
        }
        val onColor = when (stage) {
            ExecutionStatus.RUNNING -> scheme.onSecondaryContainer
            ExecutionStatus.SUCCEEDED -> scheme.onTertiaryContainer
            ExecutionStatus.FAILED -> scheme.onErrorContainer
        }
        val progress = execution?.overall ?: 0f
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = color, contentColor = onColor) {
            Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    when (stage) {
                        ExecutionStatus.RUNNING -> Icon(Icons.Rounded.Info, null)
                        ExecutionStatus.SUCCEEDED -> Icon(Icons.Rounded.CheckCircle, null, tint = AppTheme.ext.success)
                        ExecutionStatus.FAILED -> Icon(Icons.Rounded.Warning, null)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(when (stage) {
                            ExecutionStatus.RUNNING -> execution?.step?.label() ?: R.string.flash_running
                            ExecutionStatus.SUCCEEDED -> R.string.flash_complete
                            ExecutionStatus.FAILED -> R.string.flash_operation_failed
                        }), style = MaterialTheme.typography.titleMediumEmphasized)
                        op.manualTarget?.let { target ->
                            val currentTarget = execution?.target?.takeIf { stage == ExecutionStatus.RUNNING }
                            val targetLabel = currentTarget ?: target.target?.let {
                                if (target.anyKernel) stringResource(R.string.flash_active_slot_value, it) else it
                            }
                            Text(listOfNotNull(target.fileName, targetLabel).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (stage == ExecutionStatus.RUNNING) {
                        Text(stringResource(R.string.flash_percent, (progress * 100).toInt().coerceAtMost(99)), style = MaterialTheme.typography.labelLarge)
                    }
                }
                when (stage) {
                    ExecutionStatus.RUNNING -> FlashProgress(progress, onColor)
                    ExecutionStatus.SUCCEEDED -> Text(stringResource(if (op.manualTarget?.anyKernel == true)
                        R.string.flash_ak3_finished else R.string.flash_done), style = MaterialTheme.typography.bodySmall)
                    ExecutionStatus.FAILED -> {
                        Text(op.message ?: stringResource(R.string.flash_unknown_error), style = MaterialTheme.typography.bodySmall)
                        if (execution?.step in setOf(FlashStep.WRITE, FlashStep.VERIFY_WRITE, FlashStep.INSTALL)) {
                            Text(stringResource(R.string.flash_review_recovery), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun FlashProgress(progress: Float, color: Color) {
    val reduced = LocalReducedMotion.current
    val level = animateFloatAsState(progress, MaterialTheme.motionScheme.fastEffectsSpec(), label = "Flash progress")
    LinearWavyProgressIndicator(
        progress = { (if (reduced) progress else level.value).coerceIn(0.04f, 1f) },
        modifier = Modifier.fillMaxWidth().height(14.dp),
        color = color,
        trackColor = color.copy(alpha = 0.24f),
    )
}

@Composable
private fun ExecutionSteps(op: FlashOps.Op, status: ExecutionStatus) {
    val anyKernel = op.manualTarget?.anyKernel == true
    val backup = op.manualTarget?.backup != false
    val steps = when {
        anyKernel && backup -> installerSteps
        anyKernel -> installerDirectSteps
        backup -> rawSteps
        else -> rawDirectSteps
    }
    val activeStep by remember(op.log) {
        op.log.execution.map { execution ->
            val stage = execution?.step
            if (anyKernel && stage == FlashStep.VERIFY_BACKUP) FlashStep.BACKUP else stage
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(null)
    val current = steps.indexOf(activeStep)
    FlashSection(R.string.flash_execution_steps)
    FlashSurface {
        steps.forEachIndexed { index, step ->
            val complete = status == ExecutionStatus.SUCCEEDED || index < current
            val running = status == ExecutionStatus.RUNNING && index == current
            val failed = status == ExecutionStatus.FAILED && index == current
            Row(Modifier.fillMaxWidth().padding(vertical = Space.xxs), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                if (running) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = Space.xxs)
                else Icon(when {
                    complete -> Icons.Rounded.CheckCircle
                    failed -> Icons.Rounded.Warning
                    else -> Icons.Rounded.RadioButtonUnchecked
                }, null, Modifier.size(18.dp), tint = when {
                    complete -> AppTheme.ext.success
                    failed -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.outline
                })
                Text(stringResource(if (anyKernel && step == FlashStep.BACKUP) R.string.flash_step_backup_installer else step.label()),
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(when {
                    complete -> R.string.done
                    running -> R.string.flash_step_running
                    failed -> R.string.flash_step_failed
                    else -> R.string.flash_step_pending
                }), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun FlashLogView(log: FlashLog) {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val copy = rememberFlashCopy()
    val lines by log.lines.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(false) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            val snapshot = log.lines.value
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val stream = ctx.contentResolver.openOutputStream(uri) ?: error("No log destination")
                        stream.bufferedWriter().use { writer ->
                            snapshot.forEachIndexed { index, line ->
                                if (index > 0) writer.append('\n')
                                writer.append(line)
                            }
                        }
                    }.isSuccess
                }
                if (!ok) snackbar.showSnackbar(resources.getString(R.string.save_failed))
            }
        }
    }
    val copyAll: () -> Unit = {
        val snapshot = log.lines.value
        scope.launch { copy(withContext(Dispatchers.Default) { snapshot.joinToString("\n") }) }
    }
    val share: () -> Unit = {
        val snapshot = log.lines.value
        scope.launch {
            val shared = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(ctx.cacheDir, "flash_share").apply { mkdirs() }
                    dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 24 * 60 * 60_000L }
                        ?.forEach { it.delete() }
                    val file = File.createTempFile("flash-", ".log", dir)
                    file.bufferedWriter().use { writer ->
                        snapshot.forEachIndexed { index, line ->
                            if (index > 0) writer.append('\n')
                            writer.append(line)
                        }
                    }
                    FileProvider.getUriForFile(ctx, "${ctx.packageName}.flash-log", file)
                }.getOrNull()
            }
            if (shared == null) snackbar.showSnackbar(resources.getString(R.string.flash_share_failed))
            else {
                val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, shared).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.clipData = ClipData.newRawUri("KernelPilot flash log", shared)
                if (runCatching { ctx.startActivity(Intent.createChooser(intent, resources.getString(R.string.flash_share_log))) }.isFailure) {
                    snackbar.showSnackbar(resources.getString(R.string.flash_share_failed))
                }
            }
        }
    }
    FlashSection(R.string.flash_log) {
        IconAction(Icons.Rounded.ContentCopy, stringResource(R.string.copy), copyAll, enabled = lines.isNotEmpty())
        IconAction(Icons.Rounded.Share, stringResource(R.string.flash_share_log), share, enabled = lines.isNotEmpty())
        IconAction(Icons.Rounded.Fullscreen, stringResource(R.string.flash_expand_viewer), { expanded = true }, enabled = lines.isNotEmpty())
    }
    FlashSurface {
        FlashLogPane(lines, Modifier.fillMaxWidth().height(256.dp))
    }
    if (expanded) FlashViewerDialog(stringResource(R.string.flash_log), { expanded = false }, actions = {
        IconAction(Icons.Rounded.ContentCopy, stringResource(R.string.copy), copyAll)
        IconAction(Icons.Rounded.Share, stringResource(R.string.flash_share_log), share)
        IconAction(Icons.Rounded.FileDownload, stringResource(R.string.export), { exporter.launch("kernelpilot-flash.log") })
    }) {
        FlashLogPane(lines, Modifier.weight(1f).fillMaxWidth())
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FlashLogPane(lines: List<String>, modifier: Modifier) {
    val list = rememberLazyListState()
    val selection = remember { SelectionState() }
    var following by rememberSaveable { mutableStateOf(true) }

    LaunchedEffect(list) {
        list.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) following = false
        }
    }
    LaunchedEffect(list) {
        snapshotFlow {
            list.layoutInfo.totalItemsCount > 0 && !list.canScrollBackward && !list.isScrollInProgress
        }.collect { atLatest ->
            if (atLatest) following = true
        }
    }
    LaunchedEffect(lines.size, following) {
        if (following && lines.isNotEmpty()) {
            snapshotFlow { !list.isScrollInProgress && selection.selectedTexts.isEmpty() }.first { it }
            list.requestScrollToItem(0)
        }
    }

    Column(modifier) {
        if (lines.isEmpty()) {
            Text(stringResource(R.string.flash_waiting_log), style = MaterialTheme.typography.bodySmall)
        } else {
            SelectionContainer(state = selection, modifier = Modifier.weight(1f)) {
                LazyColumn(
                    state = list, reverseLayout = true, modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(Space.xxs, Alignment.Top),
                ) {
                    itemsIndexed(lines.asReversed(), key = { index, _ -> lines.lastIndex - index }) { _, line ->
                        TerminalLine(line)
                    }
                }
            }
        }
    }
}

@Composable
internal fun FlashViewerDialog(title: String, onClose: () -> Unit, actions: @Composable () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(Space.gutter), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                FlashTitle(title) { IconAction(Icons.Rounded.Close, stringResource(R.string.done), onClose) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions() }
                content()
            }
        }
    }
}

@Composable
private fun TerminalLine(message: String) {
    val color = when {
        message.contains("FAILED", ignoreCase = true) || "] ERROR:" in message -> MaterialTheme.colorScheme.error
        message.contains("verified", ignoreCase = true) || "SHA-256" in message -> AppTheme.ext.success
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(message, style = AppTheme.ext.monoSmall, color = color, modifier = Modifier.fillMaxWidth())
}
