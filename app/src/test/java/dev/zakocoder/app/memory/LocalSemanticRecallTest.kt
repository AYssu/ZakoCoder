package dev.zakocoder.app.memory

import dev.zakocoder.app.memory.LocalSemanticRecall.Document
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSemanticRecallTest {
    private val now = 1_800_000_000_000L
    private fun memory(id: String, content: String = "Run Kotlin verification") =
        AgentMemory(id, "Convention", content, "user", now, now)

    @Test fun corpusLearnsAnUnknownProjectAssociationAndForgetsItWhenItsSourceIsRemoved() {
        val bridge = Document("bridge", "", "nacre tundrakit")
        val history = Document("history", "", "tundrakit quasar")
        val unrelated = Document("unrelated", "", "quasar nebula")
        val documents = listOf(unrelated, history, bridge)
        assertEquals(listOf("bridge", "history"), LocalSemanticRecall.search(documents, "nacre").map { it.id })
        assertTrue(LocalSemanticRecall.search(documents - bridge, "nacre").isEmpty())
    }

    @Test fun commonVocabularyCannotBridgeEveryUnrelatedDocument() {
        val documents = List(12) { index -> Document("$index", "", "project task module$index") }
        assertEquals(listOf("7"), LocalSemanticRecall.search(documents, "module7").map { it.id })
    }

    @Test fun matchesCrossLanguageIntentsWithoutExactSubstring() {
        val build = memory("build", "Compile offline with Gradle")
        val issue = memory("issue", "在设备上检查闪退和卡顿")
        val input = listOf(build, issue)
        assertEquals(listOf(build), LocalSemanticRecall.rank(input, "帮我打包"))
        assertEquals(listOf(issue), LocalSemanticRecall.rank(input, "performance crash"))
    }

    @Test fun exactAliasOutranksIncidentalBodyMatchEvenForFrequentlyUsedCoreEntry() {
        val body = Document("body", "Notes", "starlight", now, core = true, useCount = 800)
        val alias = Document("alias", "Git", "one two three four five six", aliases = listOf("starlight"))
        val other = Document("other", "unrelated", "nothing", core = true)
        assertEquals(listOf("alias", "body"), LocalSemanticRecall.search(listOf(body, other, alias), "starlight", now = now).map { it.id })
    }

    @Test fun usageImportanceDecaysButDoesNotDeleteOrMakeAnIrrelevantItemMatch() {
        val old = memory("old").copy(updatedAt = 0L, createdAt = 0L)
        val current = memory("new")
        val core = old.copy(id = "core", core = true)
        val unrelated = core.copy(id = "irrelevant", content = "Replace icons")
        val input = listOf(old, current, unrelated, core)
        val stale = MemoryUseRecord("id", old.id, old.title, "c", "t", null, 1L)
        assertEquals(listOf(core, current, old), LocalSemanticRecall.rank(input, "Kotlin", listOf(stale), now))
        assertEquals(listOf(core, old, current), LocalSemanticRecall.rank(input, "Kotlin", listOf(stale.copy(usedAt = now)), now))
        assertEquals(input.toSet(), LocalSemanticRecall.rank(input, " ", now = now).toSet())
    }

    @Test fun requestPrefixCannotPromoteAnUnrelatedLiteralMatchAboveTheIntendedAction() {
        val opening = memory("open", "帮我打开编辑器").copy(title = "帮我打开文件", aliases = listOf("帮我"))
        val building = memory("build", "Compile offline with Gradle").copy(title = "Android")
        val items = listOf(opening, building)
        assertEquals(listOf(building, opening), MemoryPolicy.recall(items, "帮我打包", now = now))
        assertEquals(building.id, MemoryPolicy.context(items, "帮我打包").directory.first().id)
        assertEquals(building, MemoryPolicy.recall(items, "可以帮我打包", now = now).first())
        assertEquals(opening, MemoryPolicy.recall(items, "帮我", now = now).first())
    }

    @Test fun exactTitleAndAliasBeatFrequentBodyAndPartialNameMatches() {
        val body = memory("body", "gradlew").copy(core = true)
        val partial = memory("partial").copy(title = "Gradlew commands", core = true)
        val alias = memory("alias").copy(aliases = listOf("gradlew"))
        val title = memory("title").copy(title = "GradleW")
        val hits = MemoryPolicy.recall(listOf(body, partial, alias, title), "  GRADLEW  ", now = now)
        assertEquals(setOf(title, alias), hits.take(2).toSet())
        assertEquals(setOf(body, partial), hits.drop(2).toSet())
    }

    @Test fun lexicalFallbackFindsIdentifierFragmentsAndBlankQueryRetainsImportanceOrder() {
        val partial = memory("partial", "Use GradleWrapperMain")
        val core = memory("core", "Review changes").copy(core = true)
        val items = listOf(partial, core)
        assertEquals(listOf(partial), MemoryPolicy.recall(items, "Wrapper Maven", now = now))
        assertEquals(listOf(core, partial), MemoryPolicy.recall(items, "  ", now = now))
    }

    @Test fun similarBodiesAreOnlySuggestionsWithinTheSameScopeAndCategory() {
        val original = memory("1", "Use Gradle to build Kotlin offline.").copy(workspaceId = "alpha")
        val candidate = original.copy(id = "new", title = "Offline build", content = "Compile Kotlin with Gradle offline!")
        val input = listOf(original, candidate, original.copy(id = "2", workspaceId = null),
            original.copy(id = "3", workspaceId = "beta"), original.copy(id = "4", enabled = false),
            original.copy(id = "5", category = MemoryCategory.Experience), original.copy(id = "6", pending = true))
        assertEquals(listOf(original), LocalSemanticRecall.similar(input, candidate))
        assertFalse(original.pending)
    }

    @Test fun oppositeRulesAndVersionChangesAreNotReportedAsDuplicates() {
        val candidate = memory("new", "Use Kotlin 2.3 to build all Android projects offline")
        val reversed = candidate.copy(id = "1", content = "Do not ${candidate.content}")
        val version = candidate.copy(id = "2", content = candidate.content.replace("2.3", "2.4"))
        assertTrue(LocalSemanticRecall.similar(listOf(reversed, version), candidate).isEmpty())
    }

    @Test fun boundsExcludeOverflowDocumentsAndPreserveEndsOfLongMessages() {
        val body = "chalcedony " + "text ".repeat(10_000) + " tourmaline"
        val documents = List(MemoryPolicy.MAX_ENTRIES) { Document("$it", "", if (it == 0) body else "text") } +
            Document("overflow", "tourmaline", "chalcedony")
        for (term in listOf("chalcedony", "tourmaline")) {
            assertEquals(listOf("0"), LocalSemanticRecall.search(documents, term, Int.MAX_VALUE).map { it.id })
        }
        assertTrue(LocalSemanticRecall.search(documents, "text", -1).isEmpty())
        assertEquals(3, LocalSemanticRecall.search(documents, "text", 3).size)
    }

    @Test fun noNaNOrDuplicateHitFromPunctuationOnlyOrRepeatedDocument() {
        val item = Document("id", "C++", "", Long.MAX_VALUE, useCount = Int.MAX_VALUE)
        val hits = LocalSemanticRecall.search(listOf(item, item), "++", now = 0L)
        assertTrue(hits.single().score.isFinite())
        assertTrue(LocalSemanticRecall.search(listOf(item), "...").isEmpty())
    }
}
