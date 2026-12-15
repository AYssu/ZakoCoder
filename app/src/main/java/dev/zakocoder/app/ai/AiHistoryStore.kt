package dev.zakocoder.app.ai

import android.content.Context
import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonToken
import dev.zakocoder.app.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

/** Blocking storage boundary. Call only on IO; no provider settings or authorization grants enter this store.
 * Operations are replaceable for isolated storage faults; the owning controller serializes access.
 */
open class AiHistoryStore(private val directory: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "ai-history-v1"))
    internal val checkpointDirectory get() = File(directory.parentFile, directory.name + "-checkpoints")
    private val metadata = mutableMapOf<String, List<AiConversation>>()
    data class Loaded(val state: AiState?, val conversations: List<AiConversation>)
    private fun project(id: String): File {
        require(id.length in 1..200)
        val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(directory, hash)
    }
    private fun session(id: String): String { require(UUID.fromString(id).toString() == id); return "$id.json" }
    private fun read(file: File): JSONObject {
        val bytes = AtomicFile(file).openRead().use { input -> java.io.ByteArrayOutputStream().use { output ->
            val buffer = ByteArray(8192)
            while (true) { val count = input.read(buffer); if (count < 0) break; output.write(buffer, 0, count); require(output.size() <= 64 * 1024 * 1024) }
            output.toByteArray()
        } }
        require(bytes.size <= 64 * 1024 * 1024)
        return JSONObject(bytes.toString(Charsets.UTF_8)).also { json ->
            val version = json.opt("schemaVersion")
            require(version is Int)
            if (version != 1) throw AiHistoryReadFailure(AiHistoryProblem(null, AiHistoryProblem.Reason.Unsupported))
        }
    }
    private fun write(file: File, json: JSONObject) {
        require(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val bytes = json.toString().toByteArray(); if (bytes.size > 64 * 1024 * 1024) throw AiTransportException(kind = AiFailure.LocalResourceLimit, diagnostic = "local_history_64mib_limit")
        val atomic = AtomicFile(file); val output = atomic.startWrite()
        try { output.write(bytes); atomic.finishWrite(output) } catch (error: Exception) { atomic.failWrite(output); throw error }
    }
    private fun <T> checkedRecord(file: File, block: () -> T): T {
        val conversation = file.name.removeSuffix(".json").takeIf { name ->
            runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false)
        }
        try { return block() }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: AiHistoryReadFailure) { throw AiHistoryReadFailure(error.problem.copy(conversationId = conversation)) }
        catch (_: org.json.JSONException) { throw AiHistoryReadFailure(AiHistoryProblem(conversation, AiHistoryProblem.Reason.Corrupt)) }
        catch (_: IllegalArgumentException) { throw AiHistoryReadFailure(AiHistoryProblem(conversation, AiHistoryProblem.Reason.Corrupt)) }
        catch (_: IllegalStateException) { throw AiHistoryReadFailure(AiHistoryProblem(conversation, AiHistoryProblem.Reason.Corrupt)) }
        // IO and permission failures deliberately keep their original classification: they are not proof of corrupt data.
    }
    private fun records(id: String): List<Pair<File, JSONObject>> {
        val directory = project(id)
        val entries = if (!directory.exists()) emptyArray() else directory.listFiles() ?: throw java.io.IOException("history_directory_unreadable")
        val files = entries.mapNotNull { file ->
            val name = file.name.removeSuffix(".bak")
            if (name != "selected.json" && name.endsWith(".json")) File(file.parentFile, name) else null
        }.distinctBy { it.name }
        // Older versions wrote up to 20 empty placeholders. Leave the files untouched,
        // but don't let them take up the 20 slots reserved for actual conversations.
        require(files.size <= 40)
        return files.mapNotNull { file -> checkedRecord(file) {
            session(file.nameWithoutExtension)
            val item = read(file).also { require(it.getString("id") == file.nameWithoutExtension) }
            if (item.isLegacyPlaceholder()) null else file to item
        } }.also { require(it.size <= 20) }
    }

    private fun JSONObject.isLegacyPlaceholder(): Boolean {
        if (has("retainedDraft") || optInt("turn", -1) != 0 || optString("title").isNotBlank() ||
            optJSONArray("timeline")?.length() != 0 || !optBoolean("skillsInitialized")) return false
        // Validate before hiding: broken records must still reach the recovery flow.
        val draft = decode(this)
        return draft.phase == AiPhase.Idle && !draft.interrupted && draft.fileAttachments.isEmpty() &&
            draft.contextTurns.isEmpty() && draft.contextSummary.isBlank() && draft.events.isEmpty() &&
            draft.otherReplies.isEmpty() && draft.questions.isEmpty() && draft.queuedMessages.isEmpty() &&
            draft.recoveryNotes.isEmpty() && draft.requests.isEmpty() && draft.checkpointId == null &&
            !draft.planningMode && !draft.autoVerify && draft.automaticDelegation && draft.agentRoutes.isEmpty()
    }
    private fun summaries(records: List<Pair<File, JSONObject>>) = records.map { (_, item) ->
        checkedRecord(File(session(item.getString("id")))) {
            AiConversation(item.getString("id"), item.getString("title").take(80), item.getLong("updated"), item.getInt("turn"))
        }
    }.sortedByDescending { it.updated }
    /** Read-only drawer summaries; never changes the selected conversation. */
    open fun listConversations(projectId: String): List<AiConversation> = summaries(records(projectId))

    /** Streaming projection: provider replay/context fields never enter the search document. */
    private fun readSearchRecord(file: File, checkCancelled: () -> Unit, bodiesOnly: Boolean = false): JSONObject {
        var bytes = 0L
        var displayChars = 0L
        val input = object : java.io.FilterInputStream(AtomicFile(file).openRead()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                checkCancelled()
                val count = super.read(buffer, offset, minOf(length, 8192))
                if (count > 0) bytes += count
                require(bytes <= 64L * 1024 * 1024)
                return count
            }
            override fun read(): Int {
                checkCancelled()
                val value = super.read()
                if (value >= 0) bytes++
                require(bytes <= 64L * 1024 * 1024)
                return value
            }
        }
        return JsonReader(java.io.InputStreamReader(input, Charsets.UTF_8)).use { reader ->
            fun scalar(): Any = when (reader.peek()) {
                JsonToken.STRING -> reader.nextString().also {
                    require(it.length <= 512000)
                    displayChars += it.length
                    require(displayChars <= 2L * 1024 * 1024)
                }
                JsonToken.NUMBER -> reader.nextString().toLong().let { if (it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) it.toInt() else it }
                JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
                else -> throw IllegalArgumentException("invalid_search_field")
            }
            fun entries(fields: Set<String>, limit: Int): JSONArray {
                val result = JSONArray()
                reader.beginArray()
                while (reader.hasNext()) {
                    checkCancelled()
                    require(result.length() < limit)
                    val entry = JSONObject()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        checkCancelled()
                        val key = reader.nextName()
                        if (key in fields) entry.put(key, scalar()) else reader.skipValue()
                    }
                    reader.endObject()
                    result.put(entry)
                }
                reader.endArray()
                return result
            }
            val result = JSONObject()
            reader.beginObject()
            while (reader.hasNext()) {
                checkCancelled()
                when (val key = reader.nextName()) {
                    "schemaVersion", "id", "title", "updated", "error", "ownerProjectId" -> result.put(key, scalar())
                    "timeline" -> result.put(key, entries(if (bodiesOnly) setOf("id", "text", "tool", "role", "inputLength")
                        else setOf("id", "text", "tool", "role", "turn", "reasoning"), 512))
                    "events" -> if (bodiesOnly) reader.skipValue() else result.put(key, entries(setOf("id", "output", "turn"), 64))
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT && result.opt("schemaVersion") == 1)
            checkCancelled()
            result
        }
    }

    /** Project only visible messages, never request bodies, referenced files or reasoning. */
    internal fun semanticCandidates(projects: List<String>, exclude: String?, query: String = "", check: () -> Unit): AiConversationSearchResult {
        val passage = dev.zakocoder.app.memory.LocalSemanticRecall.PassageQuery(query)
        val rows = java.util.PriorityQueue<AiConversationSearchHit>(compareBy<AiConversationSearchHit> { it.sourceRange != null }.thenBy { it.updated })
        var bytes = 0L; var skipped = 0; var scanned = 0; var partial = projects.size > 1024
        for (projectId in projects.distinct().take(1024)) {
            check()
            val directory = project(projectId)
            if (!directory.exists()) continue
            if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) { skipped++; continue }
            val files = directory.listFiles()
            if (files == null || files.size > 64) { skipped++; continue }
            for (name in files.map { it.name.removeSuffix(".bak") }.distinct()) {
                check()
                if (!name.endsWith(".json") || name == "selected.json" || name == "$exclude.json") continue
                try {
                    val file = File(directory, session(name.removeSuffix(".json")))
                    val backup = File(directory, "$name.bak")
                    require(!Files.isSymbolicLink(file.toPath()) && !Files.isSymbolicLink(backup.toPath()))
                    val size = (if (backup.exists()) backup else file).length()
                    require(size in 1..64L * 1024 * 1024)
                    if (bytes + size > AiConversationSearch.MAX_SCAN_BYTES) { partial = true; continue }
                    bytes += size
                    val json = readSearchRecord(file, check, bodiesOnly = true)
                    require(json.getString("id") == file.nameWithoutExtension)
                    if (exclude != null && json.optString("ownerProjectId", projectId) != projectId) continue
                    val entries = json.getJSONArray("timeline")
                    val title = json.getString("title").take(80)
                    val updated = json.getLong("updated")
                    val pending = mutableListOf<AiConversationSearchHit>()
                    for (i in entries.length() - 1 downTo 0) {
                        check()
                        if (pending.size == 64) { partial = true; break }
                        val e = entries.getJSONObject(i)
                        val kind = when (e.getString("role")) {
                            "User" -> AiConversationSearchKind.User
                            "Assistant" -> AiConversationSearchKind.Assistant
                            else -> continue
                        }
                        if (!e.isNull("tool")) continue
                        val body = e.getString("text")
                        val text = if (kind == AiConversationSearchKind.User) body.take(e.optInt("inputLength", body.substringBefore("\n\n[Referenced ").length).coerceIn(0, body.length)) else body
                        if (text.isBlank() || dev.zakocoder.app.memory.MemoryPolicy.containsSensitive(text) ||
                            dev.zakocoder.app.memory.MemoryPolicy.containsSensitive(title)) continue
                        val hit = AiConversationSearchHit(projectId, file.nameWithoutExtension, e.getString("id").take(100),
                            title, updated, kind, "", -1, -1)
                        val match = if (text.length > 300) passage.locate(text, check) else null
                        if (match != null) pending += hit.passage(text, match)
                        else {
                            if (text.length > 1800) partial = true
                            pending += hit.copy(snippet = if (text.length > 1800) text.take(900) + " … " + text.takeLast(900) else text)
                        }
                    }
                    for (row in pending) { rows.add(row); if (rows.size > 1024) { rows.poll(); partial = true } }
                    scanned++
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { skipped++ }
            }
        }
        return AiConversationSearchResult(rows.sortedByDescending { it.updated }, scanned, skipped, partial || skipped > 0)
    }

    /** Blocking, read-only full transcript search. The controller holds its history mutex on IO.
     * Read one record at a time, including old v1 records without decoding their model protocol.
     * No independent index survives record deletion; no selected-conversation pointer is written.
     */
    open fun searchConversations(projectIds: List<String>, source: String, limit: Int = AiConversationSearch.DEFAULT_LIMIT,
                                checkCancelled: () -> Unit = {}): AiConversationSearchResult {
        require(limit in 1..200)
        val query = AiConversationSearch.query(source)
        if (query.isEmpty()) return AiConversationSearchResult()
        val hits = mutableListOf<AiConversationSearchHit>()
        var scanned = 0
        var unreadable = 0
        var scannedBytes = 0L
        var partial = projectIds.distinct().size > 1024
        val newest = compareByDescending<AiConversationSearchHit> { it.updated }
            .thenBy { it.projectId }.thenBy { it.conversationId }.thenBy { it.entryId }.thenBy { it.kind.ordinal }
        fun accept(hit: AiConversationSearchHit?) {
            if (hit == null) return
            hits += hit
            if (hits.size > limit) { hits.sortWith(newest); hits.removeAt(hits.lastIndex); partial = true }
        }
        for (projectId in projectIds.distinct().take(1024)) {
            checkCancelled()
            val files = try {
                val root = project(projectId)
                if (!root.exists()) continue
                require(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
                val entries = root.listFiles() ?: throw java.io.IOException("history_directory_unreadable")
                require(entries.size <= 64)
                entries.mapNotNull { file ->
                    val name = file.name.removeSuffix(".bak")
                    if (name != "selected.json" && name.endsWith(".json")) File(root, name) else null
                }.distinctBy { it.name }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { unreadable++; continue }
            for (file in files) {
                checkCancelled()
                try {
                    session(file.nameWithoutExtension)
                    require(!Files.isSymbolicLink(file.toPath()) && !Files.isSymbolicLink(File(file.path + ".bak").toPath()))
                    val actual = File(file.path + ".bak").takeIf { it.exists() } ?: file
                    val bytes = actual.length()
                    require(bytes in 1..(64L * 1024 * 1024))
                    if (scannedBytes + bytes > AiConversationSearch.MAX_SCAN_BYTES) { partial = true; continue }
                    scannedBytes += bytes
                    val json = readSearchRecord(file, checkCancelled)
                    require(json.getString("id") == file.nameWithoutExtension)
                    val conversation = json.getString("id")
                    val title = json.getString("title").take(80)
                    val updated = json.getLong("updated")
                    val entries = json.getJSONArray("timeline")
                    require(entries.length() <= 512)
                    val anchors = mutableMapOf<String, String>()
                    val turnAnchors = mutableMapOf<Int, String>()
                    val pending = mutableListOf<AiConversationSearchHit>()
                    fun match(id: String, kind: AiConversationSearchKind, text: String) {
                        require(text.length <= 512000)
                        AiConversationSearch.hit(projectId, conversation, id, title, updated, kind, text, query)?.let(pending::add)
                    }
                    var first = ""
                    var last = ""
                    for (index in 0 until entries.length()) {
                        checkCancelled()
                        val entry = entries.getJSONObject(index)
                        val id = entry.getString("id").also { require(it.length in 1..100) }
                        if (first.isEmpty()) first = id
                        last = id
                        turnAnchors[entry.optInt("turn")] = id
                        if (!entry.isNull("tool")) anchors[entry.getString("tool")] = id
                        val role = AiRole.valueOf(entry.getString("role"))
                        match(id, when (role) {
                            AiRole.User -> AiConversationSearchKind.User
                            AiRole.Assistant -> AiConversationSearchKind.Assistant
                            AiRole.Notice -> AiConversationSearchKind.Error
                        }, entry.getString("text"))
                        if (role == AiRole.Assistant) match(id, AiConversationSearchKind.Reasoning, entry.optString("reasoning"))
                    }
                    val events = json.optJSONArray("events") ?: JSONArray()
                    require(events.length() <= 64)
                    for (index in 0 until events.length()) {
                        checkCancelled()
                        val event = events.getJSONObject(index)
                        val id = event.getString("id")
                        match(anchors[id] ?: turnAnchors[event.optInt("turn")] ?: last,
                            AiConversationSearchKind.Tool, event.optString("output"))
                    }
                    match(last, AiConversationSearchKind.Error, json.optString("error"))
                    if (pending.isEmpty()) match(first, AiConversationSearchKind.Title, title)
                    pending.distinctBy { Triple(it.entryId, it.kind, it.snippet) }.forEach(::accept)
                    scanned++
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { unreadable++ }
            }
        }
        checkCancelled()
        return AiConversationSearchResult(hits.sortedWith(newest), scanned, unreadable, partial || unreadable > 0)
    }

    open fun load(projectId: String, conversation: String? = null): Loaded {
        val records = records(projectId)
        val pointer = File(project(projectId), "selected.json")
        val selected = conversation ?: if (pointer.exists() || File(pointer.path + ".bak").exists()) checkedRecord(pointer) { read(pointer).getString("id") } else null
        val list = summaries(records)
        val json = records.find { it.second.getString("id") == selected }?.second ?: records.find { it.second.getString("id") == list.firstOrNull()?.id }?.second
        metadata[projectId] = list
        return Loaded(json?.let { checkedRecord(File(session(it.getString("id")))) { decodeForOwner(it, projectId) } }, list)
    }
    open fun save(projectId: String, state: AiState): List<AiConversation> {
        val records = metadata[projectId] ?: summaries(records(projectId))
        require(records.size < 20 || records.any { it.id == state.conversationId })
        val json = encode(state).put("ownerProjectId", projectId)
        // New zero-turn saves are deliberate (e.g. a named draft, preferences, or explicit fork).
        if (state.turn == 0) json.put("retainedDraft", true)
        write(File(project(projectId), session(state.conversationId)), json)
        write(File(project(projectId), "selected.json"), JSONObject().put("schemaVersion", 1).put("id", state.conversationId))
        return (records.filterNot { it.id == state.conversationId } + AiConversation(state.conversationId, json.getString("title"), json.getLong("updated"), state.turn))
            .sortedByDescending { it.updated }.also { metadata[projectId] = it }
    }
    /** Move only the transcript. One same-filesystem rename is the ownership commit;
     * stale selected pointers are harmless because load falls back to a retained record.
     * Never request ATOMIC_MOVE: that option may replace an existing destination.
     */
    open fun move(source: String, conversation: String, destination: String) {
        require(source != destination)
        val file = File(project(source), session(conversation))
        val json = checkedRecord(file) { read(file).also { require(it.getString("id") == conversation) } }
        val state = decodeForOwner(json, source)
        require(!state.active && state.questionContinuation == null && state.queuedMessages.none { it.status == AiQueuedStatus.Pending })
        val target = File(project(destination), session(conversation))
        val destinationRecords = listConversations(destination)
        require(destinationRecords.size < 20 && destinationRecords.none { it.id == conversation })
        // Tag legacy records before relocating. Failure at this step changes metadata only.
        if (!json.has("ownerProjectId")) write(file, json.put("ownerProjectId", source))
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
        Files.move(file.toPath(), target.toPath())
        metadata.remove(source)
        metadata.remove(destination)
    }

    private fun decodeForOwner(json: JSONObject, projectId: String): AiState {
        val state = decode(json)
        val origin = json.optString("ownerProjectId")
        if (origin.isEmpty() || origin == projectId) return state
        return state.afterMove().copy(otherReplies = state.otherReplies.map { it.afterMove() })
    }

    private fun AiState.afterMove(): AiState {
        val state = this
        // Chat history and attachments travel; grants, old-root rollback and pending work don't.
        return state.copy(resumePoint = null, autoVerify = false, agentRoutes = emptyMap(), checkpointId = null, replyCheckpoints = emptyMap(), changes = emptyList(), commandChanges = emptyList(),
            references = emptyList(), queuedMessages = emptyList(), questionContinuation = null,
            taskRecovery = "", recoveryNotes = (state.recoveryNotes + "This conversation was moved to another work directory. Previous tool outputs describe the previous directory. Inspect current files before acting; old rollback checkpoints and permissions do not transfer.").takeLast(4))
    }

    open fun select(projectId: String, conversation: String) {
        val file = File(project(projectId), session(conversation))
        require(file.exists() || File(file.path + ".bak").exists())
        write(File(project(projectId), "selected.json"), JSONObject().put("schemaVersion", 1).put("id", conversation))
    }
    open fun delete(projectId: String, conversation: String) {
        AtomicFile(File(project(projectId), session(conversation))).delete()
        metadata.remove(projectId)
    }
    /** Explicit destructive recovery is restricted to one still-unreadable canonical UUID record. */
    open fun deleteUnreadable(projectId: String, problem: AiHistoryProblem) {
        val conversation = requireNotNull(problem.conversationId)
        val file = File(project(projectId), session(conversation))
        var confirmed = false
        try {
            checkedRecord(file) {
                val json = read(file)
                require(json.getString("id") == conversation)
                summaries(listOf(file to json))
                decode(json)
            }
        } catch (error: AiHistoryReadFailure) {
            require(error.problem == problem)
            confirmed = true
        }
        check(confirmed) { "history_record_changed" }
        // AtomicFile removes only this exact base/backup/new record, never a project directory.
        delete(projectId, conversation)
        if (listOf(file, File(file.path + ".bak"), File(file.path + ".new")).any { Files.exists(it.toPath(), NOFOLLOW_LINKS) })
            throw java.io.IOException("history_record_delete_failed")
    }

    open fun deleteProject(projectId: String) { metadata.remove(projectId); check(!project(projectId).exists() || project(projectId).deleteRecursively()) }

    /** Blocking fail-closed scan. The owner must hold its history mutex through scan and pruning.
     * Read every physical committed/recovery JSON conservatively: a backup can still own pixels.
     * No partial reference set is returned on corruption, links, unknown layout or resource limits.
     */
    fun imageReferences(): Set<String> {
        val attributes = try { Files.readAttributes(directory.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { return emptySet() }
        require(attributes.isDirectory && !attributes.isSymbolicLink)
        val projects = requireNotNull(directory.listFiles())
        require(projects.size <= 1024)
        val references = linkedSetOf<String>()
        var bytes = 0L
        var files = 0
        projects.forEach { root ->
            require(root.name.matches(Regex("[a-f0-9]{64}")) && Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
            val entries = requireNotNull(root.listFiles())
            require(entries.size <= 64)
            entries.forEach { file ->
                require(++files <= 8192 && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
                val name = file.name.removeSuffix(".bak").removeSuffix(".new")
                require(file.name in setOf(name, "$name.bak", "$name.new"))
                require(name == "selected.json" || (name.endsWith(".json") && AiImages.validId(name.removeSuffix(".json"))))
                val size = Files.size(file.toPath())
                require(size in 1..(64L * 1024 * 1024))
                bytes += size
                require(bytes <= 256L * 1024 * 1024)
                val json = Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= 64 * 1024 * 1024)
                        output.write(buffer, 0, count)
                    }
                    require(output.size().toLong() == size)
                    JSONObject(output.toString(Charsets.UTF_8.name()))
                }
                require(json.getInt("schemaVersion") == 1 && AiImages.validId(json.getString("id")))
                if (name != "selected.json") {
                    require(json.getString("id") == name.removeSuffix(".json"))
                    val selected = decode(json)
                    for (state in selected.otherReplies + selected) {
                        state.timeline.forEach { entry -> references += entry.images.map { it.id } }
                        state.questionContinuation?.let { pending ->
                            val pendingMessages = JSONArray(pending.messages)
                            repeat(pendingMessages.length()) { index ->
                                val message = pendingMessages.getJSONObject(index)
                                if (message.has("zako_images")) {
                                    require(message.getString("role") == "user")
                                    references += decodeAiImages(message.getJSONArray("zako_images")).map { it.id }
                                }
                            }
                        }
                        for (turn in state.contextTurns) {
                            val messages = JSONArray(turn)
                            for (messageIndex in 0 until messages.length()) {
                                val message = messages.getJSONObject(messageIndex)
                                if (message.has("zako_images")) {
                                    require(message.getString("role") == "user")
                                    references += decodeAiImages(message.getJSONArray("zako_images")).map { it.id }
                                }
                            }
                        }
                    }
                }
            }
        }
        return references
    }
    /** Complete, fail-closed attachment ownership scan. Backup/new records may still own files.
     * The controller holds its history mutex until collection finishes; failed scans never prune.
     */
    fun fileAttachmentReferences(): Set<String> {
        val attributes = try { Files.readAttributes(directory.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { return emptySet() }
        require(attributes.isDirectory && !attributes.isSymbolicLink)
        val projects = requireNotNull(directory.listFiles())
        require(projects.size <= 1024)
        val references = linkedSetOf<String>()
        var bytes = 0L
        var files = 0
        projects.forEach { root ->
            require(root.name.matches(Regex("[a-f0-9]{64}")) && Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
            val entries = requireNotNull(root.listFiles())
            require(entries.size <= 64)
            entries.forEach { file ->
                require(++files <= 8192 && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
                val name = file.name.removeSuffix(".bak").removeSuffix(".new")
                require(file.name in setOf(name, "$name.bak", "$name.new"))
                require(name == "selected.json" || (name.endsWith(".json") && AiFileAttachments.validId(name.removeSuffix(".json"))))
                val size = Files.size(file.toPath())
                require(size in 1..(64L * 1024 * 1024))
                bytes += size
                require(bytes <= 256L * 1024 * 1024)
                val json = Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= 64 * 1024 * 1024)
                        output.write(buffer, 0, count)
                    }
                    require(output.size().toLong() == size)
                    JSONObject(output.toString(Charsets.UTF_8.name()))
                }
                require(json.opt("schemaVersion") == 1 && AiFileAttachments.validId(json.getString("id")))
                if (name != "selected.json") {
                    require(json.getString("id") == name.removeSuffix(".json"))
                    val selected = decode(json)
                    for (state in selected.otherReplies + selected) {
                        references += state.fileAttachments.map { it.id }
                        state.timeline.forEach { entry -> references += entry.inputReferences.mapNotNull { it.attachment?.id } }
                    }
                }
            }
        }
        return references
    }

    private val sources = listOf(R.string.ai_permission_default_rule, R.string.ai_permission_tool_rule,
        R.string.ai_permission_task_rule, R.string.ai_permission_rejected_rule, R.string.ai_permission_once_rule,
        R.string.ai_permission_yolo_rule, R.string.ai_edit_inherited_permission, R.string.ai_permission_mode_rule)
    private fun encode(state: AiState): JSONObject = encodeLeaf(state).apply {
        if (state.otherReplies.isNotEmpty()) put("otherReplies", JSONArray(state.otherReplies.map { leaf ->
            require(leaf.conversationId == state.conversationId && leaf.otherReplies.isEmpty() && !leaf.active)
            encodeLeaf(leaf)
        }))
    }

    private fun encodeLeaf(state: AiState): JSONObject = JSONObject().put("schemaVersion", 1).put("id", state.conversationId)
        .put("replyPath", JSONObject(state.replyPath.mapKeys { it.key.toString() }))
        .put("replyCheckpoints", state.replyCheckpoints?.let { map -> JSONObject(map.mapKeys { it.key.toString() }) })
        .put("contextTurnNumbers", JSONArray(state.contextTurnNumbers)).put("summaryThrough", state.summaryThrough)
        .put("title", (state.conversations.firstOrNull { it.id == state.conversationId }?.title?.takeIf { it.isNotBlank() } ?: state.timeline.firstOrNull { it.role == AiRole.User }?.text)?.replace('\n', ' ')?.take(80).orEmpty())
        .put("checkpointId", state.checkpointId).put("updated", System.currentTimeMillis()).put("turn", state.turn).put("active", state.active)
        .put("turnTimings", JSONArray(state.turnTimings.map { JSONObject().put("turn", it.turn).put("started", it.started).put("finished", it.finished) }))
        .put("turnStatistics", JSONArray(state.retainedTurnStatistics(seal = !state.active && state.questionContinuation == null).map { it.toJson() }))
        .put("phase", state.phase.name).put("trimmed", state.historyTrimmed)
        .put("round", state.round).put("toolCount", state.toolCount)
        .put("automaticDelegation", state.automaticDelegation)
        .put("autoVerify", state.autoVerify).put("resumePoint", state.resumePoint?.encode())
        .put("agentRecords", AiAgentRecords.encode(state.agentRecords))
        .put("agentRoutes", AiAgentRecords.encodeRoutes(state.agentRoutes))
        .put("planningMode", state.planningMode)
        .put("taskUsage", JSONObject().put("requests", state.taskUsage.requests).put("tools", state.taskUsage.tools)
            .put("tokens", state.taskUsage.tokens).put("estimatedRequests", state.taskUsage.estimatedRequests).put("elapsedMs", state.taskUsage.elapsedMs))
        .put("fileAttachments", JSONArray(state.fileAttachments.map(::encodeFileAttachment)))
        .put("fileDraftIds", JSONArray(state.fileDraftIds))
        .put("queuedMessages", AiTaskQueue.encode(state.queuedMessages))
        .put("questions", JSONArray(state.questions.map { it.encode() }))
        .put("questionContinuation", state.questionContinuation?.encode())
        .put("plan", JSONArray(state.plan.map { JSONObject().put("title", it.title).put("status", it.status) }))
        .put("timeline", JSONArray(state.timeline.map { JSONObject().put("id", it.id).put("text", it.text).put("tool", it.toolId)
            .put("role", it.role.name).put("turn", it.turn).put("reasoning", it.reasoning).put("reasoningTruncated", it.reasoningTruncated).put("images", JSONArray(it.images.map(::encodeAiImage)))
            .put("inputLength", it.inputLength).put("inputReferences", JSONArray(it.inputReferences.map(::encodeRetryReference))) }))
        .put("events", JSONArray(state.events.map { e -> JSONObject().put("id", e.id).put("call", e.callId).put("name", e.name)
            .put("input", e.input).put("reason", e.reason).put("target", e.target).put("status", e.status.name)
            .put("turn", e.turn).put("permission", e.permission.name).put("source", sources.indexOf(e.permissionSource))
            .put("preview", e.preview).put("output", e.output).put("truncated", e.truncated).put("exit", e.exitCode)
            .put("duration", if (e.started != null && e.finished != null) (e.finished - e.started).coerceAtLeast(0) else JSONObject.NULL) }))
        .put("context", JSONArray(state.contextTurns.map { JSONArray(it) }))
        .put("commandChanges", JSONArray(state.commandChanges.map { it.encode() })).put("commandReviewLimited", state.commandReviewLimited)
        .put("requests", JSONArray(state.requests.map { it.encode() })).put("recovery", JSONArray(state.recoveryNotes))
        .put("skillsInitialized", state.skillsInitialized).put("skillOnDemand", state.skillOnDemand)
        .put("estimatedContextTokens", state.estimatedContextTokens).put("contextWindowTokens", state.contextWindowTokens).put("contextOutputReserveTokens", state.contextOutputReserveTokens)
        .put("contextSummary", state.contextSummary).put("contextCompactions", state.contextCompactions).put("contextChars", state.contextChars)
        .put("taskRecovery", state.taskRecovery).put("taskPrompt", state.taskPrompt).put("enabledSkills", JSONArray(state.enabledSkills))
        .put("taskDiagnostic", state.taskDiagnostic.take(2048)).put("error", state.error.take(500)).put("failureKind", state.failureKind?.name)
        .also {
            validateTimeline(state.timeline)
            validateFileOwnership(state)
            require(state.queuedMessages.all { it.turn <= state.turn })
            validateQuestions(state.questions, state.questionContinuation, state.events, state.turn)
        }
    private fun validateTimeline(timeline: List<AiEntry>) {
        require(timeline.size <= 512 && timeline.map { it.id }.distinct().size == timeline.size)
        require(timeline.sumOf { it.text.length + it.reasoning.length } <= 512000)
        timeline.forEach {
            require(it.inputLength == null || (it.role == AiRole.User && it.inputLength in 0..minOf(16000, it.text.length)))
            require(it.role == AiRole.User || it.inputReferences.isEmpty())
            require(it.inputReferences.size <= 4 && it.inputReferences.all { ref -> ref.text.length <= 6000 })
            it.inputReferences.forEach(::validateFileReference)
            require(it.reasoning.length <= AI_REASONING_DISPLAY_LIMIT)
            require(it.role == AiRole.Assistant || (it.reasoning.isEmpty() && !it.reasoningTruncated))
            require(it.role == AiRole.User || it.images.isEmpty())
            if (it.images.isNotEmpty()) AiImages.validateBatch(it.images)
        }
    }
    private fun validateQuestions(questions: List<AiUserQuestion>, continuation: AiQuestionContinuation?, events: List<AiToolEvent>, turn: Int) {
        require(questions.size <= 64 && questions.map { it.id }.distinct().size == questions.size && questions.map { it.eventId }.distinct().size == questions.size)
        questions.forEach { it.validate(); require(it.turn <= turn) }
        continuation?.let { pending ->
            val question = questions.single { it.id == pending.questionId }
            require(question.turn == turn)
            pending.validate(question)
            require(events.single { it.id == question.eventId }.let { it.tool == AiTool.AskUser && it.callId == pending.callId })
        }
    }
    /** Explicit app-owned envelope; text contents alone can never opt into mid-turn user messages. */
    private fun steeringMessage(message: JSONObject): Boolean {
        if (!message.has("zako_steering")) return false
        require(message.opt("zako_steering") == true && message.opt("role") == "user")
        require(message.keys().asSequence().toSet() == setOf("role", "content", "zako_steering"))
        val text = message.opt("content")
        require(text is String && text.isNotBlank() && text.length <= 16000)
        return true
    }

    private fun decode(json: JSONObject): AiState {
        val selected = decodeLeaf(json)
        if (!json.has("otherReplies")) return selected
        val others = json.getJSONArray("otherReplies")
        val paths = hashSetOf(selected.replyPath)
        return selected.copy(otherReplies = List(others.length()) { index ->
            val leaf = others.getJSONObject(index)
            require(!leaf.has("otherReplies") && leaf.getString("id") == selected.conversationId && !leaf.getBoolean("active"))
            decodeLeaf(leaf).also { require(paths.add(it.replyPath)) }
        })
    }

    private fun decodeLeaf(json: JSONObject): AiState {
        // Additive v1 field: old records contain no plan; old readers ignore this field.
        val planArray = json.optJSONArray("plan") ?: JSONArray()
        require(planArray.length() <= 10)
        val plan = (0 until planArray.length()).map { index ->
            val step = planArray.getJSONObject(index)
            val title = step.getString("title"); val status = step.getString("status")
            require(title.isNotBlank() && title.length <= 200 && status in setOf("pending", "in_progress", "completed"))
            AiPlanStep(title, status)
        }
        require(plan.count { it.status == "in_progress" } <= 1)
        val entries = json.getJSONArray("timeline"); require(entries.length() <= 512)
        val timeline = (0 until entries.length()).map { index -> entries.getJSONObject(index).let {
            val role = AiRole.valueOf(it.getString("role"))
            AiEntry(it.getString("id").take(100), it.getString("text").also { text ->
                require(text.length <= if (role == AiRole.Assistant) AI_RESPONSE_TEXT_LIMIT else 64000)
            }, if (it.isNull("tool")) null else it.getString("tool").take(100), role, it.getInt("turn"),
                if (it.has("reasoning")) it.getString("reasoning") else "",
                if (it.has("reasoningTruncated")) it.getBoolean("reasoningTruncated") else false,
                if (it.has("images")) decodeAiImages(it.getJSONArray("images")) else emptyList(),
                if (it.isNull("inputLength")) null else it.getInt("inputLength"), decodeRetryReferences(if (it.has("inputReferences")) it.getJSONArray("inputReferences") else null))
        } }
        validateTimeline(timeline)
        require(json.getInt("turn") in 0..1000000)
        val questionArray = json.optJSONArray("questions") ?: JSONArray()
        require(questionArray.length() <= 64)
        val questions = (0 until questionArray.length()).map { AiUserQuestion.decode(questionArray.getJSONObject(it)) }
        val continuation = if (json.isNull("questionContinuation")) null else AiQuestionContinuation.decode(json.getJSONObject("questionContinuation"))
        val events = json.getJSONArray("events"); require(events.length() <= 64)
        val restored = (0 until events.length()).map { index -> events.getJSONObject(index).let { e ->
            val status = AiToolStatus.valueOf(e.getString("status"))
            AiToolEvent(e.getString("id"), e.getString("call"), AiTool.named(e.getString("name")), e.getString("name"),
                e.getString("input"), e.getString("reason"), e.getString("target"),
                if (status.terminal) status else if (continuation != null && questions.any { it.id == continuation.questionId && it.eventId == e.getString("id") }) AiToolStatus.Waiting else AiToolStatus.Incomplete, AiPermission.valueOf(e.getString("permission")),
                sources.getOrElse(e.getInt("source")) { R.string.ai_permission_default_rule }, e.getString("preview"), e.getString("output"),
                e.getBoolean("truncated"), if (e.isNull("exit")) null else e.getInt("exit"),
                if (e.isNull("duration")) null else 0L, if (e.isNull("duration")) null else e.getLong("duration"), e.optInt("turn", timeline.find { it.toolId == e.getString("id") }?.turn ?: 0))
        } }
        validateQuestions(questions, continuation, restored, json.getInt("turn"))
        require(restored.map { it.id }.distinct().size == restored.size)
        require(restored.sumOf { it.input.length + it.preview.length + it.output.length + it.reason.length + it.target.length } <= 512000)
        val context = json.getJSONArray("context"); require(context.length() <= AI_RETAINED_CONTEXT_TURNS)
        val turns = (0 until context.length()).map { index ->
            val turn = context.getJSONArray(index)
            require(turn.length() in 2..AI_RETAINED_TURN_MESSAGES && turn.getJSONObject(0).getString("role") == "user" && !turn.getJSONObject(0).has("zako_steering") && !turn.getJSONObject(0).has(AI_SKILL_SNAPSHOT))
            val pending = mutableSetOf<String>()
            var seenAssistant = false
            for (messageIndex in 1 until turn.length()) {
                val message = turn.getJSONObject(messageIndex)
                validatedSkillSnapshot(message)
                val steering = steeringMessage(message)
                when (message.getString("role")) {
                    "user" -> {
                        // App-generated dynamic evidence is appended only after a complete tool
                        // batch. Ordinary user turns keep the original pre-assistant ordering.
                        val stateUpdate = isContextUpdate(message) && turn.getJSONObject(messageIndex - 1).let { previous ->
                            previous.optString("role") == "tool" || steeringMessage(previous) || agentEvidence(previous)
                        }
                        require(pending.isEmpty() && (!seenAssistant || stateUpdate || steering || agentEvidence(message)))
                    }
                    "assistant" -> {
                        seenAssistant = true
                        require(pending.isEmpty())
                        val calls = message.optJSONArray("tool_calls")
                        if (calls == null || calls.length() == 0) {
                            // A late supplement may arrive after the provider's first final reply.
                            // A late local child result may also require a final synthesis.
                            require(messageIndex == turn.length() - 1 || turn.getJSONObject(messageIndex + 1).let {
                                steeringMessage(it) || agentEvidence(it)
                            })
                        }
                        else {
                            require(calls.length() <= 8 && messageIndex < turn.length() - 1)
                            repeat(calls.length()) { call -> require(pending.add(calls.getJSONObject(call).getString("id"))) }
                        }
                    }
                    "tool" -> require(pending.remove(message.getString("tool_call_id")))
                    else -> error("Invalid conversation role")
                }
            }
            require(pending.isEmpty() && turn.getJSONObject(turn.length() - 1).getString("role") == "assistant")
            turn.toString()
        }; require(turns.sumOf { it.length } <= AI_RETAINED_CONTEXT_CHARS)
        val requestArray = json.optJSONArray("requests") ?: JSONArray(); require(requestArray.length() <= 32)
        val requests = (0 until requestArray.length()).map { index -> AiRequestLog.decode(requestArray.getJSONObject(index)).let {
            if (!it.complete) it.copy(complete = true, failure = AiFailure.Interrupted) else it
        } }
        require(requests.sumOf { it.request.length + it.response.length } <= 768000)
        val recoveryArray = json.optJSONArray("recovery") ?: JSONArray(); require(recoveryArray.length() <= 4)
        val recovery = (0 until recoveryArray.length()).map { recoveryArray.getString(it).also { text -> require(text.length <= 24000) } }
        require(recovery.sumOf(String::length) <= 48000)
        val pendingRecovery = json.optString("taskRecovery"); require(pendingRecovery.length <= 24000)
        val taskPrompt = json.optString("taskPrompt"); require(taskPrompt.length <= 16000)
        val skillArray = json.optJSONArray("enabledSkills") ?: JSONArray(); require(skillArray.length() <= AiSkills.MAX_ENABLED)
        val enabledSkills = (0 until skillArray.length()).map { skillArray.getString(it).also { path ->
            require((AiBuiltinSkills.contains(path) || Regex("\\.zakocoder/skills/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)?/SKILL\\.md").matches(path)) && path.length <= 300)
        } }
        require(enabledSkills.distinct().size == enabledSkills.size && enabledSkills.count { it in AiBuiltinSkills.expressionStyles } <= 1)
        val changeArray = json.optJSONArray("commandChanges") ?: JSONArray(); require(changeArray.length() <= 32)
        val commandChanges = (0 until changeArray.length()).map { AiCommandChange.decode(changeArray.getJSONObject(it)) }
        require(commandChanges.sumOf { (it.before?.length ?: 0) + (it.after?.length ?: 0) } <= 512000)
        val summary = json.optString("contextSummary"); require(summary.length <= 12000)
        val compactions = json.optInt("contextCompactions"); require(compactions >= 0)
        val contextChars = json.optInt("contextChars"); require(contextChars >= 0)
        val checkpointId = json.optString("checkpointId").takeIf { it.isNotEmpty() && it != "null" }?.also { require(UUID.fromString(it).toString() == it) }
        val timingArray = json.optJSONArray("turnTimings") ?: JSONArray()
        require(timingArray.length() <= 512)
        val timings = (0 until timingArray.length()).map { index -> timingArray.getJSONObject(index).let {
            AiTurnTiming(it.getInt("turn"), it.getLong("started"), if (it.isNull("finished")) null else it.getLong("finished"))
        } }
        val statisticsArray = if (json.has("turnStatistics")) json.getJSONArray("turnStatistics") else JSONArray()
        require(statisticsArray.length() <= 512)
        val statistics = (0 until statisticsArray.length()).map { AiTurnStatistics.fromJson(statisticsArray.getJSONObject(it)) }
        require(statistics.map { it.turn }.distinct().size == statistics.size && statistics.all { it.turn in 0..json.getInt("turn") })
        val taskUsage = json.optJSONObject("taskUsage")?.let {
            AiTaskUsage(it.getInt("requests"), it.getInt("tools"), it.getLong("tokens"), it.getInt("estimatedRequests"), it.getLong("elapsedMs")).also { usage ->
                require(usage.requests >= 0 && usage.tools >= 0 && usage.tokens >= 0 && usage.estimatedRequests in 0..usage.requests && usage.elapsedMs >= 0)
            }
        } ?: AiTaskUsage()
        val fileAttachments = if (json.has("fileAttachments")) decodeFileAttachments(json.getJSONArray("fileAttachments")) else emptyList()
        val fileDraftIds = if (json.has("fileDraftIds")) {
            val ids = json.getJSONArray("fileDraftIds")
            require(ids.length() <= 4)
            (0 until ids.length()).map { index -> (ids.get(index) as? String ?: error("invalid_attachment_id")).also { require(AiFileAttachments.validId(it)) } }
        } else emptyList()
        val resume = AiTaskResume.decode(json.optJSONObject("resumePoint"))?.takeIf { continuation == null &&
            it.turn == json.getInt("turn") && it.conversation == json.getString("id") }
        val state = AiState(resumePoint = resume, autoVerify = json.opt("autoVerify") == true, agentRecords = AiAgentRecords.decode(json.optJSONArray("agentRecords")),
            agentRoutes = AiAgentRecords.decodeRoutes(json.optJSONObject("agentRoutes")), fileAttachments = fileAttachments, fileDraftIds = fileDraftIds, planningMode = json.optBoolean("planningMode", false), automaticDelegation = json.optBoolean("automaticDelegation", true), taskUsage = taskUsage, queuedMessages = AiTaskQueue.decode(json.optJSONArray("queuedMessages")), questions = questions, questionContinuation = continuation,
            round = if (continuation != null || resume != null) json.optInt("round").also { require(it >= 0) } else 0,
            toolCount = if (continuation != null || resume != null) json.optInt("toolCount").also { require(it >= 0) } else 0, turnTimings = timings, turnStatistics = statistics, checkpointId = checkpointId, conversationId = json.getString("id"), turn = json.getInt("turn"), timeline = timeline, events = restored, plan = plan,
            contextSummary = summary, contextCompactions = compactions, contextChars = contextChars,
            estimatedContextTokens = json.optLong("estimatedContextTokens", 0).coerceAtLeast(0), contextWindowTokens = json.optInt("contextWindowTokens", 128000).coerceIn(8192, 2097152),
            contextOutputReserveTokens = json.optInt("contextOutputReserveTokens", 8192).coerceAtLeast(0),
            messages = timeline.filter { it.toolId == null }.takeLast(100).map { it.text }, contextTurns = turns,
            commandChanges = commandChanges, commandReviewLimited = json.optBoolean("commandReviewLimited"),
            requests = requests, recoveryNotes = recovery, taskPrompt = taskPrompt, enabledSkills = enabledSkills, skillOnDemand = json.optBoolean("skillOnDemand", false), skillsInitialized = json.optBoolean("skillsInitialized", enabledSkills.isNotEmpty()), error = json.optString("error").take(500),
            taskDiagnostic = json.optString("taskDiagnostic").take(2048),
            failureKind = json.optString("failureKind").takeIf { it.isNotBlank() && it != "null" }?.let(AiFailure::valueOf),
            historyTrimmed = json.optBoolean("trimmed"), interrupted = json.getBoolean("active") && continuation == null,
            phase = if (continuation != null) AiPhase.AwaitingAnswer else if (json.getBoolean("active")) AiPhase.Cancelled else AiPhase.valueOf(json.getString("phase")))
        val restoredStatistics = state.retainedTurnStatistics()
        val path = json.optJSONObject("replyPath")?.let { map -> map.keys().asSequence().associate { key ->
            key.toInt().also { require(it in 1..state.turn) } to map.getInt(key).also { require(it in 1 until Int.MAX_VALUE) }
        } }.orEmpty()
        val checkpoints = json.optJSONObject("replyCheckpoints")?.let { map -> map.keys().asSequence().associate { key ->
            key.toInt().also { require(it in 1..state.turn) } to map.getString(key).also { require(UUID.fromString(it).toString() == it) }
        } }
        val numbers = json.optJSONArray("contextTurnNumbers")?.let { a -> List(a.length()) { a.getInt(it) } }.orEmpty()
        require(numbers.isEmpty() || numbers.size == turns.size && numbers.all { it in 1..state.turn } && numbers == numbers.sorted())
        val restoredState = state.copy(turnStatistics = restoredStatistics, replyPath = path, replyCheckpoints = checkpoints,
            contextTurnNumbers = numbers, summaryThrough = json.optInt("summaryThrough", -1).takeIf { it in 0..state.turn })
        validateFileOwnership(state)
        require(state.queuedMessages.all { it.turn <= state.turn })
        val interrupted = json.getBoolean("active") && continuation == null
        val legacyFailed = !json.has("recovery") && state.phase == AiPhase.Failed
        return if (continuation == null && (pendingRecovery.isNotBlank() || interrupted || legacyFailed)) restoredState.copy(recoveryNotes = boundedRecovery(recovery + pendingRecovery.ifBlank { recoveryNote(state, AiFailure.Interrupted) })) else restoredState
    }
}

/** Additive metadata: older histories fall back to their literal displayed input. */
private fun encodeRetryReference(reference: AiReference): JSONObject = JSONObject().put("path", reference.path)
    .put("text", reference.text).put("kind", reference.kind).put("line", reference.startLine)
    .put("unsaved", reference.unsaved).put("truncated", reference.truncated).put("name", reference.displayName)
    .apply { reference.attachment?.let { put("attachment", encodeFileAttachment(it)) } }
private fun decodeRetryReferences(array: JSONArray?): List<AiReference> {
    if (array == null) return emptyList()
    require(array.length() <= 4)
    return (0 until array.length()).map { index -> array.getJSONObject(index).let { ref ->
        val path = ref.getString("path").also { require(it.length <= 4096) }
        val text = ref.getString("text").also { require(it.length <= 6000) }
        val kind = ref.getString("kind").also { require(it.length <= 64) }
        val name = if (ref.isNull("name")) null else ref.getString("name").also { require(it.length <= 1000) }
        val attachment = if (ref.has("attachment")) decodeFileAttachment(ref.getJSONObject("attachment")) else null
        AiReference(path, text, kind, if (ref.isNull("line")) null else ref.getInt("line"), ref.getBoolean("unsaved"), ref.getBoolean("truncated"), name, attachment).also(::validateFileReference)
    } }
}

/** Stored names and MIME values remain untrusted metadata; only app-owned IDs locate bytes. */
private fun encodeFileAttachment(file: AiFileAttachment): JSONObject {
    AiFileAttachments.validate(file)
    return JSONObject().put("id", file.id).put("displayName", file.displayName).put("mimeType", file.mimeType)
        .put("bytes", file.bytes).put("sha256", file.sha256)
}
private fun decodeFileAttachment(json: JSONObject): AiFileAttachment {
    fun string(name: String): String = json.get(name) as? String ?: error("invalid_attachment_metadata")
    val size = json.get("bytes").also { require(it is Int || it is Long) }
    return AiFileAttachment(string("id"), string("displayName"), string("mimeType"), (size as Number).toLong(), string("sha256"))
        .also(AiFileAttachments::validate)
}
private fun decodeFileAttachments(array: JSONArray): List<AiFileAttachment> {
    require(array.length() <= AiFileAttachments.MAX_CONVERSATION_FILES)
    return (0 until array.length()).map { decodeFileAttachment(array.getJSONObject(it)) }.also { files ->
        require(files.map { it.id }.distinct().size == files.size)
    }
}
private fun validateFileReference(reference: AiReference) {
    val file = reference.attachment
    if (file != null) {
        AiFileAttachments.validate(file)
        require(reference.path == "attachment:${file.id}" && reference.kind == "attachment" && reference.text.isEmpty())
        require(reference.displayName == file.displayName && reference.startLine == null && !reference.unsaved && !reference.truncated)
    } else {
        require(reference.kind != "attachment" && !reference.path.startsWith("attachment:"))
    }
}
private fun validateFileOwnership(state: AiState) {
    require(state.fileAttachments.size <= AiFileAttachments.MAX_CONVERSATION_FILES)
    val files = state.fileAttachments.associateBy { it.id }
    require(files.size == state.fileAttachments.size)
    state.fileAttachments.forEach(AiFileAttachments::validate)
    require(state.fileDraftIds.size <= 4 && state.fileDraftIds.distinct().size == state.fileDraftIds.size)
    require(state.fileDraftIds.all { AiFileAttachments.validId(it) && files.containsKey(it) })
    state.timeline.forEach { entry -> entry.inputReferences.forEach { reference ->
        validateFileReference(reference)
        reference.attachment?.let { require(files[it.id] == it) }
    } }
}
