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
    @Test fun publicationExposesCompleteBytesAndSurvivesTemporaryCleanup() {
        val source = temporary.newFile("staged").apply { writeText("complete bytes") }
        val target = source.parentFile.resolve("target")
        publishNewAiFile(source.toPath(), target.toPath())
        Files.delete(source.toPath())
        assertEquals("complete bytes", target.readText())
    }
}
