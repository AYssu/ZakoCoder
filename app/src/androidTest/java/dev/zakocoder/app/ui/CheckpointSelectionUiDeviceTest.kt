package dev.zakocoder.app.ui

import android.content.ContextWrapper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.AiDeviceTest
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.ai.AiCheckpoints
import dev.zakocoder.app.ai.AiEntry
import dev.zakocoder.app.ai.AiPermissionStore
import dev.zakocoder.app.ai.AiRole
import dev.zakocoder.app.ai.AiState
import dev.zakocoder.app.projects.ProjectRepository
import dev.zakocoder.app.warmDeviceActivity
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Real sheet, app controller, private filesystem and checkpoint journal. No live project or model. */
@SdkSuppress(minSdkVersion = 30)
class CheckpointSelectionUiDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val ui = UpgradeUiHarness()

    @Before fun foreground() {
        assumeTrue("Isolated test installation only", context.packageName == "dev.zakocoder.app.runtimecheck")
        warmDeviceActivity()
    }

    @Test(timeout = 120000) fun dayPartialUndoAndKeep() = verify(false)
    @Test(timeout = 120000) fun nightPartialUndoAndKeep() = verify(true)

    private fun verify(dark: Boolean): Unit = runBlocking(Dispatchers.IO) {
        val theme = if (dark) "night" else "day"
        fun capture(stage: String) = ui.capture("checkpoint-selection/$theme-$stage")
        val path = "src/Settings.kt"
        val original = "val timeout = 10\r\nval retries = 2\r\nval cache = false\r\n"
        val updated = "val timeout = 30\r\nval retries = 2\r\nval cache = true\r\n"
        val retained = "val timeout = 10\r\nval retries = 2\r\nval cache = true\r\n"
        AiDeviceTest.Fixture(context).use { fixture ->
            val preferences = mutableSetOf<String>()
            val isolated = object : ContextWrapper(context) {
                override fun getFilesDir() = File(fixture.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(fixture.root, "private").apply { mkdirs() }
                override fun getCacheDir() = File(fixture.root, "cache").apply { mkdirs() }
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                    val key = "${fixture.token}-$name"
                    synchronized(preferences) { preferences.add(key) }
                    return baseContext.getSharedPreferences(key, mode)
                }
                override fun stopService(service: android.content.Intent) = false
            }
            var owned: Workbench? = null
            try {
                val projects = ProjectRepository(isolated, File(isolated.filesDir, "workspaces"))
                val project = projects.create("网络请求设置", mapOf(path to original))
                projects.save(listOf(project)); projects.select(project.id)
                val file = File(projects.directory(project.id), path)
                assertTrue(file.canonicalFile.toPath().startsWith(fixture.root.canonicalFile.toPath()))
                assertArrayEquals(original.toByteArray(), file.readBytes())
                val conversation = UUID.randomUUID().toString()
                fun store() = AiCheckpoints(fixture.history.checkpointDirectory, projects::directory)
                val key = store().begin(project.id, conversation, 1)
                file.writeText(updated)
                store().update(project.id, key, sealed = true)
                val prompt = "调整请求超时并启用缓存"
                fixture.history.save(project.id, AiState(projectId = project.id, conversationId = conversation,
                    checkpointId = key, turn = 1, timeline = listOf(AiEntry(UUID.randomUUID().toString(),
                        text = prompt, role = AiRole.User, turn = 1))))
                assertEquals(2, store().changes(project.id, key).single().hunks().size)

                val workbench = withContext(Dispatchers.Main) {
                    Workbench(isolated, fixture.transport, fixture.config, AiPermissionStore(isolated), fixture.history)
                        .also { owned = it }
                }
                ui.await("Private workspace loaded") {
                    val state = workbench.state.value
                    !state.loading && !state.busy && state.selectedId == project.id
                }
                withContext(Dispatchers.Main) { workbench.ai.select(project.id) }
                ui.await("Private checkpoint conversation selected") {
                    val state = workbench.ai.state.value
                    state.projectId == project.id && state.conversationId == conversation && state.turn == 1 &&
                        !state.permissionsLoading && !state.restoring && !state.historyError
                }
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity ->
                        ui.configureSystemBars(activity, dark)
                        activity.setContent {
                            WorkbenchMiuixTheme(dark) {
                                Surface(Modifier.fillMaxSize().systemBarsPadding()) {
                                    AiCheckpointSheet(workbench, close = {})
                                }
                            }
                        }
                    }
                    val row = context.getString(R.string.ai_checkpoint_row, 1, 1)
                    val expand = context.getString(R.string.checkpoint_expand_hunks, path)
                    val first = context.getString(R.string.checkpoint_hunk_lines, 1, 1)
                    val second = context.getString(R.string.checkpoint_hunk_lines, 3, 3)
                    val summary = context.getString(R.string.checkpoint_selection_count, 0, 1)
                    ui.await("Sealed checkpoint listed") { ui.has(row) }
                    ui.click(row)
                    ui.await("File can expand") { ui.has(path) && ui.has(expand) }
                    ui.click(expand)
                    ui.await("Both independent changes visible") { ui.has(first) && ui.has(second) }
                    ui.click(first)
                    ui.reveal(summary)
                    assertFalse(ui.has(R.string.ai_checkpoint_restore))
                    capture("selected")
                    ui.click(R.string.checkpoint_selection_undo)
                    ui.await("Undo confirmation names the selected file") {
                        ui.has(R.string.checkpoint_selection_undo_detail) && ui.has(path)
                    }
                    assertEquals(updated, file.readText())
                    capture("confirm-undo")
                    ui.clickAndAwaitWindowDismissal(R.string.checkpoint_selection_undo)
                    ui.await("No open dialog or stale selection after applying") {
                        !workbench.ai.state.value.restoring && ui.has(R.string.checkpoint_selection_undone) && ui.has(expand)
                    }
                    assertArrayEquals(retained.toByteArray(), file.readBytes())
                    assertEquals(1, store().changes(project.id, key).single().hunks().size)
                    ui.click(expand)
                    ui.await("Only the untouched change remains selectable") { ui.has(second) && !ui.has(first) }
                    capture("remaining")
                    ui.click(second)
                    ui.reveal(summary)
                    ui.click(R.string.checkpoint_selection_keep)
                    ui.await("Keep confirmation visible") { ui.has(R.string.checkpoint_selection_keep_detail) && ui.has(path) }
                    capture("confirm-keep")
                    ui.clickAndAwaitWindowDismissal(R.string.checkpoint_selection_keep)
                    ui.await("Processed file refreshed") {
                        !workbench.ai.state.value.restoring && ui.has(R.string.checkpoint_kept_file) && ui.has(R.string.checkpoint_selection_kept)
                    }
                    assertFalse(ui.has(expand))
                    assertFalse(ui.has(context.getString(R.string.checkpoint_select_file, path)))
                    assertArrayEquals(retained.toByteArray(), file.readBytes())
                    capture("kept")
                    ui.click(R.string.editor_back)
                    ui.await("Reloaded checkpoint distinguishes retained edits") {
                        ui.has(R.string.checkpoint_selection_resolved) && ui.has(context.getString(R.string.checkpoint_selection_kept_count, 1))
                    }
                    assertTrue(store().changes(project.id, key).single().kept)
                    assertEquals(1, store().workspaceRestorations(project.id).size)
                    assertEquals(0, fixture.server.requestCount)
                }
            } finally {
                withContext(Dispatchers.Main) { owned?.stopAll() }
                synchronized(preferences) { preferences.forEach { context.deleteSharedPreferences(it) } }
            }
        }
    }
}
