package dev.zakocoder.app.memory

import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal enum class MemoryConsolidationPhase { Queued, Running, Ready, Completed, Failed }

/** A quoted successful observation, never an arbitrary transcript of tool output. */
internal data class MemoryConsolidationEvidence(val text: String, val successful: Boolean = true)

/** Only the completed task's bounded visible material is retained, never another conversation's history. */
internal data class MemoryConsolidationTask(
    val taskKey: String,
    val conversationId: String,
    val workspaceId: String?,
    val providerOwner: String,
    val userText: String,
    val assistantText: String,
    val evidence: List<String>,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    val phase: MemoryConsolidationPhase = MemoryConsolidationPhase.Queued,
    val attempts: Int = 0,
    val error: String? = null,
    val changesJson: String? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val proposed: Int = 0,
    val lastAttemptAt: Long? = null,
    val attemptedAt: List<Long> = emptyList(),
)

internal data class MemoryConsolidationStatus(
    val phase: MemoryConsolidationPhase? = null,
    val queued: Int = 0,
    val failed: Int = 0,
    val lastRunAt: Long? = null,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val usageReported: Boolean = false,
    val proposed: Int = 0,
    val error: String? = null,
)

/** Bounded, durable private queue. Failed/newer files are preserved instead of overwritten. */
internal class MemoryConsolidationQueue(private val directory: File) {
    private val file get() = File(directory, "consolidation.json")

    suspend fun load(): List<MemoryConsolidationTask> = withContext(Dispatchers.IO) { diskLock.withLock { read() } }

    suspend fun change(transform: (List<MemoryConsolidationTask>) -> List<MemoryConsolidationTask>): List<MemoryConsolidationTask> =
        withContext(Dispatchers.IO) { diskLock.withLock {
            val tasks = transform(read())
            require(tasks.size <= MAX_TASKS && tasks.map { it.taskKey }.distinct().size == tasks.size)
            tasks.forEach(::validate)
            val json = JSONObject().put("version", 1).put("tasks", JSONArray().apply { tasks.forEach { put(encode(it)) } })
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_BYTES)
            currentCoroutineContext().ensureActive()
            if (!directory.exists() && !directory.mkdirs()) throw MemoryStorageException(MemoryFailure.ReadWrite)
            val temporary = File(directory, "consolidation.json.new")
            try {
                temporary.outputStream().use { output -> output.write(bytes); output.fd.sync() }
                currentCoroutineContext().ensureActive()
                try { Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            } catch (failure: java.io.IOException) { throw MemoryStorageException(MemoryFailure.ReadWrite, failure) }
            finally { temporary.delete() }
            tasks
        } }

    suspend fun status(): MemoryConsolidationStatus = status(load())

    private suspend fun read(): List<MemoryConsolidationTask> {
        val bytes = try {
            file.inputStream().use { input ->
                val bytes = input.readBytesBounded(MAX_BYTES)
                currentCoroutineContext().ensureActive()
                bytes
            }
        } catch (missing: FileNotFoundException) {
            if (!file.exists()) return emptyList()
            throw MemoryStorageException(MemoryFailure.ReadWrite, missing)
        } catch (failure: java.io.IOException) { throw MemoryStorageException(MemoryFailure.ReadWrite, failure) }
        return try {
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val json = JSONObject(text)
            require(json.get("version") is Int)
            if (json.getInt("version") != 1) throw MemoryStorageException(MemoryFailure.UnsupportedVersion)
            val array = json.getJSONArray("tasks")
            require(array.length() <= MAX_TASKS)
            List(array.length()) { decode(array.getJSONObject(it)).also(::validate) }.also {
                require(it.map { task -> task.taskKey }.distinct().size == it.size)
            }
        } catch (failure: MemoryStorageException) { throw failure }
        catch (failure: Exception) {
            if (failure !is org.json.JSONException && failure !is IllegalArgumentException && failure !is java.nio.charset.CharacterCodingException) throw failure
            throw MemoryStorageException(MemoryFailure.Corrupt, failure)
        }
    }

