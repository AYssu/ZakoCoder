package dev.zakocoder.app.diagnostics

import org.json.JSONArray
import org.json.JSONObject

/** Revalidates persisted metadata; exports fixed safe fields, never messages, thread names or frames. */
internal fun crashMarkersReport(snapshot: String): JSONArray {
    require(snapshot.length <= 1024 * 1024)
    val rows = JSONArray(snapshot)
    require(rows.length() <= CrashReports.MAX_RECORDS)
    return JSONArray().apply {
        for (index in (rows.length() - 5).coerceAtLeast(0) until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val time = (row.opt("time") as? Number)?.toString()?.toLongOrNull()?.takeIf { it >= 0 } ?: continue
            val code = (row.opt("versionCode") as? Number)?.toString()?.toLongOrNull()?.takeIf { it >= 0 } ?: continue
            val main = row.opt("mainThread") as? Boolean ?: continue
            val version = row.opt("version") as? String ?: continue
            val exception = row.optJSONArray("causes")?.optJSONObject(0)?.opt("exception") as? String ?: continue
            if (version.length !in 1..80 || version.any { it !in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-" }) continue
            if (exception.length !in 1..180 || exception.any { it !in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._$<>-" }) continue
            put(JSONObject().put("time", time).put("version", version).put("versionCode", code)
                .put("mainThread", main).put("exceptionClass", exception))
        }
    }
}
