package dev.zakocoder.app.ai

import dev.zakocoder.app.editor.EditorFileException
import dev.zakocoder.app.memory.MemoryPolicy
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

internal enum class AiVerificationStatus { Passed, Failed, Unverified }
internal enum class AiVerificationKind { Build, Test, Device, Other }

internal data class AiVerificationCommand(
    val eventId: String,
    val command: String,
    val exitCode: Int?,
    val status: AiVerificationStatus,
    val kind: AiVerificationKind,
)

/** Retained evidence for one turn, never a certification of the current workspace or of model text. */
internal data class AiVerification(
    val durationMillis: Long?,
    val changedPaths: List<String>,
    val agents: Int,
    val completedAgents: Int,
    val commands: List<AiVerificationCommand>,
    val build: AiVerificationStatus,
    val tests: AiVerificationStatus,
    val device: AiVerificationStatus,
    val limited: Boolean,
    val failedTools: Int,
) {
    val hasEvidence get() = changedPaths.isNotEmpty() || commands.isNotEmpty() || agents > 0 || failedTools > 0
}

internal fun aiVerification(state: AiState, turn: Int = state.turn): AiVerification {
    // Local execution binds each event to a timeline row with the same ID. Conversation import
    // deliberately remaps the two IDs independently. Never promote imported receipts or orphans.
    val linked = state.timeline.filter { turn > 0 && it.turn == turn && it.id == it.toolId }.mapTo(hashSetOf()) { it.id }
    val events = state.events.filter { it.turn == turn && it.id in linked && it.tool?.wire == it.name }
    val eventIds = events.mapTo(hashSetOf()) { it.id }
    val agents = state.agentRecords.filter { it.turn == turn }
    val timing = state.turnTimings.lastOrNull { it.turn == turn }
    val elapsed = timing?.finished?.let { end -> if (timing.started in 0..end) end - timing.started else null }
    val paths = state.changes.filter { it.turn == turn && it.after.projectId == state.projectId && it.before?.digest != it.after.digest }.mapTo(linkedSetOf()) { it.path }
    val observations = state.commandChanges.groupBy { it.id.substringBefore(':') }
    val commands = mutableListOf<AiVerificationCommand>()
    val latest = mutableMapOf<Pair<AiTool, String>, Pair<AiVerificationKind, AiVerificationStatus>>()
    for (event in events) {
        val tool = event.tool ?: continue
        if (tool in FILE_WRITES && event.status == AiToolStatus.Succeeded) {
            if (tool != AiTool.MakeDirectory && event.target.isNotBlank()) paths += event.target
            latest.clear()
        }
        val changes = if (tool == AiTool.RunCommand) observations[event.id].orEmpty().filter { it.before != it.after } else emptyList()
        if (changes.isNotEmpty()) {
            paths += changes.map { it.path }
            latest.clear()
        }
        val kind = when (tool) {
            AiTool.RunCommand -> verificationKind(event.target)
            AiTool.DeviceShell -> AiVerificationKind.Other
            AiTool.AndroidTest -> if (event.target in ASSERTIONS) AiVerificationKind.Device else continue
            else -> continue
        }
        val result = verificationOutcome(event, kind, changes.isNotEmpty())
        val target = event.target
        val display = if (MemoryPolicy.containsSensitive(target)) "[REDACTED]" else AiLogRedactor("").clean(target).take(200)
        commands += AiVerificationCommand(event.id, display, event.exitCode, result, kind)
        // Only an actual retry of the same command can supersede its earlier failure. Separate
        // screen assertions must each succeed: the action name alone does not identify a retry.
        val key = if (tool == AiTool.AndroidTest) event.id else target.trim()
        latest[tool to key] = kind to result
    }
    fun status(kind: AiVerificationKind): AiVerificationStatus {
        val rows = latest.values.filter { it.first == kind }
        return when {
            rows.any { it.second == AiVerificationStatus.Failed } -> AiVerificationStatus.Failed
            rows.isNotEmpty() && rows.all { it.second == AiVerificationStatus.Passed } -> AiVerificationStatus.Passed
            else -> AiVerificationStatus.Unverified
        }
    }
    return AiVerification(elapsed, paths.toList(), agents.size, agents.count { it.status == "completed" && it.errors == 0 },
        commands, status(AiVerificationKind.Build), status(AiVerificationKind.Test), status(AiVerificationKind.Device),
        state.historyTrimmed || state.commandReviewLimited || state.timeline.any { it.turn == turn && it.toolId != null && it.id !in eventIds },
        events.count { it.status == AiToolStatus.Failed || it.exitCode?.let { code -> code != 0 } == true })
}

