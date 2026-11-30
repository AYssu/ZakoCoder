package dev.zakocoder.app.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DoctorCrashMetadataTest {
    private fun row(time: Long) = JSONObject().put("time", time).put("versionCode", 1).put("version", "0.1.7-rc.1")
        .put("mainThread", false).put("message", "private fixture message")
        .put("causes", JSONArray().put(JSONObject().put("exception", "java.lang.IllegalStateException")
            .put("frames", JSONArray().put("private fixture frame"))))
    @Test fun exportProjectsOnlySafeMetadataAndBoundsRecords() {
        val rows = JSONArray().apply { repeat(12) { put(row(it.toLong())) } }
        val exported = crashMarkersReport(rows.toString())
        assertEquals(5, exported.length())
        assertEquals(7L, exported.getJSONObject(0).getLong("time"))
        assertFalse(exported.toString().contains("private"))
        assertFalse(exported.toString().contains("frames"))
        assertEquals(setOf("time", "version", "versionCode", "mainThread", "exceptionClass"),
            exported.getJSONObject(0).keys().asSequence().toSet())
    }
    @Test fun corruptLabelsAreNotExported() {
        val rows = JSONArray().put(row(1).put("version", "https://private.invalid/"))
            .put(row(2).put("mainThread", "private"))
            .put(row(3).put("time", -1))
        assertEquals(0, crashMarkersReport(rows.toString()).length())
    }
}
