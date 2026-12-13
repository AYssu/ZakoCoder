package dev.zakocoder.app.ai

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceSymbolIndexTest {
    @get:Rule val folder = TemporaryFolder()
    private val index = WorkspaceSymbolIndex { folder.root }
    private fun JSONObject.rows() = getJSONArray("matches").let { array -> List(array.length()) { array.getJSONObject(it) } }
    private suspend fun search(query: String, limit: Int = 24) = JSONObject(index.query("p", query, limit))

    @Test fun matchesDefinitionsBeforeUsesAndExposesIncomingAndOutgoingCandidates() = runBlocking {
        folder.newFile("Client.kt").writeText("""
            import api.Transport
            class Client {
                fun fetch() {
                    transport.send()
                }
            }
        """.trimIndent())
        folder.newFile("Transport.kt").writeText("fun send() = buffer.flush()")
        val rows = search("SEND").rows()
        assertEquals("function", rows.first().getString("kind"))
        assertEquals("Transport.kt", rows.first().getString("path"))
        val use = rows.single { it.optString("caller") == "fetch" }
        assertEquals(4, use.getInt("line"))
        assertEquals("send", use.getString("name"))
        assertTrue(rows.any { it.optString("caller") == "send" && it.getString("name") == "flush" })
        assertEquals("dependency", search("api.Transport").rows().single().getString("kind"))
        assertTrue(search("Client.kt").rows().any { it.getString("kind") == "class" && it.getInt("line") == 2 })
    }

    @Test fun sameSizeEditWithRestoredMtimeRenameAndRemovalDropStaleSymbols() = runBlocking {
        val one = folder.newFile("one.py").apply { writeText("def alpha(): pass") }
        val two = folder.newFile("two.py").apply { writeText("def other(): pass") }
        val modified = Files.getLastModifiedTime(one.toPath())
        assertEquals(2, search("").getInt("indexed"))
        assertEquals(2, search("other").getInt("reused"))
        one.writeText("def bravo(): pass")
        Files.setLastModifiedTime(one.toPath(), modified)
        val updated = search("alpha")
        assertTrue(updated.rows().isEmpty())
        assertEquals(1, updated.getInt("reused"))
        Files.move(one.toPath(), File(folder.root, "moved.py").toPath())
        assertTrue(two.delete())
        assertEquals("moved.py", search("bravo").rows().single().getString("path"))
        assertTrue(search("other").rows().isEmpty())
    }

    @Test fun simultaneousWorkspacesAndRebindingNeverMixEntries() = runBlocking {
        val a = folder.newFolder("a")
        val b = folder.newFolder("b")
        File(a, "same.kt").writeText("class First")
        File(b, "same.kt").writeText("class Other")
        val roots = mutableMapOf("a" to a, "b" to b)
        val shared = WorkspaceSymbolIndex { roots.getValue(it) }
        val first = async { shared.query("a", "First") }
        val second = async { shared.query("b", "First") }
        assertEquals(1, JSONObject(first.await()).rows().size)
        assertTrue(JSONObject(second.await()).rows().isEmpty())
        roots["b"] = a
        assertTrue(JSONObject(shared.query("b", "Other")).rows().isEmpty())
        assertEquals(1, JSONObject(shared.query("b", "First")).rows().size)
    }

    @Test fun ignoresLiteralsCommentsAndSensitiveGeneratedBinaryAndSymlinkedSources() = runBlocking {
        for (name in listOf(".env.local", ".git", "credentials", ".ssh", "node_modules", "build", "vendor")) {
            File(folder.newFolder(name), "Hidden.js").writeText("function Hidden() {}")
        }
        val file = folder.newFile("ok.ts").apply { writeText("""
            // Hidden()
            /*
            class Hidden {}
            */
            const message = 'Hidden()';
            const visible = () => run();
        """.trimIndent()) }
        folder.newFile("binary.kt").writeText("class Hidden\u0000")
        Files.createSymbolicLink(File(folder.root, "Hidden.ts").toPath(), file.toPath())
        Files.createSymbolicLink(File(folder.root, "leak").toPath(), File(folder.root, ".ssh").toPath())
        val result = search("Hidden")
        assertTrue(result.rows().isEmpty())
        assertEquals(1, result.getInt("indexed"))
        assertTrue(result.getBoolean("limited"))
        assertEquals("visible", search("run").rows().single().getString("caller"))
        assertTrue(file.delete())
        Files.createSymbolicLink(file.toPath(), File(folder.root, ".ssh/Hidden.js").toPath())
        assertTrue(search("visible").rows().isEmpty())
    }

    @Test fun identifiesCommonLanguageDefinitionsAndDependenciesWithoutSourceBodies() = runBlocking {
        folder.newFile("ui.ts").writeText("import { init } from '@app/view';\nexport function show() { init() }")
        folder.newFile("view.js").writeText("const ui = require('./ui')")
        folder.newFile("a.py").writeText("from core.api import go\nasync def launch():\n    go()")
        folder.newFile("A.java").writeText("class A { public void run() { launch(); } }")
        folder.newFile("main.go").writeText("type User struct {}\nfunc (u User) Save() {}")
        folder.newFile("lib.rs").writeText("use std::thread;\npub fn start() { log(\"body text\"); }")
        folder.newFile("a.cpp").writeText("#include <stdio.h>\nint main() { return 0; }")
        val all = search("", 64)
        val rows = all.rows()
        val functions = rows.filter { it.getString("kind") == "function" }.map { it.getString("name") }
        assertTrue(functions.containsAll(listOf("show", "launch", "run", "Save", "start", "main")))
        val dependencies = rows.filter { it.getString("kind") == "dependency" }.map { it.getString("name") }
        assertTrue(dependencies.containsAll(listOf("@app/view", "./ui", "core.api", "std::thread", "stdio.h")))
        assertFalse(all.toString().contains("body text"))
    }

    @Test fun snapshotLimitsAndResultTruncationAreReportedSeparately() = runBlocking {
        folder.newFile("Large.kt").writeText((1..800).joinToString("\n") { "fun example$it() {}" })
        folder.newFile("huge.kt").writeText("x".repeat(300000))
        val capped = search("example", 4)
        assertEquals(4, capped.rows().size)
        assertTrue(capped.getBoolean("truncated"))
        assertTrue(capped.getBoolean("limited"))
        assertFalse(search("[.*+]").getBoolean("truncated"))
        assertTrue(index.query("p", "example", 64).length <= 12000)
    }

    @Test fun callAndImportFloodsCannotHideLateDeclarationsInOneFile() = runBlocking {
        folder.newFile("Late.kt").writeText("import app.helper\n".repeat(600) + "helper()\n".repeat(600) +
            "class LateClass\nfun lateFunction() {}")
        val result = search("lateFunction")
        assertEquals(1202, result.rows().single().getInt("line"))
        assertTrue(result.getBoolean("limited"))
        assertTrue(result.getString("notice").contains("symbols=false"))
        assertEquals("class", search("LateClass").rows().single().getString("kind"))
    }

    @Test fun scopedQueryReclaimsExhaustedProjectBudgetWithoutReusingPartialCalls() = runBlocking {
        val first = folder.newFolder("first")
        repeat(80) { File(first, "Calls$it.kt").writeText("invoke()\n".repeat(256)) }
        val nested = folder.newFolder("src", "internal")
        File(nested, "Last.kt").writeText("fun finish() { complete() }")
        val wide = search("finish")
        assertTrue(wide.getBoolean("limited"))
        assertEquals("function", wide.rows().single().getString("kind"))
        val narrow = JSONObject(index.query("p", "finish", scope = "src/internal"))
        assertEquals(1, narrow.getInt("indexed"))
        assertFalse(narrow.getBoolean("limited"))
        assertTrue(narrow.rows().all { it.getString("path") == "src/internal/Last.kt" })
        assertTrue(narrow.rows().any { it.optString("caller") == "finish" && it.getString("name") == "complete" })
        assertEquals(1, JSONObject(index.query("p", "finish", scope = "src")).getInt("reused"))
        assertTrue(JSONObject(index.query("p", "invoke", scope = "src")).rows().isEmpty())
    }

    @Test fun scopedDiscoveryRejectsExcludedSensitiveSymlinkAndNonDirectoryRoots() = runBlocking {
        val source = folder.newFolder("src")
        File(source, "Single.kt").writeText("class Single")
        folder.newFolder("build", "nested")
        folder.newFolder(".ssh", "nested")
        Files.createSymbolicLink(File(folder.root, "alias").toPath(), source.toPath())
        for (scope in listOf("build/nested", ".ssh/nested", "alias", "src/Single.kt", "../src", "/src", "src//nested")) {
            try {
                index.query("p", "Single", scope = scope)
                org.junit.Assert.fail("Accepted invalid index scope: $scope")
            } catch (_: IllegalArgumentException) { /* excluded or invalid */ }
        }
        assertEquals(1, JSONObject(index.query("p", "Single", scope = "src")).getInt("indexed"))
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNotConvertedIntoAnEmptyIndex() = runBlocking<Unit> {
        WorkspaceSymbolIndex { throw CancellationException() }.query("p", "name")
    }
}
