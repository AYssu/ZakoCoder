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

/** Full controller, encrypted fixture catalog and TLS transport; no commercial account or Linux required. */
class AiModelSwitchDeviceTest {
    @Test(timeout = 90000) fun conversationSurvivesModelSwitchAndCancelledRequestWithoutLosingErrorText() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        AiDeviceTest.Fixture(base).use { f ->
            val context = object : ContextWrapper(base) {
                override fun getFilesDir() = File(f.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(f.root, "private").apply { mkdirs() }
            }
            val root = File(f.root, "workspace").apply { mkdirs() }
            val profile = withContext(Dispatchers.IO) { f.config.catalog().active!!.also {
                f.config.updateModelChoices(it.id, listOf("fixture-model", "fixture-model-b"))
            } }
            val ai = withContext(Dispatchers.Main) {
                AiController(context, { root }, { _, _ -> false }, { _, _ -> error("No shell expected") }, {}, {},
                    f.transport, f.config, history = f.history).also { it.select("model-switch-fixture") }
            }
            suspend fun await(condition: () -> Boolean) = withTimeout(20000) { while (!condition()) delay(25) }
            suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
            fun nextRequest() = requireNotNull(f.server.takeRequest(5, TimeUnit.SECONDS))
            try {
                await { ai.state.value.configured && !ai.state.value.permissionsLoading && !ai.models.state.value.loading }
                val conversation = ai.state.value.conversationId
                val sample = "srcRkpProbe.java:Read-only file syst em[X]解压失败/unzip failed[进程结束（error 1）-按回车关闭]"
                f.enqueue("first answer")
                main { assertTrue(ai.send(sample)) }
                await { !ai.state.value.active }
                assertEquals("", ai.state.value.error)
                val initial = JSONObject(nextRequest().body.readUtf8()).getJSONArray("messages")
                assertTrue((0 until initial.length()).any { initial.getJSONObject(it).optString("content") == sample })
                main { ai.models.selectModel(profile.id, "fixture-model-b") }
                await { !ai.models.state.value.saving && ai.state.value.model == "fixture-model-b" }
                f.enqueue("second answer")
                main { assertTrue(ai.send("Continue after switching model")) }
                await { !ai.state.value.active }
                assertEquals("", ai.state.value.error)
                assertEquals(conversation, ai.state.value.conversationId)
                val second = JSONObject(nextRequest().body.readUtf8())
                assertEquals("fixture-model-b", second.getString("model"))
                assertTrue(second.toString().contains("first answer"))

                f.enqueue("delayed answer", responseDelayMillis = 5000)
                main { assertTrue(ai.send("This turn will be cancelled")) }
                nextRequest()
                main { ai.models.selectModel(profile.id, "fixture-model"); ai.stop() }
                await { !ai.state.value.active }
                assertEquals("An in-flight request must keep its frozen configuration", "fixture-model-b", ai.state.value.model)
                main { ai.models.selectModel(profile.id, "fixture-model") }
                await { !ai.models.state.value.saving && ai.state.value.model == "fixture-model" }
                f.enqueue("recovered answer")
                main { assertTrue(ai.send("Continue after cancellation and switching back")) }
                await { !ai.state.value.active }
                assertEquals("", ai.state.value.error)
                assertEquals(conversation, ai.state.value.conversationId)
                assertEquals("fixture-model", JSONObject(nextRequest().body.readUtf8()).getString("model"))
                assertTrue(ai.state.value.timeline.any { it.text == "recovered answer" })
            } finally { main { ai.stop() } }
        }
    }
}
