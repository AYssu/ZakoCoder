package dev.zakocoder.app.projects

import dev.zakocoder.app.projectDeletionTombstone
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.UUID

class ProjectDeletionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun restartRestoresRegisteredProjectAfterDirectoryWasStaged() {
        val base = temporary.newFolder()
        val id = UUID.randomUUID().toString()
        val root = File(base, id).apply { mkdir() }
        File(root, "source.txt").writeText("preserved")
        val staged = projectDeletionTombstone(root, 123)
        Files.move(root.toPath(), staged.toPath())
        recoverInterruptedProjectDeletions(base, setOf(id))
        assertEquals("preserved", File(root, "source.txt").readText())
        assertFalse(staged.exists())
    }

    @Test fun committedDeletionAndExistingDirectoryNeverConsumeStagedData() {
        val base = temporary.newFolder()
        val id = UUID.randomUUID().toString()
        val root = File(base, id)
        val staged = projectDeletionTombstone(root, 123).apply { mkdir() }
        File(staged, "old.txt").writeText("keep until explicit cleanup")
        recoverInterruptedProjectDeletions(base, emptySet())
        assertFalse(root.exists())
        root.mkdir()
        File(root, "new.txt").writeText("new")
        recoverInterruptedProjectDeletions(base, setOf(id))
        assertTrue(File(staged, "old.txt").exists())
        assertEquals("new", File(root, "new.txt").readText())
    }
}
