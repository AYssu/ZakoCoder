package dev.zakocoder.app.memory

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal enum class MemoryFailure { Corrupt, UnsupportedVersion, ReadWrite, InvalidEntry, Capacity }
internal class MemoryStorageException(val failure: MemoryFailure, cause: Throwable? = null) : Exception(failure.name, cause)

/** v1 is retained untouched for rollback; v2 is written only after fully validating its predecessor. */
internal class MemoryRepository(private val directory: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "agent-memory"))
    private val file = AtomicFile(File(directory, "v2.json"))
    private val legacy = AtomicFile(File(directory, "v1.json"))

    suspend fun load(): List<AgentMemory> = loadStore().entries
    suspend fun loadStore(): MemoryStore = withContext(Dispatchers.IO) { lock.withLock { read() } }
    suspend fun change(transform: (List<AgentMemory>) -> List<AgentMemory>): List<AgentMemory> =
        changeStore { it.copy(entries = transform(it.entries)) }.entries
    suspend fun changeStore(transform: (MemoryStore) -> MemoryStore): MemoryStore = withContext(Dispatchers.IO) {
        lock.withLock {
            val previous = read()
            val next = transform(previous)
            validateStore(next)
            if (next != previous) write(next)
            next
        }
    }

    private suspend fun read(): MemoryStore {
        val current = bytes(file)
        if (current != null) return decode(current, expectedSchema = MemoryPolicy.SCHEMA)
        val old = bytes(legacy) ?: return MemoryStore()
        // A complete, validated v1 remains the rollback backup; never reinterpret a future schema.
        val migrated = decode(old, expectedSchema = 1)
        currentCoroutineContext().ensureActive()
        write(migrated)
        return migrated
    }

    private suspend fun bytes(target: AtomicFile): ByteArray? = try {
        target.openRead().use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > MemoryPolicy.MAX_FILE_BYTES) throw MemoryStorageException(MemoryFailure.Corrupt)
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    } catch (missing: FileNotFoundException) {
        if (!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists()) null
        else throw MemoryStorageException(MemoryFailure.ReadWrite, missing)
    } catch (failure: java.io.IOException) { throw MemoryStorageException(MemoryFailure.ReadWrite, failure) }

    private fun validateStore(store: MemoryStore) {
        if (store.entries.size > MemoryPolicy.MAX_ENTRIES || store.uses.size > MemoryPolicy.MAX_USES)
            throw MemoryStorageException(MemoryFailure.Capacity)
        try {
            store.entries.forEach(MemoryPolicy::validate)
            require(store.entries.map { it.id }.distinct().size == store.entries.size)
            require(store.handledProposalIds.size <= 512 && store.handledProposalIds.all { it.length in 1..80 })
            store.uses.forEach {
                require(it.id.length in 1..80 && it.memoryId.length in 1..80 && it.title.length <= MemoryPolicy.MAX_TITLE)
                require(it.conversationId.length in 1..160 && it.taskId.length in 1..240 && it.usedAt >= 0)
                require(it.workspaceId == null || it.workspaceId.length in 1..160)
            }
            val a = store.activity
            require(a.queued >= 0 && a.inputTokens >= 0 && a.outputTokens >= 0 && a.proposed >= 0)
            require(a.error == null || a.error.length <= 240)
        } catch (failure: IllegalArgumentException) { throw MemoryStorageException(MemoryFailure.InvalidEntry, failure) }
    }

    private suspend fun write(store: MemoryStore) {
        validateStore(store)
        val root = JSONObject().put("version", MemoryPolicy.SCHEMA)
            .put("entries", JSONArray().apply { store.entries.forEach { put(encodeEntry(it)) } })
            .put("settings", JSONObject().put("automaticEnabled", store.settings.automaticEnabled).put("autoApply", store.settings.autoApply))
            .put("handledProposalIds", JSONArray(store.handledProposalIds))
            .put("uses", JSONArray().apply { require(store.handledProposalIds.size <= 512 && store.handledProposalIds.all { it.length in 1..80 })
            store.uses.forEach { record ->
                put(JSONObject().put("id", record.id).put("memoryId", record.memoryId).put("title", record.title)
                    .put("conversationId", record.conversationId).put("taskId", record.taskId)
                    .put("workspaceId", record.workspaceId ?: JSONObject.NULL).put("usedAt", record.usedAt))
            } })
            .put("activity", JSONObject().put("phase", store.activity.phase.name).put("queued", store.activity.queued)
                .put("lastRunAt", store.activity.lastRunAt ?: JSONObject.NULL).put("inputTokens", store.activity.inputTokens)
                .put("outputTokens", store.activity.outputTokens).put("proposed", store.activity.proposed)
                .put("error", store.activity.error ?: JSONObject.NULL).put("usageReported", store.activity.usageReported))
        val encoded = root.toString().toByteArray(Charsets.UTF_8)
        if (encoded.size > MemoryPolicy.MAX_FILE_BYTES) throw MemoryStorageException(MemoryFailure.Capacity)
        currentCoroutineContext().ensureActive()
        if (!directory.exists() && !directory.mkdirs()) throw MemoryStorageException(MemoryFailure.ReadWrite)
        val output = try { file.startWrite() } catch (failure: java.io.IOException) { throw MemoryStorageException(MemoryFailure.ReadWrite, failure) }
        try {
            output.write(encoded)
            currentCoroutineContext().ensureActive()
            file.finishWrite(output)
        } catch (failure: Throwable) {
            file.failWrite(output)
            if (failure is java.io.IOException) throw MemoryStorageException(MemoryFailure.ReadWrite, failure)
            throw failure
        }
    }

    private fun encodeEntry(e: AgentMemory): JSONObject = JSONObject().put("id", e.id).put("title", e.title)
        .put("content", e.content).put("source", e.source).put("createdAt", e.createdAt).put("updatedAt", e.updatedAt)
        .put("enabled", e.enabled).put("outdated", e.outdated).put("core", e.core).put("pending", e.pending).put("category", e.category.name)
        .put("workspaceId", e.workspaceId ?: JSONObject.NULL).put("aliases", JSONArray(e.aliases)).put("revision", e.version)
        .put("operation", e.operation.name).put("targetId", e.targetId ?: JSONObject.NULL)
        .put("expectedVersion", e.expectedVersion ?: JSONObject.NULL).put("relatedIds", JSONArray(e.relatedIds))
        .put("targetVersions", JSONObject(e.targetVersions)).put("conflict", e.conflict)
        .put("evidence", e.evidence).put("rationale", e.rationale)

    private fun decode(bytes: ByteArray, expectedSchema: Int): MemoryStore = try {
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val root = JSONObject(text)
        require(root.get("version") is Int)
        if (root.getInt("version") != expectedSchema) throw MemoryStorageException(MemoryFailure.UnsupportedVersion)
        val entries = root.getJSONArray("entries")
        require(entries.length() <= MemoryPolicy.MAX_ENTRIES)
        val decoded = List(entries.length()) { index ->
            val e = entries.getJSONObject(index)
            listOf("id", "title", "content", "source").forEach { require(e.get(it) is String) }
            listOf("enabled", "core", "pending").forEach { require(e.get(it) is Boolean) }
            listOf("createdAt", "updatedAt").forEach { require(e.get(it) is Int || e.get(it) is Long) }
            AgentMemory(e.getString("id"), e.getString("title"), e.getString("content"), e.getString("source"),
                e.getLong("createdAt"), e.getLong("updatedAt"), e.getBoolean("enabled"), e.getBoolean("core"), e.getBoolean("pending"),
                category = if (expectedSchema == 1) MemoryCategory.Preference else MemoryCategory.valueOf(e.getString("category")),
                workspaceId = if (expectedSchema == 1) null else e.nullableString("workspaceId"), aliases = if (expectedSchema == 1) emptyList() else e.optJSONArray("aliases").strings(),
                version = if (expectedSchema == 1) "1" else e.getString("revision"),
                operation = if (expectedSchema == 1) MemoryOperation.Create else MemoryOperation.valueOf(e.getString("operation")),
                targetId = if (expectedSchema == 1) null else e.nullableString("targetId"), expectedVersion = if (expectedSchema == 1) null else e.nullableString("expectedVersion"),
                relatedIds = if (expectedSchema == 1) emptyList() else e.optJSONArray("relatedIds").strings(), targetVersions = if (expectedSchema == 1) emptyMap() else e.optJSONObject("targetVersions")?.let { versions ->
                    versions.keys().asSequence().associateWith { key -> versions.getString(key) }
                }.orEmpty(), conflict = if (expectedSchema == 1) false else e.getBoolean("conflict"),
                evidence = if (expectedSchema == 1) "" else e.optString("evidence", ""),
                rationale = if (expectedSchema == 1) "" else e.optString("rationale", ""),
                outdated = expectedSchema != 1 && e.has("outdated") && (e.get("outdated") as? Boolean ?: throw IllegalArgumentException()))
        }
        val settings = if (expectedSchema == 1) MemorySettings() else root.getJSONObject("settings").let {
            require(it.get("automaticEnabled") is Boolean && it.get("autoApply") is Boolean)
            MemorySettings(it.getBoolean("automaticEnabled"), it.getBoolean("autoApply"))
        }
        val uses = (if (expectedSchema == 1) null else root.optJSONArray("uses"))?.let { values ->
            require(values.length() <= MemoryPolicy.MAX_USES)
            List(values.length()) { i -> values.getJSONObject(i).let {
                MemoryUseRecord(it.getString("id"), it.getString("memoryId"), it.getString("title"),
                    it.getString("conversationId"), it.getString("taskId"), it.nullableString("workspaceId"), it.getLong("usedAt"))
            } }
        }.orEmpty()
        val activity = (if (expectedSchema == 1) null else root.optJSONObject("activity"))?.let {
            MemoryActivity(MemoryActivityPhase.valueOf(it.getString("phase")), it.getInt("queued"),
                if (it.isNull("lastRunAt")) null else it.getLong("lastRunAt"), it.getLong("inputTokens"),
                it.getLong("outputTokens"), it.getInt("proposed"), it.nullableString("error"), it.optBoolean("usageReported", false))
        } ?: MemoryActivity()
        MemoryStore(decoded, settings, uses, activity, (if (expectedSchema == 1) null else root.optJSONArray("handledProposalIds")).let { array ->
            if (array == null) emptyList() else { require(array.length() <= 512); List(array.length()) { array.getString(it) } }
        }).also(::validateStore)
    } catch (failure: MemoryStorageException) {
        if (failure.failure == MemoryFailure.InvalidEntry || failure.failure == MemoryFailure.Capacity)
            throw MemoryStorageException(MemoryFailure.Corrupt, failure)
        throw failure
    } catch (failure: org.json.JSONException) { throw MemoryStorageException(MemoryFailure.Corrupt, failure) }
    catch (failure: IllegalArgumentException) { throw MemoryStorageException(MemoryFailure.Corrupt, failure) }
    catch (failure: java.nio.charset.CharacterCodingException) { throw MemoryStorageException(MemoryFailure.Corrupt, failure) }

    private fun JSONObject.nullableString(key: String): String? = if (!has(key) || isNull(key)) null else {
        require(get(key) is String); getString(key)
    }
    private fun JSONArray?.strings(): List<String> = this?.let { array ->
        require(array.length() <= 32)
        List(array.length()) { index -> require(array.get(index) is String); array.getString(index) }
    }.orEmpty()
    private companion object { val lock = Mutex() }
}
