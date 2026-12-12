package dev.zakocoder.app.runtime

import dev.zakocoder.app.projects.ProjectKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class OpenSshToolsTest {
    private val bundle get() = ToolBundles.catalog.single { it.id == "openssh" }
    private val tools get() = DevelopmentTools.catalog.filter { it.id in bundle.tools }

    @Test fun optionalBundleInstallsOnlyClientAndRepairsPartialInstallations() {
        assertEquals(setOf("ssh", "sftp"), bundle.tools)
        assertFalse(bundle.manual)
        assertFalse(ToolBundles.recommended(bundle, ProjectKind.entries.toSet()))
        assertEquals(listOf("openssh-client"), ToolBundles.packages(setOf("openssh"), emptyList()))
        val partial = listOf(ToolCheck("ssh", ToolStatus.Ready, "OpenSSH"), ToolCheck("sftp", ToolStatus.Missing, "-"))
        assertEquals(BundleStatus.Missing, ToolBundles.status(bundle, partial))
        assertEquals(listOf("openssh-client"), ToolBundles.packages(setOf("openssh"), partial))
        assertTrue(ToolBundles.packages(setOf("openssh"), partial.map { it.copy(status = ToolStatus.Ready) }).isEmpty())
        val script = DevelopmentTools.installScript(ToolBundles.packages(setOf("openssh"), partial))
        assertTrue(script.contains("apt-get install -y --no-install-recommends openssh-client"))
        assertFalse(script.contains("openssh-server"))
        assertFalse(script.contains("systemctl"))
        assertFalse(script.contains("passwd"))
    }

    @Test fun probesCheckBothExecutablesWithoutConnectingAndDetectBrokenSftp() {
        val ready = probe(ssh = true, sftp = true)
        assertTrue(ready.all { it.status == ToolStatus.Ready && it.version == "OpenSSH_test" })
        assertEquals(BundleStatus.Ready, ToolBundles.status(bundle, ready))
        val missing = probe(ssh = true, sftp = false)
        assertEquals(ToolStatus.Ready, missing.single { it.id == "ssh" }.status)
        assertEquals(ToolStatus.Missing, missing.single { it.id == "sftp" }.status)
        val broken = probe(ssh = true, sftp = true, brokenSftp = true)
        assertEquals(ToolStatus.Broken, broken.single { it.id == "sftp" }.status)
        assertEquals(BundleStatus.Broken, ToolBundles.status(bundle, broken))
        assertTrue(probe(ssh = false, sftp = false).all { it.status == ToolStatus.Missing })
    }

    @Test fun aiCatalogAdvertisesTheSameOptionalBundleOnBothArchitectures() {
        val request = AiEnvironmentInstall.parse(JSONObject().put("action", "install")
            .put("bundle_ids", JSONArray(listOf("openssh"))))
        assertEquals(setOf("openssh"), request.bundleIds)
        assertFalse(request.installUbuntu)
        assertFalse(request.acceptAndroidLicense)
        for (abi in listOf("arm64-v8a", "x86_64")) {
            assertTrue(AiEnvironmentCatalog.supports("openssh", abi))
            val checks = bundle.tools.map { ToolCheck(it, ToolStatus.Ready, "OpenSSH_test") }
            val bundles = AiEnvironmentCatalog.snapshot(abi, true, checks) { "label-$it" }.getJSONArray("bundles")
            val entry = (0 until bundles.length()).map(bundles::getJSONObject).single { it.getString("id") == "openssh" }
            assertEquals("ready", entry.getString("status"))
            assertTrue(entry.getBoolean("install_supported"))
            assertFalse(entry.getBoolean("requires_android_license"))
            assertTrue(AiEnvironmentCatalog.missing(setOf("openssh"), checks).isEmpty())
            assertEquals(setOf("openssh"), AiEnvironmentCatalog.missing(setOf("openssh"), emptyList()))
        }
    }

    private fun probe(ssh: Boolean, sftp: Boolean, brokenSftp: Boolean = false): List<ToolCheck> {
        val root = Files.createTempDirectory("openssh-probe").toFile()
        var process: Process? = null
        try {
            val bin = File(root, "bin").apply { check(mkdir()) }
            // Restrict PATH so the developer machine's own SSH cannot mask a missing test client.
            for (name in listOf("head", "tr", "grep")) {
                val executable = listOf(File("/usr/bin/$name"), File("/bin/$name")).first { it.canExecute() }
                Files.createSymbolicLink(File(bin, name).toPath(), executable.toPath())
            }
            fun executable(name: String, script: String) {
                File(bin, name).apply { writeText("#!/bin/sh\n$script\n"); check(setExecutable(true)) }
            }
            if (ssh) executable("ssh", "[ \"${'$'}#\" -eq 1 ] && [ \"${'$'}1\" = -V ] || exit 99\nprintf 'OpenSSH_test\\n' >&2")
            if (sftp) executable("sftp", if (brokenSftp) "exit 127" else
                "[ \"${'$'}#\" -eq 1 ] && [ \"${'$'}1\" = -h ] || exit 99\nprintf 'usage: sftp [options] destination\\n' >&2\nexit 1")
            val child = ProcessBuilder("/bin/sh", "-c", DevelopmentTools.doctorScript(tools))
                .redirectErrorStream(true).apply { environment().apply { clear(); put("PATH", bin.absolutePath); put("LANG", "C") } }
                .start().also { process = it }
            assertTrue("SSH detection must not wait for a network connection", child.waitFor(5, TimeUnit.SECONDS))
            val output = child.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, 0, child.exitValue())
            return DevelopmentTools.parse(output, tools)
        } finally {
            process?.destroyForcibly()
            root.deleteRecursively()
        }
    }
}
