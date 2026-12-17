package dev.zakocoder.app.ui

import top.yukonga.miuix.kmp.basic.DropdownItem

import top.yukonga.miuix.kmp.basic.Card as MiuixCard
import top.yukonga.miuix.kmp.basic.CardDefaults as MiuixCardDefaults

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.WorkbenchState
import dev.zakocoder.app.projects.Project
import dev.zakocoder.app.projects.ProjectFile
import dev.zakocoder.app.projects.ProjectTemplate
import dev.zakocoder.app.projects.ProjectTemplates
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ProjectLibraryPage(workbench: Workbench, state: WorkbenchState, openedId: String?, onOpened: (String?) -> Unit,
                               onEnvironment: () -> Unit, onTerminal: (String) -> Unit, onAi: (String) -> Unit, referencedPath: String? = null,
                               workspaceId: String? = null, onWorkspace: (String?) -> Unit = {}, backEnabled: Boolean = true,
                               libraryHeader: @Composable () -> Unit = {}, directReturnToConversation: Boolean = false,
                               onCloseWorkspace: (() -> Unit)? = null) {
    val clearNavigationFocus = rememberWorkbenchClearNavigationFocus()
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(workbench::import) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(workbench::export) }
    var cloning by remember { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var binding by rememberSaveable { mutableStateOf(false) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var templateName by rememberSaveable { mutableStateOf(ProjectTemplate.Other.name) }
    var query by rememberSaveable { mutableStateOf("") }
    var removing by remember { mutableStateOf<Project?>(null) }
    var actions by remember { mutableStateOf<Project?>(null) }
    val assistant by workbench.ai.state.collectAsStateWithLifecycle()
    val opened = state.workspaces.singleOrNull { it.id == (openedId ?: workspaceId) }
    val interactive = LocalWorkbenchPageInteractive.current
    Box(Modifier.fillMaxSize()) {
    if (!directReturnToConversation || opened == null) WorkbenchRetainedPage(covered = opened != null) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        libraryHeader()
        Box(Modifier.padding(horizontal = 20.dp)) {
PageHeading(stringResource(R.string.projects_title)) {
            if (state.workspaces.isNotEmpty()) FilledTonalButton(shape = RoundedCornerShape(12.dp), onClick = { adding = true }, enabled = !state.busy, colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.primary)) {
                WorkbenchIcon(Glyph.Add, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.workspace_flow_add))
            }
        }
        }
        BoxWithConstraints(Modifier.weight(1f)) {
        // Reserve space for the environment summary; empty content remains scrollable on short screens.
        val emptyHeight = (maxHeight - 112.dp).coerceAtLeast(320.dp)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 0.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (assistant.active) item { Text(stringResource(R.string.ai_project_busy),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            ProjectEnvironmentSummary(state.installed,
                if (state.installed && state.bundleTools.isEmpty()) stringResource(if (state.checkingTools) R.string.checking_tools else R.string.bundle_unknown)
                else if (state.installed) stringResource(R.string.library_environment_summary,
                    state.bundleTools.count { it.status == dev.zakocoder.app.runtime.ToolStatus.Ready }, dev.zakocoder.app.runtime.DevelopmentTools.catalog.size)
                else stringResource(R.string.library_environment_short), onEnvironment)
        }
        if (state.workspaces.isEmpty()) item {
            Column(Modifier.fillMaxWidth().height(emptyHeight).padding(start = 20.dp, end = 20.dp, bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                EmptyArtwork(Glyph.ProjectAdd)
                Spacer(Modifier.height(20.dp))
                Text(stringResource(R.string.workspace_flow_empty), fontSize = 17.5.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.workspace_flow_empty_hint), style = MaterialTheme.typography.bodyMedium, color = TertiaryText, textAlign = TextAlign.Center)
                Spacer(Modifier.height(20.dp))
                WorkbenchPrimaryButton(shape = RoundedCornerShape(12.dp), onClick = { adding = true }, enabled = !state.busy, contentPadding = PaddingValues(horizontal = 30.dp, vertical = 13.dp)) {
                    WorkbenchIcon(Glyph.Add, Modifier.size(16.dp), tint = androidx.compose.ui.graphics.Color.White)
                    Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.workspace_flow_add))
                }
            }
        } else {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.workspace_flow_list), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.project_count, state.workspaces.size), style = MaterialTheme.typography.bodySmall, color = TertiaryText)
                    }
                    WorkbenchTextField(query, { query = it }, Modifier.fillMaxWidth(), placeholder = { Text(stringResource(R.string.workspace_flow_search)) },
                        accessibilityLabel = stringResource(R.string.workspace_flow_search),
                        leadingIcon = { WorkbenchIcon(Glyph.Search) }, singleLine = true, shape = RoundedCornerShape(12.dp),
                        trailingIcon = { if (query.isNotEmpty()) WorkbenchIconButton(onClick = { query = "" }) { WorkbenchIcon(Glyph.Close, description = stringResource(R.string.clear_search)) } })
                }
            }
            val results = state.workspaces.filter { it.name.contains(query, ignoreCase = true) }.sortedByDescending { it.id == state.selectedId }
            if (results.isEmpty()) item { Text(stringResource(R.string.workspace_flow_search_empty), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(results, key = { it.id }) { project ->
                HomeProjectCard(project = project, boundPath = workbench.projects.bindingPath(project.id),
                    selected = project.id == state.selectedId,
                    runningTerminals = state.sessions.count { it.projectId == project.id && it.session.isRunning },
                    enabled = !state.busy && (assistant.projectId == project.id ||
                        (!assistant.active && !assistant.restoring && !assistant.permissionsLoading && !assistant.permissionsSaving)),
                    onOpen = { clearNavigationFocus(); onAi(project.id) },
                    onActions = { clearNavigationFocus(); actions = project },
                    onAi = { clearNavigationFocus(); onAi(project.id) },
                    onTerminal = { clearNavigationFocus(); onTerminal(project.id) })
            }
            item { Text(stringResource(R.string.workspace_flow_list_hint), Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, color = TertiaryText, textAlign = TextAlign.Center) }
        }
    }
    }
    }
    }
    if (opened != null) ProjectFilesPage(workbench, state, opened, onBack = { if (directReturnToConversation && onCloseWorkspace != null) onCloseWorkspace() else { onOpened(null); onWorkspace(null) } },
        onExport = { exporter.launch(null) }, onRemove = { removing = opened }, onAi = onAi,
        referencedPath = referencedPath, backEnabled = backEnabled && interactive, directReturnToConversation = directReturnToConversation)
    }
    if (adding) AddProjectSheet(enabled = !state.busy, onDismiss = { adding = false },
        onImport = { adding = false; importer.launch(null) },
        onCreate = { adding = false; creating = true },
        onClone = { adding = false; cloning = true },
        onBind = { adding = false; binding = true })
    if (binding) LocalProjectBindingSheet(!state.busy, { binding = false }, workbench::bindLocalProject)
    if (creating) WorkbenchSheet(stringResource(R.string.create_project), { creating = false }, stringResource(R.string.library_description)) {
        val dismissSheet = LocalWorkbenchSheetDismiss.current
        val finish = LocalWorkbenchSheetAction.current
        // A restored saveable may name a template that no longer exists; fall back to Other everywhere.
        val selectedTemplate = ProjectTemplates.entries.firstOrNull { it.name == templateName } ?: ProjectTemplate.Other
        WorkbenchTextField(name, { name = it }, label = stringResource(R.string.project_name), singleLine = true, modifier = Modifier.fillMaxWidth())
        Text(stringResource(R.string.create_template_section), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.create_template_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ProjectTemplates.entries.forEach { template ->
            val selected = template == selectedTemplate
            SelectablePanel(selected = selected, onClick = { templateName = template.name }) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(template.label), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(template.description), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                SelectionCheck(selected)
            }
        }
        WorkbenchPrimaryButton(shape = RoundedCornerShape(12.dp), onClick = {
            val projectName = name
            finish { onOpened(null); workbench.create(projectName, selectedTemplate); name = ""; templateName = ProjectTemplate.Other.name }
        }, enabled = name.isNotBlank() && !state.busy,
            modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.create)) }
        WorkbenchTextButton(onClick = dismissSheet, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.cancel)) }
    }
    if (cloning) GitCloneSheet(enabled = !state.busy && state.installed,
        close = { cloning = false }, onClone = { projectName, url, username, token ->
            workbench.cloneProject(projectName, url, username, token)
            cloning = false
        })
    actions?.let { project -> WorkbenchSheet(project.name, { actions = null }) {
        val finish = LocalWorkbenchSheetAction.current
        WorkbenchPrimaryButton(shape = RoundedCornerShape(12.dp), onClick = { finish { clearNavigationFocus(); onAi(project.id) } }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.workspace_flow_open)) }
        WorkbenchSecondaryButton(shape = RoundedCornerShape(12.dp), onClick = { finish { if (workbench.openWorkspace(project.id)) { clearNavigationFocus(); onOpened(project.id) } } }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.browse_project, project.name))
        }
        WorkbenchTextButton(onClick = { finish { removing = project } },
            enabled = !state.busy && state.sessions.none { it.projectId == project.id && it.session.isRunning }) {
            Text(stringResource(R.string.remove_project), color = MaterialTheme.colorScheme.error)
        }
    } }
    removing?.let { project -> WorkbenchAlertDialog(onDismissRequest = { removing = null }, title = { Text(stringResource(R.string.remove_project)) },
        text = { Text(stringResource(if (workbench.projects.isBound(project.id)) R.string.local_project_unbind_confirmation else R.string.remove_confirmation, project.name)) },
        confirmButton = { WorkbenchDialogButton(onClick = { removing = null; onOpened(null); workbench.removeProject(project.id) }) { Text(stringResource(R.string.remove)) } },
        dismissButton = { WorkbenchDialogButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) } }) }
}

