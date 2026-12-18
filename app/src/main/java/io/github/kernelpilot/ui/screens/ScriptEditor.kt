package io.github.kernelpilot.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.then
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import io.github.kernelpilot.R
import io.github.kernelpilot.graph
import io.github.kernelpilot.scripts.SCRIPT_SIZE_LIMIT
import io.github.kernelpilot.ui.components.IconAction
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.LocalNav
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val shellTemplate = "#!/system/bin/sh\n"

@Composable
fun ScriptEditorScreen(filename: String?) {
    val scripts = graph.scripts
    val resources = androidx.compose.ui.platform.LocalResources.current
    val snackbar = LocalSnackbar.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    var original by remember(filename) { mutableStateOf(if (filename == null) shellTemplate else null) }
    var loadError by remember(filename) { mutableStateOf<String?>(null) }
    var tryAgain by remember { mutableIntStateOf(0) }
    LaunchedEffect(filename, tryAgain) {
        if (filename != null) {
            loadError = null
            try { original = scripts.read(filename) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { loadError = e.message ?: resources.getString(R.string.script_missing) }
        }
    }
    val initialName = filename?.removeSuffix(".sh").orEmpty()
    val heading = stringResource(if (filename == null) R.string.new_script else R.string.edit_script)

    SubmenuScaffold { pad ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad).imePadding().padding(
            start = Space.gutter, end = Space.gutter, top = Space.m, bottom = Space.s,
        )) {
            val originalText = original
            if (originalText == null) {
                Column(Modifier.fillMaxWidth()) {
                    SubmenuHeading(heading, horizontalPadding = 0.dp)
                    if (loadError == null) Loading(Modifier.size(64.dp))
                    else {
                        Text(loadError.orEmpty(), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { tryAgain++ }) { Text(stringResource(R.string.tool_retry)) }
                    }
                }
                return@BoxWithConstraints
            }
            val nameField = rememberSaveable(filename, saver = TextFieldState.Saver) {
                TextFieldState(initialName)
            }
            val name = nameField.text.toString()
            val editor = rememberTextFieldState(initialText = originalText)
            var saving by remember { mutableStateOf(false) }
            val modified by remember(originalText, initialName, nameField, editor) {
                derivedStateOf { nameField.text.toString().trim() != initialName || !originalText.contentEquals(editor.text) }
            }
            val valid = scripts.validName(name.trim())
            val canSave = valid && modified && !saving
            val saveAlpha by animateFloatAsState(
                if (canSave) 1f else 0.78f, MaterialTheme.motionScheme.fastEffectsSpec(),
            )
            val short = maxHeight < (295 * LocalDensity.current.fontScale.coerceAtMost(1.6f)).dp

            Column(
                Modifier.fillMaxSize().then(if (short) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Column(Modifier.weight(1f)) { SubmenuHeading(heading, horizontalPadding = 0.dp, bottomPadding = 0.dp) }
                    Button(
                        enabled = canSave, shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.graphicsLayer { alpha = saveAlpha },
                        onClick = {
                            val title = name.trim()
                            val contents = editor.text.toString()
                            saving = true
                            scope.launch {
                                try { scripts.save(title, contents, filename); nav.back() }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { snackbar.showSnackbar(e.message ?: resources.getString(R.string.save_failed)) }
                                finally { saving = false }
                            }
                        },
                    ) {
                        Icon(Icons.Rounded.Check, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.save), Modifier.padding(start = Space.xs))
                    }
                }
                ToolNameField(nameField, stringResource(R.string.script_name), name.isNotEmpty() && !valid)
                ShellEditor(editor, if (short) Modifier.height(200.dp) else Modifier.weight(1f), readOnly = saving)
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                    val color = MaterialTheme.colorScheme.onSurfaceVariant
                    Icon(Icons.Rounded.GppMaybe, null, Modifier.size(16.dp), tint = color)
                    Text(stringResource(R.string.script_root_warning), style = MaterialTheme.typography.bodySmall, color = color)
                }
            }
        }
    }
}

@Composable
private fun ShellEditor(state: TextFieldState, modifier: Modifier, readOnly: Boolean) {
    var wrap by rememberSaveable { mutableStateOf(true) }
    var indent by rememberSaveable { mutableStateOf(true) }
    val colors = MaterialTheme.colorScheme
    val vertical = rememberScrollState()
    val horizontal = rememberScrollState()
    val style = AppTheme.ext.mono.copy(color = colors.onSurface, textDirection = TextDirection.Ltr)
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var analysis by remember { mutableStateOf<ShellAnalysis?>(null) }
    LaunchedEffect(state) {
        snapshotFlow { state.text }.collectLatest { text ->
            analysis = withContext(Dispatchers.Default) { analyzeShell(text) { ensureActive() } }
        }
    }
    val output = remember(colors, state) {
        val palette = listOf(
            SpanStyle(color = colors.onSurfaceVariant),
            SpanStyle(color = colors.tertiary),
            SpanStyle(color = colors.secondary),
            SpanStyle(color = colors.primary),
        )
        OutputTransformation {
            val current = analysis
            if (current != null && current.source === state.text) {
                current.tokens.forEach { addStyle(palette[it.kind], it.start, it.end) }
            }
        }
    }
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surfaceContainer) {
        Column {
            Surface(color = colors.surfaceContainerHigh) {
                Row(
                    Modifier.fillMaxWidth().padding(start = Space.m),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Terminal, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.shell_script), Modifier.weight(1f).padding(start = Space.xs),
                        style = MaterialTheme.typography.labelLarge)
                    IconAction(Icons.AutoMirrored.Rounded.Undo, stringResource(R.string.script_undo),
                        onClick = { state.undoState.undo() }, enabled = !readOnly && state.undoState.canUndo)
                    IconAction(Icons.AutoMirrored.Rounded.Redo, stringResource(R.string.script_redo),
                        onClick = { state.undoState.redo() }, enabled = !readOnly && state.undoState.canRedo)
                    ToolOverflow(
                        (if (wrap) R.string.script_disable_wrap else R.string.script_enable_wrap) to { wrap = !wrap },
                        (if (indent) R.string.script_disable_indent else R.string.script_enable_indent) to { indent = !indent },
                        label = R.string.script_editor_options,
                    )
                }
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(Modifier.fillMaxWidth().weight(1f).padding(vertical = Space.s).clipToBounds()) {
                    LineNumberGutter({ layout }, analysis, vertical, style)
                    BasicTextField(
                        state,
                        modifier = Modifier.weight(1f).fillMaxSize().then(if (wrap) Modifier else Modifier.horizontalScroll(horizontal))
                            .padding(end = Space.m),
                        readOnly = readOnly, textStyle = style, cursorBrush = SolidColor(colors.primary),
                        inputTransformation = if (indent) indentedInput else scriptLengthLimit,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                        outputTransformation = output, scrollState = vertical,
                        onTextLayout = { layout = it() },
                    )
                }
            }
            Surface(color = colors.surfaceContainerHigh) {
                ShellStatus(state, analysis)
            }
        }
    }
}

