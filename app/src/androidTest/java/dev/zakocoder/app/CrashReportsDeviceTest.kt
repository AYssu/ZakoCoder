package dev.zakocoder.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.diagnostics.CrashReports
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class CrashReportsDeviceTest {
    @Test fun retainsLatestReportsAcrossReopenRecoversCorruptionAndClears() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val own = File(context.cacheDir, "crash-fixture-${UUID.randomUUID()}")
        try {
            val store = CrashReports(own)
            for (index in 0..15) store.record(IllegalStateException("unrecorded-password"), false, index.toLong())
            val reports = JSONArray(CrashReports(own).snapshot())
            assertEquals(12, reports.length())
            assertEquals(4L, reports.getJSONObject(0).getLong("time"))
            assertEquals(15L, reports.getJSONObject(11).getLong("time"))
            assertFalse(reports.toString().contains("unrecorded-password"))
            File(own, "crashes.json").writeText("{broken")
            store.record(IllegalArgumentException("unrecorded-password"), true, 20)
            assertEquals(20L, JSONArray(store.snapshot()).getJSONObject(0).getLong("time"))
            store.clear()
            assertEquals("[]", store.snapshot())
        } finally { own.deleteRecursively() }
    }
}
