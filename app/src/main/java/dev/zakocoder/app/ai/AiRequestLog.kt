package dev.zakocoder.app.ai

import dev.zakocoder.app.R
import org.json.JSONArray
import org.json.JSONObject

/** Only stable, allow-listed diagnostics enter history. Never retain Throwable, headers or provider error bodies. */
enum class AiFailure(val label: Int) {
    RequestConfiguration(R.string.ai_failure_request_configuration),
    Image(R.string.ai_failure_image), LocalResourceLimit(R.string.ai_failure_local_capacity), ContextConfiguration(R.string.ai_failure_context_configuration),
    Compaction(R.string.ai_failure_compaction), Skill(R.string.ai_failure_skill), Http(R.string.ai_failure_http), Billing(R.string.ai_failure_billing), IdleTimeout(R.string.ai_failure_idle), Network(R.string.ai_failure_network),
    Protocol(R.string.ai_failure_protocol), OutputLimit(R.string.ai_failure_output), ContextLimit(R.string.ai_failure_context),
    RoundLimit(R.string.ai_failure_round), ToolLimit(R.string.ai_failure_tools), TaskTimeout(R.string.ai_failure_task),
    Cancelled(R.string.ai_failure_cancelled), Interrupted(R.string.ai_failure_interrupted), Internal(R.string.ai_failure_internal)
}
data class AiStreamPoint(val ms: Long, val events: Int, val chars: Int, val bytes: Long)
data class AiRequestLog(
    val id: String = java.util.UUID.randomUUID().toString(), val turn: Int = 0, val round: Int = 0,
    val started: Long = System.currentTimeMillis(), val elapsed: Long = 0, val firstEvent: Long? = null, val firstText: Long? = null,
    val status: Int? = null, val model: String = "", val origin: String = "", val contextChars: Int = 0,
    val requestBytes: Int = 0, val events: Int = 0, val textChars: Int = 0, val argumentChars: Int = 0, val bytes: Long = 0,
    val inputTokens: Long? = null, val outputTokens: Long? = null, val cachedTokens: Long? = null,
    val finish: String = "", val diagnostic: String = "", val failure: AiFailure? = null, val complete: Boolean = false,
    val compaction: Boolean = false, val request: String = "", val response: String = "", val truncated: Boolean = false, val points: List<AiStreamPoint> = emptyList(),
    val estimatedContextTokens: Long = 0, val contextWindowTokens: Int = AiModelContextWindows.DEFAULT_TOKENS, val contextOutputReserveTokens: Int = 8192,
    val retryGroup: String = "", val attempt: Int = 1, val maxAttempts: Int = 1, val retryDelayMs: Long = 0, val retryReason: String = "",
    val apiProtocol: String = "ChatCompletions", val agent: String = "",
    // Deliberately excluded from encode(), history, exports and diagnostic events.
    val serverReturn: AiServerReturn? = null
) {
    fun encode(): JSONObject = JSONObject().put("id", id).put("turn", turn).put("round", round).put("started", started)
        .put("elapsed", elapsed).put("firstEvent", firstEvent).put("firstText", firstText).put("status", status)
        .put("model", model).put("origin", origin).put("contextChars", contextChars).put("requestBytes", requestBytes)
        .put("events", events).put("textChars", textChars).put("argumentChars", argumentChars).put("bytes", bytes)
        .put("inputTokens", inputTokens).put("outputTokens", outputTokens).put("cachedTokens", cachedTokens)
        .put("finish", finish).put("diagnostic", diagnostic).put("failure", failure?.name).put("complete", complete).put("compaction", compaction).put("request", request)
        .put("response", response).put("truncated", truncated)
        .put("estimatedContextTokens", estimatedContextTokens).put("contextWindowTokens", contextWindowTokens).put("contextOutputReserveTokens", contextOutputReserveTokens)
        .put("retryGroup", retryGroup).put("attempt", attempt).put("maxAttempts", maxAttempts).put("retryDelayMs", retryDelayMs).put("retryReason", retryReason)
        .put("apiProtocol", apiProtocol).put("agent", agent)
        .put("points", JSONArray(points.map { JSONArray(listOf(it.ms, it.events, it.chars, it.bytes)) }))
    companion object {
        fun decode(j: JSONObject): AiRequestLog {
            fun long(name: String) = if (j.isNull(name)) null else j.getLong(name)
            val points = j.getJSONArray("points"); require(points.length() <= 256)
            val request = j.getString("request"); val response = j.getString("response")
            require(request.length <= 240000 && response.length <= 16000)
            return AiRequestLog(j.getString("id"), j.getInt("turn"), j.getInt("round"), j.getLong("started"),
                j.getLong("elapsed"), long("firstEvent"), long("firstText"), long("status")?.toInt(),
                j.getString("model").take(200), j.getString("origin").take(300), j.getInt("contextChars"), j.getInt("requestBytes"),
                j.getInt("events"), j.getInt("textChars"), j.getInt("argumentChars"), j.getLong("bytes"),
                long("inputTokens"), long("outputTokens"), long("cachedTokens"), j.getString("finish").take(64), j.optString("diagnostic").take(100),
                if (j.isNull("failure")) null else AiFailure.valueOf(j.getString("failure")), j.getBoolean("complete"),
                j.optBoolean("compaction"), request, response, j.getBoolean("truncated"), (0 until points.length()).map { n -> points.getJSONArray(n).let {
                    AiStreamPoint(it.getLong(0), it.getInt(1), it.getInt(2), it.getLong(3))
                } }, j.optLong("estimatedContextTokens", 0), j.optInt("contextWindowTokens", 128000), j.optInt("contextOutputReserveTokens", 8192),
                j.optString("retryGroup").take(64), j.optInt("attempt", 1).coerceIn(1, 3), j.optInt("maxAttempts", 1).coerceIn(1, 3),
                j.optLong("retryDelayMs", 0).coerceIn(0, 30000), j.optString("retryReason").take(100), j.optString("apiProtocol", "ChatCompletions").take(32), j.optString("agent").take(64))
        }
    }
}

/** Redact the active credential even if echoed by a service or accidentally present in a prompt. */
class AiLogRedactor(key: String, additionalSecrets: Collection<String> = emptyList()) {
    private val secrets = (additionalSecrets + key).filter(String::isNotEmpty).flatMap { secret ->
        // Diagnostics include serialized JSON; header values may legally contain quotes/backslashes.
        val escaped = secret.replace("\\", "\\\\").replace("\"", "\\\"")
        listOf(secret, escaped, escaped.replace("/", "\\/"), escaped.replace("</", "<\\/"))
    }.distinct().sortedByDescending(String::length)
    fun clean(value: String): String {
        val withoutKey = secrets.fold(value) { text, secret -> text.replace(secret, "[REDACTED]") }
        return withoutKey.replace(bearer, "$1[REDACTED]").replace(secretShape, "[REDACTED]")
    }
    override fun toString() = "AiLogRedactor(<redacted>)"
    companion object {
        private val bearer = Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+")
        private val secretShape = Regex("\\bsk-[A-Za-z0-9_-]{16,}\\b")
    }
}
fun boundedRequests(values: List<AiRequestLog>): List<AiRequestLog> {
    val result = values.takeLast(32).toMutableList()
    while (result.size > 1 && result.sumOf { it.request.length + it.response.length } > 768000) result.removeAt(0)
    return result
}
