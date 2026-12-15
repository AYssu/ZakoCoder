package dev.zakocoder.app.ui

import android.content.ContextWrapper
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.AiDeviceTest
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.warmDeviceActivity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Private general Work is not a workspace; transcripts move without source files or grants. */
@SdkSuppress(minSdkVersion = 30)
class GeneralConversationDeviceTest {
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
    @Test fun relocationRejectsCollisionAndFullDestinationAndReopensWithNewOwnership() = runBlocking {
        AiDeviceTest.Fixture(context).use { f -> withContext(Dispatchers.IO) {
            val original = AiState(checkpointId = UUID.randomUUID().toString(), turn = 1,
                timeline = listOf(AiEntry(UUID.randomUUID().toString(), "preserved transcript", role = AiRole.User, turn = 1)))
            f.history.save("source", original)
            val collision = original.copy(timeline = original.timeline.map { it.copy(text = "destination retained") })
            f.history.save("collision", collision)
            assertTrue(runCatching { f.history.move("source", original.conversationId, "collision") }.isFailure)
            assertEquals("preserved transcript", f.history.load("source").state!!.timeline.single().text)
            assertEquals("destination retained", f.history.load("collision").state!!.timeline.single().text)
            repeat(20) { f.history.save("full", AiState()) }
            assertTrue(runCatching { f.history.move("source", original.conversationId, "full") }.isFailure)
            assertEquals(original.checkpointId, f.history.load("source").state!!.checkpointId)
            // Also exercise a v1 record without additive owner metadata.
            val record = File(f.root, "history").walkTopDown().single { it.name == original.conversationId + ".json" && it.readText().contains("preserved transcript") }
            val json = org.json.JSONObject(record.readText()).apply { remove("ownerProjectId") }
            record.writeText(json.toString())
            f.history.move("source", original.conversationId, "new-owner")
            val reopened = AiHistoryStore(File(f.root, "history"))
            assertTrue(reopened.listConversations("source").isEmpty())
            val moved = reopened.load("new-owner").state!!
            assertNull(moved.checkpointId)
            assertEquals(original.timeline, moved.timeline)
            reopened.save("new-owner", moved)
            assertNull(AiHistoryStore(File(f.root, "history")).load("new-owner").state!!.checkpointId)
        } }
    }

