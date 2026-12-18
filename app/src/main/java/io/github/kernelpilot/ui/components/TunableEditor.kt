package io.github.kernelpilot.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.Validation
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.kernel.XiaomiThermalProfiles
import io.github.kernelpilot.kernel.khz
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space

/**
 * Bottom sheet editor for one kernel setting. Offers only valid input: the kernel's own list of
 * supported values when it has one, a two-way toggle for switches, otherwise a validated field.
 * Frequency limits only list values that keep min <= max ([partnerKhz]).
 */
@Composable
fun TunableEditorSheet(
    t: Tunable,
    boot: Boolean,
    onBoot: (Boolean) -> Unit,
    onApply: (String) -> Unit,
    onDismiss: () -> Unit,
    partnerKhz: Long? = null,
    onRead: () -> Unit = {},
    title: String = t.spec.label,
) {
    AppSheet(onDismiss) { close ->
        TunableEditorContent(t, boot, onBoot, onApply, close, partnerKhz, onRead, title = title)
    }
}

@Composable
internal fun TunableEditorContent(
    t: Tunable,
    boot: Boolean,
    onBoot: (Boolean) -> Unit,
    onApply: (String) -> Unit,
    close: (() -> Unit) -> Unit,
    partnerKhz: Long? = null,
    onRead: () -> Unit = {},
    initialText: String? = null,
    title: String = t.spec.label,
    actions: (@Composable () -> Unit)? = null,
) {
    val writable = t.availability == Availability.WRITABLE
    val fullHeight = t.spec.id == XiaomiThermalProfiles.tunableId
    val sheetContent = when {
        fullHeight -> Modifier.fillMaxHeight()
        actions != null -> Modifier.imePadding().verticalScroll(rememberScrollState())
        else -> Modifier
    }
    // The write starts at once; the sheet slides away while it runs.
    val applyAndClose: (String) -> Unit = { v -> onApply(v); close {} }
    Column(sheetContent.fillMaxWidth().navigationBarsPadding().padding(bottom = Space.l)) {
        Column(Modifier.padding(horizontal = Space.xl)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Text(title, Modifier.alignByBaseline(), style = MaterialTheme.typography.headlineSmall)
                if (!t.spec.writeOnly) {
                    Text(stringResource(R.string.current_value, t.display), Modifier.alignByBaseline(),
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(t.spec.path, style = AppTheme.ext.monoSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Space.xs))
            t.spec.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = Space.xs)) }
        }
        if (t.availability == Availability.DEFERRED) {
            Text(stringResource(R.string.editor_deferred), modifier = Modifier.padding(Space.xl), style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth().padding(horizontal = Space.xl), horizontalArrangement = Arrangement.End) {
                Button(onClick = { onRead(); close {} }) { Text(stringResource(R.string.read_value)) }
            }
            return@Column
        }
        if (!writable) {
            Text(
                stringResource(when (t.availability) {
                    Availability.NEEDS_ROOT -> R.string.editor_needs_root
                    Availability.READ_ONLY -> R.string.editor_read_only
                    else -> R.string.editor_unavailable
                }),
                modifier = Modifier.padding(Space.xl), style = MaterialTheme.typography.bodyMedium,
            )
            actions?.invoke()
            return@Column
        }
        val choices = when {
            t.spec.kind == ValueKind.FREQ && partnerKhz != null -> t.choices.filter { c ->
                val k = c.toLongOrNull()?.let { t.spec.khz(it) } ?: return@filter true
                if (t.spec.isMax) k >= partnerKhz else k <= partnerKhz
            }
            else -> t.choices
        }
        when {
            t.spec.kind == ValueKind.BOOL && choices.isEmpty() || t.spec.kind == ValueKind.BOOL && choices == listOf("0", "1") ->
                BoolEditor(t, applyAndClose)
            choices.isNotEmpty() -> ChoiceEditor(
                t, choices, applyAndClose,
                modifier = if (fullHeight) Modifier.weight(1f) else Modifier.heightIn(max = 420.dp),
            )
            else -> TextEditor(t, applyAndClose, initialText, pairedButtons = actions != null)
        }
        actions?.invoke()
        if (t.showsBootControl(boot)) Row(Modifier.fillMaxWidth().padding(horizontal = Space.xl, vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.apply_on_boot), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.apply_on_boot_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AppSwitch(checked = boot, onCheckedChange = onBoot)
        }
    }
}

