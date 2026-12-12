package dev.zakocoder.app.ui

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.view.Choreographer
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.editor.EditorLanguages
import dev.zakocoder.app.warmDeviceActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/** Real AiPage/component rendering, with deterministic before-first-response state snapshots.
 * No network, Ubuntu, paid model, user history or foreground service is needed. Full send-path
 * timing is covered separately; these fixtures isolate presentation regressions from transport.
 */
@SdkSuppress(minSdkVersion = 30)
class AiSendPresentationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val ui = UpgradeUiHarness()

    @Test(timeout = 90000) fun emptyConversationRendersFirstUserWithoutAResponse() = conversation(0, false)
    @Test(timeout = 90000) fun newTurnDoesNotRestartCompletedAnswerIn24MessageHistory() = conversation(24, false)
    @Test(timeout = 90000) fun newTurnDoesNotRestartCompletedLargeMarkdownAnswer() = conversation(24, true)

    private fun conversation(messageCount: Int, largeMarkdown: Boolean) = runBlocking {
        warmDeviceActivity()
        val own = File(context.cacheDir, "send-presentation-${UUID.randomUUID()}")
        val preferenceNames = mutableSetOf<String>()
        val isolated = object : ContextWrapper(context) {
            override fun getFilesDir() = File(own, "files").apply { mkdirs() }
            override fun getCacheDir() = File(own, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(own, "no-backup").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("${own.name}-$name".also { preferenceNames += it }, mode)
            // This fixture owns UI state, not an actual running task. Never promote the user's service.
            override fun startForegroundService(service: Intent): ComponentName =
                ComponentName(packageName, "dev.zakocoder.app.terminal.DevelopmentService")
        }
        var workbench: Workbench? = null
        val frames = SendFrames()
        try {
            val wb = withContext(Dispatchers.Main) { Workbench(isolated) }.also { workbench = it }
            await("isolated workbench loaded") { !wb.state.value.loading }
            withContext(Dispatchers.Main) { wb.create("发送展示回归") }
            await("isolated project ready") {
                !wb.state.value.busy && wb.state.value.project != null &&
                    !wb.ai.state.value.permissionsLoading && !wb.ai.state.value.restoring &&
                    !wb.ai.models.state.value.loading
            }
            val owner = requireNotNull(wb.state.value.project).id
            val lastBody = if (largeMarkdown) buildString {
                append("## Completed markdown\n\n")
                repeat(35) { append("- 已完成检查 **component $it**，保留 `stable_$it`。\n") }
                append("\nLAST_COMPLETED_ANSWER")
            } else "LAST_COMPLETED_ANSWER"
            val history = List(messageCount) { index ->
                AiEntry("history-$index", if (index == messageCount - 1) lastBody else "History message $index",
                    role = if (index % 2 == 0) AiRole.User else AiRole.Assistant, turn = index / 2 + 1)
            }
            val finished = AiState(projectId = owner, conversationId = UUID.randomUUID().toString(),
                timeline = history, turn = messageCount / 2, phase = AiPhase.Completed)
            val flow = controllerState(wb.ai)
            withContext(Dispatchers.Main) { flow.value = finished }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    CompositionLocalProvider(LocalWorkbenchDark provides false) {
                        WorkbenchMiuixTheme(false) {
                            Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                                val state by wb.state.collectAsState()
                                AiPage(wb, state, onModels = {}, onProjects = {}, onTerminal = {})
                            }
                        }
                    }
                } }
                if (history.isNotEmpty()) ui.await("last completed answer has its own copy action") {
                    messageHasCopy(history.last().id)
                }
                nextFrames(4)
                withContext(Dispatchers.Main) {
                    frames.start()
                    // Exact retained-history transition before this turn's assistant exists.
                    flow.value = finished.copy(active = true, turn = finished.turn + 1, phase = AiPhase.Requesting,
                        timeline = history + AiEntry("new-user", "NEW_TASK_AWAITING_FIRST_RESPONSE", role = AiRole.User,
                            turn = finished.turn + 1))
                }
                nextFrames(6)
                if (history.isNotEmpty()) {
                    assertTrue("A new task must not turn the previous answer into a streaming message or hide its copy action",
                        messageHasCopy(history.last().id))
                }
                ui.await("new task renders before any model response") { ui.has("NEW_TASK_AWAITING_FIRST_RESPONSE") }
                assertTrue("Presentation fixture has no invented assistant response",
                    wb.ai.state.value.timeline.none { it.turn == finished.turn + 1 && it.role == AiRole.Assistant })
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                frames.stop("history=$messageCount largeMarkdown=$largeMarkdown")
                workbench?.let { wb ->
                    wb.stopAll()
                    cancelOwner(wb.ai)
                    cancelOwner(wb)
                }
            }
            withContext(NonCancellable + Dispatchers.IO) {
                own.deleteRecursively()
                preferenceNames.forEach(context::deleteSharedPreferences)
            }
        }
    }

    @Test(timeout = 90000) fun newTurnKeepsSealedHistoricalChangesVisibleWithoutReload() = runBlocking {
        warmDeviceActivity()
        val project = UUID.randomUUID().toString()
        val conversation = UUID.randomUUID().toString()
        val checkpoint = AiCheckpoint("sealed-history", 1L, 1, 1, false, true, false, conversation)
        val initial = AiState(projectId = project, conversationId = conversation, turn = 1,
            checkpointId = checkpoint.id, phase = AiPhase.Completed)
        val state = mutableStateOf(initial)
        val metadataReads = AtomicInteger()
        val bodyReads = AtomicInteger()
        val repeatedRead = CompletableDeferred<Unit>()
        val languages = EditorLanguages(context)
        val frames = SendFrames()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    CompositionLocalProvider(LocalWorkbenchDark provides false) {
                        WorkbenchMiuixTheme(false) {
                            Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                                Column(Modifier.fillMaxWidth()) {
                                    AiConversationChangeCard(state.value, 1, languages, onUndo = {},
                                        loadCheckpoints = {
                                            if (metadataReads.incrementAndGet() > 1) repeatedRead.await()
                                            listOf(checkpoint)
                                        }, loadChanges = {
                                            bodyReads.incrementAndGet()
                                            listOf(AiCheckpointChange("Main.kt", "before", "after\nadded"))
                                        }, compact = true)
                                }
                            }
                        }
                    }
                } }
                ui.await("sealed history change action loaded") { ui.has(R.string.ai_file_changes_title) }
                assertEquals(1, metadataReads.get())
                assertEquals(1, bodyReads.get())
                withContext(Dispatchers.Main) {
                    frames.start()
                    state.value = initial.copy(turn = 2, active = true, checkpointId = null, phase = AiPhase.Requesting)
                }
                nextFrames(6)
                assertTrue("The sealed previous turn's change button must remain visible while the next task starts",
                    ui.has(R.string.ai_file_changes_title))
                assertEquals("Starting an unrelated turn must not re-read historical checkpoint metadata", 1, metadataReads.get())
                assertEquals("Starting an unrelated turn must not re-read sealed file bodies", 1, bodyReads.get())
                withContext(Dispatchers.Main) { state.value = state.value.copy(active = false, phase = AiPhase.Completed) }
                nextFrames(3)
                assertEquals("Finishing the unrelated turn must not reload sealed history either", 1, metadataReads.get())
                repeatedRead.complete(Unit)
                withContext(Dispatchers.Main) { state.value = state.value.copy(workspaceRevision = state.value.workspaceRevision + 1) }
                ui.await("explicit workspace revision refreshes historical checkpoints") {
                    metadataReads.get() == 2 && bodyReads.get() == 2 && ui.has(R.string.ai_file_changes_title)
                }
            }
        } finally {
            repeatedRead.complete(Unit)
            withContext(NonCancellable + Dispatchers.Main) { frames.stop("sealed-historical-changes") }
        }
    }

    @Test(timeout = 90000) fun finishingCurrentTurnLoadsItsNewlySealedChanges() = runBlocking {
        warmDeviceActivity()
        val conversation = UUID.randomUUID().toString()
        val sealed = AtomicBoolean(false)
        val checkpoint = AiCheckpoint("current-task", 1L, 1, 1, false, false, false, conversation)
        val state = mutableStateOf(AiState(projectId = UUID.randomUUID().toString(), conversationId = conversation,
            turn = 1, active = true, checkpointId = checkpoint.id))
        val metadataReads = AtomicInteger()
        val bodyReads = AtomicInteger()
        val languages = EditorLanguages(context)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                CompositionLocalProvider(LocalWorkbenchDark provides false) {
                    WorkbenchMiuixTheme(false) {
                        Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                            Column {
                                AiConversationChangeCard(state.value, 1, languages, onUndo = {},
                                    loadCheckpoints = { metadataReads.incrementAndGet(); listOf(checkpoint.copy(sealed = sealed.get())) },
                                    loadChanges = { bodyReads.incrementAndGet(); listOf(AiCheckpointChange("Main.kt", "before", "after")) },
                                    compact = true)
                            }
                        }
                    }
                }
            } }
            await("current task metadata observed") { metadataReads.get() == 1 }
            assertEquals("An active checkpoint must not be presented as sealed", 0, bodyReads.get())
            sealed.set(true)
            withContext(Dispatchers.Main) { state.value = state.value.copy(active = false, phase = AiPhase.Completed) }
            ui.await("the completed task displays its newly sealed changes") {
                metadataReads.get() == 2 && bodyReads.get() == 1 && ui.has(R.string.ai_file_changes_title)
            }
        }
    }

    /** Scope the assertion to one history row; other answers' copy buttons must not mask a regression. */
    private fun messageHasCopy(id: String): Boolean {
        val result = AtomicBoolean()
        val copy = context.getString(R.string.ai_copy_response)
        instrumentation.runOnMainSync {
            fun hasCopy(node: SemanticsNode): Boolean =
                copy in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() || node.children.any(::hasCopy)
            fun collect(node: SemanticsNode) {
                if (node.config.getOrNull(SemanticsProperties.TestTag) == "ai-message-$id" && hasCopy(node)) result.set(true)
                node.children.forEach(::collect)
            }
            fun visit(view: android.view.View) {
                if (!view.isShown) return
                if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
                if (view is android.view.ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
            }
            android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::visit)
        }
        return result.get()
    }

    @Suppress("UNCHECKED_CAST")
    private fun controllerState(controller: AiController): MutableStateFlow<AiState> =
        AiController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(controller) as MutableStateFlow<AiState>

    private fun cancelOwner(owner: Any) {
        (owner.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(owner) as CoroutineScope).cancel()
    }

    private suspend fun await(label: String, predicate: () -> Boolean) {
        try { withTimeout(25000) { while (!predicate()) delay(50) } }
        catch (failure: TimeoutCancellationException) { throw AssertionError(label, failure) }
    }

    private fun nextFrames(count: Int) {
        val latch = CountDownLatch(count)
        instrumentation.runOnMainSync {
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    latch.countDown()
                    if (latch.count > 0) Choreographer.getInstance().postFrameCallback(this)
                }
            }
            Choreographer.getInstance().postFrameCallback(callback)
        }
        assertTrue("Production UI submits $count frame callbacks", latch.await(5, TimeUnit.SECONDS))
    }

    /** Observation only: correctness gates above must not depend on a particular device refresh rate. */
    private class SendFrames : Choreographer.FrameCallback {
        private var previous = 0L
        private var running = false
        private val gaps = mutableListOf<Long>()
        fun start() {
            previous = System.nanoTime()
            running = true
            Choreographer.getInstance().postFrameCallback(this)
        }
        override fun doFrame(frameTimeNanos: Long) {
            gaps += ((frameTimeNanos - previous).coerceAtLeast(0) / 1_000_000L)
            previous = frameTimeNanos
            if (running) Choreographer.getInstance().postFrameCallback(this)
        }
        fun stop(label: String) {
            running = false
            Choreographer.getInstance().removeFrameCallback(this)
            println("SEND_PRESENTATION $label frames=${gaps.size} maxGapMs=${gaps.maxOrNull() ?: 0} gapsOver32ms=${gaps.count { it > 32 }}")
        }
    }
}
