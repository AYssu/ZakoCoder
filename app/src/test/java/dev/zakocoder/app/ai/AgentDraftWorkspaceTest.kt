package dev.zakocoder.app.ai

import dev.zakocoder.app.ai.AiFileFailure.Reason
import dev.zakocoder.app.editor.FileBaseline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class AgentDraftWorkspaceTest {
    private fun base(path: String, text: String) = FileBaseline("project", path, text, "digest:$text", false)

    private inline fun rejected(reason: Reason, action: () -> Unit) {
        try {
            action()
            fail("Expected $reason")
        } catch (error: AiFileFailure) {
            assertEquals(reason, error.reason)
        }
    }

    @Test fun onlyDeclaredReadFilesCanBeChangedAndOwnDraftIsImmediatelyVisible() = runBlocking {
        val project = mapOf("a" to base("a", "abc"), "b" to base("b", "old"))
        val drafts = AgentDraftWorkspace("project") { project[it] }
        drafts.reserve("one", listOf("a", "new"))
        drafts.reserve("two", listOf("b"))
        rejected(Reason.READ_REQUIRED) { drafts.write("one", "a", "replacement") }
        rejected(Reason.READ_REQUIRED) { drafts.delete("one", "a") }
        rejected(Reason.INVALID_PATH) { drafts.read("two", "a") }
        rejected(Reason.INVALID_PATH) { drafts.write("one", "b", "replacement") }
        rejected(Reason.INVALID_PATH) { drafts.write("one", "elsewhere", "new") }
        assertEquals("abc", drafts.read("one", "a"))
        drafts.edit("one", "a", listOf(AiTextEdit("b", "BBB")))
        assertEquals("aBBBc", drafts.read("one", "a"))
        rejected(Reason.EDIT_AMBIGUOUS) { drafts.edit("one", "a", listOf(AiTextEdit("BB", "b"))) }
        drafts.edit("one", "a", listOf(AiTextEdit("BBB", "B")))
        drafts.write("one", "new", "")
        drafts.read("two", "b")
        drafts.delete("two", "b")
        assertNull(drafts.read("two", "b"))
        val edits = drafts.review("one").changes
        assertEquals(listOf("a", "new"), edits.map { it.path })
        assertEquals(listOf("aBc", ""), edits.map { it.after })
        assertSame(project["a"], edits.first().before)
        assertNull(edits.last().before)
        assertNull(drafts.review("two").changes.single().after)
        assertEquals("abc", project["a"]?.text)
        assertEquals("old", project["b"]?.text)
        assertFalse(project.containsKey("new"))
    }

    @Test fun invalidRangeDoesNotUnlockChangesUntilAnExistingFileWasActuallyRead() = runBlocking {
        val drafts = AgentDraftWorkspace("project") { if (it == "a") base(it, "first\nsecond") else null }
        drafts.reserve("one", listOf("a", "new"))
        assertThrows(IllegalArgumentException::class.java) {
            drafts.readRange("one", "a") { fileLineRange(it, 3, 4) }
        }
        rejected(Reason.READ_REQUIRED) { drafts.write("one", "a", "replacement") }
        rejected(Reason.READ_REQUIRED) { drafts.edit("one", "a", listOf(AiTextEdit("first", "modified"))) }
        rejected(Reason.READ_REQUIRED) { drafts.delete("one", "a") }
        assertNull(drafts.readRange("one", "new") { error("No text to extract") })
        assertTrue(drafts.changes().isEmpty())
        assertEquals("second", drafts.readRange("one", "a") { it.substring(6) })
        drafts.edit("one", "a", listOf(AiTextEdit("second", "modified")))
        assertEquals("first\nmodified", drafts.read("one", "a"))
    }

    @Test fun noOpsAndRevertedDraftsLeaveNoChangesToReview() = runBlocking {
        val drafts = AgentDraftWorkspace("project") { if (it == "a") base(it, "old") else null }
        drafts.reserve("one", listOf("a", "new"))
        drafts.read("one", "a")
        drafts.delete("one", "a")
        drafts.write("one", "a", "old")
        drafts.write("one", "new", "")
        drafts.delete("one", "new")
        assertTrue(drafts.review().changes.isEmpty())
        assertNull(drafts.read("one", "new"))
    }

    @Test fun reviewReportsEveryStaleBaselineWithoutRebasingOrReadingUnrelatedFiles() = runBlocking {
        val project = mutableMapOf("a" to base("a", "A"), "b" to base("b", "B"), "d" to base("d", "D"))
        val reads = mutableListOf<String>()
        val drafts = AgentDraftWorkspace("project") { reads += it; project[it] }
        drafts.reserve("one", listOf("a", "b", "d"))
        drafts.reserve("two", listOf("new"))
        drafts.read("one", "a")
        drafts.read("one", "b")
        drafts.write("one", "a", "new A")
        drafts.delete("one", "b")
        drafts.write("two", "new", "created")
        project["a"] = project.getValue("a").copy(bom = true, digest = "digest with BOM")
        project.remove("b")
        project["d"] = base("d", "unrelated edit")
        project["new"] = base("new", "created elsewhere")
        reads.clear()
        assertEquals(listOf("a", "b", "new"), drafts.review().conflicts)
        assertEquals(listOf("a", "b", "new"), reads)
        drafts.reserve("one", listOf("b", "d", "a"))
        assertEquals(listOf("a", "b"), drafts.review("one").conflicts)
        assertEquals("new A", drafts.read("one", "a"))
    }

    @Test fun partialApplyRetriesOnlyRemainingChangesAndRejectsStaleReceipts() = runBlocking {
        val drafts = AgentDraftWorkspace("project") { null }
        drafts.reserve("one", listOf("a", "b"))
        drafts.write("one", "a", "first")
        drafts.write("one", "b", "second")
        val old = drafts.review().changes
        drafts.applied(old.first())
        assertEquals(listOf("b"), drafts.review().changes.map { it.path })
        drafts.release("one")
        drafts.reserve("one", listOf("b"))
        drafts.write("one", "b", "second")
        rejected(Reason.FILE_CONFLICT) { drafts.applied(old.last()) }
        assertEquals("second", drafts.read("one", "b"))
    }

    @Test fun malformedAndProtectedDeclarationsFailBeforeAnyReaderInvocation() = runBlocking {
        val drafts = AgentDraftWorkspace("project") { error("Unexpected read") }
        for (path in listOf("", "../x", "/a", "a//x", "a/./x", "a/", "a\\x", "a\nx", "a\u0000x", "a/..", "attachment:1", "C:/x", "x".repeat(501))) {
            rejected(Reason.INVALID_PATH) { drafts.reserve("one", listOf("a", path)) }
        }
        for (path in listOf(".git/config", "src/.env.dev", "etc/.SSH/id", "keys/sign.jks", "local.properties")) {
            rejected(Reason.PROTECTED_PATH) { drafts.reserve("one", listOf("a", path)) }
        }
        for (path in listOf("a", "A", "a/child")) {
            rejected(Reason.FILE_CONFLICT) { drafts.reserve("one", listOf("a", path)) }
        }
        rejected(Reason.FILE_CONFLICT) { drafts.reserve("one", listOf("café", "cafe\u0301")) }
    }

    @Test fun failedDispatchReleasesEntireBatchAndNeverTreatsUnreadableAsAbsent() = runBlocking {
        var failure = true
        val drafts = AgentDraftWorkspace("project") {
            if (it == "b" && failure) throw java.io.IOException()
            if (it == "other") base(it, "").copy(projectId = "other") else null
        }
        try {
            drafts.reserve("one", listOf("a", "b"))
            fail("Unreadable file")
        } catch (_: java.io.IOException) { }
        rejected(Reason.FILE_CONFLICT) { drafts.reserve("one", listOf("other")) }
        failure = false
        drafts.reserve("two", listOf("a", "b"))
        drafts.write("two", "b", "new")
        failure = true
        try {
            drafts.review()
            fail("Unreadable during review")
        } catch (_: java.io.IOException) { }
        assertEquals("new", drafts.read("two", "b"))
    }

    @Test fun concurrentAllocationIsExclusiveAndCancellationReleasesItsWholeClaim() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val drafts = AgentDraftWorkspace("project") { if (it == "dir/a") gate.await(); null }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { drafts.reserve("one", listOf("dir/a", "b")) }
        rejected(Reason.FILE_CONFLICT) { drafts.reserve("two", listOf("free", "B")) }
        rejected(Reason.FILE_CONFLICT) { drafts.reserve("two", listOf("dir")) }
        drafts.reserve("three", listOf("free"))
        rejected(Reason.INVALID_PATH) { drafts.write("one", "b", "too early") }
        job.cancelAndJoin()
        gate.complete(Unit)
        drafts.reserve("two", listOf("dir/a", "b"))
        assertTrue(drafts.owns("two", "dir/a"))
        assertTrue(drafts.owns("three", "free"))
    }

    @Test fun lateNonCooperativeReadCannotUndoAReplacementAllocation() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var first = true
        val drafts = AgentDraftWorkspace("project") {
            if (first) {
                first = false
                withContext(NonCancellable) { gate.await() }
            }
            null
        }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { drafts.reserve("one", listOf("a")) }
        job.cancel()
        drafts.release("one")
        drafts.reserve("two", listOf("a"))
        drafts.write("two", "a", "kept")
        gate.complete(Unit)
        job.join()
        assertEquals("kept", drafts.read("two", "a"))
    }

    @Test fun concurrentRevisionsInvalidateReviewWhileReaderIsSuspended() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var block = false
        val drafts = AgentDraftWorkspace("project") { if (block) gate.await(); null }
        drafts.reserve("one", listOf("a"))
        drafts.write("one", "a", "first")
        block = true
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            rejected(Reason.FILE_CONFLICT) { drafts.review() }
        }
        drafts.write("one", "a", "second")
        gate.complete(Unit)
        job.join()
        assertEquals("second", drafts.review().changes.single().after)
    }

    @Test fun fileAndWorkspaceLimitsRejectAtomically() = runBlocking {
        val drafts = AgentDraftWorkspace("project") { null }
        drafts.reserve("one", listOf("a", "b", "c", "d", "e"))
        drafts.write("one", "a", "kept")
        rejected(Reason.FILE_UNSUPPORTED) { drafts.write("one", "a", "\u0000") }
        rejected(Reason.FILE_UNSUPPORTED) { drafts.write("one", "a", "\uD800") }
        rejected(Reason.FILE_LIMIT) { drafts.write("one", "a", "a".repeat(20_001)) }
        rejected(Reason.FILE_LIMIT) { drafts.write("one", "a", "\n".repeat(20_000)) }
        rejected(Reason.FILE_LIMIT) { drafts.write("one", "a", ("界".repeat(4095) + "\n").repeat(100)) }
        assertEquals("kept", drafts.read("one", "a"))
        val megabyte = ("x".repeat(4095) + "\n").repeat(256)
        for (path in listOf("b", "c", "d")) drafts.write("one", path, megabyte)
        rejected(Reason.FILE_LIMIT) { drafts.write("one", "e", megabyte) }
        assertNull(drafts.read("one", "e"))
        drafts.delete("one", "a")
        drafts.write("one", "e", megabyte)
        assertEquals(4, drafts.changes().size)
    }
}
