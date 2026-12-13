package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import org.junit.Assert.*
import org.junit.Test

class AiSemanticHistoryDeviceTest {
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
