package io.github.kernelpilot.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.CapturedAnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import io.github.kernelpilot.R
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.KernelSource
import io.github.kernelpilot.flash.KernelConfigFile
import io.github.kernelpilot.flash.KernelUpdates
import io.github.kernelpilot.flash.hex
import io.github.kernelpilot.ui.components.IconAction
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class GeneratedConfig(val config: KernelConfigFile, val json: String, val valid: Boolean, val tooLarge: Boolean)

@Composable
fun SchemaGeneratorScreen() {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val name = rememberTextFieldState()
    val version = rememberTextFieldState()
    val url = rememberTextFieldState()
    val sha = rememberTextFieldState()
    var type by rememberSaveable { mutableStateOf("ak3") }
    var partition by rememberSaveable { mutableStateOf(KernelUpdates.imagePartitions.first()) }
    val changelog = rememberTextFieldState()
    val configUrl = rememberTextFieldState()
    var hashing by remember { mutableStateOf(false) }
    val shaText = sha.text.toString()
    var hashError by remember(shaText) { mutableStateOf<String?>(null) }
    val date = rememberSaveable { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) }
    val cfg = KernelConfigFile(
        configUrl = configUrl.text.toString().trim().ifBlank { null },
        kernel = KernelSource(
            name.text.toString().trim(), version.text.toString().trim(), url.text.toString().trim(),
            shaText.trim().ifBlank { null }, type, partition.takeIf { type == "image" },
            changelog.text.toString().trim().ifBlank { null }, date,
        ),
    )
    val urlValid = isCompleteHttpsUrl(cfg.kernel.url)
    val configUrlValid = cfg.configUrl == null || isCompleteHttpsUrl(cfg.configUrl)
    val checksumValid = cfg.kernel.sha256?.let(KernelUpdates::isChecksum) != false
    var generated by remember { mutableStateOf<GeneratedConfig?>(null) }
    LaunchedEffect(cfg) {
        generated = withContext(Dispatchers.Default) {
            val json = AppJson.encodeToString(KernelConfigFile.serializer(), cfg)
            GeneratedConfig(cfg, json, runCatching { KernelUpdates.validate(cfg) }.isSuccess,
                json.toByteArray().size > KernelUpdates.CONFIG_LIMIT_BYTES)
        }
    }
    val current = generated?.takeIf { it.config == cfg }
    val json = current?.json
    val valid = current?.valid == true && !current.tooLarge && urlValid && configUrlValid
    val transition = motion
    var saveSnapshot by rememberSaveable { mutableStateOf<String?>(null) }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val snapshot = saveSnapshot
        saveSnapshot = null
        if (uri != null && snapshot != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = ctx.contentResolver.openOutputStream(uri) ?: error("No export destination")
                    stream.bufferedWriter().use { it.write(snapshot) }
                }.isSuccess
            }
            snackbar.showSnackbar(resources.getString(if (ok) R.string.saved else R.string.save_failed))
        }
    }
    val hashPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !hashing) {
            hashing = true
            hashError = null
            scope.launch {
                try {
                    val checksum = withContext(Dispatchers.IO) {
                        val md = MessageDigest.getInstance("SHA-256")
                        val stream = ctx.contentResolver.openInputStream(uri) ?: error("No input stream")
                        stream.use { input ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                md.update(buffer, 0, count)
                            }
                        }
                        md.digest().hex()
                    }
                    sha.setTextAndPlaceCursorAtEnd(checksum)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    hashError = e.message.orEmpty()
                } finally {
                    hashing = false
                }
            }
        }
    }
    FlashPage {
        FlashTitle(stringResource(R.string.flash_generate_config)) {
            FilledTonalButton(onClick = { saveSnapshot = json; saver.launch("kernel-config.json") },
                enabled = valid && json != null && !hashing && saveSnapshot == null) {
                Icon(Icons.Rounded.Save, null)
                Text(stringResource(R.string.save_json), Modifier.padding(start = Space.xs))
            }
        }
        FlashSection(R.string.flash_kernel_information)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val nameField: @Composable (Modifier) -> Unit = { modifier ->
                ConfigInput(name, R.string.kernel_name, modifier,
                    error = R.string.flash_required_field.takeIf { name.text.isBlank() })
            }
            val versionField: @Composable (Modifier) -> Unit = { modifier ->
                ConfigInput(version, R.string.kernel_version_field, modifier,
                    error = R.string.flash_required_field.takeIf { version.text.isBlank() })
            }
            if (maxWidth < 320.dp || LocalDensity.current.fontScale > 1.3f) {
                Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    nameField(Modifier.fillMaxWidth())
                    versionField(Modifier.fillMaxWidth())
                }
            } else Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                nameField(Modifier.weight(1f))
                versionField(Modifier.weight(1f))
            }
        }
        Text(stringResource(R.string.kernel_version_hint), Modifier.padding(horizontal = Space.xs),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlashSection(R.string.package_type)
        ConfigInput(url, R.string.download_url,
            error = R.string.flash_https_error.takeUnless { urlValid }, keyboardType = KeyboardType.Uri, mono = true)
        ConfigInput(sha, R.string.flash_sha256_optional,
            error = R.string.flash_sha256_error.takeUnless { checksumValid }, mono = true, enabled = !hashing)
        FilledTonalButton(onClick = { hashPicker.launch(arrayOf("*/*")) }, enabled = !hashing) {
            Text(stringResource(R.string.flash_calculate_sha256))
        }
        if (hashing) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
        hashError?.let {
            Text(stringResource(R.string.flash_hash_failed, it), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
        FlashChoices(listOf("ak3", "image"), type, { if (it == "ak3") "AnyKernel3" else stringResource(R.string.raw_image) }) { type = it }
        AnimatedVisibility(type == "image", enter = transition.enterExpand(Alignment.Top), exit = transition.exitCollapse(Alignment.Top)) {
            var menu by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.flash_partition), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Box {
                    FilledTonalButton(onClick = { menu = true }) {
                        Text(partition, style = AppTheme.ext.mono)
                        Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.padding(start = Space.xs))
                    }
                    DropdownMenu(menu, { menu = false }) {
                        KernelUpdates.imagePartitions.forEach {
                            DropdownMenuItem(text = { Text(it, style = AppTheme.ext.mono) }, onClick = { partition = it; menu = false })
                        }
                    }
                }
            }
        }
        FlashSection(R.string.flash_update_sources)
        ConfigInput(changelog, R.string.changelog_url, keyboardType = KeyboardType.Uri, mono = true)
        ConfigInput(configUrl, R.string.config_url,
            error = R.string.flash_https_error.takeUnless { configUrlValid }, keyboardType = KeyboardType.Uri, mono = true)
        if (current?.tooLarge == true) Text(stringResource(R.string.flash_config_too_large, KernelUpdates.CONFIG_LIMIT_BYTES / 1024),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        JsonViewer(R.string.flash_json_preview, json.orEmpty(), collapsible = true)
    }
}

