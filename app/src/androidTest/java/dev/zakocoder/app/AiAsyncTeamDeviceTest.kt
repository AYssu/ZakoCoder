package dev.zakocoder.app

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiAsyncTeamDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun response(text: String = "", call: AiCall? = null): MockResponse {
        val delta = if (call == null) JSONObject().put("content", text) else JSONObject().put("tool_calls", JSONArray().put(
            JSONObject().put("index", 0).put("id", call.id).put("function", JSONObject().put("name", call.name).put("arguments", call.arguments))))
        val choice = JSONObject().put("delta", delta).put("finish_reason", if (call == null) "stop" else "tool_calls")
        return MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: ${JSONObject().put("choices", JSONArray().put(choice))}\n\ndata: [DONE]\n\n")
    }
    @Test(timeout = 60000) fun workerStagesDuringParentWorkAndAppliesOnlyAfterReview() = worker(false)
    @Test(timeout = 60000) fun changedTargetConflictsRatherThanSilentlyRebasing() = worker(true)
    private fun worker(conflict: Boolean) = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            val root = File(f.root, "project").apply { mkdirs() }
            val file = File(root, "page.txt").apply { writeText("original") }
            val isolated = object : ContextWrapper(context) {
                override fun getFilesDir() = File(f.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(f.root, "private").apply { mkdirs() }
            }
            val permissions = AiPermissionStore(isolated)
            permissions.save("team", AiPermissionPresets.apply(AiPolicy(), AiPermissionPreset.Normal))
            val parent = AtomicInteger(); val child = AtomicInteger(); val overlapping = CountDownLatch(1)
            lateinit var ai: AiController
            val workerId = java.util.concurrent.atomic.AtomicReference<String>()
            f.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val messages = JSONObject(request.body.clone().readUtf8()).getJSONArray("messages")
                    if (messages.getJSONObject(0).getString("content").contains("You are an implementation worker")) {
                        if (!overlapping.await(5, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                        return when (child.incrementAndGet()) {
                            1 -> response(call = AiCall("child-read", "read_file", """{"path":"page.txt"}"""))
                            2 -> response(call = AiCall("child-edit", "edit_file", """{"path":"page.txt","edits":[{"old_text":"original","new_text":"draft"}]}"""))
                            else -> response("Draft ready")
                        }
                    }
                    return when (parent.incrementAndGet()) {
                        1 -> response(call = AiCall("start", "delegate_worker", """{"task":"Update the page","paths":["page.txt"]}"""))
                        2 -> {
                            val result = (0 until messages.length()).map(messages::getJSONObject).last { it.optString("tool_call_id") == "start" }
                            workerId.set(JSONArray(result.getString("content")).getJSONObject(0).getString("id"))
                            overlapping.countDown()
                            response(call = AiCall("parent-read", "read_file", """{"path":"page.txt"}"""))
                        }
                        3 -> response(call = AiCall("wait", "agent_control", """{"action":"wait","id":"${workerId.get()}"}"""))
                        4 -> {
                            if (file.readText() != "original" || !messages.toString().contains("Draft ready")) return MockResponse().setResponseCode(400)
                            if (conflict) file.writeText("user edit")
                            response(call = AiCall("publish", "write_file", """{"path":"page.txt","draft_id":"${workerId.get()}","content":""}"""))
                        }
                        else -> response("Finished")
                    }
                }
            }
            withContext(Dispatchers.Main) {
                ai = AiController(isolated, { root }, { _, _ -> false }, { _, _ -> error("no command") }, {}, {}, f.transport, f.config, permissions, history = f.history)
                ai.select("team")
            }
            withTimeout(15000) { while (ai.state.value.let { !it.configured || it.restoring || it.permissionsLoading || it.skillsLoading || ai.models.state.value.loading }) delay(25) }
            withContext(Dispatchers.Main) { assertTrue(ai.send("Update page.txt in a worker")) }
            withTimeout(30000) { while (ai.state.value.active) delay(25) }
            val state = ai.state.value
            assertEquals(state.error, AiPhase.Completed, state.phase)
            assertEquals(3, child.get()); assertEquals(5, parent.get())
            assertEquals(if (conflict) "user edit" else "draft", file.readText())
            assertEquals(if (conflict) AiToolStatus.Failed else AiToolStatus.Succeeded, state.events.single { it.callId == "publish" }.status)
            val stored = f.history.load("team").state!!.agentRecords.single()
            assertEquals("completed", stored.status); assertEquals(2, stored.tools)
            assertEquals(workerId.get(), stored.id)
            assertEquals(conflict, stored.conflicted)
            assertEquals(if (conflict) emptyList() else listOf("page.txt"), stored.applied)
            assertEquals(if (conflict) listOf("page.txt") else emptyList(), stored.drafts)
        }
    }

    @Test fun lateChildResultBetweenFinalRepliesRoundTripsOnlyAsEvidence() {
        AiDeviceTest.Fixture(context).use { f ->
            fun message(role: String, content: String) = JSONObject().put("role", role).put("content", content)
            val turn = JSONArray(listOf(message("user", "Review"), message("assistant", "Preliminary findings"),
                message("user", AGENT_EVIDENCE_PREFIX + "[]"), message("assistant", "Synthesis")))
            val state = AiState(projectId = "late", turn = 1, contextTurns = listOf(turn.toString()))
            f.history.save("late", state)
            assertEquals(state.contextTurns, f.history.load("late").state!!.contextTurns)
        }
    }

    @Test fun stopOneChildAndSteerSiblingWithoutRestartingParent() = runBlocking {
        val first = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val latest = mutableMapOf<String, AiAgentRecord>()
        val team = AiAgentTeam(this, 2, AgentDraftWorkspace("fixture") { null }, { true }, { latest[it.id] = it }) { member ->
            if (member.role == "scout") { first.complete(Unit); awaitCancellation() }
            release.await()
            JSONObject().put("status", "completed").put("result", member.steer())
        }
        val tasks = JSONObject("""{"tasks":[{"role":"scout","task":"locate"},{"role":"planner","task":"plan"}],"background":true}""")
        val ids = JSONArray(team.dispatch("p", tasks, false, ""))
        first.await()
        team.cancel(ids.getJSONObject(0).getString("id"))
        assertTrue(team.follow(ids.getJSONObject(1).getString("id"), "check tests"))
        release.complete(Unit)
        val receipts = team.collect(true)
        assertEquals(listOf("cancelled", "completed"), receipts.map { it.getString("status") })
        assertEquals("check tests", receipts.last().getString("result"))
        assertTrue(team.collect(false).isEmpty())
        assertTrue(team.follow(ids.getJSONObject(0).getString("id"), "retry"))
        assertEquals(3, latest.size)
        team.close()
        assertFalse(latest.values.any { it.status == "running" })
    }
}
