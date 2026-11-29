package dev.zakocoder.app.ui

import android.content.ContextWrapper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.AiDeviceTest
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.warmDeviceActivity
import dev.zakocoder.app.ai.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@SdkSuppress(minSdkVersion = 30)
class AiInputLimitUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val ui = UpgradeUiHarness()
    private fun <T> nodes(block: (List<SemanticsNode>) -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync {
            val all = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) { all += node; node.children.forEach(::collect) }
            fun visit(view: View) {
                if (!view.isShown) return
                if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
                if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
            }
            WindowInspector.getGlobalWindowViews().forEach(::visit)
            result.set(block(all))
        }
        return result.get()
    }
    private fun field(all: List<SemanticsNode>) = all.single { it.config.getOrNull(SemanticsActions.SetText) != null }
    private fun setText(text: String) = nodes { all -> assertTrue(field(all).config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))) }
    @Test(timeout = 90000) fun dayAndNightRetainOversizedDraftThenSendReportedErrorText() = runBlocking {
        warmDeviceActivity()
        AiDeviceTest.Fixture(context).use { f ->
            val preferences = mutableSetOf<String>()
            val wrapper = object : ContextWrapper(context) {
                override fun getFilesDir() = File(f.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(f.root, "private").apply { mkdirs() }
                override fun getCacheDir() = File(f.root, "cache").apply { mkdirs() }
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                    val key = f.token + "-" + name
                    synchronized(preferences) { preferences += key }
                    return super.getSharedPreferences(key, mode)
                }
                override fun stopService(service: android.content.Intent) = false
            }
            val wb = withContext(Dispatchers.Main) { Workbench(wrapper, f.transport, f.config, AiPermissionStore(wrapper), f.history) }
            suspend fun await(condition: () -> Boolean) = withTimeout(20000) { while (!condition()) delay(25) }
            try {
                await { !wb.state.value.loading && !wb.state.value.busy && !wb.ai.models.state.value.loading }
                withContext(Dispatchers.Main) { wb.create("输入验证") }
                await { !wb.state.value.busy && wb.state.value.projects.size == 1 }
                withContext(Dispatchers.Main) { wb.ai.select(wb.state.value.projects.single().id) }
                await { wb.ai.state.value.configured && !wb.ai.state.value.permissionsLoading }
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    for (dark in listOf(false, true)) {
                        scenario.onActivity { activity -> activity.setContent {
                            val state by wb.state.collectAsStateWithLifecycle()
                            CompositionLocalProvider(LocalWorkbenchDark provides dark) {
                                WorkbenchMiuixTheme(dark) {
                                    Surface(Modifier.fillMaxSize().safeDrawingPadding().testTag("input-theme-$dark")) {
                                        key(dark) { AiPage(wb, state, {}, {}, {}) }
                                    }
                                }
                            }
                        } }
                        ui.await("Composer ready") { nodes { all -> all.any { it.config.getOrNull(SemanticsProperties.TestTag) == "input-theme-$dark" } && all.any { it.config.getOrNull(SemanticsActions.SetText) != null } } }
                        val large = "保留长草稿\n".repeat(3000)
                        setText(large)
                        val warning = context.getString(R.string.ai_input_too_long, large.length, 16000)
                        try { ui.await("Input length feedback") { ui.has(warning) } } catch (error: Throwable) {
                            ui.capture("input-limit/failure")
                            nodes { all -> println("INPUT_DEBUG expected=" + warning + " fields=" + all.filter { it.config.getOrNull(SemanticsActions.SetText) != null }.map { it.config.getOrNull(SemanticsProperties.EditableText)?.text?.length } + " feedback=" + all.mapNotNull { it.config.getOrNull(SemanticsProperties.Text) }.flatten().filter { "字符" in it.text }.map { it.text.take(160) }) }
                            throw error
                        }
                        nodes { all ->
                            assertEquals(large, field(all).config[SemanticsProperties.EditableText].text)
                            val send = all.last { context.getString(R.string.ai_send) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                            assertTrue(send.config.contains(SemanticsProperties.Disabled))
                            println("COMPOSER_SEMANTICS " + field(all).config.map { it.key.name }.joinToString(","))
                        }
                        ui.capture("input-limit/${if (dark) "night" else "day"}-oversized")
                        setText("更大的粘贴".repeat(20000))
                        try { ui.await("Rejected paste explained") { ui.has(context.getString(R.string.ai_input_paste_rejected, 64000)) } } catch (error: Throwable) {
                            ui.capture("input-limit/rejected-failure")
                            println("REJECTED_DEBUG lengths=" + nodes { all -> all.filter { it.config.getOrNull(SemanticsActions.SetText) != null }.map { it.config.getOrNull(SemanticsProperties.EditableText)?.text?.length } })
                            throw error
                        }
                        nodes { all -> assertEquals(large, field(all).config[SemanticsProperties.EditableText].text) }
                        val sample = "srcRkpProbe.java:Read-only file syst em[X]解压失败/unzip failed[进程结束（error 1）-按回车关闭]"
                        setText(sample)
                        ui.await("Length error cleared") { !ui.has(warning) }
                        f.enqueue("Error received intact")
                        ui.capture("input-limit/${if (dark) "night" else "day"}-reported-error")
                        ui.click(R.string.ai_send)
                        await { !wb.ai.state.value.active && wb.ai.state.value.phase == AiPhase.Completed }
                        assertEquals("", wb.ai.state.value.error)
                        val messages = JSONObject(requireNotNull(withContext(Dispatchers.IO) { f.server.takeRequest(5, TimeUnit.SECONDS) }).body.readUtf8()).getJSONArray("messages")
                        assertTrue((0 until messages.length()).any { messages.getJSONObject(it).optString("content") == sample })
                    }
                }
            } finally {
                withContext(Dispatchers.Main) { wb.ai.stop() }
                synchronized(preferences) { preferences.toList() }.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
            }
        }
    }
}
