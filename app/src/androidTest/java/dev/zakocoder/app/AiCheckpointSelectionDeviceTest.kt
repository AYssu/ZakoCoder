package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** Real private files, real mode bits and a fresh checkpoint store after each operation. */
class AiCheckpointSelectionDeviceTest {
    private class Fixture : AutoCloseable {
        val base = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "selection-${UUID.randomUUID()}").apply { check(mkdir()) }
        val root = File(base, "workspace").apply { check(mkdir()) }
        val store = File(base, "snapshots")
        val cp get() = AiCheckpoints(store) { root }
        fun file(path: String, text: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText(text) }
        suspend fun begin() = cp.begin("p", "conversation", 1)
        suspend fun seal(key: String) = cp.update("p", key, true)
        fun change(key: String, path: String) = cp.changes("p", key).single { it.path == path }
        fun manifest(key: String) = File(store.listFiles()!!.single(), "$key/manifest.json")
        override fun close() { base.deleteRecursively() }
    }
    private fun chmod(file: File, mode: String) = Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(mode))
    private fun mode(file: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))
    private fun AiCheckpointChange.part(index: Int) = AiCheckpointSelection(this, setOf(hunks()[index].id))

    @Test fun fileUndoLeavesUnselectedUserEditsAndSupportsRemainingRestore() = runBlocking(Dispatchers.IO) {
        Fixture().use { f ->
            val a = f.file("a", "original")
            val b = f.file("b", "second")
            val key = f.begin()
            a.writeText("changed"); b.writeText("changed too"); f.seal(key)
            val selection = listOf(AiCheckpointSelection(f.change(key, "a")))
            b.writeText("user edit")
            assertEquals(1, f.cp.restoreSelected("p", key, selection) { it == "b" })
            assertEquals("original", a.readText()); assertEquals("user edit", b.readText())
            assertTrue(f.change(key, "a").restored); assertFalse(f.change(key, "a").selectable)
            assertEquals(1, f.cp.list("p").single().restoredCount)
            assertFalse(f.cp.list("p").single().restored)
            assertThrows(IllegalArgumentException::class.java) { f.cp.restoreSelected("p", key, selection) { false } }
            assertThrows(IllegalStateException::class.java) { f.cp.restore("p", key) { false } }
            a.writeText("later edit of resolved file"); b.writeText("changed too")
            assertEquals(1, f.cp.restore("p", key) { false })
            assertEquals("later edit of resolved file", a.readText()); assertEquals("second", b.readText())
            assertTrue(f.cp.list("p").single().restored)
        }
    }

    @Test fun wholeFilesHandleNewDeletedAndRetainedChildrenWithoutRecursiveDeletion() = runBlocking(Dispatchers.IO) {
        Fixture().use { f ->
            val deleted = f.file("deleted.sh", "\uFEFFbefore\r\n"); chmod(deleted, "rwx------")
            val source = deleted.readBytes()
            val other = f.file("other", "original")
            val key = f.begin()
            check(deleted.delete()); other.writeText("changed")
            val added = f.file("new", "")
            val kept = f.file("dir/kept", "keep")
            f.seal(key)
            val choices = listOf("new", "deleted.sh").map { path ->
                val change = f.change(key, path)
                assertTrue(change.selectable); assertTrue(change.hunks().isEmpty())
                AiCheckpointSelection(change)
            }
            assertFalse(f.change(key, "dir").selectable)
            assertEquals(2, f.cp.restoreSelected("p", key, choices) { false })
            assertFalse(added.exists()); assertArrayEquals(source, deleted.readBytes()); assertEquals("rwx------", mode(deleted))
            val retain = listOf(AiCheckpointSelection(f.change(key, "dir/kept")))
            assertEquals(1, f.cp.restoreSelected("p", key, retain, keep = true) { false })
            assertTrue(f.change(key, "dir/kept").kept); assertEquals(1, f.cp.list("p").single().keptCount)
            assertThrows(IllegalArgumentException::class.java) { f.cp.restoreSelected("p", key, retain) { false } }
            assertEquals(1, f.cp.restore("p", key) { false })
            assertEquals("keep", kept.readText()); assertEquals("original", other.readText())
        }
    }

    @Test fun hunksPreserveMixedEndingsMissingFinalNewlineBomAndModeUntilWholeRestore() = runBlocking(Dispatchers.IO) {
        Fixture().use { f ->
            val source = f.file("script", "first\r\nunchanged\nlast\n"); chmod(source, "rw-r--r--")
            val original = source.readBytes()
            val key = f.begin()
            source.writeText("\uFEFFchanged\r\nunchanged\n新的尾行"); chmod(source, "rwx------"); f.seal(key)
            val change = f.change(key, "script")
            val hunks = change.hunks()
            assertEquals(2, hunks.size); assertEquals("first\r\n", hunks[0].before)
            assertEquals("新的尾行", hunks[1].after); assertEquals(3, hunks[1].newStart)
            val first = listOf(change.part(0))
            assertEquals(1, f.cp.restoreSelected("p", key, first) { false })
            assertArrayEquals("\uFEFFfirst\r\nunchanged\n新的尾行".toByteArray(), source.readBytes())
            assertEquals("rwx------", mode(source)); assertFalse(f.cp.list("p").single().restored)
            assertThrows(IllegalArgumentException::class.java) { f.cp.restoreSelected("p", key, first) { false } }
            val next = f.change(key, "script")
            assertEquals(1, next.hunks().size)
            assertEquals(1, f.cp.restoreSelected("p", key, listOf(next.part(0))) { false })
            assertArrayEquals("\uFEFFfirst\r\nunchanged\nlast\n".toByteArray(), source.readBytes())
            assertTrue(f.change(key, "script").hunks().isEmpty()); assertEquals("rwx------", mode(source))
            assertEquals(1, f.cp.restore("p", key) { false })
            assertArrayEquals(original, source.readBytes()); assertEquals("rw-r--r--", mode(source))
        }
    }

    @Test fun keepAndUndoSeparateInsertionsDeletionsAndLaterWholeRollback() = runBlocking(Dispatchers.IO) {
        Fixture().use { f ->
            val file = f.file("notes", "\uFEFFone\rremove\rthree\rfour\r")
            val key = f.begin()
            file.writeText("added\rone\rthree\rreplaced\r")
            f.seal(key)
            val after = file.readBytes()
            val original = f.change(key, "notes")
            assertEquals(3, original.hunks().size)
            assertEquals(1, f.cp.restoreSelected("p", key, listOf(original.part(0)), keep = true) { false })
            assertArrayEquals(after, file.readBytes())
            assertTrue(f.cp.workspaceRestorations("p").isEmpty())
            val pending = f.change(key, "notes")
            assertEquals(2, pending.hunks().size)
            assertEquals(1, f.cp.restoreSelected("p", key, listOf(pending.part(0))) { false })
            assertEquals("added\rone\rremove\rthree\rreplaced\r", file.readText())
            assertEquals(1, f.cp.restore("p", key) { false })
            assertArrayEquals("\uFEFFadded\rone\rremove\rthree\rfour\r".toByteArray(), file.readBytes())
        }
    }

    @Test fun entireSelectionIsPreflightedBeforeWritesOrAcceptance() = runBlocking(Dispatchers.IO) {
        Fixture().use { f ->
            val a = f.file("a", "a old")
            val b = f.file("b", "b old")
            val key = f.begin()
            a.writeText("a new"); b.writeText("b new"); chmod(b, "rw-------"); f.seal(key)
            val selected = listOf(AiCheckpointSelection(f.change(key, "a")), f.change(key, "b").part(0))
            for (keep in listOf(true, false)) {
                assertThrows(IllegalStateException::class.java) { f.cp.restoreSelected("p", key, selected, keep) { it == "b" } }
                b.writeText("user edit")
                assertThrows(IllegalStateException::class.java) { f.cp.restoreSelected("p", key, selected, keep) { false } }
                b.writeText("b new"); chmod(b, "rwx------")
                assertThrows(IllegalStateException::class.java) { f.cp.restoreSelected("p", key, selected, keep) { false } }
                chmod(b, "rw-------")
                assertEquals("a new", a.readText()); assertTrue(f.change(key, "a").selectable)
            }
            val invalid = selected.last().copy(hunks = setOf("stale"))
            for (bad in listOf(listOf(selected.first(), invalid), listOf(selected.first(), selected.first()), emptyList())) {
                assertThrows(IllegalArgumentException::class.java) { f.cp.restoreSelected("p", key, bad) { false } }
            }
            assertTrue(f.cp.workspaceRestorations("p").isEmpty())
            assertEquals("a new", a.readText()); assertEquals("b new", b.readText())
        }
    }

    @Test fun partialBatchFailurePersistsPerFileProgressWithoutRewritingFirstFile() = runBlocking(Dispatchers.IO) {
        Fixture().use { f ->
            val a = f.file("a", "A")
            val b = f.file("b", "B")
            val key = f.begin()
            a.writeText("A1"); b.writeText("B1"); f.seal(key)
            val selected = f.cp.changes("p", key).map { AiCheckpointSelection(it) }
            var checks = 0
            assertThrows(IllegalStateException::class.java) {
                f.cp.restoreSelected("p", key, selected) { it == "b" && ++checks == 2 }
            }
            assertEquals("A", a.readText()); assertEquals("B1", b.readText())
            val interrupted = f.cp.workspaceRestorations("p").first()
            assertEquals("partial", interrupted.status); assertEquals(1, interrupted.confirmed)
            assertEquals(listOf("a"), interrupted.paths)
            a.writeText("manual after first restore")
            assertEquals(1, f.cp.restoreSelected("p", key, listOf(selected.last())) { false })
            assertEquals("manual after first restore", a.readText()); assertEquals("B", b.readText())
            assertTrue(f.cp.list("p").single().restored)
        }
    }

    @Test fun interruptedHunkIntentRecognizesOnlyItsExactTargetAndRetainsRemainingDiff() = runBlocking(Dispatchers.IO) {
        for (renamed in listOf(false, true)) Fixture().use { f ->
            val file = f.file("file", "a\nkeep\nb")
            val key = f.begin()
            file.writeText("A\nkeep\nB"); f.seal(key)
            val first = f.change(key, "file").part(0)
            // Reject at the final pre-rename check, after the durable intent has been written.
            var checks = 0
            assertThrows(IllegalStateException::class.java) {
                f.cp.restoreSelected("p", key, listOf(first)) { ++checks == 3 }
            }
            assertTrue(JSONObject(f.manifest(key).readText()).has("hunkStage"))
            file.writeText("third party edit")
            assertThrows(IllegalStateException::class.java) { f.cp.restore("p", key) { false } }
            assertEquals("third party edit", file.readText())
            // Simulate restarting on either side of the rename with no manifest progress yet.
            file.writeText(if (renamed) "a\nkeep\nB" else "A\nkeep\nB")
            val remaining = f.change(key, "file")
            assertEquals(if (renamed) 1 else 2, remaining.hunks().size)
            assertFalse(JSONObject(f.manifest(key).readText()).has("hunkStage"))
            assertEquals(if (renamed) 1 else 0, f.cp.workspaceRestorations("p").first().confirmed)
            assertEquals(1, f.cp.restore("p", key) { false })
            assertEquals("a\nkeep\nb", file.readText())
        }
    }

    @Test fun acceptingAllIsNotReportedAsAFileWriteOrRepeatedOnRetry() = runBlocking(Dispatchers.IO) {
        Fixture().use { f ->
            val file = f.file("example", "old")
            val key = f.begin()
            file.writeText("new"); f.seal(key)
            val selection = listOf(f.change(key, "example").part(0))
            assertEquals(1, f.cp.restoreSelected("p", key, selection, keep = true) { false })
            val checkpoint = f.cp.list("p").single()
            assertTrue(checkpoint.selectionApplied)
            assertEquals(1, checkpoint.keptCount); assertEquals(0, checkpoint.restoredCount)
            assertTrue(f.cp.workspaceRestorations("p").isEmpty())
            assertThrows(IllegalArgumentException::class.java) { f.cp.restore("p", key) { false } }
            assertEquals("new", file.readText())
        }
    }

    @Test fun unfinishedTaskRequiresReviewedVersionsAndDoesNotAdoptLaterEdits() = runBlocking(Dispatchers.IO) {
        Fixture().use { f ->
            val file = f.file("file", "a\nkeep\nb")
            val key = f.begin()
            file.writeText("A\nkeep\nB")
            val review = f.cp.reviewInterrupted("p", key)
            val selection = listOf(review.changes.single().part(0))
            assertThrows(IllegalArgumentException::class.java) { f.cp.restoreSelected("p", key, selection) { false } }
            file.writeText("manual")
            assertThrows(IllegalStateException::class.java) { f.cp.restoreSelected("p", key, selection, reviewed = review) { false } }
            assertEquals("manual", file.readText())
            file.writeText("A\nkeep\nB")
            assertEquals(1, f.cp.restoreSelected("p", key, selection, reviewed = review) { false })
            assertTrue(f.cp.list("p").single().sealed)
            file.writeText("later user change")
            assertThrows(IllegalStateException::class.java) { f.cp.restore("p", key) { false } }
            assertEquals("later user change", file.readText())
        }
    }
}
