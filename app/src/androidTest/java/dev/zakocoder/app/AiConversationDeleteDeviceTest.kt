package dev.zakocoder.app

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.AiController
import dev.zakocoder.app.ai.AiState
import dev.zakocoder.app.ai.AiHistoryStore
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Disposable histories only; deletion must retain the active workspace and other sessions. */
class AiConversationDeleteDeviceTest {
    @Test(timeout = 60000) fun explicitWorkspaceDeletionPreservesCurrentSessionAndRejectsUnknownIds() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        AiDeviceTest.Fixture(base).use { fixture ->
            val context = object : ContextWrapper(base) {
                override fun getFilesDir() = File(fixture.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(fixture.root, "private").apply { mkdirs() }
            }
            val current = AiState()
            val other = AiState()
            val retained = AiState()
            withContext(Dispatchers.IO) {
                fixture.history.save("current", current)
                fixture.history.save("other", other)
                fixture.history.save("other", retained)
            }
            val ai = withContext(Dispatchers.Main) {
                AiController(context, { fixture.root }, { _, _ -> false }, { _, _ -> error("No shell expected") }, {}, {},
                    fixture.transport, fixture.config, history = fixture.history).also { it.select("current") }
            }
            try {
                withTimeout(15000) { while (ai.state.value.permissionsLoading || ai.state.value.projectId != "current") delay(30) }
                assertTrue(withContext(Dispatchers.Main) { ai.deleteConversation("other", other.conversationId) })
                assertEquals("current", ai.state.value.projectId)
                assertEquals(current.conversationId, ai.state.value.conversationId)
                assertFalse(ai.state.value.permissionsLoading)
                withContext(Dispatchers.IO) {
                    assertEquals(listOf(retained.conversationId), fixture.history.listConversations("other").map { it.id })
                    assertEquals(current.conversationId, fixture.history.load("current").state!!.conversationId)
                }
                assertFalse(withContext(Dispatchers.Main) { ai.deleteConversation("other", other.conversationId) })
                assertFalse(ai.state.value.historyError)
                assertFalse(ai.state.value.permissionsLoading)
                assertTrue(withContext(Dispatchers.Main) { ai.deleteConversation("current", current.conversationId) })
                assertEquals("current", ai.state.value.projectId)
                assertNotEquals(current.conversationId, ai.state.value.conversationId)
                assertFalse(ai.state.value.permissionsLoading)
                assertEquals(0, fixture.server.requestCount)
            } finally { withContext(Dispatchers.Main) { ai.stop() } }
        }
    }
    @Test(timeout = 60000) fun cancellationAfterDiskDeletionCannotLeaveADeletedConversationActive() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        AiDeviceTest.Fixture(base).use { fixture ->
            val context = object : ContextWrapper(base) {
                override fun getFilesDir() = File(fixture.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(fixture.root, "private").apply { mkdirs() }
            }
            val deleted = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val history = object : AiHistoryStore(File(fixture.root, "cancel-history")) {
                override fun delete(projectId: String, conversation: String) {
                    super.delete(projectId, conversation)
                    deleted.countDown()
                    check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
                }
            }
            val original = AiState()
            withContext(Dispatchers.IO) { history.save("current", original) }
            val ai = withContext(Dispatchers.Main) {
                AiController(context, { fixture.root }, { _, _ -> false }, { _, _ -> error("No shell expected") }, {}, {},
                    fixture.transport, fixture.config, history = history).also { it.select("current") }
            }
            val caller = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            try {
                withTimeout(15000) { while (ai.state.value.permissionsLoading || ai.state.value.projectId != "current") delay(25) }
                val deletion = caller.launch { ai.deleteConversation("current", original.conversationId) }
                assertTrue(withContext(Dispatchers.IO) { deleted.await(15, java.util.concurrent.TimeUnit.SECONDS) })
                deletion.cancel() // Simulate the confirmation UI leaving after its IO commit.
                release.countDown()
                deletion.join()
                assertFalse(ai.state.value.permissionsLoading)
                assertNotEquals("Deleted session must not remain active in memory", original.conversationId, ai.state.value.conversationId)
                assertTrue(withContext(Dispatchers.IO) { history.listConversations("current").none { it.id == original.conversationId } })
            } finally { release.countDown(); caller.cancel(); withContext(Dispatchers.Main) { ai.stop() } }
        }
    }

}
