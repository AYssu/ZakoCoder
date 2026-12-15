package dev.zakocoder.app

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.runtime.CommandResult
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiDeliveryDeviceTest {
    @Test(timeout = 90000) fun verifiedWriteThenResumeDoesNotReplayCommands() = resumeAfterWrite(true)

    @Test(timeout = 90000) fun interruptedWriteResumesAndReopensWithoutAutomaticChecks() = resumeAfterWrite(false)

    @Test(timeout = 90000) fun restoredSampleRetainsEvidenceAndSkillSnapshot() = resumeAfterWrite(false, sampled = true)

    private fun resumeAfterWrite(verify: Boolean, sampled: Boolean = false) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AiDeviceTest.Fixture(context).use { f ->
            val root = File(f.root, "project").apply { mkdirs() }
            File(root, "package.json").writeText("""{"scripts":{"test":"node --test"}}""")
            val isolated = object : ContextWrapper(context) {
                override fun getFilesDir() = File(f.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(f.root, "private").apply { mkdirs() }
            }
            val calls = AtomicInteger()
            val perms = AiPermissionStore(isolated)
            perms.save("delivery", AiPolicy(AiPermission.Allow, emptyMap()))
            suspend fun load(): AiController {
                val ai = withContext(Dispatchers.Main) { AiController(isolated, { root }, { _, _ -> false }, { _, command ->
                    assertEquals("npm test", command); calls.incrementAndGet(); CommandResult(0, "1 passed")
                }, {}, {}, f.transport, f.config, perms, history = f.history).apply { select("delivery") } }
                withTimeout(15000) { while (ai.state.value.let { !it.configured || it.restoring || it.permissionsLoading || it.skillsLoading || ai.models.state.value.loading }) delay(25) }
                return ai
            }
            val ai = load()
            f.enqueue(calls = listOf(AiCall("write", "write_file", """{"path":"example.js","content":"export const x=1"}""")))
            if (verify) f.enqueue("Initial report")
            f.server.enqueue(MockResponse().setResponseCode(503))
            withContext(Dispatchers.Main) { ai.setAutoVerify(verify); assertTrue(ai.send("Implement and test")) }
            withTimeout(30000) { while (ai.state.value.active) delay(25) }
            val expectedChecks = if (verify) 1 else 0
            assertEquals(ai.state.value.error, expectedChecks, calls.get())
            assertEquals(AiPhase.Failed, ai.state.value.phase)
            if (sampled) {
                // A compacted request can fail after saving a state sample behind the last tool result.
                val interrupted = requireNotNull(f.history.load("delivery").state)
                val saved = requireNotNull(interrupted.resumePoint)
                val messages = JSONArray(saved.messages)
                val sample = AiContextCache().apply {
                    retainSkillResources(JSONArray().put(JSONObject().put("skill_path", "example/SKILL.md")
                        .put("resource", "SKILL.md").put("content", "Saved skill guidance")))
                    update("verification", "Existing verification evidence")
                }.snapshotMessage()
                assertEquals("tool", messages.getJSONObject(messages.length() - 1).getString("role"))
                val point = AiTaskResume.capture(messages.put(sample), saved.turnStart, saved.turn, saved.project,
                    saved.conversation, saved.owner, saved.userRequest, saved.readOnly)
                f.history.save("delivery", interrupted.copy(resumePoint = requireNotNull(point)))
            }
            val restored = load()
            val before = restored.state.value
            assertNotNull(before.resumePoint)
            assertEquals(verify, before.autoVerify)
            if (verify) assertEquals(AiVerificationStatus.Passed, aiVerification(before).tests)
            f.enqueue("Verified and finished")
            withContext(Dispatchers.Main) {
                assertTrue(restored.resumeInterrupted())
                assertEquals(before.timeline.map { it.id }.toSet(), restored.state.value.resumedHistory)
            }
            withTimeout(30000) { while (restored.state.value.active) delay(25) }
            assertTrue(restored.state.value.resumedHistory.isEmpty())
            assertEquals(restored.state.value.error, AiPhase.Completed, restored.state.value.phase)
            assertEquals(expectedChecks, calls.get())
            assertEquals(1, restored.state.value.turn)
            val final = f.history.load("delivery").state!!
            assertNull(final.resumePoint)
            if (verify) assertTrue(final.contextTurns.last().contains("1 passed"))
            assertTrue(final.contextTurns.last().contains("Verified and finished"))
            if (sampled) {
                val turn = JSONArray(final.contextTurns.last())
                val sample = turn.getJSONObject(turn.length() - 2)
                assertEquals("tool", turn.getJSONObject(turn.length() - 3).getString("role"))
                assertTrue(sample.getString("content").contains("Existing verification evidence"))
                assertTrue(sample.getString("content").contains("SECTION resume"))
                assertEquals("Saved skill guidance", sample.getJSONArray(AI_SKILL_SNAPSHOT).getJSONObject(0).getString("content"))
            }
            assertEquals(1, final.events.count { it.tool == AiTool.WriteFile })
            assertEquals("export const x=1", File(root, "example.js").readText())
        }
    }
}
