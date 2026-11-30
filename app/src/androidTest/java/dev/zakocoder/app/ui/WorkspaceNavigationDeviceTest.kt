package dev.zakocoder.app.ui

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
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
import androidx.compose.ui.semantics.*
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.test.R as TestR
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.ai.AiEntry
import dev.zakocoder.app.ai.AiRole
import dev.zakocoder.app.ai.AiHistoryStore
import dev.zakocoder.app.ai.AiState
import dev.zakocoder.app.projects.ProjectRepository
import dev.zakocoder.app.runtime.PrivateFiles
import dev.zakocoder.app.settings.OnboardingProgress
import dev.zakocoder.app.settings.OnboardingRepository
import dev.zakocoder.app.warmDeviceActivity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Isolated real workspace/history storage; no model requests, installs or shell commands. */
@SdkSuppress(minSdkVersion = 30)
class WorkspaceNavigationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val base get() = instrumentation.targetContext

    private fun <T> main(block: () -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync { result.set(block()) }
        return result.get()
    }

    private fun <T> nodes(block: (List<SemanticsNode>) -> T): T = main {
        val all = mutableListOf<SemanticsNode>()
        fun collect(node: SemanticsNode) { all += node; node.children.forEach(::collect) }
        fun visit(view: View) {
            if (!view.isShown) return
            if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
            if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
        }
        WindowInspector.getGlobalWindowViews().forEach(::visit)
        block(all)
    }

    private fun label(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("\n") { it.text }.orEmpty()
    private fun shown(text: String) = nodes { all -> all.any { label(it) == text && it.boundsInWindow.height > 0f } }
    private fun click(text: String) = nodes { all ->
        val target = all.last { label(it) == text || text in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        val action = generateSequence(target) { it.parent }.firstNotNullOf { it.config.getOrNull(SemanticsActions.OnClick)?.action }
        assertTrue("Action is available: $text", action())
    }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (!condition()) { check(SystemClock.uptimeMillis() < deadline) { message }; Thread.sleep(40) }
        instrumentation.waitForIdleSync()
    }
    private fun capture(dark: Boolean, name: String) {
        Thread.sleep(450)
        instrumentation.waitForIdleSync()
        Thread.sleep(400)
        val directory = File(base.cacheDir, "ui-review/workspaces").apply { mkdirs() }
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(directory, "${if (dark) "night" else "day"}-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        } } finally { bitmap.recycle() }
    }

    @Test(timeout = 180000) fun workspacesOpenFilesDirectlyAndKeepCreationModes() = runBlocking {
        warmDeviceActivity()
        val token = "workspace-navigation-${UUID.randomUUID()}"
        val own = File(base.cacheDir, token).apply { mkdirs() }
        val names = mutableSetOf<String>()
        val original = base
        val isolated = object : ContextWrapper(base) {
            override fun getFilesDir() = File(own, "files").apply { mkdirs() }
            override fun getCacheDir() = File(own, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(own, "private").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = original.getSharedPreferences(
                "$token-$name".also { synchronized(names) { names += it } }, mode)
        }
        var workbench: Workbench? = null
        try {
            val history = AiHistoryStore(isolated)
            val projects = withContext(Dispatchers.IO) {
                isolated.getSharedPreferences("app_updates", Context.MODE_PRIVATE).edit().putBoolean("automatic", false).commit()
                OnboardingRepository(isolated).save(OnboardingProgress(completed = true, environmentConfirmed = false))
                val repository = ProjectRepository(isolated, File(isolated.filesDir, "workspaces").apply { mkdirs() })
                val list = listOf(repository.create("Workspace Alpha"), repository.create("Workspace Beta"))
                repository.save(list)
                repository.select(list.first().id)
                list
            }
            withContext(Dispatchers.IO) {
                projects.forEachIndexed { index, project ->
                    File(isolated.filesDir, "workspaces/${project.id}/source-$index.py").writeText("print($index)\n")
                }
            }
            val host = main { Workbench(isolated, aiHistory = history) }.also { workbench = it }
            await("Isolated workbench did not load") { !host.state.value.loading }
            var selectedProject by mutableStateOf(projects.first())
            var libraryMode by mutableStateOf(false)
            var addMode by mutableStateOf(false)
            var addRevision by mutableIntStateOf(0)
            val navigations = AtomicInteger()
            val imports = AtomicInteger()
            val creates = AtomicInteger()
            val clones = AtomicInteger()
            val bindings = AtomicInteger()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for (dark in listOf(false, true)) {
                    main { selectedProject = projects.first(); addMode = false; assertTrue(host.openWorkspace(projects.first().id)) }
                    await("Alpha workspace transaction did not finish") {
                        host.state.value.selectedId == projects.first().id && !host.state.value.busy &&
                            host.ai.state.value.let { it.projectId == projects.first().id && !it.permissionsLoading && !it.historyError }
                    }
                    scenario.onActivity { activity -> activity.setContent {
                        val state by host.state.collectAsState()
                        CompositionLocalProvider(LocalWorkbenchDark provides dark) {
                            WorkbenchMiuixTheme(dark) {
                                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                                    if (addMode) key(addRevision) {
                                        AddProjectSheet(enabled = true, onDismiss = { addMode = false },
                                            onImport = { imports.incrementAndGet() }, onCreate = { creates.incrementAndGet() },
                                            onClone = { clones.incrementAndGet() }, onBind = { bindings.incrementAndGet() })
                                    } else ProjectLibraryPage(host, state, openedId = null, onOpened = {}, onEnvironment = {}, onTerminal = {},
                                        onAi = { navigations.incrementAndGet() }, workspaceId = if (libraryMode) null else selectedProject.id)
                                }
                            }
                        }
                    } }
                    await("Alpha files open directly") { shown("source-0.py") }
                    assertFalse("The obsolete conversation intermediate page must not appear", shown(instrumentation.context.getString(TestR.string.workspace_threads_heading)))
                    capture(dark, "alpha-files")
                    main { selectedProject = projects[1]; assertTrue(host.openWorkspace(projects[1].id)) }
                    await("Beta files replace Alpha") { shown("source-1.py") && !shown("source-0.py") }
                    capture(dark, "beta-files")

                    main { addRevision++; addMode = true }
                    await("Workspace mode picker missing") { shown(base.getString(R.string.workspace_flow_local)) }
                    assertTrue(shown(base.getString(R.string.workspace_flow_local)))
                    assertFalse(shown(base.getString(R.string.mobile_import_source)))
                    assertFalse(shown(base.getString(R.string.mobile_create_empty)))
                    assertFalse(shown(base.getString(R.string.git_clone)))
                    capture(dark, "add-workspace-modes")
                    click(base.getString(R.string.workspace_flow_work))
                    await("Work actions missing") { shown(base.getString(R.string.mobile_import_source)) && shown(base.getString(R.string.mobile_create_empty)) && shown(base.getString(R.string.git_clone)) }
                    assertTrue(shown(base.getString(R.string.mobile_create_empty)))
                    assertTrue(shown(base.getString(R.string.git_clone)))
                    capture(dark, "work-actions")
                    val beforeBind = bindings.get()
                    main { addRevision++ }
                    await("Workspace mode picker did not reset") { shown(base.getString(R.string.workspace_flow_local)) }
                    click(base.getString(R.string.workspace_flow_local))
                    await("Local mode action runs after panel exit") { bindings.get() == beforeBind + 1 }
                    assertEquals(0, imports.get())
                    assertEquals(0, creates.get())
                    assertEquals(0, clones.get())
                    await("Local action closes the mode panel") { !shown(base.getString(R.string.mobile_import_source)) }
                    main { addMode = false; libraryMode = true }
                    await("Workspace library missing") { shown("Workspace Alpha") }
                    val beforeOpen = navigations.get()
                    click("Workspace Alpha")
                    await("View conversation must invoke the AI navigation callback") { navigations.get() == beforeOpen + 1 }
                    nodes { all ->
                        val target = all.last { label(it) == "Workspace Alpha" }
                        val action = generateSequence(target) { it.parent }.firstNotNullOf {
                            it.config.getOrNull(SemanticsActions.OnLongClick)?.action
                        }
                        assertTrue("Long press opens workspace management", action())
                    }
                    await("Long press management menu missing") { shown(base.getString(R.string.remove_project)) }
                    capture(dark, "workspace-actions")
                    val beforeMenuOpen = navigations.get()
                    click(base.getString(R.string.workspace_flow_open))
                    await("View conversation menu must invoke AI navigation") { navigations.get() == beforeMenuOpen + 1 }
                    main { libraryMode = false }
                }
            }
        } finally {
            withContext(NonCancellable) {
                main { workbench?.editor?.dispose(); workbench?.stopAll() }
                delay(300)
                withContext(Dispatchers.IO) {
                    PrivateFiles.deleteTree(own)
                    synchronized(names) { names.toList() }.forEach { original.deleteSharedPreferences(it) }
                }
            }
        }
    }
}
