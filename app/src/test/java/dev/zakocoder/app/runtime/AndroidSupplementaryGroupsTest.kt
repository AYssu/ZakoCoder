package dev.zakocoder.app.runtime

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class AndroidSupplementaryGroupsTest {
    @Test fun readsActualProcessStatusAndDeduplicatesSupplementaryIds() {
        assertEquals(setOf(1077L, 1079L, 3003L, 9997L, 20420L, 50420L),
            AndroidSupplementaryGroups.parseProcessGroups("Name:\tapp\nGroups:\t1077 1079\t3003 9997 20420 50420 3003\nUid:\t10420\n"))
        assertEquals(emptySet<Long>(), AndroidSupplementaryGroups.parseProcessGroups("Groups:\t\n"))
        assertEquals(setOf(4_294_967_294L), AndroidSupplementaryGroups.parseProcessGroups("Groups: 4294967294\n"))
    }

    @Test fun appendsOnlyMissingNamesAndPreservesExistingGroupsPermissionsAndBytes() = fixture { root, group ->
        val original = "# keep user groups\nroot:x:0:\nsudo:x:27:existing\ninet:x:3003:\ncustom:x:20420:user"
        group.writeText(original)
        val mode = PosixFilePermissions.fromString("rw-r--r--")
        Files.setPosixFilePermissions(group.toPath(), mode)
        AndroidSupplementaryGroups.prepare(root, "Groups: 0 1077 1079 3003 9997 20420 50420\n")
        val updated = group.readText()
        assertTrue(updated.startsWith(original + "\n"))
        assertEquals(mode, Files.getPosixFilePermissions(group.toPath()))
        assertEquals(1, updated.lineSequence().count { it == "inet:x:3003:" })
        assertFalse(updated.contains("android_gid_3003:"))
        assertFalse(updated.contains("android_gid_20420:"))
        assertTrue(updated.contains("android_gid_1077:x:1077:\n"))
        assertTrue(updated.contains("android_gid_50420:x:50420:\n"))
        assertTrue(updated.contains("sudo:x:27:existing\n"))
        assertTrue(updated.lineSequence().filter { it.startsWith("android_gid_") }.all { it.endsWith(':') })
    }

    @Test fun repeatedPreparationDoesNotRewriteAndNameCollisionsDoNotReplaceUsersGroups() = fixture { root, group ->
        group.writeText("root:x:0:\nandroid_gid_1077:x:44:existing\nandroid_gid_1077_1:x:45:existing\n")
        AndroidSupplementaryGroups.prepare(root, "Groups: 1077\n")
        val prepared = group.readText()
        assertTrue(prepared.contains("android_gid_1077_2:x:1077:\n"))
        assertTrue(group.setLastModified(1_000_000L))
        AndroidSupplementaryGroups.prepare(root, "Groups: 1077\n")
        assertEquals(prepared, group.readText())
        assertEquals(1_000_000L, group.lastModified())
    }

    @Test fun malformedOrMissingProcessGroupsNeverModifyTheDatabase() = fixture { root, group ->
        val original = group.readText()
        for (status in listOf("Name: app\n", "Groups: -1\n", "Groups: 4294967295\n", "Groups: abc\n", "Groups: 2\nGroups: 3\n")) {
            assertTrue(runCatching { AndroidSupplementaryGroups.prepare(root, status) }.isFailure)
            assertEquals(original, group.readText())
        }
        AndroidSupplementaryGroups.prepare(root, "Groups:\n")
        assertEquals(original, group.readText())
    }

    @Test fun refusesSymlinkGroupAndEscapingEtcDirectoryWithoutChangingTargets() = fixture { root, group ->
        val outside = File(root.parentFile, "outside").apply { mkdir() }
        val target = File(outside, "group").apply { writeText("outside:x:5:owner\n") }
        group.delete()
        Files.createSymbolicLink(group.toPath(), target.toPath())
        assertTrue(runCatching { AndroidSupplementaryGroups.prepare(root, "Groups: 1077\n") }.isFailure)
        assertEquals("outside:x:5:owner\n", target.readText())
        Files.delete(group.toPath())
        File(root, "etc").delete()
        Files.createSymbolicLink(File(root, "etc").toPath(), outside.toPath())
        assertTrue(runCatching { AndroidSupplementaryGroups.prepare(root, "Groups: 1077\n") }.isFailure)
        assertEquals("outside:x:5:owner\n", target.readText())
    }

    @Test fun rejectsOversizedDatabaseBeforeAppending() = fixture { root, group ->
        group.writeBytes(ByteArray(1024 * 1024 + 1) { '#'.code.toByte() })
        assertTrue(runCatching { AndroidSupplementaryGroups.prepare(root, "Groups: 1077\n") }.isFailure)
        assertEquals(1024 * 1024 + 1L, group.length())
    }

    private fun fixture(block: (File, File) -> Unit) {
        val parent = Files.createTempDirectory("android-groups-").toFile()
        val root = File(parent, "rootfs").apply { mkdir() }
        val group = File(root, "etc/group").apply { parentFile!!.mkdirs(); writeText("root:x:0:\n") }
        try { block(root, group) } finally {
            // Do not traverse the symlinks exercised by the confinement test.
            Files.walk(parent.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
