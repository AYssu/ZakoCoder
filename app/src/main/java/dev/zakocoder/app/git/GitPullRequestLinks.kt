package dev.zakocoder.app.git

import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder

internal data class GitPullRequestLinks(val list: String, val create: String, val current: String)

private val githubOwner = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?")
private val githubRepository = Regex("[A-Za-z0-9_.-]{1,100}")
private const val GITHUB_SCP_PREFIX = "git@github.com:"

/** Browser navigation only. No Git configuration, credentials, network access or PR creation. */
internal fun gitPullRequestLinks(remoteUrl: String, branch: String): GitPullRequestLinks? {
    if (remoteUrl.length !in 1..1000 || remoteUrl.any { it.code !in 33..126 }) return null
    // Normalize the exact GitHub scp spelling for parsing only. Do not broaden allowed Git transports.
    val url = if (remoteUrl.startsWith(GITHUB_SCP_PREFIX)) {
        "ssh://git@github.com/" + remoteUrl.removePrefix(GITHUB_SCP_PREFIX)
    } else remoteUrl
    val uri = try {
        gitBranchName(branch)
        URI(gitRemoteUrl(url))
    } catch (_: IllegalArgumentException) { return null }
    catch (_: URISyntaxException) { return null }

    // Match raw authority too: URI.port == -1 also accepts a trailing ':' and userInfo decodes '%'.
    if (!uri.host.equals("github.com", ignoreCase = true)) return null
    val expected = when (uri.scheme) {
        "https" -> "github.com"
        "ssh" -> when (uri.rawUserInfo) {
            null -> "github.com"
            "git" -> "git@github.com"
            else -> return null
        }
        else -> return null
    }
    val port = if (uri.scheme == "https") 443 else 22
    if (!uri.rawAuthority.equals(expected, true) && !uri.rawAuthority.equals("$expected:$port", true)) return null
    val parts = uri.rawPath.removeSuffix("/").split('/')
    if (parts.size != 3 || parts.first().isNotEmpty()) return null
    val owner = parts[1]
    val repository = parts[2].removeSuffix(".git")
    if (!githubOwner.matches(owner) || "--" in owner || !githubRepository.matches(repository) ||
        repository == "." || repository.endsWith('.') || repository.equals(".git", true)) return null

    // Quotes can change GitHub qualifier semantics even after URL decoding. Avoid detached heads
    // and lossy UTF-8 conversion; percent and hash characters in valid refs remain literal data.
    if (branch == "HEAD" || branch == "(detached)" || '"' in branch || !Charsets.UTF_8.newEncoder().canEncode(branch)) return null
    val base = "https://github.com/$owner/$repository"
    val head = URLEncoder.encode(branch, "UTF-8")
    return GitPullRequestLinks(
        list = "$base/pulls",
        create = "$base/compare/${head.replace("%2F", "/")}?expand=1",
        current = "$base/pulls?q=is%3Apr%20head%3A$head",
    )
}