@Composable
internal fun ProjectEnvironmentSummary(installed: Boolean, summary: String, onOpen: () -> Unit) {
    MiuixCard(onClick = onOpen, cornerRadius = 12.dp,
        colors = MiuixCardDefaults.defaultColors(color = MaterialTheme.colorScheme.surface)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatusDot(if (installed) ReadyGreen else WaitingAmber)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(if (installed) R.string.library_environment_ready else R.string.library_environment_missing),
                    style = MaterialTheme.typography.titleSmall)
                Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            WorkbenchIcon(Glyph.Next, Modifier.size(18.dp), description = stringResource(R.string.home_environment_manage), tint = TertiaryText)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomeProjectCard(project: Project, boundPath: String?, selected: Boolean, runningTerminals: Int,
    enabled: Boolean, onOpen: () -> Unit, onActions: () -> Unit, onAi: () -> Unit, onTerminal: () -> Unit) {
    MiuixCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp,
        colors = MiuixCardDefaults.defaultColors(color = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().combinedClickable(enabled = enabled, onClick = onOpen,
            onLongClickLabel = stringResource(R.string.project_actions), onLongClick = onActions)
            .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (selected || runningTerminals > 0) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (selected) Text(stringResource(R.string.home_current_project), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                if (runningTerminals > 0) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    StatusDot(ReadyGreen)
                    Text(stringResource(R.string.home_terminal_sessions, runningTerminals), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconTile(Glyph.Projects)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(project.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    ProjectKindsText(project)
                }
                WorkbenchIconButton(onClick = onActions, enabled = enabled) {
                    WorkbenchIcon(Glyph.More, description = stringResource(R.string.home_project_actions, project.name))
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(if (boundPath == null) R.string.workspace_flow_work else R.string.workspace_flow_local),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (boundPath != null) Text(boundPath, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.workspace_flow_open), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                WorkbenchIcon(Glyph.Next, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun ProjectKindsText(project: Project) {
    val kinds = project.kinds.map { stringResource(it.label) }
    Text(if (kinds.isEmpty()) stringResource(R.string.project_type_unset) else kinds.joinToString(stringResource(R.string.type_separator)),
        style = MaterialTheme.typography.bodySmall, color = TertiaryText,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun ProjectFilesPage(workbench: Workbench, state: WorkbenchState, project: Project, onBack: () -> Unit, onExport: () -> Unit, onRemove: () -> Unit, onAi: (String) -> Unit, referencedPath: String? = null, backEnabled: Boolean = true, directReturnToConversation: Boolean = false) {
    var showReferencedDirectory by remember(project.id, referencedPath) { mutableStateOf(referencedPath != null) }
    var tasks by rememberSaveable(project.id) { mutableStateOf(false) }
    var git by rememberSaveable(project.id) { mutableStateOf(false) }
    var directory by rememberSaveable(project.id) { mutableStateOf(referencedPath?.substringBeforeLast('/', "").orEmpty()) }
    LaunchedEffect(referencedPath) { if (referencedPath != null) directory = referencedPath.substringBeforeLast('/', "") }
    var revision by remember { mutableIntStateOf(0) }
    val listing = rememberDirectoryListing(project.id, directory, revision, state.fileRevision) {
        withContext(Dispatchers.IO) { workbench.projects.files(project.id, directory) }
    }
    val files = listing.entries
    val parentDirectory = directory.substringBeforeLast('/', "")
    val parentListing = rememberDirectoryListing(project.id, parentDirectory, revision, state.fileRevision,
        enabled = directory.isNotEmpty()) {
        withContext(Dispatchers.IO) { workbench.projects.files(project.id, parentDirectory) }
    }
    // Preserve each real directory's viewport, including the page revealed during a back gesture.
    val directoryViewports = rememberSaveable(project.id, saver = DirectoryViewportsSaver) {
        mutableMapOf<String, androidx.compose.foundation.lazy.LazyListState>()
    }
    val linkedListState = directoryViewports.getOrPut(directory) { androidx.compose.foundation.lazy.LazyListState() }
    val parentListState = directoryViewports.getOrPut(parentDirectory) { androidx.compose.foundation.lazy.LazyListState() }
    LaunchedEffect(files, referencedPath) {
        val index = files.indexOfFirst { it.relative == referencedPath }
        if (index >= 0) linkedListState.scrollToItem(index)
    }
    var menu by remember { mutableStateOf(false) }
    var creatingFile by remember { mutableStateOf(false) }
    var fileActions by remember { mutableStateOf<ProjectFile?>(null) }
    var fileOperation by remember { mutableStateOf<Pair<ProjectFile, String>?>(null) }
    var actionName by remember { mutableStateOf("") }
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val fileScope = rememberCoroutineScope()
    val apkContext = androidx.compose.ui.platform.LocalContext.current
    val apkInstaller = remember(workbench) { dev.zakocoder.app.projects.ProjectApkInstaller(apkContext, workbench.projects) }
    var installingApk by remember(project.id) { mutableStateOf<ProjectFile?>(null) }
    var apkBusy by remember(project.id) { mutableStateOf(false) }
    var apkFailure by remember(project.id) { mutableStateOf<String?>(null) }
    var apkPreparation by remember(project.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val currentApkProject by rememberUpdatedState(project.id)
    val apkUnavailableMessage = stringResource(R.string.apk_install_unavailable)
    val apkPrepareFailedMessage = stringResource(R.string.apk_prepare_failed)
    DisposableEffect(project.id) {
        onDispose { apkPreparation?.cancel() }
    }
    val apkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    val clearNavigationFocus = rememberWorkbenchClearNavigationFocus()
    fun openFile(file: ProjectFile) {
        clearNavigationFocus()
        if (file.directory) directory = file.relative
        else if (file.name.endsWith(".apk", ignoreCase = true)) installingApk = file
        else { showReferencedDirectory = false; workbench.editor.open(project.id, file.relative) }
    }

    var fileName by remember { mutableStateOf("") }
    var uploadProjectId by rememberSaveable { mutableStateOf(project.id) }
    var uploadDirectory by rememberSaveable { mutableStateOf("") }
    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) workbench.importFile(uploadProjectId, uploadDirectory, uri)
    }
    val editor by workbench.editor.state.collectAsStateWithLifecycle()
    LaunchedEffect(project.id, referencedPath) {
        if (referencedPath == null) workbench.editor.restoreWorkspace(project.id)
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, project.id) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) revision++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val editorOpen = editor.projectId == project.id && !showReferencedDirectory
    val childOpen = tasks || git || editorOpen
    var returningToLibrary by remember(directory) { mutableStateOf(false) }
    val back = rememberWorkbenchBackMotion(enabled = backEnabled && LocalWorkbenchPageInteractive.current && !childOpen,
        resetKey = directory) {
        if (returningToLibrary || directReturnToConversation || directory.isEmpty()) onBack() else directory = directory.substringBeforeLast('/', "")
    }
    val renderDirectory: @Composable (String, DirectoryListing<ProjectFile>, androidx.compose.foundation.lazy.LazyListState) -> Unit = { displayedDirectory, displayedListing, viewport ->
        val rowInteractive = displayedDirectory == directory && !childOpen
        val files = displayedListing.entries
        val loading = displayedListing.loading
        val failure = displayedListing.failure?.message.orEmpty()
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            WorkbenchIconButton(onClick = { returningToLibrary = true; back.close() }) {
                WorkbenchIcon(Glyph.Back, description = stringResource(R.string.back_to_library))
            }
            Column(Modifier.weight(1f)) {
                Text(project.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(workbench.projects.bindingPath(project.id) ?: stringResource(R.string.working_copy),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Box {
                WorkbenchIconButton(onClick = { menu = true }) { WorkbenchIcon(Glyph.More, description = stringResource(R.string.project_actions)) }
                WorkbenchActionMenu(expanded = menu && rowInteractive, onDismissRequest = { menu = false }, items = listOf(
                    DropdownItem(text = stringResource(R.string.git_title), onClick = { clearNavigationFocus(); menu = false; git = true }),
                    DropdownItem(text = stringResource(R.string.project_commands), onClick = { clearNavigationFocus(); menu = false; tasks = true }),
                    DropdownItem(text = stringResource(R.string.detect_project), enabled = !state.busy && state.selectedId == project.id,
                        onClick = { menu = false; workbench.redetect() }),
                    DropdownItem(text = stringResource(R.string.export_project), enabled = !state.busy && state.selectedId == project.id,
                        onClick = { menu = false; onExport() }, icon = { WorkbenchIcon(Glyph.Export) }),
                    DropdownItem(text = stringResource(R.string.remove_project), icon = { WorkbenchIcon(Glyph.Trash, tint = MaterialTheme.colorScheme.error) },
                        enabled = !state.busy && state.sessions.none { it.projectId == project.id && it.session.isRunning },
                        onClick = { menu = false; onRemove() })
                ))
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (displayedDirectory.isNotEmpty()) WorkbenchIconButton(onClick = { directory = directory.substringBeforeLast('/', "") }) { WorkbenchIcon(Glyph.Up, description = stringResource(R.string.parent_directory)) }
            Text(displayedDirectory.ifEmpty { stringResource(R.string.project_root) }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            WorkbenchIconButton(onClick = { revision++ }) { WorkbenchIcon(Glyph.Refresh, description = stringResource(R.string.refresh)) }
        }
        if (editor.tabs.any { it.projectId == project.id }) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            WorkbenchTextButton(onClick = { editor.tabs.firstOrNull { it.projectId == project.id }?.let { clearNavigationFocus(); showReferencedDirectory = false; workbench.editor.open(it.projectId, it.path) } }) { Text(stringResource(R.string.editor_drafts)) }
        }
        LazyColumn(Modifier.weight(1f), state = viewport, contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)) {
            if (loading) item { WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (failure.isNotEmpty()) item { Text(failure, color = MaterialTheme.colorScheme.error) }
            if (!loading && failure.isEmpty() && referencedPath != null && displayedDirectory == referencedPath.substringBeforeLast('/', "") && files.none { it.relative == referencedPath }) item {
                Text(stringResource(R.string.ai_linked_file_missing, referencedPath), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (!loading && files.isEmpty() && failure.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    IconTile(Glyph.Projects)
                    Text(stringResource(R.string.directory_empty), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.empty_files_help), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(files, key = { it.relative }) { file ->
                // 文件是连续滚动列表：只画行间分隔线，避免每行边框叠成粗线。
                Surface(color = if (file.relative == referencedPath) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface) {
                    Row(Modifier.fillMaxWidth().combinedClickable(onClick = { openFile(file) }, onLongClick = { fileActions = file })
                        .heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        IconTile(if (file.directory) Glyph.Projects else Glyph.File, Modifier.size(36.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (file.relative == referencedPath) Text(stringResource(R.string.ai_linked_file), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            Text(file.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(if (file.modifiedAt > 0) java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(file.modifiedAt))
                                else stringResource(R.string.file_label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (file.directory) WorkbenchIcon(Glyph.Next) else Text(android.text.format.Formatter.formatShortFileSize(androidx.compose.ui.platform.LocalContext.current, file.sizeBytes),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (file != files.last()) GroupDivider()
            }
        }
        Surface(color = PanelBackground, shadowElevation = 0.dp) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(shape = RoundedCornerShape(12.dp), onClick = { uploadProjectId = project.id; uploadDirectory = directory; upload.launch(arrayOf("*/*")) }, enabled = !state.busy, modifier = Modifier.weight(1f)) {
                    WorkbenchIcon(Glyph.Import, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.upload_file))
                }
                WorkbenchPrimaryButton(shape = RoundedCornerShape(12.dp), onClick = { creatingFile = true }, enabled = !state.busy, modifier = Modifier.weight(1f)) {
                    WorkbenchIcon(Glyph.Add, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.create_file))
                }
            }
        }
    }
    }
    Box(Modifier.fillMaxSize()) {
    // A workspace opened over the conversation reveals that actual conversation on Back.
    if (!directReturnToConversation || !editorOpen) {
    if (!directReturnToConversation && !returningToLibrary && directory.isNotEmpty()) WorkbenchRetainedPage(covered = true) {
        renderDirectory(parentDirectory, parentListing, parentListState)
    }
    WorkbenchRetainedPage(covered = childOpen) {
        Box(Modifier.fillMaxSize().then(back.modifier)) {
            renderDirectory(directory, listing, linkedListState)
        }
    }
    }
    if (tasks) ProjectTasksPage(workbench, project.id, onAi = onAi) { tasks = false }
    else if (git) ProjectGitPage(workbench, project.id, close = { git = false })
    else if (editorOpen) CodeEditorPage(workbench.editor, fullScreen = !directReturnToConversation, lspEnabled = state.settings.editorLspEnabled,
        onLspEnabledChanged = workbench::setEditorLspEnabled, onInstallLsp = { server ->
            workbench.installToolBundles(setOf(server.bundleId))
        }, onConversation = { onAi(project.id) }, onNavigateBack = if (directReturnToConversation) onBack else null) { reference -> if (workbench.referenceAi(project.id, reference)) onAi(project.id) }
    }
    installingApk?.let { file ->
        val needsPermission = apkInstaller.needsSourcePermission()
        WorkbenchAlertDialog(onDismissRequest = { if (!apkBusy) installingApk = null },
            dismissible = !apkBusy,
            title = { Text(stringResource(if (needsPermission) R.string.apk_source_permission else R.string.apk_install)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(if (needsPermission) R.string.apk_source_permission_hint else R.string.apk_install_confirmation, file.relative))
                if (apkBusy) { WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth()); Text(stringResource(R.string.apk_preparing)) }
                apkFailure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = { val finish = LocalWorkbenchDialogAction.current
                WorkbenchTextButton(enabled = !apkBusy, onClick = {
                apkFailure = null
                if (needsPermission) {
                    try { apkLauncher.launch(apkInstaller.sourcePermissionIntent()); finish { installingApk = null } }
                    catch (_: android.content.ActivityNotFoundException) { apkFailure = apkUnavailableMessage }
                    catch (_: SecurityException) { apkFailure = apkUnavailableMessage }
                } else apkPreparation = fileScope.launch {
                    apkBusy = true
                    try {
                        val prepared = apkInstaller.prepare(project.id, file.relative)
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (currentApkProject == project.id) {
                            apkLauncher.launch(prepared)
                            finish { installingApk = null }
                        }
                    }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: android.content.ActivityNotFoundException) { apkFailure = apkUnavailableMessage }
                    catch (_: SecurityException) { apkFailure = apkUnavailableMessage }
                    catch (error: Exception) { apkFailure = error.message ?: apkPrepareFailedMessage }
                    finally { apkBusy = false }
                }
            }) { Text(stringResource(if (needsPermission) R.string.apk_source_permission else R.string.apk_install)) } },
            dismissButton = { WorkbenchDialogButton(enabled = !apkBusy, onClick = { installingApk = null; apkFailure = null }) { Text(stringResource(R.string.cancel)) } })
    }
    fileActions?.let { file -> WorkbenchSheet(file.name, { fileActions = null }) {
        val finish = LocalWorkbenchSheetAction.current
        WorkbenchTextButton(onClick = { finish { openFile(file) } }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.file_open)) }
        WorkbenchTextButton(onClick = { finish { actionName = file.name; fileOperation = file to "rename" } }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.file_rename)) }
        if (!file.directory) WorkbenchTextButton(onClick = { finish { actionName = file.name; fileOperation = file to "copy" } }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.file_copy)) }
        WorkbenchTextButton(onClick = { finish { fileScope.launch { clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText("", file.relative))) } } }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.file_copy_path)) }
        WorkbenchTextButton(onClick = { finish { fileOperation = file to "delete" } }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.file_delete), color = MaterialTheme.colorScheme.error) }
    } }
    fileOperation?.let { (file, action) ->
        WorkbenchAlertDialog(onDismissRequest = { fileOperation = null }, title = { Text(stringResource(when (action) { "rename" -> R.string.file_rename; "copy" -> R.string.file_copy; else -> R.string.file_delete })) },
            text = { if (action == "delete") Text(stringResource(R.string.file_delete_confirmation, file.relative))
                else WorkbenchTextField(actionName, { actionName = it }, singleLine = true, label = stringResource(R.string.file_name)) },
            confirmButton = { WorkbenchDialogButton(onClick = { fileOperation = null; workbench.fileAction(project.id, file.relative, action, actionName) }, enabled = !state.busy && (action == "delete" || actionName.isNotBlank())) { Text(stringResource(if (action == "delete") R.string.file_delete else R.string.editor_save)) } },
            dismissButton = { WorkbenchDialogButton(onClick = { fileOperation = null }) { Text(stringResource(R.string.cancel)) } })
    }
    if (creatingFile) WorkbenchSheet(stringResource(R.string.create_file), { creatingFile = false }) {
        val dismissSheet = LocalWorkbenchSheetDismiss.current
        val finish = LocalWorkbenchSheetAction.current
        WorkbenchTextField(fileName, { fileName = it }, modifier = Modifier.fillMaxWidth(), label = stringResource(R.string.file_name), singleLine = true)
        WorkbenchPrimaryButton(shape = RoundedCornerShape(12.dp), onClick = { val newName = fileName; val parent = directory; finish { workbench.createFile(project.id, parent, newName); fileName = "" } },
            enabled = !state.busy && fileName.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.create)) }
        WorkbenchSecondaryButton(shape = RoundedCornerShape(12.dp), onClick = dismissSheet, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel)) }
    }

}

