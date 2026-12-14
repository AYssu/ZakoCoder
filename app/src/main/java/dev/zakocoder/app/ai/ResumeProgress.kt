package dev.zakocoder.app.ai

/** Only local, linked receipts from the interrupted turn. A draft is never evidence of a write. */
internal data class ResumeProgress(val written: Int, val review: List<AiToolEvent>, val drafts: Int, val limited: Boolean)

internal fun resumeProgress(state: AiState): ResumeProgress {
    val linked = state.timeline.filter { it.turn == state.turn && it.id == it.toolId }.mapTo(hashSetOf()) { it.id }
    val events = state.events.filter { it.turn == state.turn && it.id in linked && it.name == it.tool?.wire }
    val files = state.changes.filter { it.turn == state.turn && it.after.projectId == state.projectId }
        .mapTo(mutableSetOf()) { it.path }
    val review = mutableListOf<AiToolEvent>()
    for (event in events) {
        val write = event.tool == AiTool.EditFile || event.tool == AiTool.WriteFile
        val command = event.tool == AiTool.RunCommand || event.tool == AiTool.DeviceShell
        when {
            event.status == AiToolStatus.Denied -> continue
            event.status == AiToolStatus.Failed || (event.status != AiToolStatus.Succeeded && event.tool?.writes == true) ||
                (command && event.exitCode != 0) -> review.add(event)
            write && event.status == AiToolStatus.Succeeded && event.target.isNotBlank() -> files.add(event.target)
        }
    }
    val drafts = state.agentRecords.filter { it.turn == state.turn && it.role == "worker" }.sumOf { it.drafts.size }
    return ResumeProgress(files.size, review, drafts, state.historyTrimmed || state.commandReviewLimited || linked.size != events.size)
}
