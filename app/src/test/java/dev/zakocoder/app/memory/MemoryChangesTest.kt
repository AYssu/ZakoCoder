package dev.zakocoder.app.memory

import org.junit.Assert.*
import org.junit.Test

class MemoryChangesTest {
    private fun memory(id: String, version: String = "1", workspace: String? = null) =
        AgentMemory(id, "Title $id", "Content $id", "user", 1, 1, workspaceId = workspace, version = version)
    private fun proposal(operation: MemoryOperation, related: List<String> = emptyList()) =
        memory("proposal").copy(title = "New title", content = "New content", pending = true, enabled = false,
            operation = operation, targetId = "one", expectedVersion = "1", relatedIds = related,
            targetVersions = (related + "one").associateWith { "1" })

    @Test fun updateRequiresMatchingRevisionAndNeverOverwritesLaterUserChanges() {
        val original = memory("one", "later")
        val store = MemoryStore(listOf(original, proposal(MemoryOperation.Update)))
        val next = MemoryChanges.accept(store, "proposal")
        assertEquals(original, next.entries.first { it.id == "one" })
        assertTrue(next.entries.first { it.pending }.conflict)
        assertTrue(next.handledProposalIds.isEmpty())
    }

    @Test fun mergeIsAtomicAcrossEveryTargetAndScope() {
        val pending = proposal(MemoryOperation.Merge, listOf("two"))
        listOf(memory("two", "changed"), memory("two", workspace = "different")).forEach { second ->
            val store = MemoryStore(listOf(memory("one"), second, pending))
            val rejected = MemoryChanges.accept(store, pending.id)
            assertEquals(3, rejected.entries.size)
            assertEquals("Content one", rejected.entries.first { it.id == "one" }.content)
            assertTrue(rejected.entries.first { it.pending }.conflict)
        }
        val success = MemoryChanges.accept(MemoryStore(listOf(memory("one"), memory("two"), pending)), pending.id)
        assertEquals(1, success.entries.size)
        assertEquals("one", success.entries.single().id)
        assertEquals("New content", success.entries.single().content)
        assertNotEquals("1", success.entries.single().version)
        assertEquals(listOf("proposal"), success.handledProposalIds)
    }

    @Test fun deletingAnAlreadyChangedTargetKeepsOriginalAndProposal() {
        val next = MemoryChanges.accept(MemoryStore(listOf(memory("one", "new"), proposal(MemoryOperation.Delete))), "proposal")
        assertEquals(2, next.entries.size)
        assertTrue(next.entries.last().conflict)
    }

    @Test fun rejectedOrAcceptedIdsCanBeReplayedWithoutChangingState() {
        val pending = proposal(MemoryOperation.Update)
        val accepted = MemoryChanges.accept(MemoryStore(listOf(memory("one"), pending)), pending.id)
        assertEquals(accepted, MemoryChanges.accept(accepted, pending.id))
        assertEquals("New content", accepted.entries.single().content)
    }
    @Test fun batchPreflightRejectsAllWhenOneTargetChanged() {
        val first = proposal(MemoryOperation.Update)
        val second = proposal(MemoryOperation.Update).copy(id = "proposal-two", targetId = "two", targetVersions = mapOf("two" to "1"))
        val store = MemoryStore(listOf(memory("one"), memory("two", "changed"), first, second))
        assertThrows(MemoryStorageException::class.java) { MemoryChanges.acceptAll(store, listOf(first.id, second.id)) }
        assertEquals("Content one", store.entries.first().content)
        assertEquals(4, store.entries.size)
    }

    @Test fun batchPreflightRejectsCompetingUpdatesToSameTarget() {
        val first = proposal(MemoryOperation.Update)
        val second = first.copy(id = "other", content = "Different replacement")
        assertThrows(IllegalArgumentException::class.java) {
            MemoryChanges.acceptAll(MemoryStore(listOf(memory("one"), first, second)), listOf(first.id, second.id))
        }
    }

    @Test fun batchAcceptCommitsAllValidIndependentProposals() {
        val first = proposal(MemoryOperation.Update)
        val second = proposal(MemoryOperation.Update).copy(id = "proposal-two", targetId = "two", targetVersions = mapOf("two" to "1"))
        val next = MemoryChanges.acceptAll(MemoryStore(listOf(memory("one"), memory("two"), first, second)), listOf(first.id, second.id))
        assertEquals(2, next.entries.size)
        assertTrue(next.entries.all { it.content == "New content" && !it.pending })
        assertEquals(2, next.handledProposalIds.size)
    }

}
