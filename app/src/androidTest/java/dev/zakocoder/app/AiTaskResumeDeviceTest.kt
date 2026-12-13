package dev.zakocoder.app

import dev.zakocoder.app.ai.*
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiTaskResumeDeviceTest {
    private val project = "fixture"
    private val conversation = UUID.randomUUID().toString()
    private val config = AiConfig("https://example.invalid/v1", "model", UUID.randomUUID().toString(),
        requestHeaders = mapOf("X-Test" to UUID.randomUUID().toString()))
    private val owner = memoryProviderOwner(config)
    private fun user(text: String) = JSONObject().put("role", "user").put("content", text)
    private fun system() = JSONObject().put("role", "system").put("content", "system-only metadata")
    private fun batch(vararg ids: String) = AiReply("", ids.map { AiCall(it, "write_file", "{}") },
        replayOwner = AiProtocolHistory.owner(config)).asAssistantMessage()
    private fun result(id: String, text: String = "ok") = JSONObject().put("role", "tool")
        .put("tool_call_id", id).put("content", text)
    private fun start() = JSONArray().put(system()).put(user("first"))
    private fun capture(messages: JSONArray, turnStart: Int = 1) =
        AiTaskResume.capture(messages, turnStart, 3, project, conversation, owner, "只读审查", true)
    private fun restore(saved: AiTaskResume) = requireNotNull(AiTaskResume.decode(JSONObject(saved.encode().toString())))

    @Test fun completeBatchesSurviveRestartAsImmutableContextAndNotExecutableCalls() {
        val transcript = start().put(batch("old")).put(result("old")).put(AiReply("prior", emptyList()).asAssistantMessage())
            .put(user("project context")).put(user("implement"))
            .put(batch("a", "b")).put(result("a", "created file")).put(result("b", "denied"))
            .put(user("只读审查").put("zako_steering", true))
            .put(batch("a")).put(result("a", "rechecked"))
        val saved = requireNotNull(capture(transcript, 5))
        transcript.getJSONObject(5).put("content", "mutated later")
        val restored = restore(saved)
        assertEquals(4, restored.turnStart)
        assertTrue(restored.matches(project, conversation, 3, owner))
        assertEquals("只读审查", restored.userRequest)
        assertTrue(restored.readOnly)
        assertFalse(restored.uncertain)
        assertEquals(saved.messages, restored.messages)
        val messages = JSONArray(restored.messages)
        assertEquals("project context", messages.getJSONObject(restored.turnStart).getString("content"))
        assertEquals("rechecked", messages.getJSONObject(messages.length() - 1).getString("content"))
        val text = saved.encode().toString()
        assertFalse(text.contains("system-only metadata"))
        assertFalse(text.contains(config.key))
        assertFalse(text.contains(config.requestHeaders.getValue("X-Test")))
    }

    @Test fun interruptedBatchRetainsPreviousCompleteBoundaryWithoutFabricatingSuccess() {
        val live = start().put(batch("completed")).put(result("completed"))
        val saved = requireNotNull(capture(live))
        val beforeTool = saved.markUncertain()
        live.put(batch("unknown", "not-started")).put(result("unknown"))
        assertNull(capture(live))
        val interrupted = restore(beforeTool)
        assertTrue(interrupted.uncertain)
        assertTrue(interrupted.guidance.contains("interrupted"))
        assertTrue(interrupted.guidance.contains("Verify"))
        assertFalse(interrupted.messages.contains("unknown"))
        assertFalse(interrupted.messages.contains("not-started"))
        assertEquals(saved.messages, interrupted.messages)
        assertFalse(saved.uncertain)
        assertTrue(requireNotNull(capture(start())).markUncertain().uncertain)
        live.put(result("not-started", "cancelled"))
        val committed = restore(requireNotNull(capture(live)))
        assertFalse(committed.uncertain)
        assertTrue(committed.messages.contains("cancelled"))
    }

    @Test fun temporaryScreensAndPixelReferencesAreRemovedWithoutMutatingLiveMessages() {
        val marker = UUID.randomUUID().toString()
        fun image(content: String) = user(content).put("zako_images", JSONArray().put(JSONObject().put("id", marker)))
        val live = JSONArray().put(system()).put(image("old attachment")).put(image(SCREEN_TEST_IMAGE_EVIDENCE))
            .put(image("prompt")).put(batch("capture")).put(result("capture", "shared temporarily"))
            .put(image(BROWSER_IMAGE_EVIDENCE))
        val restored = restore(requireNotNull(capture(live, 3)))
        assertEquals(1, restored.turnStart)
        assertEquals(4, JSONArray(restored.messages).length())
        assertFalse(restored.messages.contains(marker))
        assertFalse(restored.messages.contains("zako_images"))
        assertFalse(restored.messages.contains(SCREEN_TEST_IMAGE_EVIDENCE))
        assertFalse(restored.messages.contains(BROWSER_IMAGE_EVIDENCE))
        assertTrue(restored.messages.contains("shared temporarily"))
        assertTrue(live.getJSONObject(3).has("zako_images"))
        assertEquals(7, live.length())
    }

    @Test fun mismatchedTaskOrChangedProviderIdentityCannotUseTheBoundary() {
        val restored = restore(requireNotNull(capture(start())))
        assertFalse(restored.matches("another", conversation, 3, owner))
        assertFalse(restored.matches(project, UUID.randomUUID().toString(), 3, owner))
        assertFalse(restored.matches(project, conversation, 4, owner))
        val otherConfigs = listOf(config.copy(model = "alternative"), config.copy(key = UUID.randomUUID().toString()),
            config.copy(endpoint = "https://other.invalid/v1"), config.copy(protocol = AiApiProtocol.Responses),
            config.copy(requestHeaders = emptyMap()))
        for (other in otherConfigs) assertFalse(restored.matches(project, conversation, 3, memoryProviderOwner(other)))
    }

    @Test fun malformedToolBatchesAndInjectedEnvelopeFieldsAreNotRecoverable() {
        val invalid = listOf(start().put(system()), start().put(result("orphan")),
            start().put(batch("a")).put(result("b")), start().put(batch("a")).put(result("a")).put(result("a")),
            start().put(batch("a", "a")).put(result("a")), start().put(batch("")).put(result("")),
            start().put(batch("a")).put(user("interposed")).put(result("a")),
            start().put(batch("a")).put(batch("b")).put(result("a")).put(result("b")),
            start().put(batch("a").put("grants", JSONArray())).put(result("a")),
            start().put(batch("a")).put(result("a").put("approved", true)),
            start().put(user("new").put("zako_steering", false)),
            start().put(user("not a skill envelope").put(AI_SKILL_SNAPSHOT, JSONArray())),
            start().put(AiReply("finished", emptyList()).asAssistantMessage()))
        for (transcript in invalid) assertNull(capture(transcript))
    }

    @Test fun absentCorruptAndMismatchedMetadataFallBackWithoutAuthority() {
        assertNull(AiTaskResume.decode(null))
        assertNull(AiTaskResume.decode(JSONObject()))
        val saved = requireNotNull(capture(start().put(batch("a")).put(result("a"))))
        val edits = mapOf("version" to 2, "checksum" to "", "messages" to saved.messages.replace("ok", "edited"),
            "turn" to 4, "turnStart" to 2, "project" to "other", "conversation" to UUID.randomUUID().toString(),
            "owner" to "b".repeat(64), "userRequest" to "changed", "readOnly" to false, "uncertain" to true)
        for ((field, value) in edits) assertNull(field, AiTaskResume.decode(saved.encode().put(field, value)))
        val withUnknown = saved.encode().put("approvals", JSONArray().put("write_file")).put("command", "not authority")
        val clean = requireNotNull(AiTaskResume.decode(withUnknown)).encode()
        assertFalse(clean.has("approvals"))
        assertFalse(clean.has("command"))
    }

    @Test fun invalidRangesAndOversizedSnapshotsAreRejectedInsteadOfClippingPairedEvidence() {
        for (index in listOf(-1, 0, 2, 3, 4)) assertNull(capture(start().put(batch("a")).put(result("a")), index))
        assertNull(AiTaskResume.capture(start(), 1, 0, project, conversation, owner, "request", false))
        assertNull(AiTaskResume.capture(start(), 1, 1, project, "not-a-uuid", owner, "request", false))
        assertNull(AiTaskResume.capture(start(), 1, 1, project, conversation, "raw-owner", "request", false))
        assertNull(AiTaskResume.capture(start(), 1, 1, project, conversation, owner, "a".repeat(16001), false))
        val many = start()
        repeat(8192) { many.put(user("a")) }
        assertNull(capture(many))
        // UTF-8 byte limit applies even below the character limit.
        assertNull(capture(start().put(batch("a")).put(result("a", "界".repeat(2_800_000)))))
    }
}
