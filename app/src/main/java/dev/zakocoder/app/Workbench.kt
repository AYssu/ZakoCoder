package dev.zakocoder.app

import android.content.Context
import androidx.core.content.edit
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import dev.zakocoder.app.projects.*
import dev.zakocoder.app.runtime.*
import dev.zakocoder.app.settings.*
import dev.zakocoder.app.terminal.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

 data class WorkbenchState(
    val loading: Boolean = true,
    val onboarding: OnboardingProgress = OnboardingProgress(),
    val projects: List<Project> = emptyList(), val selectedId: String? = null,
    val installed: Boolean = false, val usedBytes: Long? = null, val downloadCacheBytes: Long? = null, val fileRevision: Int = 0,
    val busy: Boolean = false, val showProgress: Boolean = true, val operation: String = "", val log: String = "", val message: String = "", val messageIsError: Boolean = false,
    val backgroundServiceRunning: Boolean = false, val backgroundServiceError: Boolean = false,
    val checkingTools: Boolean = false, val toolCheckError: String = "", val toolCheckRevision: Int = 0,
    val tools: List<ToolCheck> = emptyList(), val bundleTools: List<ToolCheck> = emptyList(), val plans: List<DependencyPlan> = emptyList(),
    val plansProjectId: String? = null, val checkingPlans: Boolean = false, val plansError: Boolean = false,
    val settings: AppSettings = AppSettings(), val proxyDisplay: String = "", val sessions: List<TerminalItem> = emptyList(), val terminalRevision: Int = 0,
 ) {
    val project get() = projects.singleOrNull { it.id == selectedId }
    val workspaces get() = projects.filterNot { it.general }
}

data class BackgroundConversationNavigation(val projectId: String, val conversationId: String,
    val requestId: String = java.util.UUID.randomUUID().toString())

private data class WorkbenchInitial(val projects: List<Project>, val settings: AppSettings, val installed: Boolean, val proxyDisplay: String, val environmentPresent: Boolean, val onboarding: OnboardingProgress, val removedKernelProxy: Boolean)

private const val SERVICE_START_TIMEOUT_MILLIS = 10_000L

internal suspend fun <T> withBusyCommand(setBusy: (Boolean) -> Unit, startService: () -> Unit,
    releaseService: () -> Unit, command: suspend () -> T): T {
    setBusy(true)
    var primary: Throwable? = null
    return try { startService(); command() }
    catch (failure: Throwable) { primary = failure; throw failure }
    finally {
        var cleanupFailure: Throwable? = null
        try { setBusy(false) } catch (failure: Throwable) { cleanupFailure = failure }
        try { releaseService() } catch (failure: Throwable) {
            if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure.addSuppressed(failure)
        }
        cleanupFailure?.let { failure -> if (primary != null) primary.addSuppressed(failure) else throw failure }
    }
}

internal fun projectDeletionTombstone(directory: File, epochMillis: Long): File =
    File(requireNotNull(directory.parentFile), "${directory.name}.deleting-$epochMillis-${java.util.UUID.randomUUID()}")

