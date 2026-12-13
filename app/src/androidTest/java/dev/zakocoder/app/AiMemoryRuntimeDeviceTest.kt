package dev.zakocoder.app

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.memory.*
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import org.json.JSONArray
import okhttp3.mockwebserver.MockResponse

/** Real private storage, TLS transport and aftercare scheduling; no user credentials or projects. */
class AiMemoryRuntimeDeviceTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val evidence = "以后请使用中文回答"
    private val change = """{"changes":[{"operation":"create","title":"回复语言","content":"回答使用中文。","scope":"global","category":"preference","evidenceQuote":"以后请使用中文回答","reason":"用户明确要求"}]}"""
    private suspend fun await(condition: () -> Boolean) = withTimeout(30_000) { while (!condition()) delay(30) }

    private class Harness(val fixture: AiDeviceTest.Fixture, base: android.content.Context) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val context = object : ContextWrapper(base) {
            override fun getNoBackupFilesDir() = File(fixture.root, "runtime-private").apply { mkdirs() }
        }
        val memory = MemoryController(context, scope)
        var permission = AiPermission.Allow
        var state = AiState(projectId = "runtime-project", conversationId = "fixture-conversation", turn = 1,
            phase = AiPhase.Completed, timeline = listOf(
                AiEntry("u", "以后请使用中文回答", role = AiRole.User, turn = 1),
                AiEntry("a", "好的，后续回答使用中文。", role = AiRole.Assistant, turn = 1)))
        val runtime = AiMemoryRuntime(context, memory, scope, fixture.transport,
            configuration = { withContext(Dispatchers.IO) { fixture.config.load() } }, current = { state },
            workspace = { it }, policy = { AiPolicy(default = permission, overrides = mapOf(AiTool.SearchMemory to AiPermission.Allow)) },
            proxy = { "" }, usage = { _, _, _ -> })
        override fun close() { scope.cancel() }
    }

    @Test(timeout = 60_000) fun automationOffDoesNotRequestAndManualReviewPersistsEvidence() = runBlocking {
        AiDeviceTest.Fixture(base).use { fixture -> Harness(fixture, base).use { h ->
            h.memory.load().join()
            h.runtime.completed(h.state, evidence, fixture.config.load())
            delay(1300)
            assertEquals(0, fixture.server.requestCount)
            fixture.enqueue(change)
            h.runtime.organize()
            await { h.memory.state.value.activity.phase == MemoryActivityPhase.Completed }
            val proposal = h.memory.state.value.entries.single()
            assertTrue(proposal.pending)
            assertFalse(proposal.enabled)
            assertEquals(evidence, proposal.evidence)
            assertTrue(h.memory.state.value.activity.usageReported.not())
            h.memory.acceptProposal(proposal.id).join()
            val loaded = MemoryRepository(h.context).load().single()
            assertFalse(loaded.pending)
            assertEquals(evidence, loaded.evidence)
            assertEquals(1, fixture.server.requestCount)
        } }
    }

    @Test(timeout = 60_000) fun askPolicyWithAutoApplyStillProducesOnlyPendingSuggestions() = runBlocking {
        AiDeviceTest.Fixture(base).use { fixture -> Harness(fixture, base).use { h ->
            h.memory.load().join()
            h.memory.setAutoApply(true).join()
            h.permission = AiPermission.Ask
            fixture.enqueue(change)
            h.runtime.organize()
            await { h.memory.state.value.activity.phase == MemoryActivityPhase.Completed }
            assertTrue(h.memory.state.value.entries.single().pending)
            assertTrue(h.memory.searchFor("回复语言").isEmpty())
        } }
    }

    @Test(timeout = 60_000) fun changedAccountPausesOldQueueAndRestoringAccountAllowsExplicitRetry() = runBlocking {
        AiDeviceTest.Fixture(base).use { fixture -> Harness(fixture, base).use { h ->
            h.memory.load().join()
            h.memory.setAutomaticEnabled(true).join()
            val original = fixture.config.load()
            h.runtime.completed(h.state, evidence, original)
            fixture.config.save(original.endpoint, original.model, "different-fixture-account")
            await { h.memory.state.value.activity.phase == MemoryActivityPhase.Failed }
            assertEquals(0, fixture.server.requestCount)
            assertTrue(h.memory.state.value.entries.isEmpty())
            assertNotEquals(memoryProviderOwner(original), memoryProviderOwner(fixture.config.load()))
            fixture.config.save(original.endpoint, original.model, "test-only-placeholder")
            fixture.enqueue(change)
            h.runtime.organize()
            await { h.memory.state.value.activity.phase == MemoryActivityPhase.Completed }
            assertEquals(1, fixture.server.requestCount)
            assertTrue(h.memory.state.value.entries.single().pending)
        } }
    }

    @Test(timeout = 60_000) fun deletedSourceCancelsInFlightRequestAndRemovesPendingTask() = runBlocking {
        AiDeviceTest.Fixture(base).use { fixture -> Harness(fixture, base).use { h ->
            h.memory.load().join()
            fixture.enqueue(change, responseDelayMillis = 4000)
            h.runtime.organize()
            await { fixture.server.requestCount == 1 }
            h.runtime.forget(h.state.conversationId)
            delay(500)
            assertTrue(h.memory.state.value.entries.isEmpty())
            assertTrue(MemoryConsolidationQueue(File(h.context.noBackupFilesDir, "agent-memory")).load().isEmpty())
        } }
    }

    @Test(timeout = 60_000) fun deniedProposalPermissionMakesNoRequest() = runBlocking {
        AiDeviceTest.Fixture(base).use { fixture -> Harness(fixture, base).use { h ->
            h.memory.load().join()
            h.permission = AiPermission.Deny
            h.runtime.organize()
            await { h.memory.state.value.activity.phase == MemoryActivityPhase.Failed }
            assertEquals(0, fixture.server.requestCount)
            assertTrue(h.memory.state.value.entries.isEmpty())
        } }
    }

    @Test(timeout = 60_000) fun interruptedManualOrganizationRecoversToRetryableStateWithAutomationOff() = runBlocking {
        AiDeviceTest.Fixture(base).use { fixture -> Harness(fixture, base).use { h ->
            h.memory.load().join()
            val queue = MemoryConsolidationQueue(File(h.context.noBackupFilesDir, "agent-memory"))
            queue.change { listOf(MemoryConsolidationTask("runtime-project:restart", h.state.conversationId,
                "runtime-project", memoryProviderOwner(fixture.config.load()), evidence, "好的，后续回答使用中文。",
                emptyList(), System.currentTimeMillis(), phase = MemoryConsolidationPhase.Running, attempts = 1)) }
            h.memory.setActivity(MemoryActivity(phase = MemoryActivityPhase.Running, queued = 1)).join()
            val restartScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val restartedMemory = MemoryController(h.context, restartScope)
                val restarted = AiMemoryRuntime(h.context, restartedMemory, restartScope, fixture.transport,
                    configuration = { fixture.config.load() }, current = { h.state.copy(phase = AiPhase.Idle) },
                    workspace = { it }, policy = { AiPolicy(AiPermission.Allow) }, proxy = { "" }, usage = { _, _, _ -> })
                await { restartedMemory.state.value.loaded && restartedMemory.state.value.activity.phase == MemoryActivityPhase.Queued }
                assertEquals(0, fixture.server.requestCount)
                fixture.enqueue(change)
                restarted.organize()
                await { restartedMemory.state.value.activity.phase == MemoryActivityPhase.Completed }
                assertEquals(1, fixture.server.requestCount)
                assertTrue(restartedMemory.state.value.entries.single().pending)
            } finally { restartScope.cancel() }
        } }
    }

    @Test(timeout = 60_000) fun manualReorganizationRevisitsCompletedSourceWithoutAutomaticDuplicates() = runBlocking {
        AiDeviceTest.Fixture(base).use { fixture -> Harness(fixture, base).use { h ->
            h.memory.load().join()
            fixture.enqueue(change)
            h.runtime.organize()
            await { h.memory.state.value.activity.phase == MemoryActivityPhase.Completed }
            val pending = h.memory.state.value.proposals.single()
            h.memory.dismissProposal(pending.id).join()
            fixture.enqueue("""{"changes":[]}""")
            h.runtime.organize()
            await { fixture.server.requestCount == 2 && h.memory.state.value.activity.phase == MemoryActivityPhase.Completed }
            assertTrue(h.memory.state.value.proposals.isEmpty())
            assertEquals(2, MemoryConsolidationQueue(File(h.context.noBackupFilesDir, "agent-memory")).load().size)
        } }
    }

    @Test(timeout = 60_000) fun backgroundRequestHasOneHttpAttemptEvenWhenChatRetriesAreEnabled() = runBlocking {
        AiDeviceTest.Fixture(base, maxAttempts = 3, retryDelay = {}).use { fixture -> Harness(fixture, base).use { h ->
            h.memory.load().join()
            fixture.enqueueResponse(MockResponse().setResponseCode(503).setBody("Service unavailable"))
            h.runtime.organize()
            await { h.memory.state.value.activity.phase == MemoryActivityPhase.Failed }
            assertEquals(1, fixture.server.requestCount)
            val queued = MemoryConsolidationQueue(File(h.context.noBackupFilesDir, "agent-memory")).load().single()
            assertEquals(1, queued.attempts)
        } }
    }

    @Test(timeout = 60_000) fun lastAttemptWithSavedValidResponseRetriesStorageWithoutAnotherRequest() = runBlocking {
        AiDeviceTest.Fixture(base).use { fixture -> Harness(fixture, base).use { h ->
            h.memory.load().join()
            // Initialize the new process before placing its fixture-owned interrupted record.
            await { h.memory.state.value.loaded }
            val queue = MemoryConsolidationQueue(File(h.context.noBackupFilesDir, "agent-memory"))
            val saved = JSONObject(change).apply { getJSONArray("changes").getJSONObject(0)
                .put("aliases", JSONArray()).put("relatedIds", JSONArray()).put("relatedVersions", JSONObject()) }.toString()
            queue.change { listOf(MemoryConsolidationTask("runtime-project:storage-retry", h.state.conversationId,
                "runtime-project", memoryProviderOwner(fixture.config.load()), evidence, "好的，后续回答使用中文。",
                emptyList(), System.currentTimeMillis(), phase = MemoryConsolidationPhase.Failed, attempts = 3,
                error = "apply_failed", changesJson = saved, lastAttemptAt = System.currentTimeMillis(),
                attemptedAt = List(3) { System.currentTimeMillis() })) }
            h.state = h.state.copy(phase = AiPhase.Idle)
            h.runtime.organize()
            await { h.memory.state.value.activity.phase == MemoryActivityPhase.Completed }
            assertEquals(0, fixture.server.requestCount)
            assertTrue(h.memory.state.value.entries.single().pending)
            assertEquals(3, queue.load().single().attempts)
        } }
    }
}
