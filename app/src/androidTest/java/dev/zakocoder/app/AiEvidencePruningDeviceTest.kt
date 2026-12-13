package dev.zakocoder.app

import dev.zakocoder.app.ai.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Runs with Android's JSON implementation: quoting and replay envelopes must round-trip intact. */
class AiEvidencePruningDeviceTest {
    private val content = "fun example() = \"alpha/beta\"\n".repeat(100)
    private fun call(id: String, name: String = "read_file", args: String = """{"path":"Demo.kt"}""") = AiCall(id, name, args)
    private fun assistant(vararg calls: AiCall) = AiReply("", calls.toList()).asAssistantMessage()
    private fun result(id: String, value: String = content) = JSONObject().put("role", "tool").put("tool_call_id", id).put("content", value)
    private fun user(text: String) = JSONObject().put("role", "user").put("content", text)
    private fun repeated(a: String = content, b: String = a) = JSONArray().put(assistant(call("a"))).put(result("a", a))
        .put(assistant(call("b"))).put(result("b", b))

    private fun preserved(messages: JSONArray, boundary: Int = messages.length()) {
        val before = messages.toString()
        assertEquals(0, pruneSupersededEvidence(messages, boundary))
        assertEquals(before, messages.toString())
    }

    @Test fun savesActualEncodedCharactersWithoutMutatingSharedHistoryOrOpaqueProtocolFields() {
        val first = assistant(call("a", args = """{"reason":"了解结构","path":"Demo.kt"}"""))
            .put("reasoning_content", "retained").put(AiProtocolHistory.OWNER_KEY, "0".repeat(64))
            .put(CHAT_REASONING_DETAILS_KEY, JSONArray().put(JSONObject().put("signature", "unchanged")))
            .put(RESPONSES_OUTPUT_KEY, JSONArray().put(JSONObject().put("id", "opaque")))
            .put(PROVIDER_OUTPUT_KEY, JSONObject().put("protocol", "opaque").put("output", JSONArray()))
        val old = result("a")
        val history = JSONArray().put(contextMemory("keep summary")).put(user("inspect source")).put(first).put(old)
            .put(assistant(call("b", args = """{"path":"Demo.kt","reason":"复核"}"""))).put(result("b"))
            .put(assistant(call("c"))).put(result("c")).put(user("current"))
        val original = history.toString()
        val request = JSONArray((0 until history.length()).map(history::getJSONObject))
        val saved = pruneSupersededEvidence(request, 8)
        assertEquals(original.length - request.toString().length, saved)
        assertTrue(saved > content.length)
        assertEquals(original, history.toString())
        assertEquals(history.length(), request.length())
        for (i in 0 until request.length()) {
            if (i in listOf(3, 5)) {
                assertTrue(request.getJSONObject(i).getString("content").length < 200)
                assertEquals(history.getJSONObject(i).getString("tool_call_id"), request.getJSONObject(i).getString("tool_call_id"))
            } else assertEquals(history.getJSONObject(i).toString(), request.getJSONObject(i).toString())
        }
        preserved(request, 8)
    }

    @Test fun liveTaskAndPartiallyOwnedBatchesAreNeverUsedAsReplacementEvidence() {
        for (boundary in listOf(-1, 0, 1, 2, 3, 5)) preserved(repeated(), boundary)
        val mixed = JSONArray().put(assistant(call("a"))).put(result("a")).put(assistant(call("b"), call("c")))
            .put(result("b")).put(result("c"))
        preserved(mixed, 4)
        preserved(repeated().put(3, result("unknown")))
        preserved(repeated().put(3, result("b").put("is_error", true)))
        preserved(repeated().put(1, result("a").put("opaque", "unknown")))
        preserved(repeated().put(2, assistant(call("b", args = "malformed"))))
    }

    @Test fun laterIdenticalResultsNeedSamePathAndArgumentsAndNoInterveningVersion() {
        preserved(repeated(content, content + "changed"))
        preserved(repeated().put(2, assistant(call("b", args = """{"path":"Other.kt"}"""))))
        preserved(repeated().put(2, assistant(call("b", args = """{"path":"Demo.kt","limit":32000}"""))))
        preserved(repeated(content, content + "changed").put(assistant(call("c"))).put(result("c")))
        preserved(repeated("short answer"))
        preserved(repeated("[FILE_LIMIT] " + content))
        preserved(repeated("Permission denied: " + content))
        preserved(repeated(content + "\n[读取范围 0–3000 / 共 10000 字符；继续读取请设置 offset=3000]"))
        preserved(repeated("[lines 1..2 of 300; truncated=true; line numbers are display-only]\n" + content))
    }

    @Test fun userBoundariesSkillLoadsPermissionsAndMixedWritesAreBarriers() {
        for (barrier in listOf(user("new turn"), user("additional instructions").put("zako_steering", true),
            user("skills").put(AI_SKILL_SNAPSHOT, true), contextMemory("summary"))) {
            preserved(JSONArray().put(assistant(call("a"))).put(result("a")).put(barrier)
                .put(assistant(call("b"))).put(result("b")))
        }
        for (name in listOf("write_file", "edit_file", "run_command", "load_skill", "use_mcp", "ask_user", "read_terminal", "unknown")) {
            val group = assistant(call("same"), call("extra", name))
            preserved(JSONArray().put(assistant(call("a"))).put(result("a")).put(group)
                .put(result("same")).put(result("extra")).put(assistant(call("b"))).put(result("b")))
        }
        preserved(JSONArray().put(assistant(call("a"))).put(result("a")).put(assistant(call("denied")))
            .put(result("denied", "用户已拒绝。不得重复尝试此操作。")).put(assistant(call("b"))).put(result("b")))
    }

    @Test fun completeListingAndSearchCanDeduplicateByIdEvenWhenResultsArriveOutOfOrder() {
        fun list(id: String) = call(id, "list_files", """{"path":"src"}""")
        fun search(id: String) = call(id, "search_files", """{"query":"example","case_sensitive":true}""")
        val paths = JSONObject().put("paths", JSONArray((1..100).map { "src/Example$it.kt" })).put("visited", 100).put("truncated", false)
        val matches = JSONObject().put("matches", JSONArray((1..40).map {
            JSONObject().put("line", it).put("path", "src/Example.kt").put("text", "example(\"{{{{\")")
        })).put("visited", 1).put("skipped", 0).put("truncated", false)
        fun request() = JSONArray().put(assistant(list("l1"), search("s1"))).put(result("s1", matches.toString()))
            .put(result("l1", paths.toString())).put(assistant(list("l2"), search("s2")))
            .put(result("l2", paths.toString())).put(result("s2", matches.toString()))
        val messages = request()
        assertTrue(pruneSupersededEvidence(messages, messages.length()) > 0)
        assertEquals("s1", messages.getJSONObject(1).getString("tool_call_id"))
        assertEquals("l1", messages.getJSONObject(2).getString("tool_call_id"))
        assertEquals(paths.toString(), messages.getJSONObject(4).getString("content"))
        assertEquals(matches.toString(), messages.getJSONObject(5).getString("content"))
        paths.put("truncated", true)
        preserved(request())
        paths.put("truncated", false)
        matches.put("skipped", 1)
        preserved(request())
    }

    @Test fun cancelledScanDoesNotPublishChanges() {
        val request = repeated()
        val before = request.toString()
        val job = Job().also { it.cancel() }
        try {
            pruneSupersededEvidence(request, request.length(), job)
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(before, request.toString())
        }
    }
}
