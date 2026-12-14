package dev.zakocoder.app

import android.content.ContextWrapper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.runtime.WorkspaceEnvironment
import dev.zakocoder.app.ui.*
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class WorkspaceTaskCenterDeviceTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
    private suspend fun waitFor(test: () -> Boolean) = withTimeout(30000) { while (!test()) delay(40) }
    private fun fixture(block: suspend (Workbench, AiDeviceTest.Fixture, ContextWrapper) -> Unit) = runBlocking<Unit> {
        check(base.packageName.endsWith(".runtimecheck"))
        AiDeviceTest.Fixture(base).use { f ->
            val prefs = mutableSetOf<String>()
            val context = object : ContextWrapper(base) {
                override fun getFilesDir() = File(f.root, "files").apply { mkdirs() }
                override fun getCacheDir() = File(f.root, "cache").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(f.root, "private").apply { mkdirs() }
                override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences(
                    (f.token + name).also { synchronized(prefs) { prefs += it } }, mode)
                override fun stopService(service: android.content.Intent) = false
            }
            val host = withContext(Dispatchers.Main) { Workbench(context, f.transport, f.config, AiPermissionStore(context), f.history) }
            try {
                waitFor { !host.state.value.loading && host.ai.state.value.configured && host.taskCenter.state.value.loaded }
                for (name in listOf("移动工作台", "文档站")) {
                    main { host.create(name) }
                    waitFor { !host.state.value.busy && host.state.value.project?.name == name }
                }
                block(host, f, context)
            } finally {
                main { host.stopAll() }
                synchronized(prefs) { prefs.toList() }.forEach(base::deleteSharedPreferences)
            }
        }
    }
    @Test(timeout = 120000) fun serialAcrossWorkspacesStopsOnFailureAndBlocksDependents() = fixture { host, f, context ->
        val center = host.taskCenter
        val (one, two) = host.state.value.workspaces
        assertTrue(center.add(one.id, "ONE_ONLY", null))
        assertTrue(center.add(two.id, "TWO_ONLY", center.rows.value.first().id))
        assertTrue(center.add(two.id, "NEVER_SEND", center.rows.value.last().id))
        assertTrue(center.add(one.id, "NEXT_BATCH", null))
        f.enqueue("ONE_ANSWER"); f.server.enqueue(MockResponse().setResponseCode(400).setBody("Rejected fixture task"))
        main { center.start(); center.start() }
        waitFor { !center.state.value.running }
        val rows = center.rows.value
        assertEquals(listOf(WorkspaceTaskStatus.Completed, WorkspaceTaskStatus.Failed, WorkspaceTaskStatus.Blocked, WorkspaceTaskStatus.Pending), rows.map { it.status })
        assertEquals(2, f.server.requestCount)
        assertTrue(f.server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8().contains("ONE_ONLY"))
        val second = f.server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()
        assertTrue(second.contains("TWO_ONLY")); assertFalse(second.contains("ONE_ONLY")); assertFalse(second.contains("ONE_ANSWER"))
        assertNotEquals(rows[0].conversation, rows[1].conversation)
        val firstHistory = f.history.load(one.id, rows[0].conversation).state!!
        assertEquals(rows[0].conversation, firstHistory.conversationId)
        assertTrue(firstHistory.timeline.any { it.text == "ONE_ANSWER" })
        assertFalse(firstHistory.timeline.any { it.text == "TWO_ONLY" })
        val secondHistory = f.history.load(two.id, rows[1].conversation).state!!
        assertEquals(rows[1].conversation, secondHistory.conversationId)
        assertTrue(secondHistory.timeline.any { it.text == "TWO_ONLY" })
        assertFalse(secondHistory.timeline.any { it.text == "ONE_ONLY" })
        assertEquals(rows, WorkspaceTaskStore(context.noBackupFilesDir).load())
        f.enqueue("next")
        main { center.start() }
        waitFor { !center.state.value.running }
        assertEquals(WorkspaceTaskStatus.Completed, center.rows.value.last().status)
        assertEquals(3, f.server.requestCount)
    }
    @Test(timeout = 90000) fun cancelOnlyOwnedRunningTurnAndNeverReplayAfterRestart() = fixture { host, f, context ->
        val center = host.taskCenter
        val id = host.state.value.workspaces.first().id
        assertTrue(center.add(id, "slow", null))
        val parent = center.rows.value.single().id
        assertTrue(center.add(id, "child", parent))
        f.enqueue("late", responseDelayMillis = 6000)
        main { center.start() }
        waitFor { f.server.requestCount == 1 }
        val restored = WorkspaceTaskStore(context.noBackupFilesDir).load()
        assertEquals(listOf(WorkspaceTaskStatus.Interrupted, WorkspaceTaskStatus.Blocked), restored.map { it.status })
        main { center.cancel(parent) }
        waitFor { !center.state.value.running }
        assertEquals(listOf(WorkspaceTaskStatus.Cancelled, WorkspaceTaskStatus.Blocked), center.rows.value.map { it.status })
        assertEquals(1, f.server.requestCount)
    }
    @Test(timeout = 90000) fun pauseExcludesLateAddsAndRemovingProjectDoesNotReleaseItsChild() = fixture { host, f, _ ->
        val (one, two) = host.state.value.workspaces
        val center = host.taskCenter
        assertTrue(center.add(one.id, "first", null))
        assertTrue(center.add(one.id, "second", null))
        val second = center.rows.value.last().id
        assertTrue(center.add(two.id, "blocked", second))
        f.enqueue("ok", responseDelayMillis = 850)
        main { center.start() }
        waitFor { f.server.requestCount == 1 }
        assertTrue(center.add(two.id, "late", null))
        main { center.pauseAfterCurrent() }
        waitFor { !center.state.value.running }
        assertEquals(1, f.server.requestCount)
        assertEquals(WorkspaceTaskStatus.Pending, center.rows.value[1].status)
        center.forget(one.id)
        assertEquals(listOf(WorkspaceTaskStatus.Blocked, WorkspaceTaskStatus.Pending), center.rows.value.map { it.status })
        main { center.cancel(center.rows.value.last().id) }
        waitFor { center.rows.value.last().status == WorkspaceTaskStatus.Cancelled }
        assertEquals(1, f.server.requestCount)
    }

    @Test(timeout = 90000) fun taskCenterAndCacheOptionsDayNight() = fixture { host, f, context ->
        val center = host.taskCenter
        val id = host.state.value.workspaces.first().id
        val ui = UpgradeUiHarness()
        warmDeviceActivity()
        for (dark in listOf(false, true)) ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val theme = if (dark) "night" else "day"
            scenario.onActivity { activity -> activity.setContent { WorkbenchMiuixTheme(dark) { WorkspaceTaskPage(host) {} } } }
            val prompt = if (dark) "复核构建结果" else "运行项目测试并检查结果"
            ui.setField(R.string.center_prompt, prompt)
            ui.click(R.string.center_add)
            ui.await("pending task") { ui.has(prompt) && ui.has(R.string.center_pending) }
            ui.capture("task-center/$theme-tasks")
            ui.click(R.string.center_start)
            ui.await("explicit start confirmation") { ui.has(R.string.cancel) }
            ui.click(R.string.cancel)
            assertEquals(0, f.server.requestCount)
            scenario.onActivity { activity -> activity.setContent { WorkbenchMiuixTheme(dark) {
                Surface(Modifier.fillMaxSize().systemBarsPadding()) { Column { WorkspaceEnvironmentOption(host.runtime.projectEnvironment, id, true) } }
            } } }
            ui.await("cache option") { ui.has(R.string.workspace_env_title) }
            if (!WorkspaceEnvironment(context).enabled(id)) ui.click(R.string.workspace_env_title)
            ui.await("project option persists") { ui.has(R.string.workspace_env_reset) }
            ui.capture("task-center/$theme-cache")
        }
    }
}
