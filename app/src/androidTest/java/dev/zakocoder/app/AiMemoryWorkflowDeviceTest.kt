package dev.zakocoder.app

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.memory.*
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** AI tool-loop integration through actual local TLS transport and isolated persistent memory. */
class AiMemoryWorkflowDeviceTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
    private suspend fun await(label: String, condition: () -> Boolean) = withTimeout(40_000) {
        while (!condition()) delay(25)
        assertTrue(label, condition())
    }
    private fun context(f: AiDeviceTest.Fixture) = object : ContextWrapper(base) {
        override fun getFilesDir() = File(f.root, "workflow-files").apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(f.root, "workflow-private").apply { mkdirs() }
    }
    private fun controller(f: AiDeviceTest.Fixture) = AiController(context(f),
        { File(f.root, "project-$it").apply { mkdirs() } }, { _, _ -> false },
        { _, _ -> error("No shell commands expected") }, {}, {}, f.transport, f.config, history = f.history)
    private suspend fun ready(ai: AiController) = await("Controller ready") {
        ai.state.value.configured && !ai.state.value.restoring && !ai.state.value.permissionsLoading &&
            !ai.state.value.permissionsSaving && !ai.state.value.skillsLoading && !ai.models.state.value.loading && ai.memory.state.value.loaded
    }
    private suspend fun send(ai: AiController, text: String) {
        val previousTurn = ai.state.value.turn
        main { assertTrue(ai.send(text)) }
        await("Task completed") { !ai.state.value.active && ai.state.value.turn > previousTurn }
        assertEquals(ai.state.value.error, AiPhase.Completed, ai.state.value.phase)
    }
    private fun read(id: String, vararg memories: AgentMemory) = AiCall(id, "read_memory",
        JSONObject().put("ids", JSONArray(memories.map { it.id })).toString())
    private fun proposal(id: String, operation: String, memory: AgentMemory, content: String = "") = AiCall(id, "propose_memory",
        JSONObject().put("operation", operation).put("title", memory.title).put("content", content)
            .put("target_id", memory.id).put("expected_version", memory.version)
            .put("scope", if (memory.workspaceId == null) "global" else "workspace").toString())

    @Test(timeout = 90000) fun ignoreWhileRequestIsInFlightExcludesNextSnapshotAndToolRead() = runBlocking {
        AiDeviceTest.Fixture(base).use { f ->
            lateinit var ai: AiController
            main { ai = controller(f); ai.select("sample") }; ready(ai)
            main { ai.setPolicy(AiPolicy(AiPermission.Allow)) }; ready(ai)
            ai.memory.add("工具", "FIRST_ONLY_NOTE", core = true).join()
            val original = ai.memory.state.value.entries.single()
            f.enqueue(calls = listOf(read("lookup", original)), responseDelayMillis = 1200)
            f.enqueue("done")
            main { assertTrue(ai.send("first")) }
            assertTrue(f.server.takeRequest().body.readUtf8().contains("FIRST_ONLY_NOTE"))
            val task = requireNotNull(ai.memory.state.value.activeTask)
            ai.memory.ignoreForTask(task, original.id, true)
            await("completed") { !ai.state.value.active }
            assertEquals(AiPhase.Completed, ai.state.value.phase)
            assertFalse(f.server.takeRequest().body.readUtf8().contains("FIRST_ONLY_NOTE"))
            assertFalse(ai.state.value.events.single { it.callId == "lookup" }.output.contains("FIRST_ONLY_NOTE"))
            assertTrue(ai.memory.state.value.ignored.isEmpty())
            f.enqueue("next")
            send(ai, "second")
            assertTrue(f.server.takeRequest().body.readUtf8().contains("FIRST_ONLY_NOTE"))
        }
    }

    @Test(timeout = 150_000) fun scopedReadUpdateAndDeleteRequireCurrentTaskReadAndPersistUse() = runBlocking {
        AiDeviceTest.Fixture(base).use { f ->
            lateinit var ai: AiController
            main { ai = controller(f); ai.select("workflow-project") }; ready(ai)
            main { ai.setPolicy(AiPolicy(AiPermission.Allow)) }; ready(ai)
            ai.memory.add("Project package manager", "Use pnpm for this project.", category = MemoryCategory.Project,
                workspaceId = "workflow-project", aliases = listOf("frontend dependencies")).join()
            ai.memory.add("Other project private note", "OTHER_SCOPE_SECRET_SENTINEL", category = MemoryCategory.Project,
                workspaceId = "other-project").join()
            val original = ai.memory.state.value.entries.first { it.workspaceId == "workflow-project" }
            val other = ai.memory.state.value.entries.first { it.workspaceId == "other-project" }
            f.enqueue(calls = listOf(proposal("unread-update", "update", original, "Use npm instead.")))
            f.enqueue(calls = listOf(read("read-scoped", original, other)))
            f.enqueue(calls = listOf(proposal("read-update", "update", original, "Use pnpm and inspect package.json scripts before running.")))
            f.enqueue("The update is waiting for confirmation.")
            send(ai, "Read the package manager memory and propose a safer run instruction.")
            val events = ai.state.value.events
            assertEquals(AiToolStatus.Failed, events.single { it.callId == "unread-update" }.status)
            val readOutput = events.single { it.callId == "read-scoped" }.output
            assertTrue(readOutput.contains("Use pnpm for this project."))
            assertTrue(readOutput.contains(other.id))
            assertFalse(readOutput.contains("OTHER_SCOPE_SECRET_SENTINEL"))
            assertEquals(AiToolStatus.Succeeded, events.single { it.callId == "read-update" }.status)
            val proposed = ai.memory.state.value.proposals.single()
            assertEquals(original.id, proposed.targetId)
            assertEquals(MemoryOperation.Update, proposed.operation)
            assertEquals(original.content, ai.memory.readFor(listOf(original.id), "workflow-project").single().content)
            ai.memory.acceptProposal(proposed.id).join()
            val updated = ai.memory.state.value.entries.single { it.id == original.id }
            assertTrue(updated.content.contains("package.json"))
            assertEquals(original.aliases, updated.aliases)
            await("Read use record persisted") { ai.memory.state.value.uses.any { it.memoryId == original.id } }
            val use = ai.memory.state.value.uses.single { it.memoryId == original.id }
            assertEquals("workflow-project", use.workspaceId)
            assertTrue(ai.memory.state.value.uses.none { it.memoryId == other.id })
            // A read from a previous task must not authorize deletion in this task.
            f.enqueue(calls = listOf(proposal("stale-delete", "delete", updated)))
            f.enqueue(calls = listOf(read("read-again", updated)))
            f.enqueue(calls = listOf(proposal("read-delete", "delete", updated)))
            f.enqueue("The deletion is waiting for confirmation.")
            send(ai, "Forget the package manager memory after reviewing it again.")
            assertEquals(AiToolStatus.Failed, ai.state.value.events.single { it.callId == "stale-delete" }.status)
            assertEquals(AiToolStatus.Succeeded, ai.state.value.events.single { it.callId == "read-delete" }.status)
            val deletion = ai.memory.state.value.proposals.single()
            assertEquals(MemoryOperation.Delete, deletion.operation)
            assertTrue(ai.memory.readFor(listOf(updated.id), "workflow-project").isNotEmpty())
            ai.memory.acceptProposal(deletion.id).join()
            assertTrue(ai.memory.readFor(listOf(updated.id), "workflow-project").isEmpty())
            val reloaded = MemoryRepository(context(f)).loadStore()
            assertTrue(reloaded.entries.any { it.id == other.id })
            assertTrue(reloaded.entries.none { it.id == updated.id })
            assertEquals(2, reloaded.uses.count { it.memoryId == original.id })
            assertTrue(reloaded.uses.all { it.memoryId != other.id })
        }
    }

    @Test(timeout = 100_000) fun completedControllerTaskAutomaticallyOrganizesThroughTlsAndKeepsProposalPending() = runBlocking {
        AiDeviceTest.Fixture(base).use { f ->
            lateinit var ai: AiController
            main { ai = controller(f); ai.select("auto-workflow") }; ready(ai)
            main { ai.setPolicy(AiPolicy(AiPermission.Allow)) }; ready(ai)
            ai.memory.setAutomaticEnabled(true).join()
            f.enqueue("好的，后续回答使用中文。")
            f.enqueue("""{"changes":[{"operation":"create","title":"回答语言","content":"回答使用中文。","scope":"global","category":"preference","evidenceQuote":"以后请使用中文回答","reason":"用户明确要求"}]}""")
            send(ai, "以后请使用中文回答")
            await("Automatic memory organization completed") { ai.memory.state.value.activity.phase == MemoryActivityPhase.Completed }
            val pending = ai.memory.state.value.proposals.single()
            assertFalse(pending.enabled)
            assertEquals("以后请使用中文回答", pending.evidence)
            assertEquals("用户明确要求", pending.rationale)
            assertTrue(ai.memory.readFor(listOf(pending.id), "auto-workflow").isEmpty())
            assertEquals(2, f.server.requestCount)
            assertTrue(ai.memory.state.value.activity.usageReported.not())
            val stored = MemoryRepository(context(f)).loadStore()
            assertTrue(stored.settings.automaticEnabled)
            assertEquals(pending, stored.entries.single())
            assertEquals(MemoryActivityPhase.Completed, stored.activity.phase)
        }
    }
}
