package dev.zakocoder.app.ai

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Resolve a user-owned configuration without changing the active chat model. */
internal fun AiConfigStore.agentConfig(main: AiConfig, route: AiAgentRoute?): AiConfig {
    if (route == null) return main
    val profile = catalog().profiles.single { it.id == route.profileId }
    require(route.endpoint == agentRouteEndpoint(profile) && (route.model == profile.model || route.model in profile.modelChoices))
    val parameters = route.effort?.let { effort ->
        require(profile.protocol != AiApiProtocol.Gemini || effort != AiReasoningEffort.Max)
        profile.parameters.copy(thinking = AiThinking.Enabled, reasoningEffort = effort, temperature = null, topP = null)
    } ?: profile.parameters
    val window = if (profile.model == route.model) profile.context else
        profile.context.copy(contextWindowTokens = AiModelContextWindows.defaultTokens(route.model))
    return resolve(AiModelDraft(profile.id, profile.name, profile.endpoint, route.model, null, parameters,
        window, protocol = profile.protocol, systemPrompt = profile.systemPrompt))
}

/** Every child uses its own protocol transcript, while budget and tool admission belong to its parent. */
internal class AiAgentExecution(
    private val config: AiConfigStore,
    private val main: AiConfig,
    private val session: AiTaskSession,
    private val state: () -> AiState,
    private val request: suspend (String, AiConfig, JSONArray, JSONArray) -> AiReply,
    private val read: suspend (String, AiCall) -> String,
    private val progress: (AiAgentTeam.Member, (AiAgentRecord) -> AiAgentRecord) -> Unit,
    private val drafts: AgentDraftWorkspace,
) {
    suspend fun run(child: AiAgentTeam.Member): JSONObject {
        val route = state().agentRoutes[child.role]
        val settings = withContext(Dispatchers.IO) { config.agentConfig(main, route) }
        progress(child) { it.copy(model = settings.model) }
        val worker = child.role == "worker"
        val policy = state().policy
        val tools = AiSubagents.tools.filter { policy.permission(it) == AiPermission.Allow }.toMutableList()
        if (worker) {
            tools += AiTool.WriteFile
            if (policy.permission(AiTool.EditFile) != AiPermission.Deny) tools += AiTool.EditFile
        }
        val schemas = JSONArray(tools.map { tool -> AiToolRegistry.definition(tool).schema.also { schema ->
            if (tool == AiTool.WriteFile) schema.getJSONObject("function").apply {
                put("description", "Stage complete UTF-8 content in your private overlay only. Read existing files first.")
                getJSONObject("parameters").getJSONObject("properties").remove("draft_id")
            }
        } })
        val result = AiSubagents.run(listOf(child.role to child.row.task), child.evidence, session, schemas,
            workerPaths = child.paths, ordinal = child.ordinal, steer = child::steer,
            request = { label, messages, definitions -> request(label, settings, messages, definitions) },
            execute = { label, call ->
                val tool = requireNotNull(AiTool.named(call.name))
                val args = JSONObject(call.arguments)
                val path = args.optString("path")
                require(tool in tools && !args.has("draft_id"))
                val target = AiToolRegistry.target(tool, args, "")
                val edits = AiToolRegistry.validateArguments(tool, args, target)
                progress(child) { it.copy(actions = (it.actions + "${tool.wire} ${target.take(320)}").takeLast(32)) }
                if (tool.writes) {
                    require(worker && !state().planningMode && state().policy.permission(tool) != AiPermission.Deny)
                    withContext(Dispatchers.Default) {
                        ensureActive()
                        if (tool == AiTool.EditFile) drafts.edit(child.id, path, requireNotNull(edits))
                        else { require(tool == AiTool.WriteFile && args.get("content") is String); drafts.write(child.id, path, args.getString("content")) }
                    }
                    "Draft staged. No workspace file has changed."
                } else if (tool == AiTool.ReadFile && drafts.owns(child.id, path)) {
                    require(state().policy.permission(tool) == AiPermission.Allow)
                    withContext(Dispatchers.Default) {
                        drafts.readRange(child.id, path) { text ->
                            if (args.has("start_line") || args.has("end_line")) {
                                require(!args.has("offset") && !args.has("limit"))
                                val start = args.optInt("start_line", 1)
                                fileLineRange(text, start, args.optInt("end_line", start + 199))
                            } else {
                                val offset = args.optInt("offset", 0)
                                val limit = args.optInt("limit", 15000)
                                require(offset in 0..text.length && limit in 1..64000)
                                val end = minOf(text.length, offset + minOf(limit, 15000))
                                text.substring(offset, end) + if (offset > 0 || end != text.length)
                                    "\n[Draft range $offset..<$end of ${text.length} characters]" else ""
                            }
                        } ?: "No existing file in this draft."
                    }
                } else read(label, call)
            }, progress = { _, detail -> progress(child) { it.copy(rounds = detail.round, tools = detail.tools, errors = detail.errors) } })
        val row = JSONArray(result).getJSONObject(0)
        if (worker && row.getString("status").startsWith("completed")) {
            val review = drafts.review(child.id)
            row.put("conflicts", JSONArray(review.conflicts))
            row.put("review", withContext(Dispatchers.Default) { JSONArray(review.changes.map { change ->
                JSONObject().put("path", change.path).put("diff", contextExcerpt(fileDiff(change.before?.text.orEmpty(), change.after.orEmpty()), 1800))
            }) })
        }
        return row
    }
}
