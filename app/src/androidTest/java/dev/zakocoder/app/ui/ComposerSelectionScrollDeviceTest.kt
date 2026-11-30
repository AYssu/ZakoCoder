package dev.zakocoder.app.ui

import android.content.ClipboardManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.warmDeviceActivity
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/** Actual long press, native selection handle dragged above the four-line editor, then Copy. */
class ComposerSelectionScrollDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val ui = UpgradeUiHarness()
    private val rootOffsets = java.util.IdentityHashMap<SemanticsNode, Offset>()
    private fun <T> nodes(block: (List<SemanticsNode>) -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync {
            val all = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode, offset: Offset) { all += node; rootOffsets[node] = offset; node.children.forEach { collect(it, offset) } }
            fun visit(view: View) {
                if (!view.isShown) return
                if (view is ViewRootForTest) {
                    val location = IntArray(2).also(view::getLocationOnScreen)
                    collect(view.semanticsOwner.unmergedRootSemanticsNode, Offset(location[0].toFloat(), location[1].toFloat()))
                }
                if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
            }
            WindowInspector.getGlobalWindowViews().forEach(::visit)
            result.set(block(all))
        }
        return result.get()
    }
    private fun field(all: List<SemanticsNode>) = all.single { it.config.getOrNull(SemanticsActions.SetText) != null }
    private fun inject(start: Long, action: Int, point: Offset) {
        MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, point.x, point.y, 0).also {
            try { it.source = android.view.InputDevice.SOURCE_TOUCHSCREEN; assertTrue(instrumentation.uiAutomation.injectInputEvent(it, true)) } finally { it.recycle() }
        }
    }
    private fun screenBounds(node: SemanticsNode): androidx.compose.ui.geometry.Rect {
        return node.boundsInRoot.translate(requireNotNull(rootOffsets[node]))
    }
    private fun handle(): Offset? = nodes { all -> all.firstOrNull { node -> node.config.any {
        it.key.name == "SelectionHandleInfo" && "SelectionStart" in it.value.toString() && "visible=true" in it.value.toString()
    } }?.let { screenBounds(it).center } }
    @Test(timeout = 90000) fun longSelectionCanExtendUpwardBeyondTheInitiallyVisibleLines() {
        warmDeviceActivity()
        val source = (0 until 350).joinToString("\n") { "line${it.toString().padStart(3, '0')} selectable draft words" }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (dark in listOf(false, true)) {
                val editor = TextFieldState(source, TextRange(source.length))
                scenario.onActivity { activity ->
                    activity.setContent {
                    // Each theme uses a fresh editor; reset its remembered scroll/gesture state too.
                    key(dark) { CompositionLocalProvider(LocalWorkbenchDark provides dark) {
                        WorkbenchMiuixTheme(dark) {
                            Surface(Modifier.fillMaxSize().safeDrawingPadding().imePadding().testTag("selection-$dark")) {
                                Column(Modifier.fillMaxSize().padding(16.dp)) {
                                    Spacer(Modifier.weight(1f))
                                    AiComposerDock(editor.text.toString(), {}, true, false, false, false, false,
                                        {}, {}, editor = editor, configuration = { Spacer(Modifier.weight(1f)) })
                                }
                            }
                        }
                    }
                } } }
                ui.await("Stateful composer mounted") { nodes { all -> all.any { it.config.getOrNull(SemanticsActions.SetText) != null } && all.any { it.config.getOrNull(SemanticsProperties.TestTag) == "selection-$dark" } } }
                nodes { all -> assertTrue(field(all).config[SemanticsActions.RequestFocus].action!!.invoke()) }
                ui.await("Keyboard resized editor") {
                    val visible = java.util.concurrent.atomic.AtomicBoolean()
                    scenario.onActivity { activity ->
                        val insets = androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)
                        visible.set(insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true &&
                            insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom > 0)
                    }
                    visible.get()
                }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(350)
                val bounds = nodes { screenBounds(field(it)) }
                val point = Offset(bounds.left + 60, bounds.center.y)
                val down = SystemClock.uptimeMillis()
                inject(down, MotionEvent.ACTION_DOWN, point)
                SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 200)
                inject(down, MotionEvent.ACTION_UP, point)
                try { ui.await("Native start selection handle") { handle() != null } } catch (error: Throwable) {
                    ui.capture("composer-selection/failure")
                    println("SELECTION_DEBUG selection=${editor.selection} bounds=$bounds handles=" + nodes { all -> all.flatMap { node -> node.config.filter { it.key.name.contains("Handle") }.map { "${it.key.name}:${it.value}" } } })
                    throw error
                }
                val before = editor.selection
                assertFalse(before.collapsed)
                assertTrue("Selection starts near the end of the long input", before.min > source.length / 2)
                ui.capture("composer-selection/${if (dark) "night" else "day"}-selected")
                val dragBounds = nodes { screenBounds(field(it)) }
                val start = requireNotNull(handle())
                val drag = SystemClock.uptimeMillis()
                inject(drag, MotionEvent.ACTION_DOWN, start)
                for (step in 1..50) {
                    val y = start.y + (dragBounds.top - 60 - start.y) * (step.coerceAtMost(15) / 15f)
                    inject(drag, MotionEvent.ACTION_MOVE, Offset(start.x, y - (step - 15).coerceAtLeast(0)))
                    SystemClock.sleep(30)
                }
                inject(drag, MotionEvent.ACTION_UP, Offset(start.x, dragBounds.top - 95))
                ui.capture("composer-selection/after-drag")
                ui.await("Selection extends through upward auto-scroll") { editor.selection.min < before.min - 100 }
                assertEquals(source, editor.text.toString())
                val extendedChars = before.min - editor.selection.min
                val selected = source.substring(editor.selection.min, editor.selection.max)
                assertTrue(selected.length > 100)
                ui.capture("composer-selection/${if (dark) "night" else "day"}-scrolled")
                nodes { all ->
                    val copy = field(all).config.getOrNull(SemanticsActions.CopyText)
                    assertNotNull("Native text editor exposes Copy", copy)
                    assertTrue(copy!!.action!!.invoke())
                }
                ui.await("Copy matches expanded selection") {
                    context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString() == selected
                }
                println("COMPOSER_SELECTION dark=$dark extendedChars=$extendedChars copiedChars=${selected.length}")
            }
        }
    }
}
