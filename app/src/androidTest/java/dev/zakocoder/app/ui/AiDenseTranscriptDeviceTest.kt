package dev.zakocoder.app.ui

import android.os.SystemClock
import android.view.Choreographer
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.warmDeviceActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/** Generated dense transcript, coarse main-thread stall budget and lossless full-text escape. */
class AiDenseTranscriptDeviceTest {
    @Test(timeout = 180000) fun denseTableCanBeScrolledPastAndFullTextRetainsItsTail() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val ui = UpgradeUiHarness()
        val columns = 24
        val source = buildString {
            append("| READING_TABLE |" + " col |".repeat(columns - 1) + "\n")
            append("|---".repeat(columns) + "|\n")
            repeat(80) { row -> append("|" + (0 until columns).joinToString("|") { "R${row}C$it" } + "|\n") }
            append("\nFULL_TEXT_TAIL\n")
        }
        val maxGap = AtomicLong()
        var previous = 0L
        var running = true
        val monitor = object : Choreographer.FrameCallback {
            override fun doFrame(time: Long) {
                if (previous != 0L) maxGap.accumulateAndGet((time - previous) / 1000000, ::maxOf)
                previous = time
                if (running) Choreographer.getInstance().postFrameCallback(this)
            }
        }
        warmDeviceActivity()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                for (dark in listOf(false, true)) {
                    val list = AtomicReferenceBox<androidx.compose.foundation.lazy.LazyListState>()
                    instrumentation.runOnMainSync {
                        maxGap.set(0); previous = 0
                        Choreographer.getInstance().removeFrameCallback(monitor)
                        Choreographer.getInstance().postFrameCallback(monitor)
                    }
                    scenario.onActivity { activity -> activity.setContent {
                        CompositionLocalProvider(LocalWorkbenchDark provides dark) {
                            WorkbenchMiuixTheme(dark) {
                                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                                    key(dark) {
                                        val state = rememberLazyListState()
                                        SideEffect { list.value = state }
                                        LazyColumn(Modifier.fillMaxSize(), state = state) {
                                            item { AiMarkdown(source) {} }
                                            items(80) { Text("FOLLOWING_MESSAGE_$it") }
                                        }
                                    }
                                }
                            }
                        }
                    } }
                    // Let the asynchronously parsed document actually compose before measuring scroll.
                    ui.await("Dense table rendered") { ui.has("READING_TABLE") || list.value != null }
                    SystemClock.sleep(2500)
                    instrumentation.waitForIdleSync()
                    val initial = maxGap.get()
                    val start = SystemClock.uptimeMillis()
                    repeat(3) {
                        instrumentation.runOnMainSync { }
                        runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { list.value!!.scrollToItem(60); list.value!!.scrollToItem(0) } }
                    }
                    instrumentation.waitForIdleSync()
                    val elapsed = SystemClock.uptimeMillis() - start
                    println("DENSE_TRANSCRIPT dark=$dark initialMaxGapMs=$initial scrollBatchMs=$elapsed maxGapMs=${maxGap.get()}")
                    val baseline = InstrumentationRegistry.getArguments().getString("readingPerformanceBaseline") == "true"
                    if (!baseline) {
                        assertTrue("Dense transcript must not freeze the main thread for two seconds", maxGap.get() < 2000)
                        ui.await("Bounded preview labelled") { ui.has(context.getString(R.string.ai_markdown_partial, AiTextPages.preview(source).length, source.length)) }
                        ui.capture("dense-transcript/${if (dark) "night" else "day"}-preview")
                        ui.click(R.string.ai_full_text_open)
                        ui.click(R.string.ai_full_text_last)
                        val tailFound = java.util.concurrent.atomic.AtomicBoolean()
                        instrumentation.runOnMainSync {
                            fun collect(node: androidx.compose.ui.semantics.SemanticsNode) {
                                if (node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.any { "FULL_TEXT_TAIL" in it.text } == true) tailFound.set(true)
                                node.children.forEach(::collect)
                            }
                            fun visit(view: android.view.View) {
                                if (!view.isShown) return
                                if (view is androidx.compose.ui.platform.ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
                                if (view is android.view.ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
                            }
                            android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::visit)
                        }
                        assertTrue("Last page must retain the original tail", tailFound.get())
                        ui.capture("dense-transcript/${if (dark) "night" else "day"}-tail")
                    }
                }
            } finally {
                instrumentation.runOnMainSync { running = false; Choreographer.getInstance().removeFrameCallback(monitor) }
            }
        }
    }
    @Test fun newlineHeavyUserMessagesKeepTheFullSnapshotOutsideTheScrollingPreview() {
        warmDeviceActivity()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val ui = UpgradeUiHarness()
        val source = "user draft line\n".repeat(900) + "USER_ORIGINAL_TAIL"
        val entry = dev.zakocoder.app.ai.AiEntry("user-layout-fixture", source, role = dev.zakocoder.app.ai.AiRole.User, turn = 1)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (dark in listOf(false, true)) {
                scenario.onActivity { activity -> activity.setContent {
                    CompositionLocalProvider(LocalWorkbenchDark provides dark) {
                        WorkbenchMiuixTheme(dark) {
                            Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                                key(dark) { LazyColumn { item { AiMessage(entry, null, {}, {}) } } }
                            }
                        }
                    }
                } }
                ui.await("User preview clearly labelled") { ui.has(context.getString(R.string.ai_markdown_partial, AiTextPages.preview(source).length, source.length)) }
                ui.capture("dense-transcript/${if (dark) "night" else "day"}-user-preview")
                ui.click(R.string.ai_full_text_open)
                ui.click(R.string.ai_full_text_last)
                val last = AiTextPages.ranges(source).last()
                ui.await("Original user text remains complete") { ui.has(context.getString(R.string.ai_full_text_range, last.first + 1, last.last + 1, source.length)) }
                ui.capture("dense-transcript/${if (dark) "night" else "day"}-user-full")
            }
        }
    }

    private class AtomicReferenceBox<T> { @Volatile var value: T? = null }
}
