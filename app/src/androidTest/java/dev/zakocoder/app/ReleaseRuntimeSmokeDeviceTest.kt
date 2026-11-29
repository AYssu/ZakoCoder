package dev.zakocoder.app

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

/** Opt-in against a freshly installed QA-signed minified APK. No target application classes or R IDs:
 * this test must still run when R8 renamed implementation classes and assigned different resources.
 */
class ReleaseRuntimeSmokeDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    @Before fun isolatedReleaseOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("releaseSmoke") == "true")
        check(context.packageName.endsWith(".runtimecheck"))
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)
    }
    @SuppressLint("DiscouragedApi") // Resolve the actual Release resource table, never Debug R integers.
    private fun label(name: String): String {
        val id = context.resources.getIdentifier(name, "string", context.packageName)
        check(id != 0) { "Missing Release resource: $name" }
        return context.getString(id)
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        val all = mutableListOf<AccessibilityNodeInfo>()
        fun collect(node: AccessibilityNodeInfo) { all += node; repeat(node.childCount) { node.getChild(it)?.let(::collect) } }
        instrumentation.uiAutomation.rootInActiveWindow?.let(::collect)
        return all
    }
    private fun matches(node: AccessibilityNodeInfo, text: String) = node.text?.toString() == text || node.contentDescription?.toString() == text || node.hintText?.toString() == text
    private fun shown(text: String) = nodes().any { matches(it, text) }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20000
        while (!condition()) { check(SystemClock.uptimeMillis() < deadline) { message }; SystemClock.sleep(50) }
    }
    private fun clickResource(name: String) {
        val text = label(name)
        await("Release control $name") { shown(text) }
        var node = nodes().last { matches(it, text) }
        while (!node.isClickable && node.parent != null) node = node.parent
        assertTrue("Release click $name", node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        SystemClock.sleep(200)
    }
    private fun fieldResource(name: String, value: String) {
        val text = label(name)
        fun field(): AccessibilityNodeInfo? = nodes().firstOrNull { it.isEditable &&
            (matches(it, text) || it.text?.contains(text) == true) }
        repeat(8) {
            if (field() == null) {
                nodes().lastOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                SystemClock.sleep(200)
            }
        }
        val node = requireNotNull(field()) { "Missing Release field $name" }
        assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }))
        SystemClock.sleep(150)
    }
    private fun launch() {
        context.startActivity(Intent().setClassName(context.packageName, "dev.zakocoder.app.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.waitForIdleSync()
    }
    @SuppressLint("UseKtx") // Synchronous fixture setup before Workbench is first constructed.
    @Test(timeout = 120000) fun minifiedEmptyEnvironmentCanCreateGeneralWorkConfigureAndSend() {
        check(!File(context.filesDir, "ai-config-v1-profiles-v2.json").exists()) { "Use a fresh isolated QA installation" }
        assertTrue(context.getSharedPreferences("first-run-setup", Context.MODE_PRIVATE).edit()
            .putBoolean("initialized", true).putBoolean("completed", true).commit())
        FixtureServer().use { server ->
            launch()
            clickResource("ai_models_add_first")
            if (!shown(label("ai_models_name"))) clickResource("ai_models_add_first")
            fieldResource("ai_models_name", "Release QA fixture")
            fieldResource("ai_endpoint", "http://127.0.0.1:${server.port}/v1")
            fieldResource("ai_key", "qa-placeholder")
            fieldResource("ai_model", "qa-model")
            clickResource("editor_save")
            await("Release profile saved") { shown("Release QA fixture") }
            instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            await("Release composer") { nodes().any { it.isEditable } && shown(label("ai_send")) }
            val prompt = "Release R8 generated message"
            val editor = nodes().single { it.isEditable }
            assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, prompt)
            }))
            clickResource("ai_send")
            await("Minified response rendered") { shown("R8 fixture answer") }
            assertTrue(server.requests.get() >= 1)
            val projects = JSONObject(File(context.filesDir, "projects-v1.json").readText()).getJSONArray("projects")
            assertEquals(1, projects.length())
            assertTrue(projects.getJSONObject(0).getBoolean("general"))
            assertFalse(File(context.filesDir, "ubuntu/rootfs").exists())
        }
    }
    @Test(timeout = 30000) fun minifiedCrashMetadataSurvivesRestart() {
        val path = File(context.noBackupFilesDir, "crash-reports/crashes.json")
        val records = JSONArray(path.readText())
        assertTrue(records.length() > 0)
        val cause = records.getJSONObject(records.length() - 1).getJSONArray("causes").getJSONObject(0)
        assertTrue(cause.getString("exception").contains("RemoteServiceException"))
        assertTrue(cause.getJSONArray("frames").length() > 0)
        launch()
        await("Release application restarts") { nodes().any { it.packageName?.toString() == context.packageName } }
    }
    private class FixtureServer : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val requests = AtomicInteger()
        private val worker = Thread({
            while (!server.isClosed) try {
                server.accept().use { socket ->
                    socket.soTimeout = 10000
                    val input = socket.getInputStream()
                    fun line(): String = buildString {
                        while (true) { val next = input.read(); if (next < 0 || next == 10) break; if (next != 13) append(next.toChar()); check(length <= 8192) }
                    }
                    line()
                    var length = 0
                    while (true) {
                        val header = line()
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Length:", true)) length = header.substringAfter(':').trim().toInt()
                    }
                    require(length in 1..(1024 * 1024))
                    val bytes = ByteArray(length)
                    var offset = 0
                    while (offset < length) { val n = input.read(bytes, offset, length - offset); check(n > 0); offset += n }
                    val body = JSONObject(bytes.toString(Charsets.UTF_8))
                    check(body.getString("model") == "qa-model")
                    requests.incrementAndGet()
                    val event = JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0)
                        .put("delta", JSONObject().put("content", "R8 fixture answer")).put("finish_reason", JSONObject.NULL)))
                    val done = JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0)
                        .put("delta", JSONObject()).put("finish_reason", "stop")))
                    val response = "data: $event\n\ndata: $done\n\ndata: [DONE]\n\n".toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        write(response); flush()
                    }
                }
            } catch (_: Exception) { if (!server.isClosed) requests.set(-100) }
        }, "ReleaseFixtureProvider").apply { isDaemon = true; start() }
        override fun close() { server.close(); worker.join(1500) }
    }
}
