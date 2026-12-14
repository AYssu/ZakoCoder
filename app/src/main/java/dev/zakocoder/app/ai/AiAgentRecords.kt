package dev.zakocoder.app.ai

import dev.zakocoder.app.memory.MemoryPolicy
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Display history, never a live child, in-memory draft, or grant to apply changes. */
data class AiAgentRecord(
    val id: String,
    val parent: String,
    val turn: Int,
    val role: String,
    val task: String,
    val model: String = "",
    val status: String = "running",
    val rounds: Int = 0,
    val tools: Int = 0,
    val errors: Int = 0,
    val result: String = "",
    val actions: List<String> = emptyList(),
    val drafts: List<String> = emptyList(),
    val started: Long = 0,
    val finished: Long = 0,
    val previous: String? = null,
    val applied: List<String> = emptyList(),
    val discarded: List<String> = emptyList(),
    val conflicted: Boolean = false,
) {
    override fun toString() = "AiAgentRecord(id=$id, turn=$turn, role=$role, status=$status)"
}

/** endpoint is the protocol and endpoint fingerprint, not a URL. Resolve against the live catalog. */
data class AiAgentRoute(
    val profileId: String,
    val model: String,
    val effort: AiReasoningEffort? = null,
    val endpoint: String = ""
) {
    override fun toString() = "AiAgentRoute(profileId=$profileId, effort=$effort)"
}

fun agentRouteEndpoint(profile: AiProfile): String = MessageDigest.getInstance("SHA-256")
    .digest("${profile.protocol.name}\u0000${profile.endpoint}".toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it.toInt() and 255) }

/** Optional, bounded history metadata. Ignore malformed rows individually, preserving the chat. */
internal object AiAgentRecords {
    const val MAX_RECORDS = 24
    private const val MAX_ACTIONS = 32
    private val roles = setOf("scout", "reviewer", "planner", "verifier", "worker")
    private val statuses = setOf("running", "completed", "completed_with_tool_errors", "failed", "limited", "cancelled", "interrupted")
    private val digest = Regex("[a-f0-9]{64}")
    private val profileId = Regex("[a-zA-Z0-9._-]{1,128}")
    private val redactor = AiLogRedactor("")

    private fun uuid(value: String): Boolean = value.length == 36 && try {
        UUID.fromString(value).toString() == value
    } catch (_: IllegalArgumentException) { false }

    private fun display(value: String, limit: Int): String {
        // Inspect a little beyond the cut so a credential straddling the boundary is still recognized.
        val prefix = value.take(limit + 128)
        if (MemoryPolicy.containsSensitive(prefix)) return "[REDACTED]"
        return redactor.clean(prefix).take(limit).dropLastWhile { it.isHighSurrogate() }
    }

    private fun draftPath(path: String): Boolean = path.length in 1..500 && '\\' !in path && ':' !in path &&
        path.none(Char::isISOControl) && !MemoryPolicy.containsSensitive(path) && path.split('/').all {
            it.isNotBlank() && it != "." && it != ".." && !isSensitiveProjectName(it)
        }

    private fun bounded(row: AiAgentRecord): AiAgentRecord? {
        if (!uuid(row.id) || !uuid(row.parent) || (row.previous != null && (!uuid(row.previous) || row.previous == row.id)) ||
            row.role !in roles || row.status !in statuses || row.turn < 0 || row.task.isBlank() ||
            row.rounds < 0 || row.tools < 0 || row.errors < 0 || row.started < 0 || row.finished < 0) return null
        return row.copy(task = display(row.task, 6000), model = display(row.model, 200), result = display(row.result, 10000),
            actions = row.actions.takeLast(MAX_ACTIONS).map { display(it, 400) },
            applied = row.applied.take(AgentDraftWorkspace.MAX_FILES).filter(::draftPath).distinct(),
            discarded = row.discarded.take(AgentDraftWorkspace.MAX_FILES).filter(::draftPath).distinct(),
            drafts = row.drafts.take(AgentDraftWorkspace.MAX_FILES).filter(::draftPath).distinct())
    }

    private fun recent(rows: List<AiAgentRecord>): List<AiAgentRecord> = rows.takeLast(MAX_RECORDS)
        .mapNotNull(::bounded).asReversed().distinctBy { it.id }.asReversed()

