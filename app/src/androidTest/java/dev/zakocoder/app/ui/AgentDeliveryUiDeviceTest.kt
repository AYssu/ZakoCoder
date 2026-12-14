package dev.zakocoder.app.ui

import android.content.ContextWrapper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.AiDeviceTest
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.editor.EditorLanguages
import dev.zakocoder.app.warmDeviceActivity
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Product components with fixture command receipts and real, isolated history and checkpoint files.
 * No project commands, remote service requests or user-owned files are involved. */
@SdkSuppress(minSdkVersion = 30)
class AgentDeliveryUiDeviceTest {
    private val ui = UpgradeUiHarness()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val project = "agent-delivery-fixture"
    private val command = "npm test"
    private val result = "fixture · Button.test.ts: expected enabled, received disabled"
    private val workerTask = "调整按钮的禁用状态"
    private val workerResult = "已提交按钮状态变更草稿，等待主助手核对。"
    private val back = "返回测试会话"

    @Before fun isolatedOnly() {
        assumeTrue("Isolated runtimecheck package only", context.packageName.endsWith(".runtimecheck"))
        warmDeviceActivity()
    }

    @Test(timeout = 150000) fun dayDeliveryFixture() = review(false)
    @Test(timeout = 150000) fun nightDeliveryFixture() = review(true)

