package dev.zakocoder.app

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.AiCall
import dev.zakocoder.app.ai.AiDecision
import dev.zakocoder.app.ai.AiPermissionStore
import dev.zakocoder.app.ai.AiPolicy
import dev.zakocoder.app.ai.AiToolStatus
import dev.zakocoder.app.runtime.BundleStatus
import dev.zakocoder.app.runtime.ToolBundles
import dev.zakocoder.app.terminal.DevelopmentService
import dev.zakocoder.app.settings.OnboardingProgress
import dev.zakocoder.app.settings.OnboardingRepository
import dev.zakocoder.app.ui.ZakoCoderApp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Real Workbench bridge and local TLS model; all workspace/runtime/settings paths are isolated. */
class AiEnvironmentBridgeDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val base = instrumentation.targetContext
    private suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
    private suspend fun await(label: String, timeoutMillis: Long = 30_000, condition: () -> Boolean) = withTimeout(timeoutMillis) {
        while (!condition()) delay(30)
        assertTrue(label, condition())
    }

    /** Opt in with -e environment_rootfs ai-environment-rootfs.tar.xz after staging the pinned manifest's image. */
    @Test(timeout = 600_000) fun approvedUbuntuAndGitInstallUseManualInstallerAndPublishRealReadyChecks(): Unit = runBlocking {
        val archiveName = "ai-environment-rootfs.tar.xz"
        assumeTrue("Real installation is explicitly opt-in",
            InstrumentationRegistry.getArguments().getString("environment_rootfs") == archiveName)
        val input = File(base.cacheDir, archiveName)
        assertTrue("Stage the fixed rootfs archive inside the test app cache first", input.isFile)
        val fixture = withContext(Dispatchers.IO) { AiDeviceTest.Fixture(base) }
        val preferences = mutableSetOf<String>()
        val isolated = object : ContextWrapper(base) {
            override fun getFilesDir() = File(fixture.root, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(fixture.root, "private").apply { mkdirs() }
            override fun getCacheDir() = File(fixture.root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val key = "${fixture.token}-$name"
                synchronized(preferences) { preferences.add(key) }
                return base.getSharedPreferences(key, mode)
            }
            override fun startForegroundService(service: Intent) = ComponentName(base, DevelopmentService::class.java)
            override fun startService(service: Intent) = ComponentName(base, DevelopmentService::class.java)
            override fun stopService(service: Intent) = false
        }
        var owned: Workbench? = null
        try {
            withContext(Dispatchers.IO) {
                OnboardingRepository(isolated).save(OnboardingProgress(completed = true))
            }
            main { owned = Workbench(isolated, fixture.transport, fixture.config, AiPermissionStore(isolated), fixture.history) }
            val workbench = requireNotNull(owned)
            await("isolated workbench ready") { !workbench.state.value.loading && !workbench.ai.models.state.value.loading }
            withContext(Dispatchers.IO) {
                assertFalse(workbench.runtime.isInstalled())
                val manifest = JSONObject(base.assets.open("runtime-artifacts.json").bufferedReader().use { it.readText() })
                val artifacts = if (workbench.runtime.abiName == "x86_64")
                    manifest.getJSONObject("architectures").getJSONObject("x86_64") else manifest
                val image = artifacts.getJSONObject("rootfs")
                assertEquals("The staged archive must match this ABI's pinned image", image.getLong("bytes"), input.length())
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                input.inputStream().use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val size = stream.read(buffer)
                        if (size < 0) break
                        digest.update(buffer, 0, size)
                    }
                }
                assertEquals("Reject invalid fixture input instead of falling back to a rootfs download",
                    image.getString("sha256"), digest.digest().joinToString("") { "%02x".format(it) })
                input.copyTo(File(isolated.cacheDir, "runtime-download/rootfs.tar.xz").apply { parentFile!!.mkdirs() })
            }
            main { workbench.create("Environment real install fixture") }
            await("private workspace created") { workbench.state.value.projects.size == 1 && !workbench.state.value.busy }
            val project = workbench.state.value.projects.single()
            main { workbench.ai.select(project.id) }
            await("isolated assistant ready") {
                workbench.ai.state.value.projectId == project.id && workbench.ai.state.value.configured &&
                    !workbench.ai.state.value.permissionsLoading && !workbench.ai.state.value.restoring &&
                    !workbench.ai.state.value.skillsLoading
            }
            main { workbench.ai.setPolicy(AiPolicy()) }
            await("Ask policy persisted") { !workbench.ai.state.value.policy.yolo && !workbench.ai.state.value.permissionsSaving }
            fun call(id: String, name: String, args: JSONObject = JSONObject()) =
                AiCall(id, name, args.put("reason", "Explicitly approved isolated Ubuntu and Git installation").toString())
            fixture.enqueue(calls = listOf(call("real-status-before", "environment_status")))
            fixture.enqueue(calls = listOf(call("real-install", "install_environment", JSONObject()
                .put("install_ubuntu", true).put("bundle_ids", JSONArray(listOf("git"))))))
            fixture.enqueue(calls = listOf(call("real-status-after", "environment_status")))
            fixture.enqueue("Ubuntu and Git are installed and verified; the task can continue.")
            main { assertTrue(workbench.ai.send("Detect, request Ubuntu and Git installation, then verify the environment.")) }
            await("real installation waits for approval under Ask") { workbench.ai.state.value.approval != null }
            val before = workbench.ai.state.value.events.single { it.callId == "real-status-before" }
            assertEquals(before.output, AiToolStatus.Succeeded, before.status)
            assertMissingCatalog(JSONObject(before.output))
            assertEquals("real-install", workbench.ai.state.value.events.single {
                it.id == workbench.ai.state.value.approval!!.eventId
            }.callId)
            assertFalse("No installation reservation before confirmation", workbench.state.value.busy)
            assertFalse("Ubuntu must not be extracted before confirmation",
                withContext(Dispatchers.IO) { workbench.runtime.hasEnvironmentDirectory() })
            main { workbench.ai.approve(AiDecision.Once) }
            await("Ubuntu and Git installation and final response complete", 480_000) { !workbench.ai.state.value.active }
            val events = workbench.ai.state.value.events
            val installation = events.single { it.callId == "real-install" }
            assertEquals(installation.output, AiToolStatus.Succeeded, installation.status)
            assertTrue(JSONObject(installation.output.lineSequence().last { it.isNotBlank() }).getBoolean("success"))
            val after = events.single { it.callId == "real-status-after" }
            assertEquals(after.output, AiToolStatus.Succeeded, after.status)
            val snapshot = JSONObject(after.output)
            assertEquals("ready", snapshot.getString("state"))
            assertTrue(snapshot.getBoolean("checked"))
            assertTrue(snapshot.getJSONObject("ubuntu").getBoolean("installed"))
            val bundles = snapshot.getJSONArray("bundles")
            val git = (0 until bundles.length()).map { bundles.getJSONObject(it) }.single { it.getString("id") == "git" }
            assertEquals("ready", git.getString("status"))
            assertTrue(workbench.state.value.installed)
            assertEquals(BundleStatus.Ready, ToolBundles.status(ToolBundles.catalog.single { it.id == "git" }, workbench.state.value.bundleTools))
            assertTrue("The environment page's shared manual installation log must receive real progress", workbench.state.value.log.isNotBlank())
            assertFalse(workbench.state.value.busy)
            assertEquals("", workbench.ai.state.value.error)
            val command = workbench.runtime.execute("git --version", null, workbench.state.value.settings, timeoutMillis = 60_000)
            assertEquals(command.output, 0, command.exitCode)
            assertTrue(command.output, command.output.contains("git version"))
            assertEquals("Only the four local model fixture requests are expected", 4, fixture.server.requestCount)
        } finally {
            withContext(NonCancellable) {
                try {
                    owned?.let { workbench ->
                        main { workbench.stopAll() }
                        try {
                            await("owned installation and assistant cancelled before removing files") {
                                !workbench.ai.state.value.active && !workbench.state.value.busy && !workbench.state.value.checkingTools
                            }
                        } finally {
                            val field = Workbench::class.java.getDeclaredField("scope").apply { isAccessible = true }
                            val scope = field.get(workbench) as CoroutineScope
                            scope.coroutineContext[Job]?.cancelAndJoin()
                        }
                    }
                } finally {
                    withContext(Dispatchers.IO) {
                        try { fixture.close() }
                        finally { synchronized(preferences) { preferences.forEach { base.deleteSharedPreferences(it) } } }
                    }
                }
            }
        }
    }

    @Test(timeout = 120_000) fun missingUbuntuCatalogAndApprovedMissingPrerequisiteLeaveNoInstallationOrBusyLease(): Unit = runBlocking {
        val fixture = withContext(Dispatchers.IO) { AiDeviceTest.Fixture(base) }
        val preferences = mutableSetOf<String>()
        val isolated = object : ContextWrapper(base) {
            override fun getFilesDir() = File(fixture.root, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(fixture.root, "private").apply { mkdirs() }
            override fun getCacheDir() = File(fixture.root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val key = "${fixture.token}-$name"
                synchronized(preferences) { preferences.add(key) }
                return base.getSharedPreferences(key, mode)
            }
            // Keep the normal service request path without starting the installed app's shared service.
            override fun startForegroundService(service: Intent) = ComponentName(base, DevelopmentService::class.java)
            override fun startService(service: Intent) = ComponentName(base, DevelopmentService::class.java)
            override fun stopService(service: Intent) = false
        }
        var owned: Workbench? = null
        val previousFlags = instrumentation.uiAutomation.serviceInfo.flags
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        try {
            withContext(Dispatchers.IO) {
                OnboardingRepository(isolated).save(OnboardingProgress(completed = true))
            }
            main { owned = Workbench(isolated, fixture.transport, fixture.config, AiPermissionStore(isolated), fixture.history) }
            val workbench = requireNotNull(owned)
            await("isolated workbench ready") { !workbench.state.value.loading && !workbench.ai.models.state.value.loading }
            assertFalse(workbench.state.value.installed)
            main { workbench.create("Environment bridge fixture") }
            await("private workspace created") { workbench.state.value.projects.size == 1 && !workbench.state.value.busy }
            val project = workbench.state.value.projects.single()
            main { workbench.ai.select(project.id) }
            await("isolated assistant ready") {
                workbench.ai.state.value.projectId == project.id && workbench.ai.state.value.configured &&
                    !workbench.ai.state.value.permissionsLoading && !workbench.ai.state.value.restoring &&
                    !workbench.ai.state.value.skillsLoading
            }
            main { workbench.ai.setPolicy(AiPolicy()) }
            await("Ask policy persisted") { !workbench.ai.state.value.policy.yolo && !workbench.ai.state.value.permissionsSaving }
            fun call(id: String, name: String, args: JSONObject = JSONObject()) =
                AiCall(id, name, args.put("reason", "Isolated environment bridge verification").toString())
            fixture.enqueue(calls = listOf(call("status-before", "environment_status")))
            fixture.enqueue(calls = listOf(call("install-without-ubuntu", "install_environment",
                JSONObject().put("bundle_ids", JSONArray(listOf("git"))).put("install_ubuntu", false))))
            fixture.enqueue(calls = listOf(call("status-after", "environment_status")))
            fixture.enqueue("The prerequisite failure was preserved; environment detection still works.")
            main { assertTrue(workbench.ai.send("Detect the environment, request Git without Ubuntu, and detect again after failure.")) }
            await("installation approval required under Ask") { workbench.ai.state.value.approval != null }
            val before = workbench.ai.state.value.events.single { it.callId == "status-before" }
            assertEquals(before.output, AiToolStatus.Succeeded, before.status)
            assertMissingCatalog(JSONObject(before.output))
            assertEquals("install-without-ubuntu", workbench.ai.state.value.events.single {
                it.id == workbench.ai.state.value.approval!!.eventId
            }.callId)
            assertFalse("No environment mutation before approval", workbench.state.value.busy)
            assertFalse(withContext(Dispatchers.IO) { workbench.runtime.hasEnvironmentDirectory() })
            withContext(Dispatchers.IO) { warmDeviceActivity() }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for (dark in listOf(false, true)) {
                    scenario.onActivity { activity -> activity.setContent {
                        val configuration = Configuration(LocalConfiguration.current).apply {
                            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                                if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                        }
                        CompositionLocalProvider(LocalConfiguration provides configuration) { ZakoCoderApp(workbench) }
                    } }
                    await("installation approval rendered") {
                        find(base.getString(R.string.ai_approve_once)) != null && find(base.getString(R.string.ai_reject)) != null
                    }
                    assertNotNull("Ask mode offers the existing current-task target grant",
                        find(base.getString(R.string.ai_approve_target)))
                    assertNotNull("Ask mode offers the existing current-task tool grant",
                        find(base.getString(R.string.ai_approve_tool_task)))
                    screenshot("installation-approval-${if (dark) "night" else "day"}")
                }
                main { workbench.ai.approve(AiDecision.Once) }
            }
            await("assistant continues after missing prerequisite") { !workbench.ai.state.value.active }
            val events = workbench.ai.state.value.events
            val failure = events.single { it.callId == "install-without-ubuntu" }
            assertEquals(failure.output, AiToolStatus.Failed, failure.status)
            assertTrue(failure.output, failure.output.contains(base.getString(R.string.runtime_missing)))
            val after = events.single { it.callId == "status-after" }
            assertEquals(after.output, AiToolStatus.Succeeded, after.status)
            assertMissingCatalog(JSONObject(after.output))
            assertEquals("", workbench.ai.state.value.error)
            assertFalse("Failure releases the shared operation reservation", workbench.state.value.busy)
            assertFalse(workbench.state.value.installed)
            assertFalse(workbench.state.value.checkingTools)
            assertFalse(withContext(Dispatchers.IO) { workbench.runtime.hasEnvironmentDirectory() })
            assertFalse(File(isolated.cacheDir, "runtime-download").exists())
            assertEquals("Only four model fixture requests were expected", 4, fixture.server.requestCount)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                owned?.let { workbench ->
                    workbench.stopAll()
                    // This fixture owns the entire controller; don't leave its collectors/timer alive.
                    val field = Workbench::class.java.getDeclaredField("scope").apply { isAccessible = true }
                    (field.get(workbench) as CoroutineScope).cancel()
                }
            }
            withContext(NonCancellable + Dispatchers.IO) {
                fixture.close()
                synchronized(preferences) { preferences.forEach { base.deleteSharedPreferences(it) } }
            }
            instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply { flags = previousFlags }
        }
    }

    private fun find(label: String): AccessibilityNodeInfo? {
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo
        fun walk(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isVisibleToUser && (node.text?.toString() == label || node.contentDescription?.toString() == label)) return node
            return (0 until node.childCount).firstNotNullOfOrNull { node.getChild(it)?.let(::walk) }
        }
        return instrumentation.uiAutomation.windows.mapNotNull { it.root }
            .filter { it.packageName?.toString() == base.packageName }.firstNotNullOfOrNull(::walk)
    }

    private suspend fun screenshot(name: String) {
        delay(350)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            withContext(Dispatchers.IO) {
                File(base.cacheDir, "ui-review/environment/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        } finally { bitmap.recycle() }
    }

    private fun assertMissingCatalog(snapshot: JSONObject) {
        assertEquals("missing", snapshot.getString("state"))
        assertTrue(snapshot.getBoolean("checked"))
        assertFalse(snapshot.getJSONObject("ubuntu").getBoolean("installed"))
        val bundles = snapshot.getJSONArray("bundles")
        assertEquals(ToolBundles.catalog.size, bundles.length())
        val ids = (0 until bundles.length()).map { index ->
            val bundle = bundles.getJSONObject(index)
            assertEquals("missing", bundle.getString("status"))
            bundle.getString("id")
        }.toSet()
        assertEquals(ToolBundles.catalog.map { it.id }.toSet(), ids)
        assertEquals(0, snapshot.getJSONArray("tools").length())
    }
}