    fun encode(rows: List<AiAgentRecord>): JSONArray = JSONArray(recent(rows).map { row ->
        JSONObject().put("id", row.id).put("parent", row.parent).put("turn", row.turn).put("role", row.role)
            .put("task", row.task).put("model", row.model).put("status", row.status).put("rounds", row.rounds)
            .put("tools", row.tools).put("errors", row.errors).put("result", row.result)
            .put("applied", JSONArray(row.applied)).put("discarded", JSONArray(row.discarded)).put("conflicted", row.conflicted)
            .put("actions", JSONArray(row.actions)).put("drafts", JSONArray(row.drafts))
            .put("started", row.started).put("finished", row.finished)
            .apply { row.previous?.let { put("previous", it) } }
    })

    private fun JSONArray?.strings(limit: Int, latest: Boolean = false): List<String> {
        if (this == null) return emptyList()
        val start = if (latest) (length() - limit).coerceAtLeast(0) else 0
        return (start until minOf(length(), start + limit)).mapNotNull { opt(it) as? String }
    }

    fun decode(array: JSONArray?): List<AiAgentRecord> {
        if (array == null) return emptyList()
        val start = (array.length() - MAX_RECORDS).coerceAtLeast(0)
        return recent((start until array.length()).mapNotNull { index ->
            val row = array.optJSONObject(index) ?: return@mapNotNull null
            val status = row.opt("status") as? String ?: "interrupted"
            AiAgentRecord(
                id = row.opt("id") as? String ?: return@mapNotNull null,
                parent = row.opt("parent") as? String ?: return@mapNotNull null,
                turn = row.opt("turn") as? Int ?: return@mapNotNull null,
                role = row.opt("role") as? String ?: return@mapNotNull null,
                task = row.opt("task") as? String ?: return@mapNotNull null,
                model = row.opt("model") as? String ?: "",
                status = if (status == "running") "interrupted" else status,
                rounds = row.optInt("rounds"), tools = row.optInt("tools"), errors = row.optInt("errors"),
                result = row.opt("result") as? String ?: "",
                actions = row.optJSONArray("actions").strings(MAX_ACTIONS, latest = true),
                applied = row.optJSONArray("applied").strings(AgentDraftWorkspace.MAX_FILES),
                discarded = row.optJSONArray("discarded").strings(AgentDraftWorkspace.MAX_FILES),
                conflicted = row.opt("conflicted") == true,
                drafts = row.optJSONArray("drafts").strings(AgentDraftWorkspace.MAX_FILES),
                started = row.optLong("started"), finished = row.optLong("finished"),
                previous = if (row.isNull("previous")) null else row.opt("previous") as? String ?: return@mapNotNull null
            )
        })
    }

    private fun valid(route: AiAgentRoute): Boolean = profileId.matches(route.profileId) &&
        !MemoryPolicy.containsSensitive(route.profileId) && route.model.length in 1..200 && route.model.isNotBlank() &&
        route.model.none(Char::isISOControl) && !MemoryPolicy.containsSensitive(route.model) && "://" !in route.model &&
        (route.endpoint.isEmpty() || digest.matches(route.endpoint))

    fun encodeRoutes(routes: Map<String, AiAgentRoute>): JSONObject = JSONObject().apply {
        for (role in roles) {
            val route = routes[role]?.takeIf(::valid) ?: continue
            put(role, JSONObject().put("profileId", route.profileId).put("model", route.model)
                .put("endpoint", route.endpoint).apply { route.effort?.let { put("effort", it.name) } })
        }
    }

    fun decodeRoutes(json: JSONObject?): Map<String, AiAgentRoute> = buildMap {
        for (role in roles) {
            val entry = json?.optJSONObject(role) ?: continue
            val effort = if (entry.isNull("effort")) null else
                AiReasoningEffort.entries.firstOrNull { it.name == entry.opt("effort") } ?: continue
            val endpoint = if (!entry.has("endpoint")) "" else entry.opt("endpoint") as? String ?: continue
            val route = AiAgentRoute(entry.opt("profileId") as? String ?: continue,
                entry.opt("model") as? String ?: continue, effort, endpoint)
            if (valid(route)) put(role, route)
        }
    }
}
