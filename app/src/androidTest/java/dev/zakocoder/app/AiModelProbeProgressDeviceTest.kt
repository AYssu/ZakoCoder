package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class AiModelProbeProgressDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private suspend fun main(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
    private suspend fun await(check: () -> Boolean) = withTimeout(15000) { while (!check()) delay(20) }
    private fun draft(f: AiDeviceTest.Fixture) = AiModelDraft("legacy", "probe-check", f.server.url("/v1").toString(), "fixture-code", null)

    @Test(timeout = 60000) fun progressArrivesBeforeCompletionAndCancellationPreservesIt() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            lateinit var models: AiModelsController
            main { models = AiModelsController(context, f.config, f.transport, { false }, {}) }
            await { !models.state.value.loading }
            f.enqueue("Receiving a streamed test reply. ".repeat(20), calls = listOf(AiCall("probe", "connection_probe", "{\"ack\":\"ok\"}")), delayMillis = 35)
            main { models.test(draft(f)) }
            await { models.state.value.probeProgress?.preview?.isNotEmpty() == true }
            assertEquals(AiProbe.Testing, models.state.value.probe)
            val partial = models.state.value.probeProgress!!
            assertEquals(200, partial.status); assertTrue(partial.events > 0); assertNotNull(partial.firstEventMs)
            main { models.stopProbe() }
            assertEquals(AiProbe.Cancelled, models.state.value.probe)
            assertTrue(models.state.value.probeProgress!!.preview.isNotEmpty())
            delay(300)
            assertEquals(AiProbe.Cancelled, models.state.value.probe)
            main { models.cancelProbe() }
            assertNull(models.state.value.probeProgress)
            assertEquals(AiProbe.Idle, models.state.value.probe)
        }
    }

    @Test(timeout = 60000) fun toolArgumentsAndRejectedResponseBodiesAreVisibleAndRedacted() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            lateinit var models: AiModelsController
            main { models = AiModelsController(context, f.config, f.transport, { false }, {}) }
            await { !models.state.value.loading }
            f.enqueue("test-only-placeholder", calls = listOf(AiCall("probe", "connection_probe", "{\"ack\":\"ok\"}")), delayMillis = 1)
            main { models.test(draft(f)) }; await { !models.state.value.probing }
            assertEquals(AiProbe.Passed, models.state.value.probe)
            val progress = models.state.value.probeProgress!!
            assertTrue(progress.preview.contains("connection_probe")); assertTrue(progress.preview.contains("ack"))
            assertTrue(progress.preview.contains("[REDACTED]")); assertFalse(progress.toString().contains("test-only-placeholder"))
            assertTrue(progress.argumentChars > 0)
            f.server.takeRequest(2, TimeUnit.SECONDS)
            f.server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"API key rejected: test-only-placeholder","code":"invalid_api_key"}}"""))
            main { models.test(draft(f)) }; await { !models.state.value.probing }
            assertEquals(AiProbe.Failed, models.state.value.probe)
            assertEquals(401, models.state.value.probeProgress!!.status)
            assertEquals("", models.state.value.probeProgress!!.preview)
            assertTrue(models.state.value.probeProgress!!.responseBody.contains("invalid_api_key"))
            assertTrue(models.state.value.probeProgress!!.responseBody.contains("[REDACTED]"))
            assertFalse(models.state.value.toString().contains("test-only-placeholder"))
            main { models.cancelProbe() }
        }
    }
    @Test(timeout = 60000) fun rejectedPlainTextLargeAndEmptyBodiesKeepStatusAndDoNotReuseEarlierBody() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            lateinit var models: AiModelsController
            main { models = AiModelsController(context, f.config, f.transport, { false }, {}) }
            await { !models.state.value.loading }
            listOf(403 to "<html>Account disabled</html>", 400 to "Too many tokens".repeat(10000), 404 to "").forEach { (status, body) ->
                f.server.enqueue(MockResponse().setResponseCode(status).setBody(body))
                main { models.test(draft(f)) }; await { !models.state.value.probing }
                val progress = models.state.value.probeProgress!!
                assertEquals(AiProbe.Failed, models.state.value.probe)
                assertEquals(status, progress.status)
                assertEquals(body.take(4000), progress.responseBody)
                assertEquals(body.length > 4000, progress.responseTruncated)
            }
            main { models.cancelProbe() }
            assertNull(models.state.value.probeProgress)
        }
    }

    @Test(timeout = 60000) fun malformedAndUnsupportedSuccessfulStreamsRetainActualWireResponse() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            lateinit var models: AiModelsController
            main { models = AiModelsController(context, f.config, f.transport, { false }, {}) }
            await { !models.state.value.loading }
            val malformed = "data: {invalid-provider-json}\n\n"
            f.server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(malformed))
            main { models.test(draft(f)) }; await { !models.state.value.probing }
            assertEquals(AiProbe.Failed, models.state.value.probe)
            assertEquals(malformed, models.state.value.probeProgress!!.responseBody)
            f.enqueue("Provider omitted the requested tool")
            main { models.test(draft(f)) }; await { !models.state.value.probing }
            assertEquals(AiProbe.Failed, models.state.value.probe)
            val body = models.state.value.probeProgress!!.responseBody
            assertTrue(body.startsWith("data: {"))
            assertTrue(body.contains("Provider omitted the requested tool"))
            main { models.cancelProbe() }
        }
    }

    @Test(timeout = 60000) fun ordinaryChatRequestsStillExcludeRejectedBodiesFromLogsAndExceptions() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            f.server.enqueue(MockResponse().setResponseCode(401).setBody("PRIVATE_PROVIDER_ERROR_BODY"))
            val logs = mutableListOf<AiRequestLog>()
            try {
                f.transport.request(f.config.load(), org.json.JSONArray(), org.json.JSONArray(), observe = { logs += it }) {}
                fail("Expected HTTP failure")
            } catch (error: AiTransportException) {
                assertEquals(401, error.status)
                assertFalse(error.toString().contains("PRIVATE_PROVIDER_ERROR_BODY"))
            }
            assertTrue(logs.isNotEmpty())
            assertTrue(logs.all { it.response.isEmpty() && !it.toString().contains("PRIVATE_PROVIDER_ERROR_BODY") })
        }
    }

    @Test(timeout = 60000) fun completeJsonErrorsAndNetworkFailuresShowTheirOwnDetails() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            lateinit var models: AiModelsController
            main { models = AiModelsController(context, f.config, f.transport, { false }, {}) }
            await { !models.state.value.loading }
            val wire = """{"error":{"message":"Unsupported model","code":"unsupported_model"}}"""
            f.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(wire))
            main { models.test(draft(f).copy(parameters = AiParameters(service = AiServiceOptions(streaming = false)))) }
            await { !models.state.value.probing }
            assertEquals(AiProbe.Failed, models.state.value.probe)
            assertEquals(wire, models.state.value.probeProgress!!.responseBody)
            // A closed localhost port produces a connect failure, not an HTTP response.
            val failedDraft = draft(f).copy(endpoint = "https://127.0.0.1:1/v1")
            main { models.test(failedDraft.copy(replacementKey = "", replacementHeaders = emptyMap())) }; await { !models.state.value.probing }
            assertEquals(AiProbe.Failed, models.state.value.probe)
            assertNull(models.state.value.probeProgress!!.status)
            assertEquals("", models.state.value.probeProgress!!.responseBody)
            main { models.cancelProbe() }
        }
    }

    @Test(timeout = 60000) fun retryDoesNotLeaveAnEarlierRejectedBodyInTheFinalResult() = runBlocking {
        AiDeviceTest.Fixture(context, maxAttempts = 2, retryDelay = {}).use { f ->
            lateinit var models: AiModelsController
            main { models = AiModelsController(context, f.config, f.transport, { false }, {}) }
            await { !models.state.value.loading }
            f.server.enqueue(MockResponse().setResponseCode(503).setBody("obsolete attempt"))
            f.server.enqueue(MockResponse().setResponseCode(401).setBody("current attempt"))
            main { models.test(draft(f)) }; await { !models.state.value.probing }
            assertEquals(AiProbe.Failed, models.state.value.probe)
            assertEquals(401, models.state.value.probeProgress!!.status)
            assertEquals("current attempt", models.state.value.probeProgress!!.responseBody)
            main { models.cancelProbe() }
        }
    }

}
