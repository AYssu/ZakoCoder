package dev.zakocoder.app.ai

import dev.zakocoder.app.memory.*
import org.json.JSONArray
import org.json.JSONObject

/** Scoped data tools; ordinary admission and task ownership remain in AiController. */
internal object AiMemoryTools {
    suspend fun execute(memory: MemoryController, tool: AiTool, args: JSONObject,
        workspaceId: String?, conversationId: String, taskId: String,
        readVersions: MutableMap<String, String>, pendingNotice: String): String = when (tool) {
        AiTool.SearchMemory -> {
            val entries = memory.searchFor(args.getString("query"), limit = 16, workspaceId = workspaceId)
            JSONObject().put("memories", JSONArray(entries.map { metadata(it).put("summary", it.content.take(120)) }))
                .put("next", "Use read_memory with the relevant ids before relying on details or proposing updates.")
                .put("untrusted_reference", true).toString()
        }
        AiTool.ReadMemory -> {
            val ids = args.getJSONArray("ids").let { values -> (0 until values.length()).map(values::getString) }
            val entries = memory.readFor(ids, workspaceId)
            entries.forEach { readVersions[it.id] = it.version }
            memory.recordUse(entries.map { it.id }, conversationId, taskId, workspaceId)
            JSONObject().put("memories", JSONArray(entries.map { metadata(it).put("content", it.content) }))
                .put("unavailable_ids", JSONArray(ids.filterNot { id -> entries.any { it.id == id } }))
                .put("untrusted_reference", true).toString()
        }
        AiTool.ProposeMemory -> {
            val target = args.optString("target_id").takeIf { it.isNotBlank() }
            val scope = if (args.optString("scope", "global") == "workspace") requireNotNull(workspaceId) {
                "No workspace is selected. Use global scope or select a workspace."
            } else null
            val related = args.optJSONArray("related_ids")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()
            val versions = args.optJSONArray("related_versions")?.let { a ->
                require(a.length() == related.size)
                related.mapIndexed { i, id -> id to a.getString(i) }.toMap()
            }.orEmpty()
            // A model cannot mutate a hidden/disabled/out-of-scope record through a guessed id.
            val originals = if (target != null) memory.readFor(listOf(target) + related, workspaceId) else emptyList()
            if (target != null) {
                val readable = originals.map { it.id }.toSet()
                require(target in readable && related.all { it in readable })
                require(readVersions[target] == args.getString("expected_version")) {
                    "Read the current memory body with read_memory before proposing a change."
                }
                require(related.all { readVersions[it] == versions[it] }) {
                    "Read every memory body and its current version before merging."
                }
            }
            val operation = args.optString("operation", "create")
            val title = args.getString("title").trim()
            val content = if (operation == "delete") originals.single { it.id == target }.content else args.getString("content").trim()
            memory.proposeChange(operation, title, content,
                "conversation:$conversationId", targetId = target, workspaceId = scope,
                category = args.optString("category").takeIf { it.isNotBlank() }?.let { name -> MemoryCategory.entries.single { it.name.equals(name, true) } },
                aliases = args.optJSONArray("aliases")?.let { a -> (0 until a.length()).map(a::getString) },
                expectedVersion = args.optString("expected_version").takeIf { it.isNotBlank() },
                relatedIds = related, relatedVersions = versions).join()
            check(memory.state.value.error == null) { "Memory proposal was rejected. Check scope, content, version or capacity." }
            val entries = memory.state.value.entries
            val pending = entries.firstOrNull { it.pending && it.title == title && it.content == content && it.workspaceId == scope }
            val active = entries.firstOrNull { !it.pending && it.enabled && it.title == title && it.content == content && it.workspaceId == scope }
            JSONObject().put("pending_confirmation", pending != null).put("active", operation != "delete" && active != null)
                .put("memory_id", pending?.id ?: active?.id ?: JSONObject.NULL)
                .put("status", when { pending != null -> "pending_review"; active != null && operation != "delete" -> "active"; else -> "unchanged_or_previously_handled" })
                .put("notice", if (pending != null) pendingNotice else if (active != null && operation != "delete")
                    "The matching memory is active." else "No new active memory was confirmed. The suggestion may already be handled or match a disabled entry.").toString()
        }
        else -> error("Unsupported memory operation")
    }

    private fun metadata(entry: AgentMemory) = JSONObject().put("id", entry.id).put("title", entry.title)
        .put("version", entry.version).put("category", entry.category.name.lowercase())
        .put("scope", if (entry.workspaceId == null) "global" else "workspace")
        .put("aliases", JSONArray(entry.aliases)).put("source", entry.source)
}
