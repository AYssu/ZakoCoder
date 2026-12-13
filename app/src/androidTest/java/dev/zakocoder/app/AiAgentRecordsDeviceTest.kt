package dev.zakocoder.app

import dev.zakocoder.app.ai.*
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Exercise the Android org.json implementation used by the conversation history store. */
class AiAgentRecordsDeviceTest {
    private fun id() = UUID.randomUUID().toString()
    private fun record() = AiAgentRecord(id(), id(), 2, "worker", "实现接口", "model", "completed",
        3, 4, 1, "done", listOf("read_file src/Main.kt", "edit_file src/Main.kt"),
        listOf("src/Main.kt"), 1_765_000_000_000L, 1_765_000_040_000L, id())

    private fun roundTrip(rows: List<AiAgentRecord>) =
        AiAgentRecords.decode(JSONArray(AiAgentRecords.encode(rows).toString()))

    @Test fun missingMetadataAndIncompleteOldRowsNeverResumeAChild() {
        assertTrue(AiAgentRecords.decode(null).isEmpty())
        assertTrue(AiAgentRecords.decodeRoutes(null).isEmpty())
        val old = AiAgentRecord(id(), id(), 1, "scout", "定位入口")
        val metadata = JSONObject().put("id", old.id).put("parent", old.parent).put("turn", old.turn)
            .put("role", old.role).put("task", old.task)
        assertEquals(old.copy(status = "interrupted"), AiAgentRecords.decode(JSONArray().put(metadata)).single())
        val running = record().copy(status = "running", finished = 0)
        assertEquals(running.copy(status = "interrupted"), roundTrip(listOf(running)).single())
    }

    @Test fun completedRolesStatusesAndContinuationHistorySurviveRepeatedLoads() {
        val roles = listOf("scout", "reviewer", "planner", "verifier", "worker")
        val statuses = listOf("completed", "completed_with_tool_errors", "failed", "limited", "cancelled", "interrupted")
        val first = record().copy(previous = null)
        val rows = listOf(first) + statuses.mapIndexed { i, status ->
            record().copy(status = status, role = roles[i % roles.size], parent = first.parent, previous = first.id)
        }
        assertEquals(rows, roundTrip(roundTrip(rows)))
    }

    @Test fun boundedHistoryKeepsNewestActionsWithoutBreakingUnicodeOrRestoringDraftContents() {
        val rows = (1..26).map { record().copy(turn = it) }
        val last = rows.last().copy(task = "t".repeat(7000), result = "x".repeat(9999) + "🚀end",
            actions = (1..36).map { "$it:" + "a".repeat(500) }, drafts = (1..12).map { "file$it.kt" })
        val restored = roundTrip(rows.dropLast(1) + last)
        assertEquals((3..26).toList(), restored.map { it.turn })
        assertEquals(6000, restored.last().task.length)
        assertEquals("x".repeat(9999), restored.last().result)
        assertEquals(last.actions.takeLast(32).map { it.take(400) }, restored.last().actions)
        assertEquals(last.drafts.take(8), restored.last().drafts)
        // Apply the limits on reads too, even when an external writer provided oversized metadata.
        val unbounded = JSONArray()
        for (row in rows) unbounded.put(AiAgentRecords.encode(listOf(row)).getJSONObject(0)
            .put("actions", JSONArray(last.actions)).put("drafts", JSONArray(last.drafts)).put("result", "x".repeat(12000)))
        val decoded = AiAgentRecords.decode(unbounded)
        assertEquals((3..26).toList(), decoded.map { it.turn })
        assertTrue(decoded.all { it.result.length == 10000 && it.actions.size == 32 && it.actions.last().length == 400 && it.drafts.size == 8 })
    }

