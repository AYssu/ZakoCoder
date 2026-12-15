package dev.zakocoder.app.ui

import dev.zakocoder.app.ai.*
import org.junit.Assert.*
import org.junit.Test

class AiConversationActivityTest {
    private fun event(id: String, turn: Int = 1, status: AiToolStatus = AiToolStatus.Succeeded, tool: AiTool = AiTool.ReadFile) =
        AiToolEvent(id, id, tool, tool.wire, "{}", "", "$id.kt", status = status, turn = turn)
    private fun entry(id: String, turn: Int = 1) = AiEntry(id, toolId = id, turn = turn)

    @Test fun resumeLeavesHistoryCollapsedAndSeparatesTheFirstNewToolInTheSameTurn() {
        val old = List(40) { "read-$it" }
        val ids = old + "next"
        val state = AiState(active = true, turn = 1, resumedHistory = old.toSet(),
            timeline = ids.map { entry(it) }, events = ids.map { event(it) })
        val rows = aiDisplayActivity(state, emptySet())
        assertEquals(old, rows.tools.getValue(old.first()).map { it.id })
        assertEquals(listOf(false, true), rows.entries.map { state.isLiveRow(it) })
        assertEquals("next", rows.focusRow(state, "next"))
        val done = aiDisplayActivity(state.copy(active = false, resumedHistory = emptySet()), emptySet())
        assertEquals(ids, done.tools.values.single().map { it.id })
    }

    @Test fun onlyConsecutiveSuccessfulToolsFoldAndKeepOriginalEvents() {
        val reads = listOf(event("read"), event("search", tool = AiTool.SearchFiles))
        val failed = event("failure", status = AiToolStatus.Failed)
        val write = event("write", tool = AiTool.WriteFile, status = AiToolStatus.Waiting)
        val state = AiState(timeline = listOf(entry("read"), entry("search"), entry("failure"), entry("write")), events = reads + failed + write)
        val display = aiDisplayActivity(state, emptySet())
        assertEquals(listOf("read", "failure", "write"), display.entries.map { it.id })
        assertEquals(reads, display.tools.getValue("read"))
        assertFalse(display.tools.containsKey("failure"))
        assertFalse(display.tools.containsKey("write"))
    }

    @Test fun preparationOnlyFoldsKnownMessagesWithinTheSameTurn() {
        val entries = listOf(AiEntry("a", "checkpoint", turn = 1), AiEntry("b", "overview", turn = 1),
            AiEntry("c", "important failure", turn = 1), AiEntry("d", "checkpoint", turn = 2))
        val display = aiDisplayActivity(AiState(timeline = entries), setOf("checkpoint", "overview"))
        assertEquals(listOf("a", "c", "d"), display.entries.map { it.id })
        assertEquals(listOf(entries[0], entries[1]), display.preparation.getValue("a"))
        assertFalse(display.preparation.containsKey("c"))
        assertEquals(listOf(entries[3]), display.preparation.getValue("d"))
    }

    @Test fun readsNeverMergeAcrossTurnsOrAssistantMessages() {
        val events = listOf(event("one"), event("two", turn = 2), event("three", turn = 2))
        val answer = AiEntry("answer", "Answer", role = AiRole.Assistant, turn = 2)
        val display = aiDisplayActivity(AiState(events = events,
            timeline = listOf(entry("one"), entry("two", 2), answer, entry("three", 2))), emptySet())
        assertEquals(4, display.entries.size)
        assertTrue(display.tools.values.all { it.size == 1 })
    }
    @Test fun completedPreparationSharesReadDisclosureWithoutRemovingItsDetails() {
        val prep = AiEntry("prep", "checkpoint", turn = 1)
        val read = event("read")
        val display = aiDisplayActivity(AiState(timeline = listOf(prep, entry("read")), events = listOf(read)), setOf("checkpoint"))
        assertEquals(listOf(prep), display.entries)
        assertEquals(listOf(prep), display.preparation.getValue("prep"))
        assertEquals(listOf(read), display.tools.getValue("prep"))
    }

