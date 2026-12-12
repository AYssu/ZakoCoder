package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.runtime.LinuxRuntime
import dev.zakocoder.app.settings.AppSettings
import dev.zakocoder.app.settings.TerminalShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TerminalGroupsDeviceTest {
    @Test(timeout = 120_000) fun actualAppSupplementaryGroupsResolveBeforeBashAndInstalledZshStart(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runtime = LinuxRuntime(context)
        assertTrue("An installed Ubuntu runtime is required", withContext(Dispatchers.IO) { runtime.isInstalled() })
        for (shell in TerminalShell.entries) {
            val installed = withContext(Dispatchers.IO) { File(runtime.root, shell.executable.removePrefix("/")).isFile }
            if (!installed && shell == TerminalShell.Zsh) continue
            assertTrue("Bash must be installed", installed)
            val settings = AppSettings(terminalShell = shell)
            // Run inside the actual application process: a run-as shell has different Groups.
            withContext(Dispatchers.IO) { runtime.prepareTerminal(settings) }
            val marker = "ZAKOCODER_GROUPS_${shell.name.uppercase()}_COMPLETE"
            val body = "groups && id -G && printf \"%s\\n\" \"$marker\""
            val startup = if (shell == TerminalShell.Zsh) {
                "ZDOTDIR=/etc/zakocoder/zsh /usr/bin/zsh -i -c '$body' </dev/null"
            } else {
                "/bin/bash --noprofile --rcfile /etc/zakocoder/bash/bashrc -i -c '$body' </dev/null"
            }
            val result = runtime.execute(startup, null, settings, timeoutMillis = 45_000)
            assertEquals(result.output, 0, result.exitCode)
            assertTrue(result.output, result.output.contains(marker))
            assertFalse(result.output, result.output.contains("cannot find name for group ID", ignoreCase = true))
            val direct = runtime.execute(body, null, settings, timeoutMillis = 15_000)
            assertEquals(direct.output, 0, direct.exitCode)
            assertTrue(direct.output, direct.output.contains(marker))
            assertFalse(direct.output, direct.output.contains("cannot find name for group ID", ignoreCase = true))
        }
    }
}
