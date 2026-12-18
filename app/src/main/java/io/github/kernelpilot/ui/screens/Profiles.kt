package io.github.kernelpilot.ui.screens

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.Settings as AndroidSettings
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.data.AppProfile
import io.github.kernelpilot.data.ProfilesConfig
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.profiles.PerAppService
import io.github.kernelpilot.profiles.ProfileControls
import io.github.kernelpilot.profiles.SpecialSettings
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.keepFirstCharacters
import io.github.kernelpilot.ui.components.AppSwitch
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.ui.components.LocalNav
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.SectionHeader
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.ui.nav.ProfileEditor
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.nav.LocalSearchLanding
import io.github.kernelpilot.ui.search.SearchLazyColumn
import io.github.kernelpilot.ui.search.searchCardColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val profileTabs = listOf(R.string.tab_new, R.string.tab_apply, R.string.tab_editor, R.string.tab_options)
internal const val PROFILE_NAME_LIMIT = 40

@Composable
fun ProfilesScreen() {
    val pager = rememberPagerState(initialPage = LocalSearchLanding.current?.tab ?: 0) { profileTabs.size }
    val pageMotion = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val scope = rememberCoroutineScope()
    val editor = viewModel<ProfileEditorModel>(key = "profile:new") { ProfileEditorModel(null) }
    val apps = viewModel { ProfileAppsModel().apply { load() } }
    val newProfileList = rememberLazyListState()
    ScreenScaffold(belowBar = { ExpressiveTabs(pager, profileTabs) }) { pad ->
        HorizontalPager(pager, Modifier.padding(top = pad.calculateTopPadding()).fillMaxSize(), key = { it }) { page ->
            when (page) {
                0 -> ProfileConfigurator(editor, newProfileList) {
                    scope.launch {
                        pager.animateScrollToPage(2, animationSpec = pageMotion)
                        newProfileList.requestScrollToItem(0)
                    }
                }
                1 -> ApplyTab(apps)
                2 -> EditorTab {
                    newProfileList.requestScrollToItem(0)
                    scope.launch { pager.animateScrollToPage(0, animationSpec = pageMotion) }
                }
                else -> OptionsTab()
            }
        }
    }
}

@Composable
fun ProfileEditorScreen(name: String?) {
    val nav = LocalNav.current
    val editor = viewModel(key = "profile:edit") { ProfileEditorModel(name) }
    SubmenuScaffold { pad ->
        Box(Modifier.padding(top = pad.calculateTopPadding())) {
            ProfileConfigurator(editor, onSaved = nav.back)
        }
    }
}

internal val AppProfile.overrideCount get() = kernel.size + SpecialSettings.fields(special).size

/** Replaces an existing definition in place and keeps assignments attached to its new name. */
internal fun ProfilesConfig.saveProfile(profile: AppProfile, original: String?): ProfilesConfig {
    if (profiles.any { it.name == profile.name && it.name != original }) return this
    if (original == null) return copy(profiles = profiles + profile)
    if (profiles.none { it.name == original }) return this
    return copy(
        profiles = profiles.map { if (it.name == original) profile else it },
        assignments = if (original == profile.name) assignments
            else assignments.mapValues { (_, name) -> if (name == original) profile.name else name },
    )
}

private data class ProfileApp(val pkg: String, val label: String, val source: ResolveInfo)

private class ProfileAppsModel : ViewModel() {
    private val app = graph.app
    private val pm = app.packageManager
    private val icons = LruCache<String, ImageBitmap>(256)
    val apps = MutableStateFlow<List<ProfileApp>?>(null)
    private var loading = false

    fun load() {
        if (apps.value != null || loading) return
        loading = true
        viewModelScope.launch {
            try {
                apps.value = withContext(Dispatchers.IO) {
                    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
                        .asSequence().distinctBy { it.activityInfo.packageName }
                        .filter { it.activityInfo.packageName != app.packageName }
                        .map { ProfileApp(it.activityInfo.packageName, it.loadLabel(pm).toString(), it) }
                        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label }).toList()
                }
            } finally {
                loading = false
            }
        }
    }

    fun cachedIcon(pkg: String): ImageBitmap? = icons.get(pkg)

    suspend fun icon(entry: ProfileApp): ImageBitmap? = withContext(Dispatchers.IO) {
        icons.get(entry.pkg) ?: runCatching { entry.source.loadIcon(pm).toBitmap(72, 72).asImageBitmap() }
            .getOrNull()?.also { icons.put(entry.pkg, it) }
    }
}