    @Test fun reasoningKeepsItsPlaceWhilePreparationMovesIntoReadDetails() {
        val prep = AiEntry("prep", "checkpoint", turn = 1)
        val reasoning = AiEntry("thinking", role = AiRole.Assistant, reasoning = "Inspect first", turn = 1)
        val read = event("read")
        val state = AiState(timeline = listOf(prep, reasoning, entry("read")), events = listOf(read))
        val display = aiDisplayActivity(state, setOf("checkpoint"))
        assertEquals(listOf(reasoning, entry("read")), display.entries)
        assertEquals(listOf(prep), display.preparation.getValue("read"))
        val warning = AiEntry("warning", "Important failure", turn = 1)
        val blocked = aiDisplayActivity(state.copy(timeline = listOf(prep, reasoning, warning, entry("read"))), setOf("checkpoint"))
        assertTrue(blocked.entries.contains(prep))
        assertEquals(listOf(prep), blocked.preparation.getValue("prep"))
        assertFalse(blocked.preparation.containsKey("read"))
    }

    @Test fun consecutivePlanReadSearchWriteAndCommandShareOneGroupInOriginalOrder() {
        val events = listOf(event("plan", tool = AiTool.UpdatePlan), event("read"),
            event("search", tool = AiTool.SearchFiles), event("write", tool = AiTool.WriteFile),
            event("command", tool = AiTool.RunCommand))
        val display = aiDisplayActivity(AiState(events = events, timeline = events.map { entry(it.id) }), emptySet())
        assertEquals(listOf(entry("plan")), display.entries)
        assertEquals(events, display.tools.getValue("plan"))
    }

    @Test fun successfulQuestionAndUnknownToolsRemainExplicitAndSeparateGroups() {
        val events = listOf(event("before"), event("question", tool = AiTool.AskUser),
            event("middle", tool = AiTool.WriteFile), event("unknown").copy(tool = null, name = "custom_tool"),
            event("after", tool = AiTool.UpdatePlan))
        val display = aiDisplayActivity(AiState(events = events, timeline = events.map { entry(it.id) }), emptySet())
        assertEquals(events.map { it.id }, display.entries.map { it.id })
        assertEquals(setOf("before", "middle", "after"), display.tools.keys)
        assertTrue(display.tools.values.all { it.size == 1 })
    }

    @Test fun everyNonSuccessfulStatusRemainsOutsideTheCollapsedGroup() {
        val statuses = AiToolStatus.entries.filter { it != AiToolStatus.Succeeded }
        val events = statuses.mapIndexed { index, status -> event("state-$index", status = status, tool = AiTool.RunCommand) }
        val display = aiDisplayActivity(AiState(events = events, timeline = events.map { entry(it.id) }), emptySet())
        assertEquals(events.map { it.id }, display.entries.map { it.id })
        assertTrue(display.tools.isEmpty())
    }

    @Test fun bodyTextAndMismatchedEventTurnNeverDisappearInsideAGroup() {
        val events = listOf(event("before", tool = AiTool.UpdatePlan), event("with-body", tool = AiTool.WriteFile),
            event("mismatch", turn = 2), event("after", tool = AiTool.RunCommand))
        val body = entry("with-body").copy(text = "Important explanation", role = AiRole.Assistant)
        val timeline = listOf(entry("before"), body, entry("mismatch"), entry("after"))
        val display = aiDisplayActivity(AiState(events = events, timeline = timeline), emptySet())
        assertEquals(timeline, display.entries)
        assertEquals(setOf("before", "after"), display.tools.keys)
    }

    @Test fun preparationAttachesToCompletedPlanAndWriteWithoutLosingDetails() {
        val prep = AiEntry("prep", "checkpoint", turn = 1)
        val events = listOf(event("plan", tool = AiTool.UpdatePlan), event("write", tool = AiTool.WriteFile))
        val display = aiDisplayActivity(AiState(events = events, timeline = listOf(prep) + events.map { entry(it.id) }), setOf("checkpoint"))
        assertEquals(listOf(prep), display.entries)
        assertEquals(listOf(prep), display.preparation.getValue("prep"))
        assertEquals(events, display.tools.getValue("prep"))
    }

