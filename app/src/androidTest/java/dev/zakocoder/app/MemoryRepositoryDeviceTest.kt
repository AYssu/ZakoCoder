package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.memory.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class MemoryRepositoryDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.noBackupFilesDir, "memory-test-${UUID.randomUUID()}")
    private val repository = MemoryRepository(directory)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After fun cleanUp() { scope.cancel(); directory.deleteRecursively() }

    @Test fun ignoredMemoryIsScopedToTaskAndOutdatedMemorySurvivesRestart() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.load().join()
        controller.add("构建方式", "使用 pnpm", workspaceId = "app", core = true).join()
        val entry = repository.load().single()
        controller.beginTask("first", "app")
        controller.ignoreForTask("first", entry.id, true)
        assertTrue(controller.contextFor("构建方式", "app").asContext().isEmpty())
        assertTrue(controller.searchFor("构建方式", workspaceId = "app").isEmpty())
        assertTrue(controller.readFor(listOf(entry.id), "app").isEmpty())
        controller.beginTask("second", "app")
        controller.ignoreForTask("first", entry.id, true)
        assertEquals(entry.id, controller.contextFor("构建方式", "app").core.single().id)
        controller.setEnabled(entry.id, false, outdated = true).join()
        val restored = MemoryController(MemoryRepository(directory), scope)
        restored.load().join()
        assertTrue(restored.state.value.entries.single().outdated)
        assertTrue(restored.contextFor("构建方式", "app").asContext().isEmpty())
        assertTrue(restored.readForConsolidation("app").isEmpty())
        restored.setEnabled(entry.id, true).join()
        assertFalse(restored.contextFor("构建方式", "app").core.single().outdated)
        assertTrue(restored.contextFor("构建方式", "another").core.isEmpty())
    }

    @Test fun confirmedMemoryPersistsAndCanBeEditedDisabledAndDeleted() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.load().join()
        controller.add("语言", "请用中文回复", core = true).join()
        assertNull(controller.state.value.error)
        val entry = repository.load().single()
        assertEquals("请用中文回复", controller.contextFor("hello").core.single().content)
        controller.update(entry.id, "语言偏好", "请简明地用中文回复", true).join()
        assertEquals("语言偏好", MemoryRepository(directory).load().single().title)
        controller.setEnabled(entry.id, false).join()
        assertTrue(controller.contextFor("语言").entries.isEmpty())
        controller.remove(entry.id).join()
        assertTrue(repository.load().isEmpty())
    }

    @Test fun aiSuggestionsRequireExplicitConfirmationAndSurviveRestart() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.load().join()
        controller.propose("构建", "使用 ./gradlew assembleDebug 验证", "conversation:test-task").join()
        assertEquals(1, controller.state.value.proposals.size)
        assertTrue(controller.contextFor("构建").entries.isEmpty())
        val restored = MemoryController(MemoryRepository(directory), scope)
        restored.load().join()
        assertEquals(1, restored.state.value.proposals.size)
        restored.acceptProposal(restored.state.value.proposals.single().id).join()
        assertEquals(1, restored.contextFor("构建").directory.size)
    }

    @Test fun corruptAndUnsupportedStoresRemainByteForByteUnchanged() = runBlocking {
        directory.mkdirs()
        val file = File(directory, "v1.json")
        listOf("{broken", "{\"version\":99,\"entries\":[]}", "{\"version\":1,\"entries\":[{}]}").forEach { input ->
            file.writeText(input)
            val before = file.readBytes()
            try { repository.change { emptyList() }; fail("Expected damaged store to reject writes") }
            catch (_: MemoryStorageException) { }
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun concurrentRepositoryInstancesDoNotLoseUpdates() = runBlocking {
        (0..11).map { index -> async(Dispatchers.IO) {
            MemoryRepository(directory).change { entries ->
                entries + AgentMemory("item-$index", "Title $index", "Content", "user", 1, 1)
            }
        } }.awaitAll()
        assertEquals(12, repository.load().size)
    }

    @Test fun fullStoreRejectsNewEntryWithoutDroppingExistingData() = runBlocking {
        repository.change { (0 until MemoryPolicy.MAX_ENTRIES).map {
            AgentMemory("item-$it", "Title $it", "Content", "user", 1, 1)
        } }
        val before = File(directory, "v2.json").readBytes()
        try {
            repository.change { it + AgentMemory("overflow", "Overflow", "Content", "user", 1, 1) }
            fail("Expected capacity rejection")
        } catch (failure: MemoryStorageException) { assertEquals(MemoryFailure.Capacity, failure.failure) }
        assertArrayEquals(before, File(directory, "v2.json").readBytes())
    }

    @Test fun querySurvivesSuspendedReloadAndOnlyLatestDebouncedResultsPublish() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.add("Kotlin", "Kotlin language preference").join()
        controller.add("Rust", "Rust language preference").join()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holdingWrite = async(Dispatchers.IO) { repository.change { entries ->
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            entries
        } }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            val reload = controller.load()
            assertTrue(controller.state.value.loading)
            controller.search("Rust")
            release.countDown()
            reload.join(); holdingWrite.await()
            withTimeout(10_000) { while (controller.state.value.searching) delay(10) }
            assertEquals("Rust", controller.state.value.query)
            assertEquals(listOf("Rust"), controller.state.value.visible.map { it.title })
            repeat(20) { controller.search(if (it % 2 == 0) "Rust" else "Kotlin") }
            controller.search("Kotlin")
            withTimeout(10_000) { while (controller.state.value.searching) delay(10) }
            assertEquals("Kotlin", controller.state.value.query)
            assertEquals(listOf("Kotlin"), controller.state.value.visible.map { it.title })
            // A stale Default search must not replace the latest result after its debounce.
            delay(200)
            assertEquals(listOf("Kotlin"), controller.state.value.visible.map { it.title })
        } finally { release.countDown(); holdingWrite.join() }
    }

    @Test fun legacyMigrationPreservesBytesAndCarriesConfirmedAndPendingData() = runBlocking {
        directory.mkdirs()
        val old = File(directory, "v1.json")
        val raw = """{"version":1,"entries":[{"id":"old","title":"语言","content":"中文","source":"user","createdAt":1,"updatedAt":1,"enabled":true,"core":true,"pending":false}]}"""
        old.writeText(raw)
        val entries = repository.load()
        assertEquals("old", entries.single().id)
        assertEquals(MemoryCategory.Preference, entries.single().category)
        assertEquals(raw, old.readText())
        assertTrue(File(directory, "v2.json").exists())
        val controller = MemoryController(repository, scope)
        controller.setAutomaticEnabled(true).join()
        assertEquals(raw, old.readText())
        assertTrue(MemoryRepository(directory).loadStore().settings.automaticEnabled)
    }

    @Test fun v2CorruptionDoesNotFallBackToOlderDataOrOverwriteEitherFile() = runBlocking {
        directory.mkdirs()
        File(directory, "v1.json").writeText("{\"version\":1,\"entries\":[]}")
        repository.load()
        val current = File(directory, "v2.json")
        current.writeText("{broken")
        val old = File(directory, "v1.json").readBytes()
        try { repository.change { emptyList() }; fail("Must not overwrite corrupt v2") }
        catch (failure: MemoryStorageException) { assertEquals(MemoryFailure.Corrupt, failure.failure) }
        assertEquals("{broken", current.readText())
        assertArrayEquals(old, File(directory, "v1.json").readBytes())
    }

    @Test fun updateProposalChecksBaselineAndUsageSettingsSurviveRestart() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.add("工具", "使用 npm").join()
        val old = repository.load().single()
        controller.proposeChange("update", "工具", "使用 pnpm", "task-1", old.id, expectedVersion = old.version).join()
        controller.update(old.id, "工具", "使用 yarn", false).join()
        val proposal = controller.state.value.proposals.single()
        assertTrue(proposal.conflict)
        controller.acceptProposal(proposal.id).join()
        assertEquals("使用 yarn", repository.load().first { !it.pending }.content)
        controller.recordUse(listOf(old.id), "conversation", "task-1", null).join()
        controller.recordUse(listOf(old.id), "conversation", "task-1", null).join()
        controller.setAutomaticEnabled(true).join()
        val persisted = MemoryRepository(directory).loadStore()
        assertEquals(1, persisted.uses.size)
        assertTrue(persisted.settings.automaticEnabled)
        assertFalse(persisted.settings.autoApply)
    }

    @Test fun optInAutoApplyDoesNotDeleteOrModifyCoreAndReplaysAreDeduplicated() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.setAutoApply(true).join()
        controller.proposeChange("create", "偏好", "回答简洁", "task-auto").join()
        val item = repository.load().single()
        assertFalse(item.pending)
        controller.proposeChange("create", "偏好", "回答简洁", "task-auto").join()
        assertEquals(1, repository.load().size)
        controller.proposeChange("delete", item.title, item.content, "task-delete", item.id, expectedVersion = item.version).join()
        assertEquals(1, controller.state.value.proposals.size)
        assertEquals(1, repository.load().count { !it.pending })
    }

    @Test fun legacyUpdateSignatureKeepsScopeWhileExplicitNullMovesToGlobal() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.add("工程约定", "使用 Java 21", category = MemoryCategory.Project, workspaceId = "project-a").join()
        val id = repository.load().single().id
        controller.update(id, "工程约定", "使用 Java 25", false).join()
        assertEquals("project-a", repository.load().single().workspaceId)
        controller.update(id, "工程约定", "使用 Java 25", false, workspaceId = null).join()
        assertNull(repository.load().single().workspaceId)
    }

    @Test fun acceptedDeleteCanBeReplayedAfterTargetDisappeared() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.add("旧约定", "使用旧工具").join()
        val item = repository.load().single()
        controller.proposeChange("delete", item.title, item.content, "task-replay", item.id, expectedVersion = item.version).join()
        controller.acceptProposal(controller.state.value.proposals.single().id).join()
        assertTrue(repository.load().isEmpty())
        controller.proposeChange("delete", item.title, item.content, "task-replay", item.id, expectedVersion = item.version).join()
        assertNull(controller.state.value.error)
        assertTrue(repository.load().isEmpty())
    }

    @Test fun updateProposalWithoutOptionalFieldsKeepsCategoryAndAliases() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.add("工程", "使用 npm", category = MemoryCategory.Project, aliases = listOf("包管理器")).join()
        val original = repository.load().single()
        controller.proposeChange("update", "工程", "使用 pnpm", "task-update", original.id, expectedVersion = original.version).join()
        val proposal = controller.state.value.proposals.single()
        assertEquals(MemoryCategory.Project, proposal.category)
        assertEquals(listOf("包管理器"), proposal.aliases)
        controller.acceptProposal(proposal.id).join()
        assertEquals(listOf("包管理器"), repository.load().single().aliases)
    }

    @Test fun askModeCannotUseAutoApplyAndProposalEvidenceSurvivesAcceptance() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.setAutoApply(true).join()
        controller.proposeChange("create", "偏好", "先检查后修改", "task-ask", allowAutomaticApply = false,
            evidence = "请先检查后修改", rationale = "用户明确要求").join()
        val pending = controller.state.value.proposals.single()
        assertEquals("请先检查后修改", pending.evidence)
        assertTrue(controller.contextFor("修改").entries.isEmpty())
        controller.acceptProposal(pending.id).join()
        val stored = MemoryRepository(directory).load().single()
        assertFalse(stored.pending)
        assertEquals("请先检查后修改", stored.evidence)
        assertEquals("用户明确要求", stored.rationale)
    }

    @Test fun pendingSearchPublishesOnlyLatestQueryAlongsideConfirmedSearch() = runBlocking {
        val controller = MemoryController(repository, scope)
        controller.add("Kotlin", "Kotlin confirmed").join()
        controller.propose("Kotlin proposal", "Kotlin pending", "search-test").join()
        controller.propose("Rust proposal", "Rust pending", "search-test").join()
        controller.search("Rust")
        controller.search("Kotlin")
        withTimeout(10_000) { while (controller.state.value.searching) delay(10) }
        assertEquals(listOf("Kotlin"), controller.state.value.visible.map { it.title })
        assertEquals(listOf("Kotlin proposal"), controller.state.value.pendingVisible.map { it.title })
        delay(150)
        assertEquals("Kotlin", controller.state.value.query)
        assertEquals(listOf("Kotlin proposal"), controller.state.value.pendingVisible.map { it.title })
    }

}
