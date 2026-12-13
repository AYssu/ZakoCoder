package dev.zakocoder.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.projects.*
import kotlinx.coroutines.launch

@Composable
fun ZakoCoderApp(workbench: Workbench) {
    var referencedPath by rememberSaveable { mutableStateOf<String?>(null) }
    val state by workbench.state.collectAsStateWithLifecycle()
    val updateInfo by workbench.updates.state.collectAsStateWithLifecycle()
    val assistantEntry by remember(workbench) {
        workbench.ai.state.map { ai ->
            AssistantEntry(ai.projectId, ai.permissionsLoading || ai.restoring,
                if (ai.active) emptyList() else ai.timeline.asReversed().asSequence()
                    .filter { it.role == dev.zakocoder.app.ai.AiRole.Assistant && it.toolId == null && it.text.isNotBlank() }
                    .take(2).map { it.text.take(AiTextPages.MARKDOWN_LIMIT) }.toList())
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(AssistantEntry(null, false, emptyList()))
    val modelEntry by workbench.ai.models.state.collectAsStateWithLifecycle()
    val accessibility = androidx.compose.ui.platform.LocalAccessibilityManager.current
    LaunchedEffect(state.message, state.messageIsError) {
        if (state.message.isNotEmpty() && !state.messageIsError) {
            kotlinx.coroutines.delay(accessibility?.calculateRecommendedTimeoutMillis(2000L, containsText = true, containsControls = true) ?: 2000L)
            workbench.dismissMessage()
        }
    }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    var page by rememberSaveable { mutableStateOf(AppDestination.Ai) }
    var historyRequest by rememberSaveable { mutableIntStateOf(0) }
    var setupOpen by rememberSaveable { mutableStateOf(false) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val navigationScope = rememberCoroutineScope()
    val openNavigation: () -> Unit = {
        focus.clearFocus()
        keyboard?.hide()
        navigationScope.launch { drawerState.open() }
    }
    var updatesOpen by rememberSaveable { mutableStateOf(false) }
    var proxyOpen by rememberSaveable { mutableStateOf(false) }
    var modelsOpen by rememberSaveable { mutableStateOf(false) }
    var modelsAdd by rememberSaveable { mutableStateOf(false) }
    var extensionsOpen by rememberSaveable { mutableStateOf(false) }
    var extensionsTab by rememberSaveable { mutableIntStateOf(0) }
    var shortcutPage by rememberSaveable { mutableStateOf<String?>(null) }
    var browserOpen by rememberSaveable { mutableStateOf(false) }
    var drawerUtility by rememberSaveable { mutableStateOf<AppDestination?>(null) }
    var utilityTerminalId by rememberSaveable { mutableStateOf<String?>(null) }
    val closeShortcut: () -> Unit = {
        shortcutPage = null
    }
    var searchConversations by rememberSaveable { mutableStateOf(false) }
    var terminalReturnUtility by rememberSaveable { mutableStateOf<AppDestination?>(null) }
    var terminalProjectId by rememberSaveable { mutableStateOf<String?>(null) }
    fun openTerminal(projectId: String? = state.selectedId, sessionId: String? = null) {
        focus.clearFocus(); keyboard?.hide()
        terminalProjectId = projectId
        utilityTerminalId = sessionId ?: state.sessions.lastOrNull { it.projectId == projectId }?.id
        if (drawerUtility != AppDestination.Terminal) terminalReturnUtility = drawerUtility
        drawerUtility = AppDestination.Terminal
        if (utilityTerminalId == null && state.installed && !state.busy &&
            state.projects.any { it.id == projectId } && state.sessions.size < 4) workbench.startTerminal(projectId)
    }
    var openedProjectId by rememberSaveable { mutableStateOf<String?>(null) }
    var workspaceId by rememberSaveable { mutableStateOf<String?>(null) }
    var workspaceFromAssistant by rememberSaveable { mutableStateOf(false) }
    fun closeAssistantWorkspace() {
        page = AppDestination.Ai
        workspaceFromAssistant = false
        openedProjectId = null; workspaceId = null; referencedPath = null
    }
    val workspaceMotion = rememberConversationWorkspaceMotion(::closeAssistantWorkspace)
    fun openAssistantWorkspace(projectId: String? = workbench.ai.state.value.projectId, path: String? = null, fromGesture: Boolean = false) {
        focus.clearFocus(); keyboard?.hide()
        workspaceFromAssistant = projectId != null
        workspaceId = projectId; openedProjectId = if (path != null) projectId else null
        referencedPath = path; page = AppDestination.Project
        if (projectId != null && !fromGesture) workspaceMotion.open()
    }
    var drawerOpening by remember { mutableStateOf(false) }
    var drawerOpenError by remember { mutableStateOf(false) }
    var drawerNavigationJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var drawerNavigationGeneration by remember { mutableIntStateOf(0) }
    val cancelDrawerNavigation: () -> Unit = {
        drawerNavigationGeneration++
        drawerNavigationJob?.cancel()
        drawerNavigationJob = null
        drawerOpening = false
    }
    LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == DrawerValue.Closed && drawerOpening) cancelDrawerNavigation()
    }
    val openDrawerConversation: (String, String?) -> Unit = { project, conversation ->
        if (!drawerOpening) {
        val generation = ++drawerNavigationGeneration
        drawerNavigationJob = navigationScope.launch {
            drawerOpening = true; drawerOpenError = false
            try {
                val opened = withTimeoutOrNull(20_000) {
                    if (!workbench.openWorkspace(project)) return@withTimeoutOrNull false
                    combine(workbench.state, workbench.ai.state) { app, ai -> !app.busy && !ai.permissionsLoading && !ai.restoring }.first { it }
                    val ready = workbench.ai.state.value
                    if (workbench.state.value.selectedId != project || ready.projectId != project) return@withTimeoutOrNull false
                    if (ready.historyError) {
                        workspaceFromAssistant = false; workspaceId = project; openedProjectId = null; page = AppDestination.Project
                        modelsOpen = false; extensionsOpen = false; shortcutPage = null
                        drawerOpening = false
                        drawerState.close()
                        return@withTimeoutOrNull true
                    }
                    if (conversation == null && (ready.active || ready.permissionsSaving)) return@withTimeoutOrNull false
                    val previous = ready.conversationId
                    workbench.ai.conversation(conversation)
                    val result = workbench.ai.state.first { !it.permissionsLoading && !it.restoring }
                    if (result.projectId != project || result.historyError ||
                        (conversation != null && result.conversationId != conversation) ||
                        (conversation == null && result.conversationId == previous)) return@withTimeoutOrNull false
                    modelsOpen = false; extensionsOpen = false; shortcutPage = null; openedProjectId = null; workspaceId = project
                    drawerUtility = null; page = AppDestination.Ai
                    // The requested navigation is complete. Do not mistake our own close for a dismissal.
                    drawerOpening = false
                    drawerState.close()
                    true
                } ?: false
                drawerOpenError = !opened
            } finally { if (generation == drawerNavigationGeneration) drawerOpening = false }
        }
        }
    }
    LaunchedEffect(state.loading, state.selectedId) {
        if (!state.loading && state.selectedId == null && !state.busy) {
            workbench.generalConversationProject()?.let { workbench.openWorkspace(it) }
        }
    }
    val browserNavigation by workbench.browserNavigation.collectAsStateWithLifecycle()
    LaunchedEffect(browserNavigation) {
        browserNavigation?.let { request ->
            focus.clearFocus(); keyboard?.hide()
            // The browser is a child window, not a replacement for the capability/settings
            // page that opened it. Keep that origin, including its drawer and viewport.
            browserOpen = true
            if (drawerUtility == null && shortcutPage == null && !modelsOpen && !extensionsOpen) drawerState.close()
            workbench.consumeBrowserNavigation(request)
        }
    }
    // A setting-owned dialog must not survive navigation and appear over an unrelated
    // destination. AnimatedContent can keep old callbacks alive through its exit frames.
    LaunchedEffect(page, drawerUtility) {
        if ((drawerUtility ?: page) != AppDestination.Settings) proxyOpen = false
    }
    val overlayOpen = shortcutPage != null || modelsOpen || extensionsOpen || browserOpen
    val baseCovered = overlayOpen || drawerUtility != null
    val backgroundNavigation by workbench.backgroundNavigation.collectAsStateWithLifecycle()
    val navigationContext = androidx.compose.ui.platform.LocalContext.current
    val shareNavigation by workbench.incomingShares.navigation.collectAsStateWithLifecycle()
    LaunchedEffect(shareNavigation) {
        val request = shareNavigation ?: return@LaunchedEffect
        cancelDrawerNavigation()
        focus.clearFocus(); keyboard?.hide()
        modelsOpen = false; modelsAdd = false; extensionsOpen = false; shortcutPage = null
        browserOpen = false; proxyOpen = false; updatesOpen = false; setupOpen = false
        searchConversations = false; drawerUtility = null; openedProjectId = null; utilityTerminalId = null
        workspaceFromAssistant = false; workspaceId = null; page = AppDestination.Ai
        drawerState.close()
        workbench.incomingShares.consumeNavigation(request)
    }
    LaunchedEffect(backgroundNavigation?.requestId) {
        val request = backgroundNavigation ?: return@LaunchedEffect
        try {
            val opened = withTimeoutOrNull(20_000) {
                workbench.state.first { !it.loading }
                if (workbench.state.value.projects.none { it.id == request.projectId }) return@withTimeoutOrNull false
                val current = workbench.ai.state.value
                val alreadySelected = current.projectId == request.projectId && current.conversationId == request.conversationId
                val exists = alreadySelected || try {
                    workbench.ai.listConversations(request.projectId).any { it.id == request.conversationId }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                // A stale notification must not change the selected workspace before failing.
                if (!exists) return@withTimeoutOrNull false
                if (!workbench.openWorkspace(request.projectId)) return@withTimeoutOrNull false
                combine(workbench.state, workbench.ai.state) { app, ai ->
                    !app.busy && !ai.permissionsLoading && !ai.restoring
                }.first { it }
                val ready = workbench.ai.state.value
                if (ready.projectId != request.projectId || ready.historyError ||
                    (ready.active && ready.conversationId != request.conversationId)) return@withTimeoutOrNull false
                if (ready.conversationId != request.conversationId &&
                    ready.conversations.none { it.id == request.conversationId }) return@withTimeoutOrNull false
                workbench.ai.conversation(request.conversationId)
                val result = workbench.ai.state.first { !it.permissionsLoading && !it.restoring }
                if (result.projectId != request.projectId || result.conversationId != request.conversationId ||
                    result.historyError) return@withTimeoutOrNull false
                cancelDrawerNavigation()
                focus.clearFocus(); keyboard?.hide()
                modelsOpen = false; modelsAdd = false; extensionsOpen = false; shortcutPage = null
                browserOpen = false; proxyOpen = false; updatesOpen = false; setupOpen = false
                drawerUtility = null; openedProjectId = null; utilityTerminalId = null
                workspaceId = request.projectId; page = AppDestination.Ai
                drawerState.close()
                true
            } ?: false
            if (!opened) android.widget.Toast.makeText(navigationContext,
                R.string.background_task_unavailable, android.widget.Toast.LENGTH_LONG).show()
        } finally {
            workbench.consumeBackgroundNavigation(request.requestId)
        }
    }
    val inFiles = page == AppDestination.Project && state.projects.any { it.id == (openedProjectId ?: workspaceId) }
    val inTerminal = drawerUtility == AppDestination.Terminal
    LaunchedEffect(page) {
        // A restored legacy terminal destination now opens over the assistant, without a library.
        if (page == AppDestination.Terminal) { page = AppDestination.Ai; openTerminal() }
    }
    LaunchedEffect(state.sessions.map { it.id }, terminalProjectId) {
        if (state.sessions.none { it.id == utilityTerminalId })
            utilityTerminalId = state.sessions.lastOrNull { it.projectId == terminalProjectId }?.id
    }
    LaunchedEffect(page, state.busy) {
        if (!state.busy && (page == AppDestination.Environment || page == AppDestination.Settings)) workbench.refreshStorage()
    }
    val aiPageState = rememberSaveableStateHolder()
    val wantsSetup = state.onboarding.required || setupOpen
    LaunchedEffect(state.loading, state.selectedId) {
        if (!state.loading && workbench.ai.state.value.projectId == null) {
            workbench.ai.select(state.selectedId)
        }
    }
    val enteringAssistant = !state.loading && !wantsSetup && page == AppDestination.Ai && !modelsOpen && !extensionsOpen
    val markdownPrepared by produceState(false, assistantEntry) {
        value = false
        if (!assistantEntry.loading) {
            try {
                withContext(Dispatchers.Default) { assistantEntry.markdown.forEach { AiMarkdownCache.parse(it) } }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                // Optional warm-up must never prevent entry. Do not log conversation content.
                android.util.Log.w("ZakoCoder", "Markdown warm-up unavailable; using normal message rendering")
            }
            value = true
        }
    }
    val assistantReady = !modelEntry.loading && !assistantEntry.loading &&
        (state.selectedId == null || assistantEntry.projectId != null) && markdownPrepared
    val entryDestination = if (state.loading) "startup" else if (state.onboarding.required) "setup" else "workbench"
    val entryReady = !state.loading && (wantsSetup || !enteringAssistant || assistantReady)
    val entryAnimationFinished = remember { mutableStateOf(false) }
    val dark = isSystemInDarkTheme()
    val activity = androidx.activity.compose.LocalActivity.current
    WorkbenchHomeBack(enabled = page == AppDestination.Ai && !baseCovered &&
        !updatesOpen && !proxyOpen && !wantsSetup && !state.loading && entryAnimationFinished.value &&
        !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open && !drawerState.isAnimationRunning &&
        WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) == 0) {
        activity?.moveTaskToBack(true)
    }
    SideEffect {
        activity?.let {
            androidx.core.view.WindowCompat.getInsetsController(it.window, it.window.decorView).apply {
                isAppearanceLightStatusBars = !inTerminal && !dark
                isAppearanceLightNavigationBars = !inTerminal && !dark
            }
        }
    }
    CompositionLocalProvider(LocalWorkbenchDark provides dark, LocalMinimumInteractiveComponentSize provides 48.dp) {
    WorkbenchMiuixTheme(dark) {
    val mainBack = rememberWorkbenchBackMotion(resetKey = page, enabled = drawerUtility == null && shortcutPage == null && !browserOpen && !inFiles && page != AppDestination.Ai && !inTerminal &&
        !modelsOpen && !extensionsOpen && !updatesOpen && !proxyOpen && !drawerState.isOpen &&
        drawerState.targetValue != DrawerValue.Open && !drawerState.isAnimationRunning && !setupOpen && !state.onboarding.required) {
        page = AppDestination.Ai
    }
    val settingsContent: @Composable () -> Unit = {
        Box(Modifier.padding(horizontal = 20.dp)) { SettingsPage(workbench, state, onMemory = { shortcutPage = "memory" }, onBrowser = workbench::openBrowser, onSetup = { workbench.saveOnboardingStep(0); setupOpen = true }, onModels = { modelsOpen = true }, onExtensions = { extensionsOpen = true }, onUpdates = { updatesOpen = true }, onProxy = { if ((drawerUtility ?: page) == AppDestination.Settings && !overlayOpen && !updatesOpen &&
                        (drawerUtility != null || (!drawerState.isOpen && drawerState.targetValue != DrawerValue.Open &&
                        !drawerState.isAnimationRunning)) && !mainBack.exiting.value) {
                        focus.clearFocus(); keyboard?.hide(); proxyOpen = true
                    } }) }
    }
        Box(Modifier.fillMaxSize()) {
        // Reopening setup is an overlay: keep the user's actual settings page and scroll
        // position alive underneath, so a cancelled back gesture has a real destination.
        val coveredWorkbench = if (setupOpen && !state.onboarding.required) Modifier.clearAndSetSemantics { }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            } else Modifier
        // One startup cover/indicator survives startup -> setup/workbench. Construct the
        // first destination behind it only after local data is ready; later route changes
        // use AnimatedContent without restarting the startup indicator.
        WorkbenchEntrance("application", entryReady,
            onRevealed = { entryAnimationFinished.value = true }) {
        AnimatedContent(entryDestination, modifier = Modifier.fillMaxSize().then(coveredWorkbench), transitionSpec = {
            fadeIn(tween(340)) togetherWith fadeOut(tween(280, delayMillis = 80))
        }, label = "application-entry") { shownEntry ->
        if (shownEntry == "setup") {
            OnboardingPage(workbench, state, startFromBeginning = setupOpen, onExit = { setupOpen = false }, onComplete = {
                workbench.completeOnboarding {
                    setupOpen = false
                    page = AppDestination.Ai
                }
            })
            return@AnimatedContent
        }
        UpdateBindings(workbench.updates) { updatesOpen = true }
        if (updatesOpen) UpdatePage(workbench.updates) { updatesOpen = false }
        if (proxyOpen && (drawerUtility ?: page) == AppDestination.Settings) ProxySettingsPage(workbench, state) { proxyOpen = false }
        AppNavigation(drawerState = drawerState, selected = drawerUtility ?: page, version = updateInfo.currentVersion,
            onSearch = { searchConversations = true },
            gesturesEnabled = !inTerminal && !inFiles && !baseCovered && !updatesOpen && !proxyOpen,
            onClose = { cancelDrawerNavigation(); navigationScope.launch { drawerState.close() } },
            onSkills = {
                cancelDrawerNavigation(); focus.clearFocus(); keyboard?.hide()
                modelsOpen = false; extensionsOpen = false; shortcutPage = "skill"
            },
            onMcp = {
                cancelDrawerNavigation(); focus.clearFocus(); keyboard?.hide()
                modelsOpen = false; extensionsOpen = false; shortcutPage = "mcp"
            },
            shortcut = shortcutPage,
            onCapabilities = {
                cancelDrawerNavigation(); focus.clearFocus(); keyboard?.hide()
                modelsOpen = false; extensionsOpen = false; shortcutPage = "capabilities"
            },
            conversations = {
                ConversationDrawer(workbench, state, visible = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open,
                    searching = searchConversations, onSearchDismiss = { searchConversations = false },
                    busy = drawerOpening, error = drawerOpenError, onOpen = openDrawerConversation,
                    onManage = {
                        if (!drawerOpening) {
                            modelsOpen = false; extensionsOpen = false; shortcutPage = null; openedProjectId = null; workspaceId = null
                            referencedPath = null; workspaceFromAssistant = false; drawerUtility = null; page = AppDestination.Project
                            navigationScope.launch { drawerState.close() }
                        }
                    })
            },
            onHistory = {
                focus.clearFocus(); keyboard?.hide()
                modelsOpen = false; extensionsOpen = false
                historyRequest++
                page = AppDestination.Ai
                navigationScope.launch { drawerState.close() }
            },
            onSelect = { destination ->
                cancelDrawerNavigation()
                shortcutPage = null; modelsOpen = false; extensionsOpen = false
                focus.clearFocus()
                keyboard?.hide()
                if (destination in listOf(AppDestination.Settings, AppDestination.Environment, AppDestination.Terminal)) {
                    if (drawerUtility != destination) utilityTerminalId = null
                    if (destination == AppDestination.Terminal) openTerminal() else drawerUtility = destination
                } else {
                    drawerUtility = null
                    if (destination == AppDestination.Project) { workspaceFromAssistant = false; openedProjectId = null; workspaceId = null; referencedPath = null }
                    page = destination
                }
                if (drawerUtility == null) navigationScope.launch { drawerState.close() }
            }, foregroundVisible = baseCovered, foreground = {
                if (baseCovered || state.message.isNotEmpty()) Scaffold(
                    containerColor = androidx.compose.ui.graphics.Color.Transparent,
                    contentWindowInsets = WindowInsets.systemBars) { foregroundPadding ->
                    Box(Modifier.fillMaxSize()) {
                        val blockBackground = Modifier.clearAndSetSemantics {}.pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                            }
                        }
            drawerUtility?.let { destination ->
                val terminalDetail = destination == AppDestination.Terminal
                val utilityBack = rememberWorkbenchBackMotion(resetKey = destination,
                    enabled = !overlayOpen && !updatesOpen && !proxyOpen && !setupOpen && !terminalDetail) {
                    drawerUtility = null; utilityTerminalId = null
                }
                CompositionLocalProvider(LocalWorkbenchPageInteractive provides (!overlayOpen && !updatesOpen && !proxyOpen && !setupOpen)) {
                    Box(Modifier.fillMaxSize()) {
                    if (!terminalDetail || terminalReturnUtility != null) WorkbenchRetainedPage(covered = terminalDetail || overlayOpen) {
                    Surface(Modifier.fillMaxSize().then(utilityBack.modifier).then(if (overlayOpen) blockBackground else Modifier), color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.fillMaxSize().padding(foregroundPadding)
                            .consumeWindowInsets(foregroundPadding).imePadding()) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                                WorkbenchIconButton(onClick = utilityBack.close) { WorkbenchIcon(Glyph.Back, description = stringResource(R.string.close)) }
                                Text(stringResource((if (terminalDetail) terminalReturnUtility ?: destination else destination).label), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            }
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                when (if (terminalDetail) terminalReturnUtility else destination) {
                                    AppDestination.Settings -> settingsContent()
                                    AppDestination.Environment -> Box(Modifier.padding(horizontal = 20.dp)) {
                                        EnvironmentPage(workbench, state,
                                            onTerminal = { openTerminal() },
                                            onProjects = { workspaceFromAssistant = false; drawerUtility = null; openedProjectId = null; workspaceId = null; page = AppDestination.Project },
                                            onAi = { drawerUtility = null; page = AppDestination.Ai })
                                    }
                                    AppDestination.Terminal -> Unit
                                    else -> Unit
                                }
                            }
                        }
                    }
                    }
                    if (terminalDetail) TerminalPage(workbench, state, utilityTerminalId,
                        { utilityTerminalId = it }, { drawerUtility = terminalReturnUtility; terminalReturnUtility = null; utilityTerminalId = null },
                        contentPadding = foregroundPadding, requestedProjectId = terminalProjectId,
                        onEnvironment = { drawerUtility = AppDestination.Environment })
                    }
                }
            }
            // Child pages draw over the entire base column, including its app header. Their own
            // back modifier moves their opaque surface, exposing this still-live destination.
            if (overlayOpen) {
                // Every destination owns its opaque surface and safe-area padding. A fixed
                // background here would cover the retained parent as the child slides away.
                Box(Modifier.fillMaxSize()) {
                WorkbenchRetainedPage(covered = browserOpen) {
                when {
                    shortcutPage == "memory" -> AgentMemoryPage(workbench.ai.memory, contentPadding = foregroundPadding,
                        workspaceId = state.project?.takeUnless { it.general }?.id,
                        workspaceName = state.project?.takeUnless { it.general }?.name.orEmpty(),
                        onOrganize = workbench.ai::organizeMemory) { closeShortcut() }
                    shortcutPage == "capabilities" -> CapabilityPackageBindings(workbench, state.selectedId,
                        state.project?.name.orEmpty(), fullPage = true, contentPadding = foregroundPadding) { closeShortcut() }
                    shortcutPage != null -> AiExtensionsPage(workbench, state,
                        initialTab = if (shortcutPage == "mcp") 1 else 0, standalone = true, contentPadding = foregroundPadding) { closeShortcut() }
                    extensionsOpen -> AiExtensionsPage(workbench, state, initialTab = extensionsTab, contentPadding = foregroundPadding) { extensionsOpen = false }
                    modelsOpen -> AiModelsPage(workbench.ai, startAdding = modelsAdd,
                        onStartAddingConsumed = { modelsAdd = false }, contentPadding = foregroundPadding) { modelsOpen = false; modelsAdd = false }
                }
                }
                // AiPage stays noninteractive underneath. This foreground destination owns
                // its approval host, so tool confirmation never requires destroying WebView.
                if (browserOpen) AgentBrowserWorkspacePage(workbench) { browserOpen = false }
                }
            }
            if (state.message.isNotEmpty()) Surface(Modifier.align(Alignment.TopCenter).padding(foregroundPadding).padding(start = 20.dp, end = 20.dp, top = 12.dp),
                color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(12.dp), border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Row(Modifier.padding(start = 14.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(state.message, Modifier.weight(1f).heightIn(max = 96.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall, color = if (state.messageIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                        WorkbenchIconButton(onClick = workbench::dismissMessage) { WorkbenchIcon(Glyph.Close, description = stringResource(R.string.dismiss)) }
                    }
                }
                    }
                }
            }) {
        Scaffold(containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.systemBars) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
                .onSizeChanged { workspaceMotion.updateViewportWidth(it.width.toFloat()) }) {
            // The assistant is a single retained composition, shared by foreground and back preview.
            // It never runs a second model task or duplicates the saveable-state provider.
            val blockBackground = Modifier.clearAndSetSemantics {}.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }
            // Assistant is the launch root. System Back belongs to Android here;
            // only explicitly opened pages may retain an in-app return destination.
            Box(Modifier.fillMaxSize()
                .then(if (page == AppDestination.Ai) mainBack.modifier else Modifier)
                .graphicsLayer {
                    if (workspaceFromAssistant && workspaceMotion.transitioning) {
                        val amount = workspaceMotion.progress
                        translationX = -size.width * .88f * amount
                        scaleX = 1f - .045f * amount; scaleY = scaleX
                        transformOrigin = TransformOrigin(1f, .5f)
                        shape = RoundedCornerShape(20.dp * amount); clip = true
                    }
                }
                .then(if ((page != AppDestination.Ai && !workspaceMotion.dragging) || baseCovered) blockBackground else Modifier)) {
CompositionLocalProvider(LocalWorkbenchPageInteractive provides ((page == AppDestination.Ai || workspaceMotion.dragging) && !baseCovered && !updatesOpen && !proxyOpen)) {
WorkbenchEntrance("assistant", assistantReady, animate = entryAnimationFinished.value) { aiPageState.SaveableStateProvider("ai") { AiPage(workbench, state, onMemory = { shortcutPage = "memory" }, onBrowser = workbench::openBrowser, historyRequest = historyRequest, onHistoryRequestConsumed = { historyRequest = 0 }, onConversations = {
                        openAssistantWorkspace()
                    }, onOpenNavigation = openNavigation, onModels = { modelsOpen = true }, onProjects = { openAssistantWorkspace(null) }, onTerminal = { id ->
                        if (state.sessions.any { it.id == id && it.projectId == workbench.ai.state.value.projectId }) {
                            openTerminal(workbench.ai.state.value.projectId, id)
                        }
                    }, onOpenTerminals = { openTerminal(workbench.ai.state.value.projectId) },
                        onSwipeWorkspace = if (state.selectedId != null && !state.busy && !assistantEntry.loading) ({ openAssistantWorkspace(fromGesture = true) }) else null, workspaceMotion = workspaceMotion, onExtensions = { focus.clearFocus(); keyboard?.hide(); extensionsOpen = true },
                        onAddModel = { focus.clearFocus(); keyboard?.hide(); modelsAdd = true; modelsOpen = true },
                        onSkills = { focus.clearFocus(); keyboard?.hide(); shortcutPage = "skill" },
                        onMcp = { focus.clearFocus(); keyboard?.hide(); shortcutPage = "mcp" },
                        onProjectPath = { projectId, path ->
                            workbench.select(projectId); openAssistantWorkspace(projectId, path)
                        }) } }
                }
            }
            if (workspaceFromAssistant) androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                if (workspaceMotion.transitioning) drawRect(androidx.compose.ui.graphics.Color.Black.copy(
                    alpha = .22f * workspaceMotion.progress))
            }
            if (page != AppDestination.Ai) {
            CompositionLocalProvider(LocalWorkbenchPageInteractive provides (!baseCovered && !updatesOpen && !proxyOpen && !workspaceMotion.transitioning)) {
            // Keep the actual destination composed behind child pages, including its scroll and drafts.
            // Its pixels are the predictive-back destination; input and accessibility stay on the overlay.
            Column(Modifier.fillMaxSize()
                .then(if (workspaceFromAssistant) Modifier.graphicsLayer {
                    if (workspaceMotion.transitioning) translationX = size.width * (1f - workspaceMotion.progress)
                }.testTag("assistant-workspace-panel") else Modifier)
                .then(if (page != AppDestination.Project || !inFiles) mainBack.modifier else Modifier)
                .then(if (baseCovered || (workspaceFromAssistant && workspaceMotion.transitioning)) Modifier.clearAndSetSemantics {}.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                } else Modifier)) {
                val destinationHeader: @Composable () -> Unit = {
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 8.dp, end = 20.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    WorkbenchIconButton(onClick = openNavigation, modifier = Modifier.size(48.dp)) {
                        WorkbenchIcon(Glyph.Menu, description = stringResource(R.string.app_navigation_open))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, fontSize = 16.5.sp)
                }
                }
                if (page != AppDestination.Project) destinationHeader()
                if (state.loading) { WorkbenchLoading(); return@Column }
                if (state.busy && state.showProgress) Surface(color = MaterialTheme.colorScheme.primaryContainer) {
                    Column {
                        WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
                        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(state.operation, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            WorkbenchTextButton(onClick = workbench::cancel) { Text(stringResource(R.string.cancel)) }
                        }
                    }
                }
                val contentDestination = page.name
                AnimatedContent(contentDestination, modifier = Modifier.weight(1f), transitionSpec = {
                    if (workspaceFromAssistant) androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None
                    else (fadeIn(tween(240, delayMillis = 40)) + slideInHorizontally(tween(300, easing = FastOutSlowInEasing)) { it / 18 }) togetherWith
                        (fadeOut(tween(140)) + slideOutHorizontally(tween(240, easing = FastOutSlowInEasing)) { -it / 24 })
                }, label = "workbench-page") { shownDestination ->
                when (AppDestination.valueOf(shownDestination)) {
                    AppDestination.Project -> ProjectLibraryPage(workbench, state, openedProjectId, { openedProjectId = it; if (it != null) workspaceId = it; referencedPath = null },
                        onEnvironment = { page = AppDestination.Environment }, onAi = { id ->
                            if (workbench.openWorkspace(id)) {
                                workspaceFromAssistant = false
                                workspaceId = null; openedProjectId = null; referencedPath = null
                                page = AppDestination.Ai
                            }
                        },
                        workspaceId = workspaceId, onWorkspace = { workspaceId = it },
                        libraryHeader = destinationHeader, directReturnToConversation = workspaceFromAssistant,
                        onCloseWorkspace = ::closeAssistantWorkspace,
                        backEnabled = !workspaceMotion.transitioning && !overlayOpen && !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open && !drawerState.isAnimationRunning,
                        referencedPath = referencedPath, onTerminal = { projectId -> workbench.select(projectId); openTerminal(projectId) })
                    AppDestination.Environment -> Box(Modifier.padding(horizontal = 20.dp)) { EnvironmentPage(workbench, state, onTerminal = { openTerminal() }, onProjects = { workspaceFromAssistant = false; openedProjectId = null; workspaceId = null; page = AppDestination.Project }, onAi = { page = AppDestination.Ai }) }
                    AppDestination.Terminal -> Unit
                    AppDestination.Ai -> Unit
                    AppDestination.Settings -> settingsContent()
                }
            }
            }
            }
            }

            }
        }
        }
    }
    }
        if (setupOpen && !state.onboarding.required) {
            WorkbenchEntrance("setup-overlay", ready = true, retainBackground = false) {
                OnboardingPage(workbench, state, startFromBeginning = true,
                    onExit = { setupOpen = false }, onComplete = {
                        workbench.completeOnboarding { setupOpen = false; page = AppDestination.Ai }
                    })
            }
        }
        }
    }
    }
    // Register after page handlers so Back always closes an open navigation drawer first.
    androidx.activity.compose.BackHandler(enabled = !baseCovered && !updatesOpen && !proxyOpen && !setupOpen &&
        (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open || drawerState.isAnimationRunning)) {
        cancelDrawerNavigation()
        navigationScope.launch { drawerState.close() }
    }
}

private data class AssistantEntry(val projectId: String?, val loading: Boolean, val markdown: List<String>)

@Composable
internal fun KindLabels(kinds: Set<ProjectKind>) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        kinds.forEach { SuggestionChip(onClick = {}, label = { Text(stringResource(it.label)) }) }
    }
}

