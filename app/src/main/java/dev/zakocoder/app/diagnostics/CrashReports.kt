package dev.zakocoder.app.diagnostics

import android.util.AtomicFile
import dev.zakocoder.app.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Bounded private crash metadata. Call storage operations on IO except on the fatal path. */
internal class CrashReports(private val directory: File) {
    private val file get() = File(directory, "crashes.json")

    fun record(error: Throwable, mainThread: Boolean, time: Long = System.currentTimeMillis()) = synchronized(lock) {
        if (!directory.isDirectory) check(directory.mkdirs() || directory.isDirectory)
        val records = try { read() } catch (_: Exception) { JSONArray() }
        val retained = JSONArray()
        for (index in (records.length() - MAX_RECORDS + 1).coerceAtLeast(0) until records.length()) retained.put(records.getJSONObject(index))
        retained.put(crashMetadata(error, mainThread, time))
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(retained.toString(2).toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (failure: Throwable) {
            atomic.failWrite(output)
            throw failure
        }
    }

    fun snapshot(): String = synchronized(lock) { read().toString(2) }
    fun clear() = synchronized(lock) { AtomicFile(file).delete() }

    private fun read(): JSONArray {
        if (!file.exists() && !File(directory, "crashes.json.bak").exists()) return JSONArray()
        val bytes = AtomicFile(file).openRead().use { it.readBytesBounded(MAX_BYTES) }
        return JSONArray(bytes.toString(Charsets.UTF_8)).also { require(it.length() <= MAX_RECORDS) }
    }

    companion object {
        private val lock = Any()
        const val MAX_RECORDS = 12
        private const val MAX_BYTES = 1024 * 1024
    }
}

private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray = java.io.ByteArrayOutputStream().use { output ->
    val buffer = ByteArray(4096)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        check(output.size() + count <= limit)
        output.write(buffer, 0, count)
    }
    output.toByteArray()
}

/** Never reads messages, causes' messages, thread names, file paths, URLs or locals. */
internal fun crashMetadata(error: Throwable, mainThread: Boolean, time: Long): JSONObject {
    fun symbol(value: String) = value.take(180).map { if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._$<>-") it else '_' }.joinToString("")
    val causes = JSONArray()
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var cause: Throwable? = error
    while (cause != null && causes.length() < 4 && seen.add(cause)) {
        val frames = JSONArray()
        cause.stackTrace.take(24).forEach { frame ->
            frames.put(JSONObject().put("class", symbol(frame.className)).put("method", symbol(frame.methodName)).put("line", frame.lineNumber))
        }
        causes.put(JSONObject().put("exception", symbol(cause.javaClass.name)).put("frames", frames))
        cause = cause.cause
    }
    return JSONObject().put("time", time).put("version", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
        .put("mainThread", mainThread).put("causes", causes)
}
