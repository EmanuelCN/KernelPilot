package io.github.kernelpilot.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.R
import io.github.kernelpilot.data.ScriptTileConfig
import io.github.kernelpilot.data.ScriptTileIcon
import io.github.kernelpilot.scripts.scriptTileIconRes
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ScriptTileCard(
    tile: ScriptTileConfig,
    missingScript: String?,
    modifier: Modifier,
    onEdit: () -> Unit,
    onAdd: () -> Unit,
    onDelete: () -> Unit,
) {
    val scriptName = tile.script.removeSuffix(".sh")
    val detail = when {
        missingScript != null -> stringResource(R.string.script_tile_missing, missingScript.removeSuffix(".sh"))
        tile.reviewRequired -> stringResource(R.string.script_tile_review)
        tile.offScript != null -> stringResource(R.string.script_tile_toggle_mode)
        tile.name != scriptName -> scriptName
        else -> null
    }
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.fillMaxWidth().heightIn(min = 100.dp).padding(bottom = Space.s)) {
            Row(
                Modifier.fillMaxWidth().padding(start = Space.m),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Icon(painterResource(tile.icon.scriptTileIconRes), null, Modifier.size(20.dp))
                if (missingScript == null && !tile.reviewRequired) {
                    ToolOverflow(
                        R.string.script_tile_edit to onEdit,
                        R.string.script_tile_add_to_qs to onAdd,
                        R.string.script_tile_delete to onDelete,
                    )
                } else {
                    ToolOverflow(R.string.script_tile_edit to onEdit, R.string.script_tile_delete to onDelete)
                }
            }
            Column(Modifier.padding(horizontal = Space.m)) {
                Text(tile.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detail != null) {
                    Text(detail, style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun ScriptTileSheet(
    slot: Int?,
    existing: ScriptTileConfig?,
    initialScript: String,
    filenames: List<String>,
    onDismiss: () -> Unit,
    onSave: suspend (Int?, ScriptTileConfig) -> Int,
    onCreated: (Int, ScriptTileConfig) -> Unit,
) {
    var script by rememberSaveable(slot, initialScript) { mutableStateOf(initialScript) }
    var offScript by rememberSaveable(slot, initialScript) { mutableStateOf(existing?.offScript) }
    var toggleMode by rememberSaveable(slot, initialScript) { mutableStateOf(existing?.offScript != null) }
    val nameField = rememberSaveable(slot, initialScript, saver = TextFieldState.Saver) {
        TextFieldState(existing?.name ?: initialScript.removeSuffix(".sh"))
    }
    val name = nameField.text.toString()
    var icon by rememberSaveable(slot, initialScript) { mutableStateOf(existing?.icon ?: ScriptTileIcon.TERMINAL) }
    var pickerLabel by rememberSaveable { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val genericError = stringResource(R.string.save_failed)
    val title = stringResource(if (slot == null) R.string.script_tile_add else R.string.script_tile_edit)
    val enabled = script in filenames && (!toggleMode || offScript in filenames) &&
        ScriptTileConfig.validName(name.trim()) && !saving

    AppSheet(onDismiss = onDismiss) { close ->
        val picking = pickerLabel
        if (picking != null) {
            val pickingOff = picking == R.string.script_tile_off_script
            Row(Modifier.fillMaxWidth().padding(horizontal = Space.gutter), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(picking), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = { pickerLabel = null }) { Text(stringResource(R.string.cancel)) }
            }
            LazyColumn(Modifier.heightIn(max = 360.dp).padding(bottom = Space.m)) {
                itemsIndexed(filenames, key = { _, file -> file }, contentType = { _, _ -> "script" }) { index, file ->
                    Segment(index, filenames.size, file.removeSuffix(".sh"),
                        leading = { RadioButton(selected = file == if (pickingOff) offScript else script, onClick = null) },
                        onClick = {
                            if (pickingOff) {
                                offScript = file
                            } else {
                                if (name == script.removeSuffix(".sh")) nameField.setTextAndPlaceCursorAtEnd(file.removeSuffix(".sh"))
                                script = file
                            }
                            pickerLabel = null
                        })
                }
            }
        } else {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Space.gutter)
                    .padding(bottom = Space.l),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = !toggleMode, onClick = { toggleMode = false }, enabled = !saving,
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    ) { Text(stringResource(R.string.script_tile_single_mode)) }
                    SegmentedButton(
                        selected = toggleMode, onClick = { toggleMode = true }, enabled = !saving,
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    ) { Text(stringResource(R.string.script_tile_toggle_mode)) }
                }
                val scriptLabel = if (toggleMode) R.string.script_tile_on_script else R.string.script_tile_assigned_script
                ScriptAssignmentButton(scriptLabel, script, filenames, !saving) { pickerLabel = scriptLabel }
                if (toggleMode) {
                    ScriptAssignmentButton(R.string.script_tile_off_script, offScript, filenames, !saving) {
                        pickerLabel = R.string.script_tile_off_script
                    }
                }
                if (existing?.reviewRequired == true) {
                    Text(stringResource(R.string.script_tile_review_note), style = MaterialTheme.typography.bodySmall)
                }
                ToolNameField(nameField, stringResource(R.string.script_tile_name),
                    name.isNotEmpty() && !ScriptTileConfig.validName(name.trim()))

                Text(stringResource(R.string.script_tile_icon), style = MaterialTheme.typography.labelMedium)
                Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                    ScriptTileIcon.entries.forEach { option ->
                        val selected = option == icon
                        val colors = MaterialTheme.colorScheme
                        Surface(
                            modifier = Modifier.weight(1f).height(48.dp),
                            color = if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
                            contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Box(
                                Modifier.selectable(selected, enabled = !saving, role = Role.RadioButton) { icon = option },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(painterResource(option.scriptTileIconRes), stringResource(option.label), Modifier.size(20.dp))
                            }
                        }
                    }
                }
                Text(stringResource(R.string.script_tile_preview), style = MaterialTheme.typography.labelMedium)
                Surface(
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = MaterialTheme.shapes.large,
                ) {
                    Row(
                        Modifier.heightIn(min = 48.dp).padding(horizontal = Space.m, vertical = Space.s),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        Icon(painterResource(icon.scriptTileIconRes), null, Modifier.size(20.dp))
                        Text(name.ifBlank { script.removeSuffix(".sh") }, style = MaterialTheme.typography.labelLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Button(
                    onClick = {
                        if (!saving) {
                            saving = true
                            error = null
                            val config = ScriptTileConfig(script, name.trim(), icon, offScript = offScript.takeIf { toggleMode })
                            scope.launch {
                                try {
                                    val saved = onSave(slot, config)
                                    close { if (slot == null) onCreated(saved, config) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = e.message ?: genericError
                                    saving = false
                                }
                            }
                        }
                    },
                    enabled = enabled, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(if (slot == null) R.string.script_tile_create_and_add else R.string.save))
                }
            }
        }
    }
}

@Composable
private fun ScriptAssignmentButton(
    @StringRes label: Int,
    script: String?,
    filenames: List<String>,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val displayName = when {
        script == null -> stringResource(R.string.script_tile_select_script)
        script !in filenames -> stringResource(R.string.script_tile_missing, script.removeSuffix(".sh"))
        else -> script.removeSuffix(".sh")
    }
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    FilledTonalButton(
        onClick = onClick, modifier = Modifier.fillMaxWidth(),
        enabled = enabled && filenames.isNotEmpty(), shapes = ButtonDefaults.shapes(),
    ) {
        Icon(painterResource(R.drawable.ic_qs_terminal), null, Modifier.size(18.dp))
        Text(displayName, Modifier.weight(1f).padding(start = Space.s), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(18.dp))
    }
}

@get:StringRes
private val ScriptTileIcon.label: Int get() = when (this) {
    ScriptTileIcon.TERMINAL -> R.string.script_tile_icon_terminal
    ScriptTileIcon.BOLT -> R.string.script_tile_icon_bolt
    ScriptTileIcon.CHIP -> R.string.script_tile_icon_chip
    ScriptTileIcon.GAME -> R.string.script_tile_icon_game
    ScriptTileIcon.BATTERY -> R.string.script_tile_icon_battery
    ScriptTileIcon.ROCKET -> R.string.script_tile_icon_rocket
}
