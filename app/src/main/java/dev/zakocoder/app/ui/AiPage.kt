package dev.zakocoder.app.ui

import top.yukonga.miuix.kmp.basic.DropdownItem

import androidx.compose.foundation.background

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.zakocoder.app.ai.AiSlashCommandId
import dev.zakocoder.app.ai.AiSlashCommands
import dev.zakocoder.app.ai.AiSlashParseResult
import dev.zakocoder.app.ai.AiRole
import dev.zakocoder.app.ai.choiceAt
import dev.zakocoder.app.ai.replyChoices
import dev.zakocoder.app.ai.retryMayRepeatActions
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.WorkbenchState
import dev.zakocoder.app.ai.AiDecision

private data class AiImageTarget(val projectId: String?, val conversationId: String)

private val AiImageTargetSaver = listSaver<AiImageTarget?, String>(
    save = { target -> target?.let { listOf(it.projectId.orEmpty(), it.conversationId) } ?: emptyList() },
    restore = { values -> values.takeIf { it.size == 2 }?.let { AiImageTarget(it[0].ifEmpty { null }, it[1]) } },
)

internal fun aiComposerOutgoingText(input: String, quotedMessage: String, withQuote: (String) -> String): String =
    if (quotedMessage.isBlank()) input else withQuote(input)

