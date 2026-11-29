package dev.zakocoder.app

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** Real TLS transport and native writes: first request is independent of rollback scanning. */
class AiLazyCheckpointDeviceTest {
    @Test(timeout = 90000) fun plainRepliesSkipSnapshotsAndNativeWritesPersistOneBaselineWithoutApproval() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        AiDeviceTest.Fixture(base).use { f ->
            val context = object : ContextWrapper(base) {
                override fun getFilesDir() = File(f.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(f.root, "private").apply { mkdirs() }
            }
            val workspace = File(f.root, "workspace").apply { mkdirs() }
            File(workspace, "sample.txt").writeText("before")
            val permissions = AiPermissionStore(context)
            withContext(Dispatchers.IO) { permissions.initialize("fixture") }
            val ai = withContext(Dispatchers.Main) {
                AiController(context, { workspace }, { _, _ -> false }, { _, _ -> error("No shell") }, {}, {},
                    f.transport, f.config, permissionStore = permissions, history = f.history).also { it.select("fixture") }
            }
            suspend fun await(condition: () -> Boolean) = withTimeout(20000) { while (!condition()) delay(25) }
            suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
            try {
                await { ai.state.value.configured && !ai.state.value.permissionsLoading }
                assertEquals(AiPermissionPreset.Normal, ai.state.value.policy.mode)
                f.enqueue("plain answer", responseDelayMillis = 1000)
                main { assertTrue(ai.send("Just answer, no tools")) }
                assertNotNull(withContext(Dispatchers.IO) { f.server.takeRequest(5, TimeUnit.SECONDS) })
                assertNull(ai.state.value.checkpointId)
                assertTrue(ai.checkpointList().isEmpty())
                await { !ai.state.value.active }
                assertEquals(AiPhase.Completed, ai.state.value.phase)
                assertNull(ai.state.value.checkpointId)
                assertTrue(ai.checkpointList().isEmpty())
                f.enqueue(calls = listOf(AiCall("read", "read_file", JSONObject().put("path", "sample.txt").toString())))
                f.enqueue(calls = listOf(AiCall("write", "write_file", JSONObject().put("path", "sample.txt").put("content", "after").toString())))
                f.enqueue("written")
                main { assertTrue(ai.send("Update the file")) }
                await { !ai.state.value.active || ai.state.value.approval != null }
                assertNull("Normal native writes don't pause for another approval", ai.state.value.approval)
                assertEquals(AiPhase.Completed, ai.state.value.phase)
                assertEquals("", ai.state.value.error)
                assertEquals("after", File(workspace, "sample.txt").readText())
                val key = requireNotNull(ai.state.value.checkpointId)
                val list = ai.checkpointList()
                assertEquals(1, list.size)
                assertEquals(key, list.single().id)
                assertTrue(list.single().sealed)
                assertTrue(ai.checkpointChanges(key).any { it.path == "sample.txt" && it.before != it.after })
                assertEquals(key, withContext(Dispatchers.IO) { f.history.load("fixture").state!!.checkpointId })
                // Initialization is idempotent and never erases an explicit prohibition.
                withContext(Dispatchers.IO) {
                    permissions.save("fixture", AiPolicy(AiPermission.Deny))
                    permissions.initialize("fixture")
                    assertEquals(AiPermission.Deny, permissions.load("fixture").default)
                }
            } finally { main { ai.stop() } }
        }
    }
}
