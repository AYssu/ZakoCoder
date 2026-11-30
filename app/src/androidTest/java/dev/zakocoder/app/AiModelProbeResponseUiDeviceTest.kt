package dev.zakocoder.app

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.ui.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Real TLS rejection and production result component; no saved user configuration is read. */
class AiModelProbeResponseUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun <T> nodes(block: (List<SemanticsNode>) -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync {
            val all = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) { all += node; node.children.forEach(::collect) }
            fun visit(view: android.view.View) {
                if (!view.isShown) return
                if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
                if (view is android.view.ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
            }
            android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::visit)
            result.set(block(all))
        }
        return result.get()
    }
    private fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("\n") { it.text }.orEmpty()
    private fun has(label: String) = nodes { it.any { node -> text(node) == label } }
    private fun await(label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15000
        while (!predicate()) {
            if (SystemClock.uptimeMillis() >= deadline) throw AssertionError(label)
            Thread.sleep(40)
        }
    }
    private fun click(label: String) {
        await("Control: $label") { has(label) }
        nodes { all ->
            var node = all.first { text(it) == label } as SemanticsNode?
            while (node != null && node.config.getOrNull(SemanticsActions.OnClick) == null) node = node.parent
            assertTrue(requireNotNull(node).config[SemanticsActions.OnClick].action?.invoke() == true)
        }
    }
    @Test(timeout = 120000) fun rejectedBodyCanExpandCollapseAndResetInBothThemes() = runBlocking {
        check(context.packageName.endsWith(".runtimecheck"))
        AiDeviceTest.Fixture(context).use { f ->
            lateinit var models: AiModelsController
            withContext(Dispatchers.Main) { models = AiModelsController(context, f.config, f.transport, { false }, {}) }
            withTimeout(15000) { while (models.state.value.loading) delay(20) }
            val draft = AiModelDraft("legacy", "probe-check", f.server.url("/v1").toString(), "fixture-code", null)
            listOf(false, true).forEach { dark ->
                val wire = """{"error":{"message":"The selected model is unavailable for this account.","type":"invalid_request_error","code":"model_not_found","credential":"test-only-placeholder"}}"""
                f.server.enqueue(MockResponse().setResponseCode(404).setBody(wire))
                withContext(Dispatchers.Main) { models.test(draft) }
                withTimeout(15000) { while (models.state.value.probing) delay(20) }
                assertEquals(AiProbe.Failed, models.state.value.probe)
                val body = wire.replace("test-only-placeholder", "[REDACTED]")
                withContext(Dispatchers.IO) { warmDeviceActivity() }
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity -> activity.setContent {
                        WorkbenchMiuixTheme(dark) {
                            val state by models.state.collectAsState()
                            Surface(Modifier.fillMaxSize()) {
                                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(context.getString(R.string.ai_models_test_title), style = MaterialTheme.typography.titleMedium)
                                    Text(state.probeMessage, color = MaterialTheme.colorScheme.error)
                                    AiModelProbeProgressContent(state)
                                }
                            }
                        }
                    } }
                    val show = context.getString(R.string.ai_probe_show_response)
                    val hide = context.getString(R.string.ai_probe_hide_response)
                    await("Collapsed details") { has(show) }
                    assertFalse(has(body))
                    click(show)
                    await("Actual returned body") { has(body) && has(hide) }
                    assertFalse(nodes { all -> all.any { text(it).contains("test-only-placeholder") } })
                    delay(300)
                    val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                    try {
                        File(context.cacheDir, "ui-review/model-probe/${if (dark) "night" else "day"}-response.png")
                            .apply { parentFile!!.mkdirs() }.outputStream().use {
                                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                    } finally { bitmap.recycle() }
                    click(hide)
                    await("Body collapses") { !has(body) && has(show) }
                    // A later test has its own expansion state and cannot display the earlier error.
                    f.server.enqueue(MockResponse().setResponseCode(403).setBody(""))
                    withContext(Dispatchers.Main) { models.test(draft) }
                    withTimeout(15000) { while (models.state.value.probing) delay(20) }
                    await("New response is initially collapsed") { has(show) && !has(body) }
                    click(show)
                    await("Missing body is explained") { has(context.getString(R.string.ai_probe_no_response)) }
                }
            }
            withContext(Dispatchers.Main) { models.cancelProbe() }
        }
    }
}
