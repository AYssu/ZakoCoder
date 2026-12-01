package dev.zakocoder.app

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.AiPermissionStore
import dev.zakocoder.app.runtime.ToolCheck
import dev.zakocoder.app.runtime.ToolStatus
import dev.zakocoder.app.ui.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Native tool-package entry and confirmation in both themes; never starts an installation. */
class CodexEnvironmentUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun find(label: String): AccessibilityNodeInfo? {
        fun walk(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isVisibleToUser && (node.text?.toString()?.lines()?.contains(label) == true ||
                node.contentDescription?.toString()?.lines()?.contains(label) == true)) return node
            return (0 until node.childCount).firstNotNullOfOrNull { node.getChild(it)?.let(::walk) }
        }
        return instrumentation.uiAutomation.windows.mapNotNull { it.root }
            .filter { it.packageName?.toString() == context.packageName }.firstNotNullOfOrNull(::walk)
    }
    private suspend fun await(label: String, predicate: () -> Boolean) {
        try { withTimeout(20000) { while (!predicate()) delay(80) } }
        catch (error: TimeoutCancellationException) { throw AssertionError(label, error) }
        assertTrue(label, predicate())
    }
    private suspend fun click(label: String) {
        await(label) { find(label) != null }
        var node = requireNotNull(find(label))
        while (!node.isClickable && node.parent != null) node = node.parent
        assertTrue("Enabled control: $label", node.isEnabled)
        assertTrue("Click: $label", node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }
    private suspend fun screenshot(name: String) {
        delay(250)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            withContext(Dispatchers.IO) {
                File(context.cacheDir, "ui-review/codex-environment/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test(timeout = 120000) fun codexDetailsAndInstallConfirmationInBothThemes() = runBlocking {
        warmDeviceActivity()
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val fixture = withContext(Dispatchers.IO) { AiDeviceTest.Fixture(context) }
        val ownedContext = object : ContextWrapper(context) {
            override fun getFilesDir() = File(fixture.root, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(fixture.root, "private").apply { mkdirs() }
            override fun getCacheDir() = File(fixture.root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = context.getSharedPreferences("${fixture.token}-$name", mode)
            override fun stopService(service: android.content.Intent) = false
        }
        val workbench = withContext(Dispatchers.Main) {
            Workbench(ownedContext, fixture.transport, fixture.config, AiPermissionStore(ownedContext), fixture.history)
        }
        try {
            await("fixture ready") { !workbench.state.value.loading }
            val state = WorkbenchState(loading = false, installed = true,
                bundleTools = listOf(ToolCheck("codex", ToolStatus.Missing, "")))
            val selected = mutableStateOf(emptyList<String>())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for (dark in listOf(false, true)) {
                    scenario.onActivity { activity -> activity.setContent {
                        val density = LocalDensity.current.density
                        CompositionLocalProvider(LocalDensity provides Density(density, 1f), LocalWorkbenchDark provides dark) {
                            MaterialTheme(colorScheme = if (dark) WorkbenchDarkColors else WorkbenchColors, typography = WorkbenchTypography) {
                                Surface(Modifier.fillMaxSize()) {
                                    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                                            ToolBundleList(workbench, state, selected.value, { selected.value = it }, {})
                                        }
                                        ToolBundleInstallAction(workbench, state, selected.value) { selected.value = emptyList() }
                                    }
                                }
                            }
                        }
                    } }
                    val theme = if (dark) "dark" else "light"
                    val details = context.getString(R.string.bundle_details, context.getString(R.string.bundle_codex))
                    await("Codex row") { find(details) != null }
                    screenshot("codex-list-$theme")
                    click(details)
                    await("Terminal help") { find(context.getString(R.string.codex_terminal_help)) != null }
                    screenshot("codex-details-$theme")
                    click(context.getString(R.string.select_for_install))
                    await("Codex selection") { selected.value == listOf("codex") }
                    click(context.getString(R.string.install_selected_count, 1))
                    await("Download details") { find(context.getString(R.string.codex_install_details)) != null }
                    screenshot("codex-confirmation-$theme")
                    click(context.getString(R.string.cancel))
                    click(context.getString(R.string.done))
                    await("Selection cleared") { selected.value.isEmpty() }
                    assertFalse(workbench.state.value.busy)
                    assertFalse(workbench.state.value.installed)
                    assertEquals(0, fixture.server.requestCount)
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { workbench.stopAll() }
            withContext(NonCancellable + Dispatchers.IO) {
                listOf("projects", "development-settings").forEach { context.deleteSharedPreferences("${fixture.token}-$it") }
                fixture.close()
            }
        }
    }
}
