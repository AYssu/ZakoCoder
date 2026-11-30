package dev.zakocoder.app.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiResponsesSnapshotIdentityTest {
    private fun call(id: String, callId: String = "call", name: String = "read_file", arguments: String = "{}") =
        JSONObject().put("type", "function_call").put("id", id).put("call_id", callId)
            .put("name", name).put("arguments", arguments).put("status", "completed")
    private fun reasoning(id: String) = JSONObject().put("type", "reasoning").put("id", id)
        .put("summary", JSONArray().put(JSONObject().put("type", "summary_text").put("text", "summary")))
    private fun added(index: Int, item: JSONObject) = JSONObject().put("type", "response.output_item.added")
        .put("output_index", index).put("item", item)
    private fun completed(vararg items: JSONObject) = JSONObject().put("type", "response.completed")
        .put("response", JSONObject().put("status", "completed").put("output", JSONArray(items.toList())))
    private fun rejected(block: () -> Unit) { assertThrows(AiTransportException::class.java, block) }

    @Test fun terminalReasoningAndCallMayRefreshIdsWithoutDuplicatingContent() {
        val stream = AiResponsesStream()
        stream.accept(added(0, reasoning("reason-old")))
        stream.accept(added(1, call("call-old")))
        stream.accept(completed(reasoning("reason-new"), call("call-new")))
        assertTrue(stream.done)
        assertEquals("summary", stream.reasoning)
        assertEquals(1, stream.reply().calls.size)
        assertEquals("call", stream.reply().calls.single().id)
    }

    @Test fun streamIdentityRemainsStrict() {
        for (eventType in listOf("response.output_item.added", "response.output_item.done")) {
            val stream = AiResponsesStream()
            stream.accept(added(0, call("old")))
            rejected { stream.accept(added(0, call("new")).put("type", eventType)) }
        }
    }

    @Test fun terminalRefreshStillRejectsCallNameAndArgumentConflicts() {
        for (changed in listOf(call("new", callId = "other"), call("new", name = "write_file"))) {
            val stream = AiResponsesStream()
            stream.accept(added(0, call("old")))
            rejected { stream.accept(completed(changed)) }
            assertFalse(stream.done)
        }
        val stream = AiResponsesStream()
        stream.accept(added(0, call("old")))
        stream.accept(JSONObject().put("type", "response.function_call_arguments.delta")
            .put("output_index", 0).put("item_id", "old").put("delta", "{\"a\":1}"))
        rejected { stream.accept(completed(call("new", arguments = "{\"b\":2}"))) }
    }

    @Test fun duplicateTerminalIdsAndMessageRefreshRemainRejected() {
        val stream = AiResponsesStream()
        stream.accept(added(0, reasoning("reason")))
        stream.accept(added(1, call("call")))
        rejected { stream.accept(completed(reasoning("duplicate"), call("duplicate"))) }
        val message = JSONObject().put("type", "message").put("role", "assistant")
            .put("id", "old").put("content", JSONArray()).put("status", "completed")
        val messages = AiResponsesStream()
        messages.accept(added(0, message))
        rejected { messages.accept(completed(JSONObject(message.toString()).put("id", "new"))) }
    }
}
