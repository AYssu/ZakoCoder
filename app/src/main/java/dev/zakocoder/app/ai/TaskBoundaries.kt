package dev.zakocoder.app.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** A request can refresh evidence, but never change the task that owns it. */
internal class TaskBoundaries(private val project: String, private val conversation: String,
    private val turn: Int, private val owner: String) {
    fun needsSnapshot(current: AiTaskResume?, budget: AiTokenBudget) =
        current == null || budget.shouldCompress || current.uncertain

    suspend fun capture(messages: JSONArray, start: Int, request: String, readOnly: Boolean) =
        withContext(Dispatchers.Default) { AiTaskResume.capture(messages, start, turn, project, conversation, owner, request, readOnly) }
}

/** Chooses which checks may be proposed. The controller still owns approval, execution and cancellation. */
internal class VerificationPlan(initial: AiState, private val turn: Int, resumed: Boolean) {
    private var last = if (resumed) initial.events.lastOrNull { changed(initial, it) }?.id else null
    private var passes = 0
    private val denied = initial.events.filter { it.turn == turn && it.tool == AiTool.RunCommand && it.status == AiToolStatus.Denied }
        .mapTo(mutableSetOf()) { it.target }

    fun denied(command: String) { denied += command }

    private fun changed(state: AiState, event: AiToolEvent) = event.turn == turn &&
        (event.status == AiToolStatus.Succeeded && event.tool in setOf(AiTool.WriteFile, AiTool.EditFile) ||
            event.tool == AiTool.RunCommand && verificationKind(event.target) == AiVerificationKind.Other &&
            state.commandChanges.any { it.id.startsWith(event.id + ":") && it.before != it.after })

    suspend fun next(state: AiState, suggest: suspend () -> List<String>): List<String> {
        if (!state.autoVerify || state.planningMode || passes >= 2 || state.turn != turn ||
            state.policy.permission(AiTool.ReadFile) != AiPermission.Allow || state.policy.permission(AiTool.RunCommand) == AiPermission.Deny) return emptyList()
        val events = state.events.filter { it.turn == turn }
        val recent = events.indexOfLast { changed(state, it) }
        if (recent < 0 || last == events[recent].id) return emptyList()
        last = events[recent].id
        val prior = events.drop(recent + 1).filter { it.tool == AiTool.RunCommand }.map { it.target }.toSet()
        val checks = suggest().filterNot { it in prior || it in denied }.take(2)
        if (checks.isNotEmpty()) passes++
        return checks
    }
}
