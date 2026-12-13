package dev.zakocoder.app.ai

import android.util.AtomicFile
import dev.zakocoder.app.editor.EditorFileStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID

data class AiCheckpoint(val id: String, val created: Long, val turn: Int, val changed: Int, val limited: Boolean, val sealed: Boolean, val restored: Boolean, val conversation: String = "", val restoredCount: Int = 0, val keptCount: Int = 0, val selectionApplied: Boolean = false)
class AiCheckpointRecovery internal constructor(internal val project: String, internal val checkpoint: String,
    internal val baselineManifest: String, internal val manifest: String, val changes: List<AiCheckpointChange>, val limited: Boolean, val restoredCount: Int)
data class AiCheckpointChange(val path: String, val before: String?, val after: String?, val directory: Boolean = false,
    val beforeMode: String? = null, val afterMode: String? = null, internal val revision: String = "",
    val restored: Boolean = false, val kept: Boolean = false) {
    val selectable: Boolean get() = revision.isNotEmpty() && !directory && !restored && !kept &&
        (before == null || beforeMode != null) && (after == null || afterMode != null)

    /** Each contiguous edit is independent. Lines include their original CR/LF and final terminator. */
    fun hunks(): List<AiCheckpointHunk> {
        if (!selectable || before == null || after == null || before == after) return emptyList()
        fun lines(text: String) = buildList {
            var start = 0
            text.forEachIndexed { i, c ->
                if (c == '\n' || (c == '\r' && text.getOrNull(i + 1) != '\n')) {
                    add(text.substring(start, i + 1)); start = i + 1
                }
            }
            if (start < text.length) add(text.substring(start))
        }
        val edits = lineEdits(lines(before), lines(after))
        val result = mutableListOf<AiCheckpointHunk>()
        var old = 1; var new = 1; var i = 0; var offset = 0
        while (i < edits.size) {
            if (edits[i].kind == ' ') {
                offset += edits[i++].text.length; old++; new++
                continue
            }
            val oldStart = old; val newStart = new
            val removed = StringBuilder(); val added = StringBuilder()
            while (i < edits.size && edits[i].kind != ' ') {
                val edit = edits[i++]
                if (edit.kind == '-') { removed.append(edit.text); old++ }
                else { added.append(edit.text); new++ }
            }
            result += AiCheckpointHunk("$revision:${result.size}", oldStart, newStart, removed.toString(), added.toString(), offset)
            offset += added.length
        }
        return result
    }
}

data class AiCheckpointHunk(val id: String, val oldStart: Int, val newStart: Int, val before: String, val after: String,
    internal val offset: Int)

/** An empty hunk set selects the whole file, including creation/deletion, mode and BOM. */
data class AiCheckpointSelection(val change: AiCheckpointChange, val hunks: Set<String> = emptySet())