private fun isCompleteHttpsUrl(value: String): Boolean =
    KernelUpdates.isHttps(value) && !value.toUri().host.isNullOrBlank()

@Composable
private fun ConfigInput(state: TextFieldState, @StringRes label: Int, modifier: Modifier = Modifier,
    @StringRes error: Int? = null, keyboardType: KeyboardType = KeyboardType.Text, mono: Boolean = false, enabled: Boolean = true) {
    var edited by rememberSaveable { mutableStateOf(false) }
    val hasText = state.text.isNotEmpty()
    if (!edited && hasText) SideEffect { edited = true }
    val issue = error.takeIf { edited || hasText }
    val colors = MaterialTheme.colorScheme
    TextField(
        state = state, modifier = modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) }, lineLimits = TextFieldLineLimits.SingleLine, enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        textStyle = if (mono) AppTheme.ext.monoSmall else MaterialTheme.typography.bodyMedium,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType), isError = issue != null,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = colors.surfaceContainerHigh, unfocusedContainerColor = colors.surfaceContainer,
            errorContainerColor = colors.errorContainer, focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
            unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
            disabledIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
            errorIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
        ),
        supportingText = issue?.let { { Text(stringResource(it)) } },
    )
}

@Composable
fun KernelConfigDocsScreen() {
    val example by produceState("") { value = withContext(Dispatchers.Default) { KernelUpdates.template() } }
    FlashPage {
        SubmenuHeading(stringResource(R.string.documentation), horizontalPadding = 0.dp)
        Text(stringResource(R.string.flash_docs_intro), style = MaterialTheme.typography.bodyMedium)
        FlashSection(R.string.flash_kernel_identity)
        FlashSurface {
            DocField("kernel.name", R.string.flash_required, stringResource(R.string.flash_doc_name))
            DocField("kernel.version", R.string.flash_required, stringResource(R.string.flash_doc_version))
        }
        FlashSection(R.string.flash_package_download)
        FlashSurface {
            DocField("kernel.url", R.string.flash_required, stringResource(R.string.flash_doc_url))
            DocField("kernel.type", R.string.flash_optional, stringResource(R.string.flash_doc_type))
            DocField("kernel.partition", R.string.flash_conditional,
                stringResource(R.string.flash_doc_partition, KernelUpdates.imagePartitions.joinToString(", ")))
        }
        FlashSection(R.string.flash_integrity)
        FlashSurface {
            DocField("kernel.sha256", R.string.flash_optional, stringResource(R.string.flash_doc_sha256))
        }
        FlashSection(R.string.flash_update_metadata)
        FlashSurface {
            DocField("schema", R.string.flash_optional, stringResource(R.string.flash_doc_schema))
            DocField("configUrl", R.string.flash_optional, stringResource(R.string.flash_doc_config_url))
            DocField("kernel.changelogUrl", R.string.flash_optional, stringResource(R.string.flash_doc_changelog))
            DocField("kernel.date", R.string.flash_optional, stringResource(R.string.flash_doc_date))
        }
        JsonViewer(R.string.docs_example, example)
        FlashSection(R.string.docs_security)
        FlashSurface {
            FlashNote(Icons.Rounded.CheckCircle, stringResource(R.string.flash_doc_https))
            FlashNote(Icons.Rounded.CheckCircle, stringResource(R.string.flash_doc_limits,
                KernelUpdates.CONFIG_LIMIT_BYTES / 1024, KernelUpdates.DOWNLOAD_LIMIT_BYTES / (1024 * 1024)))
            FlashNote(Icons.Rounded.CheckCircle, stringResource(R.string.flash_doc_mismatch))
            FlashNote(Icons.Rounded.CheckCircle, stringResource(R.string.flash_doc_confirmation))
        }
    }
}

