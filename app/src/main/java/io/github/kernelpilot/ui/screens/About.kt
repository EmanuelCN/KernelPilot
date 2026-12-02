package io.github.kernelpilot.ui.screens

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Balance
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Handshake
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.BuildConfig
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.search.SearchLazyColumn
import io.github.kernelpilot.ui.search.searchCardColor
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object DeviceDetails {
    val model: String = Build.MODEL.let { model ->
        val maker = Build.MANUFACTURER.orEmpty()
        if (maker.isBlank() || model.startsWith(maker, ignoreCase = true)) model
        else "${maker.replaceFirstChar(Char::titlecase)} $model"
    }
    val soc: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val manufacturer = Build.SOC_MANUFACTURER.takeUnless { it.equals("unknown", true) }.orEmpty()
        val model = Build.SOC_MODEL.takeUnless { it.equals("unknown", true) }.orEmpty()
        if (manufacturer.isBlank() || model.startsWith(manufacturer, true)) model.ifBlank { manufacturer }
        else "$manufacturer $model"
    } else Build.HARDWARE
    val android: String = Build.VERSION.RELEASE
    val api: Int = Build.VERSION.SDK_INT
    val kernel: String? = System.getProperty("os.version")
}

private val licenseCredits = listOf(
    "libsu" to "Apache License 2.0 · John Wu (topjohnwu)",
    "AndroidX, Jetpack Compose, Material 3, Navigation 3, Lifecycle, DataStore, ProfileInstaller" to
        "Apache License 2.0 · The Android Open Source Project",
    "Kotlin, kotlinx.coroutines, kotlinx.serialization" to "Apache License 2.0 · JetBrains and contributors",
)
private val acknowledgments = listOf(
    "KernelFlasher" to R.string.about_kernelflasher_credit,
    "AnyKernel3" to R.string.about_anykernel_credit,
)

@Composable
fun AboutScreen() {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    var legalText by remember { mutableStateOf<Pair<Int, String>?>(null) }
    fun showLegal(title: Int, asset: String) {
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                try { context.assets.open("licenses/$asset").bufferedReader().use { it.readText() } }
                catch (_: java.io.IOException) { null }
            }
            if (text == null) snackbar.showSnackbar(context.getString(R.string.about_license_unavailable))
            else legalText = title to text
        }
    }

    SubmenuScaffold { pad ->
        SearchLazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = pad.calculateTopPadding() + Space.s,
                bottom = pad.calculateBottomPadding() + Space.l),
        ) {
            item("branding") { AboutBranding() }
            item(R.string.about_telegram) {
                Segment(0, 1, stringResource(R.string.about_telegram), supporting = "t.me/KernelPilot",
                    leading = { Icon(Icons.AutoMirrored.Rounded.Send, null) },
                    trailing = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(18.dp)) },
                    onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, "tg://resolve?domain=KernelPilot".toUri()))
                        } catch (_: ActivityNotFoundException) {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, "https://t.me/KernelPilot".toUri()))
                            } catch (_: ActivityNotFoundException) {
                                scope.launch { snackbar.showSnackbar(context.getString(R.string.about_link_unavailable)) }
                            }
                        }
                    })
            }
            item("device") {
                val label = stringResource(R.string.about_device_info)
                val rootText = stringResource(root.label())
                val api = stringResource(R.string.about_api, DeviceDetails.api)
                val unknown = stringResource(R.string.root_unknown)
                val kernel = DeviceDetails.kernel ?: unknown
                val soc = DeviceDetails.soc.ifBlank { unknown }
                Column(Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(top = Space.s)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                        TextButton(onClick = {
                            val text = context.getString(R.string.about_copy_device, DeviceDetails.model, soc,
                                DeviceDetails.android, api, kernel, rootText)
                            scope.launch {
                                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, text)))
                                if (Build.VERSION.SDK_INT < 33) snackbar.showSnackbar(context.getString(R.string.about_device_copied))
                            }
                        }, shapes = ButtonDefaults.shapes()) {
                            Icon(Icons.Rounded.ContentCopy, null, Modifier.size(16.dp))
                            Text(stringResource(R.string.copy), Modifier.padding(start = Space.xs))
                        }
                    }
                    AboutDevice(soc, api, kernel, root, rootText)
                }
            }
            section(R.string.about_open_source, topPadding = Space.l)
            item("licenses") {
                AboutDisclosure(0, R.string.about_open_source_licenses, R.string.about_license_summary, Icons.Rounded.Balance) {
                    for ((name, detail) in licenseCredits) LegalCredit(name, detail)
                    TextButton(onClick = { showLegal(R.string.about_license_text, "Apache-2.0.txt") }) {
                        Text(stringResource(R.string.about_license_text))
                    }
                    TextButton(onClick = { showLegal(R.string.about_notices, "NOTICE.txt") }) {
                        Text(stringResource(R.string.about_notices))
                    }
                }
            }
            item("acknowledgments") {
                AboutDisclosure(1, R.string.about_acknowledgments, R.string.about_acknowledgments_summary, Icons.Rounded.Handshake) {
                    for ((name, detail) in acknowledgments) LegalCredit(name, stringResource(detail))
                }
            }
        }
    }

    legalText?.let { (title, text) ->
        val (heading, body) = remember(title, text) {
            if (title == R.string.about_license_text) {
                val paragraphs = text.trim().split(Regex("""\r?\n[ \t]*\r?\n"""))
                val heading = paragraphs.first().lineSequence().joinToString("\n") { it.trim() }
                val body = paragraphs.drop(1).joinToString("\n\n") { paragraph ->
                    paragraph.lineSequence().joinToString(" ") { it.trim() }
                }
                heading to body
            } else {
                null to text.trim()
            }
        }
        AppDialog(
            onDismissRequest = { legalText = null },
            title = { Text(stringResource(title), Modifier.fillMaxWidth(), textAlign = TextAlign.Center) },
            text = {
                SelectionContainer(Modifier.fillMaxWidth().heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                        if (heading != null) {
                            Text(heading, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center)
                        }
                        Text(body, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { legalText = null }) { Text(stringResource(R.string.done)) } },
        )
    }
}

