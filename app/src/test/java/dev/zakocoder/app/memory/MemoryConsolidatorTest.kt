package dev.zakocoder.app.memory

import dev.zakocoder.app.ai.AiCall
import dev.zakocoder.app.ai.AiReply
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MemoryConsolidatorTest {
    @get:Rule val temporary = TemporaryFolder()
    private val quote = "Please always answer in Chinese"
    private fun queue() = MemoryConsolidationQueue(temporary.newFolder())
    private fun response(quoteValue: String = quote, operation: String = "create", targetId: String? = null,
        relatedIds: List<String> = emptyList(), scope: String = "global", category: String = "Preference") =
        JSONObject().put("changes", JSONArray().put(JSONObject().put("operation", operation).put("title", "Reply language")
            .put("content", "Answer in Chinese").put("scope", scope).put("category", category).put("evidenceQuote", quoteValue)
            .put("reason", "The user explicitly selected this language").put("targetId", targetId ?: JSONObject.NULL)
            .put("relatedIds", JSONArray(relatedIds)))).toString()
    private fun memory(id: String = "language", workspace: String? = null, versionValue: String = "v1") =
        AgentMemory(id, "Reply language", "Please always answer in Chinese", "user", 1, 1, workspaceId = workspace, version = versionValue)
    private fun task(workspace: String? = null) = MemoryConsolidationTask("task", "conversation", workspace, "provider-a", quote,
        "I will answer in Chinese", emptyList(), 1)
    private suspend fun enqueue(engine: MemoryConsolidator, key: String = "task", workspace: String? = null) =
        engine.enqueue(key, "conversation", workspace, "provider-a", quote, "I will answer in Chinese", enabled = true)
    private fun reply(text: String = response()) = MemoryConsolidationReply(AiReply(text, emptyList()), 120, 30)

    @Test fun disabledAutomaticMemoryNeverRetainsTaskMaterial() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        assertFalse(engine.enqueue("task", "conversation", null, "provider", quote, "done"))
        assertTrue(q.load().isEmpty())
    }

    @Test fun sameTaskIsIdempotentAndRestartQueuePersists() = runBlocking {
        val directory = temporary.newFolder()
        val q = MemoryConsolidationQueue(directory)
        val engine = MemoryConsolidator(q)
        assertTrue(enqueue(engine))
        assertFalse(enqueue(engine))
        assertEquals(1, MemoryConsolidationQueue(directory).load().size)
    }

    @Test fun extractionIsOneRequestAndProposalOnlyWithCountedUsage() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q) { 10 }
        enqueue(engine)
        var requests = 0
        var proposed: List<MemoryConsolidationChange>? = null
        engine.runPending({ true }, { emptyList() }, request = { _, messages ->
            requests++
            assertEquals(2, messages.length())
            reply()
        }, apply = { _, changes -> proposed = changes })
        assertEquals(1, requests)
        assertEquals("create", proposed!!.single().operation)
        val stored = q.load().single()
        assertEquals(MemoryConsolidationPhase.Completed, stored.phase)
        assertEquals("", stored.userText)
        assertEquals("", stored.assistantText)
        assertTrue(stored.evidence.isEmpty())
        assertEquals(120L, engine.status().inputTokens)
        assertEquals(30L, engine.status().outputTokens)
        assertEquals(1, engine.status().proposed)
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> fail("Completed tasks cannot request again"); reply() }, apply = { _, _ -> fail() })
    }

    @Test fun assistantClaimAndFailedToolResultsAreNeverFactualEvidence() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        engine.enqueue("task", "conversation", null, "provider", "Try running the tests", "All tests passed successfully",
            listOf(MemoryConsolidationEvidence("All tests passed successfully", successful = false)), enabled = true)
        assertTrue(q.load().single().evidence.isEmpty())
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> reply(response("All tests passed successfully")) },
            apply = { _, _ -> fail("Unverified assistant output must not become a memory") })
        assertEquals("invalid_response", q.load().single().error)
    }

    @Test fun explicitSuccessfulObservationCanSupportExperienceProposal() {
        val engine = MemoryConsolidator(queue())
        val source = task("workspace").copy(evidence = listOf("./gradlew test completed successfully"))
        val changes = engine.parse(response("./gradlew test completed successfully", scope = "workspace", category = "Experience"), source, emptyList())
        assertEquals(MemoryCategory.Experience, changes.single().category)
        assertEquals("workspace", changes.single().workspaceId)
    }

    @Test fun toolsInOrganizerResponseAreRejectedWithoutExecution() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        engine.runPending({ true }, { emptyList() }, request = { _, _ ->
            MemoryConsolidationReply(AiReply(response(), listOf(AiCall("call", "run_command", "{}"))))
        }, apply = { _, _ -> fail() })
        assertEquals("invalid_response", q.load().single().error)
    }

    @Test fun failuresDoNotRetryUntilExplicitActionAndCannotExposeProviderError() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        var calls = 0
        repeat(2) {
            engine.runPending({ true }, { emptyList() }, request = { _, _ -> calls++; throw IllegalStateException("credential-secret-provider-error") }, apply = { _, _ -> fail() })
        }
        assertEquals(1, calls)
        assertEquals("request_failed", q.load().single().error)
        assertTrue(engine.retry("task"))
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> calls++; reply() }, apply = { _, _ -> })
        assertEquals(2, calls)
    }

    @Test fun cancellationIsPropagatedAndInterruptedTaskRemainsRestartable() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        try {
            engine.runPending({ true }, { emptyList() }, request = { _, _ -> throw CancellationException("cancelled") }, apply = { _, _ -> fail() })
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
        assertEquals(MemoryConsolidationPhase.Queued, q.load().single().phase)
        assertEquals(1, q.load().single().attempts)
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> reply() }, apply = { _, _ -> })
        assertEquals(MemoryConsolidationPhase.Completed, q.load().single().phase)
    }

    @Test fun providerSwitchDoesNotSendOldConversationToNewProvider() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        engine.runPending({ true }, { emptyList() }, ownerMatches = { false },
            request = { _, _ -> fail(); reply() }, apply = { _, _ -> fail() })
        assertEquals(MemoryConsolidationPhase.Queued, q.load().single().phase)
        assertEquals(0, q.load().single().attempts)
    }

    @Test fun switchingOffDuringRequestPersistsReplyWithoutApplyingIt() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        var enabled = true
        engine.runPending({ enabled }, { emptyList() }, request = { _, _ -> enabled = false; reply() }, apply = { _, _ -> fail() })
        assertEquals(MemoryConsolidationPhase.Ready, q.load().single().phase)
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> fail("Persisted reply must not be requested twice"); reply() }, apply = { _, _ -> })
        assertEquals(MemoryConsolidationPhase.Completed, q.load().single().phase)
    }

    @Test fun interruptedApplyReusesResponseInsteadOfChargingAgain() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> reply() }, apply = { _, _ -> throw IllegalStateException() })
        assertEquals("apply_failed", q.load().single().error)
        assertTrue(engine.retry("task"))
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> fail(); reply() }, apply = { _, _ -> })
        assertEquals(MemoryConsolidationPhase.Completed, q.load().single().phase)
    }

    @Test fun eachTaskHasBoundedExplicitRetryAttempts() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        var requests = 0
        repeat(5) {
            engine.runPending({ true }, { emptyList() }, request = { _, _ -> requests++; throw IllegalArgumentException() }, apply = { _, _ -> })
            engine.retry("task")
        }
        assertEquals(MemoryConsolidationQueue.MAX_ATTEMPTS, requests)
        assertFalse(engine.retry("task"))
    }

    @Test fun queueIsBoundedAndFailedEntriesNeedExplicitRetry() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        repeat(MemoryConsolidationQueue.MAX_PENDING) { assertTrue(enqueue(engine, "task-$it")) }
        assertFalse(enqueue(engine, "overflow"))
        assertEquals(MemoryConsolidationQueue.MAX_PENDING, q.load().size)
    }

    @Test fun dailyRequestsAreBoundedAcrossRestarts() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q) { 100 }
        repeat(MemoryConsolidationQueue.MAX_PENDING) { enqueue(engine, "task-$it") }
        var requests = 0
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> requests++; reply("{\"changes\":[]}") }, apply = { _, _ -> })
        enqueue(engine, "next")
        MemoryConsolidator(q) { 100 }.runPending({ true }, { emptyList() }, request = { _, _ -> requests++; reply() }, apply = { _, _ -> })
        assertEquals(MemoryConsolidationQueue.MAX_REQUESTS_PER_DAY, requests)
        assertEquals(MemoryConsolidationPhase.Queued, q.load().last().phase)
    }

    @Test fun currentWorkspaceOnlyAndOnlyRelevantBodiesEnterRequest() {
        val engine = MemoryConsolidator(queue())
        val own = memory("own", "one")
        val other = memory("other", "two").copy(content = "OTHER_PRIVATE_BODY")
        val unrelated = memory("unrelated", "one").copy(title = "Rust dependency", content = "UNRELATED_BODY")
        val messages = engine.messages(task("one"), listOf(own, other, unrelated)).toString()
        assertFalse(messages.contains("OTHER_PRIVATE_BODY"))
        assertFalse(messages.contains("UNRELATED_BODY"))
        assertTrue(messages.contains("Rust dependency")) // Metadata directory, not the entire body.
    }

    @Test fun updatesNeedReadableTargetAndRetainExpectedVersion() {
        val engine = MemoryConsolidator(queue())
        val entry = memory()
        val change = engine.parse(response(operation = "update", targetId = entry.id), task(), listOf(entry)).single()
        assertEquals(entry.version, change.expectedVersion)
        assertThrows(IllegalArgumentException::class.java) {
            engine.parse(response(operation = "update", targetId = "not-readable"), task(), listOf(entry))
        }
    }

    @Test fun crossWorkspaceUpdatesAndRepeatedTargetsAreRejected() {
        val engine = MemoryConsolidator(queue())
        assertThrows(IllegalArgumentException::class.java) {
            engine.parse(response(operation = "update", targetId = "language"), task("one"), listOf(memory(workspace = "two")))
        }
        val one = JSONObject(response(operation = "update", targetId = "language")).getJSONArray("changes").getJSONObject(0)
        val repeated = JSONObject().put("changes", JSONArray().put(one).put(one)).toString()
        assertThrows(IllegalArgumentException::class.java) { engine.parse(repeated, task(), listOf(memory())) }
    }

    @Test fun changedTargetPreservesOriginalVersionForControllerConflictCheck() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        engine.runPending({ true }, { listOf(memory()) }, request = { _, _ -> reply(response(operation = "update", targetId = "language")) },
            apply = { _, _ -> throw IllegalStateException() })
        engine.retry("task")
        var delivered = false
        engine.runPending({ true }, { listOf(memory(versionValue = "v2")) }, request = { _, _ -> fail(); reply() }, apply = { _, changes ->
            assertEquals("v1", changes.single().expectedVersion)
            delivered = true
            // The controller, not the replay parser, decides whether the original version conflicts.
            throw IllegalStateException("controller_version_conflict")
        })
        assertTrue(delivered)
        assertEquals("apply_failed", q.load().single().error)
    }

    @Test fun mergeIsSingleProposalWithEverySourceVersion() {
        val engine = MemoryConsolidator(queue())
        val change = engine.parse(response(operation = "merge", targetId = "first", relatedIds = listOf("second")), task(),
            listOf(memory("first"), memory("second", versionValue = "second-v2"))).single()
        assertEquals("v1", change.expectedVersion)
        assertEquals(mapOf("second" to "second-v2"), change.relatedVersions)
    }

    @Test fun sensitiveSourceIsRedactedBeforePersistenceAndPrivateKeysAreFullyRemoved() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        val source = "Please remember password=not-a-real-password https://example.test/?token=fake-value " +
            "-----BEGIN PRIVATE KEY-----\nnot-a-real-private-key\n-----END PRIVATE KEY-----"
        engine.enqueue("task", "conversation", null, "provider", source, "Acknowledged", enabled = true)
        val retained = q.load().single().userText
        assertFalse(retained.contains("not-a-real-password"))
        assertFalse(retained.contains("fake-value"))
        assertFalse(retained.contains("not-a-real-private-key"))
    }

    @Test fun deletingConversationDropsUnprocessedSource() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        engine.forgetConversation("conversation")
        assertTrue(q.load().isEmpty())
    }

    @Test fun corruptQueueIsPreservedInsteadOfReplaced() = runBlocking {
        val directory = temporary.newFolder()
        val file = File(directory, "consolidation.json").apply { writeText("broken original") }
        val q = MemoryConsolidationQueue(directory)
        try { enqueue(MemoryConsolidator(q)); fail() } catch (failure: MemoryStorageException) { assertEquals(MemoryFailure.Corrupt, failure.failure) }
        assertEquals("broken original", file.readText())
    }
    @Test fun quotaCountsOnlyAttemptsMadeOnCurrentDay() = runBlocking {
        val q = queue()
        var time = 100L
        val engine = MemoryConsolidator(q) { time }
        enqueue(engine)
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> throw IllegalStateException() }, apply = { _, _ -> })
        time += 24 * 60 * 60 * 1000L
        engine.retry("task")
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> reply() }, apply = { _, _ -> })
        assertEquals(listOf(100L, time), q.load().single().attemptedAt)
        assertEquals(1, q.load().single().attemptedAt.count { it / (24 * 60 * 60 * 1000L) == 1L })
    }

    @Test fun failureUsageIsSavedWithoutExceptionDetails() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        engine.runPending({ true }, { emptyList() }, request = { _, _ ->
            throw MemoryConsolidationRequestException(320, 20, IllegalStateException("provider-secret"))
        }, apply = { _, _ -> fail() })
        assertEquals(320L, q.load().single().inputTokens)
        assertEquals(20L, q.load().single().outputTokens)
        assertEquals("request_failed", q.load().single().error)
    }

    @Test fun malformedReplyStillKeepsActualUsage() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> reply("not-json") }, apply = { _, _ -> fail() })
        assertEquals(120L, q.load().single().inputTokens)
        assertEquals("invalid_response", q.load().single().error)
    }

    @Test fun providerSwitchDuringRequestKeepsResultPendingForOriginalOwner() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        var ownerMatches = true
        engine.runPending({ true }, { emptyList() }, ownerMatches = { ownerMatches }, request = { _, _ ->
            ownerMatches = false
            reply()
        }, apply = { _, _ -> fail("Switched model cannot apply old task results") })
        assertEquals(MemoryConsolidationPhase.Ready, q.load().single().phase)
    }

    @Test fun preferenceCannotComeFromToolEvidenceWithoutExplicitUserStatement() {
        val engine = MemoryConsolidator(queue())
        val source = task().copy(userText = "Please inspect the project", evidence = listOf(quote))
        assertThrows(IllegalArgumentException::class.java) { engine.parse(response(), source, emptyList()) }
    }

    @Test fun runningAttemptIsRecoveredWithoutLosingAttemptCount() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        q.change { entries -> entries.map { it.copy(phase = MemoryConsolidationPhase.Running, attempts = 1, attemptedAt = listOf(100), lastAttemptAt = 100) } }
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> reply() }, apply = { _, _ -> })
        assertEquals(2, q.load().single().attempts)
        assertEquals(MemoryConsolidationPhase.Completed, q.load().single().phase)
    }

    @Test fun deletingConversationDuringRequestCannotRecreateSourceOrApplyProposal() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        engine.runPending({ true }, { emptyList() }, request = { _, _ ->
            engine.forgetConversation("conversation")
            reply()
        }, apply = { _, _ -> fail() })
        assertTrue(q.load().isEmpty())
    }

    @Test fun jsonCredentialFieldsAndAuthorizationHeadersAreRedacted() {
        val source = """{"api_key": "fake-json-value", "password":"fake-json-password"}
            Authorization: Basic fake-basic-header
        """.trimIndent()
        val clean = MemoryConsolidator.redact(source)
        assertFalse(clean.contains("fake-json-value"))
        assertFalse(clean.contains("fake-json-password"))
        assertFalse(clean.contains("fake-basic-header"))
        assertTrue(MemoryConsolidator.sensitive("https://example.test/?token=fake-query"))
    }

    @Test fun thirdNetworkAttemptCanRetryOnlyItsFailedApplyWithoutExtraRequest() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        repeat(2) {
            engine.runPending({ true }, { emptyList() }, request = { _, _ -> throw IllegalStateException() }, apply = { _, _ -> })
            assertTrue(engine.retry("task"))
        }
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> reply() }, apply = { _, _ -> throw IllegalStateException() })
        assertEquals(3, q.load().single().attempts)
        assertTrue(engine.retry("task"))
        engine.runPending({ true }, { emptyList() }, request = { _, _ -> fail("Apply retry cannot charge again"); reply() }, apply = { _, _ -> })
        assertEquals(MemoryConsolidationPhase.Completed, q.load().single().phase)
    }

    @Test fun stalePersistedResponseCanBeExplicitlyRegeneratedInsteadOfRebinding() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        engine.runPending({ true }, { listOf(memory()) }, request = { _, _ -> reply(response(operation = "update", targetId = "language")) },
            apply = { _, _ -> throw IllegalStateException("controller_version_conflict") })
        assertTrue(engine.retry("task", regenerate = true))
        assertNull(q.load().single().changesJson)
        engine.runPending({ true }, { listOf(memory(versionValue = "v2")) }, request = { _, _ -> reply(response(operation = "update", targetId = "language")) },
            apply = { _, changes -> assertEquals("v2", changes.single().expectedVersion) })
        assertEquals(MemoryConsolidationPhase.Completed, q.load().single().phase)
    }

    @Test fun shortExplicitChinesePreferenceUsesWholeStatementInsteadOfBeingRejected() {
        val engine = MemoryConsolidator(queue())
        val source = task().copy(userText = "请用中文")
        assertEquals(1, engine.parse(response("请用中文"), source, emptyList()).size)
        assertThrows(IllegalArgumentException::class.java) {
            engine.parse(response("中文"), source, emptyList())
        }
    }

    @Test fun restartAfterFirstAppliedChangeReplaysOriginalVersionsAndFinishesRemainingChanges() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        var library = listOf(memory("first"), memory("second"))
        val first = JSONObject(response(operation = "update", targetId = "first")).getJSONArray("changes").getJSONObject(0)
        val second = JSONObject(response(operation = "update", targetId = "second")).getJSONArray("changes").getJSONObject(0)
        val result = JSONObject().put("changes", JSONArray().put(first).put(second)).toString()
        var requests = 0
        val handled = mutableSetOf<String>()
        try {
            engine.runPending({ true }, { library }, request = { _, _ -> requests++; reply(result) }, apply = { _, changes ->
                val applied = changes.first()
                assertEquals("v1", applied.expectedVersion)
                library = library.map { if (it.id == applied.targetId) it.copy(version = "first-applied-v2") else it }
                handled += requireNotNull(applied.targetId)
                throw CancellationException("process_interrupted_between_changes")
            })
            fail("Simulated interruption must propagate")
        } catch (_: CancellationException) { }
        assertEquals(MemoryConsolidationPhase.Ready, q.load().single().phase)
        MemoryConsolidator(q).runPending({ true }, { library }, request = { _, _ -> requests++; fail("Replay must not repeat a request"); reply() },
            apply = { _, changes ->
                changes.forEach { change ->
                    assertEquals("v1", change.expectedVersion)
                    if (change.targetId !in handled) {
                        assertEquals(change.expectedVersion, library.single { it.id == change.targetId }.version)
                        handled += requireNotNull(change.targetId)
                    }
                }
            })
        assertEquals(setOf("first", "second"), handled)
        assertEquals(1, requests)
        assertEquals(MemoryConsolidationPhase.Completed, q.load().single().phase)
    }

    @Test fun restartAfterAppliedMergeStillReachesHandledProposalWhenTargetsNoLongerExist() = runBlocking {
        val q = queue()
        val engine = MemoryConsolidator(q)
        enqueue(engine)
        var library = listOf(memory("first"), memory("second", versionValue = "second-v2"))
        var mergeHandled = false
        try {
            engine.runPending({ true }, { library }, request = { _, _ -> reply(response(operation = "merge", targetId = "first", relatedIds = listOf("second"))) },
                apply = { _, _ ->
                    mergeHandled = true
                    library = emptyList() // Merged-away entries, followed by deletion of the retained target.
                    throw CancellationException("process_interrupted_before_queue_receipt")
                })
            fail()
        } catch (_: CancellationException) { }
        var reachedController = false
        MemoryConsolidator(q).runPending({ true }, { library }, request = { _, _ -> fail(); reply() }, apply = { _, changes ->
            assertTrue(mergeHandled)
            reachedController = true
            val saved = changes.single()
            assertEquals("first", saved.targetId)
            assertEquals("v1", saved.expectedVersion)
            assertEquals(listOf("second"), saved.relatedIds)
            assertEquals(mapOf("second" to "second-v2"), saved.relatedVersions)
        })
        assertTrue(reachedController)
        assertEquals(MemoryConsolidationPhase.Completed, q.load().single().phase)
    }

    @Test fun freshModelResponseCannotNameAnUnreadOrMissingMergeTarget() {
        val engine = MemoryConsolidator(queue())
        assertThrows(IllegalArgumentException::class.java) {
            engine.parse(response(operation = "merge", targetId = "first", relatedIds = listOf("second")), task(), listOf(memory("first")))
        }
    }

}
