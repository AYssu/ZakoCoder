package dev.zakocoder.app.ui

import android.content.ContextWrapper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.AiEntry
import dev.zakocoder.app.ai.AiHistoryStore
import dev.zakocoder.app.ai.AiRole
import dev.zakocoder.app.ai.AiState
import dev.zakocoder.app.ai.semanticMatches
import dev.zakocoder.app.memory.MemoryCategory
import dev.zakocoder.app.memory.MemoryController
import dev.zakocoder.app.projects.Project
import dev.zakocoder.app.warmDeviceActivity
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Use real isolated transcripts and proposals; neither UI scenario has a model/network dependency. */
@SdkSuppress(minSdkVersion = 30)
class RecallUiDeviceTest {
    private val ui = UpgradeUiHarness()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val project = Project("mobile", "移动工作区", emptySet())
    private val query = "打包"
    private val body = "Compile Kotlin with Gradle offline."
    private val original = "离线构建约定"
    private val suggestion = "本地编译方式"
    private val proposedBody = "Use Gradle to build Kotlin offline."

    @Before fun foreground() = warmDeviceActivity()
    @Test(timeout = 180000) fun daySemanticSearchAndMemoryReview() = review(false)
    @Test(timeout = 180000) fun nightSemanticSearchAndMemoryReview() = review(true)

    private fun review(dark: Boolean) {
        val root = File(context.cacheDir, "recall-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = File(root, "private").apply { mkdirs() }
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val history = AiHistoryStore(isolated)
        val memory = MemoryController(isolated, scope)
        val theme = if (dark) "night" else "day"
        try {
            val answer = AiEntry(UUID.randomUUID().toString(), body, role = AiRole.Assistant, turn = 1)
            val chat = AiState(projectId = project.id, turn = 1, timeline = listOf(
                AiEntry(UUID.randomUUID().toString(), "离线模式下怎样运行工程？", role = AiRole.User, turn = 1), answer))
            runBlocking {
                withContext(Dispatchers.IO) { history.save(project.id, chat) }
                memory.load().join()
                memory.setAutoApply(true).join()
                memory.add(original, body, workspaceId = project.id, category = MemoryCategory.Project).join()
                memory.add("输出习惯", "优先使用简体中文。", category = MemoryCategory.Preference).join()
                memory.proposeChange("create", suggestion, proposedBody, "conversation:移动端开发",
                    workspaceId = project.id, category = MemoryCategory.Project, evidence = "离线使用 Gradle 编译 Kotlin 项目。",
                    rationale = "记录离线环境下的编译方式。").join()
            }
            assertNull(memory.state.value.error)
            assertTrue(memory.state.value.settings.autoApply)
            assertEquals(suggestion, memory.state.value.proposals.single().title)
            val saved = memory.state.value.entries.filterNot { it.pending }
            val opened = AtomicReference<Triple<String, String, String>>()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    ui.configureSystemBars(activity, dark)
                    activity.setContent {
                        CompositionLocalProvider(LocalWorkbenchDark provides dark) {
                            WorkbenchMiuixTheme(dark) {
                                Surface(Modifier.fillMaxSize().systemBarsPadding()) {
                                    ConversationSearchSheet(listOf(project),
                                        search = { text -> withContext(Dispatchers.IO) {
                                            history.searchConversations(listOf(project.id), text)
                                        } },
                                        semanticSearch = { text ->
                                            val candidates = withContext(Dispatchers.IO) {
                                                history.semanticCandidates(listOf(project.id), null) { ensureActive() }
                                            }
                                            withContext(Dispatchers.Default) { candidates.semanticMatches(text, 60) }
                                        },
                                        onHit = { id, conversation, entry -> opened.set(Triple(id, conversation, entry)) },
                                        onDismiss = {})
                                }
                            }
                        }
                    }
                }
                ui.await("Semantic mode is available") { ui.has(R.string.recall_semantic) && ui.has(R.string.conversation_search_hint) }
                ui.setField(R.string.conversation_search_query, query)
                ui.await("Exact search cannot find a translated term") { ui.has(R.string.conversation_search_empty) }
                ui.click(R.string.recall_semantic)
                ui.await("Semantic mode recalls the assistant body without a literal match") {
                    ui.has(body) && ui.has(context.getString(R.string.conversation_search_results, 1))
                }
                ui.capture("recall/$theme-conversation-search")
                ui.click(body)
                assertEquals(Triple(project.id, chat.conversationId, answer.id), opened.get())
                // Keep one foreground activity across both screens. Closing the last activity
                // before starting another can strand the instrumentation behind another app.
                scenario.onActivity { activity ->
                    ui.configureSystemBars(activity, dark)
                    activity.setContent {
                        CompositionLocalProvider(LocalWorkbenchDark provides dark) {
                            WorkbenchMiuixTheme(dark) {
                                Surface(Modifier.fillMaxSize().systemBarsPadding()) {
                                    AgentMemoryPage(memory, workspaceId = project.id, workspaceName = project.name) {}
                                }
                            }
                        }
                    }
                }
                ui.await("Confirmed entries loaded") { ui.has(original) && !memory.state.value.loading }
                ui.setField(R.string.agent_memory_search, query)
                ui.await("The active result matches by meaning, not title or body substring") {
                    val state = memory.state.value
                    !state.searching && state.query == query && state.visible.singleOrNull()?.title == original &&
                        ui.has(body) && !ui.has(suggestion) && !ui.has("输出习惯")
                }
                ui.capture("recall/$theme-memory-search")
                ui.click(R.string.agent_memory_clear_search)
                ui.await("Pending entries reappear when the search is cleared") {
                    val state = memory.state.value
                    state.query.isEmpty() && !state.searching && state.pendingVisible.singleOrNull()?.title == suggestion
                }
                ui.click(context.getString(R.string.agent_memory_filter_pending, 1))
                ui.click(suggestion)
                val similarTitle = context.getString(R.string.recall_similar, original)
                ui.await("Similar entry shown for a differently worded proposal") { ui.has(similarTitle) && ui.has(body) }
                ui.reveal(proposedBody)
                ui.capture("recall/$theme-similar-review")
                ui.click(R.string.agent_memory_dismiss)
                ui.await("Confirm dismissal of this proposal only") { ui.has(R.string.agent_memory_dismiss_title) }
                ui.clickAndAwaitWindowDismissal(R.string.agent_memory_confirm_dismiss)
                ui.await("Review dismissed without applying changes") { memory.state.value.proposals.isEmpty() }
                val restored = MemoryController(isolated, scope)
                runBlocking { restored.load().join() }
                assertNull(restored.state.value.error)
                assertEquals(saved, restored.state.value.entries)
            }
        } finally {
            runBlocking { scope.coroutineContext[Job]?.cancelAndJoin() }
            root.deleteRecursively()
        }
    }
}
