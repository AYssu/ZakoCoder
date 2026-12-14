package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import org.junit.Assert.*
import org.junit.Test

class AiSemanticHistoryDeviceTest {
    @Test fun middlePassageHasExactOffsetsAndSurvivesAnIntentQuery() {
        AiDeviceTest.Fixture(InstrumentationRegistry.getInstrumentation().targetContext).use { fixture ->
            val body = "BEGIN_MARKER " + "填充文本🙂 ".repeat(900) + " Compile failure MID_ONLY " + "other ".repeat(1200) + "END_MARKER"
            val record = AiState(projectId = "local", timeline = listOf(AiEntry("long", body, role = AiRole.Assistant, turn = 1)))
            fixture.history.save("local", record)
            for (query in listOf("BEGIN_MARKER", "MID_ONLY", "END_MARKER", "编译失败")) {
                val hit = fixture.history.semanticCandidates(listOf("local"), null, query) {}.semanticMatches(query, 6).hits.single()
                val marked = body.substring(requireNotNull(hit.sourceRange))
                assertEquals(marked, hit.snippet.substring(hit.matchStart, hit.matchEnd))
                if (query == "编译失败") assertTrue(hit.snippet.contains("Compile failure")) else assertEquals(query, marked)
            }
            var checks = 0
            try {
                fixture.history.semanticCandidates(listOf("local"), null, "absent") {
                    if (++checks > 30) throw kotlinx.coroutines.CancellationException()
                }
                fail("Cancellation must interrupt passage scanning")
            } catch (_: kotlinx.coroutines.CancellationException) { }
        }
    }

    @Test fun importingAConversationDoesNotTurnAFileReferenceIntoTypedHistory() {
        AiDeviceTest.Fixture(InstrumentationRegistry.getInstrumentation().targetContext).use { fixture ->
            val input = "explain"
            val entry = AiEntry("input", input + "\n\n" + AiReference("notes", "PRIVATE_REFERENCE").render(),
                role = AiRole.User, turn = 1, inputLength = input.length)
            val doc = AiConversationTransfer.fromState(AiState(projectId = "local", turn = 1, timeline = listOf(entry)), "transfer")
            val copy = AiConversationTransfer.decode(AiConversationTransfer.encode(doc, AiConversationTransfer.Format.Json).toByteArray(), "transfer.json")
            val imported = AiConversationTransfer.importedState(copy, "local")
            fixture.history.save("local", imported)
            val rows = fixture.history.semanticCandidates(listOf("local"), null) {}
            assertEquals(input, rows.hits.single().snippet)
            assertEquals(input.length, imported.timeline.single().inputLength)
        }
    }
    @Test fun semanticHistoryStaysInScopeOmitsReferencesAndForgetsDeletedSessions() {
        AiDeviceTest.Fixture(InstrumentationRegistry.getInstrumentation().targetContext).use { fixture ->
            val history = fixture.history
            fun store(project: String, text: String): AiState {
                val record = AiState(projectId = project, timeline = listOf(AiEntry("e", text + "PRIVATE_REF", role = AiRole.User,
                    inputLength = text.length), AiEntry("a", "Done", role = AiRole.Assistant, reasoning = "PRIVATE_THOUGHT")))
                history.save(project, record)
                return record
            }
            val target = store("local", "Compile for ARM")
            val selection = store("local", "Compile current session")
            store("other", "Compile private project")
            fun search() = history.semanticCandidates(listOf("local"), selection.conversationId) {}.semanticMatches("编译", 6)
            val match = search().hits.single()
            assertEquals(target.conversationId, match.conversationId)
            assertEquals("Compile for ARM", match.snippet)
            assertEquals(selection.conversationId, history.load("local").state!!.conversationId)
            history.delete("local", target.conversationId)
            assertTrue(search().hits.isEmpty())
        }
    }
}