    @Test(timeout = 90000) fun ordinaryNewChatMovesInDayAndNightAndDoesNotAdoptOldRollbackOrGrants() = runBlocking {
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
            val policies = AiPermissionStore(wrapper)
            val wb = withContext(Dispatchers.Main) { Workbench(wrapper, f.transport, f.config, policies, f.history) }
            suspend fun await(condition: () -> Boolean) = withTimeout(20000) { while (!condition()) delay(25) }
            suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
            try {
                await { !wb.state.value.loading && !wb.state.value.busy && !wb.ai.models.state.value.loading }
                assertTrue(wb.state.value.workspaces.isEmpty())
                main { wb.newGeneralConversation() }
                await { wb.state.value.projects.any { it.general && it.id == wb.ai.state.value.projectId } && !wb.state.value.busy && !wb.ai.state.value.permissionsLoading }
                assertTrue(wb.ai.state.value.conversations.isEmpty())
                val general = wb.state.value.projects.single { it.general }
                assertEquals(general.id, wb.state.value.selectedId)
                assertEquals(general.id, wb.ai.state.value.projectId)
                assertTrue(wb.state.value.workspaces.isEmpty())
                assertFalse(wb.state.value.installed)
                assertEquals(general.id, wb.generalConversationProject())
                assertEquals(1, withContext(Dispatchers.IO) { wb.projects.load().count { it.general } })
                withContext(Dispatchers.IO) { File(wb.projects.directory(general.id), "stay-here.txt").writeText("private general work") }
                main { wb.create("移动目标") }
                await { !wb.state.value.busy && wb.state.value.workspaces.size == 1 }
                val target = wb.state.value.workspaces.single()
                val deny = AiPolicy(AiPermission.Deny)
                withContext(Dispatchers.IO) { policies.save(target.id, deny) }
                val opened = AtomicReference<Pair<String, String?>?>()
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    for (dark in listOf(false, true)) {
                        val title = if (dark) "夜间普通对话" else "日间普通对话"
                        val transcript = AiState(turn = 1, checkpointId = UUID.randomUUID().toString(),
                            timeline = listOf(AiEntry(UUID.randomUUID().toString(), title, role = AiRole.User, turn = 1)))
                        withContext(Dispatchers.IO) { f.history.save(general.id, transcript) }
                        main { assertTrue(wb.openWorkspace(general.id)) }
                        await { !wb.state.value.busy && wb.state.value.selectedId == general.id && !wb.ai.state.value.permissionsLoading && wb.ai.state.value.projectId == general.id }
                        main { wb.ai.conversation(transcript.conversationId) }
                        await { !wb.ai.state.value.permissionsLoading && wb.ai.state.value.conversationId == transcript.conversationId }
                        scenario.onActivity { activity -> activity.setContent {
                            val state by wb.state.collectAsStateWithLifecycle()
                            CompositionLocalProvider(LocalWorkbenchDark provides dark) {
                                WorkbenchMiuixTheme(dark) {
                                    Surface(Modifier.fillMaxSize().safeDrawingPadding().testTag("general-theme-$dark")) {
                                        key(dark) { ConversationDrawer(wb, state, true, false, false, {}, { owner, id -> opened.set(owner to id) }) }
                                    }
                                }
                            }
                        } }
                        ui.await("Correct theme and ordinary chat") { ui.has(title) && nodes { all -> all.any { it.config.getOrNull(SemanticsProperties.TestTag) == "general-theme-$dark" } } }
                        delay(400)
                        nodes { all ->
                            val node = all.last { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == title } == true }
                            val action = generateSequence(node) { it.parent }.firstNotNullOf { it.config.getOrNull(SemanticsActions.OnLongClick)?.action }
                            assertTrue(action())
                        }
                        ui.click(R.string.conversation_move)
                        ui.await("Move explanation") { ui.has(R.string.conversation_move_detail) }
                        ui.capture("general-conversations/${if (dark) "night" else "day"}-move")
                        opened.set(null)
                        ui.click(target.name)
                        await { opened.get() == target.id to transcript.conversationId }
                        assertFalse(wb.state.value.busy)
                        withContext(Dispatchers.IO) {
                            assertFalse(f.history.listConversations(general.id).any { it.id == transcript.conversationId })
                            val moved = f.history.load(target.id, transcript.conversationId).state!!
                            assertEquals(title, moved.timeline.single().text)
                            assertNull(moved.checkpointId)
                            assertTrue(moved.recoveryNotes.any { "moved" in it })
                            assertEquals(AiPermission.Deny, policies.load(target.id).default)
                            assertTrue(File(wb.projects.directory(general.id), "stay-here.txt").exists())
                            assertFalse(File(wb.projects.directory(target.id), "stay-here.txt").exists())
                        }
                        ui.capture("general-conversations/${if (dark) "night" else "day"}-moved")
                        main { wb.ai.select(target.id) }
                        await { !wb.ai.state.value.permissionsLoading && wb.ai.state.value.projectId == target.id }
                        assertEquals(AiPermission.Deny, wb.ai.state.value.policy.default)
                        // New from an existing workspace always returns to ordinary chat.
                        main { wb.newGeneralConversation() }
                        await { !wb.state.value.busy && !wb.ai.state.value.permissionsLoading && wb.ai.state.value.projectId == general.id }
                    }
                }
            } finally {
                main { wb.ai.stop() }
                synchronized(preferences) { preferences.toList() }.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
            }
        }
    }
}
