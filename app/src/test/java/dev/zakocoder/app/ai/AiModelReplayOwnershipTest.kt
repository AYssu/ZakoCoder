package dev.zakocoder.app.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiModelReplayOwnershipTest {
    private val first = AiConfig("https://example.invalid/v1", "model-a", protocol = AiApiProtocol.Anthropic)
    private fun history(config: AiConfig): JSONArray = JSONArray().put(
        AiReply("visible answer", listOf(AiCall("call-1", "read_file", "{}")), "old reasoning",
            providerOutput = "[{\"type\":\"redacted_thinking\",\"data\":\"opaque-fixture\"}]", providerProtocol = "Anthropic",
            replayOwner = AiProtocolHistory.owner(config)).asAssistantMessage()
    ).put(JSONObject().put("role", "tool").put("tool_call_id", "call-1").put("content", "file result"))

    @Test fun changingModelOrEndpointKeepsTextAndToolPairsButDropsOpaqueReplay() {
        for (target in listOf(first.copy(model = "model-b"), first.copy(endpoint = "https://other.invalid/v1"))) {
            val source = history(first)
            val before = source.toString()
            val wire = AiProtocolHistory.messages(source, target)
            val assistant = wire.getJSONObject(0)
            assertEquals("visible answer", assistant.getString("content"))
            assertEquals("call-1", assistant.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
            assertEquals("call-1", wire.getJSONObject(1).getString("tool_call_id"))
            assertFalse(assistant.has(PROVIDER_OUTPUT_KEY))
            assertFalse(assistant.has("reasoning_content"))
            assertFalse(wire.toString().contains(AiProtocolHistory.OWNER_KEY))
            assertEquals(before, source.toString())
            val body = AiAnthropicWire.request(target, wire, JSONArray()).toString()
            assertFalse(body.contains("opaque-fixture"))
            assertTrue(body.contains("file result"))
        }
    }

    @Test fun sameModelPreservesReplayAndNormalizesEndpointTrailingSlash() {
        val wire = AiProtocolHistory.messages(history(first), first.copy(endpoint = first.endpoint + "/"))
        assertTrue(wire.getJSONObject(0).has(PROVIDER_OUTPUT_KEY))
        assertFalse(wire.getJSONObject(0).has(AiProtocolHistory.OWNER_KEY))
    }

    @Test fun switchingProtocolDropsOpaqueDetailsAndNeverMutatesPersistedHistory() {
        val source = history(first)
        val before = source.toString()
        val wire = AiProtocolHistory.messages(source, first.copy(protocol = AiApiProtocol.ChatCompletions))
        assertFalse(wire.toString().contains("opaque-fixture"))
        assertFalse(wire.toString().contains("old reasoning"))
        assertEquals(before, source.toString())
    }

    @Test fun legacyHistoryStillReplaysWithoutInventingProvenance() {
        val source = history(first)
        source.getJSONObject(0).remove(AiProtocolHistory.OWNER_KEY)
        assertTrue(AiProtocolHistory.messages(source, first).getJSONObject(0).has(PROVIDER_OUTPUT_KEY))
    }
}
