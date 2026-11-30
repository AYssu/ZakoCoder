package dev.zakocoder.app

import dev.zakocoder.app.ai.publishNewAiFile
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AiNewFilePublicationTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun targetAppearingBeforePublicationIsNotOverwritten() {
        val source = temporary.newFile("staged").apply { writeText("new bytes") }
        val target = temporary.newFile("target").apply { writeText("external bytes") }
        assertThrows(FileAlreadyExistsException::class.java) { publishNewAiFile(source.toPath(), target.toPath()) }
        assertEquals("external bytes", target.readText())
        assertEquals("new bytes", source.readText())
    }
    @Test fun completedCopySurvivesTemporaryCleanup() {
        val source = temporary.newFile("staged").apply { writeText("complete bytes") }
        val target = source.parentFile.resolve("target")
        publishNewAiFile(source.toPath(), target.toPath())
        Files.delete(source.toPath())
        assertEquals("complete bytes", target.readText())
    }
    @Test fun existingSymlinkCannotRedirectTheWrite() {
        val source = temporary.newFile("staged").apply { writeText("new bytes") }
        val external = temporary.newFile("external").apply { writeText("external bytes") }
        val target = source.parentFile.resolve("symlink")
        Files.createSymbolicLink(target.toPath(), external.toPath())
        assertThrows(FileAlreadyExistsException::class.java) { publishNewAiFile(source.toPath(), target.toPath()) }
        assertTrue(Files.isSymbolicLink(target.toPath()))
        assertEquals("external bytes", external.readText())
    }
}
