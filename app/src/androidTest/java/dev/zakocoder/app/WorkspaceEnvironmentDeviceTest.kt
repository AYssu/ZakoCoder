package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.runtime.LinuxRuntime
import dev.zakocoder.app.runtime.PrivateFiles
import dev.zakocoder.app.settings.AppSettings
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WorkspaceEnvironmentDeviceTest {
    @Test fun separateGuestCachesSurviveToggleAndDoNotLeakToOtherProjects() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".runtimecheck"))
        val runtime = LinuxRuntime(context)
        check(runtime.isInstalled())
        val projects = List(2) { UUID.randomUUID().toString() }
        suspend fun run(id: String, script: String) = runtime.execute(script, id, AppSettings(), timeoutMillis = 20000).also {
            assertEquals(it.output, 0, it.exitCode)
        }
        val stamp = "mkdir -p -- \"${'$'}PIP_CACHE_DIR\" && echo cached > \"${'$'}PIP_CACHE_DIR/proof\""
        try {
            for (id in projects) {
                check(File(runtime.workspaces, id).mkdir())
                assertFalse(runtime.projectEnvironment.enabled(id))
                runtime.projectEnvironment.set(id, true)
                assertTrue(LinuxRuntime(context).projectEnvironment.enabled(id))
                val shell = runtime.command(id, AppSettings(), null)
                assertTrue(shell.arguments.contains("npm_config_cache=/opt/zako-packages-$id/npm"))
            }
            run(projects[0], stamp)
            run(projects[1], "test ! -e \"${'$'}PIP_CACHE_DIR/proof\"")
            runtime.projectEnvironment.set(projects[0], false)
            run(projects[0], "test -z \"${'$'}PIP_CACHE_DIR\"")
            runtime.projectEnvironment.set(projects[0], true)
            assertEquals("cached", run(projects[0], "cat \"${'$'}PIP_CACHE_DIR/proof\"").output.trim())
        } finally {
            for (id in projects) {
                runtime.projectEnvironment.forget(id)
                PrivateFiles.deleteTree(File(runtime.workspaces, id))
            }
        }
    }
}
