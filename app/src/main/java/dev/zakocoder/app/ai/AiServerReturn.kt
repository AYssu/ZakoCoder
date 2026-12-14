package dev.zakocoder.app.ai

import androidx.core.text.HtmlCompat
import java.io.IOException
import java.util.concurrent.TimeUnit
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Local to an in-memory request attempt. Not part of the history or diagnostic export format. */
class AiServerReturn internal constructor(
    val text: String = "",
    val error: String = "",
    val requestId: String = "",
    val clipped: Boolean = false,
    val interrupted: Boolean = false,
    val toolOnly: Boolean = false,
) {
    override fun toString() = "AiServerReturn(<private>)"
}

/** All paths receive decoded content, never headers, raw prompts, tool drafts or reasoning events. */
internal class ServerReturnCollector(private val redactor: AiLogRedactor) {
    private var error = ""
    private var requestId = ""
    private var clipped = false
    private var interrupted = false

    fun identify(id: String?) {
        if (id != null && requestId.isEmpty() && identifier.matches(id)) requestId = clean(id)
    }

    fun snapshot(text: String, tools: Boolean = false): AiServerReturn {
        val visible = clean(text)
        val allowance = MAX_CHARS - error.length
        return AiServerReturn(shorten(visible, allowance), error, requestId,
            clipped || visible.length > allowance, interrupted, tools && visible.isBlank() && error.isBlank())
    }

    // A malformed diagnostic must never change completion, retry or cancellation semantics.
    inline fun inspect(block: () -> Unit) {
        try { block() }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { interrupted = true }
        catch (_: StackOverflowError) { interrupted = true } // deeply nested, untrusted JSON
    }

    // The rejection is already known. Diagnostics must not drain a stalled response indefinitely
    // or replace the original HTTP failure/retry decision when reading the body itself fails.
    fun rejected(source: BufferedSource?) {
        if (source == null) return
        val timeout = source.timeout()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        if (!timeout.hasDeadline() || timeout.deadlineNanoTime() > end) timeout.deadlineNanoTime(end)
        try {
            clipped = source.request(MAX_BYTES + 1)
        } catch (_: IOException) { interrupted = true }
        val body = source.buffer.clone().readUtf8(minOf(MAX_BYTES, source.buffer.size))
        document(body)
    }

    /** Inspect only rejected records. A valid completion, even a partial one, is never a diagnostic dump. */
    fun document(raw: String, limited: Boolean = false) {
        clipped = clipped || limited
        if (raw.length > MAX_BYTES) clipped = true
        val body = raw.take(MAX_BYTES.toInt()).trim().removePrefix("\uFEFF")
        if (body.isEmpty()) return
        if (body.startsWith("data:") || body.startsWith("event:") || body.startsWith(":")) {
            body.lineSequence().filter { it.startsWith("data:") }.forEach { line ->
                val part = line.substringAfter(':').trim()
                if (part.startsWith('{')) try { event(JSONObject(part)) } catch (_: JSONException) { interrupted = true }
            }
            return
        }
        if (body.startsWith('{') || body.startsWith('[')) {
            val value = try { JSONTokener(body).nextValue() } catch (_: JSONException) { null }
            if (value is JSONObject || value is JSONArray) {
                if (value is JSONObject && (value.has("choices") || value.has("output") || value.has("candidates") || value.has("content"))) event(value)
                else render(value)
                return
            }
            // Malformed envelopes can contain a partial request echo. Do not print the raw object.
            interrupted = true
            simpleMessage.find(body)?.groupValues?.get(1)?.let(::save)
            return
        }
        val readable = if (body.startsWith('<')) {
            val stripped = hiddenHtml.replace(body, "")
            HtmlCompat.fromHtml(stripped, HtmlCompat.FROM_HTML_MODE_COMPACT).toString().trim()
        } else body
        save(readable)
    }

    fun event(body: JSONObject) {
        val response = body.optJSONObject("response")
        if (!body.isNull("error") || response?.isNull("error") == false ||
            body.optString("type") in setOf("error", "response.failed", "response.error") ||
            body.optString("status") == "failed" || body.has("detail") || body.opt("message") is String) render(body)
    }

