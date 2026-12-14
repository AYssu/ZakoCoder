package dev.zakocoder.app.ai

import org.junit.Assert.*
import org.junit.Test

class ResumeProgressTest {
    @Test fun onlyLinkedLocalWritesCountAndMissingExitIsNotSuccess() {
        fun event(id: String, tool: AiTool, status: AiToolStatus, turn: Int = 2) =
            AiToolEvent(id, id, tool, tool.wire, "{}", "", "main.kt", status, turn = turn)
        val events = listOf(event("old", AiTool.WriteFile, AiToolStatus.Succeeded, 1).copy(target = "old.kt"),
            event("save", AiTool.WriteFile, AiToolStatus.Succeeded), event("edit", AiTool.EditFile, AiToolStatus.Succeeded),
            event("denied", AiTool.WriteFile, AiToolStatus.Denied), event("unknown", AiTool.RunCommand, AiToolStatus.Succeeded),
            event("interrupted", AiTool.EditFile, AiToolStatus.Incomplete), event("orphan", AiTool.EditFile, AiToolStatus.Succeeded).copy(target = "other.kt"))
        val state = AiState(projectId = "local", turn = 2, events = events,
            timeline = events.dropLast(1).map { AiEntry(it.id, toolId = it.id, turn = it.turn) },
            agentRecords = listOf(AiAgentRecord("worker", "parent", 2, "worker", "edit", drafts = listOf("draft.kt")),
                AiAgentRecord("old", "parent", 1, "worker", "edit", drafts = listOf("old.kt"))))
        val result = resumeProgress(state)
        assertEquals(1, result.written); assertEquals(1, result.drafts)
        assertEquals(listOf("unknown", "interrupted"), result.review.map { it.id })
        assertTrue(resumeProgress(state.copy(events = emptyList())).limited)
    }
}