@Composable
private fun BoolEditor(t: Tunable, onApply: (String) -> Unit) {
    val on = t.value == "1" || t.value == "Y"
    val yn = t.value == "Y" || t.value == "N"
    Row(Modifier.fillMaxWidth().padding(Space.xl), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        ToggleButton(checked = !on, onCheckedChange = { onApply(if (yn) "N" else "0") }, modifier = Modifier.weight(1f),
            shapes = ButtonGroupDefaults.connectedLeadingButtonShapes()) { Text(stringResource(R.string.disabled)) }
        ToggleButton(checked = on, onCheckedChange = { onApply(if (yn) "Y" else "1") }, modifier = Modifier.weight(1f),
            shapes = ButtonGroupDefaults.connectedTrailingButtonShapes()) { Text(stringResource(R.string.enabled)) }
    }
}

@Composable
private fun ChoiceEditor(t: Tunable, choices: List<String>, onApply: (String) -> Unit, modifier: Modifier) {
    LazyColumn(modifier.padding(top = Space.m)) {
        itemsIndexed(choices, key = { _, c -> c }) { i, c ->
            val selected = c == t.value
            SegmentedListItem(
                selected = selected, onClick = { onApply(c) },
                shapes = ListItemDefaults.segmentedShapes(i, choices.size),
                modifier = Modifier.padding(horizontal = Space.gutter).padding(bottom = Space.segment),
                leadingContent = { RadioButton(selected = selected, onClick = null) },
            ) { Text(t.displayChoice(c)) }
        }
    }
}

@Composable
private fun TextEditor(t: Tunable, onApply: (String) -> Unit, initialText: String?, pairedButtons: Boolean) {
    val original by produceState<String?>(null, t.spec.id, t.spec.path, t.value) {
        value = graph.originalValue(t.spec, t.value)
    }
    val field = rememberSaveable(t.spec.id, t.spec.path, saver = TextFieldState.Saver) {
        TextFieldState(initialText ?: if (t.spec.kind == ValueKind.BYTES) {
            t.value?.toLongOrNull()?.let { "${it / 1_048_576}M" }.orEmpty()
        } else t.value.orEmpty())
    }
    val text = field.text.toString()
    val numeric = t.spec.kind in setOf(ValueKind.INT, ValueKind.FREQ, ValueKind.KIB, ValueKind.MS, ValueKind.NS)
    val signed = t.spec.range?.first?.let { it < 0 } == true
    val value = if (t.spec.kind == ValueKind.BYTES) Parse.sizeBytes(text)?.toString() ?: "" else text.trim()
    val validation = remember(t, value) { graph.tunables.validate(t, value) }
    val error = (validation as? Validation.Invalid)?.reason
    Column(Modifier.padding(horizontal = Space.xl, vertical = Space.m)) {
        OutlinedTextField(
            state = field, lineLimits = TextFieldLineLimits.SingleLine, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.new_value)) },
            supportingText = if (pairedButtons && error == null) null else { {
                Text(error ?: when {
                    t.spec.kind == ValueKind.BYTES -> stringResource(R.string.size_hint)
                    t.spec.range != null -> stringResource(R.string.range_hint, t.spec.range.first, t.spec.range.last)
                    else -> ""
                })
            } },
            isError = error != null && text.isNotEmpty(),
            keyboardOptions = KeyboardOptions(keyboardType = if (numeric && !signed) KeyboardType.Number else KeyboardType.Ascii, imeAction = ImeAction.Done),
        )
        val reset = { field.setTextAndPlaceCursorAtEnd(original.orEmpty()) }
        val apply = { onApply(value) }
        if (pairedButtons) {
            Row(Modifier.fillMaxWidth().padding(top = Space.m), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                FilledTonalButton(onClick = reset, enabled = original != null, modifier = Modifier.weight(1f),
                    shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.reset)) }
                Button(onClick = apply, enabled = error == null, modifier = Modifier.weight(1f),
                    shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.apply)) }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = reset, enabled = original != null) { Text(stringResource(R.string.reset)) }
                Button(onClick = apply, enabled = error == null) { Text(stringResource(R.string.apply)) }
            }
        }
    }
}
