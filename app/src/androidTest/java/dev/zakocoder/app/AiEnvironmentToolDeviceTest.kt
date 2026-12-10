package dev.zakocoder.app

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** Exercises native approval and continuation against local TLS, with no downloads or user settings. */
class AiEnvironmentToolDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
    private suspend fun await(condition: () -> Boolean) = withTimeout(25000) { while (!condition()) delay(30) }
    private fun install(id: String) = AiCall(id, "install_environment", JSONObject()
        .put("bundle_ids", JSONArray().put("git")).put("reason", "准备 Git 开发环境").toString())
    private fun create(f: AiDeviceTest.Fixture, environment: suspend (String, JSONObject, (String) -> Unit) -> String): AiController {
        val isolated = object : ContextWrapper(context) { override fun getFilesDir(): File = f.root }
        return AiController(isolated, { f.root }, { _, _ -> false }, { _, _ -> error("No shell expected") },
            {}, {}, f.transport, f.config, history = f.history, environmentTool = environment).also { it.select("fixture") }
    }

    @Test(timeout = 120000) fun actualToolResultsContinueAndYoloInstallsWithoutApproval() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            var controller: AiController? = null
            var installations = 0
            var inspections = 0
            try {
                main { controller = create(f) { project, args, output ->
                    assertEquals("fixture", project)
                    assertFalse("Public reason is not an installer argument", args.has("reason"))
                    if (args.getString("action") == "status") {
                        inspections++
                        JSONObject().put("state", "missing").put("checked", true).toString()
                    } else {
                        installations++
                        output("INSTALL_PROGRESS\n")
                        JSONObject().put("state", "ready").put("success", true).toString()
                    }
                } }
                val ai = controller!!
                await { ai.state.value.configured && !ai.state.value.permissionsLoading }
                main { ai.setPolicy(AiPolicy(yolo = true)) }
                await { !ai.state.value.permissionsSaving && ai.state.value.policy.yolo }
                f.enqueue(calls = listOf(AiCall("environment-probe", "environment_status", "{\"reason\":\"检查安装状态\"}")))
                f.enqueue(calls = listOf(install("install-first")))
                f.enqueue(calls = listOf(install("install-second")))
                f.enqueue("环境检测完成。")
                main { assertTrue(ai.send("检测环境，补齐 Git，然后再次确认安装状态")) }
                await { !ai.state.value.active }
                assertEquals(1, inspections)
                assertNull(ai.state.value.approval)
                assertTrue(ai.state.value.events.filter { it.tool == AiTool.InstallEnvironment }.all {
                    it.permission == AiPermission.Allow && it.permissionSource == R.string.ai_permission_yolo_rule
                })
                assertEquals("", ai.state.value.error)
                assertEquals(2, installations)
                assertTrue(ai.state.value.events.filter { it.tool == AiTool.InstallEnvironment }.all {
                    it.status == AiToolStatus.Succeeded && it.exitCode == 0
                })
                assertNull("Shared installations do not create a project-file checkpoint", ai.state.value.checkpointId)
                val requests = (1..4).map { f.server.takeRequest(5, TimeUnit.SECONDS) ?: error("Missing request") }
                val messages = JSONObject(requests.last().body.readUtf8()).getJSONArray("messages")
                assertTrue((0 until messages.length()).any { i ->
                    messages.getJSONObject(i).optString("tool_call_id") == "install-second" &&
                        messages.getJSONObject(i).optString("content").contains("\"success\":true")
                })
            } finally { main { controller?.stop() }; await { controller?.state?.value?.active != true } }
        }
    }

    @Test(timeout = 120000) fun taskInstallationGrantIsReusedButExplicitDenyStillWins() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            var controller: AiController? = null
            var installations = 0
            try {
                main { controller = create(f) { _, _, _ ->
                    installations++
                    JSONObject().put("success", true).toString()
                } }
                val ai = controller!!
                await { ai.state.value.configured && !ai.state.value.permissionsLoading }
                f.enqueue(calls = listOf(install("task-first")))
                f.enqueue(calls = listOf(install("task-second")))
                f.enqueue("已完成本任务安装。")
                main { assertTrue(ai.send("安装本任务需要的工具")) }
                await { ai.state.value.approval != null }
                assertEquals(0, installations)
                main { ai.approve(AiDecision.TaskTool) }
                await { !ai.state.value.active }
                assertEquals(2, installations)
                assertEquals(R.string.ai_permission_task_tool_rule,
                    ai.state.value.events.single { it.callId == "task-second" }.permissionSource)
                main { ai.setPolicy(AiPolicy(overrides = mapOf(AiTool.InstallEnvironment to AiPermission.Deny))) }
                await { !ai.state.value.permissionsSaving && ai.state.value.policy.permission(AiTool.InstallEnvironment) == AiPermission.Deny }
                f.enqueue(calls = listOf(install("denied")))
                f.enqueue("安装已被禁止。")
                main { assertTrue(ai.send("再尝试一次安装")) }
                await { !ai.state.value.active }
                assertEquals(2, installations)
                assertNull(ai.state.value.approval)
                assertEquals(AiToolStatus.Denied, ai.state.value.events.single { it.callId == "denied" }.status)
            } finally { main { controller?.stop() }; await { controller?.state?.value?.active != true } }
        }
    }

    @Test(timeout = 120000) fun rejectedInvalidAndStoppedInstallationsNeverBecomeSuccess() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            var controller: AiController? = null
            var invoked = 0
            var cancelled = false
            try {
                main { controller = create(f) { _, _, output ->
                    invoked++
                    output("INSTALLING\n")
                    try { awaitCancellation() } finally { cancelled = true }
                } }
                val ai = controller!!
                await { ai.state.value.configured && !ai.state.value.permissionsLoading }
                f.enqueue(calls = listOf(install("reject"))); f.enqueue("已取消安装。")
                main { ai.send("安装 Git") }; await { ai.state.value.approval != null }
                main { ai.approve(AiDecision.Reject) }; await { !ai.state.value.active }
                assertEquals(0, invoked)
                assertEquals(AiToolStatus.Denied, ai.state.value.events.last().status)

                f.enqueue(calls = listOf(AiCall("invalid", "install_environment", "{\"bundle_ids\":[\"not-in-catalog\"]}")))
                f.enqueue("请求参数不受支持。")
                main { ai.send("检测无效安装请求") }; await { !ai.state.value.active }
                assertEquals(0, invoked)
                assertNull(ai.state.value.approval)
                assertEquals(AiToolStatus.Failed, ai.state.value.events.last().status)

                f.enqueue(calls = listOf(install("cancel")))
                main { ai.send("安装后停止") }; await { ai.state.value.approval != null }
                main { ai.approve(AiDecision.Once) }; await { invoked == 1 }
                assertTrue(ai.state.value.events.last().output.contains("INSTALLING"))
                main { ai.stop() }; await { !ai.state.value.active && cancelled }
                assertEquals(AiToolStatus.Cancelled, ai.state.value.events.last().status)
                assertNull(ai.state.value.events.last().exitCode)
            } finally { main { controller?.stop() }; await { controller?.state?.value?.active != true } }
        }
    }

    @Test(timeout = 60000) fun incompleteInstallationReturnsFailureToModelAndKeepsDetails() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            var controller: AiController? = null
            try {
                main { controller = create(f) { _, _, _ ->
                    JSONObject().put("state", "incomplete").put("success", false).put("checked", true).toString()
                } }
                val ai = controller!!
                await { ai.state.value.configured && !ai.state.value.permissionsLoading }
                f.enqueue(calls = listOf(install("incomplete"))); f.enqueue("工具包仍缺失，不能宣称安装成功。")
                main { ai.send("安装 Git") }; await { ai.state.value.approval != null }
                main { ai.approve(AiDecision.Once) }; await { !ai.state.value.active }
                val event = ai.state.value.events.single { it.callId == "incomplete" }
                assertEquals(AiToolStatus.Failed, event.status)
                assertEquals(1, event.exitCode)
                assertTrue(event.output.contains("incomplete"))
                assertEquals("", ai.state.value.error)
            } finally { main { controller?.stop() }; await { controller?.state?.value?.active != true } }
        }
    }

    @Test fun installationContractRejectsArbitraryCommandsAndMalformedRequests() {
        val invalid = listOf(
            "{}", "{\"install_ubuntu\":\"true\"}", "{\"bundle_ids\":[\"git\",\"git\"]}",
            "{\"bundle_ids\":\"git\"}", "{\"bundle_ids\":[\"git\"],\"command\":\"anything\"}",
            "{\"install_ubuntu\":true,\"url\":\"https://example.invalid/image\"}",
            "{\"bundle_ids\":[\"git\"],\"accept_android_license\":true}")
        invalid.forEach { json ->
            try { AiToolRegistry.validateArguments(AiTool.InstallEnvironment, JSONObject(json), "Ubuntu"); fail(json) }
            catch (_: IllegalArgumentException) { }
        }
        AiToolRegistry.validateArguments(AiTool.InstallEnvironment, JSONObject().put("install_ubuntu", true), "Ubuntu")
        AiToolRegistry.validateArguments(AiTool.EnvironmentStatus, JSONObject().put("reason", "检测"), "Ubuntu")
    }
}