    @Test fun emptyToolResponseMessagesDoNotSplitActualConsecutiveOperations() {
        val first = event("plan", tool = AiTool.UpdatePlan)
        val second = event("read")
        val empty = AiEntry("transport", role = AiRole.Assistant, turn = 1)
        val state = AiState(timeline = listOf(entry("plan"), empty, entry("read")), events = listOf(first, second))
        val display = aiDisplayActivity(state, emptySet())
        assertEquals(listOf(entry("plan")), display.entries)
        assertEquals(listOf(first, second), display.tools.getValue("plan"))
        assertEquals(3, state.timeline.size)
        val visible = aiDisplayActivity(state.copy(timeline = listOf(entry("plan"), empty.copy(text = "Explanation"), entry("read"))), emptySet())
        assertEquals(3, visible.entries.size)
    }

    @Test fun liveToolsKeepTheSameGroupWhenEachReadCompletes() {
        val one = event("one", status = AiToolStatus.Running)
        fun display(events: List<AiToolEvent>, active: Boolean = true) = aiDisplayActivity(
            AiState(active = active, turn = 1, timeline = events.map { entry(it.id) }, events = events), emptySet())
        val initial = display(listOf(one))
        val second = event("two", status = AiToolStatus.Running)
        val running = display(listOf(one.copy(status = AiToolStatus.Succeeded), second))
        val completed = display(listOf(one.copy(status = AiToolStatus.Succeeded), second.copy(status = AiToolStatus.Succeeded)))
        assertEquals(listOf("one"), initial.entries.map { it.id })
        assertEquals(initial.entries, running.entries)
        assertEquals(running.entries, completed.entries)
        assertEquals(listOf("one", "two"), running.tools.getValue("one").map { it.id })
        assertEquals(completed.tools, display(completed.tools.getValue("one"), active = false).tools)
    }

    @Test fun pendingDecisionsAndErrorsNeverEnterALiveCollapsedGroup() {
        val events = listOf(event("read", status = AiToolStatus.Running),
            event("approval", status = AiToolStatus.Waiting), event("error", status = AiToolStatus.Failed))
        val display = aiDisplayActivity(AiState(active = true, turn = 1,
            timeline = events.map { entry(it.id) }, events = events), emptySet())
        assertEquals(listOf("read", "approval", "error"), display.entries.map { it.id })
        assertEquals(setOf("read"), display.tools.keys)
    }

    @Test fun toolRoundCommentaryNeverAcquiresFinalAnswerActions() {
        val progress = AiEntry("progress", "Read the file first", role = AiRole.Assistant, turn = 1)
        val empty = AiEntry("transport", role = AiRole.Assistant, turn = 1)
        val state = AiState(turn = 1, timeline = listOf(progress, entry("read"), empty), events = listOf(event("read")))
        val display = aiDisplayActivity(state, emptySet())
        assertTrue("No answer exists after the tool result", display.finalAnswers().isEmpty())
        assertTrue("Ending or pausing a tool-only task must not turn commentary into an answer", display.answerActionIds(state).isEmpty())
        assertEquals("Progress remains available to read and select", progress, display.entries.first())
    }

    @Test fun finalActionsAppearOnlyAfterTheWholeTaskFinishesAndStayOnItsLastAnswer() {
        val progress = AiEntry("progress", "Inspecting", role = AiRole.Assistant, turn = 1)
        val answer = AiEntry("answer", "Finished", role = AiRole.Assistant, turn = 1)
        val state = AiState(active = true, turn = 1, timeline = listOf(progress, entry("read"), answer), events = listOf(event("read")))
        val display = aiDisplayActivity(state, emptySet())
        assertEquals(mapOf(1 to answer), display.finalAnswers())
        assertTrue(display.answerActionIds(state).isEmpty())
        assertEquals(setOf("answer"), display.answerActionIds(state.copy(active = false)))
        assertTrue(display.answerActionIds(state.copy(active = false,
            questionContinuation = AiQuestionContinuation("question", "call", "[]", 0))).isEmpty())
        assertEquals(setOf("answer"), display.answerActionIds(state.copy(turn = 2)))
    }

