package dev.zakocoder.app.ai

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Shrink the request copy only. Return the saved serialized UTF-16 characters, not a token estimate. */
internal fun pruneSupersededEvidence(messages: JSONArray, taskStart: Int): Int =
    pruneSupersededEvidence(messages, taskStart, EmptyCoroutineContext)

internal fun pruneSupersededEvidence(messages: JSONArray, taskStart: Int, cancellation: CoroutineContext): Int {
    if (taskStart !in 1..messages.length()) return 0
    val previous = mutableMapOf<ReadKey, Observation>()
    val replacements = mutableListOf<Int>()
    var saved = 0
    var index = (taskStart - 8192).coerceAtLeast(0)
    // Never look into the live task. Only consecutive, complete, read-only assistant batches
    // share a window. User/steering, skill, system, unknown or mixed groups close it entirely.
    while (index < taskStart) {
        cancellation.ensureActive()
        if (Thread.currentThread().isInterrupted) throw CancellationException("Evidence scan interrupted")
        val batch = readBatch(messages, index, taskStart)
        if (batch == null) {
            previous.clear()
            index++
            continue
        }
        for (read in batch) {
            if (previous.size >= 256) previous.clear()
            val old = previous.put(read.key, read) ?: continue
            // Matching paths alone are insufficient: external edits can occur between two reads.
            // Compare the actual strings, not hashes or common prefixes. Keep the final copy intact.
            if (read.id == old.id || read.text.length < 1024 || read.text != old.text) continue
            replacements += old.index
            saved += JSONObject.quote(old.text).length - OMITTED.length - 2
        }
        index += batch.size + 1
    }
    cancellation.ensureActive()
    for (position in replacements) {
        // Replace rather than mutating the original object: even a shallow request copy must not
        // change persisted history, replay snapshots, or another position aliasing this receipt.
        val old = messages.getJSONObject(position)
        val replacement = JSONObject()
        old.keys().forEach { name -> replacement.put(name, if (name == "content") OMITTED else old.get(name)) }
        messages.put(position, replacement)
    }
    return saved
}

private const val OMITTED = "[Duplicate read omitted. The same complete result appears later in this turn. Verify current files before editing.]"
private data class ReadKey(val tool: String, val arguments: Map<String, Any>)
private data class Observation(val index: Int, val id: String, val key: ReadKey, val text: String)

/** Correlate by ID, not by result order. One ambiguous result makes the whole batch a barrier. */
private fun readBatch(messages: JSONArray, start: Int, end: Int): List<Observation>? {
    val assistant = messages.optJSONObject(start) ?: return null
    if (assistant.opt("role") != "assistant") return null
    val calls = assistant.optJSONArray("tool_calls") ?: return null
    if (calls.length() !in 1..8 || calls.length() >= end - start) return null
    val pending = mutableMapOf<String, ReadKey>()
    for (i in 0 until calls.length()) {
        val call = calls.optJSONObject(i) ?: return null
        val id = call.opt("id") as? String ?: return null
        if (id.length !in 1..200 || id.isBlank() || id.any(Char::isISOControl) || call.opt("type") != "function") return null
        val function = call.optJSONObject("function") ?: return null
        val key = readKey(function) ?: return null
        if (pending.put(id, key) != null) return null
    }
    val batch = mutableListOf<Observation>()
    for (position in start + 1..start + calls.length()) {
        val receipt = messages.optJSONObject(position) ?: return null
        if (receipt.length() != 3 || receipt.opt("role") != "tool") return null
        val id = receipt.opt("tool_call_id") as? String ?: return null
        val key = pending.remove(id) ?: return null
        val text = receipt.opt("content") as? String ?: return null
        if (!completeRead(key.tool, text)) return null
        batch += Observation(position, id, key, text)
    }
    return batch
}

private val readFields = mapOf(
    "read_file" to setOf("path", "offset", "limit", "start_line", "end_line"),
    "list_files" to setOf("path", "depth", "limit"),
    "search_files" to setOf("path", "query", "glob", "case_sensitive", "filenames", "limit"),
)

private fun readKey(function: JSONObject): ReadKey? {
    val tool = function.opt("name") as? String ?: return null
    val fields = readFields[tool] ?: return null
    val raw = function.opt("arguments") as? String ?: return null
    if (raw.length > 4096) return null
    val args = shallowObject(raw) ?: return null
    val path = args.optString("path")
    if (path.startsWith("attachment:") || tool == "read_file" && path.isBlank()) return null
    if (tool == "search_files" && !args.has("query")) return null
    val identity = mutableMapOf<String, Any>()
    for (name in args.keys()) {
        val value = args.opt(name) ?: return null
        if (name == "reason" && value is String) continue
        if (name !in fields) return null
        when (name) {
            "path", "query", "glob" -> if (value !is String) return null
            "case_sensitive", "filenames" -> if (value !is Boolean) return null
            else -> if (value !is Int) return null
        }
        identity[name] = value
    }
    return ReadKey(tool, identity)
}

private val failure = Regex("""^(?:error|failed|denied|permission denied|cancelled|timeout|truncated|工具处理失败|用户已拒绝|当前项目权限禁止|读取失败|错误|未执行)""", RegexOption.IGNORE_CASE)

private fun completeRead(tool: String, text: String): Boolean {
    if (text.isEmpty() || text.length > 256 * 1024) return false
    if (tool == "read_file") {
        // There is no success flag in old raw read_file messages. Preserve error envelopes,
        // incomplete ranges and unfamiliar structured responses rather than inferring success.
        val prefix = text.take(256).trimStart()
        if (prefix.isEmpty() || failure.containsMatchIn(prefix) || prefix.startsWith('{') ||
            prefix.startsWith('[') && !prefix.startsWith("[lines ")) return false
        if (prefix.startsWith("[lines ") && !prefix.contains("truncated=false; line numbers are display-only]")) return false
        return text.length <= 64000 && !text.contains("\n[读取范围 ") && !text.contains("[Middle omitted")
    }
    val result = shallowObject(text) ?: return false
    if (result.opt("truncated") != false || result.opt("visited") !is Int) return false
    return when (tool) {
        "list_files" -> result.length() == 3 && result.optJSONArray("paths") != null
        "search_files" -> result.length() == 4 && result.opt("skipped") == 0 && result.optJSONArray("matches") != null
        else -> false
    }
}

/** Only flat arguments or a bounded array of paths/rows are needed. Reject deep input before the
 * platform's recursive JSON parser. Quoted braces in source excerpts don't count as nesting. */
private fun shallowObject(text: String): JSONObject? {
    var quoted = false
    var escaped = false
    var depth = 0
    for (c in text) {
        when {
            escaped -> escaped = false
            quoted && c == '\\' -> escaped = true
            c == '"' -> quoted = !quoted
            quoted -> Unit
            c == '{' || c == '[' -> if (++depth > 3) return null
            c == '}' || c == ']' -> if (--depth < 0) return null
            c == '\'' || c == '/' || c == '#' -> return null // no lenient JSON comments or single-quoted strings
        }
    }
    if (depth != 0 || quoted) return null
    return try { JSONObject(text) } catch (_: JSONException) { null }
}
