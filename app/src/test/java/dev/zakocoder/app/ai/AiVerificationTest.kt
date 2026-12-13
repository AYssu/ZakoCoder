package dev.zakocoder.app.ai

import dev.zakocoder.app.ai.AiVerificationStatus.Failed
import dev.zakocoder.app.ai.AiVerificationStatus.Passed
import dev.zakocoder.app.ai.AiVerificationStatus.Unverified
import dev.zakocoder.app.editor.FileBaseline
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AiVerificationTest {
    @get:Rule val folder = TemporaryFolder()
    private val files = AiProjectFiles { folder.root }

    private fun event(id: String, target: String, tool: AiTool = AiTool.RunCommand, exit: Int? = 0,
        status: AiToolStatus = AiToolStatus.Succeeded, output: String = "", turn: Int = 2) =
        AiToolEvent(id, "call-$id", tool, tool.wire, "{}", "reason", target, status, output = output, exitCode = exit, turn = turn)

    private fun state(vararg events: AiToolEvent) = AiState(projectId = "p", turn = 2, events = events.toList(),
        timeline = events.map { AiEntry(it.id, toolId = it.id, turn = it.turn) })

    @Test fun perTurnEvidenceIncludesObservedPathsOnceCommandsAgentsAndWallTime() {
        val baseline = FileBaseline("p", "a.txt", "updated", "digest", false)
        val input = state(event("old", "generate", turn = 1), event("old-test", "pytest", turn = 1),
            event("save", "a.txt", AiTool.WriteFile, null),
            event("generate", "generate"), event("build", "./gradlew --no-daemon :app:assembleDebug"),
            event("test", "./gradlew :app:testDebugUnitTest", exit = 1, status = AiToolStatus.Failed))
            .copy(changes = listOf(AiChange("a.txt", null, baseline, 2), AiChange("elsewhere", null, baseline.copy(projectId = "q"), 2)),
                commandChanges = listOf(AiCommandChange("old:old", "old", null, "before"), AiCommandChange("generate:b.txt", "b.txt", null, "data")),
                turnTimings = listOf(AiTurnTiming(1, 1, 2), AiTurnTiming(2, 200, 1200)),
                agentRecords = listOf(AiAgentRecord("a", "p", 2, "scout", "lookup", status = "completed"),
                    AiAgentRecord("b", "p", 2, "worker", "edit", status = "failed"), AiAgentRecord("c", "p", 1, "scout", "old")))
        val summary = aiVerification(input)
        assertEquals(1000L, summary.durationMillis)
        assertEquals(listOf("a.txt", "b.txt"), summary.changedPaths)
        assertEquals(2, summary.agents)
        assertEquals(1, summary.completedAgents)
        assertEquals(listOf(0, 0, 1), summary.commands.map { it.exitCode })
        assertEquals(Passed, summary.build)
        assertEquals(Failed, summary.tests)
        assertEquals(Unverified, summary.device)
        assertEquals(1, summary.failedTools)
        assertEquals(Passed, aiVerification(input, 1).tests)
    }

    @Test fun modelClaimsEchoLogsAndShellCompositionAreNotCheckResults() {
        val commands = listOf("echo pytest", "printf test", "pytest || true", "npm test | cat", "echo ok\n./gradlew test",
            "./gradlew test --dry-run", "go test ./... && true", "npm run test -- --help", "python -m pytest --collect-only")
        val input = state(*commands.mapIndexed { i, value -> event(i.toString(), value, output = "all tests passed") }.toTypedArray())
        val summary = aiVerification(input.copy(timeline = input.timeline + AiEntry("claim", "编译和测试全部通过", role = AiRole.Assistant, turn = 2)))
        assertTrue(summary.commands.all { it.kind == AiVerificationKind.Other && it.status == Unverified })
        assertEquals(Unverified, summary.tests)
        assertEquals(Unverified, summary.build)
        assertEquals(Unverified, aiVerification(state(event("log", "pytest", AiTool.ReadCommandLog))).tests)
        assertFalse(aiVerification(AiState()).hasEvidence)
    }

    @Test fun incompleteSkippedOrDeniedCommandsNeverReceivePassingStatus() {
        for (test in listOf(event("missing", "pytest", exit = null), event("denied", "pytest", status = AiToolStatus.Denied),
            event("skipped", "./gradlew test", output = "> Task :app:test NO-SOURCE"),
            event("stub", "npm test", output = "> project@1.0 test\n> echo all checks passed"),
            event("none", "go test ./...", output = "?  package [no test files]"))) {
            assertEquals(test.id, Unverified, aiVerification(state(test)).tests)
        }
        assertEquals(Failed, aiVerification(state(event("nonzero", "npm test", exit = 12))).tests)
        assertNull(aiVerification(state().copy(turnTimings = listOf(AiTurnTiming(2, 200, 1)))).durationMillis)
    }

    @Test fun mixedPackageReportsKeepPositiveEvidenceButChangesDuringChecksInvalidateIt() {
        val test = event("go", "go test ./...", output = "? utils [no test files]\nok  server  0.124s")
        assertEquals(Passed, aiVerification(state(test)).tests)
        val drift = state(test).copy(commandChanges = listOf(AiCommandChange("go:source.go", "source.go", "a", "b")))
        assertEquals(Unverified, aiVerification(drift).tests)
    }

    @Test fun importedOrUnlinkedReceiptsAreNotLocalValidation() {
        val local = state(event("task", "cargo test"))
        val unlinked = local.copy(timeline = emptyList())
        assertEquals(Unverified, aiVerification(unlinked).tests)
        val imported = AiConversationTransfer.importedState(AiConversationTransfer.fromState(local, "task"), "p")
        assertEquals(Unverified, aiVerification(imported).tests)
        assertTrue(aiVerification(imported).limited)
    }

    @Test fun retriesReplaceOnlyTheirOwnFailureAndLaterWritesInvalidateEarlierChecks() {
        val first = event("a", "python3 -m pytest", exit = 1, status = AiToolStatus.Failed)
        val other = event("b", "go test ./...")
        val retry = event("c", "python3 -m pytest")
        assertEquals(Failed, aiVerification(state(first, other)).tests)
        assertEquals(Passed, aiVerification(state(first, other, retry)).tests)
        val stale = aiVerification(state(first, retry, event("d", "a.py", AiTool.EditFile, null)))
        assertEquals(Unverified, stale.tests)
        assertEquals(2, stale.commands.size)
        val generated = state(retry, event("e", "make generate")).copy(commandChanges = listOf(AiCommandChange("e:a", "a", "old", "new")))
        assertEquals(Unverified, aiVerification(generated).tests)
    }

    @Test fun deviceObservationRequiresAssertionReceiptOrActualDeviceTestCommand() {
        fun screen(action: String, result: String) = aiVerification(state(event("screen", action, AiTool.AndroidTest, null, output = result))).device
        assertEquals(Unverified, screen("click", """{"verified":true}"""))
        assertEquals(Unverified, screen("assert_text", "verified"))
        assertEquals(Passed, screen("assert_text", """{"assertion":"passed","verified":true}"""))
        assertEquals(Failed, screen("wait_until", """{"verified":false,"timed_out":true}"""))
        assertEquals(Passed, aiVerification(state(event("android", "./gradlew :app:connectedDebugAndroidTest"))).device)
        assertEquals(Unverified, aiVerification(state(event("shell", "echo ok", AiTool.DeviceShell))).device)
    }

    @Test fun rootMarkersYieldOnlyFixedCommandsNeverProjectStrings() = runBlocking {
        folder.newFile("gradlew")
        folder.newFile("settings.gradle.kts")
        File(folder.newFolder("app", "src", "main"), "AndroidManifest.xml").createNewFile()
        File(folder.root, "app/build.gradle.kts").createNewFile()
        folder.newFile("package.json").writeText("""{"scripts":{"test":"vitest run; echo UNTRUSTED","build":"vite build"}}""")
        folder.newFile("pyproject.toml").writeText("[tool.pytest.ini_options]")
        folder.newFile("go.mod")
        folder.newFile("Cargo.toml")
        val suggested = suggestVerification(files, "p")
        assertEquals(listOf("./gradlew --no-daemon :app:assembleDebug", "./gradlew --no-daemon :app:testDebugUnitTest",
            "npm run build", "npm test", "python3 -m pytest", "go test ./...", "cargo test"), suggested)
        assertTrue(suggested.none { verificationKind(it) == AiVerificationKind.Other })
    }

    @Test fun skipsSymlinksMalformedManifestsAndPlaceholderScripts() = runBlocking {
        val manifest = folder.newFile("package.json").apply { writeText("not JSON") }
        Files.createSymbolicLink(File(folder.root, "go.mod").toPath(), manifest.toPath())
        assertTrue(suggestVerification(files, "p").isEmpty())
        manifest.writeText("""{"scripts":{"build":false,"test":"echo not configured"}}""")
        assertTrue(suggestVerification(files, "p").isEmpty())
    }
}
