package dev.zakocoder.app.git

import dev.zakocoder.app.R
import dev.zakocoder.app.runtime.CommandResult
import dev.zakocoder.app.runtime.ToolBundles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitPullRequestsTest {
    private val remote = "https://github.com/example/demo.git"
    private fun pr(number: Int, branch: String = "feature", state: String = "OPEN") = JSONObject()
        .put("number", number).put("title", "Improve editor").put("state", state).put("isDraft", number == 2)
        .put("updatedAt", "2026-10-01T00:00:00Z").put("headRefName", branch).put("isCrossRepository", false)
        .put("headRepositoryOwner", JSONObject().put("login", "Example")).put("headRepository", JSONObject().put("name", "demo"))
        .put("statusCheckRollup", JSONArray())

    @Test fun filtersByExactRepositoryAndBranchAndDoesNotMixOldChecks() = runBlocking {
        val link = "https://github.com/example/demo/actions/runs/24/job/33"
        val checks = JSONArray().put(JSONObject().put("name", "tests").put("status", "COMPLETED").put("conclusion", "SUCCESS").put("startedAt", "2026-11-30T15:00:00Z"))
            .put(JSONObject().put("name", "tests").put("status", "COMPLETED").put("conclusion", "CANCELLED").put("startedAt", "2026-11-30T10:00:00Z"))
            .put(JSONObject().put("name", "build").put("status", "COMPLETED").put("conclusion", "FAILURE").put("detailsUrl", link))
            .put(JSONObject().put("context", "other").put("state", "FAILURE").put("targetUrl", "https://example.invalid/untrusted"))
            .put(JSONObject().put("name", "lint").put("status", "IN_PROGRESS"))
            .put(JSONObject().put("name", "queued").put("status", "QUEUED"))
        val json = JSONArray().put(pr(1).put("statusCheckRollup", checks)).put(pr(2)).put(pr(3,state="MERGED"))
            .put(pr(4,state="CLOSED")).put(pr(5).put("isCrossRepository", true)).put(pr(6,"other"))
            .put(pr(7).put("headRepositoryOwner", JSONObject().put("login", "Other")))
        val result = queryPullRequests(remote, "feature") { CommandResult(0, json.toString()) }
        assertNull(result.notice)
        assertEquals(listOf(R.string.git_pr_open, R.string.git_pr_draft, R.string.git_pr_merged, R.string.git_pr_closed), result.rows.map { it.state })
        val byName = result.rows.first().checks.associateBy { it.name }
        assertEquals(R.string.git_pr_pass, byName["tests"]?.status)
        assertEquals(R.string.git_pr_queue, byName["queued"]?.status)
        assertEquals(R.string.git_pr_running, byName["lint"]?.status)
        assertEquals(link, byName["build"]?.url)
        assertEquals("https://github.com/example/demo/pull/1/checks", byName["other"]?.url)
        assertTrue(result.rows[1].checks.isEmpty())
    }

    @Test fun reportsMissingCliAndLoginWithoutShowingProcessOutput() = runBlocking {
        for ((command, expected) in listOf(CommandResult(127, "") to R.string.git_pr_missing,
            CommandResult(4, "") to R.string.git_pr_login, CommandResult(1, "run gh auth login") to R.string.git_pr_login,
            CommandResult(1, "rate limit exceeded") to R.string.git_pr_limited,
            CommandResult(0, "[]") to R.string.git_pr_empty, CommandResult(0,"malformed") to R.string.git_pr_unavailable)) {
            assertEquals(expected, queryPullRequests(remote, "feature") { command }.notice)
        }
        assertEquals(setOf("gh", "ca-certificates"), ToolBundles.packages(setOf("gh"), emptyList()).toSet())
        assertEquals(R.string.git_pr_unavailable, queryPullRequests("https://example.invalid/other/project", "main") { fail(); error("not GitHub") }.notice)
        try { queryPullRequests(remote, "main") { throw CancellationException() }; fail() } catch (_: CancellationException) { }
    }

    @Test fun guestCommandReceivesOneLiteralBranchArgument() = runBlocking {
        val branch = "feature/it's-a-test"
        queryPullRequests(remote, branch) { script ->
            val process = ProcessBuilder("bash", "-c", "gh() { printf '%s\\n' \"\u0024@\"; }\n$script").start()
            val args = process.inputStream.bufferedReader().readLines()
            assertEquals(0, process.waitFor())
            assertEquals(listOf("pr", "list", "--repo", "github.com/example/demo", "--head", branch), args.take(6))
            CommandResult(0, "[]")
        }
        Unit
    }
}
