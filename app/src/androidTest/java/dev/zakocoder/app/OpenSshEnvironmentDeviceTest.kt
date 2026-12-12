package dev.zakocoder.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.AiPermissionStore
import dev.zakocoder.app.runtime.DevelopmentTools
import dev.zakocoder.app.runtime.LinuxRuntime
import dev.zakocoder.app.runtime.ToolCheck
import dev.zakocoder.app.runtime.ToolStatus
import dev.zakocoder.app.settings.AppSettings
import dev.zakocoder.app.ui.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Reuses production package controls; UI confirmation is cancelled, never installed by this fixture. */
class OpenSshEnvironmentDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun node(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun walk(current: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (current.isVisibleToUser && predicate(current)) return current
            return (0 until current.childCount).firstNotNullOfOrNull { current.getChild(it)?.let(::walk) }
        }
        return instrumentation.uiAutomation.windows.mapNotNull { it.root }
            .filter { it.packageName?.toString() == context.packageName }.firstNotNullOfOrNull(::walk)
    }

    private fun find(label: String) = node {
        it.text?.toString()?.let { text -> text == label || label in text.lines() } == true ||
            it.contentDescription?.toString()?.let { text -> text == label || label in text.lines() } == true
    }

    private suspend fun await(label: String, predicate: () -> Boolean) {
        try { withTimeout(20000) { while (!predicate()) delay(80) } }
        catch (failure: TimeoutCancellationException) { throw AssertionError(label, failure) }
    }

    private suspend fun click(label: String) {
        await(label) { find(label) != null }
        var target = requireNotNull(find(label))
        while (!target.isClickable && target.parent != null) target = target.parent
        assertTrue("Enabled: $label", target.isEnabled)
        assertTrue("Click: $label", target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private suspend fun screenshot(name: String) {
        delay(300)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { withContext(Dispatchers.IO) {
            File(context.cacheDir, "ui-review/openssh/$name.png").apply { parentFile!!.mkdirs() }
                .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } } finally { bitmap.recycle() }
    }

    @Test(timeout = 120000) fun packageDetailsAndCancelledInstallInBothThemes() = runBlocking {
        warmDeviceActivity()
        val originalFlags = instrumentation.uiAutomation.serviceInfo.flags
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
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
            await("Owned workbench loaded") { !workbench.state.value.loading }
            val state = WorkbenchState(loading = false, installed = true,
                bundleTools = listOf(ToolCheck("ssh", ToolStatus.Missing, ""), ToolCheck("sftp", ToolStatus.Missing, "")))
            val selected = mutableStateOf(emptyList<String>())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for (dark in listOf(false, true)) {
                    scenario.onActivity { activity -> activity.setContent {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1f), LocalWorkbenchDark provides dark) {
                            WorkbenchMiuixTheme(dark) {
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
                    val details = context.getString(R.string.bundle_details, context.getString(R.string.bundle_openssh))
                    await("Package list") { node { it.isScrollable } != null }
                    repeat(6) {
                        if (find(details) == null) {
                            node { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                            delay(200)
                        }
                    }
                    click(details)
                    await("OpenSSH details") { find(context.getString(R.string.bundle_openssh_description)) != null }
                    screenshot("details-$theme")
                    click(context.getString(R.string.select_for_install))
                    await("OpenSSH selected") { selected.value == listOf("openssh") }
                    click(context.getString(R.string.install_selected_count, 1))
                    await("APT confirmation") { find(context.getString(R.string.package_confirmation, "openssh-client")) != null }
                    screenshot("confirmation-$theme")
                    click(context.getString(R.string.cancel))
                    await("Confirmation dismissed") { find(context.getString(R.string.install_selected_bundles)) == null }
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
            instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply { flags = originalFlags }
        }
    }

    @Test(timeout = 90000) fun installedUbuntuReportsSshAndSftpReadyWithoutNetwork() = runBlocking {
        val runtime = LinuxRuntime(context)
        assumeTrue("Existing Ubuntu required; this test never installs an environment", withContext(Dispatchers.IO) { runtime.isInstalled() })
        val tools = DevelopmentTools.catalog.filter { it.id in setOf("ssh", "sftp") }
        assertEquals(2, tools.size)
        val result = runtime.execute(DevelopmentTools.doctorScript(tools), null, AppSettings(), timeoutMillis = 60000)
        assertEquals(0, result.exitCode)
        val checks = DevelopmentTools.parse(result.output, tools)
        assertTrue("Install the OpenSSH bundle before this acceptance check", checks.all { it.status == ToolStatus.Ready })
        assertTrue(checks.all { it.version.startsWith("OpenSSH_") && it.version.length <= 512 })
        withContext(Dispatchers.IO) {
            File(context.cacheDir, "ui-review/openssh/versions.txt").apply { parentFile!!.mkdirs() }
                .writeText(checks.joinToString("\n", postfix = "\n") { "${it.id}\t${it.version}" })
        }
    }
}