@Composable
private fun AboutBranding() {
    val context = LocalContext.current
    val iconSize = with(LocalDensity.current) { 64.dp.roundToPx() }
    val icon = remember(context, iconSize) {
        context.applicationInfo.loadIcon(context.packageManager).toBitmap(iconSize, iconSize).asImageBitmap()
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.l),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Image(icon, null, Modifier.size(64.dp))
        Text(stringResource(R.string.app_name), Modifier.semantics { heading() }, textAlign = TextAlign.Center,
            style = MaterialTheme.typography.displaySmallEmphasized)
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Text(stringResource(R.string.about_version, BuildConfig.VERSION_NAME),
                Modifier.padding(horizontal = Space.s, vertical = Space.xxs), style = MaterialTheme.typography.labelMedium)
        }
        Text(stringResource(R.string.about_summary), Modifier.padding(top = Space.xs),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center)
    }
}

@Composable
private fun AboutDevice(soc: String, api: String, kernel: String, root: RootState, rootText: String) {
    Card(colors = CardDefaults.cardColors(containerColor = searchCardColor(MaterialTheme.colorScheme.surfaceContainer)),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.fillMaxWidth().padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Icon(Icons.Rounded.PhoneAndroid, null, Modifier.size(22.dp))
                Column(Modifier.weight(1f)) {
                    Text(DeviceDetails.model, style = MaterialTheme.typography.titleMedium)
                    Text(soc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val androidLabel = stringResource(R.string.about_android)
                val kernelLabel = stringResource(R.string.about_linux_kernel)
                if (maxWidth < 220.dp || LocalDensity.current.fontScale > 1.25f) {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        DeviceMetric(androidLabel, DeviceDetails.android, Modifier.fillMaxWidth(), api)
                        DeviceMetric(kernelLabel, kernel, Modifier.fillMaxWidth())
                    }
                } else {
                    Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                        DeviceMetric(androidLabel, DeviceDetails.android, Modifier.weight(1f).fillMaxHeight(), api)
                        DeviceMetric(kernelLabel, kernel, Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                Icon(if (root == RootState.GRANTED) Icons.Rounded.VerifiedUser else Icons.Rounded.Security, null,
                    Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.about_root_status, rootText), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun DeviceMetric(label: String, value: String, modifier: Modifier, detail: String? = null) {
    Surface(modifier, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(Space.s), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
            val secondary = MaterialTheme.colorScheme.onSurfaceVariant
            Text(label, style = MaterialTheme.typography.labelMedium, color = secondary)
            Text(value, style = MaterialTheme.typography.titleMedium)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = secondary)
        }
    }
}

@Composable
private fun AboutDisclosure(index: Int, title: Int, summary: Int, icon: ImageVector, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val angle by animateFloatAsState(if (expanded) 180f else 0f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "Disclosure")
    val state = stringResource(if (expanded) R.string.about_expanded else R.string.about_collapsed)
    Column {
        Segment(index, 2, stringResource(title), supporting = stringResource(summary),
            leading = { Icon(icon, null) },
            trailing = { Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp).rotate(angle)) },
            onClick = { expanded = !expanded }, modifier = Modifier.semantics { stateDescription = state })
        AnimatedVisibility(expanded, enter = motion.enterExpand(Alignment.Top), exit = motion.exitCollapse(Alignment.Top)) {
            Surface(Modifier.fillMaxWidth().padding(horizontal = Space.gutter)
                .padding(bottom = if (index == 0) Space.segment else 0.dp),
                shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    content()
                }
            }
        }
    }
}

@Composable
private fun LegalCredit(name: String, detail: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
        Text(name, style = MaterialTheme.typography.titleSmall)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