/** Application owns work and sessions; composition only observes state and dispatches explicit actions. */
class Workbench(private val context: Context, aiTransport: dev.zakocoder.app.ai.ChatTransport = dev.zakocoder.app.ai.ChatTransport(), aiConfig: dev.zakocoder.app.ai.AiConfigStore = dev.zakocoder.app.ai.AiConfigStore(context), private val aiPermissions: dev.zakocoder.app.ai.AiPermissionStore = dev.zakocoder.app.ai.AiPermissionStore(context), aiHistory: dev.zakocoder.app.ai.AiHistoryStore = dev.zakocoder.app.ai.AiHistoryStore(context)) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val updates = dev.zakocoder.app.updates.AppUpdates(context, scope)
    val runtime = LinuxRuntime(context) { settingsRepository.loadProxyCredentials() }
    val projects = ProjectRepository(context, runtime.workspaces)
    init { runtime.projectDirectory = projects::directory }
    val editor = dev.zakocoder.app.editor.EditorController(context, projects, savedFile = {
        mutable.update { it.copy(fileRevision = it.fileRevision + 1) }
        refreshDependencies()
    }, lsp = dev.zakocoder.app.editor.lsp.EditorLspController(context, runtime,
        { mutable.value.settings }, { mutable.value.installed && !mutable.value.busy }))
    private val settingsRepository = SettingsRepository(context)
    private val onboardingRepository = OnboardingRepository(context)
    private val onboardingMutex = Mutex()
    private val mutable = MutableStateFlow(WorkbenchState())
    val state = mutable.asStateFlow()
    private val mutableBackgroundNavigation = MutableStateFlow<BackgroundConversationNavigation?>(null)
    val backgroundNavigation = mutableBackgroundNavigation.asStateFlow()
    /** Intent identifiers are validated again against loaded workspaces and conversations by the UI. */
    fun openBackgroundConversation(projectId: String, conversationId: String) {
        if (projectId.length !in 1..128 || conversationId.length !in 1..128) return
        mutableBackgroundNavigation.value = BackgroundConversationNavigation(projectId, conversationId)
    }
    fun consumeBackgroundNavigation(requestId: String) {
        mutableBackgroundNavigation.update { if (it?.requestId == requestId) null else it }
    }
    internal val gitCredentials = dev.zakocoder.app.git.GitCredentialStore(context)
    private val gitCredentialAccess = dev.zakocoder.app.git.GitCredentialAccess(gitCredentials, runtime.root)
    val git: dev.zakocoder.app.git.ProjectGit = dev.zakocoder.app.git.ProjectGit(context,
        { id, script -> executeProjectCommand(id, script, 120000, {}) },
        { !mutable.value.busy && !aiActive() && !aiRestoring() && !projectTasksActive() },
        networkExecute = { id, script, remote ->
            gitCredentialAccess.execute(id, script, remote) { projectId, guarded, redact ->
                var log = ""
                executeProjectCommand(projectId, guarded, 30 * 60 * 1000L) { chunk ->
                    log = (log + redact(chunk)).takeLast(24000)
                    git.reportOutput(log)
                }
            }
        })
    fun cloneProject(name: String, url: String, username: String = "", token: String = "") = run(R.string.git_clone, foreground = true) {
        val remote = dev.zakocoder.app.git.publicCloneUrl(url)
        check(mutable.value.installed)
        val project = withContext(Dispatchers.IO) { projects.create(name) }
        var registered = false
        try {
            try { dev.zakocoder.app.git.ensureGitNetworkPolicy { probe -> runtime.execute(probe, project.id, mutable.value.settings) } }
            catch (_: dev.zakocoder.app.git.GitUrlRewriteDetected) { error(context.getString(R.string.git_workflow_error_url_rewrite)) }
            catch (_: dev.zakocoder.app.git.GitNetworkPolicyUnavailable) { error(context.getString(R.string.git_workflow_error_network_policy)) }
            if (username.isNotEmpty() || token.isNotEmpty()) withContext(Dispatchers.IO) {
                gitCredentials.save(project.id, remote, username, token)
            }
            val script = dev.zakocoder.app.git.gitNetworkPrefix(remote) + " clone --progress -- " + dev.zakocoder.app.workflow.shellArgument(remote) + " ."
            val result = gitCredentialAccess.execute(project.id, script, remote) { id, guarded, redact ->
                runtime.execute(guarded, id, mutable.value.settings, timeoutMillis = 30 * 60 * 1000L,
                    output = { append(redact(it)) })
            }
            check(result.exitCode == 0) { context.getString(R.string.git_operation_error) + "\n" + dev.zakocoder.app.ai.AiLogRedactor("").clean(result.output).takeLast(3000) }
            val kinds = withContext(Dispatchers.IO) { ProjectDetector.detect(projects.directory(project.id)) }
            withContext(NonCancellable) { persist(mutable.value.projects + project.copy(kinds = kinds), project.id); registered = true }
        } finally { if (!registered) withContext(NonCancellable + Dispatchers.IO) {
            try { gitCredentials.remove(project.id, remote) }
            finally { PrivateFiles.deleteTree(projects.directory(project.id)) }
        } }
    }
    val projectTasks: dev.zakocoder.app.workflow.ProjectTasks = dev.zakocoder.app.workflow.ProjectTasks(context, projects::directory, ::executeProjectCommand,
        { !mutable.value.busy && !git.state.value.busy && !aiActive() && !aiRestoring() }, { if (projectTasksActive()) service() else releaseService() })
    private fun projectTasksActive() = projectTasks.state.value.busy
    private suspend fun executeProjectCommand(id: String, script: String, timeout: Long, output: (String) -> Unit): CommandResult {
        check(!mutable.value.busy && mutable.value.installed)
        return withBusyCommand(
            setBusy = { busy -> mutable.update { it.copy(busy = busy, showProgress = false) } },
            startService = ::service,
            releaseService = ::releaseService,
            command = { runtime.execute(script, id, mutable.value.settings, timeoutMillis = timeout, output = output) }
        )
    }
    val mcp = dev.zakocoder.app.mcp.McpController(context, scope,
        canModify = { !aiActive() && !aiRestoring() && !mutable.value.busy && !projectTasksActive() })
    val capabilityPackages = dev.zakocoder.app.capabilities.CapabilityPackages(context, ::capabilityChanged)
    val ssh = dev.zakocoder.app.ssh.SshController(context)
    private fun capabilityChanged(id: String, kind: dev.zakocoder.app.capabilities.CapabilityPackage) {
        if (ai.state.value.active && (kind != dev.zakocoder.app.capabilities.CapabilityPackage.Ssh || ai.state.value.projectId == id)) ai.stop()
        when (kind) {
            dev.zakocoder.app.capabilities.CapabilityPackage.Screen -> screenTests.stop()
            dev.zakocoder.app.capabilities.CapabilityPackage.DeviceShell -> deviceAccess.stop()
            dev.zakocoder.app.capabilities.CapabilityPackage.Ssh -> ssh.stop()
            dev.zakocoder.app.capabilities.CapabilityPackage.Browser -> browser.close()
        }
    }
    val deviceAccess = dev.zakocoder.app.device.DeviceAccessController(context)
    val virtualScreen = dev.zakocoder.app.device.VirtualScreenController(context, deviceAccess)
    val screenTests = dev.zakocoder.app.screentest.ScreenTestController(context,
        virtualScreen = virtualScreen, deviceAccess = deviceAccess)
    internal val browser = dev.zakocoder.app.browser.BrowserController(context, scope)
    private val mutableBrowserNavigation = MutableStateFlow<String?>(null)
    val browserNavigation = mutableBrowserNavigation.asStateFlow()
    fun openBrowser() { mutableBrowserNavigation.value = java.util.UUID.randomUUID().toString() }
    fun consumeBrowserNavigation(request: String) { if (mutableBrowserNavigation.value == request) mutableBrowserNavigation.value = null }
    val ai: dev.zakocoder.app.ai.AiController = dev.zakocoder.app.ai.AiController(context, projects::directory,
        { id, path -> editor.isOpen(id, path) },
        { id, script -> executeAiCommand(id, script) {} }, ::syncAiService,
        { mutable.update { it.copy(fileRevision = it.fileRevision + 1) }; refreshDependencies() }, aiTransport, aiConfig,
        permissionStore = aiPermissions, streamingCommand = ::executeAiCommand, history = aiHistory,
        projectCommandContext = { id -> projectTasks.modelContext(id, ai.state.value.policy.permission(dev.zakocoder.app.ai.AiTool.ReadFile) == dev.zakocoder.app.ai.AiPermission.Allow,
            editor.state.value.tabs.count { it.projectId == id && it.dirty }) + "\n" + runtime.sharedStorageContext() },
        longCommand = ::executeRecordedAiCommand, terminalTool = ::executeAiTerminal, environmentTool = ::executeAiEnvironment, commandLog = projectTasks::logPage, restoreAvailable = { !mutable.value.busy && !projectTasksActive() },
        prepareMcpTask = mcp::prepareTask,
        mcpTaskCatalog = mcp::taskCatalog,
        mcpPreview = { args ->
            val server = args.getString("server_id"); val method = args.getString("method"); val params = args.getJSONObject("params")
            mcp.validatePrepared(requireNotNull(ai.state.value.projectId), server)
            mcp.validateRequest(server, method, params)
            mcp.preview(server, method, params)
        },
        mcpTool = { id, args -> mcp.requestPrepared(id, args.getString("server_id"), args.getString("method"), args.getJSONObject("params")).toString() },
        finishMcpTask = { id -> mcp.closeTask(id) },
        browserTool = { id, args ->
            check(capabilityPackages.enabled(id, dev.zakocoder.app.capabilities.CapabilityPackage.Browser))
            val lease = capabilityPackages.snapshot(id)[dev.zakocoder.app.capabilities.CapabilityPackage.Browser]
            val owner = ai.state.value
            check(owner.active && owner.projectId == id)
            if (args.getString("action") != "status") {
                openBrowser()
                browser.waitUntilAttached()
            }
            check(lease != null && capabilityPackages.snapshot(id)[dev.zakocoder.app.capabilities.CapabilityPackage.Browser] == lease)
            browser.execute(args.getString("action"), args) {
                val current = ai.state.value
                current.active && current.projectId == id && current.conversationId == owner.conversationId &&
                    current.turn == owner.turn && current.phase == dev.zakocoder.app.ai.AiPhase.Executing &&
                    !current.planningMode && current.policy.yolo &&
                    current.policy.permission(dev.zakocoder.app.ai.AiTool.Browser) == dev.zakocoder.app.ai.AiPermission.Allow &&
                    capabilityPackages.enabled(id, dev.zakocoder.app.capabilities.CapabilityPackage.Browser) &&
                    capabilityPackages.snapshot(id)[dev.zakocoder.app.capabilities.CapabilityPackage.Browser] == lease
            }
        },
        browserImagesAllowed = { browser.state.value.shareImages && capabilityPackages.enabled(null, dev.zakocoder.app.capabilities.CapabilityPackage.Browser) },
        capabilitySnapshot = ::deviceCapabilitySnapshot,
        deviceShellDescription = { context.getString(if (deviceAccess.state.value.mode == dev.zakocoder.app.device.DeviceMode.Root)
            R.string.device_shell_root_identity else R.string.device_shell_basic_identity) },
        deviceShellTool = { id, args, approved, output ->
            check(ai.state.value.active && ai.state.value.projectId == id)
            check(mutable.value.projects.any { it.id == id })
            check(approved != null && deviceCapabilitySnapshot(id)[dev.zakocoder.app.capabilities.CapabilityPackage.DeviceShell] == approved)
            val approvedGeneration = approved.split('|').getOrNull(1)?.toLongOrNull()
                ?: error("device_access_revoked")
            val result = deviceAccess.execute(args.getString("command"), args.optInt("timeout_seconds", 120),
                expectedGeneration = approvedGeneration, onOutput = output)
            check(deviceCapabilitySnapshot(id)[dev.zakocoder.app.capabilities.CapabilityPackage.DeviceShell] == approved)
            org.json.JSONObject().put("environment", "android_host").put("cwd", "/").put("uid", result.uid)
                .put("identity", result.identity).put("exit_code", result.exitCode).put("stdout", result.stdout.takeLast(30000))
                .put("stderr", result.stderr.takeLast(16000)).put("timed_out", result.timedOut)
                .put("truncated", result.truncated || result.stdout.length > 30000 || result.stderr.length > 16000).toString()
        },
        sshDescription = { id -> ssh.state.value.profiles.singleOrNull { it.id == id }?.let { "${it.username}@${it.host}:${it.port} · ${it.workingDirectory}" } ?: id },
        sshTool = { id, args, approved ->
            check(ai.state.value.active && ai.state.value.projectId == id)
            check(mutable.value.projects.any { it.id == id })
            check(capabilityPackages.enabled(id, dev.zakocoder.app.capabilities.CapabilityPackage.Ssh))
            val current = capabilityPackages.snapshot(id)[dev.zakocoder.app.capabilities.CapabilityPackage.Ssh]
            check(approved != null && approved.substringBefore('|') == current)
            ssh.execute(id, args, expectedConfiguration = approved.substringAfter('|'))
        },
        screenTestTool = { id, args, lease ->
            check(capabilityPackages.enabled(id, dev.zakocoder.app.capabilities.CapabilityPackage.Screen))
            check(ai.state.value.active && ai.state.value.projectId == id)
            check(mutable.value.projects.any { it.id == id })
            screenTests.execute(id, args, expectedSession = lease)
        }, screenTestLease = screenTests::taskLease,
        screenTestAuthorize = { id, taskId ->
            check(ai.state.value.active && ai.state.value.projectId == id)
            check(capabilityPackages.enabled(id, dev.zakocoder.app.capabilities.CapabilityPackage.Screen))
            screenTests.authorizeDeviceTask(id, taskId)
        },
        screenTestDescription = { _ -> context.getString(R.string.device_virtual_target) },
        finishScreenTestTask = { id, lease -> screenTests.finishTask(id, lease) }, stopScreenTest = { screenTests.stop() },
        shareScreenTestImages = { id -> screenTests.state.value.let { it.projectId == id && it.shareScreenshots } }, proxy = { settingsRepository.proxyForRuntime() },
        canStartTask = { !mutable.value.loading && !mutable.value.busy && !git.state.value.busy && !projectTasksActive() })
    val floating = dev.zakocoder.app.floating.FloatingConversation(context, { releaseService() }) { controller ->
        dev.zakocoder.app.ui.FloatingConversationPanel(this, controller)
    }
    fun setFloatingConversation(enabled: Boolean): Boolean {
        if (!enabled) { floating.close(); releaseService(); return true }
        if (!floating.enable()) return false
        return try {
            service()
            foregroundService?.let(floating::attach)
            floating.state.value.enabled
        } catch (_: RuntimeException) { floating.close(); releaseService(); false }
    }
    fun openFloatingConversationInApp() {
        val current = ai.state.value
        try { dev.zakocoder.app.settings.BackgroundTaskNotifications.openIntent(context, current.projectId, current.conversationId).send() }
        catch (_: android.app.PendingIntent.CanceledException) { }
    }
    fun sendFloatingConversation(project: String?, conversation: String, text: String): Boolean {
        val current = ai.state.value
        if (!floating.state.value.enabled || current.projectId != project || current.conversationId != conversation ||
            current.active || current.questionContinuation != null || current.pendingImages.isNotEmpty() || current.references.isNotEmpty() ||
            mutable.value.busy || mutable.value.loading) return false
        return ai.send(text)
    }
    fun stopFloatingConversation(project: String?, conversation: String) {
        val current = ai.state.value
        if (floating.state.value.enabled && current.projectId == project && current.conversationId == conversation) ai.stop()
    }
    private fun deviceCapabilitySnapshot(id: String): Map<dev.zakocoder.app.capabilities.CapabilityPackage, String> {
        val access = deviceAccess.state.value
        return capabilityPackages.snapshot(id).mapNotNull { (kind, token) ->
            when (kind) {
                dev.zakocoder.app.capabilities.CapabilityPackage.Ssh -> kind to (token + "|" + (ssh.configurationLease(id) ?: "unconfigured"))
                dev.zakocoder.app.capabilities.CapabilityPackage.Screen ->
                    if (access.loaded && access.mode == dev.zakocoder.app.device.DeviceMode.Root) kind to (token + "|" + deviceAccess.generation) else null
                dev.zakocoder.app.capabilities.CapabilityPackage.DeviceShell ->
                    if (access.loaded) kind to (token + "|" + deviceAccess.generation + "|" + access.mode.name) else null
                else -> kind to token
            }
        }.toMap()
    }
    /** Called only after AiController permission approval, serialized with UI PTY access on Main. */
    internal suspend fun executeAiTerminal(id: String, tool: dev.zakocoder.app.ai.AiTool, args: org.json.JSONObject): String = withContext(Dispatchers.Main.immediate) {
        val project = mutable.value.projects.singleOrNull { it.id == id } ?: throw dev.zakocoder.app.ai.AiTerminalException(context.getString(R.string.ai_terminal_missing))
        fun item() = terminal.sessions.singleOrNull { it.id == args.getString("terminal_id") && it.projectId == id }
            ?: throw dev.zakocoder.app.ai.AiTerminalException(context.getString(R.string.ai_terminal_missing))
        fun snapshot(item: TerminalItem): String {
            val emulator = item.session.emulator
            val screen = emulator?.screen
            val text = if (screen == null) "" else screen.getSelectedText(0,
                maxOf(-screen.activeTranscriptRows, emulator.cursorRow - 100), emulator.mColumns, emulator.mRows - 1)
            return org.json.JSONObject().put("terminal_id", item.id).put("number", item.number)
                .put("running", item.session.isRunning).put("exit_code", if (item.session.isRunning) org.json.JSONObject.NULL else item.session.exitStatus)
                .put("output", dev.zakocoder.app.ai.AiLogRedactor("").clean(text.takeLast(16000)))
                .put("output_truncated", text.length > 16000 || (screen?.activeTranscriptRows ?: 0) > 100).put("snapshot_only", true).toString()
        }
        when (tool) {
            dev.zakocoder.app.ai.AiTool.ListTerminals -> org.json.JSONObject().put("limit", 4).put("total_sessions", terminal.sessions.size)
                .put("terminals", org.json.JSONArray(terminal.sessions.filter { it.projectId == id }.map {
                    org.json.JSONObject().put("terminal_id", it.id).put("number", it.number).put("running", it.session.isRunning)
                })).toString()
            dev.zakocoder.app.ai.AiTool.ReadTerminal -> snapshot(item())
            dev.zakocoder.app.ai.AiTool.StartTerminal -> {
                check(mutable.value.installed && !mutable.value.busy)
                if (terminal.sessions.size >= 4) throw dev.zakocoder.app.ai.AiTerminalException(context.getString(R.string.terminal_limit))
                val command = args.getString("command")
                require(command.length in 1..18000 && !command.contains('\u0000'))
                val settings = mutable.value.settings
                val prepared = withContext(Dispatchers.IO) {
                    projects.directory(id); runtime.prepareTerminal(settings)
                    runtime.command(id, settings, command, projectName = project.name)
                }
                // Capacity/project may change while preparing the runtime.
                if (terminal.sessions.size >= 4) throw dev.zakocoder.app.ai.AiTerminalException(context.getString(R.string.terminal_limit))
                check(mutable.value.projects.any { it.id == id } && !mutable.value.busy)
                service()
                // Launch Bash directly inside the managed guest PTY; do not type a command into a user shell.
                val created = terminal.create(id, project.name, prepared)
                delay(500)
                snapshot(created)
            }
            dev.zakocoder.app.ai.AiTool.SendTerminalInput -> {
                val target = item(); check(target.session.isRunning)
                val text = args.optString("text"); val key = args.optString("key")
                require(text.length <= 18000 && text.all { it >= ' ' || it == '\n' || it == '\t' })
                require(key in setOf("", "enter", "ctrl_c", "ctrl_d") && (text.isNotEmpty() || key.isNotEmpty()))
                target.session.write(text + when (key) { "enter" -> "\r"; "ctrl_c" -> "\u0003"; "ctrl_d" -> "\u0004"; else -> "" })
                delay(200)
                snapshot(target)
            }
            dev.zakocoder.app.ai.AiTool.CloseTerminal -> { val target = item(); terminal.close(target.id); releaseService(); org.json.JSONObject().put("closed", target.id).toString() }
            else -> error("Unsupported terminal tool")
        }
    }
    private suspend fun executeRecordedAiCommand(id: String, script: String, timeout: Long, output: (String) -> Unit): CommandResult =
        projectTasks.observed(id, script, timeout, output, ai.state.value.conversationId, ai.state.value.turn, "ai",
            inspectSource = { ai.state.value.policy.permission(dev.zakocoder.app.ai.AiTool.ReadFile) == dev.zakocoder.app.ai.AiPermission.Allow })
    private suspend fun executeAiCommand(id: String, script: String, output: (String) -> Unit): CommandResult {
        check(!mutable.value.busy && mutable.value.installed)
        mutable.update { it.copy(busy = true, showProgress = false) }
        return try { runtime.execute(script, id, mutable.value.settings, timeoutMillis = 120000, output = output) }
        finally { mutable.update { it.copy(busy = false) } }
    }
    private fun aiRestoring() = ai.state.value.restoring
    private fun aiActive(): Boolean = ai.state.value.active
    private var operation: Job? = null
    private val taskNotifications = BackgroundTaskNotifications(context)
    private val taskNotificationTracker = AiBackgroundTaskTracker()
    private val backgroundDiagnostics = BackgroundTaskDiagnostics(context)
    private fun backgroundEvent(event: BackgroundTaskEvent, task: AiBackgroundTask? = null) {
        scope.launch { backgroundDiagnostics.record(event, task) }
    }
    val incomingShares = dev.zakocoder.app.sharing.IncomingFileShares(scope, state, ai) { message, error ->
        mutable.update { it.copy(message = context.getString(message), messageIsError = error) }
    }
    val terminal: TerminalManager = TerminalManager(context) {
        // Callbacks originate on Android's main looper.
        mutable.update { it.copy(sessions = terminalItems(), terminalRevision = it.terminalRevision + 1) }
        releaseService()
    }
    val doctor = dev.zakocoder.app.diagnostics.DoctorController(context) {
        withContext(Dispatchers.Main.immediate) {
            dev.zakocoder.app.diagnostics.DoctorInput(ai.state.value, state.value, mcp.state.value, ssh.state.value)
        }
    }
    private fun terminalItems(): List<TerminalItem> = terminal.sessions.toList()
    init {
        scope.launch {
            screenTests.state.collect {
                if (!screenTestActive()) releaseService()
                else try { service() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: SecurityException) { mutable.update { it.copy(backgroundServiceError = true) } }
                catch (_: IllegalStateException) {
                    // Includes Android's foreground/background service start restrictions.
                    // Keep this collector alive; a later explicit opt-in may retry.
                    mutable.update { it.copy(backgroundServiceError = true) }
                }
            }
        }
        scope.launch {
            ai.state.map(AiBackgroundTask::from).distinctUntilChanged().collect { task ->
                // Main.immediate collector observes active=true before its first persistence/network suspension.
                syncAiService()
                foregroundService?.updateAssistant(task)
                backgroundEvent(BackgroundTaskEvent.TaskPhase, task)
                val notice = taskNotificationTracker.update(task)
                if (task.active && !task.hasApproval && task.phase != dev.zakocoder.app.ai.AiPhase.AwaitingAnswer)
                    taskNotifications.clear(task.conversationId)
                if (notice != null && !activityVisible) taskNotifications.show(task, notice)
            }
        }
        val initialSsh = scope.launch {
            try { ssh.load() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: dev.zakocoder.app.ssh.SshException) {
                // Optional SSH storage failure is already exposed by its controller; local work stays available.
            }
        }
        scope.launch { mcp.state.collect { if (it.running) service() else releaseService() } }
        // A Git operation spans several commands and credential cleanup. Keep ownership
        // and the foreground service through the gaps between individual guest processes.
        scope.launch { git.state.collect { if (it.busy) service() else releaseService() } }
        scope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    // Migrate old authentication leases before the first guest process can run.
                    if (runtime.isInstalled()) dev.zakocoder.app.git.GitCredentialAccess.prepareRuntime(runtime.root)
                    runtime.workspaces.mkdirs(); terminal.prepareTypeface()
                    val initialProjects = projects.load()
                    val environmentPresent = runtime.hasEnvironmentDirectory()
                    // Only catalog metadata is needed; never load/decrypt credentials for migration.
                    val existingProfiles = try { aiConfig.catalog().profiles.isNotEmpty() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { true } // A broken existing catalog must not trigger fresh-install setup.
                    val onboarding = onboardingRepository.load(initialProjects.isNotEmpty() || environmentPresent || existingProfiles)
                    val removedKernelProxy = settingsRepository.migrateRemovedKernelProxy()
                    WorkbenchInitial(initialProjects, settingsRepository.load(), runtime.isInstalled(), settingsRepository.proxyDisplay(), environmentPresent, onboarding, removedKernelProxy) }
                bundledEnvironmentPresent = data.environmentPresent
                val selected = withContext(Dispatchers.IO) { projects.selected() }
                // The first AI task freezes these identities. Publish readiness only after
                // their parallel disk loads finish, never with a transient empty/unconfigured lease.
                initialSsh.join()
                capabilityPackages.state.first { it.loaded }
                mutable.update { it.copy(loading = false, onboarding = data.onboarding, projects = data.projects,
                    settings = data.settings, proxyDisplay = data.proxyDisplay, installed = data.installed,
                    message = if (data.removedKernelProxy) context.getString(R.string.proxy_removed_kernel_notice) else it.message,
                    selectedId = selected?.takeIf { id -> data.projects.any { it.id == id } } ?: data.projects.firstOrNull()?.id) }
                refreshPlans()
                doctor()
                initializeBundledRuntimeIfNeeded()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                mutable.update { it.copy(loading = false, message = error.message.orEmpty(), messageIsError = true) }
            }
        }
    }
    private var bundledEnvironmentPresent = false
    private var activityVisible = false
    private var bundledInitializationAttempted = false

    /** Only initialize from a visible activity, after startup data has been published to the UI. */
    fun activityVisibilityChanged(visible: Boolean) {
        activityVisible = visible
        if (visible) {
            serviceRecoveryDeferred = false
            if (serviceNeeded()) try { service() }
            catch (_: SecurityException) { }
            catch (_: IllegalStateException) { }
            taskNotifications.clear(ai.state.value.conversationId)
            initializeBundledRuntimeIfNeeded()
        } else {
            val task = AiBackgroundTask.from(ai.state.value)
            val waiting = when {
                task.hasApproval -> BackgroundTaskNotice.Approval
                task.phase == dev.zakocoder.app.ai.AiPhase.AwaitingAnswer && task.questionId != null -> BackgroundTaskNotice.Answer
                else -> null
            }
            if (waiting != null) taskNotifications.show(task, waiting)
        }
    }

    private fun initializeBundledRuntimeIfNeeded() {
        if (!runtime.hasBundledImage || bundledEnvironmentPresent || !activityVisible || bundledInitializationAttempted ||
            mutable.value.loading || !mutable.value.onboarding.allowsBundledInitialization ||
            mutable.value.installed || mutable.value.busy || aiActive() ||
            projectTasksActive() || git.state.value.busy) return
        bundledInitializationAttempted = true
        // installRuntime performs IO and refuses any existing rootfs, including unknown/old ones.
        // A failed/cancelled attempt remains a visible, manually retryable operation this session.
        installRuntime()
    }

    /** Persist setup before publishing it, so process death cannot skip unfinished choices. */
    private fun updateOnboarding(onSaved: () -> Unit = {}, transform: (OnboardingProgress) -> OnboardingProgress) {
        scope.launch {
            onboardingMutex.withLock {
                if (mutable.value.loading) return@withLock
                try {
                    val progress = transform(mutable.value.onboarding)
                    withContext(Dispatchers.IO) { onboardingRepository.save(progress) }
                    mutable.update { it.copy(onboarding = progress) }
                    onSaved()
                    initializeBundledRuntimeIfNeeded()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    mutable.update { it.copy(message = error.message.orEmpty(), messageIsError = true) }
                }
            }
        }
    }

    fun saveOnboardingStep(step: Int) = updateOnboarding { it.copy(step = step.coerceIn(0, OnboardingRepository.LAST_STEP)) }

    fun saveOnboardingRecommendations(purpose: String, bundleIds: Set<String>, skillIds: Set<String>) = updateOnboarding {
        it.copy(purpose = purpose.take(256), selectedBundleIds = bundleIds.toSet(), selectedSkillIds = skillIds.toSet())
    }

    /** Explicit user confirmation is required before a new Full installation starts installing. */
    fun confirmOnboardingEnvironment() = updateOnboarding { it.copy(environmentConfirmed = true) }

    fun setOnboardingSkillDefaults(ids: List<String>) = updateOnboarding {
        it.copy(selectedSkillIds = ids.filter(dev.zakocoder.app.ai.AiBuiltinSkills::contains).toSet())
    }

    fun completeOnboarding(onSaved: () -> Unit = {}) = updateOnboarding(onSaved) { it.copy(completed = true, step = OnboardingRepository.LAST_STEP) }

    private var storageJob: Job? = null
    fun validateSettings(settings: AppSettings) = settingsRepository.validate(settings)
    fun refreshStorage() {
        if (storageJob?.isActive == true) return
        storageJob = scope.launch {
            val used = try {
                withContext(Dispatchers.IO) { StorageUsage.measure(context.filesDir, context.cacheDir, context.noBackupFilesDir) to runtime.downloadCacheBytes() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: java.io.IOException) { null }
            mutable.update { it.copy(usedBytes = used?.first, downloadCacheBytes = used?.second) }
        }
    }
    private var foregroundService: DevelopmentService? = null
    private var foregroundServiceGeneration: Long? = null
    private var serviceGeneration = 0L
    private var requestedServiceGeneration: Long? = null
    private var serviceStartTimeout: Job? = null
    private var serviceRequested = false
    private var serviceRecoveryDeferred = false
    private fun syncAiService() {
        if (aiActive()) try { service() }
        catch (_: SecurityException) { }
        catch (_: IllegalStateException) { }
        else releaseService()
    }
    private fun service() {
        foregroundService?.let { it.setTaskActive(taskNeedsCpu()); return }
        if (serviceRequested || serviceRecoveryDeferred) return
        val generation = ++serviceGeneration
        serviceRequested = true
        requestedServiceGeneration = generation
        backgroundEvent(BackgroundTaskEvent.ServiceRequested)
        try { ContextCompat.startForegroundService(context,
            Intent(context, DevelopmentService::class.java).putExtra(DevelopmentService.EXTRA_SERVICE_GENERATION, generation)) }
        catch (error: Exception) {
            clearServiceRequest(generation)
            serviceRecoveryDeferred = true
            backgroundEvent(BackgroundTaskEvent.ServiceStartRejected)
            mutable.update { it.copy(backgroundServiceError = true,
                message = context.getString(R.string.background_service_unavailable), messageIsError = true) }
            throw error
        }
        serviceStartTimeout = scope.launch {
            delay(SERVICE_START_TIMEOUT_MILLIS)
            if (!serviceRequested || requestedServiceGeneration != generation || foregroundServiceGeneration == generation) return@launch
            clearServiceRequest(generation)
            android.util.Log.w("Workbench", "Foreground service start timed out")
            dev.zakocoder.app.diagnostics.DiagnosticEvents.get(context).record(
                dev.zakocoder.app.diagnostics.DiagnosticEvent(
                    dev.zakocoder.app.diagnostics.DiagnosticStage.Service,
                    dev.zakocoder.app.diagnostics.DiagnosticOutcome.Failed,
                    dev.zakocoder.app.diagnostics.DiagnosticId.create(),
                    code = dev.zakocoder.app.diagnostics.DiagnosticCode.Timeout,
                    elapsedMillis = SERVICE_START_TIMEOUT_MILLIS
                )
            )
            mutable.update { it.copy(backgroundServiceRunning = false, backgroundServiceError = true,
                message = context.getString(R.string.background_service_unavailable), messageIsError = true) }
        }
    }
    private fun clearServiceRequest(generation: Long? = null) {
        if (generation != null && requestedServiceGeneration != generation) return
        serviceRequested = false
        requestedServiceGeneration = null
        serviceStartTimeout?.cancel()
        serviceStartTimeout = null
    }
    fun serviceReady(service: DevelopmentService) {
        serviceReady(service, foregroundServiceGeneration ?: requestedServiceGeneration ?: serviceGeneration)
    }
    internal fun serviceReady(service: DevelopmentService, generation: Long) {
        if (generation < serviceGeneration || serviceRequested && requestedServiceGeneration != generation) {
            service.stopSelf()
            return
        }
        clearServiceRequest(generation)
        foregroundService = service
        foregroundServiceGeneration = generation
        serviceRecoveryDeferred = false
        backgroundEvent(BackgroundTaskEvent.ServiceReady)
        mutable.update { it.copy(backgroundServiceRunning = true, backgroundServiceError = false) }
        service.updateAssistant(AiBackgroundTask.from(ai.state.value))
        service.setTaskActive(taskNeedsCpu())
        if (floating.state.value.enabled) floating.attach(service)
        releaseService()
    }
    fun serviceDestroyed(service: DevelopmentService) {
        serviceDestroyed(service, foregroundServiceGeneration ?: requestedServiceGeneration ?: serviceGeneration)
    }
    internal fun serviceDestroyed(service: DevelopmentService, generation: Long) {
        // onCreate/onDestroy can race before onStartCommand supplies the intent generation.
        val resolvedGeneration = if (generation <= 0 && foregroundService == null) requestedServiceGeneration ?: generation else generation
        val pending = requestedServiceGeneration == resolvedGeneration
        if (foregroundService !== service && !pending) return
        if (pending) clearServiceRequest(resolvedGeneration)
        if (foregroundService === service) {
            foregroundService = null
            foregroundServiceGeneration = null
            floating.close()
        }
        val interrupted = serviceNeeded()
        serviceRecoveryDeferred = interrupted
        backgroundEvent(BackgroundTaskEvent.ServiceDestroyedUnexpectedly, AiBackgroundTask.from(ai.state.value))
        // A service callback is not a user cancellation. Never replay tools or stop unrelated work.
        // The surviving Application retains ownership; a visible Activity can explicitly re-promote it.
        mutable.update { it.copy(backgroundServiceRunning = false, backgroundServiceError = interrupted,
            message = if (interrupted) context.getString(R.string.background_service_interrupted) else it.message,
            messageIsError = if (interrupted) true else it.messageIsError) }
    }
    private fun screenTestActive() = screenTests.state.value.let { it.active || it.busy }
    private fun taskNeedsCpu() = mutable.value.busy || git.state.value.busy || projectTasksActive() || AiBackgroundTask.from(ai.state.value).needsCpu || screenTests.state.value.busy
    private fun serviceNeeded() = floating.state.value.enabled || screenTestActive() || mutable.value.busy || git.state.value.busy ||
        mcp.state.value.running || projectTasksActive() || aiActive() || terminal.sessions.any { it.session.isRunning }
    private fun releaseService() {
        foregroundService?.setTaskActive(taskNeedsCpu())
        if (!serviceNeeded()) {
            // A service may be stopped only after it has acknowledged startForeground().
            val ready = foregroundService ?: return
            foregroundService = null
            foregroundServiceGeneration = null
            mutable.update { it.copy(backgroundServiceRunning = false) }
            ready.setTaskActive(false)
            backgroundEvent(BackgroundTaskEvent.ServiceReleased)
            ready.stopSelf()
        }
    }
    private fun append(text: String) { mutable.update { it.copy(log = (it.log + text).takeLast(80000)) } }
    /** Reservation and operation ownership stay on Main; manual and AI installation share this path. */
    private fun reserveOperation(@androidx.annotation.StringRes title: Int, showProgress: Boolean, clearLog: Boolean = true): Boolean {
        if (mutable.value.busy || mutable.value.loading || projectTasksActive() || git.state.value.busy) return false
        mutable.update { it.copy(busy = true, showProgress = showProgress, operation = context.getString(title),
            message = "", messageIsError = false, log = if (clearLog) "" else it.log) }
        return true
    }
    private fun run(@androidx.annotation.StringRes title: Int, foreground: Boolean = false, showProgress: Boolean = true, recheckTools: Boolean = false, block: suspend () -> Unit) {
        if (recheckTools && aiActive()) return
        if (!reserveOperation(title, showProgress)) return
        operation = scope.launch { performOperation(title, foreground, recheckTools, propagateFailure = false, block = block) }
    }
    private suspend fun performOperation(@androidx.annotation.StringRes title: Int, foreground: Boolean,
        recheckTools: Boolean, propagateFailure: Boolean, block: suspend () -> Unit) {
        val diagnostic = if (recheckTools) dev.zakocoder.app.diagnostics.DiagnosticId.create() else null
        fun record(outcome: dev.zakocoder.app.diagnostics.DiagnosticOutcome) {
            diagnostic?.let { id -> dev.zakocoder.app.diagnostics.DiagnosticEvents.get(context).record(
                dev.zakocoder.app.diagnostics.DiagnosticEvent(dev.zakocoder.app.diagnostics.DiagnosticStage.RuntimeInstall, outcome, id)) }
        }
        record(dev.zakocoder.app.diagnostics.DiagnosticOutcome.Started)
        try {
            if (recheckTools) { toolCheckJob?.cancelAndJoin(); toolCheckPending = true }
            if (foreground) service()
            block()
            record(dev.zakocoder.app.diagnostics.DiagnosticOutcome.Succeeded)
        } catch (cancelled: CancellationException) {
            record(dev.zakocoder.app.diagnostics.DiagnosticOutcome.Cancelled)
            mutable.update { it.copy(message = context.getString(R.string.operation_cancelled)) }
            throw cancelled
        } catch (error: Exception) {
            record(dev.zakocoder.app.diagnostics.DiagnosticOutcome.Failed)
            android.util.Log.e("Workbench", "Operation failed: $title", error)
            mutable.update { it.copy(message = context.getString(R.string.operation_failed,
                error.message ?: error.javaClass.simpleName), messageIsError = true) }
            if (propagateFailure) throw error
        } finally {
            operation = null
            mutable.update { it.copy(busy = false) }
            releaseService()
            launchToolCheck()
        }
    }
    private suspend fun persist(list: List<Project>, selected: String?, afterCommit: () -> Unit = {}, afterSave: () -> Unit = {}) {
        withContext(Dispatchers.IO) {
            val known = mutable.value.projects.map { it.id }.toSet()
            list.filterNot { it.id in known }.forEach { aiPermissions.initialize(it.id) }
            projects.save(list); afterSave(); projects.select(selected); afterCommit()
        }
        mutable.update { it.copy(projects = list, selectedId = selected, tools = it.bundleTools.filter { check ->
            DevelopmentTools.required(list.singleOrNull { project -> project.id == selected }?.kinds.orEmpty()).any { tool -> tool.id == check.id }
        }) }
        refreshPlans()
    }
    private var plansGeneration = 0L
    fun refreshDependencies() { scope.launch { refreshPlans() } }
    private suspend fun refreshPlans() {
        val id = mutable.value.selectedId
        val generation = ++plansGeneration
        mutable.update { it.copy(plans = emptyList(), plansProjectId = id, checkingPlans = true, plansError = false) }
        try {
            val plans = withContext(Dispatchers.IO) { if (id == null) emptyList() else DevelopmentTools.dependencies(projects.directory(id)) }
            if (generation == plansGeneration && mutable.value.selectedId == id)
                mutable.update { it.copy(plans = plans, checkingPlans = false) }
        } catch (cancelled: CancellationException) {
            if (generation == plansGeneration) mutable.update { it.copy(checkingPlans = false) }
            throw cancelled
        } catch (_: Exception) {
            if (generation == plansGeneration && mutable.value.selectedId == id)
                mutable.update { it.copy(plans = emptyList(), checkingPlans = false, plansError = true) }
        }
    }
    fun create(name: String, template: ProjectTemplate = ProjectTemplate.Other) = run(R.string.create_project) {
        // The repository stores the trimmed name; generate template content from that same value so a
        // README or HTML title never keeps the surrounding whitespace the project list does not show.
        val projectName = name.trim()
        val project = withContext(Dispatchers.IO) { projects.create(projectName, ProjectTemplates.files(template, projectName)) }
        val kinds = try {
            withContext(Dispatchers.IO) { ProjectDetector.detect(projects.directory(project.id)) }
        } catch (error: Exception) {
            // Detection is best effort; never leave an unregistered working copy behind.
            withContext(NonCancellable + Dispatchers.IO) { runCatching { PrivateFiles.deleteTree(projects.directory(project.id)) } }
            throw error
        }
        persist(mutable.value.projects + project.copy(kinds = kinds), project.id)
    }
    fun import(tree: Uri) = run(R.string.import_project, foreground = true) {
        val project = withContext(Dispatchers.IO) { projects.import(tree) { count -> mutable.update { it.copy(operation = context.getString(R.string.import_progress, count)) } } }
        persist(mutable.value.projects + project, project.id)
    }
    fun bindLocalProject(path: String) = run(R.string.local_project_bind) {
        // Protect the short local registration transaction, including the IO result handoff.
        withContext(NonCancellable) {
            val project = withContext(Dispatchers.IO) { projects.bindLocal(path) }
            var registered = false
            try {
                persist(mutable.value.projects + project, project.id) { registered = true }
            } catch (failure: Throwable) {
                if (!registered) withContext(Dispatchers.IO) {
                    try { projects.removeBinding(project.id) }
                    catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                }
                throw failure
            }
        }
    }
    /** A private chat work directory is an internal owner, never a user workspace card. */
    suspend fun generalConversationProject(): String? = withContext(Dispatchers.Main.immediate) {
        val current = mutable.value
        if (current.loading || current.busy || projectTasksActive() || git.state.value.busy) return@withContext null
        current.projects.singleOrNull { it.general }?.let { return@withContext it.id }
        val assistant = ai.state.value
        if (assistant.active || assistant.restoring || assistant.permissionsLoading || assistant.permissionsSaving) return@withContext null
        mutable.update { it.copy(busy = true) }
        try {
            withContext(NonCancellable) {
                val project = withContext(Dispatchers.IO) { projects.create(context.getString(R.string.general_conversations)).copy(general = true) }
                persist(mutable.value.projects + project, mutable.value.selectedId)
                project.id
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            mutable.update { it.copy(message = context.getString(R.string.drawer_open_failed), messageIsError = true) }
            null
        } finally { mutable.update { it.copy(busy = false) } }
    }

    fun newGeneralConversation() {
        scope.launch {
            val id = generalConversationProject() ?: return@launch
            if (!openWorkspace(id)) return@launch
            val ready = withTimeoutOrNull(20000) {
                kotlinx.coroutines.flow.combine(state, ai.state) { app, chat -> !app.busy && app.selectedId == id && chat.projectId == id && !chat.permissionsLoading && !chat.restoring }.first { it }
            } ?: return@launch
            if (ready) ai.conversation()
        }
    }

    suspend fun moveConversation(source: String, conversation: String, destination: String): Boolean = withContext(Dispatchers.Main.immediate) {
        val current = mutable.value
        if (current.loading || current.busy || projectTasksActive() || git.state.value.busy || source == destination ||
            current.projects.none { it.id == source } || current.projects.none { it.id == destination }) return@withContext false
        mutable.update { it.copy(busy = true) }
        try { ai.moveConversation(source, conversation, destination) }
        finally { mutable.update { it.copy(busy = false) } }
    }

    fun select(id: String) = run(R.string.select_project) { persist(mutable.value.projects, id) }

    /**
     * Accept a workspace navigation transaction, not a completed history load. UI must await
     * selectedId and ai.projectId matching [id], then permissionsLoading/historyError before
     * opening or creating a conversation. Browsing the already active workspace is harmless.
     */
    @androidx.annotation.MainThread
    fun openWorkspace(id: String): Boolean {
        val current = mutable.value
        if (current.loading || current.busy || projectTasksActive() || git.state.value.busy ||
            current.projects.none { it.id == id }) return false
        val assistant = ai.state.value
        if (current.selectedId == id && assistant.projectId == id) return true
        if (assistant.projectId != id && (assistant.active || assistant.restoring ||
                assistant.permissionsLoading || assistant.permissionsSaving)) return false
        run(R.string.select_project, showProgress = false) {
            check(mutable.value.projects.any { it.id == id })
            // persist performs IO; busy reserves the transaction and blocks new AI sends.
            persist(mutable.value.projects, id)
            val latest = ai.state.value
            if (latest.projectId != id) {
                check(!latest.active && !latest.restoring && !latest.permissionsLoading && !latest.permissionsSaving) {
                    context.getString(R.string.ai_project_busy)
                }
                ai.select(id)
            }
            // select may reject a busy identity; never let the caller mistake it for readiness.
            check(ai.state.value.projectId == id) { context.getString(R.string.ai_project_busy) }
        }
        return true
    }

    fun removeProject(id: String) = run(R.string.remove_project) {
        check((!aiActive() && !aiRestoring() && !ai.state.value.permissionsLoading) || ai.state.value.projectId != id) { context.getString(R.string.ai_project_busy) }
        check(editor.state.value.tabs.none { it.projectId == id }) { context.getString(R.string.editor_open_blocks_action) }
        val project = mutable.value.projects.single { it.id == id }
        check(terminal.sessions.none { it.projectId == id && it.session.isRunning }) { context.getString(R.string.close_project_terminals) }
        terminal.sessions.filter { it.projectId == id }.toList().forEach { terminal.close(it.id) }
        val bound = projects.isBound(project.id)
        val previous = mutable.value.projects
        val previousSelected = mutable.value.selectedId
        val remaining = previous.filterNot { it.id == id }
        currentCoroutineContext().ensureActive()
        // Once directory staging starts, finish registry publication and dependent cleanup together.
        // Cancellation at an IO dispatch boundary must not leave a deleted project visible in memory.
        withContext(NonCancellable) {
            if (bound) {
                withContext(NonCancellable) {
                    persist(remaining, remaining.firstOrNull()?.id) {
                        try { projects.removeBinding(id) }
                        catch (failure: Exception) {
                            // Keep a failed detach discoverable; never remove the external directory.
                            try { projects.save(previous) }
                            catch (rollback: Exception) { failure.addSuppressed(rollback) }
                            throw failure
                        }
                    }
                }
            } else {
                val directory = withContext(Dispatchers.IO) { projects.directory(project.id) }
                val staged = projectDeletionTombstone(directory, System.currentTimeMillis())
                // The atomic rename is reversible until the metadata commit point is reached.
                withContext(NonCancellable + Dispatchers.IO) {
                    try { Files.move(directory.toPath(), staged.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                    catch (error: Exception) {
                        throw IOException(context.getString(R.string.directory_unreadable), error)
                    }
                }
                var metadataCommitted = false
                try {
                    persist(remaining, remaining.firstOrNull()?.id, afterCommit = { metadataCommitted = true })
                } catch (failure: Throwable) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        if (!metadataCommitted) {
                            try { projects.save(previous); projects.select(previousSelected) }
                            catch (rollback: Exception) { failure.addSuppressed(rollback) }
                            try { Files.move(staged.toPath(), directory.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                            catch (rollback: Exception) { failure.addSuppressed(rollback) }
                        } else {
                            try { PrivateFiles.deleteTree(staged) }
                            catch (error: Exception) {
                                android.util.Log.w("Workbench", "Unable to remove staged project directory", error)
                            }
                        }
                    }
                    throw failure
                }
                withContext(NonCancellable + Dispatchers.IO) {
                    try { PrivateFiles.deleteTree(staged) }
                    catch (error: Exception) {
                        android.util.Log.w("Workbench", "Unable to remove staged project directory", error)
                    }
                }
            }
            ai.deleteProjectHistory(id)
            withContext(Dispatchers.IO) { projectTasks.deleteProject(id) }
            if (ai.state.value.projectId == id) ai.select(null)
            withContext(NonCancellable + Dispatchers.IO) { gitCredentials.removeProject(id) }
        }
    }
    fun redetect() = run(R.string.detect_project, recheckTools = true) {
        val project = mutable.value.project ?: return@run
        val kinds = withContext(Dispatchers.IO) { ProjectDetector.detect(projects.directory(project.id)) }
        persist(mutable.value.projects.map { if (it.id == project.id) it.copy(kinds = kinds) else it }, project.id)
    }
    fun kinds(kinds: Set<ProjectKind>) = run(R.string.configure_project, recheckTools = true) {
        val id = mutable.value.selectedId ?: return@run
        persist(mutable.value.projects.map { if (it.id == id) it.copy(kinds = kinds) else it }, id)
    }
    fun createFile(projectId: String, directory: String, name: String) = run(R.string.create_file) {
        check(!aiRestoring() || ai.state.value.projectId != projectId) { context.getString(R.string.ai_project_busy) }
        withContext(Dispatchers.IO) { projects.createFile(projectId, directory, name) }
        mutable.update { it.copy(fileRevision = it.fileRevision + 1) }
        if (projectId == mutable.value.selectedId) refreshPlans()
    }
    fun fileAction(id: String, relative: String, action: String, name: String = "") = run(R.string.file_actions) {
        check((!aiActive() && !aiRestoring()) || ai.state.value.projectId != id) { context.getString(R.string.ai_project_busy) }
        check(editor.state.value.tabs.none { it.projectId == id }) { context.getString(R.string.editor_open_blocks_action) }
        withContext(Dispatchers.IO) {
            when (action) {
                "rename" -> projects.renameEntry(id, relative, name)
                "copy" -> projects.copyEntry(id, relative, name)
                "delete" -> projects.deleteEntry(id, relative)
                else -> error("Unknown file action")
            }
        }
        mutable.update { it.copy(fileRevision = it.fileRevision + 1) }
        if (id == mutable.value.selectedId) refreshPlans()
    }
    fun importFile(projectId: String, directory: String, uri: Uri) = run(R.string.upload_file) {
        withContext(Dispatchers.IO) { projects.importFile(projectId, directory, uri) }
        mutable.update { it.copy(fileRevision = it.fileRevision + 1) }
        if (projectId == mutable.value.selectedId) refreshPlans()
    }
    fun export(tree: Uri) = run(R.string.export_project, foreground = true) {
        val id = mutable.value.selectedId ?: return@run
        val name = withContext(Dispatchers.IO) { projects.export(id, tree) }
        mutable.update { it.copy(message = context.getString(R.string.export_done, name)) }
    }
    private inline fun requireEnvironment(condition: Boolean, message: () -> String) {
        if (!condition) throw dev.zakocoder.app.ai.AiTerminalException(message())
    }
    /** Invoked only after AiController's native tool authorization. */
    private suspend fun executeAiEnvironment(projectId: String, arguments: org.json.JSONObject,
        output: (String) -> Unit): String = withContext(Dispatchers.Main.immediate) {
        val owner = ai.state.value
        fun requireOwner() {
            val current = ai.state.value
            requireEnvironment(current.active && current.projectId == projectId && current.conversationId == owner.conversationId &&
                current.turn == owner.turn && mutable.value.projects.any { it.id == projectId }) {
                context.getString(R.string.ai_project_busy)
            }
        }
        requireOwner()
        val action = arguments.getString("action")
        require(action == "status" || action == "install")
        val request = if (action == "install") AiEnvironmentInstall.parse(arguments) else {
            require(arguments.keys().asSequence().all { it == "action" })
            null
        }
        val title = when {
            request == null -> R.string.check_tools
            request.installUbuntu -> R.string.install_runtime
            else -> R.string.install_selected_bundles
        }
        if (!reserveOperation(title, showProgress = false, clearLog = request != null)) {
            if (request == null) return@withContext AiEnvironmentCatalog.snapshot(runtime.abiName, null,
                emptyList(), context::getString).toString()
            throw dev.zakocoder.app.ai.AiTerminalException(context.getString(R.string.ai_project_busy))
        }
        operation = currentCoroutineContext()[Job]
        var response: org.json.JSONObject? = null
        val task = currentCoroutineContext()
        val redactor = dev.zakocoder.app.ai.AiLogRedactor("")
        val progress: (String) -> Unit = { text ->
            task.ensureActive()
            requireOwner()
            val safe = redactor.clean(text)
            append(safe)
            output(safe)
        }
        performOperation(title, foreground = true, recheckTools = request != null, propagateFailure = true) {
            // Joining the page's old detector avoids its stale result overwriting the fresh probe.
            toolCheckJob?.cancelAndJoin()
            requireOwner()
            var snapshot = environmentSnapshotNow()
            requireOwner()
            if (request != null) {
                fun missingIds() = AiEnvironmentCatalog.missing(request.bundleIds, mutable.value.bundleTools)
                val missing = missingIds()
                val alreadyReady = request.bundleIds - missing
                requireEnvironment(missing.all { AiEnvironmentCatalog.supports(it, runtime.abiName) }) {
                    context.getString(R.string.ai_environment_bundle_unsupported)
                }
                requireEnvironment("android" !in missing || request.acceptAndroidLicense) {
                    context.getString(R.string.android_sdk_license_required)
                }
                // Complete the entire selection's preflight before even installing Ubuntu.
                if (missing.isNotEmpty()) validateToolBundleInstall(missing, request.acceptAndroidLicense)
                if (!mutable.value.installed) {
                    requireEnvironment(request.installUbuntu) { context.getString(R.string.runtime_missing) }
                    installRuntimeNow(output = progress)
                    snapshot = environmentSnapshotNow()
                }
                requireOwner()
                val remaining = missingIds()
                if (remaining.isNotEmpty()) {
                    installToolBundlesNow(remaining, request.acceptAndroidLicense, progress)
                    snapshot = environmentSnapshotNow()
                }
                snapshot.put("already_ready_bundle_ids", org.json.JSONArray(alreadyReady.sorted()))
                val verified = mutable.value.installed && request.bundleIds.all { id ->
                    ToolBundles.status(ToolBundles.catalog.single { it.id == id }, mutable.value.bundleTools) == BundleStatus.Ready
                }
                snapshot.put("success", verified).put("requested_bundle_ids", org.json.JSONArray(request.bundleIds.sorted()))
                if (!verified) snapshot.put("state", "incomplete")
            }
            requireOwner()
            toolCheckPending = false
            response = snapshot
        }
        requireNotNull(response).toString()
    }
    /** Same real probes and published checks as the environment page, with no shell supplied by AI. */
    private suspend fun environmentSnapshotNow(): org.json.JSONObject {
        val installed = withContext(Dispatchers.IO) { runtime.isInstalled() }
        mutable.update { it.copy(installed = installed, checkingTools = installed, toolCheckError = "",
            bundleTools = if (installed) it.bundleTools else emptyList(), tools = if (installed) it.tools else emptyList()) }
        return try {
            val checks = if (installed) probeToolsNow() else emptyList()
            AiEnvironmentCatalog.snapshot(runtime.abiName, installed, checks, context::getString)
                .put("ubuntu", org.json.JSONObject().put("installed", installed).put("bundled_image", runtime.hasBundledImage))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            mutable.update { it.copy(bundleTools = emptyList(), tools = emptyList(),
                toolCheckError = context.getString(R.string.tool_check_failed, error.message ?: error.javaClass.simpleName)) }
            throw error
        } finally { mutable.update { it.copy(checkingTools = false) } }
    }
    fun installRuntime(offline: Uri? = null) = run(R.string.install_runtime, foreground = true, recheckTools = true) {
        installRuntimeNow(offline)
    }
    private suspend fun installRuntimeNow(offline: Uri? = null, output: (String) -> Unit = {}) {
        runtime.install(mutable.value.settings, offline) { status ->
            mutable.update { it.copy(operation = status) }
            output(status + "\n")
        }
        mutable.update { it.copy(installed = true, message = context.getString(R.string.runtime_ready)) }
    }
    private var toolCheckJob: Job? = null
    private var toolCheckPending = false

    /** Coalesce requests; mutations cancel and join this owned process before changing tools. */
    fun doctor() {
        refreshDependencies()
        if (!mutable.value.installed) return
        toolCheckPending = true
        launchToolCheck()
    }
    private fun launchToolCheck() {
        if (!toolCheckPending || mutable.value.busy || mutable.value.loading || !mutable.value.installed || toolCheckJob?.isActive == true) return
        toolCheckPending = false
        mutable.update { it.copy(checkingTools = true, toolCheckError = "") }
        toolCheckJob = scope.launch {
            try {
                probeToolsNow()
            } catch (_: TimeoutCancellationException) {
                mutable.update { it.copy(toolCheckError = context.getString(R.string.tool_check_timeout)) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                mutable.update { it.copy(toolCheckError = context.getString(R.string.tool_check_failed, error.message ?: error.javaClass.simpleName)) }
            } finally {
                mutable.update { it.copy(checkingTools = false) }
                toolCheckJob = null
                launchToolCheck()
            }
        }
    }
    private suspend fun probeToolsNow(): List<ToolCheck> {
        val result = runtime.execute(DevelopmentTools.doctorScript(DevelopmentTools.catalog), null,
            mutable.value.settings, timeoutMillis = 60_000)
        check(result.exitCode == 0) { result.output.takeLast(1000) }
        val checks = DevelopmentTools.parse(result.output, DevelopmentTools.catalog)
        mutable.update { state -> state.copy(bundleTools = checks, tools = checks.filter { check ->
            DevelopmentTools.required(state.project?.kinds.orEmpty()).any { it.id == check.id }
        }, toolCheckError = "", toolCheckRevision = state.toolCheckRevision + 1) }
        return checks
    }
    fun installToolBundles(ids: Set<String>, acceptAndroidLicense: Boolean = false) = run(R.string.install_selected_bundles, foreground = true, recheckTools = true) {
        installToolBundlesNow(ids, acceptAndroidLicense)
    }
    private suspend fun validateToolBundleInstall(ids: Set<String>, acceptAndroidLicense: Boolean): Boolean {
        require(ids.isNotEmpty())
        val selectedTools = ids.flatMap { id -> ToolBundles.catalog.single { it.id == id }.tools }.toSet()
        if ("lsp-kotlin" in ids) requireEnvironment(runtime.abiName == "arm64-v8a") {
            context.getString(R.string.ai_environment_bundle_unsupported)
        }
        if ("codex" in ids) requireEnvironment(withContext(Dispatchers.IO) { runtime.freeBytes() } >= 1024L * 1024 * 1024) {
            context.getString(R.string.codex_storage_required)
        }
        val installFlutter = "flutter" in ids || "flutter" in selectedTools &&
            mutable.value.bundleTools.none { it.id == "flutter" && it.status == ToolStatus.Ready }
        if (ids.any { it == "android" || it == "android-ndk" }) requireEnvironment(runtime.abiName == "arm64-v8a") {
            context.getString(R.string.android_toolchain_abi_unsupported)
        }
        if (installFlutter) {
            requireEnvironment(runtime.abiName == "arm64-v8a") { context.getString(R.string.flutter_toolchain_abi_unsupported) }
            requireEnvironment(withContext(Dispatchers.IO) { runtime.freeBytes() } >= 8L * 1024 * 1024 * 1024) {
                context.getString(R.string.flutter_toolchain_storage_required)
            }
        }
        requireEnvironment("android" !in ids || acceptAndroidLicense) { context.getString(R.string.android_sdk_license_required) }
        if ("android" in ids) requireEnvironment(withContext(Dispatchers.IO) {
            AndroidToolchain.supportsProxy(settingsRepository.proxyForRuntime())
        }) { context.getString(R.string.android_authenticated_proxy_unsupported) }
        val androidPackages = ids.count { it == "android" || it == "android-ndk" }
        if (androidPackages > 0) requireEnvironment(withContext(Dispatchers.IO) { runtime.freeBytes() } >= androidPackages * 3L * 1024 * 1024 * 1024) {
            context.getString(R.string.android_toolchain_storage_required, androidPackages * 3)
        }
        if ("android-ndk" in ids && "android" !in ids) {
            val sdk = runtime.execute(AndroidToolchain.PROBE, null, mutable.value.settings, output = ::append)
            requireEnvironment(sdk.exitCode == 0) { context.getString(R.string.android_ndk_sdk_required) }
        }
        return installFlutter
    }
    private suspend fun installToolBundlesNow(ids: Set<String>, acceptAndroidLicense: Boolean,
        output: (String) -> Unit = ::append) {
        check(mutable.value.installed)
        val installFlutter = validateToolBundleInstall(ids, acceptAndroidLicense)
        val packages = ToolBundles.packages(ids, mutable.value.bundleTools)
        if (packages.isNotEmpty()) {
            val result = runtime.execute(DevelopmentTools.installScript(packages), null, mutable.value.settings, output = output)
            output(context.getString(R.string.command_exit, result.exitCode))
            check(result.exitCode == 0) { context.getString(R.string.command_failed, result.exitCode) }
        }
        if ("android" in ids) {
            val script = withContext(Dispatchers.IO) { context.assets.open("android-build/install.sh").bufferedReader().use { it.readText() } }
            val result = runtime.execute(script, null, mutable.value.settings, timeoutMillis = 90 * 60 * 1000L, output = output)
            output(context.getString(R.string.command_exit, result.exitCode))
            check(result.exitCode == 0) { context.getString(R.string.command_failed, result.exitCode) }
        }
        if ("codex" in ids) {
            val script = withContext(Dispatchers.IO) { context.assets.open("codex/install.sh").bufferedReader().use { it.readText() } }
            val result = runtime.execute(script, null, mutable.value.settings, timeoutMillis = 45 * 60 * 1000L, output = output)
            output(context.getString(R.string.command_exit, result.exitCode))
            check(result.exitCode == 0) { context.getString(R.string.command_failed, result.exitCode) }
        }
        if (installFlutter) {
            val script = withContext(Dispatchers.IO) { context.assets.open("flutter-build/install.sh").bufferedReader().use { it.readText() } }
            val result = runtime.execute(script, null, mutable.value.settings, timeoutMillis = 90 * 60 * 1000L, output = output)
            output(context.getString(R.string.command_exit, result.exitCode))
            check(result.exitCode == 0) { context.getString(R.string.command_failed, result.exitCode) }
        }
        if ("android-ndk" in ids) {
            val script = withContext(Dispatchers.IO) { context.assets.open("android-build/install-ndk.sh").bufferedReader().use { it.readText() } }
            val result = runtime.execute(script, null, mutable.value.settings, timeoutMillis = 90 * 60 * 1000L, output = output)
            output(context.getString(R.string.command_exit, result.exitCode))
            check(result.exitCode == 0) { context.getString(R.string.command_failed, result.exitCode) }
        }
        for (server in dev.zakocoder.app.editor.lsp.LspServer.entries) {
            if (server.bundleId in ids) {
                val result = runtime.execute(server.installScript, null, mutable.value.settings,
                    timeoutMillis = 30 * 60 * 1000L, output = output)
                output(context.getString(R.string.command_exit, result.exitCode))
                check(result.exitCode == 0) { context.getString(R.string.command_failed, result.exitCode) }
            }
        }
    }
    fun repairPackages() = run(R.string.repair_packages, foreground = true, recheckTools = true) {
        check(mutable.value.installed)
        val result = runtime.execute("dpkg --configure -a", null, mutable.value.settings, output = ::append)
        append(context.getString(R.string.command_exit, result.exitCode))
        check(result.exitCode == 0) { context.getString(R.string.command_failed, result.exitCode) }
    }
    fun installPackages(packages: List<String>) = run(R.string.install_tools, foreground = true, recheckTools = true) {
        check(mutable.value.installed)
        val result = runtime.execute(DevelopmentTools.installScript(packages), mutable.value.selectedId, mutable.value.settings, output = ::append)
        append(context.getString(R.string.command_exit, result.exitCode))
        check(result.exitCode == 0) { context.getString(R.string.command_failed, result.exitCode) }
    }
    fun installDependencies(projectId: String, plan: DependencyPlan) = run(R.string.install_dependencies, foreground = true, recheckTools = true) {
        check(mutable.value.selectedId == projectId && mutable.value.plansProjectId == projectId && !mutable.value.checkingPlans && !mutable.value.plansError && plan in mutable.value.plans && mutable.value.installed)
        check(withContext(Dispatchers.IO) { plan in DevelopmentTools.dependencies(projects.directory(projectId)) })
        val result = projectTasks.observed(projectId, plan.command, 120_000, ::append, source = "dependency",
            executeCommand = { id, script, timeout, output ->
                runtime.execute(script, id, mutable.value.settings, timeoutMillis = timeout, output = output)
            })
        append(context.getString(R.string.command_exit, result.exitCode))
        check(result.exitCode == 0) { context.getString(R.string.command_failed, result.exitCode) }
        refreshPlans()
        mutable.update { it.copy(message = context.getString(R.string.dependencies_done)) }
    }
    fun saveSettings(input: AppSettings) {
        // State and runtime only ever see the credential-free endpoint; credentials are extracted
        // by SettingsRepository.save and stored encrypted. A malformed value is kept as-is so the
        // regular validation path reports the localized error.
        val settings = try {
            input.copy(proxy = NetworkProxy.parse(input.proxy)?.endpoint.orEmpty())
        } catch (_: IllegalArgumentException) {
            input
        }
        val previous = mutable.value.settings
        val runtimeChanged = settings.copy(terminalFontSp = previous.terminalFontSp, terminalShell = previous.terminalShell, editorLspEnabled = previous.editorLspEnabled) != previous
        run(R.string.save_settings, recheckTools = runtimeChanged) {
            val stored = withContext(Dispatchers.IO) {
                settingsRepository.validate(input)
                if (mutable.value.installed && runtimeChanged) runtime.configure(settings)
                settingsRepository.save(input)
                settingsRepository.load() to settingsRepository.proxyDisplay()
            }
            mutable.update { it.copy(settings = stored.first.copy(editorLspEnabled = it.settings.editorLspEnabled), proxyDisplay = stored.second,
                tools = if (runtimeChanged) emptyList() else it.tools,
                bundleTools = if (runtimeChanged) emptyList() else it.bundleTools, message = context.getString(R.string.settings_saved)) }
        }
    }

    private val editorLspSettingsMutex = kotlinx.coroutines.sync.Mutex()
    fun setEditorLspEnabled(enabled: Boolean) {
        mutable.update { it.copy(settings = it.settings.copy(editorLspEnabled = enabled)) }
        if (!enabled) editor.lsp?.detach()
        scope.launch {
            editorLspSettingsMutex.lock()
            try { withContext(Dispatchers.IO) { settingsRepository.saveEditorLspEnabled(enabled) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                mutable.update { it.copy(message = context.getString(R.string.editor_lsp_setting_failed), messageIsError = true) }
            } finally { editorLspSettingsMutex.unlock() }
        }
    }
    fun clearCache() = run(R.string.clear_cache) { withContext(Dispatchers.IO) { runtime.clearDownloadCache() } }
    fun cancel() { scope.launch(Dispatchers.IO) { operation?.cancelAndJoin() } }
    fun startTerminal(projectId: String? = mutable.value.selectedId) = run(R.string.new_terminal, foreground = true, showProgress = false) {
        val state = mutable.value
        val project = state.projects.singleOrNull { it.id == projectId } ?: return@run
        check(state.installed) { context.getString(R.string.runtime_missing) }
        check(terminal.sessions.size < 4) { context.getString(R.string.terminal_limit) }
        val prepared = withContext(Dispatchers.IO) {
            projects.directory(project.id); runtime.prepareTerminal(state.settings)
            runtime.command(project.id, state.settings, null, projectName = project.name)
        }
        check(mutable.value.projects.any { it.id == project.id } && mutable.value.installed)
        terminal.create(project.id, project.name, prepared)
    }
    fun closeTerminal(id: String) { scope.launch { terminal.close(id); releaseService() } }
    fun stopAll() { floating.close(); browser.stop(); ssh.stop(); screenTests.stop(); deviceAccess.stop(); virtualScreen.stop(); git.stop(); projectTasks.stop(); ai.stop(); mcp.closeAll(); scope.launch { toolCheckPending = false; operation?.cancelAndJoin(); toolCheckPending = false; toolCheckJob?.cancelAndJoin(); terminal.closeAll(); releaseService() } }
    fun referenceAi(projectId: String, reference: dev.zakocoder.app.ai.AiReference): Boolean {
        val accepted = ai.referenceProject(projectId, reference)
        if (!accepted) mutable.update { it.copy(message = ai.state.value.error.ifBlank { context.getString(R.string.ai_reference_error) }, messageIsError = true) }
        return accepted
    }
    fun dismissMessage() { mutable.update { it.copy(message = "", messageIsError = false) } }

}
