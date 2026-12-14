package dev.zakocoder.app.ui

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/** Optional local measurement on an isolated UI test. Never records text, URLs, prompts or screenshots. */
internal class ReadingFrameSample private constructor(private val window: Window) : AutoCloseable {
    private val thread = HandlerThread("reading-samples").apply { start() }
    private val handler = Handler(thread.looper)
    private val hz = requireNotNull(window.decorView.display).refreshRate.toDouble()
    private val frames = mutableListOf<Long>()
    private var dropped = 0
    private var peak = 0L
    private val observer = Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
        val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        if (duration > 0 && frames.size < 20000) frames.add(duration)
        dropped += lost
        val runtime = Runtime.getRuntime()
        peak = maxOf(peak, runtime.totalMemory() - runtime.freeMemory())
    }
    private val start = SystemClock.elapsedRealtimeNanos()
    private val milestones = linkedMapOf<String, Double>()
    init { window.addOnFrameMetricsAvailableListener(observer, handler) }
    fun mark(key: String) { milestones[key] = (SystemClock.elapsedRealtimeNanos() - start) / 1e6 }
    override fun close() {
        window.removeOnFrameMetricsAvailableListener(observer)
        thread.quitSafely()
    }

    fun report(dark: Boolean, drift: Float, outerDrift: Float) {
        val done = CountDownLatch(1)
        val snapshot = JSONObject()
        handler.post {
            try {
                val ordered = frames.sorted()
                if (ordered.isNotEmpty()) {
                    val budget = 1e9 / hz
                    snapshot.put("frames", ordered.size).put("refresh_hz", hz).put("dropped_samples", dropped)
                        .put("p95_ms", ordered[ceil(.95 * ordered.size).toInt() - 1] / 1e6)
                        .put("over_frame_budget_ratio", ordered.count { it > budget }.toDouble() / ordered.size)
                        .put("sampled_peak_java_heap_bytes", peak)
                }
            } finally { done.countDown() }
        }
        check(done.await(5, TimeUnit.SECONDS) && snapshot.has("frames"))
        snapshot.put("inner_drift_px", drift.toDouble()).put("outer_drift_scroll_units", outerDrift.toDouble())
            .put("device", android.os.Build.MODEL).put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("milestones_ms", JSONObject(milestones)).put("dark", dark)
        val base = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val theme = if (dark) "night" else "day"
        File(base, "performance/reading-$theme.json").apply { parentFile!!.mkdirs() }.writeText(snapshot.toString(2))
    }
    companion object {
        fun start(window: Window): ReadingFrameSample? {
            if (InstrumentationRegistry.getArguments().getString("readingFrames") != "true") return null
            check(window.context.packageName.endsWith(".runtimecheck"))
            return ReadingFrameSample(window)
        }
    }
}
