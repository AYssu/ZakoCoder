package dev.zakocoder.app.ai

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal enum class WorkspaceTaskStatus { Pending, Starting, Running, Completed, Failed, Cancelled, Interrupted, Blocked, Waiting }

internal data class WorkspaceTask(
    val id: String = UUID.randomUUID().toString(), val project: String, val text: String,
    val after: String? = null, val status: WorkspaceTaskStatus = WorkspaceTaskStatus.Pending,
    val conversation: String? = null,
) {
    override fun toString() = "WorkspaceTask(id=$id,status=$status)"
}

/** Only earlier items are legal prerequisites, so cycles cannot be queued or loaded. */
internal object WorkspaceTasks {
    const val LIMIT = 32
    const val TEXT_LIMIT = 4000
    fun validate(rows: List<WorkspaceTask>) {
        require(rows.size <= LIMIT)
        val ids = hashSetOf<String>()
        for (row in rows) {
            require(row.after == null || row.after in ids)
            require(ids.add(row.id) && row.text.isNotBlank() && row.text.length <= TEXT_LIMIT)
            listOfNotNull(row.id, row.project, row.conversation).forEach { require(UUID.fromString(it).toString() == it) }
        }
    }
    fun update(rows: List<WorkspaceTask>, id: String, status: WorkspaceTaskStatus, conversation: String? = null): List<WorkspaceTask> {
        val blocked = mutableSetOf<String>()
        return rows.map { row ->
            val next = when {
                row.id == id -> row.copy(status = status, conversation = conversation ?: row.conversation)
                row.after in blocked && row.status == WorkspaceTaskStatus.Pending -> row.copy(status = WorkspaceTaskStatus.Blocked)
                else -> row
            }
            if (next.status in setOf(WorkspaceTaskStatus.Failed, WorkspaceTaskStatus.Blocked, WorkspaceTaskStatus.Cancelled,
                    WorkspaceTaskStatus.Interrupted, WorkspaceTaskStatus.Waiting)) blocked.add(next.id)
            next
        }
    }
    fun next(rows: List<WorkspaceTask>, batch: Set<String>): WorkspaceTask? = rows.firstOrNull { row ->
        row.id in batch && row.status == WorkspaceTaskStatus.Pending && (row.after == null || rows.any {
            it.id == row.after && it.status == WorkspaceTaskStatus.Completed
        })
    }
}

/** A final model message alone is not sufficient if a tool failed or an attempted check was inconclusive. */
internal fun workspaceOutcome(state: AiState): WorkspaceTaskStatus {
    val evidence = aiVerification(state)
    if (evidence.failedTools > 0 || state.agentRecords.any { it.turn == state.turn &&
            (it.status != "completed" || it.errors > 0 || it.drafts.isNotEmpty()) }) return WorkspaceTaskStatus.Failed
    if (evidence.limited || evidence.commands.any { it.kind != AiVerificationKind.Other && it.status != AiVerificationStatus.Passed } ||
        state.events.any { it.turn == state.turn && it.status != AiToolStatus.Succeeded }) return WorkspaceTaskStatus.Interrupted
    return WorkspaceTaskStatus.Completed
}

/** Atomic queue of user-written instructions only. No model output, credentials, grants or live jobs. */
internal class WorkspaceTaskStore(directory: File) {
    private val file = AtomicFile(File(directory, "task-center-v1.json"))
    suspend fun load(): List<WorkspaceTask> = withContext(Dispatchers.IO) {
        val input = try { file.openRead() } catch (_: FileNotFoundException) {
            require(!file.baseFile.exists()); return@withContext emptyList()
        }
        val value = input.use {
            require(it.channel.size() in 1..1024L * 1024)
            JSONObject(it.bufferedReader().readText())
        }
        require(value.getInt("schema") == 1)
        val items = value.getJSONArray("items")
        require(items.length() <= WorkspaceTasks.LIMIT)
        var rows = List(items.length()) { i ->
            val item = items.getJSONObject(i)
            WorkspaceTask(item.getString("id"), item.getString("project"), item.getString("text"),
                if (item.isNull("after")) null else item.getString("after"), WorkspaceTaskStatus.valueOf(item.getString("status")),
                if (item.isNull("conversation")) null else item.getString("conversation"))
        }
        WorkspaceTasks.validate(rows)
        for (row in rows) if (row.status == WorkspaceTaskStatus.Starting || row.status == WorkspaceTaskStatus.Running)
            rows = WorkspaceTasks.update(rows, row.id, WorkspaceTaskStatus.Interrupted)
        rows
    }
    suspend fun save(rows: List<WorkspaceTask>) = withContext(Dispatchers.IO) {
        WorkspaceTasks.validate(rows)
        val items = JSONArray(rows.map { row -> JSONObject().put("id", row.id).put("project", row.project)
            .put("text", row.text).put("status", row.status.name).put("after", row.after).put("conversation", row.conversation) })
        val bytes = JSONObject().put("schema", 1).put("items", items).toString().toByteArray()
        require(bytes.size <= 1024 * 1024)
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (error: Throwable) { file.failWrite(output); throw error }
    }
}
