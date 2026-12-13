package dev.zakocoder.app.ai

import android.content.Context
import dev.zakocoder.app.R
import dev.zakocoder.app.memory.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

/** A one-way ownership marker, never a persisted credential or request field. */
internal fun memoryProviderOwner(config: AiConfig): String {
    val identity = JSONObject().put("service", AiProtocolHistory.owner(config)).put("key", config.key)
        .put("headers", JSONArray(config.requestHeaders.toSortedMap().map { (name, value) -> JSONArray(listOf(name, value)) }))
    return java.security.MessageDigest.getInstance("SHA-256").digest(identity.toString().toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** Optional task-aftercare. Owns no tool executor and never changes a running conversation. */
internal class AiMemoryRuntime(
    private val context: Context,
    private val memory: MemoryController,
    private val scope: CoroutineScope,
    private val transport: ChatTransport,
    private val configuration: suspend () -> AiConfig,
    private val current: () -> AiState,
    private val workspace: (String) -> String?,
    private val policy: suspend (String) -> AiPolicy,
    private val proxy: () -> String,
    private val usage: (String, String, AiRequestLog) -> Unit,
) {
    private val queue = MemoryConsolidationQueue(File(context.noBackupFilesDir, "agent-memory"))
    private val engine = MemoryConsolidator(queue)
    private val consolidationTransport = transport.singleAttempt()
    private var worker: Job? = null
    private var workerManual = false
    private var stopping: Job? = null
    private val initialized = CompletableDeferred<Unit>()

    init {
        scope.launch {
            try {
                memory.load().join()
                // Persisted "running" is an interrupted attempt, not a live worker in this process.
                queue.change { tasks -> tasks.map { task ->
                    if (task.phase != MemoryConsolidationPhase.Running) task
                    else task.copy(phase = MemoryConsolidationPhase.Queued)
                } }
                val status = engine.status()
                val previous = memory.state.value.activity
                memory.setActivity(previous.copy(
                    phase = when {
                        previous.phase == MemoryActivityPhase.Running -> if (status.queued > 0) MemoryActivityPhase.Queued else MemoryActivityPhase.Idle
                        status.queued > 0 && previous.phase != MemoryActivityPhase.Failed -> MemoryActivityPhase.Queued
                        else -> previous.phase
                    }, queued = status.queued)).join()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { reportFailure() }
            finally { initialized.complete(Unit) }
        }
        scope.launch {
            initialized.await()
            memory.state.map { it.loaded to it.settings.automaticEnabled }.distinctUntilChanged().collect { (loaded, enabled) ->
                if (loaded && enabled) schedule() else if (!workerManual) worker?.cancel()
            }
        }
    }

    fun interruptForForeground() {
        worker?.let { it.cancel(); stopping = it }
        worker = null
    }
    fun resumeWhenIdle() {
        if (memory.state.value.settings.automaticEnabled) schedule()
    }

    suspend fun completed(state: AiState, userText: String, settings: AiConfig) {
        try {
            initialized.await()
            if (!memory.settings().automaticEnabled || state.planningMode) return
            enqueue(state, userText, settings)
            schedule()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { reportFailure() }
    }

    /** The explicit page action may organize the last completed task even with automation off. */
    fun organize() {
        if (current().active) {
            scope.launch { reportFailure(R.string.memory_organize_busy) }
            return
        }
        val previous = worker ?: stopping
        previous?.cancel()
        workerManual = true
        worker = scope.launch {
            previous?.join()
            initialized.await()
            try {
                memory.load().join()
                check(memory.state.value.loaded)
                val state = current()
                val source = state.timeline.lastOrNull { it.role == AiRole.User && it.turn == state.turn }?.originalInput.orEmpty()
                if (state.phase == AiPhase.Completed && source.isNotBlank()) enqueue(state, source, configuration(), manual = true)
                if (queue.load().none { it.phase != MemoryConsolidationPhase.Completed }) {
                    reportFailure(R.string.memory_organize_no_source)
                    return@launch
                }
                queue.load().filter { it.phase == MemoryConsolidationPhase.Failed }.forEach {
                    engine.retry(it.taskKey, regenerate = it.error == "invalid_response")
                }
                run(manual = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { reportFailure() }
        }
    }

    suspend fun forget(conversationId: String) {
        worker?.cancelAndJoin()
        stopping?.join()
        engine.forgetConversation(conversationId)
    }
    suspend fun forgetProject(projectId: String) {
        worker?.cancelAndJoin()
        stopping?.join()
        queue.change { tasks -> tasks.filterNot { it.taskKey.startsWith("$projectId:") } }
    }

    private suspend fun enqueue(state: AiState, userText: String, settings: AiConfig, manual: Boolean = false) {
        val project = state.projectId ?: return
        if (policy(project).permission(AiTool.ProposeMemory) == AiPermission.Deny) return
        val answer = state.timeline.filter { it.turn == state.turn && it.role == AiRole.Assistant && it.toolId == null }
            .joinToString("\n") { it.text }.takeLast(MemoryConsolidationQueue.MAX_ASSISTANT_CHARS)
        if (answer.isBlank()) return
        // A successful process receipt is evidence of that process only, not proof its claims are true.
        val observations = state.events.filter { it.turn == state.turn && it.status == AiToolStatus.Succeeded && it.exitCode == 0 }
            .takeLast(4).map { MemoryConsolidationEvidence("${it.name}: ${it.target.take(400)}; exit_code=0") }
        val key = "$project:${state.conversationId}:${state.turn}"
        val repeatedManual = manual && queue.load().any { it.taskKey == key && it.phase == MemoryConsolidationPhase.Completed }
        // A deliberate new review uses a new revision; automatic completion stays idempotent.
        val taskKey = if (repeatedManual) "$key:${java.util.UUID.randomUUID()}".take(160) else key
        engine.enqueue(taskKey, state.conversationId, workspace(project),
            memoryProviderOwner(settings), userText, answer, observations, enabled = true)
    }

    private fun schedule() {
        if (worker?.isActive == true) return
        workerManual = false
        val previous = stopping
        worker = scope.launch {
            previous?.join()
            delay(1000)
            try { run(manual = false) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { reportFailure() }
        }
    }

    private suspend fun run(manual: Boolean) {
        fun project(task: MemoryConsolidationTask) = task.taskKey.substringBefore(':')
        var pausedReason: Int? = null
        engine.runPending(
            enabled = { !current().active && (manual || memory.settings().automaticEnabled) },
            memories = { id -> memory.readForConsolidation(id) },
            ownerMatches = { task ->
                val matches = memoryProviderOwner(configuration()) == task.providerOwner
                val permissions = policy(project(task))
                val allowed = permissions.permission(AiTool.ProposeMemory) != AiPermission.Deny &&
                    permissions.permission(AiTool.SearchMemory) == AiPermission.Allow
                if (!matches) pausedReason = R.string.memory_organize_owner_changed
                else if (!allowed) pausedReason = R.string.memory_organize_permission
                matches && allowed
            },
            request = { task, messages ->
                val config = configuration()
                check(memoryProviderOwner(config) == task.providerOwner)
                val settings = config.copy(parameters = config.parameters.copy(maxTokens = minOf(config.parameters.maxTokens ?: 4096, 4096)))
                check(tokenBudget(settings, messages, JSONArray()).fits)
                var input: Long? = null
                var output: Long? = null
                try {
                    val reply = withTimeout(120_000) { consolidationTransport.request(settings, messages, JSONArray(), proxy = proxy(),
                        cacheKey = "memory-${task.providerOwner}", observe = { record ->
                            usage(project(task), task.conversationId, record.copy(agent = "memory"))
                            if (record.complete) { input = record.inputTokens; output = record.outputTokens }
                        }, delta = {}) }
                    MemoryConsolidationReply(reply, input, output)
                } catch (timeout: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    throw MemoryConsolidationRequestException(input, output, timeout)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { throw MemoryConsolidationRequestException(input, output, failure) }
            },
            apply = { task, changes ->
                for (change in changes) {
                    currentCoroutineContext().ensureActive()
                    if (!manual && !memory.settings().automaticEnabled) throw CancellationException("memory_disabled")
                    check(memoryProviderOwner(configuration()) == task.providerOwner)
                    check(policy(project(task)).permission(AiTool.ProposeMemory) != AiPermission.Deny)
                    memory.proposeChange(change.operation, change.title, change.content, "conversation:${task.conversationId}:${task.taskKey}",
                        targetId = change.targetId, workspaceId = change.workspaceId, category = change.category,
                        aliases = change.aliases, expectedVersion = change.expectedVersion,
                        relatedIds = change.relatedIds, relatedVersions = change.relatedVersions,
                        allowAutomaticApply = policy(project(task)).permission(AiTool.ProposeMemory) == AiPermission.Allow,
                        evidence = change.evidenceQuote, rationale = change.reason).join()
                    check(memory.state.value.error == null)
                }
            },
            onState = { status ->
                memory.setActivity(MemoryActivity(
                    phase = when {
                        status.phase == MemoryConsolidationPhase.Running -> MemoryActivityPhase.Running
                        status.failed > 0 || pausedReason != null -> MemoryActivityPhase.Failed
                        status.queued > 0 -> MemoryActivityPhase.Queued
                        status.lastRunAt != null -> MemoryActivityPhase.Completed
                        else -> MemoryActivityPhase.Idle
                    }, queued = status.queued, lastRunAt = status.lastRunAt, inputTokens = status.inputTokens,
                    outputTokens = status.outputTokens, usageReported = status.usageReported, proposed = status.proposed,
                    error = pausedReason?.let(context::getString) ?: status.error?.let { context.getString(R.string.memory_organize_failed) })).join()
            })
    }

    private suspend fun reportFailure(message: Int = R.string.memory_organize_failed) {
        memory.setActivity(memory.state.value.activity.copy(phase = MemoryActivityPhase.Failed,
            error = context.getString(message))).join()
    }
}
