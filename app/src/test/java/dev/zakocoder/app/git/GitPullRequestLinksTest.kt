package dev.zakocoder.app.git

import java.net.URI
import java.net.URLDecoder
import org.junit.Assert.*
import org.junit.Test

class GitPullRequestLinksTest {
    private val base = "https://github.com/Team-1/Code_Kit.v2"
    private val expected = GitPullRequestLinks("$base/pulls", "$base/compare/feat/app?expand=1",
        "$base/pulls?q=is%3Apr%20head%3Afeat%2Fapp")

    @Test fun canonicalWebLinksForSupportedRemoteSpellings() {
        for (url in listOf(base, "$base/", "$base.git", "$base.git/", "https://GITHUB.COM:443/Team-1/Code_Kit.v2.git",
            "ssh://git@github.com/Team-1/Code_Kit.v2.git", "ssh://github.com/Team-1/Code_Kit.v2",
            "ssh://git@github.com:22/Team-1/Code_Kit.v2.git", "git@github.com:Team-1/Code_Kit.v2.git")) {
            assertEquals(url, expected, gitPullRequestLinks(url, "feat/app"))
        }
        assertEquals("https://github.com/a/.github/pulls", gitPullRequestLinks("https://github.com/a/.github.git", "trunk")?.list)
    }

    @Test fun refIsOneLiteralHeadFilterAndCannotAddCompareArguments() {
        for (branch in listOf("feat/中文-📦", "fix/#22", "feat/a+b%2F&expand=0", "bug/a=b#fragment", "a/b/c")) {
            val links = requireNotNull(gitPullRequestLinks(base, branch))
            val compare = URI(links.create)
            assertEquals("/Team-1/Code_Kit.v2/compare/$branch", compare.path)
            assertEquals("expand=1", compare.rawQuery)
            assertNull(compare.rawFragment)
            val filter = URI(links.current)
            assertEquals("/Team-1/Code_Kit.v2/pulls", filter.path)
            assertFalse(filter.rawQuery.contains('&'))
            assertEquals("q=is:pr head:$branch", URLDecoder.decode(filter.rawQuery, "UTF-8"))
            assertNull(filter.rawFragment)
        }
    }

    @Test fun onlyExactHostSchemeUserAndUnambiguousStandardPortsAreAccepted() {
        val rejected = listOf("http://github.com", "git://github.com", "https://gitlab.com", "https://github.com.example.org",
            "https://example.github.com", "https://github.com.", "https://github.com:", "https://github.com:8443",
            "https://github.com:0443", "https://github.com:22", "https://github.com:0", "https://github.com:65536",
            "https://git@github.com", "https://@github.com", "https://user:password@github.com", "https://github.com@host.invalid",
            "ssh://git@github.com:443", "ssh://git@github.com:022", "ssh://git:secret@github.com", "ssh://other@github.com",
            "ssh://g%69t@github.com", "git@github.com:22", "git@github.com.evil:", "https://github.com%2F.example.com")
        for (authority in rejected) assertNull(authority, gitPullRequestLinks("$authority/a/b.git", "main"))
    }

    @Test fun repositoryPathIsNeitherDecodedNorReinterpretedAsAnotherRoute() {
        val invalid = listOf("", "https://github.com", "$base?token=value", "$base#anchor", "$base?", "$base#",
            "$base/pulls", "$base//", " $base", "$base\n", "git@github.com:/a/b", "git@github.com:a/b?x=1",
            "git@github.com:a/b#fragment", "other@github.com:a/b", "git@github.com:a/b/extra") +
            listOf("a", "a/", "/a/b", "a//b", "a/.", "a/..", "../a", "a/%2e%2e", "a/other%2frepo", "a/repo%23fragment",
                "a/repo@host", "a/.git", "a/.git.git", "a/-/b", "a/a b", "a/中文", "a/\uD800", "-org/b", "org-/b", "a--b/c",
                "x".repeat(40) + "/repo", "owner/" + "x".repeat(101)).map { "https://github.com/$it" }
        for (url in invalid) assertNull(url, gitPullRequestLinks(url, "main"))
    }

    @Test fun invalidOrAmbiguousRefsDoNotOfferTheWrongComparison() {
        for (branch in listOf("", "HEAD", "(detached)", "@", "-main", "refs:other", "main..other", "a@{1}", "a~2",
            "a^", "/a", "a/", "a//b", "a/../b", "a/.hidden", "a/b.lock", "branch?foo=1", "a\\b", "a\nb",
            "a b", "a\"b", "\uD800", "a".repeat(201))) assertNull(branch, gitPullRequestLinks(base, branch))
    }

    @Test fun usesRemoteDestinationInsteadOfGuessingDefaultBranch() {
        val state = GitState(branch = "feature/local", upstream = "origin/feat/app")
        assertEquals(expected, gitPullRequestLinks(base, state.destinationBranch("origin")))
        val other = requireNotNull(gitPullRequestLinks(base, state.destinationBranch("upstream")))
        assertEquals("$base/compare/feature/local?expand=1", other.create)
    }
}
