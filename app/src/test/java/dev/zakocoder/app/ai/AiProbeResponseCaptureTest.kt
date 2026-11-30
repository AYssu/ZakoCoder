package dev.zakocoder.app.ai

import okio.Buffer
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class AiProbeResponseCaptureTest {
    @Test fun preservesActualJsonAndRedactsCredentialsBeforePresentation() {
        val wire = """{"error":{"message":"Model unavailable","code":"model_not_found","echo":"test-key","header":"test-header"}}"""
        val capture = AiProbeResponseCapture(Buffer().writeUtf8(wire), AiLogRedactor("test-key", listOf("test-header")))
        capture.source.readUtf8()
        val result = capture.result()
        assertEquals(wire.replace("test-key", "[REDACTED]").replace("test-header", "[REDACTED]"), result.body)
        assertFalse(result.truncated)
    }

    @Test fun preservesNonJsonAndEmptyBodies() {
        listOf("<html>Gateway unavailable</html>", "", "data: {broken JSON}\n\n").forEach { wire ->
            val capture = AiProbeResponseCapture(Buffer().writeUtf8(wire), AiLogRedactor(""))
            capture.source.readUtf8()
            assertEquals(wire, capture.result().body)
            assertFalse(capture.result().truncated)
        }
    }

    @Test fun boundsLargeResponseAndRedactsSecretAcrossDisplayBoundary() {
        val secret = "test-secret-".repeat(600)
        val wire = "x".repeat(3990) + secret + "z".repeat(100000)
        val capture = AiProbeResponseCapture(Buffer().writeUtf8(wire), AiLogRedactor(secret))
        capture.source.readUtf8()
        assertEquals("x".repeat(3990) + "[REDACTED]", capture.result().body)
        assertTrue(capture.result().truncated)
    }

    @Test fun readFailureStillRetainsPartialBody() {
        val input = Buffer().writeUtf8("incomplete error response")
        val broken = object : okio.ForwardingSource(input) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (input.exhausted()) throw java.io.IOException("Interrupted response")
                return super.read(sink, byteCount)
            }
        }
        val capture = AiProbeResponseCapture(broken.buffer(), AiLogRedactor(""))
        try { capture.source.readUtf8(); fail("Expected read failure") }
        catch (_: java.io.IOException) { }
        assertEquals("incomplete error response", capture.result().body)
    }
}