@Composable
internal fun AiPage(workbench: Workbench, workbenchState: WorkbenchState, onModels: () -> Unit, onProjects: () -> Unit, onTerminal: (String) -> Unit, onExtensions: () -> Unit = {}, onAddModel: () -> Unit = onModels, onOpenNavigation: () -> Unit = {}, onProjectPath: (String, String) -> Unit = { _, _ -> }, historyRequest: Int = 0, onHistoryRequestConsumed: () -> Unit = {}, onConversations: (() -> Unit)? = null, onMemory: () -> Unit = {}, onBrowser: () -> Unit = {}, onSkills: () -> Unit = onExtensions, onMcp: () -> Unit = onExtensions, onOpenTerminals: () -> Unit = {}, onSwipeWorkspace: (() -> Unit)? = null, workspaceMotion: ConversationWorkspaceMotion? = null) {
    val state by workbench.ai.state.collectAsStateWithLifecycle()
    val openFloating = rememberEnableFloatingConversation(workbench, expanded = true)
    val context = androidx.compose.ui.platform.LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    var quotedMessage by rememberSaveable(state.projectId, state.conversationId) { mutableStateOf("") }
    var quotedTurn by rememberSaveable(state.projectId, state.conversationId) { mutableIntStateOf(0) }
    var quotedUser by rememberSaveable(state.projectId, state.conversationId) { mutableStateOf(false) }
    val models by workbench.ai.models.state.collectAsStateWithLifecycle()
    val usageStatistics by workbench.ai.usageStatistics.collectAsStateWithLifecycle()
    val globalSkills by workbench.ai.globalSkills.collectAsStateWithLifecycle()
    val slashSkills = if (globalSkills.skillsInitialized) globalSkills.skills else state.skills
    val changeReads = remember(state.projectId, state.conversationId, state.workspaceRevision,
        state.checkpointId, state.turn, state.active, state.restoring, state.permissionsLoading) {
        AiConversationChangesCache(workbench.ai::checkpointList, workbench.ai::checkpointChanges)
    }
    val entryAnimations = remember(state.projectId, state.conversationId) { LiveEntryAnimations(state.timeline.map { it.id }) }
    entryAnimations.observe(state.timeline.map { it.id }, state.active)
    val toolEntrances = remember(state.projectId, state.conversationId, state.turn) { ToolEntrances(state.events) }
    toolEntrances.observe(state.drafts, state.events)
    var commands by rememberSaveable(state.projectId, state.conversationId) { mutableStateOf(false) }
    var commandsTurn by rememberSaveable(state.projectId, state.conversationId) { mutableIntStateOf(0) }
    var checkpoints by remember { mutableStateOf(false) }
    var retryTarget by remember(state.projectId, state.conversationId, state.replyPath) { mutableStateOf<dev.zakocoder.app.ai.AiEntry?>(null) }
    var editingMessage by remember { mutableStateOf(false) }
    var messageActionError by remember(state.projectId, state.conversationId) { mutableStateOf<Int?>(null) }
    var attaching by remember { mutableStateOf(false) }
    var imageTarget by rememberSaveable(stateSaver = AiImageTargetSaver) { mutableStateOf<AiImageTarget?>(null) }
    val imagePicker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = imageTarget
        imageTarget = null
        target?.let { workbench.ai.addImages(uris, it.projectId, it.conversationId) }
    }
    val pageInteractive = LocalWorkbenchPageInteractive.current
    var disclosure by remember { mutableStateOf(false) }
    var capabilityPackagesOpen by remember(state.projectId) { mutableStateOf(false) }
    var inspecting by remember { mutableStateOf<dev.zakocoder.app.ai.AiReview?>(null) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var follow by rememberSaveable(state.projectId, state.conversationId) { mutableStateOf(true) }
    var readingPaused by rememberSaveable(state.projectId, state.conversationId) { mutableStateOf(false) }
    var automaticScroll by remember { mutableStateOf(false) }
    val dragging by listState.interactionSource.collectIsDraggedAsState()
    val uiScope = rememberCoroutineScope()
    val atBottom by remember { derivedStateOf { !listState.canScrollForward } }
    val readingScroll = remember(listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    readingPaused = true
                    follow = false
                }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(listState, state.conversationId) {
        var userDragged = false
        snapshotFlow { Triple(dragging, listState.isScrollInProgress, listState.canScrollForward) }
            .collect { (drag, scrolling, canScroll) ->
                if (drag) { userDragged = true; readingPaused = true; follow = false }
                else if (!scrolling && userDragged) {
                    // Only the conversation's actual gesture can resume it at the end. Inner
                    // reasoning/layout changes must not undo an explicit reading pause.
                    if (!canScroll) { readingPaused = false; follow = true }
                    userDragged = false
                }
            }
    }
    ConversationEndFollower(listState, state.projectId to state.conversationId,
        enabled = follow && !readingPaused && !dragging && !automaticScroll && state.timeline.isNotEmpty(),
        canFollow = { follow && !readingPaused && !automaticScroll })
    var history by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(historyRequest) { if (historyRequest > 0) { history = true; onHistoryRequestConsumed() } }
    var deleting by remember { mutableStateOf<String?>(null) }
    var link by remember { mutableStateOf<String?>(null) }
    val uriHandler = LocalUriHandler.current
    var permissions by remember { mutableStateOf(false) }
    var choose by remember { mutableStateOf(false) }
    var planDetails by remember(state.projectId, state.conversationId) { mutableStateOf(false) }
    var taskCenterOpen by rememberSaveable { mutableStateOf(false) }
    var detailPanel by rememberSaveable(state.projectId, state.conversationId) { mutableStateOf<String?>(null) }
    val composerFocusDismiss = rememberComposerFocusDismissState()
    val composerState = rememberSaveableStateHolder()
    val detailState = rememberSaveableStateHolder()
    val keyboardOpen = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
    var more by remember { mutableStateOf(false) }
    var modelPicker by remember { mutableStateOf(false) }
    LaunchedEffect(workbenchState.selectedId) { if (state.projectId == null) workbench.ai.select(workbenchState.selectedId) }
    val project = workbenchState.projects.singleOrNull { it.id == state.projectId }
    val preparationTexts = setOf(stringResource(R.string.ai_checkpoint_created), stringResource(R.string.ai_project_overview_loaded))
    val displayActivity = remember(state.timeline, state.events, state.active, state.resumedHistory, preparationTexts) { aiDisplayActivity(state, preparationTexts) }
    val focusRequest by workbench.ai.conversationFocus.collectAsStateWithLifecycle()
    var highlightedEntry by remember(state.projectId, state.conversationId) { mutableStateOf<String?>(null) }
    var revealedRequest by remember(state.projectId, state.conversationId) { mutableStateOf<dev.zakocoder.app.ai.AiConversationFocus?>(null) }
    var matchedText by remember(state.projectId, state.conversationId) { mutableStateOf<Pair<String, IntRange>?>(null) }
    matchedText?.let { (body, range) -> AiFullText(body, range) { matchedText = null } }
    LaunchedEffect(focusRequest?.requestId, state.projectId, state.conversationId, state.restoring, state.permissionsLoading, displayActivity.entries, pageInteractive) {
        val request = focusRequest ?: return@LaunchedEffect
        if (!pageInteractive || request.projectId != state.projectId || request.conversationId != state.conversationId || state.restoring || state.permissionsLoading) return@LaunchedEffect
        val target = displayActivity.focusRow(state, request.entryId)
        val index = displayActivity.entries.indexOfFirst { it.id == target }
        if (index >= 0) {
            follow = false
            revealedRequest = request
            highlightedEntry = target
            // Compose the disclosure state before measuring the destination; a matched tool
            // then brings its own output into view after the existing expansion animation.
            androidx.compose.runtime.withFrameNanos { }
            listState.scrollToItem(index)
            request.sourceRange?.let { range ->
                val entry = state.timeline.firstOrNull { it.id == request.entryId }
                val body = entry?.let {
                    if (it.role == AiRole.User) it.text.take((it.inputLength ?: it.text.substringBefore("\n\n[Referenced ").length).coerceIn(0, it.text.length))
                    else it.text
                }
                if (body != null && !range.isEmpty() && range.first >= 0 && range.last < body.length) matchedText = body to range
                else messageActionError = R.string.ai_message_retry_unavailable
            }
        } else if (request.entryId.isNotBlank()) messageActionError = R.string.ai_message_retry_unavailable
        workbench.ai.consumeConversationFocus(request.requestId)
    }
    LaunchedEffect(highlightedEntry, revealedRequest?.requestId) {
        if (highlightedEntry != null) { kotlinx.coroutines.delay(3500); highlightedEntry = null }
    }
    val lastAnswers = remember(displayActivity.entries, displayActivity.tools) { displayActivity.finalAnswers().filterValues { it.text.isNotEmpty() } }
    val answerActionIds = remember(displayActivity.entries, displayActivity.tools, state.active, state.turn, state.questionContinuation) {
        displayActivity.answerActionIds(state)
    }

    if (capabilityPackagesOpen) CapabilityPackageBindings(workbench, state.projectId, project?.name.orEmpty()) { capabilityPackagesOpen = false }
    Column(Modifier.fillMaxSize().dismissComposerFocusOnOutsidePress(composerFocusDismiss).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            WorkbenchIconButton(onClick = onOpenNavigation) {
                WorkbenchIcon(Glyph.Menu, Modifier.size(22.dp), description = stringResource(R.string.app_navigation_open))
            }
            WorkbenchTextButton(onClick = { onConversations?.invoke() ?: run { choose = true } }, enabled = !state.active && !state.restoring && !state.imagesLoading && !state.permissionsLoading && !state.permissionsSaving,
                modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(state.conversations.firstOrNull { it.id == state.conversationId }?.title?.trim()?.takeIf { it.isNotBlank() } ?: stringResource(R.string.ai_conversation),
                        modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Start,
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, fontSize = 16.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(project?.name ?: stringResource(R.string.select_project), maxLines = 1,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Start,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f, fill = false))
                        WorkbenchIcon(Glyph.ChevronDown, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            WorkbenchIconButton(onClick = {
                if (state.projectId == null) workbench.newGeneralConversation() else workbench.ai.conversation()
                readingPaused = false
                follow = true
            }, enabled = state.projectId == workbenchState.selectedId && !workbenchState.loading && !workbenchState.busy &&
                !state.active && !state.restoring && !state.imagesLoading && !state.permissionsLoading &&
                !state.permissionsSaving && !state.historyError) {
                WorkbenchIcon(Glyph.Add, description = stringResource(R.string.ai_new_conversation))
            }
            Box {
                WorkbenchIconButton(onClick = { more = true }) { WorkbenchIcon(Glyph.More, description = stringResource(R.string.ai_more)) }
                WorkbenchActionMenu(expanded = more && pageInteractive, onDismissRequest = { more = false }, items = listOf(
                    DropdownItem(text = stringResource(R.string.nav_terminal), icon = { WorkbenchIcon(Glyph.Terminal) },
                        onClick = { more = false; onOpenTerminals() }),
                    DropdownItem(text = stringResource(R.string.agent_memory_title), icon = { WorkbenchIcon(Glyph.Storage, it) }, onClick = { more = false; onMemory() }),
                    DropdownItem(text = stringResource(R.string.browser_title), icon = { WorkbenchIcon(Glyph.Globe, it) }, onClick = { more = false; onBrowser() }),
                    DropdownItem(text = stringResource(R.string.ai_history), icon = { WorkbenchIcon(Glyph.History) },
                        enabled = project != null && !state.active && !state.restoring,
                        onClick = { more = false; history = true }),
                    DropdownItem(text = stringResource(R.string.ai_file_changes_title), icon = { WorkbenchIcon(Glyph.File, it) },
                        onClick = { more = false; detailPanel = "changes" }),
                    DropdownItem(text = stringResource(R.string.center_title), icon = { WorkbenchIcon(Glyph.History, it) },
                        onClick = { more = false; taskCenterOpen = true }),
                    DropdownItem(text = stringResource(R.string.ai_agent_settings), icon = { WorkbenchIcon(Glyph.Settings, it) },
                        onClick = { more = false; detailPanel = "agents" }),
                    DropdownItem(text = stringResource(R.string.ai_current_plan), icon = { WorkbenchIcon(Glyph.Check, it) }, enabled = state.plan.isNotEmpty(),
                        onClick = { more = false; planDetails = true }),
                    DropdownItem(text = stringResource(R.string.ai_requests), icon = { WorkbenchIcon(Glyph.Info) },
                        onClick = { more = false; detailPanel = "requests" }),
                    DropdownItem(text = stringResource(R.string.workspace_open), icon = { WorkbenchIcon(Glyph.Projects) },
                        enabled = project != null, onClick = { more = false; onConversations?.invoke() ?: onProjects() }),
                    DropdownItem(text = stringResource(R.string.ai_checkpoints), icon = { WorkbenchIcon(Glyph.Undo) }, enabled = project != null && !state.active && !state.restoring,
                        onClick = { more = false; checkpoints = true }),
                    DropdownItem(text = stringResource(R.string.ai_data_details), icon = { WorkbenchIcon(Glyph.Info) }, onClick = { more = false; disclosure = true }),
                    DropdownItem(text = stringResource(R.string.floating_title), icon = { WorkbenchIcon(Glyph.OpenWindow, it) },
                        onClick = { more = false; openFloating() })
                ))
            }
        }
        if (state.planningMode) Text(stringResource(R.string.ai_planning_mode_hint), fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        messageActionError?.let { error ->
            Text(stringResource(error), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (state.interrupted) Text(stringResource(R.string.ai_interrupted), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (state.error.isNotEmpty()) Text(state.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (!state.active && state.resumePoint != null && state.questionContinuation == null) {
            if (state.resumePoint?.uncertain == true) Text(stringResource(R.string.ai_resume_uncertain), style = MaterialTheme.typography.bodySmall)
            ResumeProgressBar(state, onChanges = { detailPanel = "changes" }, onLog = { event ->
                state.projectId?.let { workbench.ai.focusConversationEntry(it, state.conversationId, event) }
            }, onAgents = { detailPanel = "agents" }) {
                if (!workbench.ai.resumeInterrupted()) messageActionError = R.string.ai_command_unavailable
            }
        } else if (!state.active && state.taskDiagnostic.startsWith("task_budget:")) WorkbenchTextButton(onClick = { workbench.ai.continueBudget() }, enabled = !state.historyError) {
            Text(stringResource(R.string.ai_budget_continue))
        }
        if (state.active) AiRetryStatus(state.retryNotice)
        if (state.historyError && workbench.ai.canRetryHistorySave) WorkbenchTextButton(onClick = { workbench.ai.retryHistorySave() }) {
            Text(stringResource(R.string.ai_history_retry_save))
        }
        if (state.historyError && !workbench.ai.canRetryHistorySave) AiHistoryRecoveryActions(state.historyProblem,
            enabled = !state.active && !state.restoring && !state.permissionsLoading && !state.permissionsSaving,
            onRetry = workbench.ai::retryHistoryLoad,
            onRemove = {
                messageActionError = null
                if (!workbench.ai.recoverUnreadableConversation(it)) messageActionError = R.string.ai_history_read_unavailable
            })
        if (state.active || state.permissionsLoading) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        if (state.permissionsLoading) Text(stringResource(R.string.ai_loading_conversation), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.recoveryNotes.isNotEmpty() && !state.active) Text(stringResource(R.string.ai_recovery_available), style = MaterialTheme.typography.labelSmall)
        if (state.historyTrimmed) Text(stringResource(R.string.ai_history_trimmed), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        key(state.projectId, state.conversationId) { Box(Modifier.weight(1f).fillMaxWidth().testTag("ai-message-viewport")
            .conversationSwipeNavigation(enabled = pageInteractive && !more && !modelPicker && !permissions && !attaching &&
                !choose && !history && !capabilityPackagesOpen && detailPanel == null && !checkpoints && !commands,
                motion = workspaceMotion, onStart = onSwipeWorkspace)) { LazyColumn(Modifier.fillMaxSize().nestedScroll(readingScroll), state = listState, verticalArrangement = Arrangement.spacedBy(0.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 12.dp)) {
            if (state.timeline.isEmpty()) item { Column(Modifier.fillMaxWidth().padding(vertical = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                WorkbenchIcon(Glyph.Ai, Modifier.size(30.dp), tint = MaterialTheme.colorScheme.primary)
                Text(stringResource(R.string.ai_ready_title), fontSize = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                Text(stringResource(R.string.ai_execution_empty), fontSize = 13.sp, lineHeight = 21.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (project == null) WorkbenchSecondaryButton(onClick = onProjects) { Text(stringResource(R.string.ai_select_project_first)) }
                else if (!state.configured) WorkbenchSecondaryButton(onClick = onModels) { Text(stringResource(R.string.ai_models_add_first)) }
            } }
            itemsIndexed(displayActivity.entries, key = { _, entry -> entry.id }, contentType = { _, entry ->
                when {
                    entry.id in displayActivity.tools -> "tool-group"
                    entry.id in displayActivity.preparation -> "preparation"
                    entry.toolId != null -> "tool"
                    else -> entry.role.name
                }
            }) { index, entry ->
                val animateOnMount = remember(entry.id) { entryAnimations.consume(entry.id) }
                val live = state.isLiveRow(entry)
                Column(Modifier.fillMaxWidth().testTag("ai-message-${entry.id}").background(if (highlightedEntry == entry.id) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .35f) else androidx.compose.ui.graphics.Color.Transparent).animateItem(fadeInSpec = if (entry.toolId != null || displayActivity.tools.containsKey(entry.id) || entry.role == AiRole.Assistant) null else androidx.compose.animation.core.tween(180),
                    placementSpec = if (state.active && entry.turn == state.turn) null else androidx.compose.animation.core.tween(220), fadeOutSpec = null)) {
                if (displayActivity.tools.containsKey(entry.id)) ProcessArrival(live,
                    toolEntrances.events[displayActivity.tools[entry.id]?.firstOrNull()?.id]) { AiReadActivity(requireNotNull(displayActivity.tools[entry.id]), displayActivity.preparation[entry.id].orEmpty(),
                    revealToolId = state.timeline.firstOrNull { it.id == revealedRequest?.entryId }?.toolId,
                    revealRequest = revealedRequest?.requestId, highlightTool = highlightedEntry == entry.id, active = live, entrances = toolEntrances.events) }
                else if (displayActivity.preparation.containsKey(entry.id)) AiPreparationActivity(requireNotNull(displayActivity.preparation[entry.id]))
                else if (entry.toolId == null) Column(Modifier.fillMaxWidth()) {
                    AiMessage(entry, state.projectId, onProjectPath = { path -> state.projectId?.let { onProjectPath(it, path) } }, onLink = { link = it }, imageLoader = workbench.ai::imageThumbnail, onReadingInteraction = { readingPaused = true; follow = false }, animateOnMount = animateOnMount, reasoningStreaming = displayActivity.reasoningStreaming(state, entry.id), responseStreaming = live && state.timeline.lastOrNull { it.turn == state.turn && it.role == AiRole.Assistant && it.toolId == null }?.let { displayActivity.containsEntry(entry.id, it.id) } == true,
                        onReadingResume = { if (atBottom) { readingPaused = false; follow = true } },
                        onRetry = if (!state.active && state.questionContinuation == null && !state.restoring && !state.permissionsLoading && !state.permissionsSaving && !state.historyError && state.configured && state.timeline.any { it.turn == entry.turn && it.role == AiRole.User }) ({
                            retryTarget = state.timeline.first { it.turn == entry.turn && it.role == AiRole.User }; editingMessage = false
                        }) else null,
                        onEdit = if (entry.role == AiRole.User && !state.active && state.questionContinuation == null && !state.restoring && !state.permissionsLoading && !state.permissionsSaving && !state.historyError && state.configured) ({ retryTarget = entry; editingMessage = true }) else null,
                        revealRequest = revealedRequest?.takeIf { displayActivity.containsEntry(entry.id, it.entryId) }?.requestId,
                        onQuote = if (!state.active && !state.restoring && state.questionContinuation == null && entry.text.isNotBlank()) ({
                            quotedMessage = entry.text.take(2000) + if (entry.text.length > 2000) "…" else ""
                            quotedTurn = entry.turn; quotedUser = entry.role == AiRole.User
                        }) else null,
                        onRequests = if (state.requests.any { it.turn == entry.turn }) ({ detailPanel = "requests" }) else null,
                        showActions = entry.id in answerActionIds,
                        actions = if (entry.turn > 0 && lastAnswers[entry.turn]?.id == entry.id && entry.id in answerActionIds) ({
                            AiConversationChangeCard(state, entry.turn, workbench.editor.languages, workbench.ai::undo,
                                changeReads::checkpoints, changeReads::changes, compact = true)
                        }) else null)
                }
                else state.events.find { it.id == entry.toolId }?.let { event ->
                    val terminalId = if (event.tool in setOf(dev.zakocoder.app.ai.AiTool.StartTerminal, dev.zakocoder.app.ai.AiTool.ReadTerminal, dev.zakocoder.app.ai.AiTool.SendTerminalInput) && event.status == dev.zakocoder.app.ai.AiToolStatus.Succeeded)
                        runCatching { org.json.JSONObject(event.output).getString("terminal_id") }.getOrNull() else null
                    val terminal = workbenchState.sessions.singleOrNull { it.id == terminalId && it.projectId == state.projectId }
                    val question = state.questions.singleOrNull { it.eventId == event.id }
                    if (question != null) {
                        val projectId = state.projectId
                        val continuation = state.questionContinuation?.takeIf { it.questionId == question.id }
                        val canAnswer = continuation != null && projectId != null && !state.active && !state.restoring && !state.historyError && state.configured &&
                            !state.permissionsLoading && !state.permissionsSaving && !models.loading && !models.saving && !workbenchState.busy
                        AiQuestionCard(question, enabled = canAnswer,
                            onAnswer = { answer ->
                                messageActionError = null
                                if (projectId != null && !workbench.ai.answerQuestion(projectId, state.conversationId, question.id, answer)) messageActionError = R.string.ai_command_unavailable
                            },
                            onResume = if (continuation != null && question.answer != null && !state.active) ({
                                messageActionError = null
                                if (projectId != null && !workbench.ai.resumeQuestion(projectId, state.conversationId, question.id)) messageActionError = R.string.ai_command_unavailable
                            }) else null)
                    } else ProcessArrival(live, toolEntrances.events[event.id]) {
                        AiToolCard(event, terminal?.number, onTerminal = { terminal?.let { onTerminal(it.id) } },
                            revealRequest = revealedRequest?.takeIf { it.entryId == entry.id }?.requestId, highlighted = highlightedEntry == entry.id)
                    }
                }
                if (entry.turn > 0 && displayActivity.entries.getOrNull(index + 1)?.turn != entry.turn) {
                    AgentTurnSummary(state, entry.turn) { detailPanel = "agents" }
                    if (entry.turn != state.turn || (!state.active && state.questionContinuation == null)) {
                        AiVerificationPanel(state, entry.turn,
                            onLogs = { eventId -> state.projectId?.let { workbench.ai.focusConversationEntry(it, state.conversationId, eventId) } },
                            onChanges = { detailPanel = "changes" }, onRestore = { checkpoints = true })
                    }
                    if (entry.turn == state.turn && state.active) {
                        AiConversationProgress(state, onDetails = { planDetails = true })
                    }
                    if (lastAnswers[entry.turn] == null && !(state.active && entry.turn == state.turn))
                        AiConversationChangeCard(state, entry.turn, workbench.editor.languages, workbench.ai::undo,
                            changeReads::checkpoints, changeReads::changes, compact = true)
                    if (!((state.active || state.questionContinuation != null) && entry.turn == state.turn)) {
                        if (state.otherReplies.isNotEmpty()) {
                            val choices = state.replyChoices(entry.turn)
                            if (choices.size > 1) AiReplyPicker(choices.indexOf(state.choiceAt(entry.turn)), choices.size,
                                !state.active && !state.permissionsLoading && !state.restoring && state.questionContinuation == null) { index, delete ->
                                val projectId = state.projectId ?: return@AiReplyPicker
                                val owner = state.conversationId
                                uiScope.launch {
                                    if (workbench.ai.switchReply(projectId, owner, entry.turn, entry.id, choices[index], delete)) {
                                        messageActionError = null
                                        follow = false
                                    } else messageActionError = R.string.ai_reply_switch_failed
                                }
                            }
                        }
                        AiTurnFooter(state, entry.turn)
                    }
                }
                }
            }
            items(if (state.active) toolEntrances.drafts else emptyList(), key = { "draft-${it.index}" }) { draft ->
                Column(Modifier.animateItem(fadeInSpec = null, placementSpec = null, fadeOutSpec = null)) {
                    ProcessArrival(true, toolEntrances.draft(draft)) { AiToolLivePreview(draft) }
                }
            }
            item(key = "conversation-bottom") { Spacer(Modifier.height(with(androidx.compose.ui.platform.LocalDensity.current) { 36.sp.toDp() })) }
        }
        if (!follow && !atBottom) Row(Modifier.align(Alignment.BottomEnd), horizontalArrangement = Arrangement.End) {
            WorkbenchTextButton(onClick = {
                readingPaused = false
                follow = true
                uiScope.launch {
                    automaticScroll = true
                    try { listState.animateScrollToItem((listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)) } finally { automaticScroll = false; follow = true }
                }
            }, modifier = Modifier.heightIn(min = 48.dp).testTag("ai-latest-overlay")) {
                WorkbenchIcon(Glyph.Down, Modifier.size(15.dp)); Spacer(Modifier.width(5.dp)); Text(stringResource(R.string.ai_latest), fontSize = 12.sp)
            }
        }
        }
        }
        AiImageAttachments(state.pendingImages, workbench.ai::imageThumbnail, enabled = !state.active && !state.imagesLoading, onRemove = workbench.ai::removeImage)
        state.shareImport?.let { AiSharedFileImportProgress(it) }
            ?: run { if (state.imagesLoading) Text(stringResource(R.string.ai_images_loading), style = MaterialTheme.typography.labelSmall) }
        if (state.references.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            state.references.forEachIndexed { index, reference -> InputChip(selected = true, onClick = { workbench.ai.removeReference(index) }, enabled = !state.active && !state.imagesLoading,
                label = { AiReferenceLabel(reference) }, trailingIcon = { WorkbenchIcon(Glyph.Close, Modifier.size(14.dp)) }) }
        }
        AiTaskQueuePanel(state.queuedMessages, state.active, enabled = !state.restoring && !state.historyError && !state.permissionsLoading && !state.permissionsSaving && state.questionContinuation == null,
            onCancel = workbench.ai::cancelQueued, onStart = {
                messageActionError = null
                if (!workbench.ai.startQueued(it)) messageActionError = R.string.ai_command_unavailable
            })
        composerState.SaveableStateProvider("${state.projectId}:${state.conversationId}") {
        var sendPending by remember { mutableStateOf(false) }
        val editor by rememberSaveable(stateSaver = ComposerDraft.Saver) { mutableStateOf(androidx.compose.foundation.text.input.TextFieldState()) }
        val draft: ComposerDraft = remember(editor) { ComposerDraft(editor) }
        var input: String by draft
        val rejectedPastes = remember { kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.CONFLATED) }
        DisposableEffect(rejectedPastes) { onDispose { rejectedPastes.close() } }
        val inputTransformation = remember(editor, rejectedPastes) {
            androidx.compose.foundation.text.input.InputTransformation {
                if (length > 64000) {
                    revertAllChanges()
                    rejectedPastes.trySend(originalText.toString())
                }
            }
        }
        var pasteRejected by remember(input) { mutableStateOf(false) }
        var slashAction by rememberSaveable { mutableStateOf<AiSlashCommandId?>(null) }
        var slashArgument by remember { mutableStateOf("") }
        val draftError: ComposerDraftError = remember(editor) { ComposerDraftError(editor) }
        var slashError: Int? by draftError
        val onRejectedPaste by rememberUpdatedState<(String) -> Unit>({ previous -> if (input == previous) pasteRejected = true })
        LaunchedEffect(rejectedPastes) {
            for (previous in rejectedPastes) onRejectedPaste(previous)
        }
        var explicitSkillPath by remember { mutableStateOf<String?>(null) }
        var explicitSkillTask by remember { mutableStateOf("") }
        val parsedInput = remember(input) { AiSlashCommands.parse(input) }
        val commandInput = parsedInput != AiSlashParseResult.None
        val commandBusy = state.active || state.restoring || state.permissionsLoading || state.permissionsSaving ||
            state.questionContinuation != null || state.historyError || workbenchState.busy
        fun quotedTask(text: String): String = aiComposerOutgoingText(text, quotedMessage) { outgoing ->
            resources.getString(R.string.ai_quote_context, quotedTurn,
                resources.getString(if (quotedUser) R.string.ai_quote_user else R.string.ai_quote_assistant), quotedMessage, outgoing)
        }
        fun sent() {
            input = ""
            quotedMessage = ""
            explicitSkillPath = null
            slashError = null
            messageActionError = null
            follow = true
            readingPaused = false
        }
        LaunchedEffect(sendPending) { if (sendPending) sendPending = false }
        fun dispatchCommand(text: String) {
            slashError = null
            when (val parsed = AiSlashCommands.parse(text)) {
                AiSlashParseResult.None -> Unit
                is AiSlashParseResult.Unknown -> slashError = R.string.ai_slash_unknown
                is AiSlashParseResult.Invalid -> slashError = R.string.ai_command_invalid
                is AiSlashParseResult.Skill -> {
                    if (commandBusy) { slashError = R.string.ai_slash_busy; return }
                    if (project == null) { slashError = R.string.select_project_first; return }
                    if (!state.configured) { slashError = R.string.ai_slash_model_required; return }
                    val matches = slashSkills.filter { it.valid && it.name == parsed.name }
                    val selected = matches.singleOrNull() ?: matches.singleOrNull { it.path == explicitSkillPath }
                    when {
                        matches.isEmpty() -> slashError = R.string.ai_slash_skill_not_found
                        selected == null -> { slashArgument = parsed.name; explicitSkillTask = parsed.task; slashAction = AiSlashCommandId.Skill; slashError = R.string.ai_slash_skill_ambiguous }
                        parsed.task.isBlank() -> { input = slashSkillCommand(selected.name); explicitSkillPath = selected.path; slashError = R.string.ai_slash_skill_task_hint }
                        workbench.ai.sendWithSkill(quotedTask(parsed.task), selected.path) -> sent()
                        else -> slashError = R.string.ai_command_unavailable
                    }
                }
                is AiSlashParseResult.Command -> {
                    val id = parsed.id
                    if (parsed.arguments.isNotBlank() && id !in setOf(AiSlashCommandId.Rename, AiSlashCommandId.Compact, AiSlashCommandId.Skill)) {
                        slashError = R.string.ai_command_no_arguments; return
                    }
                    if (id in setOf(AiSlashCommandId.New, AiSlashCommandId.Rename, AiSlashCommandId.Compact, AiSlashCommandId.Thinking, AiSlashCommandId.Export, AiSlashCommandId.Import, AiSlashCommandId.Recap) && commandBusy) {
                        slashError = R.string.ai_slash_busy; return
                    }
                    if (id in setOf(AiSlashCommandId.Sessions, AiSlashCommandId.Rename, AiSlashCommandId.Compact, AiSlashCommandId.Permissions, AiSlashCommandId.Export, AiSlashCommandId.Import, AiSlashCommandId.Recap) && project == null) {
                        slashError = R.string.select_project_first; return
                    }
                    if (id in setOf(AiSlashCommandId.Thinking, AiSlashCommandId.Compact) && !state.configured) {
                        slashError = R.string.ai_slash_model_required; return
                    }
                    when (id) {
                        AiSlashCommandId.New -> {
                            workbench.newGeneralConversation()
                        }
                        AiSlashCommandId.Sessions -> history = true
                        AiSlashCommandId.Model -> modelPicker = true
                        AiSlashCommandId.Mcp -> onMcp()
                        AiSlashCommandId.Permissions -> permissions = true
                        AiSlashCommandId.Stop -> {
                            if (!state.active && state.questionContinuation == null) { slashError = R.string.ai_command_not_running; return }
                            workbench.ai.stop()
                        }
                        else -> { slashArgument = parsed.arguments; explicitSkillTask = ""; slashAction = id }
                    }
                    input = ""
                }
            }
        }
        slashError?.let { error -> Text(stringResource(error), fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) }
        val skillDiscovery = slashAction == AiSlashCommandId.Skill || input.trimStart().startsWith("/skill", ignoreCase = true)
        LaunchedEffect(skillDiscovery) { if (skillDiscovery && !globalSkills.skillsInitialized) workbench.ai.refreshGlobalSkills() }
        AiSlashMenu(input, slashSkills, onChoose = { value ->
            if (value.startsWith("/skill:")) { input = value; explicitSkillPath = null; slashError = null }
            else dispatchCommand(value)
        }, modifier = Modifier.padding(bottom = 6.dp), onSkillChoose = { skill ->
            input = slashSkillCommand(skill.name); explicitSkillPath = skill.path; slashError = null
        })
        if (pageInteractive) slashAction?.let { action ->
            AiSlashPanels(workbench, state.copy(skills = slashSkills,
                skillsLoading = globalSkills.skillsLoading || (!globalSkills.skillsInitialized && state.skillsLoading),
                skillError = if (globalSkills.skillsInitialized) globalSkills.skillError else state.skillError), action, slashArgument, onDismiss = { slashAction = null },
                onSkills = { slashAction = null; onSkills() }, onSkillChosen = { skill ->
                    slashAction = null
                    explicitSkillPath = skill.path
                    if (explicitSkillTask.isNotBlank()) {
                        input = slashSkillCommand(skill.name) + explicitSkillTask
                        dispatchCommand(input)
                    } else { input = slashSkillCommand(skill.name); slashError = R.string.ai_slash_skill_task_hint }
                    explicitSkillTask = ""
                })
        }
        val outgoing = quotedTask(input)
        if (state.active && state.questionContinuation == null && input.isNotBlank() && !commandInput) AiRunningInputActions(
            enabled = input.isNotBlank() && outgoing.length <= 16000 && !state.historyError && state.phase != dev.zakocoder.app.ai.AiPhase.Stopping &&
                state.queuedMessages.count { it.status == dev.zakocoder.app.ai.AiQueuedStatus.Pending } < dev.zakocoder.app.ai.AiTaskQueue.MAX_PENDING,
            onSteer = {
                messageActionError = null
                if (workbench.ai.enqueue(outgoing, dev.zakocoder.app.ai.AiQueuedKind.Steer)) sent()
                else messageActionError = R.string.ai_queue_add_failed
            },
            onFollowUp = {
                messageActionError = null
                if (workbench.ai.enqueue(outgoing, dev.zakocoder.app.ai.AiQueuedKind.FollowUp)) sent()
                else messageActionError = R.string.ai_queue_add_failed
            })
        if (quotedMessage.isNotBlank()) Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(8.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ai_quote_preview, quotedMessage), Modifier.weight(1f), maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                WorkbenchIconButton(onClick = { quotedMessage = "" }) { WorkbenchIcon(Glyph.Close, Modifier.size(16.dp), description = stringResource(R.string.ai_quote_clear)) }
            }
        }
        if (pasteRejected) Text(stringResource(R.string.ai_input_paste_rejected, 64000),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        else if (outgoing.length > 16000) Text(stringResource(R.string.ai_input_too_long, outgoing.length, 16000),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        AiComposerDock(input, {
            if (it.length <= 64000) { input = it; slashError = null; pasteRejected = false }
            else pasteRejected = true
        },
            focusDismissState = composerFocusDismiss, editor = editor, inputTransformation = inputTransformation, modifier = Modifier.padding(bottom = 4.dp),
            inputEnabled = state.questionContinuation == null && !state.restoring && !state.imagesLoading && !state.permissionsLoading && !state.permissionsSaving,
            awaitingAnswer = state.questionContinuation != null,
            attachEnabled = project != null && !state.active && state.questionContinuation == null && !state.restoring && !state.imagesLoading && !state.permissionsLoading && !state.permissionsSaving,
            running = (state.active || state.questionContinuation != null) && !commandInput,
            sendEnabled = if (commandInput) !state.restoring && !state.permissionsLoading && !state.permissionsSaving else if (state.active || state.questionContinuation != null) !state.restoring && state.phase != dev.zakocoder.app.ai.AiPhase.Stopping else project != null && !state.restoring && state.configured && !state.imagesLoading && !models.loading && !models.saving && !state.permissionsLoading && !state.permissionsSaving && !state.historyError && !sendPending && (input.isNotBlank() || state.pendingImages.isNotEmpty()) && outgoing.length <= 16000 && !workbenchState.busy,
            onAttach = { attaching = true },
            onSend = {
                if (commandInput) dispatchCommand(input)
                else if (state.active || state.questionContinuation != null) workbench.ai.stop()
                else if (!sendPending) {
                    sendPending = true
                    messageActionError = null
                    if (workbench.ai.send(outgoing)) sent() else {
                        sendPending = false
                        messageActionError = R.string.ai_send_failed
                    }
                }
            }) {
            val permissionPreset = dev.zakocoder.app.ai.AiPermissionPresets.matching(state.policy)
            Box {
                AiComposerPermissionButton(permissionPreset, state.policy.overrides.size,
                    enabled = project != null, onClick = { permissions = true })
                if (permissions) AiPermissionsSheet(workbench, project?.name.orEmpty(), { permissions = false })
            }
            Box(Modifier.weight(1f)) {
                AiComposerModelButton(models.catalog.active, onClick = { modelPicker = true }, modifier = Modifier.fillMaxWidth())
                if (modelPicker) AiModelPicker(workbench.ai, { modelPicker = false },
                    onManage = { modelPicker = false; onModels() })
            }

        }
    }
    }
    // Retained back-preview content must not create independent modal windows.
    if (!pageInteractive) return
    retryTarget?.let { selected ->
        val ownerProject = state.projectId
        val ownerConversation = state.conversationId
        val later = state.turn - selected.turn
        val mayRepeat = state.retryMayRepeatActions(selected.turn)
        val resend: (String?) -> Unit = { text ->
            retryTarget = null
            messageActionError = null
            if (ownerProject != null) uiScope.launch {
                val sent = workbench.ai.retryTurn(ownerProject, ownerConversation, selected.turn, text, selected.id)
                if (sent) { follow = true }
                else if (workbench.ai.state.value.let { it.projectId == ownerProject && it.conversationId == ownerConversation }) messageActionError = R.string.ai_message_retry_unavailable
            }
        }
        if (!editingMessage && selected.originalInput.length <= 16000 && later == 0 && !mayRepeat) {
            LaunchedEffect(selected.id) { resend(null) }
        } else AiMessageRetryDialog(selected, editingMessage, { retryTarget = null }, resend, later, mayRepeat)
    }
    if (taskCenterOpen) WorkspaceTaskPage(workbench) { taskCenterOpen = false }
    if (detailPanel == "agents") WorkbenchSheet(stringResource(R.string.ai_agent_settings), { detailPanel = null }) {
        AiAgentSettings(state, workbench.ai)
    }
    if (planDetails) WorkbenchSheet(stringResource(R.string.ai_current_plan), { planDetails = false }) {
        Text(stringResource(state.phase.label), style = MaterialTheme.typography.bodyMedium)
        if (state.round > 0) Text(stringResource(R.string.ai_task_budget, state.round, state.toolCount), style = MaterialTheme.typography.bodySmall)
        AiTaskPlanPanel(state, 0, visible = true)
    }
    if (detailPanel == "changes") WorkbenchSheet(stringResource(R.string.ai_file_changes_title), { detailPanel = null }) {
        AiChangesPanel(state, workbench.editor.languages, workbench.ai::undo, { checkpoints = true },
            workbench.ai::checkpointList, workbench.ai::checkpointChanges, Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 560.dp))
    }
    if (detailPanel == "requests") AiFullScreen(stringResource(R.string.ai_requests), { detailPanel = null }) {
        detailState.SaveableStateProvider("${state.projectId}:${state.conversationId}:requests") {
            Box(Modifier.padding(horizontal = 20.dp)) { AiTaskPlanPanel(state, 2, visible = !keyboardOpen) }
            AiRequestsPanel(state, Modifier.weight(1f).padding(horizontal = 16.dp), usageState = usageStatistics, onRefreshUsage = workbench.ai::refreshUsageStatistics)
        }
    }
    if (detailPanel == "validation") AiFullScreen(stringResource(R.string.project_validation), { detailPanel = null }) {
        detailState.SaveableStateProvider("${state.projectId}:${state.conversationId}:validation") {
            Box(Modifier.padding(horizontal = 20.dp)) { AiTaskPlanPanel(state, 4, visible = !keyboardOpen) }
            AiValidationPanel(workbench, Modifier.weight(1f).padding(horizontal = 16.dp),
                onCommands = { turn -> commandsTurn = turn; commands = true },
                onReference = { detailPanel = null; follow = true })
        }
    }
    if (commands && project != null) ProjectTasksPage(workbench, project.id, onAi = { commands = false }, validationConversation = state.conversationId.takeIf { commandsTurn > 0 }, validationTurn = commandsTurn) { commands = false }
    if (checkpoints) AiCheckpointSheet(workbench, close = { checkpoints = false }, onFork = workbench.ai::forkConversation)
    if (attaching) AiContextSheet(workbench.ai, state, onImages = {
        attaching = false
        imageTarget = AiImageTarget(state.projectId, state.conversationId)
        imagePicker.launch(arrayOf("image/*"))
    }) { attaching = false }
    if (history) WorkbenchSheet(stringResource(R.string.ai_history), { history = false }, subtitle = project?.name ?: stringResource(R.string.select_project_first)) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.conversations.isEmpty()) item { Text(stringResource(R.string.ai_history_empty), Modifier.padding(16.dp)) }
            items(state.conversations, key = { it.id }) { item ->
                WorkbenchCard(color = if (item.id == state.conversationId) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        WorkbenchTextButton(onClick = { workbench.ai.conversation(item.id); history = false }, modifier = Modifier.weight(1f), enabled = !state.active && !state.restoring && !state.permissionsLoading && !state.permissionsSaving) {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(item.title.ifBlank { stringResource(R.string.ai_empty_conversation) }, maxLines = 2, style = MaterialTheme.typography.bodyMedium)
                                Text(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(item.updated)) + " · " + stringResource(R.string.ai_turn, item.turns), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        WorkbenchIconButton(onClick = { deleting = item.id }, enabled = !state.active && !state.restoring && !state.permissionsLoading && !state.permissionsSaving) { WorkbenchIcon(Glyph.Trash, description = stringResource(R.string.ai_history_delete)) }
                    }
                }
            }
        }
    }
    deleting?.let { id -> WorkbenchAlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.ai_history_delete)) },
        text = { Text(stringResource(R.string.ai_history_delete_detail)) },
        confirmButton = { WorkbenchDialogButton(onClick = { workbench.ai.deleteConversation(id); deleting = null }) { Text(stringResource(R.string.ai_history_delete), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { WorkbenchDialogButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } }) }
    link?.let { destination -> WorkbenchAlertDialog(onDismissRequest = { link = null }, title = { Text(stringResource(R.string.ai_open_link)) },
        text = { Text(stringResource(R.string.ai_open_link_detail, destination)) },
        confirmButton = { WorkbenchDialogButton(onClick = { try { uriHandler.openUri(destination) } catch (_: android.content.ActivityNotFoundException) { } finally { link = null } }) { Text(stringResource(R.string.ai_open_browser)) } },
        dismissButton = { WorkbenchDialogButton(onClick = { link = null }) { Text(stringResource(R.string.cancel)) } }) }
    if (disclosure) WorkbenchAlertDialog(onDismissRequest = { disclosure = false }, title = { Text(stringResource(R.string.ai_data_details)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(if (state.contextTurns.isEmpty()) R.string.ai_history_local else R.string.ai_context_count, state.contextTurns.size))
            if (state.estimatedContextTokens > 0) {
                Text(stringResource(R.string.ai_context_status, tokenWindowLabel(state.estimatedContextTokens), tokenWindowLabel(state.contextWindowTokens.toLong()), state.contextCompactions))
                Text(stringResource(R.string.ai_context_reserve_status, tokenWindowLabel(state.contextOutputReserveTokens.toLong())), style = MaterialTheme.typography.bodySmall)
            }
            Text(stringResource(R.string.ai_disclosure))
        }
    }, confirmButton = { WorkbenchDialogButton(onClick = { disclosure = false }) { Text(stringResource(R.string.close)) } })
    if (state.approval == null) inspecting?.let { review -> AiCodeReview(review, workbench.editor.languages) { inspecting = null } }
    if (choose) WorkbenchSheet(stringResource(R.string.select_project), { choose = false }) {
        val finish = LocalWorkbenchSheetAction.current
        if (workbenchState.workspaces.isEmpty()) {
            Text(stringResource(R.string.ai_no_projects), style = MaterialTheme.typography.bodyMedium)
            WorkbenchPrimaryButton(onClick = { finish { onProjects() } }) { Text(stringResource(R.string.ai_select_project_first)) }
        }
        workbenchState.workspaces.forEach { item -> WorkbenchTextButton(onClick = { if (workbench.openWorkspace(item.id)) finish {} else messageActionError = R.string.drawer_open_failed }) { Text(item.name) } }
    }
    state.approval?.let { approval ->
        fun currentApproval() = workbench.ai.state.value.let {
            it.projectId == state.projectId && it.conversationId == state.conversationId && it.approval == approval
        }
        fun decide(decision: AiDecision) { if (currentApproval()) workbench.ai.approve(decision) }
        val event = state.events.find { it.id == approval.eventId }
        WorkbenchAlertDialog(onDismissRequest = { }, dismissible = false, title = { Text(approval.title) }, text = {
            Column(Modifier.heightIn(max = 430.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (event != null) {
                    Text(stringResource(event.tool?.label ?: R.string.ai_review_request), style = MaterialTheme.typography.labelLarge)
                    Text(event.reason.ifBlank { stringResource(R.string.ai_reason_missing) }, style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.ai_tool_authority, stringResource(event.permissionSource), stringResource(event.permission.label)), style = MaterialTheme.typography.labelSmall)
                }
                if (approval.review != null) WorkbenchTextButton(onClick = { inspecting = approval.review }) { Text(stringResource(R.string.ai_review_content)) }
                androidx.compose.foundation.text.selection.SelectionContainer { Text(diffText(approval.detail), fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                if (event != null) {
                    Text(stringResource(R.string.ai_approval_scope), style = MaterialTheme.typography.labelSmall)
                    WorkbenchDialogButton(onClick = { decide(AiDecision.TaskTarget) }) { Text(stringResource(R.string.ai_approve_target)) }
                    WorkbenchDialogButton(onClick = { decide(AiDecision.TaskTool) }) { Text(stringResource(R.string.ai_approve_tool_task)) }
                    Text(stringResource(R.string.ai_approve_tool_task_scope), style = MaterialTheme.typography.labelSmall)
                    WorkbenchTextButton(onClick = { permissions = true }) { Text(stringResource(R.string.ai_permissions)) }
                }
                WorkbenchDialogButton(onClick = { if (currentApproval()) workbench.ai.stop() }) { Text(stringResource(R.string.ai_stop)) }
            }
        }, confirmButton = { WorkbenchDialogButton(onClick = { decide(AiDecision.Once) }) { Text(stringResource(R.string.ai_approve_once)) } },
            dismissButton = { WorkbenchDialogButton(onClick = { decide(AiDecision.Reject) }) { Text(stringResource(R.string.ai_reject)) } })
    }
    if (state.approval != null) inspecting?.let { review -> AiCodeReview(review, workbench.editor.languages) { inspecting = null } }
}

@Composable
private fun diffText(text: String): androidx.compose.ui.text.AnnotatedString {
    val normal = MaterialTheme.colorScheme.onSurface
    val removed = MaterialTheme.colorScheme.error
    val added = androidx.compose.ui.graphics.Color(if (LocalWorkbenchDark.current) 0xFF6EE7B7 else 0xFF087F5B)
    return androidx.compose.ui.text.buildAnnotatedString {
        text.lineSequence().forEach { line ->
            pushStyle(androidx.compose.ui.text.SpanStyle(color = when { line.startsWith("+") -> added; line.startsWith("-") -> removed; else -> normal }))
            append(line); append("\n"); pop()
        }
    }
}

@Composable
private fun AiReferenceLabel(reference: dev.zakocoder.app.ai.AiReference) {
    val attachment = reference.attachment
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(attachment?.displayName ?: if (reference.kind == "error") reference.displayName ?: stringResource(R.string.ai_log_reference)
            else reference.path.substringAfterLast('/') + if (reference.unsaved) " *" else "",
            modifier = Modifier.widthIn(max = if (attachment == null) 180.dp else 144.dp), maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (attachment != null) Text(android.text.format.Formatter.formatShortFileSize(androidx.compose.ui.platform.LocalContext.current, attachment.bytes),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun AiSharedFileImportProgress(progress: dev.zakocoder.app.ai.AiFileImportProgress) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val copied = android.text.format.Formatter.formatShortFileSize(context, progress.copied.coerceAtLeast(0))
    val total = progress.total?.takeIf { it > 0 }
    val amount = if (total != null) stringResource(R.string.share_import_bytes_total, copied,
        android.text.format.Formatter.formatShortFileSize(context, total)) else copied
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("shared-file-import-progress"),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (progress.name.isBlank()) stringResource(R.string.share_import_files, progress.index, progress.count)
                else stringResource(R.string.share_import_file, progress.index, progress.count, progress.name),
                Modifier.weight(1f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(amount, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp),
            progress = total?.let { size -> { (progress.copied.toDouble() / size).toFloat().coerceIn(0f, 1f) } })
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun AiMessage(entry: dev.zakocoder.app.ai.AiEntry, projectId: String?, onProjectPath: (String) -> Unit, onLink: (String) -> Unit, imageLoader: (suspend (dev.zakocoder.app.ai.AiImageAttachment) -> android.graphics.Bitmap)? = null, reasoningStreaming: Boolean = false, responseStreaming: Boolean = false, animateOnMount: Boolean = false, onReadingInteraction: () -> Unit = {}, onRetry: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null, onRequests: (() -> Unit)? = null, onQuote: (() -> Unit)? = null, revealRequest: String? = null, actions: (@Composable RowScope.() -> Unit)? = null,
    onReadingResume: () -> Unit = {}, showActions: Boolean = true) {
    val copyMessage = rememberMessageCopyAction()
    val visibleResponse = entry.text
    val visibleReasoning = entry.reasoning
    val visibleUserText = if (entry.inputLength != null && entry.inputReferences.any { it.attachment != null }) {
        entry.originalInput + entry.inputReferences.filter { it.attachment == null }.takeIf { it.isNotEmpty() }
            ?.joinToString("\n\n", prefix = "\n\n") { it.render() }.orEmpty()
    } else entry.text
    val userPreview = remember(visibleUserText) { AiTextPages.preview(visibleUserText) }
    var userFullText by rememberSaveable(entry.id) { mutableStateOf(false) }
    if (userFullText) AiFullText(visibleUserText) { userFullText = false }
    var wasLive by remember(entry.id) { mutableStateOf(responseStreaming) }
    var settled by remember(entry.id) { mutableStateOf(!responseStreaming) }
    LaunchedEffect(entry.text, responseStreaming) {
        if (responseStreaming) { wasLive = true; settled = false }
        else {
            if (wasLive) kotlinx.coroutines.delay((TEXT_REVEAL_MS + 80).toLong())
            settled = true
        }
    }
    CompositionLocalProvider(LocalTextArrival provides (responseStreaming || reasoningStreaming || !settled)) {
    when (entry.role) {
        AiRole.User -> Column(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (imageLoader != null) AiImageAttachments(entry.images, imageLoader)
            else entry.images.forEach { Text(it.displayName, style = MaterialTheme.typography.labelSmall) }
            val sharedFiles = entry.inputReferences.filter { it.attachment != null }
            if (sharedFiles.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                sharedFiles.forEach { reference -> Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WorkbenchIcon(Glyph.File, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        AiReferenceLabel(reference)
                    }
                } }
            }
            if (userPreview.length < visibleUserText.length) {
                Text(stringResource(R.string.ai_markdown_partial, userPreview.length, visibleUserText.length), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                WorkbenchTextButton(onClick = { onReadingInteraction(); userFullText = true }) { Text(stringResource(R.string.ai_full_text_open)) }
            }
            // Sent image metadata remains attached to this user turn after restart.
            var actions by remember(entry.id) { mutableStateOf(false) }
            BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
                if (visibleUserText.isEmpty()) WorkbenchIconButton(onClick = { actions = true }) {
                    WorkbenchIcon(Glyph.More, description = stringResource(R.string.ai_message_actions))
                } else Surface(onClick = { actions = true }, shape = RoundedCornerShape(12.dp, 12.dp, 4.dp, 12.dp),
                    color = if (LocalWorkbenchDark.current) androidx.compose.ui.graphics.Color(0xFF1C2636) else androidx.compose.ui.graphics.Color(0xFFE9ECF2), modifier = Modifier.widthIn(max = minOf(maxWidth * .84f, 420.dp))) {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        if (visibleUserText.isNotEmpty()) Text(userPreview, Modifier.padding(horizontal = 12.dp, vertical = 12.dp), fontSize = 12.sp, lineHeight = 18.sp)
                    }
                }
                MessageCopyPopup(expanded = actions, onDismiss = { actions = false },
                    onCopy = { copyMessage(entry.text) }, onQuote = onQuote, onEdit = onEdit,
                    onRetry = onRetry, onRequests = onRequests)
            }
        }
        AiRole.Assistant -> if (entry.text.isNotEmpty() || entry.reasoning.isNotEmpty() || entry.reasoningTruncated) Column(Modifier.padding(top = if (entry.text.isNotEmpty()) 8.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            AiReasoningContent(entry, streaming = reasoningStreaming, displayedReasoning = visibleReasoning, onReadingInteraction = onReadingInteraction, revealRequest = revealRequest,
                onReadingResume = onReadingResume,
                trailingActions = if (showActions && !reasoningStreaming && entry.text.isEmpty() && (onRetry != null || onRequests != null || onQuote != null)) {
                    { AiMessageMore(entry, onRetry, onRequests, onQuote) }
                } else null)
            if (entry.text.isNotEmpty()) AiMarkdown(visibleResponse, projectId = projectId, onOpenProjectPath = onProjectPath, streaming = responseStreaming, onReadingInteraction = onReadingInteraction, onLink = onLink, revealRequest = revealRequest)
            if (showActions && entry.text.isNotEmpty() && !responseStreaming && settled) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { Row { actions?.invoke(this) } }
                WorkbenchIconButton(onClick = { copyMessage(entry.text) }) { WorkbenchIcon(Glyph.Copy, Modifier.size(15.dp), description = stringResource(R.string.ai_copy_response), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (onRetry != null || onRequests != null || onQuote != null) AiMessageMore(entry, onRetry, onRequests, onQuote)
            }
        }
        AiRole.Notice -> Text(entry.text, Modifier.padding(vertical = 4.dp), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun AiMessageMore(entry: dev.zakocoder.app.ai.AiEntry, onRetry: (() -> Unit)?, onRequests: (() -> Unit)?, onQuote: (() -> Unit)? = null) {
    val copyMessage = rememberMessageCopyAction()
    Box {
        var actions by remember(entry.id) { mutableStateOf(false) }
        WorkbenchIconButton(onClick = { actions = true }) { WorkbenchIcon(Glyph.More, Modifier.size(16.dp), description = stringResource(R.string.ai_message_actions)) }
        MessageCopyPopup(expanded = actions, onDismiss = { actions = false },
            onCopy = { copyMessage(entry.text.ifEmpty { entry.reasoning }) },
            onQuote = onQuote, onRetry = onRetry, onRequests = onRequests)
    }
}