private val FILE_WRITES = setOf(AiTool.WriteFile, AiTool.EditFile, AiTool.MakeDirectory)
private val ASSERTIONS = setOf("assert_text", "wait_until")
private val SAFE_COMMAND = Regex("""[A-Za-z0-9_./: \t-]{1,1024}""")
private val GRADLE_FLAGS = setOf("--no-daemon", "--offline", "--stacktrace", "--quiet", "-q", "--rerun-tasks")
private val GRADLE_BUILD = Regex("(?:assemble|bundle|compile)(?:[A-Z][A-Za-z0-9]*)?|build")
private val GRADLE_TEST = Regex("test(?:[A-Z][A-Za-z0-9]*UnitTest)?")
private val GRADLE_DEVICE = Regex("connected(?:[A-Z][A-Za-z0-9]*)?AndroidTest")
private val NODE_RUN = Regex("""(?:npm|pnpm|yarn) (?:run )?(build|test)""")
private val PYTHON_TEST = Regex("""(?:(?:python3? -m )?pytest|python3? -m unittest(?: discover)?)(?: (?:-[qvx]+|[a-zA-Z0-9_./][a-zA-Z0-9_./:-]*))*""")
private val GO_TEST = Regex("""go test(?: (?:-v|-race|[a-zA-Z0-9_./][a-zA-Z0-9_./-]*))*""")
private val WHITESPACE = Regex("[ \t]+")

/** Conservative, standalone command recognition. No shell parsing, control flow, dry runs or help. */
internal fun verificationKind(command: String): AiVerificationKind {
    if (!SAFE_COMMAND.matches(command)) return AiVerificationKind.Other
    val normalized = command.trim().replace(WHITESPACE, " ")
    val words = normalized.split(' ')
    if (words.first() in listOf("gradle", "./gradlew")) {
        val task = words.drop(1).filterNot { it in GRADLE_FLAGS }.singleOrNull()?.substringAfterLast(':')
            ?: return AiVerificationKind.Other
        return when {
            GRADLE_DEVICE.matches(task) -> AiVerificationKind.Device
            GRADLE_TEST.matches(task) -> AiVerificationKind.Test
            GRADLE_BUILD.matches(task) -> AiVerificationKind.Build
            else -> AiVerificationKind.Other
        }
    }
    return when {
        NODE_RUN.matches(normalized) -> if (words.last() == "test") AiVerificationKind.Test else AiVerificationKind.Build
        PYTHON_TEST.matches(normalized) || GO_TEST.matches(normalized) -> AiVerificationKind.Test
        normalized in listOf("cargo test", "cargo test --workspace", "flutter test", "dart test", "./mvnw test", "mvn test", "node --test") -> AiVerificationKind.Test
        normalized in listOf("cargo build", "cargo check", "go build", "go build ./...", "flutter build apk", "./mvnw compile", "mvn compile") -> AiVerificationKind.Build
        else -> AiVerificationKind.Other
    }
}

private fun verificationOutcome(event: AiToolEvent, kind: AiVerificationKind, changedDuringRun: Boolean): AiVerificationStatus {
    if (event.status == AiToolStatus.Failed) return AiVerificationStatus.Failed
    if (event.status != AiToolStatus.Succeeded) return AiVerificationStatus.Unverified
    if (event.tool == AiTool.AndroidTest) {
        val receipt = try { JSONObject(event.output) } catch (_: JSONException) { return AiVerificationStatus.Unverified }
        return when {
            receipt.optBoolean("timed_out") -> AiVerificationStatus.Failed
            receipt.opt("verified") != true -> AiVerificationStatus.Unverified
            event.target == "assert_text" && receipt.opt("assertion") == "passed" -> AiVerificationStatus.Passed
            event.target == "wait_until" && receipt.opt("condition") == "text_visible" -> AiVerificationStatus.Passed
            else -> AiVerificationStatus.Unverified
        }
    }
    return when {
        event.exitCode == null -> AiVerificationStatus.Unverified
        event.exitCode != 0 -> AiVerificationStatus.Failed
        kind == AiVerificationKind.Other || changedDuringRun -> AiVerificationStatus.Unverified
        NO_CHECK.containsMatchIn(event.output) -> AiVerificationStatus.Unverified
        EMPTY_SUITE.containsMatchIn(event.output) && !POSITIVE_COUNT.containsMatchIn(event.output) -> AiVerificationStatus.Unverified
        else -> AiVerificationStatus.Passed
    }
}