    private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > limit) throw MemoryStorageException(MemoryFailure.Corrupt)
            output.write(buffer, 0, count)
        }
    }

    private fun validate(task: MemoryConsolidationTask) {
        require(task.taskKey.isNotBlank() && task.taskKey.length <= 160)
        require(task.conversationId.isNotBlank() && task.conversationId.length <= 160)
        require(task.providerOwner.isNotBlank() && task.providerOwner.length <= 256)
        require(task.workspaceId == null || task.workspaceId.isNotBlank() && task.workspaceId.length <= 160)
        require(task.userText.length <= MAX_USER_CHARS && task.assistantText.length <= MAX_ASSISTANT_CHARS)
        require(task.evidence.size <= MAX_EVIDENCE && task.evidence.all { it.length <= MAX_EVIDENCE_CHARS })
        require(task.createdAt >= 0 && task.updatedAt >= task.createdAt && task.attempts in 0..MAX_ATTEMPTS)
        require(task.error == null || task.error in ERROR_CODES)
        require(task.changesJson == null || task.changesJson.length <= MAX_RESPONSE_CHARS)
        require(task.inputTokens == null || task.inputTokens >= 0)
        require(task.outputTokens == null || task.outputTokens >= 0)
        require(task.attemptedAt.size <= MAX_ATTEMPTS && task.attemptedAt.size <= task.attempts && task.attemptedAt.all { it >= 0 })
        require(task.proposed in 0..MAX_CHANGES)
        require(task.phase != MemoryConsolidationPhase.Ready || task.changesJson != null)
        require(listOf(task.taskKey, task.conversationId, task.providerOwner, task.userText, task.assistantText).none { '\u0000' in it })
    }

    private fun encode(task: MemoryConsolidationTask) = JSONObject().put("taskKey", task.taskKey)
        .put("conversationId", task.conversationId).put("workspaceId", task.workspaceId ?: JSONObject.NULL)
        .put("providerOwner", task.providerOwner).put("userText", task.userText).put("assistantText", task.assistantText)
        .put("evidence", JSONArray(task.evidence)).put("createdAt", task.createdAt).put("updatedAt", task.updatedAt)
        .put("phase", task.phase.name).put("attempts", task.attempts).put("error", task.error ?: JSONObject.NULL)
        .put("changesJson", task.changesJson ?: JSONObject.NULL).put("inputTokens", task.inputTokens ?: JSONObject.NULL)
        .put("outputTokens", task.outputTokens ?: JSONObject.NULL).put("proposed", task.proposed)
        .put("lastAttemptAt", task.lastAttemptAt ?: JSONObject.NULL).put("attemptedAt", JSONArray(task.attemptedAt))

    private fun decode(json: JSONObject): MemoryConsolidationTask {
        fun string(key: String): String = json.get(key).let { require(it is String); it }
        fun nullable(key: String): String? = if (json.isNull(key)) null else string(key)
        fun number(key: String): Long = json.get(key).let { require(it is Int || it is Long); (it as Number).toLong() }
        val evidence = json.getJSONArray("evidence")
        return MemoryConsolidationTask(string("taskKey"), string("conversationId"), nullable("workspaceId"),
            string("providerOwner"), string("userText"), string("assistantText"), List(evidence.length()) { index ->
                evidence.get(index).let { require(it is String); it }
            }, number("createdAt"), number("updatedAt"), MemoryConsolidationPhase.valueOf(string("phase")),
            number("attempts").also { require(it in 0..MAX_ATTEMPTS) }.toInt(), nullable("error"), nullable("changesJson"),
            if (json.isNull("inputTokens")) null else number("inputTokens"),
            if (json.isNull("outputTokens")) null else number("outputTokens"),
            number("proposed").also { require(it in 0..MAX_CHANGES) }.toInt(),
            if (json.isNull("lastAttemptAt")) null else number("lastAttemptAt"),
            json.getJSONArray("attemptedAt").let { times -> List(times.length()) { index ->
                times.get(index).let { require(it is Int || it is Long); (it as Number).toLong() }
            } })
    }

    internal companion object {
        const val MAX_TASKS = 32
        const val MAX_PENDING = 12
        const val MAX_BYTES = 768 * 1024
        const val MAX_USER_CHARS = 4000
        const val MAX_ASSISTANT_CHARS = 6000
        const val MAX_EVIDENCE = 6
        const val MAX_EVIDENCE_CHARS = 1000
        const val MAX_RESPONSE_CHARS = 12000
        const val MAX_CHANGES = 6
        const val MAX_ATTEMPTS = 3
        const val MAX_REQUESTS_PER_DAY = 12
        val ERROR_CODES = setOf("request_failed", "invalid_response", "apply_failed", "attempt_limit", "source_unavailable")
        private val diskLock = Mutex()

        fun status(tasks: List<MemoryConsolidationTask>): MemoryConsolidationStatus {
            val latest = tasks.maxByOrNull { it.updatedAt }
            return MemoryConsolidationStatus(latest?.phase,
                tasks.count { it.phase in setOf(MemoryConsolidationPhase.Queued, MemoryConsolidationPhase.Running, MemoryConsolidationPhase.Ready) },
                tasks.count { it.phase == MemoryConsolidationPhase.Failed },
                tasks.mapNotNull { it.lastAttemptAt }.maxOrNull(), tasks.sumOf { it.inputTokens ?: 0L },
                tasks.sumOf { it.outputTokens ?: 0L }, tasks.any { it.attempts > 0 } &&
                    tasks.filter { it.attempts > 0 }.all { it.inputTokens != null && it.outputTokens != null },
                tasks.sumOf { it.proposed }, latest?.error)
        }
    }
}
