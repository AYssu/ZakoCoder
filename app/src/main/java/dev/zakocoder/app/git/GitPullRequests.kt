package dev.zakocoder.app.git

import dev.zakocoder.app.R
import dev.zakocoder.app.runtime.CommandResult
import dev.zakocoder.app.workflow.shellArgument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal data class PullRequestResult(val rows: List<PullRequestRow> = emptyList(), val notice: Int? = null)
internal data class PullRequestRow(val title: String, val url: String, val state: Int, val updated: Long, val checks: List<PullCheck>)
internal data class PullCheck(val name: String, val status: Int, val url: String?)

/** An explicit read in the Ubuntu guest. gh owns its login; never pass Git's HTTPS credentials. */
internal suspend fun queryPullRequests(remote: String, branch: String, run: suspend (String) -> CommandResult): PullRequestResult {
    val links = gitPullRequestLinks(remote, branch) ?: return PullRequestResult(notice = R.string.git_pr_unavailable)
    val repo = links.list.removePrefix("https://github.com/").removeSuffix("/pulls")
    val command = "command -v gh >/dev/null 2>&1 || exit 127\n" +
        "GH_PROMPT_DISABLED=1 GH_NO_UPDATE_NOTIFIER=1 GH_PAGER=cat NO_COLOR=1 gh pr list " +
        "--repo ${shellArgument("github.com/$repo")} --head ${shellArgument(branch)} --state all --limit 10 " +
        "--json number,title,state,isDraft,updatedAt,headRefName,isCrossRepository,headRepository,headRepositoryOwner,statusCheckRollup"
    return try {
        val result = withTimeoutOrNull(25000L) { run(command) } ?: return PullRequestResult(notice = R.string.git_pr_timeout)
        val problem = when {
            result.exitCode == 127 -> R.string.git_pr_missing
            result.exitCode == 0 -> null
            result.exitCode == 4 || result.output.contains("gh auth login", true) || result.output.contains("HTTP 401") -> R.string.git_pr_login
            result.output.contains("rate limit", true) -> R.string.git_pr_limited
            else -> R.string.git_pr_unavailable
        }
        if (problem != null) PullRequestResult(notice = problem)
        else withContext(Dispatchers.Default) { decodePullRequests(repo, branch, result.output) }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { PullRequestResult(notice = R.string.git_pr_unavailable) }
}

private fun decodePullRequests(repo: String, branch: String, json: String): PullRequestResult {
    require(json.length < 100000)
    val array = JSONArray(json)
    val rows = buildList {
        for (i in 0 until array.length()) {
            val pr = array.getJSONObject(i)
            if (pr.getString("headRefName") != branch || pr.getBoolean("isCrossRepository")) continue
            val source = pr.getJSONObject("headRepositoryOwner").getString("login") + "/" + pr.getJSONObject("headRepository").getString("name")
            if (!source.equals(repo, true)) continue
            val number = pr.getInt("number"); require(number > 0)
            val state = when (pr.getString("state")) {
                "OPEN" -> if (pr.getBoolean("isDraft")) R.string.git_pr_draft else R.string.git_pr_open
                "MERGED" -> R.string.git_pr_merged
                "CLOSED" -> R.string.git_pr_closed
                else -> R.string.git_pr_unknown
            }
            val checks = pr.optJSONArray("statusCheckRollup")
            val url = "https://github.com/$repo/pull/$number"
            add(PullRequestRow("#$number  " + pr.getString("title").take(180), url, state, Instant.parse(pr.getString("updatedAt")).toEpochMilli(),
                if (checks == null) listOf(PullCheck("CI", R.string.git_pr_unknown, null)) else latestChecks(checks, repo, url)))
        }
    }
    return PullRequestResult(rows.sortedByDescending { it.updated }, when {
        array.length() == 10 -> R.string.git_pr_partial
        rows.isEmpty() -> R.string.git_pr_empty
        else -> null
    })
}

private fun latestChecks(checks: JSONArray, repo: String, prUrl: String): List<PullCheck> {
    // GitHub may include both cancelled and replacement runs for a single workflow/check.
    val latest = linkedMapOf<Pair<String, String>, Pair<String, JSONObject>>()
    repeat(checks.length()) { i ->
        val check = checks.getJSONObject(i)
        val key = check.optString("workflowName") to check.optString("name", check.optString("context", "CI"))
        val time = check.optString("startedAt", check.optString("createdAt"))
        if (time >= latest[key]?.first.orEmpty()) latest[key] = time to check
    }
    return latest.map { (key, value) ->
        val check = value.second
        val phase = check.optString("status", check.optString("state"))
        val status = if (phase == "COMPLETED") check.optString("conclusion") else phase
        val label = when (status) {
            "SUCCESS" -> R.string.git_pr_pass
            "FAILURE", "ERROR", "TIMED_OUT", "ACTION_REQUIRED", "STARTUP_FAILURE" -> R.string.git_pr_fail
            "CANCELLED" -> R.string.git_pr_cancelled
            "PENDING", "QUEUED", "WAITING", "REQUESTED" -> R.string.git_pr_queue
            "IN_PROGRESS" -> R.string.git_pr_running
            "SKIPPED", "NEUTRAL" -> R.string.git_pr_skipped
            else -> R.string.git_pr_unknown
        }
        val target = check.optString("detailsUrl", check.optString("targetUrl"))
        val link = if (label != R.string.git_pr_fail) null else {
            val path = target.removePrefix("https://github.com/$repo/")
            if (path != target && actionPath.matches(path)) target else "$prUrl/checks"
        }
        PullCheck(key.second.take(100), label, link)
    }.sortedByDescending { it.status == R.string.git_pr_fail }
}

private val actionPath = Regex("actions/runs/[0-9]+(?:/job/[0-9]+)?")
