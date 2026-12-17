package dev.zakocoder.app.ui

import android.app.Service
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.os.IBinder
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.AiDeviceTest
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.ai.AiPermissionStore
import dev.zakocoder.app.warmDeviceActivity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Real TYPE_APPLICATION_OVERLAY, fixture-only transcript and TLS provider, no personal settings. */
@SdkSuppress(minSdkVersion = 30)
class FloatingConversationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val ui = UpgradeUiHarness()
    private val offsets = java.util.IdentityHashMap<SemanticsNode, Offset>()
    private fun <T> nodes(block: (List<SemanticsNode>) -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync {
            offsets.clear()
            val all = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode, offset: Offset) { all += node; offsets[node] = offset; node.children.forEach { collect(it, offset) } }
            fun visit(view: View) {
                if (!view.isShown) return
                if (view is ViewRootForTest) {
                    val location = IntArray(2).also(view::getLocationOnScreen)
                    collect(view.semanticsOwner.unmergedRootSemanticsNode, Offset(location[0].toFloat(), location[1].toFloat()))
                }
                if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
            }
            // A collapsed bubble is intentionally non-focusable: the Activity has focus behind it.
            WindowInspector.getGlobalWindowViews().filter {
                (it.layoutParams as? android.view.WindowManager.LayoutParams)?.type ==
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            }.forEach(::visit)
            result.set(block(all))
        }
        return result.get()
    }
    private fun overlayHas(label: String) = nodes { all -> all.any { node ->
        node.boundsInWindow.let { it.width > 0f && it.height > 0f } &&
            (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true)
    } }
    private fun bubbleBounds(): Rect = nodes { all ->
        val label = all.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(R.string.floating_title)) == true }
        val root = generateSequence(label) { it.parent }.last()
        root.boundsInRoot.translate(requireNotNull(offsets[label]))
    }
    private fun tap(label: String) {
        ui.await("Overlay touch target $label") { overlayHas(label) }
        val point = nodes { all ->
            val node = all.last { it.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
            node.boundsInRoot.translate(requireNotNull(offsets[node])).center
        }
        val down = SystemClock.uptimeMillis()
        event(down, MotionEvent.ACTION_DOWN, point)
        event(down, MotionEvent.ACTION_UP, point)
        SystemClock.sleep(200)
    }
    private fun shell(command: String) { instrumentation.uiAutomation.executeShellCommand(command).use { descriptor -> java.io.FileInputStream(descriptor.fileDescriptor).use { it.readBytes() } } }
    private fun event(down: Long, action: Int, point: Offset) {
        MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0).also {
            try { it.source = android.view.InputDevice.SOURCE_TOUCHSCREEN; assertTrue(instrumentation.uiAutomation.injectInputEvent(it, true)) } finally { it.recycle() }
        }
    }
    @Test(timeout = 45000) fun realForegroundServiceOwnsIdleOverlayUntilUserClosesIt() = runBlocking {
        warmDeviceActivity()
        val wb = (context.applicationContext as dev.zakocoder.app.ZakoApplication).workbench
        suspend fun await(condition: () -> Boolean) = withTimeout(15000) { while (!condition()) delay(30) }
        suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            await { !wb.state.value.loading && !wb.state.value.busy && !wb.ai.state.value.active }
            assertFalse(wb.floating.state.value.enabled)
            scenario.onActivity { activity -> activity.setContent { Text("Foreground overlay lifetime fixture") } }
            try {
                main { assertTrue(wb.setFloatingConversation(true)) }
                await { wb.state.value.backgroundServiceRunning }
                ui.await("Service-owned overlay") { overlayHas(context.getString(R.string.floating_title)) }
                main { assertTrue(wb.setFloatingConversation(true, expanded = true)) }
                ui.await("Quick entry opens the existing overlay") { overlayHas(context.getString(R.string.floating_collapse)) }
                tap(context.getString(R.string.floating_collapse))
                await { !wb.floating.state.value.expanded }
                shell("input keyevent 3")
                delay(500)
                assertTrue(wb.state.value.backgroundServiceRunning)
                tap(context.getString(R.string.floating_title))
                ui.await("Service-owned expanded overlay") { overlayHas(context.getString(R.string.floating_title)) }
                ui.capture("floating/service-background")
                tap(context.getString(R.string.floating_close))
                await { !wb.floating.state.value.enabled && !wb.state.value.backgroundServiceRunning }
            } finally { main { wb.setFloatingConversation(false) } }
        }
    }
    @Test(timeout = 120000) fun backgroundOverlaySendsOnlyToItsOwnerAndDragsDocksAndCloses() = runBlocking {
        assertTrue("Grant overlay app-op externally before this test", android.provider.Settings.canDrawOverlays(context))
        warmDeviceActivity()
        AiDeviceTest.Fixture(context).use { f ->
            val preferences = mutableSetOf<String>()
            val wrapper = object : ContextWrapper(context) {
                override fun getFilesDir() = File(f.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(f.root, "private").apply { mkdirs() }
                override fun getCacheDir() = File(f.root, "cache").apply { mkdirs() }
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                    val key = f.token + "-" + name
                    synchronized(preferences) { preferences += key }
                    return super.getSharedPreferences(key, mode)
                }
                override fun stopService(service: Intent) = false
            }
            val wb = withContext(Dispatchers.Main) { Workbench(wrapper, f.transport, f.config, AiPermissionStore(wrapper), f.history) }
            val host = object : Service() {
                init { attachBaseContext(context) }
                override fun onBind(intent: Intent?): IBinder? = null
            }
            suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
            suspend fun await(condition: () -> Boolean) = withTimeout(20000) { while (!condition()) delay(25) }
            val originalNight = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            try {
                await { !wb.state.value.loading && !wb.state.value.busy && !wb.ai.models.state.value.loading }
                main { wb.newGeneralConversation() }
                await { wb.ai.state.value.configured && !wb.ai.state.value.permissionsLoading && wb.state.value.projects.any { it.general && it.id == wb.ai.state.value.projectId } }
                assertTrue(wb.ai.state.value.conversations.isEmpty())
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity -> activity.setContent { Text("Overlay fixture background") } }
                    main { assertTrue(wb.floating.enable()); wb.floating.attach(host) }
                    ui.await("Real overlay bubble") { overlayHas(context.getString(R.string.floating_title)) }
                    shell("input keyevent 3")
                    for (night in listOf(false, true)) {
                        shell("cmd uimode night ${if (night) "yes" else "no"}")
                        await { (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO }
                        ui.capture("floating/${if (night) "night" else "day"}-bubble")
                        tap(context.getString(R.string.floating_title))
                        ui.await("Expanded background overlay") { overlayHas(context.getString(R.string.floating_input)) }
                        assertTrue(wb.floating.state.value.expanded)
                        if (!night) {
                            ui.await("Empty conversation guidance") { overlayHas(context.getString(R.string.floating_empty_title)) }
                            ui.capture("floating/day-empty")
                        }
                        val prompt = "${if (night) "夜间" else "日间"}：帮我检查当前修改，并说明下一步怎么验证。"
                        nodes { all ->
                            val field = all.single { it.config.getOrNull(SemanticsActions.SetText) != null }
                            assertTrue(field.config[SemanticsActions.RequestFocus].action!!.invoke())
                            assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(prompt)))
                        }
                        ui.await("Entered draft is visible") {
                            nodes { all -> all.any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == prompt } }
                        }
                        if (!night) {
                            tap(context.getString(R.string.floating_collapse))
                            tap(context.getString(R.string.floating_title))
                            ui.capture("floating/day-restored-draft")
                            ui.await("Collapsed draft is restored") {
                                nodes { all -> all.any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == prompt } }
                            }
                            nodes { all ->
                                val field = all.single { it.config.getOrNull(SemanticsActions.SetText) != null }
                                assertTrue(field.config[SemanticsActions.RequestFocus].action!!.invoke())
                            }
                        }
                        f.enqueue("我会先检查变更范围，再运行受影响的测试。完整的代码差异和工具确认可以回到应用查看。")
                        main { assertFalse(wb.sendFloatingConversation("stale-owner", wb.ai.state.value.conversationId, "must not send")) }
                        assertNull(f.server.takeRequest(150, TimeUnit.MILLISECONDS))
                        ui.await("Real IME is visible") {
                            nodes { WindowInspector.getGlobalWindowViews().any { it.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true } }
                        }
                        // System IME visibility can precede Compose's inset animation and remeasure.
                        if (!night) ui.await("Hide empty guidance after IME layout settles") {
                            !overlayHas(context.getString(R.string.floating_empty_title))
                        }
                        ui.capture("floating/${if (night) "night" else "day"}-keyboard")
                        tap(context.getString(R.string.ai_send))
                        await { !wb.ai.state.value.active && wb.ai.state.value.timeline.any { it.text == "我会先检查变更范围，再运行受影响的测试。完整的代码差异和工具确认可以回到应用查看。" } }
                        assertEquals("", wb.ai.state.value.error)
                        val request = f.server.takeRequest(5, TimeUnit.SECONDS) ?: error("Missing overlay request")
                        assertTrue(request.body.readUtf8().contains(prompt))
                        ui.await("Reply is visibly inside the overlay after send") {
                            nodes { all ->
                                val message = all.lastOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "我会先检查变更范围，再运行受影响的测试。完整的代码差异和工具确认可以回到应用查看。" } == true }
                                message != null && message.boundsInWindow.height > 0f && message.boundsInWindow.width > 0f
                            }
                        }
                        ui.capture("floating/${if (night) "night" else "day"}-reply")
                        tap(context.getString(R.string.floating_collapse))
                        ui.await("Collapsed") { !wb.floating.state.value.expanded && overlayHas(context.getString(R.string.floating_title)) }
                        val before = bubbleBounds()
                        val start = before.center
                        val down = SystemClock.uptimeMillis()
                        val end = Offset(200f, start.y + 80f)
                        event(down, MotionEvent.ACTION_DOWN, start)
                        repeat(20) { n ->
                            event(down, MotionEvent.ACTION_MOVE, start + (end - start) * ((n + 1) / 20f)); delay(20)
                        }
                        event(down, MotionEvent.ACTION_UP, end)
                        delay(3500)
                        val docked = bubbleBounds()
                        assertTrue("Idle bubble docks to the left safe edge: $docked", docked.left <= 2f)
                        assertTrue(docked.top >= 0)
                        ui.capture("floating/${if (night) "night" else "day"}-docked")
                    }
                    tap(context.getString(R.string.floating_title))
                    tap(context.getString(R.string.floating_close))
                    ui.await("Overlay removed") { !wb.floating.state.value.enabled && !overlayHas(context.getString(R.string.floating_title)) }
                    main { assertFalse(wb.sendFloatingConversation(wb.ai.state.value.projectId, wb.ai.state.value.conversationId, "closed")) }
                    assertNull(f.server.takeRequest(150, TimeUnit.MILLISECONDS))
                }
            } finally {
                main { wb.floating.close(); wb.ai.stop() }
                await { !wb.ai.state.value.active }
                shell("cmd uimode night ${if (originalNight == Configuration.UI_MODE_NIGHT_YES) "yes" else "no"}")
                synchronized(preferences) { preferences.toList() }.forEach { context.deleteSharedPreferences(it) }
            }
        }
    }
}
