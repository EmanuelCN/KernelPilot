package io.github.kernelpilot.ui.screens

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.flash.ImageKind
import io.github.kernelpilot.flash.Partition
import io.github.kernelpilot.flash.PartitionLayout
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.IconAction
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motion
import kotlinx.coroutines.launch

@Composable
fun ManualFlasherScreen() {
    val vm: FlashViewModel = viewModel()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val active by vm.operations.collectAsStateWithLifecycle()
    val operation = active?.takeIf { it.kind == FlashViewModel.KIND }
    val showHelp by graph.settings.flow(Settings.flashShowHelp).collectAsStateWithLifecycle(true)
    val autoBackup by graph.settings.flow(Settings.flashAutoBackup).collectAsStateWithLifecycle(Settings.flashAutoBackup.default)
    val flashDirectly by graph.settings.flow(Settings.flashDirectly).collectAsStateWithLifecycle(Settings.flashDirectly.default)
    val scope = rememberCoroutineScope()
    var help by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::pick) }
    val transition = motion
    val launchPicker = { picker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
    val triggerFlash: (Boolean) -> Unit = { rebootAfter ->
        if (flashDirectly) vm.run(backupEnabled = autoBackup, rebootAfter = rebootAfter, direct = true)
        else vm.confirm(rebootAfter = rebootAfter)
    }

    FlashPage(footer = if (operation == null && (ui.picked is Picked.Image || ui.picked is Picked.Ak3)) {
        {
            val enabled = ui.canFlash && active?.running != true
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 290.dp || LocalDensity.current.fontScale > 1.4f
                if (stacked) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        FilledTonalButton(onClick = { triggerFlash(false) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Rounded.Bolt, null)
                            Text(stringResource(R.string.flash_action), Modifier.padding(start = Space.s), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Button(onClick = { triggerFlash(true) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Rounded.RestartAlt, null)
                            Text(stringResource(R.string.flash_and_reboot_action), Modifier.padding(start = Space.s), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        FilledTonalButton(onClick = { triggerFlash(false) }, enabled = enabled, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.Bolt, null)
                            Text(stringResource(R.string.flash_action), Modifier.padding(start = Space.xs), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Button(onClick = { triggerFlash(true) }, enabled = enabled, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.RestartAlt, null)
                            Text(stringResource(R.string.flash_and_reboot_action), Modifier.padding(start = Space.xs), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    } else null, scrollKey = operation?.log) {
        FlashTitle(stringResource(R.string.manual_flasher)) {
            IconAction(Icons.AutoMirrored.Rounded.HelpOutline, stringResource(R.string.flash_help), { help = true })
        }
        AnimatedContent(operation, transitionSpec = { transition.fadeThrough() }, contentKey = { it != null }, label = "Flash screen") { current ->
            if (current != null) {
                FlashOperation(current, vm)
            } else Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                AnimatedContent(ui.picked, transitionSpec = { transition.fadeThrough() }, contentKey = { it != null }, label = "Selected package") { picked ->
                    if (picked != null) {
                        FileCard(picked, active?.running != true, launchPicker)
                    } else {
                        ChooseFile(ui.inspecting, ui.copyProgress, (ui.layout != null || ui.layoutError) && active?.running != true, launchPicker)
                    }
                }
                if (active?.running == true || ui.busy) FlashNote(Icons.Rounded.Info, stringResource(R.string.flash_busy))
                if (ui.layoutError) FlashNote(Icons.Rounded.Warning, stringResource(R.string.layout_unavailable))
                when (val picked = ui.picked) {
                    null -> {
                        ui.layout?.let { DeviceInfo(it) }
                        if (ui.layout == null && !ui.layoutError) FlashNote(Icons.Rounded.HourglassEmpty, stringResource(R.string.flash_loading_layout))
                        FlashSection(R.string.flasher_options)
                        Column {
                            SwitchSegment(
                                0, 2, stringResource(R.string.flash_auto_backup), autoBackup,
                                { enabled -> scope.launch { graph.settings.set(Settings.flashAutoBackup, enabled) } },
                                supporting = stringResource(R.string.flash_auto_backup_summary),
                                horizontalPadding = 0.dp,
                            )
                            SwitchSegment(
                                1, 2, stringResource(R.string.flash_directly), flashDirectly,
                                { enabled -> scope.launch { graph.settings.set(Settings.flashDirectly, enabled) } },
                                supporting = stringResource(R.string.flash_directly_summary),
                                horizontalPadding = 0.dp,
                            )
                        }
                        if (showHelp) FlashNote(Icons.Rounded.Security, stringResource(R.string.flash_safety_short))
                    }
                    is Picked.Invalid -> FlashNote(Icons.Rounded.Warning, picked.reason, error = true)
                    is Picked.Image -> {
                        val targets = picked.targets(ui.layout)
                        TargetCard(ui.target, targets, ui.layout, vm::choose)
                        Compatibility(ui, vm::runChecks)
                        if (ui.target != null) {
                            if (autoBackup) FlashNote(Icons.Rounded.Security, stringResource(R.string.flash_backup_note))
                            else FlashNote(Icons.Rounded.Warning, stringResource(R.string.flash_no_backup_note))
                        }
                    }
                    is Picked.Ak3 -> {
                        FlashSection(R.string.flash_target)
                        FlashSurface {
                            Text(anyKernelTarget(ui.layout), style = MaterialTheme.typography.bodyMedium)
                            FlashValue(stringResource(R.string.devices), if (picked.info.deviceCheck)
                                picked.info.devices.joinToString() else stringResource(R.string.any_device))
                            picked.info.supportedVersions?.let { FlashValue(stringResource(R.string.android_versions), it) }
                        }
                        Compatibility(ui, vm::runChecks)
                        if (!autoBackup) FlashNote(Icons.Rounded.Warning, stringResource(R.string.flash_no_backup_note))
                        FlashNote(Icons.Rounded.Warning, stringResource(R.string.ak3_warning))
                    }
                }
            }
        }
    }

    if (help) AppDialog(
        onDismissRequest = { help = false }, title = { Text(stringResource(R.string.flash_help)) },
        text = { Text(stringResource(R.string.manual_flasher_help), Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { help = false }) { Text(stringResource(R.string.done)) } },
    )
    if (ui.confirming && ui.canFlash && operation == null) {
        ConfirmFlash(ui, autoBackup, active?.running != true, { vm.run(backupEnabled = autoBackup) }, vm::cancel)
    }
}

@Composable
private fun ChooseFile(inspecting: Boolean, progress: Float?, enabled: Boolean, onChoose: () -> Unit) {
    FlashSurface {
        Column(Modifier.fillMaxWidth().padding(vertical = Space.m), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.s)) {
            FileBadge()
            Text(stringResource(R.string.flash_select_file), style = MaterialTheme.typography.titleMediumEmphasized,
                textAlign = TextAlign.Center)
            Text(stringResource(R.string.flash_file_formats), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            if (inspecting) {
                FlashProgress(progress ?: 0f, MaterialTheme.colorScheme.primary)
                Text(stringResource(R.string.flash_inspecting), style = MaterialTheme.typography.bodySmall)
            } else FilledTonalButton(onClick = onChoose, enabled = enabled) {
                Icon(Icons.Rounded.FolderOpen, null)
                Text(stringResource(R.string.choose_file), Modifier.padding(start = Space.s))
            }
        }
    }
}

@Composable
private fun FileBadge() {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
        Icon(Icons.Rounded.Description, null, Modifier.padding(Space.s).size(24.dp))
    }
}

@Composable
private fun FileCard(file: Picked, canChange: Boolean, onChange: () -> Unit) {
    val ctx = LocalContext.current
    var details by remember(file) { mutableStateOf(false) }
    val format = when (file) {
        is Picked.Ak3 -> "AnyKernel3"
        is Picked.Invalid -> stringResource(R.string.flash_unreadable_file)
        is Picked.Image -> stringResource(if (file.partitions == listOf("recovery")) R.string.recovery_image_type else when (file.info.kind) {
            ImageKind.BOOT -> R.string.flash_boot_image
            ImageKind.INIT_BOOT -> R.string.flash_init_boot_image
            ImageKind.VENDOR_BOOT -> R.string.flash_vendor_boot_image
            ImageKind.DTB -> R.string.flash_dtb_image
            ImageKind.DTBO -> R.string.flash_dtbo_image
            else -> R.string.raw_image
        })
    }
    val size = when (file) {
        is Picked.Image -> file.info.size
        is Picked.Ak3 -> file.size
        is Picked.Invalid -> null
    }
    FlashSurface {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically) {
            FileBadge()
            Column(Modifier.weight(1f)) {
                Text(file.name, style = MaterialTheme.typography.titleSmallEmphasized)
                Text(if (size == null) format else "$format · ${Formatter.formatShortFileSize(ctx, size)}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (file is Picked.Image) IconAction(Icons.Rounded.Info, stringResource(R.string.flash_image_details), { details = true })
            IconAction(Icons.Rounded.Refresh, stringResource(R.string.flash_change_file), onChange, enabled = canChange)
        }
    }
    if (details && file is Picked.Image) AppDialog(
        title = { Text(stringResource(R.string.flash_image_details)) }, onDismissRequest = { details = false },
        text = { Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            FlashValue(stringResource(R.string.image_type), format)
            FlashValue(stringResource(R.string.header_version), file.info.headerVersion?.toString() ?: "—")
            file.info.kernelFormat?.let { FlashValue(stringResource(R.string.kernel_format), it) }
            FlashValue(stringResource(R.string.size), pluralStringResource(R.plurals.flash_bytes,
                file.info.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), file.info.size))
            FlashValue(stringResource(R.string.avb_footer), stringResource(if (file.info.hasAvbFooter) R.string.yes else R.string.no))
        } },
        confirmButton = { TextButton(onClick = { details = false }) { Text(stringResource(R.string.done)) } },
    )
}

@Composable
private fun DeviceInfo(layout: PartitionLayout) {
    FlashSection(R.string.flash_device_info)
    FlashSurface {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            Column(Modifier.weight(1f)) {
                FlashValue(stringResource(R.string.flash_partition_scheme), when {
                    layout.virtualAb -> stringResource(R.string.flash_virtual_ab)
                    layout.abDevice -> "A/B"
                    else -> "A-only"
                })
            }
            if (layout.abDevice) Column(Modifier.weight(1f)) {
                FlashValue(stringResource(R.string.active_slot), layout.activeSlot.slotLabel().ifEmpty { "—" })
            }
        }
        FlashValue(stringResource(R.string.flash_partition_directory), layout.byNameDir, mono = true)
    }
}

private fun String.slotLabel() = removePrefix("_").uppercase()

@Composable
private fun TargetCard(target: Partition?, targets: List<Partition>, layout: PartitionLayout?, onSelect: (Partition) -> Unit) {
    val names = remember(targets) { targets.map { it.name }.distinct() }
    var menu by remember { mutableStateOf(false) }
    FlashSection(R.string.flash_target)
    FlashSurface {
        if (targets.isEmpty()) {
            Text(stringResource(R.string.no_matching_partition), color = MaterialTheme.colorScheme.error)
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.flash_partition), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                val label = target?.name ?: stringResource(R.string.flash_choose_partition)
                if (names.size == 1 && target != null) {
                    Text(label, style = AppTheme.ext.mono)
                } else Box {
                    FilledTonalButton(onClick = { menu = true }) {
                        Text(label)
                        Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.padding(start = Space.xs))
                    }
                    DropdownMenu(menu, { menu = false }) {
                        names.forEach { name ->
                            DropdownMenuItem(text = { Text(name, style = AppTheme.ext.mono) }, onClick = {
                                menu = false
                                val choices = targets.filter { it.name == name }
                                onSelect(choices.firstOrNull { it.slot == target?.slot }
                                    ?: choices.firstOrNull { it.slot == layout?.activeSlot } ?: choices.first())
                            })
                        }
                    }
                }
            }
            if (target != null) {
                val choices = targets.filter { it.name == target.name }
                val slotted = choices.filter { it.slot.isNotEmpty() }
                if (slotted.isNotEmpty()) {
                    Text(stringResource(R.string.flash_target_slot), style = MaterialTheme.typography.bodyMedium)
                    if (choices.size > 1) FlashChoices(choices, target, { slotChoice(it, layout) }, onSelect)
                    else Text(slotChoice(target, layout), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (names.contains("recovery")) Text(stringResource(R.string.recovery_target_hint), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun slotChoice(partition: Partition, layout: PartitionLayout?): String =
    when {
        partition.slot.isEmpty() -> stringResource(R.string.flash_no_slot)
        layout?.activeSlot.isNullOrEmpty() -> partition.slot.slotLabel()
        partition.slot == layout.activeSlot ->
            stringResource(R.string.flash_slot_active, partition.slot.slotLabel())
        else -> stringResource(R.string.flash_slot_inactive, partition.slot.slotLabel())
    }

@Composable
private fun anyKernelTarget(layout: PartitionLayout?): String = when {
    layout == null -> stringResource(R.string.flash_target_unknown)
    !layout.abDevice -> stringResource(R.string.flash_ak3_unslotted)
    layout.activeSlot.isBlank() -> stringResource(R.string.flash_ak3_unknown_slot)
    else -> stringResource(R.string.ak3_target, layout.activeSlot.slotLabel())
}

@Composable
private fun Compatibility(ui: FlashUi, onRetry: () -> Unit) {
    val checks = ui.checks
    val passing = checks.count { it.ok && !it.warning }
    FlashSection(R.string.flash_compatibility, if (checks.isEmpty()) null else
        stringResource(R.string.flash_checks_passed, passing, checks.size))
    FlashSurface {
        Column(Modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            if (checks.isEmpty()) {
                FlashNote(Icons.Rounded.HourglassEmpty, stringResource(if (ui.checking) R.string.flash_checking else R.string.flash_checks_pending))
            }
            checks.forEach { check ->
                val (icon, tint, status) = when {
                    !check.ok -> Triple(Icons.Rounded.Cancel, MaterialTheme.colorScheme.error, R.string.flash_step_failed)
                    check.warning -> Triple(Icons.Rounded.Warning, MaterialTheme.colorScheme.tertiary, R.string.flash_check_warning)
                    else -> Triple(Icons.Rounded.CheckCircle, AppTheme.ext.success, R.string.flash_check_passed)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.Top) {
                    Icon(icon, stringResource(status), Modifier.size(20.dp), tint = tint)
                    Column(Modifier.weight(1f)) {
                        Text(check.label, style = MaterialTheme.typography.bodyMedium)
                        Text(check.detail, style = if (check.detail.startsWith("/")) AppTheme.ext.monoSmall
                            else MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (checks.any { !it.ok }) {
                Text(stringResource(R.string.checks_failed), color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
            }
        }
    }
}

@Composable
private fun ConfirmFlash(ui: FlashUi, autoBackup: Boolean, canStart: Boolean, onFlash: () -> Unit, onDismiss: () -> Unit) {
    val target = ui.target
    val physical = ui.checks.firstOrNull { it.label == "Physical partition" && it.ok }?.detail
    val confirmLabel = when {
        autoBackup && ui.confirmReboot -> R.string.backup_flash_and_reboot
        autoBackup -> R.string.backup_and_flash
        ui.confirmReboot -> R.string.flash_and_reboot_action
        else -> R.string.flash_action
    }
    AppDialog(
        onDismissRequest = onDismiss, title = { Text(stringResource(R.string.confirm_flash)) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Text(ui.picked?.name.orEmpty(), style = MaterialTheme.typography.titleSmallEmphasized)
                if (target != null) {
                    FlashValue(stringResource(R.string.flash_partition), target.fullName, mono = true)
                    FlashValue(stringResource(R.string.flash_target_slot), slotChoice(target, ui.layout))
                    physical?.let { FlashValue(stringResource(R.string.flash_physical_path), it, mono = true) }
                    if (autoBackup) FlashNote(Icons.Rounded.Security, stringResource(R.string.flash_confirm_raw))
                    else FlashNote(Icons.Rounded.Warning, stringResource(R.string.flash_confirm_raw_no_backup))
                } else {
                    Text(anyKernelTarget(ui.layout), style = MaterialTheme.typography.bodyMedium)
                    if (autoBackup) {
                        val backups = ui.layout?.anyKernelBackupTargets().orEmpty().joinToString { it.fullName }
                        FlashNote(Icons.Rounded.Security, if (backups.isEmpty()) stringResource(R.string.flash_ak3_no_backups)
                            else stringResource(R.string.flash_confirm_ak3, backups))
                    } else {
                        FlashNote(Icons.Rounded.Warning, stringResource(R.string.flash_no_backup_note))
                    }
                    FlashNote(Icons.Rounded.Warning, stringResource(R.string.ak3_warning))
                }
                if (ui.confirmReboot) {
                    FlashNote(Icons.Rounded.RestartAlt, stringResource(R.string.flash_confirm_reboot_note))
                }
            }
        },
        confirmButton = { Button(onClick = onFlash, enabled = canStart) { Text(stringResource(confirmLabel)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun FlashValue(label: String, value: String, mono: Boolean = false) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, style = if (mono) AppTheme.ext.monoSmall else MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun FlashNote(icon: ImageVector, text: String, error: Boolean = false) {
    val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().padding(horizontal = Space.xs, vertical = Space.xs),
        horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.Top) {
        Icon(icon, null, Modifier.size(20.dp), tint = color)
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = color)
    }
}
