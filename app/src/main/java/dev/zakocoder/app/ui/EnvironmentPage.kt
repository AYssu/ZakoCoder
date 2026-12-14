package dev.zakocoder.app.ui

import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.CheckboxPreference


import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.zakocoder.app.ui.theme.Type
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.ui.theme.LocalWorkbenchPalette
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.WorkbenchState
import dev.zakocoder.app.projects.ProjectKind
import dev.zakocoder.app.runtime.*
import dev.zakocoder.app.workflow.ProjectRun
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun EnvironmentPage(workbench: Workbench, state: WorkbenchState, onTerminal: () -> Unit, onProjects: () -> Unit, onAi: ((String) -> Unit)? = null) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val project = state.project
    val taskRunning by remember(workbench) { workbench.ai.state.map { it.active }.distinctUntilChanged() }.collectAsStateWithLifecycle(true)
    val resourcePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(workbench::installRuntime) }
    var maintenance by remember { mutableStateOf(false) }
    var repair by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf(false) }
    val environmentScroll = rememberLazyListState()
    LaunchedEffect(state.busy, state.showProgress) {
        if (state.busy && state.showProgress) environmentScroll.animateScrollToItem(1)
    }
    var dependency by remember { mutableStateOf<Pair<String, DependencyPlan>?>(null) }
    var selectedBundles by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var selectedRun by remember(project?.id) { mutableStateOf<ProjectRun?>(null) }
    val dependencyRuns = rememberDirectoryListing(project?.id, state.busy, state.fileRevision, enabled = project != null) {
        withContext(Dispatchers.IO) { workbench.projectTasks.runs(project!!.id).filter { it.source == "dependency" } }
    }
    LaunchedEffect(project?.id, state.fileRevision) { workbench.refreshDependencies() }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, workbench) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) workbench.refreshDependencies()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(state.bundleTools) {
        selectedBundles = selectedBundles.filter { id -> ToolBundles.catalog.any { it.id == id && ToolBundles.status(it, state.bundleTools) != BundleStatus.Ready } }
    }
    Column(Modifier.fillMaxSize()) {
        PageHeading(stringResource(R.string.environment_title))
    LazyColumn(Modifier.weight(1f), state = environmentScroll, verticalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(top = 0.dp, bottom = 20.dp)) {
        item { WorkbenchCard(modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primaryContainer) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
                        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { WorkbenchIcon(Glyph.Environment, tint = MaterialTheme.colorScheme.primary) }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.ubuntu_version), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                        Text(stringResource(R.string.runtime_architecture, workbench.runtime.abiName ?: stringResource(R.string.runtime_architecture_unknown)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    StatusChip(stringResource(if (state.installed) R.string.bundle_ready else R.string.bundle_missing), if (state.installed) ReadyGreen else WaitingAmber)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.storage_title), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(state.usedBytes?.let(StorageUsage::format) ?: stringResource(R.string.storage_unavailable), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(if (state.checkingTools) R.string.checking_tools else if (state.bundleTools.isEmpty()) R.string.bundle_unknown else R.string.tools_check_complete),
                        Modifier.weight(1f), style = Type.meta, color = TertiaryText)
                    val maintenanceDescription = stringResource(R.string.environment_maintenance)
                    WorkbenchTextButton(onClick = { maintenance = true }, contentPadding = PaddingValues(0.dp), modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = maintenanceDescription }) {
                        Text(stringResource(R.string.maintenance_short), style = Type.meta)
                        Spacer(Modifier.width(4.dp))
                        WorkbenchIcon(Glyph.Next, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
                if (workbench.runtime.hasBundledImage && !state.installed) Text(stringResource(R.string.bundled_runtime_description),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!state.installed) WorkbenchPrimaryButton(shape = RoundedCornerShape(12.dp), onClick = { workbench.installRuntime() }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(if (workbench.runtime.hasBundledImage) R.string.bundled_runtime_initialize else R.string.install_runtime)) }
            }
        } }
        if (state.log.isNotEmpty() || (state.busy && state.showProgress) ||
            (state.messageIsError && state.operation.isNotBlank())) item(key = "operation-log") {
            OperationLogPanel(log = state.log, running = state.busy,
                title = state.operation, error = state.message.takeIf { state.messageIsError })
        }
        item { DetailGroup(stringResource(R.string.project_selected)) {
            ArrowPreference(title = project?.name ?: stringResource(R.string.select_project_first),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !state.busy,
                onClick = { if (project == null) onProjects() else profiles = true },
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                startAction = { IconTile(Glyph.Projects, Modifier.size(38.dp)) },
                bottomAction = { if (project != null) Box(Modifier.padding(top = 4.dp)) { ProjectKindsText(project) } })
        } }
        if (project != null && !project.general) item(key = "package-cache:${project.id}") {
            WorkbenchCard(Modifier.fillMaxWidth()) {
                WorkspaceEnvironmentOption(workbench.runtime.projectEnvironment, project.id, state.installed && !state.busy && !taskRunning)
            }
        }
        item { ToolBundleList(workbench, state, selectedBundles, { selectedBundles = it }, onTerminal) }
        if (project != null) {
            item { DetailGroup(stringResource(R.string.project_dependencies)) {
                if (state.plansProjectId != project.id || state.checkingPlans) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
                else if (state.plansError) Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.dependency_scan_failed), color = MaterialTheme.colorScheme.error)
                    WorkbenchTextButton(onClick = workbench::refreshDependencies) { Text(stringResource(R.string.editor_retry)) }
                }
                else if (state.plans.isEmpty()) Text(stringResource(R.string.no_dependency_plan), Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else state.plans.forEachIndexed { index, plan ->
                    if (index > 0) GroupDivider()
                    DetailRow(plan.command, stringResource(R.string.install_dependencies), enabled = state.installed && !state.busy, onClick = { dependency = project.id to plan })
                }
            } }
            item { DetailGroup(stringResource(R.string.dependency_run_history)) {
                when {
                    dependencyRuns.loading -> WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
                    dependencyRuns.failure != null -> Text(stringResource(R.string.project_tasks_load_error), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                    dependencyRuns.entries.isEmpty() -> Text(stringResource(R.string.dependency_run_empty), Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
                    else -> dependencyRuns.entries.forEachIndexed { index, run ->
                        if (index > 0) GroupDivider()
                        DetailRow(run.script.take(120), runStatus(run.status) + " · " + (run.exit?.let { stringResource(R.string.project_exit_value, it) } ?: stringResource(R.string.project_exit_unknown)), onClick = { selectedRun = run })
                    }
                }
            } }
        }
    }
    ToolBundleInstallAction(workbench, state, selectedBundles) { selectedBundles = emptyList() }
    }
    if (maintenance) WorkbenchSheet(stringResource(R.string.environment_maintenance), { maintenance = false }, stringResource(R.string.ubuntu_version)) {
        Text(stringResource(R.string.runtime_description), style = MaterialTheme.typography.bodyMedium)
        if (state.installed) WorkbenchPrimaryButton(shape = RoundedCornerShape(12.dp), onClick = { maintenance = false; repair = true }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.repair_packages)) }
        else {
            WorkbenchSecondaryButton(shape = RoundedCornerShape(12.dp), onClick = { maintenance = false; resourcePicker.launch(arrayOf("*/*")) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.import_runtime)) }
            Text(stringResource(R.string.offline_runtime_help), style = MaterialTheme.typography.bodySmall)
        }
    }
    if (profiles && project != null) {
        var kinds by remember(project.id, project.kinds) { mutableStateOf(project.kinds) }
        WorkbenchSheet(stringResource(R.string.configure_project), { profiles = false }, stringResource(R.string.profile_help)) {
            val dismissSheet = LocalWorkbenchSheetDismiss.current
            ProjectKind.entries.forEach { kind ->
                CheckboxPreference(title = stringResource(kind.label), checked = kind in kinds,
                    onCheckedChange = { checked -> kinds = if (checked) kinds + kind else kinds - kind },
                    enabled = !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp))
            }
            WorkbenchPrimaryButton(shape = RoundedCornerShape(12.dp), onClick = { profiles = false; workbench.kinds(kinds) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.save_settings)) }
            WorkbenchSecondaryButton(shape = RoundedCornerShape(12.dp), onClick = dismissSheet, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel)) }
        }
    }
    if (repair) WorkbenchAlertDialog(onDismissRequest = { repair = false }, title = { Text(stringResource(R.string.repair_packages)) },
        text = { Text(stringResource(R.string.repair_confirmation)) },
        confirmButton = { WorkbenchDialogButton(onClick = { repair = false; workbench.repairPackages() }) { Text(stringResource(R.string.run)) } },
        dismissButton = { WorkbenchDialogButton(onClick = { repair = false }) { Text(stringResource(R.string.cancel)) } })
    dependency?.let { (id, plan) -> WorkbenchAlertDialog(onDismissRequest = { dependency = null }, title = { Text(stringResource(R.string.install_dependencies)) },
        text = { Text(stringResource(R.string.dependency_confirmation, "/workspace/$id", plan.command)) },
        confirmButton = { WorkbenchDialogButton(onClick = { dependency = null; workbench.installDependencies(id, plan) }) { Text(stringResource(R.string.run)) } },
        dismissButton = { WorkbenchDialogButton(onClick = { dependency = null }) { Text(stringResource(R.string.cancel)) } }) }
    selectedRun?.let { selected -> project?.let { current ->
        val run = dependencyRuns.entries.firstOrNull { it.id == selected.id } ?: selected
        ProjectRunLog(workbench, current.id, run, onAi) { selectedRun = null }
    } }
}