@Composable
private fun DocField(key: String, @StringRes status: Int, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.Top) {
            Text(key, Modifier.weight(1f), style = AppTheme.ext.mono)
            Text(stringResource(status), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
        }
        Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

private val jsonToken = Regex("""("(?:\\.|[^"\\])*")\s*(:)?|\b(?:null|true|false|-?\d+(?:\.\d+)?)\b""")

@Composable
private fun JsonViewer(@StringRes title: Int, json: String, collapsible: Boolean = false) {
    var showing by rememberSaveable { mutableStateOf(true) }
    var full by rememberSaveable { mutableStateOf(false) }
    val copy = rememberFlashCopy()
    val colors = MaterialTheme.colorScheme
    val highlighted by produceState(AnnotatedString(""), json, colors) {
        value = withContext(Dispatchers.Default) {
            buildAnnotatedString {
                append(json)
                for (match in jsonToken.findAll(json)) {
                    val key = match.groups[1]
                    val color = when {
                        match.groups[2] != null -> colors.primary
                        key != null -> colors.tertiary
                        else -> colors.secondary
                    }
                    val range = key?.range ?: match.range
                    addStyle(SpanStyle(color = color), range.first, range.last + 1)
                }
            }
        }
    }
    val transition = motion
    FlashSection(title) {
        IconAction(Icons.Rounded.ContentCopy, stringResource(R.string.copy), { copy(json) }, enabled = json.isNotEmpty())
        IconAction(Icons.Rounded.Fullscreen, stringResource(R.string.flash_expand_viewer), { full = true }, enabled = json.isNotEmpty())
    }
    FlashSurface {
        if (collapsible) TextButton(onClick = { showing = !showing }) {
            Text(stringResource(if (showing) R.string.flash_hide_preview else R.string.flash_show_preview))
        }
        CapturedAnimatedVisibility(showing, enter = transition.enterExpand(Alignment.Top), exit = transition.exitCollapse(Alignment.Top)) {
            SelectionContainer {
                Text(highlighted, style = AppTheme.ext.monoSmall, maxLines = 12, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (full) FlashViewerDialog(stringResource(title), { full = false }, actions = {
        IconAction(Icons.Rounded.ContentCopy, stringResource(R.string.copy), { copy(json) })
    }) {
        SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text(highlighted, style = AppTheme.ext.monoSmall)
        }
    }
}