    private fun render(value: Any) {
        val lines = StringBuilder()
        var reason = ""
        var fields = 0
        fun visit(item: Any?, path: String, depth: Int) {
            if (item == null || item === JSONObject.NULL) return
            if (depth > 12 || ++fields > 2048) { clipped = true; return }
            when (item) {
                is JSONObject -> for (key in item.keys()) {
                    if (fields > 2048) break
                    val name = key.lowercase().replace('-', '_')
                    if (name in requestIds) {
                        identify(item.opt(key) as? String); continue
                    }
                    if (privateField.containsMatchIn(name) || name in envelopes ||
                        (name == "data" && item.opt(key) !is JSONObject && item.opt(key) !is JSONArray)) continue
                    val next = if (name == "error" || name == "response") "" else listOf(path, key.take(96)).filter { it.isNotEmpty() }.joinToString(".")
                    visit(item.opt(key), next, depth + 1)
                }
                is JSONArray -> for (i in 0 until item.length()) {
                    if (fields > 2048) break
                    visit(item.opt(i), "$path[$i]", depth + 1)
                }
                else -> {
                    val text = item.toString().trim()
                    if (text.isEmpty()) return
                    if (reason.isEmpty() && (path.isEmpty() || path.substringAfterLast('.') in messageKeys)) reason = text
                    else lines.append(if (path.isEmpty()) "" else "$path: ").append(text).append('\n')
                }
            }
        }
        visit(value, "", 0)
        save(listOf(reason, lines.toString().trimEnd()).filter { it.isNotEmpty() }.joinToString("\n"))
    }

    private fun save(message: String) {
        val cleaned = clean(message)
        if (cleaned.length > MAX_CHARS) clipped = true
        error = shorten(cleaned, MAX_CHARS)
    }

    private fun clean(text: String): String {
        if (text.isEmpty()) return ""
        val masked = redactor.clean(text).replace('\u0000', ' ')
        val safe = auth.replace(masked, "[REDACTED]")
        return embedded.replace(query.replace(safe, "?[REDACTED]"), "[REDACTED]")
    }

    private fun shorten(text: String, max: Int): String {
        if (text.length <= max) return text
        if (max < 16) return ""
        val tail = minOf(8192, max / 3)
        return text.take(max - tail - 3).trimEnd { it.isHighSurrogate() } + "\n…\n" +
            text.takeLast(tail).trimStart { it.isLowSurrogate() }
    }

    private companion object {
        const val MAX_BYTES = 512L * 1024
        const val MAX_CHARS = 65536
        val identifier = Regex("[A-Za-z0-9._:/-]{1,200}")
        val requestIds = setOf("request_id", "requestid", "x_request_id")
        val messageKeys = setOf("message", "msg", "detail", "reason", "error_description")
        val envelopes = setOf("request", "body", "messages", "input", "output", "content", "payload", "requestbody", "requestheaders", "history", "system", "choices", "candidates",
            "headers", "tools", "tool_calls", "arguments", "delta", "instructions", "usage", "input_text", "files", "contents", "parts", "bytes")
        val privateField = Regex("authorization|cookie|api_?key|password|secret|(^|_)(access_|refresh_)?token$|signature|reasoning|thinking|encrypted|prompt|attachment|base64|image|redacted|request_body|request_headers|tool_input")
        val auth = Regex("""(?im)(?:authorization|cookie|api[_ -]?key|password|secret|(?:access|refresh)[_ -]?token|signature|request[_ -]?body|request[_ -]?headers|messages|prompt|arguments|reasoning_content)["']?\s*[:=][^\r\n]*""")
        val query = Regex("""(?i)[?&](?:token|key|api_key|access_token|signature|sig|x-amz-signature|x-goog-signature)=[^\s#]+""")
        val embedded = Regex("""(?i)data:[^\s,]{0,100};base64,[a-z0-9+/=]+""")
        val hiddenHtml = Regex("""(?is)<(script|style|head)\b[^>]*>.*?(?:</\1\s*>|$)""")
        val simpleMessage = Regex(""""(?:message|detail|error)"\s*:\s*"([^"\\]*)"""")
    }
}
