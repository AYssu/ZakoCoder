package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ai.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiServerReturnDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val messages get() = JSONArray().put(JSONObject().put("role", "user").put("content", "PRIVATE_PROMPT"))
    private suspend fun reject(f: AiDeviceTest.Fixture, response: MockResponse, config: AiConfig = f.config.load()): AiRequestLog {
        f.server.enqueue(response)
        var last: AiRequestLog? = null
        try {
            f.transport.request(config, messages, JSONArray(), observe = { last = it }) {}
            fail("Rejected response must not become a valid completion")
        } catch (_: AiTransportException) { }
        return requireNotNull(last).also { assertTrue(it.complete); assertNotNull(it.failure) }
    }

    @Test fun rejectedHttpBodiesStayInTheirOwnAttemptAndNeverEnterEncodedHistory() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            for (code in listOf(400, 401, 403, 429, 500)) {
                val body = JSONObject().put("error", JSONObject().put("code", "limited").put("message", "Limit $code\ntry later")
                    .put("detail", JSONArray().put(JSONObject().put("reason", "reason-$code").put("param", "temperature")))
                    .put("request", messages).put("cookie", "COOKIE_ECHO").put("reasoning_content", "HIDDEN"))
                val log = reject(f, MockResponse().setResponseCode(code).setHeader("x-request-id", "req-$code").setBody(body.toString()))
                val server = requireNotNull(log.serverReturn)
                assertEquals(code, log.status); assertEquals("req-$code", server.requestId)
                assertTrue(server.error.startsWith("Limit $code\ntry later")); assertTrue(server.error.contains("reason-$code"))
                assertTrue(server.error.contains("temperature")); assertFalse(server.error.contains("PRIVATE_PROMPT"))
                assertFalse(server.error.contains("COOKIE_ECHO")); assertFalse(server.error.contains("HIDDEN"))
                assertFalse(log.encode().toString().contains("try later")); assertNull(AiRequestLog.decode(log.encode()).serverReturn)
                assertFalse(log.toString().contains("try later"))
            }
            val plain = reject(f, MockResponse().setResponseCode(429).setBody("Quota exhausted\nplan A"))
            assertEquals("Quota exhausted\nplan A", plain.serverReturn!!.error)
            val empty = reject(f, MockResponse().setResponseCode(502)); assertEquals("", empty.serverReturn!!.error)
            val html = reject(f, MockResponse().setBody("<html><head><style>hidden</style></head><body><h1>Bad gateway</h1><script>hidden</script></body></html>"))
            assertEquals("Bad gateway", html.serverReturn!!.error); assertEquals(8, f.server.requestCount)
        }
    }

    @Test fun partialStreamRetainsTextAndTerminalErrorWithoutFramesOrEchoedSecret() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            val body = buildString {
                for (part in listOf("before test-only-", "placeholder after")) append("data: {\"choices\":[{\"delta\":{\"content\":\"$part\"}}]}\n\n")
                append("data: {\"error\":{\"message\":\"capacity reached\",\"code\":\"busy\"}}\n\n")
            }
            val log = reject(f, MockResponse().setBody(body))
            assertEquals(200, log.status); val server = requireNotNull(log.serverReturn)
            assertEquals("before [REDACTED] after", server.text); assertTrue(server.error.startsWith("capacity reached"))
            assertFalse(server.error.contains("data:")); assertFalse(log.encode().toString().contains("capacity reached"))
            val incomplete = reject(f, MockResponse().setBody(body.substringBefore("data: {\"error")))
            assertEquals(server.text, incomplete.serverReturn!!.text); assertEquals("", incomplete.serverReturn!!.error)
        }
    }

    @Test fun providerErrorsInJsonAndSseAreReadableButDoNotBecomeModelText() = runBlocking {
        AiDeviceTest.Fixture(context).use { f ->
            for (protocol in AiApiProtocol.entries) for (streaming in listOf(false, true)) {
                val original = f.config.load()
                val config = original.copy(protocol = protocol, parameters = original.parameters.copy(service = AiServiceOptions(streaming = streaming)))
                val json = """{"type":"error","error":{"type":"server_error","message":"service unavailable"}}"""
                val log = reject(f, MockResponse().setBody(if (streaming) "data: $json\n\n" else json), config)
                assertEquals("$protocol / $streaming", 200, log.status)
                assertTrue("$protocol / $streaming", log.serverReturn!!.error.contains("service unavailable"))
                assertTrue(log.response.isEmpty())
            }
        }
    }

    @Test fun longMessagesAndRetryStaySeparate() = runBlocking {
        AiDeviceTest.Fixture(context, maxAttempts = 2, retryDelay = {}).use { f ->
            val text = "start\n" + "资料".repeat(8500) + "middle" + "a".repeat(18000) + "end"
            f.server.enqueue(MockResponse().setResponseCode(503).setBody(text)); f.enqueue("fixed")
            val attempts = linkedMapOf<String, AiRequestLog>()
            f.transport.request(f.config.load(), messages, JSONArray(), observe = { attempts[it.id] = it }) {}
            assertEquals(2, attempts.size); assertEquals(2, f.server.requestCount)
            val failed = attempts.values.first().serverReturn!!; val ok = attempts.values.last().serverReturn!!
            assertEquals(text, failed.error); assertFalse(failed.clipped); assertEquals("fixed", ok.text); assertEquals("", ok.error)
            val huge = reject(f, MockResponse().setResponseCode(400).setBody(text.repeat(3))).serverReturn!!
            assertTrue(huge.clipped); assertTrue(huge.error.startsWith("start")); assertTrue(huge.error.endsWith("end"))
        }
    }
}
