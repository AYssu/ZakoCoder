package dev.zakocoder.app.ai

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class WorkspaceTasksTest {
    private val owner = UUID.randomUUID().toString()
    private val parent = WorkspaceTask(project = owner, text = "build")
    private val child = WorkspaceTask(project = owner, text = "test", after = parent.id)
    private val grandchild = WorkspaceTask(project = owner, text = "review", after = child.id)
    private val independent = WorkspaceTask(project = owner, text = "other")
    private val rows = listOf(parent, child, grandchild, independent)

    @Test fun onlyCompletionUnblocksChildrenAndLateAdditionsStayOutsideBatch() {
        WorkspaceTasks.validate(rows)
        for (status in listOf(WorkspaceTaskStatus.Failed, WorkspaceTaskStatus.Cancelled, WorkspaceTaskStatus.Interrupted, WorkspaceTaskStatus.Waiting)) {
            val updated = WorkspaceTasks.update(rows, parent.id, status)
            assertEquals(WorkspaceTaskStatus.Blocked, updated[1].status)
            assertEquals(WorkspaceTaskStatus.Blocked, updated[2].status)
            assertNull(WorkspaceTasks.next(updated, setOf(parent.id, child.id, grandchild.id)))
            assertEquals(independent, WorkspaceTasks.next(updated, rows.map { it.id }.toSet()))
        }
        assertEquals(child, WorkspaceTasks.next(WorkspaceTasks.update(rows, parent.id, WorkspaceTaskStatus.Completed), setOf(child.id)))
    }
    @Test fun finalReplyCannotPromoteAnUnverifiedCheckOrDraft() {
        val command = AiToolEvent("abc", "cmd", AiTool.RunCommand, "run_command", "{}", "", "npm test", AiToolStatus.Succeeded, turn = 1)
        val completed = AiState(turn = 1, phase = AiPhase.Completed, timeline = listOf(AiEntry("abc", toolId = "abc", turn = 1)), events = listOf(command))
        assertEquals(WorkspaceTaskStatus.Interrupted, workspaceOutcome(completed))
        assertEquals(WorkspaceTaskStatus.Failed, workspaceOutcome(completed.copy(events = listOf(command.copy(exitCode = 1)))))
        assertEquals(WorkspaceTaskStatus.Completed, workspaceOutcome(completed.copy(events = listOf(command.copy(exitCode = 0)))))
        val draft = AiAgentRecord("worker", "parent", 1, "worker", "edit", status = "completed", drafts = listOf("a.kt"))
        assertEquals(WorkspaceTaskStatus.Failed, workspaceOutcome(completed.copy(agentRecords = listOf(draft))))
    }
    @Test fun invalidOrderingOrOwnershipCannotBeLoaded() {
        for (invalid in listOf(listOf(child, parent), listOf(parent, parent), listOf(parent.copy(after = parent.id)),
            listOf(parent.copy(text = " ")), listOf(parent.copy(project = "missing")))) {
            assertThrows(IllegalArgumentException::class.java) { WorkspaceTasks.validate(invalid) }
        }
    }
}
