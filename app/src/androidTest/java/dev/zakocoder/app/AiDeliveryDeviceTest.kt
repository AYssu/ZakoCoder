package dev.zakocoder.app

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.runtime.CommandResult
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class AiDeliveryDeviceTest {
    @Test(timeout = 90000) fun verifiedWriteThenResumeDoesNotReplayCommands() = runBlocking {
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
            f.enqueue("Initial report")
            f.server.enqueue(MockResponse().setResponseCode(503))
            withContext(Dispatchers.Main) { ai.setAutoVerify(true); assertTrue(ai.send("Implement and test")) }
            withTimeout(30000) { while (ai.state.value.active) delay(25) }
            assertEquals(ai.state.value.error, 1, calls.get())
            assertEquals(AiPhase.Failed, ai.state.value.phase)
            val restored = load()
            val before = restored.state.value
            assertNotNull(before.resumePoint)
            assertTrue(before.autoVerify)
            assertEquals(AiVerificationStatus.Passed, aiVerification(before).tests)
            f.enqueue("Verified and finished")
            withContext(Dispatchers.Main) { assertTrue(restored.resumeInterrupted()) }
            withTimeout(30000) { while (restored.state.value.active) delay(25) }
            assertEquals(restored.state.value.error, AiPhase.Completed, restored.state.value.phase)
            assertEquals(1, calls.get())
            assertEquals(1, restored.state.value.turn)
            val final = f.history.load("delivery").state!!
            assertNull(final.resumePoint)
            assertTrue(final.contextTurns.last().contains("1 passed"))
            assertEquals("export const x=1", File(root, "example.js").readText())
        }
    }
}
