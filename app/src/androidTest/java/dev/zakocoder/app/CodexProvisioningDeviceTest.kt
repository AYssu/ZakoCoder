package dev.zakocoder.app

import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.runtime.ToolStatus
import dev.zakocoder.app.runtime.PrivateFiles
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in installation in a disposable app/emulator; never read existing account files. */
class CodexProvisioningDeviceTest {
    @Test(timeout = 1800000) fun installCompleteCodexUsingEnvironmentAction(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Provide installCodex=true to opt in", InstrumentationRegistry.getArguments().getString("installCodex") == "true")
        val context = instrumentation.targetContext
        require(context.packageName == "dev.zakocoder.app.runtimecheck")
        require(Build.HARDWARE in setOf("ranchu", "goldfish", "cutf_cvm", "cutf_ivshmem", "cuttlefish", "vsoc_x86_64"))
        val app = (context.applicationContext as ZakoApplication).workbench
        ActivityScenario.launch(MainActivity::class.java).use {
            withTimeout(30000) { while (app.state.value.loading || app.state.value.busy) delay(100) }
            assertTrue("Provision Ubuntu before running this opt-in test", app.state.value.installed)
            if (InstrumentationRegistry.getArguments().getString("cachedPackage") == "true") {
                val installer = withContext(Dispatchers.IO) { context.assets.open("codex/install.sh").bufferedReader().use { it.readText() } }
                val result = app.runtime.execute(installer, null, app.state.value.settings, timeoutMillis = 180000)
                assertEquals(result.output, 0, result.exitCode)
            } else {
                withContext(Dispatchers.Main) { app.installToolBundles(setOf("codex")) }
                withTimeout(25 * 60 * 1000L) { while (app.state.value.busy || app.state.value.checkingTools) delay(200) }
                assertFalse(app.state.value.message + "\n" + app.state.value.log.takeLast(4000), app.state.value.messageIsError)
                assertEquals(ToolStatus.Ready, app.state.value.bundleTools.single { it.id == "codex" }.status)
            }
            val probe = app.runtime.execute("set -e; command -v codex; codex --version; codex-code-mode-host --help", null, app.state.value.settings)
            assertEquals(probe.output, 0, probe.exitCode)
            assertTrue(probe.output, probe.output.contains("/root/.local/bin/codex"))
            assertTrue(probe.output, probe.output.contains("codex-cli 0.172.0"))
            val project = withContext(Dispatchers.IO) { app.projects.create("codex-terminal-check") }
            var terminalId: String? = null
            try {
                val prepared = withContext(Dispatchers.IO) {
                    app.runtime.prepareTerminal(app.state.value.settings)
                    app.runtime.command(project.id, app.state.value.settings, null, projectName = project.name)
                }
                withContext(Dispatchers.Main) {
                    val terminal = app.terminal.create(project.id, project.name, prepared)
                    terminalId = terminal.id
                    terminal.session.updateSize(80, 24, 10, 20)
                    terminal.session.write("codex --version && codex --help >/dev/null && printf 'CODEX_PTY_OK' > codex-terminal-proof.txt\n")
                }
                val proof = withContext(Dispatchers.IO) { java.io.File(app.projects.directory(project.id), "codex-terminal-proof.txt") }
                withTimeout(30000) { while (!withContext(Dispatchers.IO) { proof.isFile && proof.readText() == "CODEX_PTY_OK" }) delay(100) }
                // Exercise terminal negotiation and startup, not just clap's early --help exit.
                val session = withContext(Dispatchers.Main) { app.terminal.sessions.single { it.id == terminalId }.session }
                withContext(Dispatchers.Main) { session.write("mkdir -p .cli-startup-test && export CODEX_HOME=\"${'$'}PWD/.cli-startup-test\" && codex\n") }
                var screen = ""
                val started = withTimeoutOrNull(45000) {
                    while (true) {
                        delay(250)
                        screen = withContext(Dispatchers.Main) { session.emulator.screen.transcriptText }
                        if (listOf("Welcome to Codex", "Sign in with ChatGPT", "Do you trust", "OpenAI Codex").any { screen.contains(it, true) }) break
                    }
                    true
                }
                assertEquals(screen.takeLast(1400), true, started)
            } finally {
                terminalId?.let { id -> withContext(NonCancellable + Dispatchers.Main) { app.terminal.close(id) } }
                withContext(NonCancellable + Dispatchers.IO) { PrivateFiles.deleteTree(app.projects.directory(project.id)) }
            }
            // The CLI handles its own account/provider setup; this test makes no model requests.
            val doctor = app.runtime.execute("codex doctor", null, app.state.value.settings)
            assertTrue(doctor.output, Regex("runtime\\s+standalone").containsMatchIn(doctor.output))
            assertTrue(doctor.output, Regex("install\\s+consistent").containsMatchIn(doctor.output))
        }
    }
}