    @Test fun preparationGroupedWithToolsCannotLeaveActionsOnEarlierCommentary() {
        val progress = AiEntry("progress", "Preparing to inspect", role = AiRole.Assistant, turn = 1)
        val prep = AiEntry("prep", "checkpoint", turn = 1)
        val state = AiState(turn = 1, timeline = listOf(progress, prep, entry("read")), events = listOf(event("read")))
        val display = aiDisplayActivity(state, setOf("checkpoint"))
        assertTrue(display.tools.containsKey("prep"))
        assertTrue(display.finalAnswers().isEmpty())
        assertTrue(display.answerActionIds(state).isEmpty())
    }

    @Test fun resumedHistoryKeepsOnlyOneAnswerPerTurnAndRetainsReasoningOnlyAnswer() {
        val oldProgress = AiEntry("old-progress", "Inspecting", role = AiRole.Assistant, turn = 1)
        val oldAnswer = oldProgress.copy(id = "old-answer", text = "Done")
        val thinking = AiEntry("reasoning-only", role = AiRole.Assistant, reasoning = "Retained explanation", turn = 2)
        val state = AiState(turn = 2, timeline = listOf(oldProgress, entry("read"), oldAnswer, thinking), events = listOf(event("read")))
        val display = aiDisplayActivity(state, emptySet())
        assertEquals(setOf("old-answer", "reasoning-only"), display.answerActionIds(state))
        assertEquals(setOf("old-answer"), display.answerActionIds(state.copy(active = true)))
    }

    @Test fun adjacentProviderReasoningSharesOneStableRowWithoutChangingHistory() {
        val first = AiEntry("first", role = AiRole.Assistant, reasoning = "Inspect the implementation", turn = 1)
        val second = first.copy(id = "second", reasoning = "Check the regression")
        val state = AiState(turn = 1, timeline = listOf(first, second))
        val display = aiDisplayActivity(state, emptySet())
        assertEquals(listOf("first"), display.entries.map { it.id })
        assertEquals("Inspect the implementation\n\nCheck the regression", display.entries.single().reasoning)
        assertEquals(listOf(first, second), display.reasoning.getValue("first"))
        assertEquals(listOf(first, second), state.timeline)
        assertEquals("first", display.focusRow(state, "second"))
        assertTrue(display.containsEntry("first", "second"))
        assertEquals(setOf("first"), display.answerActionIds(state))
    }

    @Test fun reasoningRunCanEndInItsBodyButNeverAbsorbLaterReasoning() {
        val first = AiEntry("first", role = AiRole.Assistant, reasoning = "First part", turn = 1)
        val answer = first.copy(id = "answer", reasoning = "Second part", text = "Answer and a project/path.kt")
        val later = first.copy(id = "later", reasoning = "A different section")
        val state = AiState(turn = 1, timeline = listOf(first, answer, later))
        val display = aiDisplayActivity(state, emptySet())
        assertEquals(listOf("first", "later"), display.entries.map { it.id })
        assertEquals(answer.text, display.entries.first().text)
        assertEquals("First part\n\nSecond part", display.entries.first().reasoning)
        assertEquals(later, display.entries.last())
        assertEquals("first", display.focusRow(state, "answer"))
        assertEquals(listOf(first, answer), display.reasoning.getValue("first"))
    }

