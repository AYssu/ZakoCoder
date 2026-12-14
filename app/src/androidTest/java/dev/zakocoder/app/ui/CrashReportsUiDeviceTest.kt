package dev.zakocoder.app.ui

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.diagnostics.CrashReports
import dev.zakocoder.app.warmDeviceActivity
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

@SdkSuppress(minSdkVersion = 30)
class CrashReportsUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun <T> main(block: () -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync { result.set(block()) }
        return result.get()
    }
    private fun <T> nodes(block: (List<SemanticsNode>) -> T): T = main {
        val all = mutableListOf<SemanticsNode>()
        fun collect(node: SemanticsNode) { all += node; node.children.forEach(::collect) }
        fun visit(view: View) {
            if (!view.isShown) return
            if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
            if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
        }
        WindowInspector.getGlobalWindowViews().forEach(::visit)
        block(all)
    }
    private fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("\n") { it.text }.orEmpty()
    private fun shown(label: String) = nodes { all -> all.any { label in text(it) } }
    private fun click(label: String) = nodes { all ->
        val node = all.last { label in text(it) }
        val action = generateSequence(node) { it.parent }.firstNotNullOf { it.config.getOrNull(SemanticsActions.OnClick)?.action }
        assertTrue(action())
    }
    private fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 15000
        while (!condition()) { check(SystemClock.uptimeMillis() < end) { label }; Thread.sleep(40) }
        instrumentation.waitForIdleSync()
    }
    private fun systemNodes(): List<android.view.accessibility.AccessibilityNodeInfo> {
        val all = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        fun collect(node: android.view.accessibility.AccessibilityNodeInfo) {
            all += node
            repeat(node.childCount) { node.getChild(it)?.let(::collect) }
        }
        instrumentation.uiAutomation.rootInActiveWindow?.let(::collect)
        return all
    }
    private fun systemClick(node: android.view.accessibility.AccessibilityNodeInfo) {
        var target = node
        while (!target.isClickable && target.parent != null) target = target.parent
        if (!target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
            // DocumentsUI list rows can handle touch through their ListView even when
            // they expose no working accessibility click action on older Android.
            val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
            check(!bounds.isEmpty)
            val down = android.os.SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0).also { event ->
                    try {
                        event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                        assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
                    } finally { event.recycle() }
                }
            }
        }
    }
    @Test(timeout = 60000) fun crashMetadataExportsThroughRealCreateDocumentPicker() {
        warmDeviceActivity()
        val own = File(context.cacheDir, "crash-export-${UUID.randomUUID()}")
        val store = CrashReports(own)
        val name = "zakocoder-crash-fixture-${UUID.randomUUID()}.json"
        val output = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), name)
        try {
            store.record(IllegalStateException("private fixture message excluded"), true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    WorkbenchMiuixTheme(false) { Surface(Modifier.fillMaxSize().safeDrawingPadding()) { CrashReportsPage({}, store) } }
                } }
                await("Export available") { shown("java.lang.IllegalStateException") }
                click(context.getString(R.string.crash_reports_export))
                await("System create-document picker") { systemNodes().any { it.isEditable } }
                systemNodes().firstOrNull { it.contentDescription?.toString() in setOf("Show roots", "显示根目录", "显示根") }?.let(::systemClick)
                fun downloadsRoot() = systemNodes().firstOrNull { node ->
                    node.text?.toString() in setOf("Downloads", "下载") &&
                        generateSequence(node) { it.parent }.any { it.viewIdResourceName?.endsWith("/roots_list") == true }
                }
                // DocumentsUI may rebuild its root list between accessibility snapshots.
                // Click the visible node we actually observed, before waiting for another frame.
                await("Downloads root list entry") {
                    val root = downloadsRoot()?.takeIf { it.isVisibleToUser && it.isEnabled } ?: return@await false
                    systemClick(root)
                    true
                }
                await("Root drawer closed") { systemNodes().none { it.isVisibleToUser && it.viewIdResourceName?.endsWith("/roots_list") == true } }
                await("Editable destination in DocumentsUI") {
                    val field = systemNodes().firstOrNull { it.isEditable && it.isVisibleToUser && it.isEnabled } ?: return@await false
                    field.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT,
                        android.os.Bundle().apply { putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, name) })
                }
                await("Save named crash report") {
                    val nodes = systemNodes()
                    if (nodes.none { it.isEditable && it.text?.toString() == name }) return@await false
                    val save = nodes.firstOrNull { it.text?.toString()?.uppercase() in setOf("SAVE", "保存") && it.isVisibleToUser && it.isEnabled }
                        ?: return@await false
                    systemClick(save)
                    true
                }
                await("Exported own fixture") { output.isFile && output.length() > 0 }
                assertEquals(store.snapshot(), output.readText())
                assertFalse(output.readText().contains("private fixture message excluded"))
                assertFalse(shown(context.getString(R.string.crash_reports_failed)))
            }
        } finally { output.delete(); own.deleteRecursively() }
    }
    @Test(timeout = 90000) fun dayAndNightViewDetailAndClear() {
        warmDeviceActivity()
        val own = File(context.cacheDir, "crash-ui-${UUID.randomUUID()}")
        val store = CrashReports(own)
        var dark by mutableStateOf(false)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for (night in listOf(false, true)) {
                    store.record(IllegalStateException("fixture message must not be recorded"), true)
                    main { dark = night }
                    scenario.onActivity { activity -> activity.setContent {
                        CompositionLocalProvider(LocalWorkbenchDark provides dark) {
                            WorkbenchMiuixTheme(dark) {
                                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                                    key(dark) { CrashReportsPage({}, store) }
                                }
                            }
                        }
                    } }
                    await("Crash record visible") { shown("java.lang.IllegalStateException") }
                    assertFalse(shown("fixture message must not be recorded"))
                    Thread.sleep(500)
                    val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                    try {
                        val directory = File(context.cacheDir, "ui-review/crashes").apply { mkdirs() }
                        File(directory, "${if (night) "night" else "day"}-records.png").outputStream().use {
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                    } finally { bitmap.recycle() }
                    click("java.lang.IllegalStateException")
                    await("Metadata detail visible") { shown("\"mainThread\"") }
                    await("Detail window focused") { main {
                        WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown }?.hasWindowFocus() == true
                    } }
                    instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    await("Detail closed") { !shown("\"mainThread\"") }
                    click(context.getString(R.string.crash_reports_clear))
                    await("Clear confirmation visible") { shown(context.getString(R.string.crash_reports_clear_confirm)) }
                    click(context.getString(R.string.remove))
                    await("Records cleared") { shown(context.getString(R.string.crash_reports_empty)) }
                    assertEquals("[]", store.snapshot())
                }
            }
        } finally { own.deleteRecursively() }
    }
}
