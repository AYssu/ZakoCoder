package dev.zakocoder.app.ai

import org.json.JSONArray
import org.json.JSONObject

/** Flat history entries often have megabytes of immutable text. Copy keys without serializing
 * that text again. Keep deep copies for nested tool calls, image parts and opaque replay state. */
internal fun JSONObject.copyMessage(): JSONObject {
    val copy = JSONObject()
    for (key in keys()) {
        val value = get(key)
        if (value is JSONArray || value is JSONObject) return JSONObject(toString())
        copy.put(key, value)
    }
    return copy
}

/** Work on copies: changing protocols or preparing diagnostics must never mutate saved history. */
internal object AiProtocolHistory {
    const val OWNER_KEY = "zako_replay_owner"

    /** Opaque provider state belongs to a service/model, independently of visible conversation text. */
    fun owner(config: AiConfig): String {
        val identity = JSONArray().put(config.protocol.name).put(AiConfigStore.endpoint(config.endpoint)).put(config.model).toString()
        return java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun messages(source: JSONArray, config: AiConfig): JSONArray {
        val target = owner(config)
        val portable = JSONArray().apply {
            repeat(source.length()) { index ->
                val message = source.getJSONObject(index).copyMessage()
                val previous = message.remove(OWNER_KEY)
                if (previous != null && previous != target) {
                    message.remove(RESPONSES_OUTPUT_KEY)
                    message.remove(PROVIDER_OUTPUT_KEY)
                    message.remove(CHAT_REASONING_DETAILS_KEY)
                    message.remove("reasoning_details")
                    message.remove("reasoning_content")
                }
                put(message)
            }
        }
        return messages(portable, config.protocol)
    }

    fun messages(source: JSONArray, protocol: AiApiProtocol): JSONArray = JSONArray().apply {
        repeat(source.length()) { index ->
            val message = source.getJSONObject(index).copyMessage()
            message.remove(OWNER_KEY)
            message.remove("zako_memory_snapshot") // Local task ownership must never become a provider field.
            if (protocol != AiApiProtocol.Responses && message.remove(RESPONSES_OUTPUT_KEY) != null)
                message.remove("reasoning_content")
            val metadata = message.optJSONObject(PROVIDER_OUTPUT_KEY)
            if (metadata != null && metadata.optString("protocol") != protocol.name) {
                message.remove(PROVIDER_OUTPUT_KEY)
                message.remove("reasoning_content")
            }
            val details = message.remove(CHAT_REASONING_DETAILS_KEY)
            if (protocol == AiApiProtocol.ChatCompletions) {
                if (details != null && details != JSONObject.NULL) {
                    val array = details as? JSONArray ?: throw AiTransportException(diagnostic = "chat_invalid_reasoning_details")
                    AiChatReasoning.validateReplay(array)
                    if (message.has("reasoning_details") && message.get("reasoning_details").toString() != array.toString())
                        throw AiTransportException(diagnostic = "chat_invalid_reasoning_details")
                    message.put("reasoning_details", array)
                }
                message.optJSONArray("reasoning_details")?.let(AiChatReasoning::validateReplay)
            } else {
                message.remove("reasoning_details")
                if (details != null) message.remove("reasoning_content")
            }
            put(message)
        }
    }
}
