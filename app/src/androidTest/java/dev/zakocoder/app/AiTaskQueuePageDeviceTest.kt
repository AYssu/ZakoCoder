package dev.zakocoder.app

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.platform.ViewRootForTest
import android.view.inspector.WindowInspector
import android.view.ViewGroup
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.ui.ZakoCoderApp
import kotlinx.coroutines.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Real application page, actual composer callbacks and isolated TLS controller; synthetic project only. */
class AiTaskQueuePageDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var failureScreenshot = "failure"
    private var diagnostic: () -> String = { "Workbench not yet created" }
    private fun <T> semantics(block: (List<SemanticsNode>) -> T): T {
        val result = java.util.concurrent.atomic.AtomicReference<T>()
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
    private fun find(label: String) = semantics { all -> all.lastOrNull { node ->
        node.boundsInWindow.width > 0 && node.boundsInWindow.height > 0 && (
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                label in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty())
    } }
    private fun composerText() = semantics { all -> all.firstOrNull {
        it.config.getOrNull(SemanticsActions.SetText) != null
    }?.config?.getOrNull(SemanticsProperties.EditableText)?.text }
    private suspend fun await(label: String, predicate: () -> Boolean) {
        try { withTimeout(25000) { while (!predicate()) delay(60) } }
        catch (error: TimeoutCancellationException) {
            try { screenshot(failureScreenshot) } catch (_: Exception) { }
            throw AssertionError("$label\n${diagnostic()}", error)
        }
    }
    private suspend fun click(label: String) {
        await("Enabled action: $label") {
            semantics { all ->
                fun enabled(node: SemanticsNode) = node.boundsInWindow.width > 0 && node.boundsInWindow.height > 0 &&
                    generateSequence(node) { it.parent }.none { it.config.getOrNull(SemanticsProperties.Disabled) != null }
                val matches = all.asReversed().filter { node -> enabled(node) && (
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                        label in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()) }
                val action = matches.firstNotNullOfOrNull { node -> generateSequence(node) { it.parent }.filter(::enabled)
                    .firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.action } }
                action?.invoke() == true
            }
        }
        // Streaming indicators keep the UI busy; do not wait for the gated request to finish.
        delay(120)
    }
    private suspend fun enter(text: String) {
        await("Enabled actual composer") { composerText() != null }
        semantics { all ->
            val field = all.single { it.config.getOrNull(SemanticsActions.SetText) != null }
            assertTrue("Set actual composer text", field.config[SemanticsActions.SetText]
                .action!!.invoke(androidx.compose.ui.text.AnnotatedString(text)))
        }
        await("Composer displays input") { composerText() == text }
    }
    private suspend fun screenshot(name: String) {
        delay(250)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            withContext(Dispatchers.IO) {
                File(context.cacheDir, "ui-review/ai-task-queue-page/$name.png").apply { parentFile!!.mkdirs() }
                    .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
        } finally { bitmap.recycle() }
    }
    private fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().toString(Charsets.UTF_8).trim() }
    private class Replies : Dispatcher() {
        data class Reply(val text: String, val calls: List<AiCall>, val gate: CountDownLatch?)
        private val replies = LinkedBlockingQueue<Reply>()
        fun add(text: String = "", calls: List<AiCall> = emptyList(), gate: CountDownLatch? = null) { replies.put(Reply(text, calls, gate)) }
        override fun dispatch(request: RecordedRequest): MockResponse {
            val reply = replies.poll(30, TimeUnit.SECONDS) ?: return MockResponse().setResponseCode(500)
            if (reply.gate?.await(45, TimeUnit.SECONDS) == false) return MockResponse().setResponseCode(504)
            val delta = JSONObject().put("content", reply.text)
            if (reply.calls.isNotEmpty()) delta.put("tool_calls", JSONArray(reply.calls.mapIndexed { index, call ->
                JSONObject().put("index", index).put("id", call.id).put("function", JSONObject().put("name", call.name).put("arguments", call.arguments))
            }))
            val body = "data: ${JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", delta)))}\n\n" +
                "data: ${JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject()).put("finish_reason", if (reply.calls.isEmpty()) "stop" else "tool_calls")))}\n\n" +
                "data: [DONE]\n\n"
            return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
        }
    }

    @Test(timeout = 240000) fun dayActualComposerSteeringQueueRemovalStopAndContinue() = runBlocking { exercise(false) }
    @Test(timeout = 240000) fun nightActualComposerSteeringQueueRemovalStopAndContinue() = runBlocking { exercise(true) }

    private suspend fun exercise(dark: Boolean) {
        check(context.packageName.endsWith(".runtimecheck"))
        val automation = instrumentation.uiAutomation
        val previousFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply {
            this.flags = this.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val fixture = withContext(Dispatchers.IO) { AiDeviceTest.Fixture(context, timeoutSeconds = 90, readTimeoutSeconds = 60) }
        val replies = Replies()
        fixture.server.dispatcher = replies
        val firstGate = CountDownLatch(1)
        val stoppedGate = CountDownLatch(1)
        val isolated = object : ContextWrapper(context) {
            override fun getFilesDir() = File(fixture.root, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(fixture.root, "private").apply { mkdirs() }
            override fun getCacheDir() = File(fixture.root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = context.getSharedPreferences("${fixture.token}-$name", mode)
            override fun stopService(service: android.content.Intent) = false
        }
        var owned: Workbench? = null
        val theme = if (dark) "night" else "day"
        failureScreenshot = "$theme-failure"
        val previousNight = withContext(Dispatchers.IO) { shell("cmd uimode night").substringAfter(":").trim() }
        check(previousNight in setOf("yes", "no", "auto", "custom_schedule", "custom_bedtime"))
        try {
            withContext(Dispatchers.IO) {
                shell("cmd uimode night ${if (dark) "yes" else "no"}")
                fixture.config.save(fixture.server.url("/v1").toString(), "gpt-6.1-sol", "test-only-placeholder")
                isolated.getSharedPreferences("app_updates", 0).edit().putBoolean("automatic", false).commit()
                dev.zakocoder.app.settings.OnboardingRepository(isolated).save(
                    dev.zakocoder.app.settings.OnboardingProgress(completed = true))
            }
            withContext(Dispatchers.Main) {
                owned = Workbench(isolated, aiTransport = fixture.transport, aiConfig = fixture.config,
                    aiHistory = fixture.history, aiPermissions = AiPermissionStore(isolated))
            }
            val workbench = requireNotNull(owned)
            diagnostic = {
                val state = workbench.ai.state.value
                val models = workbench.ai.models.state.value
                "configured=${state.configured}, projectSelected=${workbench.state.value.project != null}, busy=${workbench.state.value.busy}, " +
                    "active=${state.active}, phase=${state.phase}, permissionsLoading=${state.permissionsLoading}, permissionsSaving=${state.permissionsSaving}, " +
                    "restoring=${state.restoring}, imagesLoading=${state.imagesLoading}, historyError=${state.historyError}, skillsLoading=${state.skillsLoading}, " +
                    "modelsLoading=${models.loading}, modelsSaving=${models.saving}, failure=${state.failureKind}\n${state.taskDiagnostic}"
            }
            await("Workbench initialized") { !workbench.state.value.loading && !workbench.ai.models.state.value.loading && !workbench.mcp.state.value.loading }
            val projectName = "移动端队列验收 ${fixture.token.takeLast(6)}"
            withContext(Dispatchers.Main) { workbench.create(projectName) }
            await("Synthetic project created") { !workbench.state.value.busy && workbench.state.value.project != null }
            withContext(Dispatchers.Main) { workbench.ai.select(workbench.state.value.selectedId) }
            val ai = workbench.ai
            await("Project assistant ready") { ai.state.value.configured && !ai.state.value.restoring &&
                ai.state.value.projectId == workbench.state.value.selectedId && !ai.state.value.permissionsLoading && !ai.state.value.skillsLoading }
            // This case proves steering preserves an explicit Ask policy, independent of product defaults.
            withContext(Dispatchers.Main) { ai.setPolicy(AiPolicy(AiPermission.Ask)) }
            await("Explicit fixture policy saved") { !ai.state.value.permissionsSaving && ai.state.value.policy.default == AiPermission.Ask }
            replies.add(calls = listOf("one", "two").map { id -> AiCall(id, "write_file", JSONObject()
                .put("path", "$id.txt").put("content", "never write").put("reason", "测试未执行工具的完整回执").toString()) }, gate = firstGate)
            replies.add("已收到补充要求，没有修改文件。")
            withContext(Dispatchers.IO) { warmDeviceActivity() }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { ZakoCoderApp(workbench) } }
                // setContent schedules composition. Wait for this fixture's page rather than
                // writing into MainActivity's previous application composer before replacement.
                await("Isolated application page composed") { find(projectName) != null }
                instrumentation.waitForIdleSync()
                enter("先创建两个测试文件")
                click(context.getString(R.string.ai_send))
                await("First actual request in flight") { ai.state.value.active && fixture.server.requestCount == 1 }
                val supplement = "先不要写文件，检查现有实现"
                enter(supplement)
                await("Both running input actions visible") { find(context.getString(R.string.ai_queue_steer)) != null && find(context.getString(R.string.ai_queue_followup)) != null }
                screenshot("$theme-running-supplement")
                click(context.getString(R.string.ai_queue_steer))
                await("Actual controller holds pending supplement") { ai.state.value.queuedMessages.any { it.text == supplement && it.status == AiQueuedStatus.Pending } }
                await("Composer cleared by supplement callback") { composerText() == "" }
                await("Pending supplement is rendered") { find(supplement) != null }
                screenshot("$theme-supplement-pending")
                firstGate.countDown()
                await("Supplement applied and task completed") { !ai.state.value.active && ai.state.value.phase == AiPhase.Completed }
                assertEquals(listOf(AiToolStatus.Cancelled, AiToolStatus.Cancelled), ai.state.value.events.map { it.status })
                assertEquals(AiPermission.Ask, ai.state.value.policy.permission(AiTool.WriteFile))
                assertTrue(ai.state.value.timeline.any { it.role == AiRole.User && it.originalInput == supplement })
                val transcript = JSONArray(ai.state.value.contextTurns.single())
                val messages = (0 until transcript.length()).map(transcript::getJSONObject)
                val supplementIndex = messages.indexOfFirst { it.optString("content") == supplement }
                assertTrue(supplementIndex > 0)
                for (id in listOf("one", "two")) assertTrue(messages.indexOfFirst { it.optString("tool_call_id") == id } in 0 until supplementIndex)
                screenshot("$theme-supplement-applied")

                replies.add(text = "任务停止后的响应不会被继续执行", gate = stoppedGate)
                enter("整理下一阶段检查清单"); click(context.getString(R.string.ai_send))
                await("Second task is in flight") { ai.state.value.active && fixture.server.requestCount == 3 }
                enter("完成后运行单元测试"); click(context.getString(R.string.ai_queue_followup))
                await("Follow-up queued through actual page") { ai.state.value.queuedMessages.count { it.status == AiQueuedStatus.Pending } == 1 }
                click(context.getString(R.string.ai_queue_cancel))
                await("Remove callback cancels queued item") { ai.state.value.queuedMessages.none { it.status == AiQueuedStatus.Pending } }
                val next = "仅列出验证步骤，不执行修改"
                enter(next); click(context.getString(R.string.ai_queue_followup))
                await("Replacement follow-up is pending") { ai.state.value.queuedMessages.singleOrNull { it.status == AiQueuedStatus.Pending }?.text == next }
                await("Pending follow-up is rendered") { find(next) != null }
                screenshot("$theme-followup-pending")
                click(context.getString(R.string.ai_stop))
                stoppedGate.countDown()
                await("Stopped task keeps queue without auto-start") { !ai.state.value.active && ai.state.value.phase == AiPhase.Cancelled }
                assertEquals(3, fixture.server.requestCount)
                await("Explicit continue action visible") { find(context.getString(R.string.ai_queue_continue)) != null }
                screenshot("$theme-stopped-continue")
                replies.add(text = "验证步骤已列出，未执行修改。")
                click(context.getString(R.string.ai_queue_continue))
                await("Explicit continuation completes") { !ai.state.value.active && ai.state.value.phase == AiPhase.Completed && fixture.server.requestCount == 4 }
                assertEquals(AiQueuedStatus.Applied, ai.state.value.queuedMessages.single { it.text == next }.status)
                assertEquals(1, ai.state.value.timeline.count { it.role == AiRole.User && it.originalInput == next })
                assertTrue(ai.state.value.queuedMessages.any { it.text == "完成后运行单元测试" && it.status == AiQueuedStatus.Cancelled })
                assertEquals("", ai.state.value.error)
                screenshot("$theme-explicitly-continued")
            }
        } finally {
            firstGate.countDown(); stoppedGate.countDown()
            withContext(Dispatchers.Main) { owned?.stopAll() }
            withContext(Dispatchers.IO) { try { fixture.close() } finally { shell("cmd uimode night $previousNight") } }
            automation.serviceInfo = automation.serviceInfo.apply { this.flags = previousFlags }
        }
    }
}