/** Existing project entry points, exposed before the name-only creation form. */
@Composable
internal fun AddProjectSheet(enabled: Boolean, onDismiss: () -> Unit, onImport: () -> Unit,
                             onCreate: () -> Unit, onClone: () -> Unit, onBind: (() -> Unit)? = null) {
    var work by rememberSaveable { mutableStateOf(false) }
    WorkbenchSheet(stringResource(R.string.workspace_flow_add), onDismiss,
        stringResource(if (work) R.string.workspace_flow_source else R.string.workspace_flow_choose_mode)) {
        val finish = LocalWorkbenchSheetAction.current
        if (!work) {
            ProjectEntryOption(stringResource(R.string.workspace_flow_work), stringResource(R.string.workspace_flow_work_hint),
                Glyph.ProjectAdd, enabled, onClick = { work = true })
            if (onBind != null) ProjectEntryOption(stringResource(R.string.workspace_flow_local), stringResource(R.string.workspace_flow_local_hint),
                Glyph.Projects, enabled, onClick = { finish { onBind() } })
        } else {
            WorkbenchTextButton(onClick = { work = false }) { Text(stringResource(R.string.workspace_flow_change_mode)) }
            Text(stringResource(R.string.workspace_flow_work_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            ProjectEntryOption(stringResource(R.string.mobile_import_source), stringResource(R.string.mobile_import_source_hint),
                Glyph.Import, enabled, onClick = { finish { onImport() } })
            ProjectEntryOption(stringResource(R.string.mobile_create_empty), stringResource(R.string.mobile_create_empty_hint),
                Glyph.ProjectAdd, enabled, onClick = { finish { onCreate() } })
            ProjectEntryOption(stringResource(R.string.git_clone), stringResource(R.string.mobile_clone_hint),
                Glyph.History, enabled, onClick = { finish { onClone() } })
        }
    }
}

@Composable
private fun ProjectEntryOption(title: String, description: String, glyph: Glyph, enabled: Boolean,
                               primary: Boolean = false, onClick: () -> Unit) {
    val foreground = if (primary) androidx.compose.ui.graphics.Color.White else MaterialTheme.colorScheme.onSurface
    MiuixCard(onClick = if (enabled) onClick else null, cornerRadius = 12.dp,
        colors = MiuixCardDefaults.defaultColors(
            color = if (primary) BrandFill else MaterialTheme.colorScheme.surface,
            contentColor = foreground)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            WorkbenchIcon(glyph, Modifier.size(20.dp), tint = foreground)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = foreground)
                Text(description, style = MaterialTheme.typography.bodyMedium,
                    color = if (primary) foreground else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            WorkbenchIcon(Glyph.Next, Modifier.size(16.dp), tint = foreground)
        }
    }
}

/** Store only scroll coordinates and directory keys, never file contents or process state. */
private val DirectoryViewportsSaver = androidx.compose.runtime.saveable.listSaver<
    MutableMap<String, androidx.compose.foundation.lazy.LazyListState>, Any>(
    save = { viewports ->
        viewports.flatMap { (directory, viewport) ->
            listOf(directory, viewport.firstVisibleItemIndex, viewport.firstVisibleItemScrollOffset)
        }
    },
    restore = { saved ->
        saved.chunked(3).associateTo(mutableMapOf()) { values ->
            (values[0] as String) to androidx.compose.foundation.lazy.LazyListState(values[1] as Int, values[2] as Int)
        }
    },
)