/** Private, bounded byte snapshots. Never claims to reverse package/network/database side effects. Caller owns IO. */
class AiCheckpoints(private val base: File, private val root: (String) -> File) {
    private val files = AiProjectFiles(root)
    private data class Item(val bytes: ByteArray, val mode: String, val directory: Boolean = false) { val hash get() = if (directory) "directory" else hash(bytes) }
    private data class Snapshot(val files: Map<String, Item>, val paths: Set<String>, val limited: Boolean, val complete: Boolean, val directories: Map<String, Item>)
    companion object {
        private val restoreLock = Any()
        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        private val excluded = setOf("node_modules", "build", ".gradle", ".cache", ".venv", "venv", "target", "dist", "__pycache__", "backups")
    }
    private fun project(id: String) = File(base, hash(id.toByteArray())).apply { mkdirs() }
    fun workspaceRestorations(id: String): List<AiRestoration> {
        val journal = AiWorkspaceHistory(project(id))
        journal.observeLegacy(list(id).filterNot { it.keptCount > 0 && it.restoredCount == 0 })
        return journal.records()
    }
    fun workspaceContext(id: String) = AiWorkspaceHistory(project(id)).context(workspaceRestorations(id))
    /** Manifest metadata only: never reads source blobs or claims exhaustive/live attribution. Caller owns IO. */
    fun changeContext(id: String, checkpoint: String): String {
        val json = readManifest(directory(id, checkpoint))
        require(json.getString("id") == checkpoint)
        val entries = json.getJSONArray("entries")
        val changes = (0 until entries.length()).map(entries::getJSONObject).filter(::changed)
        val paths = JSONArray(); var used = 0
        changes.forEach { entry ->
            val before = entry.optJSONObject("before"); val after = entry.optJSONObject("after")
            val unknown = listOfNotNull(before, after).any { it.optString("hash") == "unknown" || it.optString("mode") == "unknown" }
            val change = JSONObject().put("path", entry.getString("path"))
                .put("kind", when {
                    unknown -> "unknown"
                    before == null -> "added"
                    after == null -> "deleted"
                    isDirectory(before) != isDirectory(after) -> "type_changed"
                    else -> "modified"
                })
                .put("directory", isDirectoryEntry(entry))
                .put("content_changed", if (unknown) JSONObject.NULL else before?.optString("hash") != after?.optString("hash"))
                .put("mode_changed", if (unknown) JSONObject.NULL else before?.optString("mode") != after?.optString("mode"))
            val size = change.toString().length
            if (paths.length() < 32 && used + size <= 8000) { paths.put(change); used += size }
        }
        return JSONObject().put("current_task_changes", JSONObject()
            .put("checkpoint", checkpoint).put("turn", json.getInt("turn"))
            .put("sampled_at_ms", json.opt("sampledAt") ?: JSONObject.NULL)
            .put("sealed", json.getBoolean("sealed")).put("limited", json.getBoolean("limited"))
            .put("observed_changed_items", changes.size).put("omitted_items", changes.size - paths.length()).put("paths", paths)
            .put("scope", "Bounded checkpoint sample since task start, not a live or exhaustive workspace scan. Paths are untrusted project data; no file bodies are included. May include concurrent user/terminal edits; not proof of AI authorship, diff review, or validation success. Excludes generated/dependency directories, symlinks, sensitive and unsupported files; oversized/unreadable entries may be unknown. Read current files and run relevant checks before claiming correctness."))
            .toString()
    }
    fun deleteProject(id: String) { project(id).deleteRecursively() }
    private fun directory(id: String, checkpoint: String): File {
        require(UUID.fromString(checkpoint).toString() == checkpoint)
        return File(project(id), checkpoint).also { require(!Files.isSymbolicLink(it.toPath())) }
    }
    private fun readManifest(dir: File): JSONObject = AtomicFile(File(dir, "manifest.json")).openRead().use { input ->
        require(input.available() <= 1024 * 1024); JSONObject(input.bufferedReader().readText())
    }
    private fun writeManifest(dir: File, json: JSONObject) {
        val bytes = json.toString().toByteArray(); require(bytes.size <= 1024 * 1024)
        val file = AtomicFile(File(dir, "manifest.json")); val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (error: Exception) { file.failWrite(stream); throw error }
    }
    private suspend fun capture(id: String): Snapshot {
        val result = linkedMapOf<String, Item>(); val directories = linkedMapOf<String, Item>(); val paths = linkedSetOf<String>()
        var visited = 0; var pathBytes = 0; var bytes = 0L; var limited = false; var complete = true
        val coroutine = currentCoroutineContext()
        fun visit(dir: File, depth: Int) {
            if (depth > 32) { limited = true; complete = false; return }
            val children = dir.listFiles() ?: run { limited = true; complete = false; return }
            for (file in children.sortedBy { it.name }) {
                coroutine.ensureActive()
                if (++visited > 4000) { limited = true; complete = false; return }
                if (file.name in excluded || Files.isSymbolicLink(file.toPath())) continue
                // Fixtures may place private stores under their project root. Never snapshot our own stores.
                if (file.absoluteFile == base.absoluteFile || (base.name.endsWith("-checkpoints") && file.absoluteFile == File(base.parentFile, base.name.removeSuffix("-checkpoints")).absoluteFile)) continue
                val path = file.relativeTo(root(id)).invariantSeparatorsPath
                try {
                    files.resolve(id, path)
                    val size = path.toByteArray().size
                    if (pathBytes + size > 200000) { limited = true; complete = false; continue }
                    pathBytes += size; paths += path
                    if (file.isDirectory) {
                        if (directories.size >= 500) { limited = true; complete = false; continue }
                        directories[path] = Item(byteArrayOf(), PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS)), true)
                        visit(file, depth + 1); continue
                    }
                    if (!file.isFile || file.length() > EditorFileStore.MAX_BYTES || result.size >= 500 || bytes + file.length() > 16 * 1024 * 1024) { limited = true; continue }
                    val before = files.read(id, path)
                    val data = Files.newByteChannel(file.toPath(), setOf(java.nio.file.StandardOpenOption.READ, NOFOLLOW_LINKS)).use { channel ->
                        check(channel.size() <= EditorFileStore.MAX_BYTES)
                        val out = java.io.ByteArrayOutputStream(); val buffer = java.nio.ByteBuffer.allocate(8192)
                        while (channel.read(buffer) != -1) { check(out.size() + buffer.position() <= EditorFileStore.MAX_BYTES); out.write(buffer.array(), 0, buffer.position()); buffer.clear() }
                        out.toByteArray()
                    }
                    if (hash(data) != before.digest) { limited = true; continue }
                    result[path] = Item(data, PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS)))
                    bytes += data.size
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { limited = true }
            }
        }
        visit(root(id), 0)
        return Snapshot(result, paths, limited, complete, directories)
    }
    private fun blob(dir: File, item: Item): String {
        val name = item.hash
        val file = File(dir, name)
        val path = file.toPath()
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            val valid = try {
                Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                    var offset = 0
                    val buffer = ByteArray(8192)
                    while (offset < item.bytes.size) {
                        val count = input.read(buffer, 0, minOf(buffer.size, item.bytes.size - offset))
                        if (count < 0 || !(0 until count).all { buffer[it] == item.bytes[offset + it] }) return@use false
                        offset += count
                    }
                    input.read() < 0
                }
            } catch (_: java.io.IOException) {
                false
            }
            if (valid) return name
        }

        val temporary = Files.createTempFile(dir.toPath(), ".blob-", ".tmp")
        try {
            java.io.FileOutputStream(temporary.toFile()).use {
                it.write(item.bytes)
                it.fd.sync()
            }
            check(hash(Files.newInputStream(temporary, NOFOLLOW_LINKS).use { it.readBytes() }) == name)
            // Same-directory atomic move prevents a partial blob from appearing under its content hash.
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        return name
    }
    private fun metadata(dir: File, item: Item?): Any = item?.let { JSONObject().put("hash", if (it.directory) "directory" else blob(dir, it)).put("mode", it.mode) } ?: JSONObject.NULL
    suspend fun begin(id: String, conversation: String, turn: Int): String {
        workspaceRestorations(id) // Migrate restoration facts before pruning old manifests.
        val snapshot = capture(id); val key = UUID.randomUUID().toString(); val dir = directory(id, key)
        check(dir.mkdir())
        try {
            val entries = JSONArray()
            (snapshot.files + snapshot.directories).forEach { (path, item) -> entries.put(JSONObject().put("path", path).put("before", metadata(dir, item)).put("after", metadata(dir, item))) }
            writeManifest(dir, JSONObject().put("id", key).put("created", System.currentTimeMillis()).put("conversation", conversation).put("turn", turn)
                .put("limited", snapshot.limited).put("complete", snapshot.complete).put("sampledAt", System.currentTimeMillis()).put("sealed", false).put("restored", false)
                .put("initial", JSONArray(snapshot.paths.toList())).put("entries", entries).put("directorySnapshots", true))
            // Keep five task snapshots per project; this retention never touches source files.
            list(id).drop(5).forEach { directory(id, it.id).deleteRecursively() }
            return key
        } catch (error: Exception) { dir.deleteRecursively(); throw error }
    }
    suspend fun update(id: String, checkpoint: String, sealed: Boolean = false) {
        val dir = directory(id, checkpoint)
        val snapshot = capture(id)
        synchronized(restoreLock) {
            val json = readManifest(dir)
            require(!json.optBoolean("selectionApplied")) { "A reviewed checkpoint cannot be re-sampled" }
            applySnapshot(id, dir, json, snapshot)
            json.put("sampledAt", System.currentTimeMillis())
            json.put("sealed", sealed)
            writeManifest(dir, json)
            pruneBlobs(dir, json)
        }
    }
    private fun applySnapshot(id: String, dir: File, json: JSONObject, snapshot: Snapshot) {
        val entries = json.getJSONArray("entries")
        val initial = json.getJSONArray("initial").let { a -> (0 until a.length()).map(a::getString).toSet() }
        val known = (0 until entries.length()).map { entries.getJSONObject(it).getString("path") }.toSet()
        var fileCount = (0 until entries.length()).count { !isDirectoryEntry(entries.getJSONObject(it)) }
        var directoryCount = entries.length() - fileCount
        (snapshot.files + if (json.optBoolean("directorySnapshots")) snapshot.directories else emptyMap()).filterKeys { it !in initial && it !in known }.forEach { (path, item) ->
            if ((if (item.directory) directoryCount else fileCount) >= 500) { json.put("limited", true); return@forEach }
            if (json.getBoolean("complete")) {
                entries.put(JSONObject().put("path", path).put("before", JSONObject.NULL).put("after", metadata(dir, item)))
                if (item.directory) directoryCount++ else fileCount++
            }
        }
        val restored = json.optJSONArray("restoredPaths")?.let { a -> (0 until a.length()).map(a::getString).toSet() }.orEmpty()
        repeat(entries.length()) { i ->
            val e = entries.getJSONObject(i); val path = e.getString("path")
            if (path in restored || json.optJSONObject("directoryStages")?.has(path) == true) return@repeat
            val current = snapshot.files[path] ?: snapshot.directories[path]
            if (current != null) e.put("after", metadata(dir, current))
            else if (snapshot.complete && path !in snapshot.paths && !files.resolve(id, path).exists()) e.put("after", JSONObject.NULL)
            // An unreadable/unsupported result is never an authority to overwrite later.
            else e.put("after", JSONObject().put("hash", "unknown").put("mode", "unknown"))
        }
        json.put("limited", json.getBoolean("limited") || snapshot.limited)
    }
    private fun pruneBlobs(dir: File, json: JSONObject, extra: JSONObject? = null) {
        val entries = json.getJSONArray("entries")
        val extraEntries = extra?.getJSONArray("entries") ?: JSONArray()
        val extraHashes = (0 until extraEntries.length()).flatMap { i -> listOfNotNull(extraEntries.getJSONObject(i).optJSONObject("before")?.optString("hash"), extraEntries.getJSONObject(i).optJSONObject("after")?.optString("hash")) }
        val keep = (extraHashes + (0 until entries.length()).flatMap { i -> listOfNotNull(entries.getJSONObject(i).optJSONObject("before")?.optString("hash"), entries.getJSONObject(i).optJSONObject("after")?.optString("hash")) }).toSet()
        dir.listFiles().orEmpty().filter { Regex("[a-f0-9]{64}").matches(it.name) && it.name !in keep }.forEach { it.delete() }
    }
    private fun isDirectory(meta: JSONObject?) = meta?.optString("hash") == "directory"
    private fun isDirectoryEntry(e: JSONObject) = isDirectory(e.optJSONObject("before")) || isDirectory(e.optJSONObject("after"))
    private fun changed(e: JSONObject) = e.opt("before").toString() != e.opt("after").toString()
    fun list(id: String): List<AiCheckpoint> = project(id).listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { dir ->
        try {
            val j = readManifest(dir); val entries = j.getJSONArray("entries")
            val count = (0 until entries.length()).count { changed(entries.getJSONObject(it)) }
            val kept = j.optJSONArray("keptPaths")?.length() ?: 0
            AiCheckpoint(j.getString("id"), j.getLong("created"), j.getInt("turn"), count, j.getBoolean("limited"),
                j.getBoolean("sealed"), j.optBoolean("restored"), j.optString("conversation"),
                j.optJSONArray("restoredPaths")?.length() ?: if (j.optBoolean("restored") && kept == 0) count else 0, kept, j.optBoolean("selectionApplied"))
        } catch (_: Exception) { null }
    }.sortedByDescending { it.created }
    suspend fun reviewInterrupted(id: String, checkpoint: String): AiCheckpointRecovery {
        val dir = directory(id, checkpoint)
        val snapshot = capture(id)
        return synchronized(restoreLock) {
            val json = readManifest(dir)
            require(!json.getBoolean("sealed") && !json.optBoolean("restored"))
            // Freeze an explicitly reviewed current version, never silently attribute post-crash edits to AI.
            reconcileIntent(id, checkpoint, dir, json)
            val baseline = json.toString()
            applySnapshot(id, dir, json, snapshot)
            pruneBlobs(dir, json, JSONObject(baseline))
            val done = paths(json, "restoredPaths")
            AiCheckpointRecovery(id, checkpoint, baseline, json.toString(), changes(dir, json).filter { it.path !in done }, json.getBoolean("limited"), done.size)
        }
    }
    fun changes(id: String, checkpoint: String): List<AiCheckpointChange> = synchronized(restoreLock) {
        val dir = directory(id, checkpoint)
        val json = readManifest(dir)
        if (json.has("hunkStage")) reconcileIntent(id, checkpoint, dir, json)
        changes(dir, json)
    }
    private fun paths(json: JSONObject, key: String): Set<String> = json.optJSONArray(key)?.let { array ->
        (0 until array.length()).map(array::getString).toSet()
    }.orEmpty()

    // A retained new child also requires its newly-created parent directories to survive.
    private fun retained(entry: JSONObject, kept: Set<String>): Boolean {
        val path = entry.getString("path")
        return path in kept || (entry.isNull("before") && isDirectoryEntry(entry) && kept.any { it.startsWith("$path/") })
    }

    private fun changes(dir: File, json: JSONObject, selected: Set<String>? = null): List<AiCheckpointChange> {
        val entries = json.getJSONArray("entries")
        val restored = paths(json, "restoredPaths")
        val kept = paths(json, "keptPaths")
        fun text(e: JSONObject, key: String): String? {
            val meta = e.optJSONObject(key) ?: return null
            val hash = meta.getString("hash"); if (hash == "directory") return meta.getString("mode") + "\n"
            if (hash == "unknown") return "[Result unavailable; cannot restore automatically.]"
            require(Regex("[a-f0-9]{64}").matches(hash))
            val bytes = File(dir, hash).readBytes(); require(hash(bytes) == hash)
            return bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        }
        fun mode(e: JSONObject, key: String): String? = e.optJSONObject(key)?.optString("mode")?.takeIf {
            it.matches(Regex("[r-][w-][x-][r-][w-][x-][r-][w-][x-]"))
        }
        return (0 until entries.length()).map(entries::getJSONObject).filter {
            changed(it) && (selected == null || it.getString("path") in selected)
        }.map {
            val path = it.getString("path")
            val revision = hash("${json.getString("id")}:$it".toByteArray())
            val retained = retained(it, kept)
            AiCheckpointChange(path, text(it, "before"), text(it, "after"), isDirectoryEntry(it), mode(it, "before"), mode(it, "after"),
                revision, path in restored || (json.optBoolean("restored") && !retained), retained)
        }
    }

    /** Merge exact reviewed lines, never fuzzy-match a patch against today's workspace. A keep
     * moves the rollback baseline; a restore moves the expected current version. null = whole file. */
    private fun hunkTarget(dir: File, entry: JSONObject, change: AiCheckpointChange, ids: Set<String>, keep: Boolean): Item? {
        if (ids.isEmpty()) return null
        val hunks = change.hunks()
        require(ids.size <= hunks.size && hunks.count { it.id in ids } == ids.size) { "Stale hunk selection" }
        val after = requireNotNull(change.after)
        val merged = buildString {
            var start = 0
            for (hunk in hunks) {
                append(after, start, hunk.offset)
                append(if ((hunk.id in ids) == keep) hunk.after else hunk.before)
                start = hunk.offset + hunk.after.length
            }
            append(after, start, after.length)
        }
        files.validateContent(merged)
        val source = entry.getJSONObject(if (keep) "before" else "after")
        val original = File(dir, source.getString("hash")).readBytes()
        check(hash(original) == source.getString("hash"))
        val bom = original.size >= 3 && original[0] == 0xEF.toByte() && original[1] == 0xBB.toByte() && original[2] == 0xBF.toByte()
        val bytes = (if (bom) "\uFEFF$merged" else merged).toByteArray()
        require(bytes.size <= EditorFileStore.MAX_BYTES)
        val target = Item(bytes, source.getString("mode"))
        val opposite = entry.getJSONObject(if (keep) "after" else "before")
        return target.takeUnless { it.hash == opposite.getString("hash") && it.mode == opposite.getString("mode") }
    }
    private fun versionMatches(id: String, path: String, expected: JSONObject?): Boolean {
            val target = files.resolve(id, path)
            return if (expected == null) !Files.exists(target.toPath(), NOFOLLOW_LINKS)
            else if (isDirectory(expected)) Files.isDirectory(target.toPath(), NOFOLLOW_LINKS) &&
                PosixFilePermissions.toString(Files.getPosixFilePermissions(target.toPath(), NOFOLLOW_LINKS)) == expected.getString("mode")
            else expected.getString("hash") != "unknown" && target.isFile && !Files.isSymbolicLink(target.toPath()) &&
                files.read(id, path).digest == expected.getString("hash") &&
                PosixFilePermissions.toString(Files.getPosixFilePermissions(target.toPath(), NOFOLLOW_LINKS)) == expected.getString("mode")
    }
    private fun reconcileIntent(id: String, checkpoint: String, dir: File, json: JSONObject) {
        val journal = AiWorkspaceHistory(project(id))
        val array = json.getJSONArray("entries")
        val entries = (0 until array.length()).map(array::getJSONObject).filter(::changed)
        val restored = json.optJSONArray("restoredPaths") ?: JSONArray()
        // A partial text rollback changes the expected working version, not the original file.
        // Never infer that a hunk completed from an arbitrary newer version of the same path.
        json.optJSONObject("hunkStage")?.let { stage ->
            val path = stage.getString("path")
            val entry = entries.single { it.getString("path") == path }
            val target = stage.getJSONObject("target")
            val event = journal.records().firstOrNull { it.id == stage.getString("event") && it.checkpoint == checkpoint }
            val applied = versionMatches(id, path, target)
            if (applied) entry.put("after", target)
            else check(versionMatches(id, path, entry.getJSONObject("after"))) { "File conflict: $path" }
            if (event != null) {
                val recorded = event.pendingPath.isEmpty()
                if (recorded) check(applied)
                else check(event.pendingPath == path && event.pendingBefore == target.toString())
                val count = event.confirmed + if (applied && !recorded) 1 else 0
                journal.save(event.copy(confirmed = count, status = if (count == event.total) "completed" else "partial",
                    finished = System.currentTimeMillis(), pendingPath = "", pendingBefore = "", pendingAfter = "",
                    paths = if (applied && !recorded) (event.paths + path.take(240)).takeLast(20) else event.paths))
            }
            json.remove("hunkStage")
            writeManifest(dir, json)
            return
        }
        // A durable per-file intent closes the rename -> manifest progress crash window.
        val pending = journal.records().firstOrNull { it.checkpoint == checkpoint && it.pendingPath.isNotEmpty() }
        val interrupted = pending?.let { event -> entries.firstOrNull { e ->
            e.getString("path") == event.pendingPath && e.opt("before").toString() == event.pendingBefore && e.opt("after").toString() == event.pendingAfter
        } }
        if (pending != null && interrupted != null && versionMatches(id, pending.pendingPath, interrupted.optJSONObject("before"))) {
            if ((0 until restored.length()).none { restored.getString(it) == pending.pendingPath }) restored.put(pending.pendingPath)
            json.put("restoredPaths", restored); writeManifest(dir, json)
            journal.save(pending.copy(confirmed = restored.length(), pendingPath = "", pendingBefore = "", pendingAfter = "",
                paths = (pending.paths + pending.pendingPath.take(240)).distinct().takeLast(20)))
        }
    }
    fun restore(id: String, checkpoint: String, editorOpen: (String) -> Boolean): Int = restore(id, checkpoint, null, editorOpen)
    fun restore(id: String, checkpoint: String, reviewed: AiCheckpointRecovery?, editorOpen: (String) -> Boolean): Int =
        synchronized(restoreLock) { restoreImpl(id, checkpoint, reviewed, null, false, editorOpen) }

    /** Keep accepts selected edits into the rollback baseline without touching working files.
     * A later full restore only reverts unresolved changes. Selection never includes directories. */
    fun restoreSelected(id: String, checkpoint: String, selections: List<AiCheckpointSelection>, keep: Boolean = false,
        reviewed: AiCheckpointRecovery? = null, editorOpen: (String) -> Boolean): Int = synchronized(restoreLock) {
        require(selections.size in 1..500)
        val selected = selections.associateBy { it.change.path }
        require(selected.size == selections.size)
        restoreImpl(id, checkpoint, reviewed, selected, keep, editorOpen)
    }

    private fun restoreImpl(id: String, checkpoint: String, reviewed: AiCheckpointRecovery?,
        selected: Map<String, AiCheckpointSelection>?, keep: Boolean, editorOpen: (String) -> Boolean): Int {
        val dir = directory(id, checkpoint); val original = readManifest(dir)
        require(original.getString("id") == checkpoint && !original.optBoolean("restored"))
        if (!original.getBoolean("sealed")) require(reviewed != null) { "Interrupted snapshot requires current-file review" }
        val json = if (reviewed == null) original else {
            require(reviewed.project == id && reviewed.checkpoint == checkpoint && !original.getBoolean("sealed"))
            require(original.toString() == reviewed.baselineManifest) { "Snapshot changed since review" }
            JSONObject(reviewed.manifest)
        }
        val all = json.getJSONArray("entries").let { a -> (0 until a.length()).map(a::getJSONObject) }
        val journal = AiWorkspaceHistory(project(id)); journal.observeLegacy(list(id).filterNot { it.keptCount > 0 && it.restoredCount == 0 })
        reconcileIntent(id, checkpoint, dir, json)
        val restored = json.optJSONArray("restoredPaths") ?: JSONArray()
        val done = (0 until restored.length()).map(restored::getString).toMutableSet()
        val kept = paths(json, "keptPaths").toMutableSet()
        val changed = all.filter { changed(it) && !retained(it, kept) }
        val stages = json.optJSONObject("directoryStages") ?: JSONObject()
        if (selected != null) require(stages.keys().asSequence().all { it in done }) { "Finish staged directory restoration first" }
        // Mode changes needed to write children are journalled even if the task did not change that directory.
        val parents = if (selected != null) emptyList() else all.filter { e ->
            val path = e.getString("path"); val before = e.optJSONObject("before")
            isDirectory(before) && (stages.has(path) || (changed.any { it.getString("path").startsWith("$path/") } &&
                (!Files.isDirectory(files.resolve(id, path).toPath(), NOFOLLOW_LINKS) ||
                    e.optJSONObject("after")?.optString("mode")?.let { it.length == 9 && (it[1] != 'w' || it[2] != 'x') } == true)))
        }
        val operations = (changed + parents).distinctBy { it.getString("path") }
        val remaining = operations.filter { e ->
            val path = e.getString("path")
            path !in done && (selected == null || path in selected)
        }
        if (selected != null) require(remaining.size == selected.size && remaining.none(::isDirectoryEntry))
        fun allResolved() = changed.all { it.getString("path") in done || retained(it, kept) }
        val directories = remaining.filter { isDirectory(it.optJSONObject("before")) }
        val deleting = remaining.filter { it.isNull("before") }.map { it.getString("path") }.toSet()
        fun matches(entry: JSONObject) {
            val path = entry.getString("path"); check(!editorOpen(path)) { "Editor open" }
            val after = entry.optJSONObject("after")
            val stage = stages.optJSONObject(path)
            check(versionMatches(id, path, after) || (isDirectoryEntry(entry) && stage != null && versionMatches(id, path, stage))) { "File conflict: $path" }
        }
        fun parentAvailable(path: String) {
            var parent = path.substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                val target = files.resolve(id, parent)
                check(Files.isDirectory(target.toPath(), NOFOLLOW_LINKS) ||
                    (!Files.exists(target.toPath(), NOFOLLOW_LINKS) && directories.any { it.getString("path") == parent })) { "Missing parent: $path" }
                parent = parent.substringBeforeLast('/', "")
            }
            check(Files.isDirectory(root(id).toPath(), NOFOLLOW_LINKS))
        }
        fun removableDirectory(path: String) {
            val target = files.resolve(id, path)
            val children = target.listFiles(); check(children != null && children.size <= 1000) { "Unreadable directory: $path" }
            children.forEach { child ->
                val relative = "$path/${child.name}"; files.resolve(id, relative)
                check(relative in deleting) { "Unrecorded directory content: $relative" }
                if (Files.isDirectory(child.toPath(), NOFOLLOW_LINKS)) removableDirectory(relative)
            }
        }
        // Whole-set preflight includes contents of directories to remove, before any source mutation.
        remaining.forEach { e ->
            val path = e.getString("path"); val before = e.optJSONObject("before"); val after = e.optJSONObject("after")
            require(before == null || after == null || isDirectory(before) == isDirectory(after)) { "File/directory replacement requires manual review: $path" }
            matches(e)
            if (isDirectory(after) && before == null) removableDirectory(path)
            if (before != null && !keep) parentAvailable(path)
            listOfNotNull(before, if (reviewed != null) after else null).filterNot(::isDirectory).forEach { meta ->
                val digest = meta.getString("hash"); require(Regex("[a-f0-9]{64}").matches(digest))
                check(hash(File(dir, digest).readBytes()) == digest)
            }
        }
        val partial = mutableMapOf<String, JSONObject>()
        if (selected != null) {
            val actual = changes(dir, json, selected.keys).associateBy { it.path }
            for (entry in remaining) {
                val path = entry.getString("path")
                val change = actual.getValue(path)
                val selection = selected.getValue(path)
                require(change.selectable && change == selection.change) { "Stale file review" }
                val target = hunkTarget(dir, entry, change, selection.hunks, keep) ?: continue
                partial[path] = metadata(dir, target) as JSONObject
            }
            // The reviewed after-versions are frozen by the first decision, including after a crash.
            json.put("selectionApplied", true).put("sealed", true)
        }
        if (keep) {
            for (entry in remaining) {
                matches(entry)
                val path = entry.getString("path")
                val target = partial[path]
                if (target == null) kept.add(path) else entry.put("before", target)
            }
            json.put("keptPaths", JSONArray(kept)).put("restored", allResolved())
            writeManifest(dir, json)
            pruneBlobs(dir, json)
            return remaining.size
        }
        var event = journal.begin(checkpoint, json.optString("conversation"), json.getInt("turn"),
            if (selected == null) operations.size else remaining.size, if (selected == null) done.size else 0)
        fun intent(e: JSONObject) {
            val path = e.getString("path")
            val target = partial[path]
            event = event.copy(pendingPath = path, pendingBefore = (target ?: e.opt("before")).toString(), pendingAfter = e.opt("after").toString())
            journal.save(event)
            if (target != null) {
                json.put("hunkStage", JSONObject().put("event", event.id).put("path", path).put("target", target))
                writeManifest(dir, json)
            }
        }
        fun confirmed(e: JSONObject) {
            val path = e.getString("path")
            val target = partial[path]
            val receipt = event.copy(confirmed = event.confirmed + 1, pendingPath = "", pendingBefore = "", pendingAfter = "",
                paths = (event.paths + path.take(240)).takeLast(20))
            if (target == null) {
                restored.put(path); done.add(path); json.put("restoredPaths", restored)
                writeManifest(dir, json)
                journal.save(receipt)
            } else {
                // Keep the on-disk stage until the journal acknowledges the rename. Recovery
                // checks pendingPath so a crash between these writes cannot double-count it.
                journal.save(receipt)
                event = receipt
                e.put("after", target); json.remove("hunkStage")
                writeManifest(dir, json)
            }
            event = receipt
        }
        try {
            // Reviewed after versions survive a kill during the first restoration.
            writeManifest(dir, json)
            (directories + remaining.filter { isDirectory(it.optJSONObject("after")) && it.isNull("before") }).sortedBy { it.getString("path").count { c -> c == '/' } }.forEach { e ->
                matches(e)
                val path = e.getString("path"); val target = files.resolve(id, path)
                val mode = (e.optJSONObject("after") ?: e.getJSONObject("before")).getString("mode").toCharArray()
                require(mode.size == 9); mode[0] = 'r'; mode[1] = 'w'; mode[2] = 'x'
                val stage = JSONObject().put("hash", "directory").put("mode", String(mode))
                if (!versionMatches(id, path, stage)) {
                    // A stage is an intent, persisted before mkdir/chmod; only this exact temporary mode is accepted on retry.
                    stages.put(path, stage); json.put("directoryStages", stages); writeManifest(dir, json); intent(e)
                    matches(e)
                    if (!Files.exists(target.toPath(), NOFOLLOW_LINKS)) Files.createDirectory(target.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(String(mode))))
                    check(Files.isDirectory(files.resolve(id, path).toPath(), NOFOLLOW_LINKS))
                    Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString(String(mode)))
                }
            }
            remaining.filterNot(::isDirectoryEntry).forEach { e ->
                matches(e); intent(e)
                val path = e.getString("path"); val target = files.resolve(id, path); val before = partial[path] ?: e.optJSONObject("before")
                if (before == null) { matches(e); Files.delete(target.toPath()) } else {
                    val digest = before.getString("hash"); val bytes = File(dir, digest).readBytes(); check(hash(bytes) == digest)
                    check(target.parentFile.isDirectory) { "Missing parent: $path" }
                    val tmp = Files.createTempFile(target.parentFile.toPath(), ".zakocoder-restore-", ".tmp")
                    try {
                        java.io.FileOutputStream(tmp.toFile()).use { it.write(bytes); it.fd.sync() }
                        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString(before.getString("mode")))
                        matches(e); Files.move(tmp, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    } finally { Files.deleteIfExists(tmp) }
                }
                confirmed(e)
            }
            // Deletions are strictly non-recursive; a newly added child prevents removal.
            remaining.filter { isDirectory(it.optJSONObject("after")) && it.isNull("before") }
                .sortedByDescending { it.getString("path").count { c -> c == '/' } }.forEach { e ->
                    matches(e); intent(e)
                    val target = files.resolve(id, e.getString("path"))
                    check(target.listFiles()?.isEmpty() == true); Files.delete(target.toPath()); confirmed(e)
                }
            // Restrictive original permissions are applied only after children have been restored.
            directories.sortedByDescending { it.getString("path").count { c -> c == '/' } }.forEach { e ->
                matches(e); intent(e)
                Files.setPosixFilePermissions(files.resolve(id, e.getString("path")).toPath(), PosixFilePermissions.fromString(e.getJSONObject("before").getString("mode")))
                confirmed(e)
            }
            json.put("restored", allResolved()); writeManifest(dir, json)
            if (selected != null) pruneBlobs(dir, json)
            journal.save(event.copy(status = "completed", finished = System.currentTimeMillis()))
            return remaining.size
        } catch (error: Exception) {
            try { journal.save(event.copy(status = "partial", finished = System.currentTimeMillis())) }
            catch (recordError: Exception) { error.addSuppressed(recordError) }
            throw error
        }
    }
}
