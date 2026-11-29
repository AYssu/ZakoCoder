package dev.zakocoder.app.diagnostics

import org.junit.Assert.*
import org.junit.Test

class CrashMetadataTest {
    @Test fun metadataExcludesMessagesPathsAndBoundsRecursiveCauses() {
        val secret = "private-token-and-session-content"
        val first = IllegalStateException(secret)
        val second = IllegalArgumentException("https://private.example/$secret")
        first.initCause(second); second.initCause(first)
        first.stackTrace = Array(100) { StackTraceElement("dev.zakocoder.Test", "prepare", "/private/$secret.kt", 42) }
        val report = crashMetadata(first, true, 1234)
        val json = report.toString()
        assertFalse(json.contains(secret))
        assertFalse(json.contains("private.example"))
        assertFalse(json.contains("/private/"))
        assertEquals(2, report.getJSONArray("causes").length())
        assertEquals(24, report.getJSONArray("causes").getJSONObject(0).getJSONArray("frames").length())
        assertEquals(42, report.getJSONArray("causes").getJSONObject(0).getJSONArray("frames").getJSONObject(0).getInt("line"))
        assertEquals(1234L, report.getLong("time"))
    }
}
