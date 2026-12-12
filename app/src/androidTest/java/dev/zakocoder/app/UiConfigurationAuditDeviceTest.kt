package dev.zakocoder.app

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.mcp.McpServer
import dev.zakocoder.app.mcp.McpTransport
import dev.zakocoder.app.ui.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Production configuration pages, isolated local TLS configuration, no provider requests. */
@SdkSuppress(minSdkVersion = 30)
class UiConfigurationAuditDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Before fun foreground() = warmDeviceActivity()
    @Test(timeout = 150_000) fun dayConfigurationAuditScreenshots() = exercise(false)
    @Test(timeout = 150_000) fun nightConfigurationAuditScreenshots() = exercise(true)

    private fun exercise(dark: Boolean) = runBlocking {
        val fixture = withContext(Dispatchers.IO) { AiDeviceTest.Fixture(context) }
        val preferences = mutableSetOf<String>()
        val base = context
        val isolated = object : ContextWrapper(base) {
            override fun getFilesDir() = File(fixture.root, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(fixture.root, "private").apply { mkdirs() }
            override fun getCacheDir() = File(fixture.root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val isolatedName = "${fixture.token}-$name"
                synchronized(preferences) { preferences += isolatedName }
                return base.getSharedPreferences(isolatedName, mode)
            }
            override fun stopService(service: android.content.Intent) = false
        }
        var owned: Workbench? = null
        try {
            val selected = withContext(Dispatchers.IO) {
                val original = requireNotNull(fixture.config.catalog().active)
                fixture.config.saveProfile(AiModelDraft(original.id, "日常编码", original.endpoint,
                    "gpt-6.1-sol-development-preview-long-context-2026-12-12", null,
                    parameters = AiParameters(maxTokens = 8192, temperature = 0.7, topP = 0.95)))
                fixture.config.saveProfile(AiModelDraft(null, "快速任务", original.endpoint,
                    "deepseek-flash", "test-only-placeholder"))
                requireNotNull(fixture.config.catalog().active)
            }
            withContext(Dispatchers.Main) {
                owned = Workbench(isolated, fixture.transport, fixture.config, AiPermissionStore(isolated), fixture.history)
            }
            val workbench = requireNotNull(owned)
            await("Isolated configuration loads") {
                !workbench.state.value.loading && !workbench.ai.models.state.value.loading && !workbench.mcp.state.value.loading
            }
            withContext(Dispatchers.Main) {
                workbench.mcp.save(McpServer(name = "本地开发工具", transport = McpTransport.StreamableHttp,
                    url = "http://127.0.0.1:32123/mcp", enabled = false))
            }.join()
            await("Disabled MCP fixture loads without connecting") {
                workbench.mcp.state.value.servers.size == 1 && !workbench.mcp.state.value.busy
            }
            withContext(Dispatchers.IO) { AiGlobalSkills(isolated).save(AiGlobalSkills.Selection(AiBuiltinSkills.defaults)) }
            withContext(Dispatchers.Main) { workbench.ai.refreshGlobalSkills() }
            await("Built-in skills load") { workbench.ai.globalSkills.value.skillsInitialized && !workbench.ai.globalSkills.value.skillsLoading }
            assertEquals(2, workbench.ai.models.state.value.catalog.profiles.size)
            assertEquals(selected.id, workbench.ai.models.state.value.catalog.activeId)
            assertTrue(workbench.state.value.projects.isEmpty())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var presentation = 0
                fun show(page: Int) {
                    presentation++
                    val mounted = AtomicBoolean(false)
                    scenario.onActivity { activity ->
                        androidx.core.view.WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
                            isAppearanceLightStatusBars = !dark
                            isAppearanceLightNavigationBars = !dark
                        }
                        activity.setContent {
                        WorkbenchMiuixTheme(dark) {
                            val density = LocalDensity.current
                            CompositionLocalProvider(LocalDensity provides Density(density.density, 1f)) {
                                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                                        Box(Modifier.widthIn(max = 360.dp).fillMaxSize()) {
                                            key(presentation) {
                                                val state by workbench.state.collectAsStateWithLifecycle()
                                                when (page) {
                                                    0 -> AiModelsPage(workbench.ai, close = {})
                                                    1 -> AiModelEditor(workbench.ai, selected, close = {})
                                                    2 -> AiExtensionsPage(workbench, state, initialTab = 0, close = {})
                                                    3 -> AiExtensionsPage(workbench, state, initialTab = 1, close = {})
                                                    4 -> McpServerEditor(workbench.mcp,
                                                        McpServer(name = "本地开发工具", transport = McpTransport.StreamableHttp,
                                                            url = "http://127.0.0.1:32123/mcp", enabled = false), true, close = {})
                                                    5 -> AiExtensionsPage(workbench, state, initialTab = 0, standalone = true, close = {})
                                                    6 -> AiExtensionsPage(workbench, state, initialTab = 1, standalone = true, close = {})
                                                }
                                                SideEffect { mounted.set(true) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } }
                    await("Production page mounts") { mounted.get() }
                    instrumentation.waitForIdleSync()
                }
                val theme = if (dark) "night" else "day"
                show(0)
                await("Two model configurations are visible") { has("日常编码") && has("快速任务") }
                capture("$theme-model-configurations")
                show(1)
                await("Model editor is visible") { has(context.getString(R.string.ai_models_connection)) }
                capture("$theme-model-editor")
                assertFalse("Generation options start collapsed", has(context.getString(R.string.ai_models_parameters)))
                scrollHeadingToTop(context.getString(R.string.ai_options_title))
                click(context.getString(R.string.ai_options_title))
                await("Generation parameters expand") { has(context.getString(R.string.ai_models_parameters)) }
                scrollHeadingToTop(context.getString(R.string.ai_models_parameters))
                capture("$theme-model-parameters")
                show(2)
                await("Skill tab is visible") { has(context.getString(R.string.extensions_global_scope)) }
                capture("$theme-skills-tab")
                click(context.getString(R.string.mcp_title))
                await("MCP tab is visible") { has(context.getString(R.string.mcp_title)) }
                await("MCP list replaces Skill content") { has("本地开发工具") }
                capture("$theme-mcp-tab")
                click(context.getString(R.string.ai_skills))
                await("Skill tab is selectable") { !has("本地开发工具") && has(context.getString(R.string.ai_skills_settings)) }
                click(context.getString(R.string.ai_skills_settings))
                await("Skill settings contain loading mode") { has(context.getString(R.string.ai_skill_on_demand)) }
                capture("$theme-skills-settings")
                show(4)
                // Input labels deliberately clear their text semantics; the editor title remains exposed.
                await("MCP editor is visible") { has(context.getString(R.string.mcp_edit)) }
                capture("$theme-mcp-editor")
                show(5)
                capture("$theme-skills-standalone")
                show(6)
                await("Standalone MCP card is visible") { has("本地开发工具") }
                capture("$theme-mcp-standalone")
            }
            assertEquals("Screenshots must not discover/test model providers", 0, fixture.server.requestCount)
            assertFalse(workbench.mcp.state.value.servers.single().enabled)
            assertFalse(workbench.ai.state.value.active)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { owned?.stopAll() }
            owned?.mcp?.closeAll()?.join()
            withContext(NonCancellable + Dispatchers.IO) {
                fixture.close()
                synchronized(preferences) { preferences.forEach(base::deleteSharedPreferences) }
            }
        }
    }

    private fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("\n") { it.text }.orEmpty()
    private fun has(value: String) = nodes { all -> all.any { labelled(it, value) } }
    private fun labelled(node: SemanticsNode, value: String) = text(node) == value ||
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true
    private fun click(value: String) {
        nodes { all ->
            var target: SemanticsNode? = all.first { labelled(it, value) }
            while (target != null && target.config.getOrNull(SemanticsActions.OnClick) == null) target = target.parent
            assertTrue("Clickable $value", requireNotNull(target).config[SemanticsActions.OnClick].action?.invoke() == true)
        }
        instrumentation.waitForIdleSync()
    }
    private fun scrollHeadingToTop(label: String) {
        fun scrollBy(delta: Float) {
            nodes { all ->
                val scroll = all.first { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                    it.config.getOrNull(SemanticsActions.ScrollBy) != null }
                assertTrue(scroll.config[SemanticsActions.ScrollBy].action?.invoke(0f, delta) == true)
            }
            Thread.sleep(400)
            instrumentation.waitForIdleSync()
        }
        // Wait between animated scroll steps rather than queuing several ScrollBy requests.
        scrollBy(-100_000f)
        repeat(60) {
            val delta = nodes { all ->
                val heading = all.firstOrNull { text(it) == label && it.boundsInWindow.height > 0f }
                val scroll = all.first { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                heading?.let { it.boundsInWindow.top - scroll.boundsInWindow.top - 24f }
            }
            if (delta != null) {
                if (delta > 24f) scrollBy(delta)
                return
            }
            scrollBy(400f)
        }
        error("Visible form heading: $label")
    }
    private fun await(description: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (!predicate()) {
            check(SystemClock.uptimeMillis() < deadline) { description }
            Thread.sleep(40)
        }
    }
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
    private fun capture(name: String) {
        instrumentation.waitForIdleSync()
        Thread.sleep(450)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.cacheDir, "ui-review/configuration-audit/$name.png").apply { parentFile!!.mkdirs() }
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }
}