private val NO_CHECK = Regex(
    """(?:\b(?:test\w*|connected\w*) (?:NO-SOURCE|SKIPPED)\b|\bno tests (?:ran|found|to run)|^>\s*(?:echo|printf|true)(?:\s|$))""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
)

// Multi-package runs (Go, Cargo, Maven) often combine empty packages and real test suites.
private val EMPTY_SUITE = Regex("""(?:\bRan 0 tests|\bTests run: 0\b|\[no test files]|\b(?:running|passed) 0 tests)""", RegexOption.IGNORE_CASE)
private val POSITIVE_COUNT = Regex("""(?:\b[1-9][0-9]* passed|\bTests run: [1-9]|^ok\s+\S+\s+(?:[0-9.]+s|\(cached\)))""", RegexOption.MULTILINE)

/** Only fixed suggestions for the workspace root. Scripts, manifest strings and paths are never
 * interpolated. These still execute project code, so callers must use ordinary guest authorization. */
internal suspend fun suggestVerification(files: AiProjectFiles, projectId: String): List<String> = withContext(Dispatchers.IO) {
    fun file(path: String): java.io.File? {
        ensureActive()
        return try { files.resolve(projectId, path) }
        catch (_: AiFileFailure) { null }
        catch (_: IOException) { null }
        catch (_: SecurityException) { null }
    }
    fun exists(path: String) = file(path)?.isFile == true
    fun text(path: String): String? {
        if (file(path)?.let { it.isFile && it.length() <= 128 * 1024 } != true) return null
        return try { files.read(projectId, path).text }
        catch (_: AiFileFailure) { null }
        catch (_: EditorFileException) { null }
        catch (_: IOException) { null }
        catch (_: SecurityException) { null }
    }
    buildList {
        if (listOf("settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts").any(::exists)) {
            val gradle = if (exists("gradlew")) "./gradlew --no-daemon" else "gradle --no-daemon"
            if (exists("app/src/main/AndroidManifest.xml") && (exists("app/build.gradle") || exists("app/build.gradle.kts"))) {
                add("$gradle :app:assembleDebug")
                add("$gradle :app:testDebugUnitTest")
            } else {
                add("$gradle assemble")
                add("$gradle test")
            }
        }
        if (exists("pom.xml")) add(if (exists("mvnw")) "./mvnw test" else "mvn test")
        val scripts = text("package.json")?.let {
            try { JSONObject(it).optJSONObject("scripts") } catch (_: JSONException) { null }
        }
        fun hasScript(name: String): Boolean {
            val value = (scripts?.opt(name) as? String)?.trim().orEmpty()
            return value.isNotEmpty() && value.takeWhile { !it.isWhitespace() } !in setOf("echo", "true", "printf", ":")
        }
        if (hasScript("build")) add("npm run build")
        if (hasScript("test")) add("npm test")
        if (exists("pytest.ini") || text("pyproject.toml")?.contains("[tool.pytest") == true ||
            (file("tests")?.isDirectory == true && listOf("pyproject.toml", "setup.py", "setup.cfg", "requirements.txt").any(::exists))) {
            add("python3 -m pytest")
        }
        if (exists("go.mod")) add("go test ./...")
        if (exists("Cargo.toml")) add("cargo test")
        if (exists("pubspec.yaml") && file("test")?.isDirectory == true) {
            add(if (text("pubspec.yaml")?.contains("sdk: flutter") == true) "flutter test" else "dart test")
        }
    }
}