    @Test fun interruptedProgressLinksToReceiptsWithoutRestartingTask() {
        val event = AiToolEvent("event", "call", AiTool.RunCommand, AiTool.RunCommand.wire, "{}", "", "PRIVATE_COMMAND",
            status = AiToolStatus.Incomplete, turn = 1)
        val write = event.copy(id = "write", tool = AiTool.WriteFile, name = AiTool.WriteFile.wire,
            status = AiToolStatus.Succeeded, target = "src/main.kt")
        val snapshot = AiState(projectId = project, turn = 1, events = listOf(write, event), phase = AiPhase.Failed,
            timeline = listOf(AiEntry(write.id, toolId = write.id, turn = 1), AiEntry(event.id, toolId = event.id, turn = 1)),
            agentRecords = listOf(AiAgentRecord("worker", "parent", 1, "worker", workerTask, drafts = listOf("src/draft.kt"))))
        for (dark in listOf(false, true)) ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val selected = java.util.concurrent.atomic.AtomicReference<String>()
            scenario.onActivity { activity ->
                ui.configureSystemBars(activity, dark)
                activity.setContent { WorkbenchMiuixTheme(dark) {
                    Surface(Modifier.fillMaxSize().systemBarsPadding()) {
                        Column(Modifier.padding(16.dp)) { ResumeProgressBar(snapshot, { error("unexpected change request") },
                            selected::set, { error("unexpected agent request") }, { error("must not resume") }) }
                    }
                } }
            }
            val label = listOf(R.string.resume_writes, R.string.resume_checks, R.string.resume_drafts)
                .joinToString(" · ") { context.getString(it, 1) }
            ui.await("summary") { ui.has(label) }
            ui.click(label)
            val receipt = context.getString(R.string.resume_operation, 1, context.getString(AiTool.RunCommand.label), context.getString(event.status.label))
            ui.await("interrupted receipt") { ui.has(receipt) && ui.has(context.getString(R.string.resume_expired, 1)) }
            assertFalse(ui.has(event.target))
            ui.capture("agent-delivery/" + (if (dark) "night" else "day") + "-resume-progress")
            ui.click(receipt)
            ui.await("opens only selected receipt") { selected.get() == event.id }
        }
    }

    private fun seed(f: AiDeviceTest.Fixture, directory: File): AiToolEvent = runBlocking(Dispatchers.IO) {
        val conversation = UUID.randomUUID().toString()
        val snapshots = AiCheckpoints(f.history.checkpointDirectory) { directory }
        val source = File(directory, "Button.ts").apply { writeText("export const disabled = false\n") }
        val checkpoint = snapshots.begin(project, conversation, 1)
        source.writeText("export const disabled = true\n")
        snapshots.update(project, checkpoint, sealed = true)
        fun entry(tool: AiTool, target: String, reason: String, output: String, exit: Int? = null): AiToolEvent {
            val id = UUID.randomUUID().toString()
            val arguments = JSONObject().put(if (tool == AiTool.RunCommand) "command" else "path", target).put("reason", reason)
            return AiToolEvent(id, "fixture-$id", tool, tool.wire, arguments.toString(), reason, target,
                status = if (exit == null || exit == 0) AiToolStatus.Succeeded else AiToolStatus.Failed,
                permission = AiPermission.Allow, output = output, exitCode = exit, started = 100, finished = 1300, turn = 1)
        }
        val test = entry(AiTool.RunCommand, command, "检查按钮是否符合预期", result, 1)
        val events = listOf(entry(AiTool.EditFile, source.name, workerTask, "fixture · 已保存"),
            entry(AiTool.RunCommand, "npm run build", "确认组件可构建", "fixture · build complete", 0), test)
        val parent = UUID.randomUUID().toString()
        val agents = listOf(
            AiAgentRecord(UUID.randomUUID().toString(), parent, 1, "worker", workerTask, "fixture-model", "completed",
                rounds = 2, tools = 2, actions = listOf("read_file · Button.ts", "write_file · Button.ts"),
                drafts = listOf("Button.ts"), result = workerResult, started = 300, finished = 1700),
            AiAgentRecord(UUID.randomUUID().toString(), parent, 1, "verifier", "定位相关测试", "fixture-model", "completed",
                rounds = 1, tools = 1, result = "测试位于 Button.test.ts", started = 100, finished = 1500))
        val timeline = listOf(AiEntry("prompt", "更新按钮状态，并检查构建和测试。", role = AiRole.User, turn = 1)) +
            events.map { AiEntry(it.id, toolId = it.id, turn = 1) } +
            AiEntry("answer", "构建通过，按钮状态测试失败。", role = AiRole.Assistant, turn = 1)
        f.history.save(project, AiState(projectId = project, conversationId = conversation, turn = 1,
            phase = AiPhase.Completed, agentRecords = agents, events = events, timeline = timeline, checkpointId = checkpoint,
            turnTimings = listOf(AiTurnTiming(1, 100, 35400)), skillsInitialized = true))
        test
    }

    private fun review(dark: Boolean) {
        val theme = if (dark) "night" else "day"
        fun capture(name: String) = ui.capture("agent-delivery/$theme-fixture-$name")
        AiDeviceTest.Fixture(context).use { f ->
            val directory = File(f.root, "project").apply { mkdirs() }
            val isolated = object : ContextWrapper(context) {
                override fun getFilesDir() = File(f.root, "control").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(f.root, "private").apply { mkdirs() }
                override fun getCacheDir() = File(f.root, "cache").apply { mkdirs() }
            }
            val test = seed(f, directory)
            lateinit var ai: AiController
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    ui.configureSystemBars(activity, dark)
                    ai = AiController(isolated, { directory }, { _, _ -> false }, { _, _ -> error("No command expected") },
                        {}, {}, f.transport, f.config, history = f.history)
                    ai.select(project)
                    val languages = EditorLanguages(isolated)
                    activity.setContent {
                        WorkbenchMiuixTheme(dark) {
                            val state by ai.state.collectAsState()
                            val focus by ai.conversationFocus.collectAsState()
                            var changes by remember { mutableStateOf(false) }
                            var agents by remember { mutableStateOf(false) }
                            val selected = state.events.firstOrNull { it.id == focus?.entryId }
                            Surface(Modifier.fillMaxSize().systemBarsPadding()) {
                                Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text("界面验收 · fixture", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                                        if (changes || agents || selected != null) WorkbenchTextButton({
                                            changes = false; agents = false
                                            focus?.let { ai.consumeConversationFocus(it.requestId) }
                                        }) { Text(back) }
                                    }
                                    when {
                                        changes -> AiChangesPanel(state, languages, {}, {}, ai::checkpointList,
                                            ai::checkpointChanges, Modifier.fillMaxWidth().weight(1f))
                                        selected != null -> AiToolCard(selected, revealRequest = focus?.requestId, highlighted = true)
                                        agents -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            AiAgentTeamPanel(state, ai)
                                            AutoVerificationSwitch(state, ai)
                                        }
                                        else -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                                            Text(state.timeline.lastOrNull()?.text.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                                            AgentTurnSummary(state, state.turn) { agents = true }
                                            AiVerificationPanel(state, state.turn, onLogs = { event ->
                                                ai.focusConversationEntry(project, state.conversationId, event)
                                            }, onChanges = { changes = true }, onRestore = { error("No restore expected") })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                ui.await("Isolated fixture history and model loaded") {
                    val state = ai.state.value
                    !state.permissionsLoading && !state.skillsLoading && !state.historyError && state.configured &&
                        ai.models.state.value.catalog.profiles.size == 1 && ui.has(R.string.verification_issues)
                }
                assertFalse(ui.has(command))
                capture("summary")
                ui.tap(context.getString(R.string.verification_title))
                ui.await("Build success, test failure and unrun device verification are distinct") {
                    ui.has(R.string.verification_passed) && ui.has(R.string.ai_status_failed) && ui.has(R.string.verification_not_run)
                }
                ui.reveal(context.getString(R.string.verification_checkpoint))
                assertTrue(ui.has(context.getString(R.string.verification_exit, 1)))
                capture("verification")
                ui.click(command)
                ui.await("The precise failed event receives focus and its output opens") {
                    ai.conversationFocus.value?.entryId == test.id && ui.has(R.string.ai_tool_output) && ui.has(result)
                }
                capture("command-log")
                ui.click(back)
                ui.await("Summary is visible again") { ui.has(R.string.verification_title) }
                ui.click(R.string.verification_title)
                ui.click(R.string.verification_changes)
                ui.await("Sealed checkpoint shows the edited source") { ui.has("Button.ts") }
                ui.click("Button.ts")
                ui.await("Inline file review is open") { ui.has(R.string.ai_changes_full_review) }
                capture("changes")
                ui.click(back)
                ui.click(context.getString(R.string.team_summary, 2, 0, 2))
                ui.await("Agent activities loaded") { ui.has(workerTask) && ui.has(R.string.team_routes) }
                assertTrue(ui.has(R.string.agent_apply_expired))
                assertFalse(ai.state.value.autoVerify)
                ui.tap(context.getString(R.string.verification_auto_title))
                ui.await("Auto verification switch updates both controller and history") {
                    ai.state.value.autoVerify && f.history.load(project).state?.autoVerify == true
                }
                capture("auto-verification")
                ui.click(workerTask)
                ui.await("Worker actions, drafts and result expanded") { ui.has(R.string.team_drafts) && ui.has(workerResult) }
                capture("worker-details")
                ui.click(context.getString(R.string.team_turn, 1, context.getString(R.string.team_worker)))
                ui.await("Worker details collapse") { !ui.has(workerResult) }
                ui.click(R.string.team_routes)
                ui.await("Role configuration expanded") { ui.has(R.string.team_role) && ui.has(R.string.team_profile) }
                ui.click(R.string.team_role)
                ui.click(R.string.team_planner)
                ui.await("Selected role shown") { ui.has(R.string.team_planner) && ui.has(R.string.team_profile) }
                val profile = ai.models.state.value.catalog.profiles.single()
                ui.click(R.string.team_profile)
                ui.click(context.getString(R.string.team_profile_label, 1, profile.name))
                ui.await("Scoped model selection shown") { ui.has(R.string.ai_models_picker) && ui.has(profile.model) }
                capture("role-model")
                ui.click(R.string.editor_save)
                ui.await("Only the selected role has a saved route") {
                    val routes = f.history.load(project).state?.agentRoutes.orEmpty()
                    routes.keys == setOf("planner") && routes.getValue("planner").profileId == profile.id
                }
                assertTrue(ai.state.value.autoVerify)
                assertEquals(0, f.server.requestCount)
            }
        }
    }
}
