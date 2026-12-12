package dev.zakocoder.app

import android.content.Context
import android.content.ContextWrapper
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.settings.SettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Controller-only timings. Local cases never read saved user providers; live case requires an explicit argument. */
class AiSendPerformanceDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val base = instrumentation.targetContext

    @Test(timeout = 600000) fun isolatedSendAcrossRetainedContextSizes() = runBlocking {
        val label = InstrumentationRegistry.getArguments().getString("sendPerformanceLabel", "baseline")
        require(label.matches(Regex("[A-Za-z0-9_-]{1,48}")))
        val report = JSONObject().put("label", label).put("controller_only", true)
            .put("clock", "elapsedRealtimeNanos").put("context_unit", "UTF-16 characters")
            .put("cold_definition", "First measured request of each controller; only first case may be process-cold")
            .put("frame_note", "Choreographer callback intervals, not rendered UI frame durations")
            .put("memory_note", "Before/after process PSS and Java heap; not an allocation or peak-memory profile")
        val cases = JSONArray()
        report.put("cases", cases)
        try {
            for (chars in listOf(0, 1024 * 1024, 4 * 1024 * 1024)) {
                withContext(Dispatchers.IO) { AiDeviceTest.Fixture(base, timeoutSeconds = 90, readTimeoutSeconds = 60) }.use { fixture ->
                    val owned = ownedContext(fixture)
                    val roots = File(fixture.root, "projects").apply { mkdirs() }
                    val dispatcher = TimedDispatcher()
                    fixture.server.dispatcher = dispatcher
                    val seeds = withContext(Dispatchers.IO) {
                        val profile = fixture.config.catalog().active ?: error("Missing fixture profile")
                        fixture.config.saveProfile(AiModelDraft(profile.id, profile.name, profile.endpoint, profile.model, null,
                            profile.parameters, AiContextOptions(autoCompress = false, contextWindowTokens = 2097152),
                            protocol = profile.protocol))
                        AiGlobalSkills(owned).save(AiGlobalSkills.Selection(AiBuiltinSkills.defaults, onDemand = true))
                        List(3) {
                            val project = UUID.randomUUID().toString()
                            File(roots, project).mkdirs()
                            val seed = seed(project, chars)
                            fixture.history.save(project, seed)
                            Triple(project, seed.conversationId, seed.contextTurns.sumOf(String::length))
                        }
                    }
                    val ai = withContext(Dispatchers.Main) {
                        AiController(owned, { File(roots, it) }, { _, _ -> false },
                            { _, _ -> error("No command expected") }, {}, {}, fixture.transport, fixture.config,
                            permissionStore = AiPermissionStore(owned), history = fixture.history)
                    }
                    try {
                        await("Fixture model configured") { ai.state.value.configured && !ai.models.state.value.loading }
                        for ((repeat, seeded) in seeds.withIndex()) {
                            withContext(Dispatchers.Main) { ai.select(seeded.first) }
                            await("Seed history restored") {
                                val state = ai.state.value
                                state.projectId == seeded.first && state.conversationId == seeded.second &&
                                    !state.permissionsLoading && !state.skillsLoading && !state.restoring
                            }
                            assertFalse("Seed must decode", ai.state.value.historyError)
                            assertEquals(chars, ai.state.value.contextTurns.sumOf(String::length))
                            val result = measure(ai, dispatcher).put("requested_context_chars", chars)
                                .put("restored_context_chars", seeded.third).put("repeat", repeat + 1)
                                .put("controller_first_request", repeat == 0)
                            cases.put(result)
                            save(label, report)
                            Log.i("AiSendPerf", result.toString())
                            assertEquals(AiPhase.Completed.name, result.getString("phase"))
                            assertTrue("Local request received", result.getDouble("request_arrival_ms") >= 0)
                            assertTrue("First text observed", result.getDouble("first_text_observed_ms") >= 0)
                            assertEquals("One ordinary request; no compression", 1, ai.state.value.requests.size)
                            assertEquals(0, ai.state.value.contextCompactions)
                            delay(250)
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main) { ai.stop() }
                        withContext(NonCancellable) {
                            withTimeoutOrNull(10000) { while (ai.state.value.active) delay(20) }
                            // There is no production close API. Cancel only these two fixture-owned scopes.
                            withContext(Dispatchers.Main) {
                                cancelOwnedScope(ai)
                                cancelOwnedScope(ai.models)
                            }
                            withContext(Dispatchers.IO) {
                                listOf("onboarding", "onboarding-v1", "development-settings").forEach {
                                    base.deleteSharedPreferences("${fixture.token}-$it")
                                }
                            }
                        }
                    }
                }
            }
        } finally { withContext(NonCancellable) { save(label, report) } }
    }

    /** Explicitly opt in: reads the current provider and proxy only, with isolated projects/history/permissions. */
    @Test(timeout = 240000) fun liveCurrentProviderTiming() = runBlocking {
        assumeTrue("Requires -e send_live_benchmark true", InstrumentationRegistry.getArguments()
            .getString("send_live_benchmark") == "true")
        val report = JSONObject().put("label", "live").put("controller_only", true)
            .put("clock", "elapsedRealtimeNanos").put("request_limit", 1)
            .put("first_event_note", "Transport diagnostic time; first observed UI text is measured separately")
        val fixture = withContext(Dispatchers.IO) { AiDeviceTest.Fixture(base) }
        fixture.use {
            val owned = ownedContext(fixture)
            val project = UUID.randomUUID().toString()
            val root = File(fixture.root, "live-project").apply { mkdirs() }
            val permissions = AiPermissionStore(owned)
            val provider = AiConfigStore(base)
            val runtimeProxy = withContext(Dispatchers.IO) { SettingsRepository(base).proxyForRuntime() }
            withContext(Dispatchers.IO) {
                permissions.save(project, AiPolicy(AiPermission.Deny, emptyMap()))
                AiGlobalSkills(owned).save(AiGlobalSkills.Selection(emptyList(), onDemand = true))
            }
            val ai = withContext(Dispatchers.Main) {
                AiController(owned, { root }, { _, _ -> false }, { _, _ -> error("Tools denied") }, {}, {},
                    ChatTransport(maxAttempts = 1), provider, permissionStore = permissions,
                    history = fixture.history, proxy = { runtimeProxy }).also {
                    it.taskLimits = AiTaskLimits(requests = 1, elapsedMs = 180000)
                    it.select(project)
                }
            }
            val started = AtomicLong(0)
            val firstText = AtomicLong(0)
            val firstRequest = AtomicLong(0)
            val done = AtomicLong(0)
            val toolsAttempted = AtomicLong(0)
            val monitor = MainMonitor(started)
            var observer: Job? = null
            var sendEntered = 0L
            var sendReturned = 0L
            var cpuBefore = 0L
            try {
                await("Live isolated context ready") {
                    ai.state.value.configured && !ai.models.state.value.loading &&
                        ai.state.value.projectId == project && !ai.state.value.permissionsLoading &&
                        !ai.state.value.skillsLoading && !ai.state.value.restoring
                }
                assertEquals(AiPermission.Deny, ai.state.value.policy.default)
                observer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    ai.state.collect { state ->
                        if (started.get() > 0) {
                            if (state.requests.isNotEmpty()) firstRequest.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
                            if (state.timeline.any { it.role == AiRole.Assistant && it.text.isNotEmpty() })
                                firstText.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
                            if (state.drafts.isNotEmpty() || state.events.isNotEmpty() || state.toolCount > 0) {
                                toolsAttempted.compareAndSet(0, 1)
                                withContext(Dispatchers.Main) { ai.stop() }
                            }
                            if (!state.active) done.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
                        }
                    }
                }
                withContext(Dispatchers.Main) { monitor.start() }
                delay(200)
                report.put("memory_before", memory())
                cpuBefore = android.os.Process.getElapsedCpuTime()
                started.set(SystemClock.elapsedRealtimeNanos())
                withContext(Dispatchers.Main) {
                    sendEntered = SystemClock.elapsedRealtimeNanos()
                    assertTrue("Live request admitted", ai.send("Reply exactly OK. Do not call any tools."))
                    sendReturned = SystemClock.elapsedRealtimeNanos()
                }
                val finished = withTimeoutOrNull(180000) {
                    while (ai.state.value.active) delay(10)
                    while (done.get() == 0L) delay(10)
                    true
                } == true
                report.put("deadline_reached", !finished)
                if (!finished) withContext(Dispatchers.Main) { ai.stop() }
            } finally {
                withContext(NonCancellable) {
                    val measuredEnd = SystemClock.elapsedRealtimeNanos()
                    withContext(Dispatchers.Main) { monitor.stop(); ai.stop() }
                    observer?.cancelAndJoin()
                    val state = ai.state.value
                    val request = state.requests.lastOrNull()
                    report.put("send_dispatch_wait_ms", if (sendEntered > 0) millis(sendEntered - started.get()) else JSONObject.NULL)
                        .put("send_sync_ms", if (sendReturned > 0) millis(sendReturned - sendEntered) else JSONObject.NULL)
                        .put("first_request_observed_ms", delta(firstRequest.get(), started.get()))
                        .put("request_started_epoch_ms", request?.started ?: JSONObject.NULL)
                        .put("request_first_event_ms", request?.firstEvent ?: JSONObject.NULL)
                        .put("request_first_text_ms", request?.firstText ?: JSONObject.NULL)
                        .put("request_elapsed_ms", request?.elapsed ?: JSONObject.NULL)
                        .put("first_text_observed_ms", delta(firstText.get(), started.get()))
                        .put("task_observed_ms", if (started.get() > 0) delta(done.get().takeIf { it > 0 } ?: measuredEnd, started.get()) else JSONObject.NULL)
                        .put("process_cpu_ms", if (cpuBefore > 0) android.os.Process.getElapsedCpuTime() - cpuBefore else JSONObject.NULL)
                        .put("memory_after", memory()).put("main", monitor.json())
                        .put("tools_attempted", toolsAttempted.get() > 0).put("requests", state.requests.size)
                        .put("http_status", request?.status ?: JSONObject.NULL).put("phase", state.phase.name)
                        .put("failure", (request?.failure ?: state.failureKind)?.name ?: JSONObject.NULL)
                    save("live", report)
                    Log.i("AiSendPerf", report.toString())
                    withTimeoutOrNull(10000) { while (ai.state.value.active) delay(20) }
                    withContext(Dispatchers.Main) { cancelOwnedScope(ai); cancelOwnedScope(ai.models) }
                    withContext(Dispatchers.IO) {
                        listOf("onboarding", "onboarding-v1", "development-settings").forEach {
                            base.deleteSharedPreferences("${fixture.token}-$it")
                        }
                    }
                }
            }
        }
    }

    private fun ownedContext(fixture: AiDeviceTest.Fixture): Context = object : ContextWrapper(base) {
        override fun getFilesDir() = File(fixture.root, "owned/files").apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(fixture.root, "owned/private").apply { mkdirs() }
        override fun getCacheDir() = File(fixture.root, "owned/cache").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences("${fixture.token}-$name", mode)
    }

    private fun seed(project: String, chars: Int): AiState {
        if (chars == 0) return AiState(projectId = project, skillsInitialized = true)
        val turn = JSONArray().put(JSONObject().put("role", "user").put("content", "Fixture retained input"))
            .put(JSONObject().put("role", "assistant").put("content", ""))
        val overhead = turn.toString().length
        turn.getJSONObject(1).put("content", "x".repeat(chars - overhead))
        val encoded = turn.toString()
        check(encoded.length == chars)
        return AiState(projectId = project, turn = 1, phase = AiPhase.Completed, skillsInitialized = true,
            timeline = listOf(AiEntry(UUID.randomUUID().toString(), "Fixture retained input", role = AiRole.User, turn = 1),
                AiEntry(UUID.randomUUID().toString(), "Fixture archived reply", role = AiRole.Assistant, turn = 1)),
            contextTurns = listOf(encoded), contextChars = encoded.length,
            turnTimings = listOf(AiTurnTiming(1, 1, 2)), turnStatistics = listOf(AiTurnStatistics(1)))
    }

    private suspend fun measure(ai: AiController, dispatcher: TimedDispatcher): JSONObject = coroutineScope {
        val firstText = AtomicLong(0)
        val completed = AtomicLong(0)
        val start = AtomicLong(0)
        dispatcher.arrival.set(0)
        dispatcher.requestBytes.set(0)
        val collector = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            ai.state.collect { state ->
                if (start.get() > 0) {
                    if (state.timeline.lastOrNull { it.role == AiRole.Assistant }?.text == "PERF_OK")
                        firstText.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
                    if (!state.active && state.phase == AiPhase.Completed)
                        completed.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
                }
            }
        }
        val monitor = MainMonitor(start)
        withContext(Dispatchers.Main) { monitor.start() }
        delay(200)
        val before = memory()
        val cpuBefore = android.os.Process.getElapsedCpuTime()
        var sendEntered = 0L
        var sendReturned = 0L
        try {
            start.set(SystemClock.elapsedRealtimeNanos())
            withContext(Dispatchers.Main) {
                sendEntered = SystemClock.elapsedRealtimeNanos()
                assertTrue("Real send admitted", ai.send("Reply PERF_OK only; do not call any tools."))
                sendReturned = SystemClock.elapsedRealtimeNanos()
            }
            await("Task completed") { !ai.state.value.active }
            await("Observation collector finished") { completed.get() > 0 && firstText.get() > 0 }
            val cpuAfter = android.os.Process.getElapsedCpuTime()
            val after = memory()
            withContext(Dispatchers.Main) { monitor.stop() }
            val state = ai.state.value
            val request = state.requests.lastOrNull()
            JSONObject().put("send_dispatch_wait_ms", millis(sendEntered - start.get()))
                .put("send_sync_ms", millis(sendReturned - sendEntered))
                .put("request_arrival_ms", delta(dispatcher.arrival.get(), start.get()))
                .put("first_text_observed_ms", delta(firstText.get(), start.get()))
                .put("completed_observed_ms", delta(completed.get(), start.get()))
                .put("request_first_event_ms", request?.firstEvent ?: JSONObject.NULL)
                .put("request_first_text_ms", request?.firstText ?: JSONObject.NULL)
                .put("request_elapsed_ms", request?.elapsed ?: JSONObject.NULL)
                .put("request_body_bytes", dispatcher.requestBytes.get())
                .put("process_cpu_ms", cpuAfter - cpuBefore).put("memory_before", before).put("memory_after", after)
                .put("main", monitor.json()).put("phase", state.phase.name)
                .put("failure", state.failureKind?.name ?: JSONObject.NULL)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { monitor.stop() }
            collector.cancelAndJoin()
        }
    }

    private class TimedDispatcher : Dispatcher() {
        val arrival = AtomicLong(0)
        val requestBytes = AtomicLong(0)
        override fun dispatch(request: RecordedRequest): MockResponse {
            arrival.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
            requestBytes.set(request.bodySize)
            return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"PERF_OK\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n")
        }
    }

    private class MainMonitor(private val start: AtomicLong) : Choreographer.FrameCallback, Runnable {
        private val handler = Handler(Looper.getMainLooper())
        private val choreographer get() = Choreographer.getInstance()
        private val frames = mutableListOf<Long>()
        private val heartbeats = mutableListOf<Long>()
        private var previousFrame = 0L
        private var previousBeat = 0L
        private var running = false
        fun start() { running = true; choreographer.postFrameCallback(this); handler.post(this) }
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val now = SystemClock.elapsedRealtimeNanos()
            if (start.get() > 0 && previousFrame > 0) frames += now - previousFrame
            previousFrame = now
            choreographer.postFrameCallback(this)
        }
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtimeNanos()
            if (start.get() > 0 && previousBeat > 0) heartbeats += now - previousBeat
            previousBeat = now
            handler.postDelayed(this, 8)
        }
        fun stop() { running = false; choreographer.removeFrameCallback(this); handler.removeCallbacks(this) }
        fun json(): JSONObject {
            fun stats(values: List<Long>): JSONObject {
                val sorted = values.sorted()
                return JSONObject().put("samples", sorted.size)
                    .put("max_gap_ms", millis(sorted.lastOrNull() ?: 0))
                    .put("p95_gap_ms", millis(sorted.getOrNull(((sorted.size - 1) * .95).toInt().coerceAtLeast(0)) ?: 0))
                    .put("gaps_over_32ms", values.count { it > 32_000_000 })
                    .put("gaps_over_100ms", values.count { it > 100_000_000 })
            }
            return JSONObject().put("choreographer", stats(frames)).put("handler_8ms", stats(heartbeats))
        }
    }

    private suspend fun memory(): JSONObject = withContext(Dispatchers.IO) {
        val info = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        val runtime = Runtime.getRuntime()
        JSONObject().put("total_pss_kib", info.totalPss).put("private_dirty_kib", info.totalPrivateDirty)
            .put("java_heap_used_bytes", runtime.totalMemory() - runtime.freeMemory())
            .put("java_heap_committed_bytes", runtime.totalMemory()).put("java_heap_max_bytes", runtime.maxMemory())
            .put("native_heap_bytes", Debug.getNativeHeapAllocatedSize())
    }

    private suspend fun save(label: String, report: JSONObject) = withContext(Dispatchers.IO) {
        File(base.cacheDir, "performance/send-$label.json").apply { parentFile!!.mkdirs() }.writeText(report.toString(2))
    }

    private suspend fun await(label: String, condition: () -> Boolean) {
        try { withTimeout(90000) { while (!condition()) delay(10) } }
        catch (failure: TimeoutCancellationException) { throw AssertionError(label, failure) }
    }

    private fun cancelOwnedScope(owner: Any) {
        val field = owner.javaClass.getDeclaredField("scope").apply { isAccessible = true }
        (field.get(owner) as CoroutineScope).cancel()
    }

    companion object {
        private fun millis(nanos: Long) = nanos / 1_000_000.0
        private fun delta(end: Long, start: Long) = if (end == 0L) -1.0 else millis(end - start)
    }
}
