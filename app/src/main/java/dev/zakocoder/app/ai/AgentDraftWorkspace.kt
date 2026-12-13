package dev.zakocoder.app.ai

import dev.zakocoder.app.editor.EditorFileStore
import dev.zakocoder.app.editor.FileBaseline
import java.text.Normalizer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * One in-memory overlay per parent task. The trusted reader must check read permission, resolve
 * through AiProjectFiles on IO (including symlink checks), and return null ONLY for known absence.
 * No workspace mutation is performed here. After review the parent must still use normal approval,
 * checkpoints and exact-baseline writes (exclusive creation when before == null).
 */
internal class AgentDraftWorkspace(
    private val projectId: String,
    private val readFile: suspend (String) -> FileBaseline?
) {
    // Identity matters: a receipt for an older, even textually identical, draft cannot consume a retry.
    class Change internal constructor(
        val owner: String, val path: String, val before: FileBaseline?, val after: String?
    )
    class Review internal constructor(val changes: List<Change>, val conflicts: List<String>)

    private class Slot(val owner: String, val path: String, val key: String) {
        var ready = false
        var seen = false
        var before: FileBaseline? = null
        var change: Change? = null
        val text: String? get() = if (change == null) before?.text else change?.after
    }

    private val slots = linkedMapOf<String, Slot>()

    /** Claims the entire list or none. Capture bases at dispatch so later edits cannot silently rebase. */
    suspend fun reserve(owner: String, paths: Collection<String>) {
        currentCoroutineContext().ensureActive()
        require(owner.isNotBlank() && owner.length <= 160 && paths.size in 1..MAX_FILES)
        val batch = paths.map { Slot(owner, it, key(it)) }
        synchronized(this) {
            val existing = slots.values.filter { it.owner == owner }
            if (existing.isNotEmpty()) {
                require(existing.all { it.ready } && existing.size == batch.size &&
                    batch.map { it.path }.toSet() == existing.map { it.path }.toSet())
                return
            }
            if (slots.size + batch.size > MAX_TOTAL_FILES) fail(AiFileFailure.Reason.FILE_LIMIT)
            val keys = slots.values.map { it.key }.toMutableList()
            for (slot in batch) {
                if (keys.any { it == slot.key || it.startsWith("${slot.key}/") || slot.key.startsWith("$it/") }) {
                    fail(AiFileFailure.Reason.FILE_CONFLICT)
                }
                keys.add(slot.key)
            }
            batch.forEach { slots[it.path] = it }
        }
        var committed = false
        try {
            for (slot in batch) {
                currentCoroutineContext().ensureActive()
                val base = snapshot(slot.path)
                currentCoroutineContext().ensureActive()
                synchronized(this) {
                    check(slots[slot.path] === slot)
                    slot.before = base
                    checkCapacity()
                }
            }
            synchronized(this) {
                check(batch.all { slots[it.path] === it })
                batch.forEach { it.ready = true }
                committed = true
            }
        } finally {
            if (!committed) synchronized(this) {
                for (slot in batch) if (slots[slot.path] === slot) slots.remove(slot.path)
            }
        }
    }

    @Synchronized fun owns(owner: String, path: String): Boolean =
        slots[path]?.let { it.ready && it.owner == owner } == true

    fun read(owner: String, path: String): String? = readRange(owner, path) { it }

    /** A failed range check must not count as reading an existing file before editing it. */
    @Synchronized fun readRange(owner: String, path: String, extract: (String) -> String): String? {
        val slot = owned(owner, path)
        val content = slot.text ?: return null
        val result = extract(content)
        slot.seen = true
        return result
    }

    @Synchronized fun write(owner: String, path: String, content: String) {
        val slot = writable(owner, path)
        validate(content, slot.before?.bom == true)
        stage(slot, content)
    }

    @Synchronized fun edit(owner: String, path: String, edits: List<AiTextEdit>) {
        val original = writable(owner, path).text ?: fail(AiFileFailure.Reason.FILE_UNAVAILABLE)
        write(owner, path, AiTextEdits.apply(original, edits))
    }

    @Synchronized fun delete(owner: String, path: String) {
        val slot = writable(owner, path)
        if (slot.text == null) fail(AiFileFailure.Reason.FILE_UNAVAILABLE)
        stage(slot, null)
    }

    /** Review only changed paths. A conflict blocks the batch; before is never refreshed on retry. */
    suspend fun review(owner: String? = null): Review {
        currentCoroutineContext().ensureActive()
        val pending = changes(owner)
        val conflicts = pending.filter { change ->
            currentCoroutineContext().ensureActive()
            snapshot(change.path) != change.before
        }.map { it.path }
        currentCoroutineContext().ensureActive()
        if (pending != changes(owner)) fail(AiFileFailure.Reason.FILE_CONFLICT)
        return Review(pending, conflicts)
    }

    @Synchronized fun changes(owner: String? = null): List<Change> = slots.values.mapNotNull {
        if (owner == null || owner == it.owner) it.change else null
    }

    /** Acknowledge each successful parent write separately, retaining unapplied files on failure. */
    @Synchronized fun applied(change: Change) {
        if (slots[change.path]?.change !== change) fail(AiFileFailure.Reason.FILE_CONFLICT)
        slots.remove(change.path)
    }

    @Synchronized fun release(owner: String) {
        slots.values.removeAll { it.owner == owner }
    }

    private fun owned(owner: String, path: String): Slot =
        slots[path]?.takeIf { it.ready && it.owner == owner } ?: fail(AiFileFailure.Reason.INVALID_PATH)

    private fun writable(owner: String, path: String): Slot = owned(owner, path).also {
        if (it.before != null && !it.seen) fail(AiFileFailure.Reason.READ_REQUIRED)
    }

    private fun stage(slot: Slot, text: String?) {
        if (text == slot.text) return
        val next = if (text == slot.before?.text) null else Change(slot.owner, slot.path, slot.before, text)
        checkCapacity(slot, next)
        slot.change = next
    }

    private fun checkCapacity(replacing: Slot? = null, next: Change? = null) {
        val chars = slots.values.sumOf { slot ->
            val draft = if (slot === replacing) next else slot.change
            (slot.before?.text?.length ?: 0) + (draft?.after?.length ?: 0)
        }
        if (chars > MAX_CHARS) fail(AiFileFailure.Reason.FILE_LIMIT)
    }

    private suspend fun snapshot(path: String): FileBaseline? = readFile(path)?.also {
        if (it.projectId != projectId || it.path != path) fail(AiFileFailure.Reason.FILE_CONFLICT)
        validate(it.text, it.bom)
    }

    companion object {
        const val MAX_FILES = 8
        private const val MAX_TOTAL_FILES = 16
        private const val MAX_CHARS = 4 * 1024 * 1024

        private fun fail(reason: AiFileFailure.Reason): Nothing = throw AiFileFailure(reason)

        private fun key(path: String): String {
            if (path.length !in 1..500 || '\\' in path || ':' in path || path.any(Char::isISOControl) ||
                !Charsets.UTF_8.newEncoder().canEncode(path)) fail(AiFileFailure.Reason.INVALID_PATH)
            for (part in path.split('/')) {
                if (part.isBlank() || part == "." || part == ".." || part != part.trim() || part.endsWith('.')) {
                    fail(AiFileFailure.Reason.INVALID_PATH)
                }
                if (isSensitiveProjectName(part)) fail(AiFileFailure.Reason.PROTECTED_PATH)
            }
            // Shared Android storage may ignore case or normalization; never rewrite the actual path.
            return Normalizer.normalize(path, Normalizer.Form.NFC).lowercase()
        }

        private fun validate(text: String, bom: Boolean) {
            val max = EditorFileStore.MAX_BYTES - if (bom) 3 else 0
            if (text.length > max) fail(AiFileFailure.Reason.FILE_LIMIT)
            if ('\u0000' in text || !Charsets.UTF_8.newEncoder().canEncode(text)) fail(AiFileFailure.Reason.FILE_UNSUPPORTED)
            if (text.toByteArray().size > max || text.lineSequence().withIndex().any {
                    it.index >= EditorFileStore.MAX_LINES || it.value.length > EditorFileStore.MAX_COLUMN
                }) fail(AiFileFailure.Reason.FILE_LIMIT)
        }
    }
}
