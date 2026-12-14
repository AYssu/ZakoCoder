package dev.zakocoder.app

import dev.zakocoder.app.ai.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One serial batch, owned by Workbench rather than a page. Only an explicit Start admits a batch. */
internal class WorkspaceTaskCenter(private val host: Workbench, directory: File, private val scope: CoroutineScope) {
    private val store = WorkspaceTaskStore(directory)
    private val lock = Mutex()
    private val list = MutableStateFlow<List<WorkspaceTask>>(emptyList())
    val rows = list.asStateFlow()
    private val status = MutableStateFlow(State())
    val state = status.asStateFlow()
    data class State(val loaded: Boolean = false, val running: Boolean = false, val pausing: Boolean = false, val problem: Int? = null)
    private var stopping = false
    private var pause = false
    private var cancelId: String? = null
    private var owned: Pair<String, String>? = null
    private val ai get() = host.ai
    private val initialization = scope.launch {
        try { list.value = store.load(); status.value = State(loaded = true) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { status.value = State(problem = R.string.center_storage) }
    }

    private suspend fun change(edit: (List<WorkspaceTask>) -> List<WorkspaceTask>): Boolean = lock.withLock {
        if (!status.value.loaded || status.value.problem != null) return@withLock false
        val next = edit(list.value)
        if (next == list.value) return@withLock false
        try {
            withContext(NonCancellable) { store.save(next); list.value = next }
            true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            pause = true
            status.value = status.value.copy(problem = R.string.center_storage)
            false
        }
    }
    suspend fun add(project: String, text: String, after: String?): Boolean {
        initialization.join()
        if (text.isBlank() || text.length > WorkspaceTasks.TEXT_LIMIT) return false
        return change { rows ->
            if (rows.size >= WorkspaceTasks.LIMIT || host.state.value.workspaces.none { it.id == project } ||
                after != null && rows.none { it.id == after && it.status in setOf(WorkspaceTaskStatus.Pending,
                    WorkspaceTaskStatus.Running, WorkspaceTaskStatus.Starting) }) rows
            else rows + WorkspaceTask(project = project, text = text.trim(), after = after)
        }
    }
    suspend fun forget(project: String) {
        initialization.join()
        change { rows ->
            val removed = rows.filter { it.project == project }.map { it.id }.toSet()
            var next = rows
            for (id in removed) next = WorkspaceTasks.update(next, id, WorkspaceTaskStatus.Cancelled)
            next.filterNot { it.id in removed }.map { if (it.after in removed) it.copy(after = null) else it }
        }
    }
    fun clearFinished() = scope.launch {
        change { rows ->
            val keep = rows.filter { it.status in setOf(WorkspaceTaskStatus.Pending, WorkspaceTaskStatus.Running, WorkspaceTaskStatus.Starting) }
            val ids = keep.map { it.id }.toSet()
            keep.map { if (it.after in ids) it else it.copy(after = null) }
        }
    }
    fun pauseAfterCurrent() { pause = true; if (status.value.running) status.value = status.value.copy(pausing = true) }
    fun stopBatch() {
        stopping = true
        pauseAfterCurrent()
        list.value.firstOrNull { it.status == WorkspaceTaskStatus.Starting || it.status == WorkspaceTaskStatus.Running }?.let { cancel(it.id) }
    }
    fun cancel(id: String) {
        val row = list.value.singleOrNull { it.id == id } ?: return
        if (row.status == WorkspaceTaskStatus.Pending) {
            scope.launch {
                change { rows ->
                    if (rows.any { it.id == id && it.status == WorkspaceTaskStatus.Pending })
                        WorkspaceTasks.update(rows, id, WorkspaceTaskStatus.Cancelled)
                    else rows
                }
                if (list.value.any { it.id == id && it.status in setOf(WorkspaceTaskStatus.Starting, WorkspaceTaskStatus.Running) }) cancel(id)
            }
        } else if (row.status == WorkspaceTaskStatus.Running || row.status == WorkspaceTaskStatus.Starting) {
            cancelId = id
            val active = ai.state.value
            if (owned == (row.project to active.conversationId) && active.projectId == row.project && active.turn == 1 && active.active) ai.stop()
        }
    }

    fun start() {
        if (!status.value.loaded || status.value.running || ai.state.value.active || status.value.problem != null) return
        val batch = list.value.filter { it.status == WorkspaceTaskStatus.Pending }.map { it.id }.toSet()
        if (batch.isEmpty()) return
        val revision = ai.state.value.configurationRevision
        stopping = false; pause = false; cancelId = null
        status.value = State(loaded = true, running = true)
        scope.launch {
            try {
                while (!pause) {
                    val next = WorkspaceTasks.next(list.value, batch) ?: break
                    if (!change { rows -> if (WorkspaceTasks.next(rows, batch)?.id != next.id) rows else
                        WorkspaceTasks.update(rows, next.id, WorkspaceTaskStatus.Starting) }) break
                    val result = try { execute(next, revision) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { WorkspaceTaskStatus.Interrupted }
                    finally { owned = null }
                    if (!change { WorkspaceTasks.update(it, next.id, result) }) break
                    if (result != WorkspaceTaskStatus.Completed) break
                }
            } finally { status.value = status.value.copy(running = false, pausing = false) }
        }
    }

    private suspend fun execute(row: WorkspaceTask, revision: Int): WorkspaceTaskStatus {
        fun cancelled() = stopping || cancelId == row.id
        fun ready() = !cancelled() && ai.state.value.let { !it.active && it.configured && it.configurationRevision == revision &&
            !it.permissionsLoading && !it.permissionsSaving && !it.restoring && !it.historyError && it.questionContinuation == null } &&
            host.state.value.workspaces.any { it.id == row.project }
        val conversation = withTimeoutOrNull(30000L) {
            if (!ready() || !host.openWorkspace(row.project)) return@withTimeoutOrNull null
            host.state.first { !it.busy }
            ai.state.first { !it.permissionsLoading && !it.restoring && !it.skillsLoading }
            val before = ai.state.value
            if (!ready() || host.state.value.selectedId != row.project || before.projectId != row.project || before.conversations.size >= 20)
                return@withTimeoutOrNull null
            ai.conversation()
            val fresh = ai.state.first { !it.permissionsLoading && !it.restoring && !it.skillsLoading }
            fresh.conversationId.takeIf { it != before.conversationId && fresh.projectId == row.project && fresh.turn == 0 }
        } ?: return if (cancelled()) WorkspaceTaskStatus.Cancelled else WorkspaceTaskStatus.Interrupted
        // Durably claim the exact conversation before sending; a crash never replays the request.
        if (!change { WorkspaceTasks.update(it, row.id, WorkspaceTaskStatus.Running, conversation) }) return WorkspaceTaskStatus.Interrupted
        if (cancelled()) return WorkspaceTaskStatus.Cancelled
        val target = ai.state.value
        if (!ready() || host.state.value.selectedId != row.project || target.projectId != row.project ||
            target.conversationId != conversation || target.turn != 0 || target.references.isNotEmpty() || target.pendingImages.isNotEmpty() ||
            target.shareImport != null || target.timeline.isNotEmpty() || !ai.send(row.text)) return WorkspaceTaskStatus.Interrupted
        owned = row.project to conversation
        val final = ai.state.first { !it.active || it.projectId != row.project || it.conversationId != conversation || it.turn != 1 }
        return when {
            final.projectId != row.project || final.conversationId != conversation || final.turn != 1 || final.historyError -> WorkspaceTaskStatus.Interrupted
            final.phase == AiPhase.AwaitingAnswer -> WorkspaceTaskStatus.Waiting
            final.phase == AiPhase.Cancelled || cancelled() -> WorkspaceTaskStatus.Cancelled
            final.phase != AiPhase.Completed -> WorkspaceTaskStatus.Failed
            else -> withContext(Dispatchers.Default) { workspaceOutcome(final) }
        }
    }
}