@Composable
private fun ShellStatus(state: TextFieldState, analysis: ShellAnalysis?) {
    val selection = state.selection.end
    val text = state.text
    val starts = analysis?.takeIf { it.source === text }?.lineStarts
    // Keep the position current while a new highlight pass is running.
    val (line, start) = remember(starts, text, selection) {
        if (starts != null) {
            val index = lineIndex(starts, selection)
            index to starts[index]
        } else {
            var line = 0
            var start = 0
            for (i in 0 until selection) if (text[i] == '\n') { line++; start = i + 1 }
            line to start
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Space.m, vertical = Space.xs),
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Text(stringResource(R.string.shell_encoding), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
        Text(stringResource(R.string.shell_cursor, line + 1, selection - start + 1), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun LineNumberGutter(layout: () -> TextLayoutResult?, analysis: ShellAnalysis?, scroll: androidx.compose.foundation.ScrollState, style: TextStyle) {
    val measurer = rememberTextMeasurer(cacheSize = 64)
    val color = LocalContentColor.current.copy(alpha = 0.6f)
    val digits = (analysis?.lineStarts?.size ?: 1).toString().length.coerceAtLeast(2)
    val width = measurer.measure("0".repeat(digits), style).size.width
    val gutterWidth = with(LocalDensity.current) { width.toDp() } + Space.l
    Canvas(Modifier.width(gutterWidth).fillMaxSize().clipToBounds()) {
        val result = layout() ?: return@Canvas
        val starts = analysis?.lineStarts ?: return@Canvas
        val y = scroll.value.toFloat()
        val first = result.getLineForVerticalPosition(y)
        val last = result.getLineForVerticalPosition(y + size.height)
        for (visualLine in first..last) {
            val offset = result.getLineStart(visualLine)
            val index = lineIndex(starts, offset)
            if (starts[index] != offset) continue
            val number = measurer.measure((index + 1).toString(), style)
            drawText(
                number, color = color,
                topLeft = Offset(size.width - Space.s.toPx() - number.size.width,
                    result.getLineBaseline(visualLine) - number.firstBaseline - y),
            )
        }
    }
}

private val scriptLengthLimit = InputTransformation.maxLengthReject(SCRIPT_SIZE_LIMIT)

private val indentedInput = InputTransformation {
    if (changes.changeCount != 1) return@InputTransformation
    val range = changes.getRange(0)
    if (range.length != 1 || charAt(range.min) != '\n') return@InputTransformation
    val text = asCharSequence()
    val start = if (range.min == 0) 0 else text.lastIndexOf('\n', range.min - 1) + 1
    var end = start
    while (end < range.min && (text[end] == ' ' || text[end] == '\t')) end++
    if (end > start) {
        replace(range.max, range.max, text.subSequence(start, end).toString())
        placeCursorBeforeCharAt(range.max + end - start)
    }
}.then(scriptLengthLimit)

private data class ShellToken(val start: Int, val end: Int, val kind: Int)
private data class ShellAnalysis(val source: CharSequence, val lineStarts: IntArray, val tokens: List<ShellToken>)

private val shellTokens = Regex(
    """(?<![^\s;|&()])#[^\r\n]*|'[^']*'|"(?:\\[\s\S]|[^"\\])*+"|\$\{[^{}\r\n]*+\}|\$[A-Za-z_][A-Za-z_0-9]*|\$[0-9?#!@*_$!-]|\b(?:if|then|else|elif|fi|for|in|do|done|while|until|case|esac|function|return|exit|export|local|readonly|unset|set|shift|break|continue)\b"""
)

private fun analyzeShell(text: CharSequence, checkActive: () -> Unit): ShellAnalysis {
    val lineStarts = IntArray(text.count { it == '\n' } + 1)
    var line = 1
    for (i in text.indices) {
        if (text[i] == '\n') lineStarts[line++] = i + 1
    }
    // Bound the amount of styling Compose must lay out for large imported scripts.
    val tokens = shellTokens.findAll(text).take(4_000).map {
        checkActive()
        val kind = when (text[it.range.first]) {
            '#' -> 0
            '"', '\'' -> 1
            '$' -> 2
            else -> 3
        }
        ShellToken(it.range.first, it.range.last + 1, kind)
    }.toList()
    return ShellAnalysis(text, lineStarts, tokens)
}

private fun lineIndex(starts: IntArray, offset: Int): Int {
    val found = starts.binarySearch(offset)
    return if (found >= 0) found else -found - 2
}