    @Test fun malformedHistoryCannotForgeRolesOrPreserveWriteGrants() {
        val row = record()
        val data = JSONArray().put(JSONObject.NULL).put("not a record")
        for ((field, bad) in listOf("id" to "1-1-1-1-1", "parent" to "..", "previous" to "not-an-id",
            "role" to "shell", "status" to "approved", "turn" to -1, "tools" to -1)) {
            data.put(AiAgentRecords.encode(listOf(record())).getJSONObject(0).put(field, bad))
        }
        val valid = AiAgentRecords.encode(listOf(row)).getJSONObject(0)
            .put("drafts", JSONArray(listOf("../escape", "/outside", ".env", "src/Main.kt", "src/Main.kt", ".git/config")))
            .put("approved", true).put("draftContents", "untrusted-content").put("requestHeaders", JSONObject())
        data.put(valid)
        val restored = AiAgentRecords.decode(data)
        assertEquals(listOf(row), restored)
        val saved = AiAgentRecords.encode(restored).getJSONObject(0)
        for (key in listOf("approved", "draftContents", "requestHeaders")) assertFalse(saved.has(key))
        val updated = row.copy(result = "final")
        assertEquals(listOf(updated), roundTrip(listOf(row, updated)))
    }

    @Test fun credentialShapedDisplayFieldsAreNotPersistedOrPrinted() {
        val marker = id()
        val row = record().copy(task = "password=$marker", result = "Bearer $marker", actions = listOf("token?key=$marker"))
        val encoded = AiAgentRecords.encode(listOf(row))
        assertFalse(encoded.toString().contains(marker))
        assertFalse(row.toString().contains(marker))
        assertEquals(row.id, AiAgentRecords.decode(encoded).single().id)
    }

    @Test fun routesBindToProtocolAndFullServicePathButNotDisplayFieldsOrCredentials() {
        val profile = AiProfile(id(), "provider", "https://example.invalid/private/v1", "model", true, AiParameters(),
            headerNames = listOf("X-Private"), systemPrompt = "private instructions")
        val binding = agentRouteEndpoint(profile)
        assertTrue(binding.matches(Regex("[a-f0-9]{64}")))
        assertEquals(binding, agentRouteEndpoint(profile.copy(name = "renamed", model = "alternative")))
        assertNotEquals(binding, agentRouteEndpoint(profile.copy(protocol = AiApiProtocol.Responses)))
        assertNotEquals(binding, agentRouteEndpoint(profile.copy(endpoint = "https://example.invalid/other/v1")))
        val routes = mapOf("scout" to AiAgentRoute("legacy", "small", endpoint = binding),
            "worker" to AiAgentRoute(profile.id, "provider/model", AiReasoningEffort.High, binding))
        val text = AiAgentRecords.encodeRoutes(routes).toString()
        assertFalse(text.contains("example.invalid"))
        assertFalse(text.contains("private"))
        assertFalse(text.contains("X-Private"))
        assertEquals(routes, AiAgentRecords.decodeRoutes(JSONObject(text)))
    }

    @Test fun invalidRoutesNeverFallbackToAnUnrelatedModelOrRawEndpoint() {
        val good = AiAgentRoute(id(), "model", AiReasoningEffort.Low, "a".repeat(64))
        val routes = mapOf("worker" to good, "other" to good, "scout" to good.copy(endpoint = "https://example.invalid"),
            "planner" to good.copy(model = ""), "verifier" to good.copy(profileId = "../other"))
        val expected = mapOf("worker" to good)
        val encoded = AiAgentRecords.encodeRoutes(routes)
        assertEquals(setOf("worker"), encoded.keys().asSequence().toSet())
        fun entry() = JSONObject(encoded.getJSONObject("worker").toString())
        encoded.put("planner", entry().put("effort", "unsupported"))
            .put("reviewer", entry().put("endpoint", "https://example.invalid"))
            .put("scout", entry().put("model", JSONObject()))
            .put("unknown", entry())
        assertEquals(expected, AiAgentRecords.decodeRoutes(encoded))
    }
}