private enum class AssignmentFilter(val label: Int) {
    ALL(R.string.profile_all_apps), ASSIGNED(R.string.profile_assigned), UNASSIGNED(R.string.profile_unassigned);

    fun includes(assigned: Boolean) = this == ALL || (this == ASSIGNED) == assigned
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApplyTab(model: ProfileAppsModel) {
    val cfg by graph.profiles.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val resources = LocalResources.current
    val query = rememberTextFieldState()
    var filter by rememberSaveable { mutableStateOf(AssignmentFilter.ALL) }
    var picking by remember { mutableStateOf<ProfileApp?>(null) }
    val apps by model.apps.collectAsStateWithLifecycle()
    val search = remember(query) { computedStateOf { query.text.toString().trim() } }.value
    val shown = remember(apps, search, filter, cfg.assignments) {
        apps.orEmpty().filter {
            filter.includes(it.pkg in cfg.assignments) &&
                (search.isEmpty() || it.label.contains(search, ignoreCase = true) || it.pkg.contains(search, ignoreCase = true))
        }
    }
    val bottom = LocalToolbarClearance.current + Space.l
    val colors = MaterialTheme.colorScheme
    val none = stringResource(R.string.profile_none)
    SearchLazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.s, bottom = bottom)) {
        item("heading") {
            SubmenuHeading(stringResource(R.string.profile_assign_title), stringResource(R.string.profile_assigned_count, cfg.assignments.size))
        }
        item("search") {
            TextField(query, Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
                lineLimits = TextFieldLineLimits.SingleLine, shape = MaterialTheme.shapes.extraLarge,
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                placeholder = { Text(stringResource(R.string.search_apps)) },
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = colors.surfaceContainerHigh, unfocusedContainerColor = colors.surfaceContainer,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                ))
        }
        item("filters") {
            FlowRow(Modifier.padding(horizontal = Space.gutter, vertical = Space.xs), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                AssignmentFilter.entries.forEach { option ->
                    FilterChip(selected = filter == option, onClick = { filter = option }, label = { Text(stringResource(option.label)) })
                }
            }
        }
        item("applications") { SectionHeader(stringResource(R.string.profile_applications), topPadding = Space.s) }
        if (apps == null) item("loading") { ProfileMessage(stringResource(R.string.profile_loading_apps)) }
        else if (shown.isEmpty()) item("empty") { ProfileMessage(stringResource(R.string.profile_no_matching_apps)) }
        itemsIndexed(shown, key = { _, app -> app.pkg }, contentType = { _, _ -> "application" }) { index, app ->
            val bitmap by produceState(model.cachedIcon(app.pkg), app.pkg) {
                if (value == null) value = model.icon(app)
            }
            val assignment = cfg.assignments[app.pkg]
            Segment(index, shown.size, app.label, onClick = { picking = app }, leading = {
                val icon = bitmap
                if (icon == null) Icon(Icons.Rounded.Apps, null, Modifier.size(32.dp), tint = colors.onSurfaceVariant)
                else Image(icon, null, Modifier.size(32.dp))
            }, trailing = {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = if (assignment == null) colors.surfaceContainerHigh else colors.secondaryContainer,
                    contentColor = if (assignment == null) colors.onSurfaceVariant else colors.onSecondaryContainer,
                ) {
                    Row(Modifier.padding(start = Space.s, end = Space.xs, top = Space.xs, bottom = Space.xs),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(assignment ?: none, Modifier.widthIn(max = 112.dp), style = MaterialTheme.typography.labelMedium)
                        Icon(Icons.Rounded.ArrowDropDown, null, Modifier.size(16.dp))
                    }
                }
            })
        }
    }
    picking?.let { app ->
        val options = remember(cfg.profiles) { listOf(null) + cfg.profiles.map { it.name } }
        ChoiceSheet(app.label, options, cfg.assignments[app.pkg], { it ?: none }, { choice ->
            scope.launch {
                try {
                    graph.profiles.update { config ->
                        when {
                            choice == null -> config.copy(assignments = config.assignments - app.pkg)
                            config.profiles.any { it.name == choice } -> config.copy(assignments = config.assignments + (app.pkg to choice))
                            else -> config
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    snackbar.showSnackbar(resources.getString(R.string.profile_assign_failed))
                }
            }
        }, { picking = null })
    }
}

@Composable
internal fun ProfileMessage(message: String) {
    Text(message, Modifier.padding(horizontal = Space.gutter, vertical = Space.m),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private enum class ProfileAction(val label: Int) { RENAME(R.string.tool_rename), DUPLICATE(R.string.tool_duplicate), DELETE(R.string.delete) }

@Composable
private fun EditorTab(onCreate: () -> Unit) {
    val cfg by graph.profiles.state.collectAsStateWithLifecycle()
    val navigate = LocalNavigate.current
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val snackbar = LocalSnackbar.current
    val assigned = remember(cfg.assignments) { cfg.assignments.values.groupingBy { it }.eachCount() }
    var action by rememberSaveable { mutableStateOf<ProfileAction?>(null) }
    var target by rememberSaveable { mutableStateOf<String?>(null) }
    val bottom = LocalToolbarClearance.current + Space.l
    SearchLazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.s, bottom = bottom)) {
        item("heading") {
            SubmenuHeading(stringResource(R.string.profile_saved_title), pluralStringResource(R.plurals.profile_count, cfg.profiles.size, cfg.profiles.size))
        }
        if (cfg.profiles.isEmpty()) item("empty") { ProfileMessage(stringResource(R.string.profile_empty)) }
        itemsIndexed(cfg.profiles, key = { _, profile -> profile.name }, contentType = { _, _ -> "profile" }) { _, profile ->
            SavedProfileCard(profile, assigned[profile.name] ?: 0, onOpen = { navigate(ProfileEditor(profile.name)) }) {
                target = profile.name
                action = it
            }
        }
        item("create") {
            OutlinedButton(onClick = onCreate, modifier = Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.xs)) {
                Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                Text(stringResource(R.string.profile_create), Modifier.padding(start = Space.s))
            }
        }
    }
    val operation = action
    val source = target
    if (operation != null && source != null) {
        val deleting = operation == ProfileAction.DELETE
        val initialName = if (operation == ProfileAction.DUPLICATE)
            resources.getString(R.string.profile_copy_name, source.take(PROFILE_NAME_LIMIT - 8)) else source
        val input = rememberTextFieldState(initialName)
        val name = input.text.toString().trim()
        val conflict = !deleting && cfg.profiles.any { it.name == name && !(operation == ProfileAction.RENAME && it.name == source) }
        AppDialog(
            onDismissRequest = { action = null },
            title = { Text(stringResource(operation.label)) },
            text = {
                if (deleting) Text(stringResource(R.string.profile_delete_confirmation, source))
                else OutlinedTextField(input, lineLimits = TextFieldLineLimits.SingleLine,
                    inputTransformation = remember { keepFirstCharacters(PROFILE_NAME_LIMIT) },
                    label = { Text(stringResource(R.string.profile_name)) }, isError = conflict,
                    supportingText = if (conflict) ({ Text(stringResource(R.string.profile_name_taken)) }) else null)
            },
            confirmButton = {
                TextButton(enabled = deleting || name.isNotEmpty() && !conflict, onClick = {
                    action = null
                    scope.launch {
                        try {
                            graph.profiles.update { config ->
                                val profile = config.profiles.firstOrNull { it.name == source } ?: return@update config
                                when (operation) {
                                    ProfileAction.RENAME -> config.saveProfile(profile.copy(name = name), source)
                                    ProfileAction.DUPLICATE -> config.saveProfile(profile.copy(name = name), null)
                                    ProfileAction.DELETE -> config.copy(
                                        profiles = config.profiles - profile,
                                        assignments = config.assignments.filterValues { it != source },
                                    )
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            snackbar.showSnackbar(resources.getString(R.string.save_failed))
                        }
                    }
                }) { Text(stringResource(if (deleting) R.string.delete else R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { action = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SavedProfileCard(profile: AppProfile, apps: Int, onOpen: () -> Unit, onAction: (ProfileAction) -> Unit) {
    val categories = remember(profile) {
        buildList {
            if (profile.kernel.keys.any { it.startsWith("cpu.") }) add(R.string.cpu)
            if (profile.kernel.keys.any(ProfileControls::isGpu)) add(R.string.gpu)
            val special = profile.special
            if (special.resolution != null || special.density != null || special.orientation != null || special.brightnessPercent != null)
                add(R.string.profile_display)
            if (special.wifi != null || special.batterySaver != null || special.locationMode != null) add(R.string.profile_device_settings)
            if (profile.kernel.keys.any { ProfileControls.forId(it) == ProfileControls.THERMAL }) add(R.string.profile_thermal)
            if (profile.kernel.keys.any(Block::isSchedulerId)) add(R.string.tab_io)
            if (profile.kernel.keys.any { ProfileControls.forId(it) == null && !it.startsWith("cpu.") }) add(R.string.profile_kernel)
        }
    }
    var menu by remember { mutableStateOf(false) }
    Surface(onClick = onOpen, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(bottom = Space.s)) {
        Column(Modifier.padding(start = Space.m, end = Space.xs, top = Space.xs, bottom = Space.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Icon(Icons.AutoMirrored.Rounded.Label, null, Modifier.padding(Space.s).size(18.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(profile.name, style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.profile_summary_line, overrideLabel(profile.overrideCount),
                        pluralStringResource(R.plurals.profile_app_count, apps, apps)),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.profile_actions)) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        ProfileAction.entries.forEach { option ->
                            DropdownMenuItem(text = { Text(stringResource(option.label)) }, onClick = { menu = false; onAction(option) })
                        }
                    }
                }
            }
            if (categories.isNotEmpty()) FlowRow(
                Modifier.padding(bottom = Space.xs),
                horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                categories.forEach { category ->
                    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Text(stringResource(category), Modifier.padding(horizontal = Space.s, vertical = Space.xs),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun OptionsTab() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val enabled by graph.settings.flow(Settings.perAppService).collectAsStateWithLifecycle(false)
    val toasts by graph.settings.flow(Settings.perAppToasts).collectAsStateWithLifecycle(false)
    var allowed by remember { mutableStateOf(PerAppService.isAllowed(context)) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val active = enabled && allowed
    fun enable() = scope.launch {
        if (PerAppService.isAllowed(context)) {
            graph.settings.set(Settings.perAppService, true)
            if (!graph.priv.ensure()) snackbar.showSnackbar(resources.getString(R.string.root_required_message))
        }
    }
    val authorization = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        allowed = PerAppService.isAllowed(context)
        if (allowed) enable()
    }
    LifecycleResumeEffect(Unit) {
        allowed = PerAppService.isAllowed(context)
        if (!allowed) scope.launch {
            if (!PerAppService.isAllowed(context) && graph.settings.get(Settings.perAppService))
                graph.settings.set(Settings.perAppService, false)
        }
        onPauseOrDispose {}
    }
    SearchLazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.s, bottom = LocalToolbarClearance.current + Space.l)) {
        item("heading") { SubmenuHeading(stringResource(R.string.tab_options)) }
        item("service") {
            val colors = MaterialTheme.colorScheme
            Surface(shape = MaterialTheme.shapes.large, color = searchCardColor(colors.surfaceContainerHigh),
                modifier = Modifier.fillMaxWidth().padding(horizontal = Space.gutter)) {
                Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Surface(shape = MaterialTheme.shapes.medium, color = colors.secondaryContainer) {
                            Icon(if (active) Icons.Rounded.Check else Icons.Rounded.Dns, null, Modifier.padding(Space.s).size(20.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.per_app_service), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(if (active) R.string.profile_service_active else R.string.profile_service_inactive),
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                        AppSwitch(active, { on ->
                            if (!on) scope.launch { graph.settings.set(Settings.perAppService, false) }
                            else if (allowed) enable()
                            else authorization.launch(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
                        })
                    }
                    if (!allowed) {
                        Text(stringResource(R.string.profile_accessibility_required), style = MaterialTheme.typography.bodySmall)
                        FilledTonalButton(
                            onClick = { authorization.launch(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.profile_enable_accessibility)) }
                    }
                }
            }
        }
        item("preferences") { SectionHeader(stringResource(R.string.profile_preferences)) }
        item("messages") {
            io.github.kernelpilot.ui.components.SwitchSegment(
                0, 1, stringResource(R.string.status_messages), toasts,
                { scope.launch { graph.settings.set(Settings.perAppToasts, it) } },
                supporting = stringResource(R.string.status_messages_summary), enabled = active,
            )
        }
        item("explanation") {
            ProfileExpandable(
                title = stringResource(R.string.profile_how_it_works), expanded = expanded, onToggle = { expanded = !expanded },
                modifier = Modifier.padding(top = Space.s), icon = Icons.Rounded.Info,
            ) {
                Text(stringResource(R.string.per_app_explanation), Modifier.padding(start = Space.m, end = Space.m, bottom = Space.m),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun overrideLabel(count: Int) = pluralStringResource(R.plurals.profile_override_count, count, count)