    @Test fun reasoningNeverMergesAcrossBodyToolsUsersNoticesImagesOrTurns() {
        val first = AiEntry("first", role = AiRole.Assistant, reasoning = "First part", turn = 1)
        val last = first.copy(id = "last", reasoning = "Last part")
        val boundaries = listOf(
            AiEntry("body", text = "Visible answer", role = AiRole.Assistant, turn = 1),
            entry("tool"),
            AiEntry("user", text = "A correction", role = AiRole.User, turn = 1),
            AiEntry("notice", text = "Important notice", turn = 1),
        )
        boundaries.forEach { boundary ->
            val state = AiState(timeline = listOf(first, boundary, last))
            val display = aiDisplayActivity(state, emptySet())
            assertEquals("Boundary ${boundary.id}", state.timeline, display.entries)
            assertTrue(display.reasoning.isEmpty())
        }
        val separateTurns = listOf(first, last.copy(turn = 2))
        assertEquals(separateTurns, aiDisplayActivity(AiState(timeline = separateTurns), emptySet()).entries)
        val withImage = first.copy(images = listOf(AiImageAttachment("00000000-0000-0000-0000-000000000001", "image.jpg", "image/jpeg", 1, 1, 4)))
        assertEquals(listOf(withImage, last), aiDisplayActivity(AiState(timeline = listOf(withImage, last)), emptySet()).entries)
        // A body already present on the first entry ends its section even if it has reasoning.
        val finished = first.copy(text = "Finished answer")
        assertEquals(listOf(finished, last), aiDisplayActivity(AiState(timeline = listOf(finished, last)), emptySet()).entries)
    }

    @Test fun groupedReasoningFollowsTheActualLiveSourceAndStopsWhenAnswerStarts() {
        val first = AiEntry("first", role = AiRole.Assistant, reasoning = "First part", turn = 1)
        val live = first.copy(id = "live", reasoning = "Live part")
        val state = AiState(active = true, turn = 1, reasoningEntryId = "live", timeline = listOf(first, live))
        val display = aiDisplayActivity(state, emptySet())
        assertTrue(display.reasoningStreaming(state, "first"))
        assertFalse(display.reasoningStreaming(state, "unrelated"))
        assertFalse(display.reasoningStreaming(state.copy(active = false), "first"))
        assertFalse(display.reasoningStreaming(state.copy(reasoningEntryId = null), "first"))
        val answered = aiDisplayActivity(state.copy(timeline = listOf(first, live.copy(text = "Visible response"))), emptySet())
        assertEquals(display.entries.single().id, answered.entries.single().id)
        assertTrue(answered.containsEntry("first", "live"))
        assertFalse(answered.reasoningStreaming(state.copy(reasoningEntryId = null), "first"))
    }

    @Test fun missingOrTruncatedReasoningAndInvisibleTransportDoNotLoseRetainedParts() {
        val first = AiEntry("first", role = AiRole.Assistant, reasoningTruncated = true, turn = 1)
        val emptyTransport = first.copy(id = "empty", reasoningTruncated = false)
        val last = first.copy(id = "last", reasoning = "Retained public reasoning", reasoningTruncated = false)
        val state = AiState(timeline = listOf(first, emptyTransport, last))
        val display = aiDisplayActivity(state, emptySet())
        assertEquals("Retained public reasoning", display.entries.single().reasoning)
        assertTrue(display.entries.single().reasoningTruncated)
        assertEquals(listOf(first, last), display.reasoning.getValue("first"))
        assertEquals(3, state.timeline.size)
    }

    @Test fun completedToolsAfterGroupedReasoningStillPreventFinalAnswerActions() {
        val first = AiEntry("first", role = AiRole.Assistant, reasoning = "First part", turn = 1)
        val second = first.copy(id = "second", reasoning = "Second part")
        val state = AiState(turn = 1, timeline = listOf(first, second, entry("read")), events = listOf(event("read")))
        val display = aiDisplayActivity(state, emptySet())
        assertEquals(listOf("first", "read"), display.entries.map { it.id })
        assertTrue(display.answerActionIds(state).isEmpty())
        assertEquals("first", display.focusRow(state, "second"))
        assertEquals("read", display.focusRow(state, "read"))
    }

}
