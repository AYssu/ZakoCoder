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
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.memory.MemoryActivity
import dev.zakocoder.app.memory.MemoryActivityPhase
import dev.zakocoder.app.memory.MemoryCategory
import dev.zakocoder.app.memory.MemoryController
import dev.zakocoder.app.warmDeviceActivity
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Real page, isolated persistent store. Shared-device execution is owned by the release verifier. */
@SdkSuppress(minSdkVersion = 30)
class MemoryUpgradeUiDeviceTest {
    private val ui = UpgradeUiHarness()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    @Before fun foreground() = warmDeviceActivity()
    @Test(timeout = 180000) fun dayScopedReviewAndAutomation() = review(false)
    @Test(timeout = 180000) fun nightScopedReviewAndAutomation() = review(true)

    private fun review(dark: Boolean) {
        val root = File(context.cacheDir, "memory-upgrade-${UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = File(root, "private").apply { mkdirs() }
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = MemoryController(isolated, scope)
        val organized = AtomicInteger()
        val theme = if (dark) "night" else "day"
        try {
            runBlocking {
                controller.load().join()
                controller.add("回答与代码习惯", "中文说明，代码保持现有命名。", core = true).join()
                controller.add("项目使用 pnpm", "安装和运行前端依赖统一使用 pnpm。", category = MemoryCategory.Project,
                    workspaceId = "workspace-mobile", aliases = listOf("前端依赖", "包管理器")).join()
                controller.add("构建前检查 Java", "构建失败时先确认 Java 版本与项目要求一致。", category = MemoryCategory.Experience).join()
                controller.add("其他项目约定", "使用独立构建目录。", category = MemoryCategory.Project, workspaceId = "workspace-other").join()
            }
            val target = controller.state.value.entries.first { it.title == "项目使用 pnpm" }
            runBlocking {
                controller.proposeChange("update", "项目使用 pnpm", "安装依赖使用 pnpm；启动前先查看 package.json 的脚本。",
                    "conversation:synthetic-session", targetId = target.id, workspaceId = "workspace-mobile", category = MemoryCategory.Project,
                    expectedVersion = target.version, evidence = "前端依赖统一使用 pnpm", rationale = "保留已确认的项目约定并补充启动步骤").join()
                controller.recordUse(listOf(target.id), "synthetic-session", "synthetic-task", "workspace-mobile").join()
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    ui.configureSystemBars(activity, dark)
                    activity.setContent {
                        WorkbenchMiuixTheme(dark) {
                            Surface(Modifier.fillMaxSize().systemBarsPadding()) {
                                AgentMemoryPage(controller, workspaceId = "workspace-mobile", workspaceName = "移动工作区",
                                    onOrganize = { organized.incrementAndGet() }) {}
                            }
                        }
                    }
                }
                ui.await("Memory upgrade overview loaded") { ui.has("回答与代码习惯") && controller.state.value.loaded }
                ui.capture("memory-upgrade/$theme-overview")
                ui.click(R.string.agent_memory_category)
                ui.click(R.string.agent_memory_category_project)
                ui.await("Project category filters preferences") { ui.has("项目使用 pnpm") && !ui.has("回答与代码习惯") }
                ui.click(R.string.agent_memory_scope)
                ui.click(R.string.agent_memory_scope_current)
                ui.await("Scope excludes other project") { ui.has("项目使用 pnpm") && !ui.has("其他项目约定") }
                ui.capture("memory-upgrade/$theme-project-scope")
                ui.click("项目使用 pnpm")
                ui.await("Scoped detail includes aliases") { ui.has(R.string.agent_memory_details) && ui.has("前端依赖 · 包管理器") && ui.has(R.string.agent_memory_use_count) }
                controller.beginTask("test-active", "workspace-mobile")
                ui.click(R.string.memory_ignore_once)
                ui.await("Ignored for this task only") { ui.has(R.string.memory_ignore_hint) && target.id in controller.state.value.ignored }
                ui.capture("memory-upgrade/$theme-scoped-detail")
                ui.click(R.string.memory_undo_ignore)
                ui.await("Restored in this run") { target.id !in controller.state.value.ignored }
                controller.finishTask("test-active")
                ui.click(R.string.close)
                ui.click(context.getString(R.string.agent_memory_filter_pending, 1))
                ui.click("项目使用 pnpm")
                ui.await("Update proposal shows original and suggested contents") {
                    ui.has(context.getString(R.string.agent_memory_before, "项目使用 pnpm")) && ui.has(R.string.agent_memory_after) && ui.has(R.string.agent_memory_evidence)
                }
                ui.capture("memory-upgrade/$theme-update-review")
                ui.click(R.string.agent_memory_confirm_save)
                ui.await("Accepted update preserves identity") {
                    controller.state.value.proposals.isEmpty() && controller.state.value.entries.any {
                        it.id == target.id && "package.json" in it.content
                    }
                }
                // A proposal cannot overwrite a later user edit; the review keeps the original visible.
                val latest = controller.state.value.entries.first { it.id == target.id }
                runBlocking {
                    controller.proposeChange("update", latest.title, "使用旧建议覆盖的内容。", "conversation:stale-review",
                        targetId = latest.id, workspaceId = latest.workspaceId, category = latest.category,
                        expectedVersion = latest.version).join()
                    controller.update(latest.id, latest.title, "用户刚刚确认的新约定。", latest.core,
                        category = latest.category, workspaceId = latest.workspaceId, aliases = latest.aliases).join()
                }
                ui.await("Stale proposal remains listed for review") { ui.has("项目使用 pnpm") }
                ui.click("项目使用 pnpm")
                ui.await("Conflict is explicit and original user edit is shown") {
                    ui.has(R.string.agent_memory_conflict) && ui.has("用户刚刚确认的新约定。")
                }
                ui.capture("memory-upgrade/$theme-conflict-review")
                assertEquals("用户刚刚确认的新约定。", controller.state.value.entries.first { it.id == target.id }.content)
                ui.click(R.string.agent_memory_dismiss)
                ui.await("Dismiss proposal confirmation is presented") { ui.has(R.string.agent_memory_dismiss_title) }
                ui.click(R.string.agent_memory_confirm_dismiss)
                ui.await("Dismissing a stale suggestion preserves the target") { controller.state.value.proposals.isEmpty() }
                assertTrue(controller.state.value.entries.any { it.id == target.id })
                runBlocking {
                    controller.proposeChange("create", "测试执行约定", "修改后运行受影响的测试。", "conversation:batch-review",
                        workspaceId = "workspace-mobile", category = MemoryCategory.Project).join()
                    controller.proposeChange("create", "构建日志约定", "构建失败保留错误摘要与完整日志。", "conversation:batch-review",
                        workspaceId = "workspace-mobile", category = MemoryCategory.Project).join()
                }
                ui.await("Batch suggestions are visible") { controller.state.value.proposals.size == 2 }
                ui.click(R.string.agent_memory_batch_review)
                ui.await("Batch review explains full preflight") { ui.has(R.string.agent_memory_batch_description) }
                ui.capture("memory-upgrade/$theme-batch-review")
                ui.click(context.getString(R.string.agent_memory_batch_select, "构建日志约定"))
                ui.click(context.getString(R.string.agent_memory_batch_confirm, 1))
                ui.await("Only explicitly selected proposal is applied") {
                    controller.state.value.proposals.singleOrNull()?.title == "构建日志约定" &&
                        controller.state.value.entries.any { !it.pending && it.title == "测试执行约定" }
                }
                ui.click(R.string.agent_memory_settings)
                ui.await("Automatic memory defaults off") { ui.has(R.string.agent_memory_automatic) && !controller.state.value.settings.automaticEnabled }
                ui.capture("memory-upgrade/$theme-automation-default")
                ui.click(R.string.agent_memory_auto_apply)
                ui.await("Auto apply requires independent confirmation") { ui.has(R.string.agent_memory_auto_apply_confirm) }
                ui.capture("memory-upgrade/$theme-auto-apply-confirmation")
                ui.clickAndAwaitWindowDismissal(R.string.cancel)
                assertFalse(controller.state.value.settings.autoApply)
                ui.capture("memory-upgrade/$theme-auto-apply-canceled")
                ui.click(R.string.agent_memory_auto_apply)
                ui.await("Auto apply confirmation reopens after its previous window detached") { ui.has(R.string.agent_memory_auto_apply_confirm) }
                ui.clickAndAwaitWindowDismissal(R.string.agent_memory_auto_apply_enable)
                ui.await("Confirmed auto apply setting persisted") { controller.state.value.settings.autoApply }
                runBlocking { controller.setActivity(MemoryActivity(phase = MemoryActivityPhase.Queued, queued = 1)).join() }
                ui.await("Queued organization is visible") { ui.has(R.string.agent_memory_activity_queued) }
                ui.capture("memory-upgrade/$theme-queued-retry")
                ui.click(R.string.agent_memory_organize_now)
                ui.await("Queued task does not block explicit manual retry") { organized.get() == 1 }
                val reloaded = MemoryController(isolated, scope)
                runBlocking { reloaded.load().join() }
                assertEquals(controller.state.value.settings, reloaded.state.value.settings)
                assertEquals(controller.state.value.entries, reloaded.state.value.entries)
            }
        } finally {
            runBlocking { scope.coroutineContext[Job]?.cancelAndJoin() }
            root.deleteRecursively()
        }
    }
}
