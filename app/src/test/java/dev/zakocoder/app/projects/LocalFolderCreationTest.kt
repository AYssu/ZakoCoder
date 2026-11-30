package dev.zakocoder.app.projects

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class LocalFolderCreationTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun createsInsideCurrentDirectoryWithoutReplacingExistingEntries() {
        val parent = temporary.newFolder()
        val created = createLocalFolder(parent, "工程")
        assertTrue(created.isDirectory)
        assertEquals(parent.canonicalFile, created.parentFile)
        File(created, "retained.txt").writeText("keep")
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) { createLocalFolder(parent, "工程") }
        assertEquals("keep", File(created, "retained.txt").readText())
    }
    @Test fun rejectsSymlinkedAncestorEvenWhenFinalDirectoryIsReal() {
        val target = temporary.newFolder("target")
        val child = File(target, "child").apply { mkdir() }
        val link = File(temporary.root, "alias")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        assertThrows(IllegalArgumentException::class.java) { createLocalFolder(File(link, "child"), "must-not-appear") }
        assertTrue(child.listFiles().orEmpty().isEmpty())
    }
    @Test fun rejectsTraversalAndInvalidNames() {
        for (name in listOf("", " ", ".", "..", "../escape", "a/b", "a\\b", "a\n")) {
            assertThrows(IllegalArgumentException::class.java) { createLocalFolder(temporary.root, name) }
        }
        assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
    }
}
