package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.AiFileFailure
import dev.zakocoder.app.ai.AiProjectFiles
import dev.zakocoder.app.ai.AiSkills
import dev.zakocoder.app.ai.publishNewAiFile
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Real Android filesystem/SELinux, not the host JVM's hard-link policy. */
class AiNewFilePublicationDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun skillCanBeCreatedInBothPrivateStorageRoots() {
        for (parent in listOf(context.cacheDir, context.filesDir)) {
            val root = File(parent, "publication-${UUID.randomUUID()}").apply { check(mkdir()) }
            try {
                val files = AiProjectFiles { root }
                val skill = AiSkills(files).create("", "Publication proof", "Synthetic document", "Never execute scripts.")
                assertTrue(files.read("", skill.path).text.contains("Never execute scripts."))
            } finally { root.deleteRecursively() }
        }
    }

    @Test fun concurrentNewFileWritersCannotReplaceTheWinner() {
        val root = File(context.cacheDir, "publication-${UUID.randomUUID()}").apply { check(mkdir()) }
        val workers = Executors.newFixedThreadPool(2)
        val gate = CountDownLatch(1)
        try {
            val contents = listOf("first".repeat(1000), "second".repeat(1000))
            val futures = contents.map { content -> workers.submit(Callable {
                check(gate.await(10, TimeUnit.SECONDS))
                try { AiProjectFiles { root }.write("", "new.txt", null, content); content }
                catch (failure: AiFileFailure) {
                    assertEquals(AiFileFailure.Reason.TARGET_EXISTS, failure.reason)
                    null
                }
            }) }
            gate.countDown()
            val winner = futures.mapNotNull { it.get(15, TimeUnit.SECONDS) }.single()
            assertEquals(winner, File(root, "new.txt").readText())
            assertFalse(root.listFiles().orEmpty().any { it.name.startsWith(".zakocoder-ai-") })
        } finally {
            gate.countDown()
            workers.shutdownNow()
            check(workers.awaitTermination(10, TimeUnit.SECONDS))
            root.deleteRecursively()
        }
    }
    @Test fun replacedStagingSymlinkCannotReadAnotherFile() {
        val root = File(context.cacheDir, "publication-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            val other = File(root, "other").apply { writeText("outside staged content") }
            val staged = File(root, "staged-link")
            java.nio.file.Files.createSymbolicLink(staged.toPath(), other.toPath())
            val target = File(root, "target")
            assertThrows(java.io.IOException::class.java) { publishNewAiFile(staged.toPath(), target.toPath()) }
            assertFalse(target.exists())
            assertEquals("outside staged content", other.readText())
        } finally { root.deleteRecursively() }
    }
}
