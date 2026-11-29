package dev.zakocoder.app.ui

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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.projects.ProjectRepository
import dev.zakocoder.app.warmDeviceActivity
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Generated workspace and histories, isolated from application/user preferences. */
@SdkSuppress(minSdkVersion = 30)
class ConversationDrawerDeleteUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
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
    private fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("\n") { it.text }.orEmpty()
    private fun shown(label: String) = nodes { all -> all.any { label in text(it) } }
    private fun click(label: String) = nodes { all ->
        val node = all.last { label in text(it) }
        val action = generateSequence(node) { it.parent }.firstNotNullOf { it.config.getOrNull(SemanticsActions.OnClick)?.action }
        assertTrue(action())
    }
    private fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 15000
        while (!condition()) {
            if (SystemClock.uptimeMillis() >= end) {
                capture(false, "failure")
                error(label + "; visible=" + nodes { all -> all.map(::text).filter { it.isNotBlank() }.joinToString(" | ") })
            }
            Thread.sleep(40)
        }
        instrumentation.waitForIdleSync()
    }
    private fun capture(night: Boolean, stage: String) {
        Thread.sleep(500)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val output = File(context.cacheDir, "ui-review/drawer-delete").apply { mkdirs() }
            File(output, "${if (night) "night" else "day"}-$stage.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }
    @Test(timeout = 90000) fun dayAndNightLongPressConfirmDeleteOnlyTargetConversation() {
        warmDeviceActivity()
        val own = File(context.cacheDir, "drawer-delete-${UUID.randomUUID()}").apply { mkdirs() }
        val preferenceNames = mutableSetOf<String>()
        val wrapper = object : ContextWrapper(context) {
            override fun getFilesDir() = File(own, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(own, "private").apply { mkdirs() }
            override fun getCacheDir() = File(own, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val isolated = own.name + "-" + name
                synchronized(preferenceNames) { preferenceNames += isolated }
                return super.getSharedPreferences(isolated, mode)
            }
        }
        val repository = ProjectRepository(wrapper, File(wrapper.filesDir, "workspaces"))
        val project = repository.create("独立测试工作区")
        repository.save(listOf(project)); repository.select(project.id)
        val history = AiHistoryStore(wrapper)
        fun conversation(title: String) = AiState(turn = 1, timeline = listOf(AiEntry(UUID.randomUUID().toString(), title, role = AiRole.User, turn = 1)))
        val retained = conversation("保留的对话")
        history.save(project.id, retained)
        val workbench = main { Workbench(wrapper) }
        try {
            await("Isolated workspace startup") { !workbench.state.value.loading && !workbench.state.value.busy }
            main { workbench.ai.select(project.id) }
            await("Isolated history ready") { !workbench.ai.state.value.permissionsLoading }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for (night in listOf(false, true)) {
                    val title = if (night) "删除夜间测试对话" else "删除日间测试对话"
                    val target = conversation(title)
                    history.save(project.id, target)
                    main { workbench.ai.conversation(target.conversationId) }
                    await("Target selected") { !workbench.ai.state.value.permissionsLoading && workbench.ai.state.value.conversationId == target.conversationId }
                    scenario.onActivity { activity -> activity.setContent {
                        CompositionLocalProvider(LocalWorkbenchDark provides night) {
                            WorkbenchMiuixTheme(night) {
                                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                                    val app by workbench.state.collectAsStateWithLifecycle()
                                    key(night) { ConversationDrawer(workbench, app, true, false, false, {}, { _, _ -> }) }
                                }
                            }
                        }
                    } }
                    await("Drawer conversation visible") { shown(title) }
                    Thread.sleep(500)
                    nodes { all ->
                        val node = all.last { text(it) == title }
                        val action = generateSequence(node) { it.parent }.firstNotNullOf { it.config.getOrNull(SemanticsActions.OnLongClick)?.action }
                        assertTrue(action())
                    }
                    await("Delete confirmation") { shown(context.getString(R.string.ai_history_delete_detail)) }
                    capture(night, "confirmation")
                    click(context.getString(R.string.ai_history_delete))
                    await("Target removed from drawer") { !shown(title) && shown("保留的对话") }
                    assertEquals(listOf(retained.conversationId), history.listConversations(project.id).map { it.id })
                    assertEquals(project.id, workbench.ai.state.value.projectId)
                    capture(night, "deleted")
                }
            }
        } finally {
            main { workbench.ai.stop() }
            synchronized(preferenceNames) { preferenceNames.toList() }.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
            own.deleteRecursively()
        }
    }
}
