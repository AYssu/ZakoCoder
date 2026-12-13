package dev.zakocoder.app.ai

import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Immutable, local-only request boundary. Rebuild the system message, permissions, capabilities and
 * task resources on resume. This transcript is model context, never an executable list of calls.
 * Capture and decode off Main. Losing this optional field falls back to ordinary recovery notes.
 */
class AiTaskResume private constructor(
    val messages: String,
    val turnStart: Int,
    val turn: Int,
    val project: String,
    val conversation: String,
    val owner: String,
    val userRequest: String,
    val readOnly: Boolean,
    val uncertain: Boolean,
    private val transcriptHash: String
) {
    /** Match the current project, session, turn and memoryProviderOwner(config) before reuse. */
    fun matches(project: String, conversation: String, turn: Int, owner: String): Boolean =
        this.project == project && this.conversation == conversation && this.turn == turn && this.owner == owner

    /** Persist BEFORE entering a tool batch. Only replace this with another fully paired snapshot. */
    fun markUncertain(): AiTaskResume = if (uncertain) this else AiTaskResume(
        messages, turnStart, turn, project, conversation, owner, userRequest, readOnly, true, transcriptHash)

    val guidance: String get() = buildString {
        append("Resuming the same task after interruption. Earlier tool calls and results are historical evidence only. ")
        append("Do not replay them or infer permission. Re-read current files and verify actual state before continuing. ")
        append("No temporary approvals, child drafts, processes or image references are restored. ")
        if (uncertain) append("A later tool batch was interrupted. Some operations may already have taken effect. " +
            "Verify each outcome independently; if unclear, ask the user before repeating any side effect.")
    }

    // Store the exact JSON string: parsing and re-serializing opaque provider state may change bytes.
    // This checksum catches storage corruption and mismatched fields; it does not grant authority.
    private fun checksum() = hash(JSONArray(listOf(VERSION, turnStart, turn, project, conversation, owner,
        userRequest, readOnly, uncertain, transcriptHash)).toString())

    internal fun encode(): JSONObject = JSONObject().put("version", VERSION).put("messages", messages)
        .put("turnStart", turnStart).put("turn", turn).put("project", project).put("conversation", conversation)
        .put("owner", owner).put("userRequest", userRequest).put("readOnly", readOnly)
        .put("uncertain", uncertain).put("checksum", checksum())

    companion object {
        private const val VERSION = 1
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val MAX_MESSAGES = 8192
        private val digest = Regex("[0-9a-f]{64}")
        private val userFields = setOf("role", "content", "zako_steering", "zako_memory_snapshot", AI_SKILL_SNAPSHOT)
        private val assistantFields = setOf("role", "content", "tool_calls", "reasoning_content", "reasoning_details",
            AiProtocolHistory.OWNER_KEY, CHAT_REASONING_DETAILS_KEY, RESPONSES_OUTPUT_KEY, PROVIDER_OUTPUT_KEY)
        private val toolFields = setOf("role", "content", "tool_call_id")

        /**
         * Accept the live request array (including system) and its current user-turn index. The saved
         * index addresses the filtered array; add one after prepending a fresh system message. Never
         * truncate a tool/result pair to fit. Oversized or incomplete boundaries are not resumable.
         */
        internal fun capture(messages: JSONArray, turnStart: Int, turn: Int, project: String, conversation: String,
            owner: String, userRequest: String, readOnly: Boolean): AiTaskResume? = optional {
            validateIdentity(turn, project, conversation, owner, userRequest)
            require(messages.length() in 1..MAX_MESSAGES + 1 && turnStart in 0 until messages.length())
            val first = if (messages.getJSONObject(0).opt("role") == "system") 1 else 0
            val saved = JSONArray()
            var start = -1
            for (index in first until messages.length()) {
                val item = messages.getJSONObject(index)
                val user = item.opt("role") == "user"
                if (user && (item.opt("content") == SCREEN_TEST_IMAGE_EVIDENCE || item.opt("content") == BROWSER_IMAGE_EVIDENCE)) continue
                if (index == turnStart) start = saved.length()
                if (user && item.has("zako_images")) {
                    // Never retain image-store authority. Task-only screenshots can disappear at Stop.
                    val copy = JSONObject()
                    for (key in item.keys()) if (key != "zako_images") copy.put(key, item.get(key))
                    saved.put(copy)
                } else saved.put(item)
            }
            validateMessages(saved, start)
            // Bound serialization itself, not just the final snapshot: the live array may hold
            // many turns, and Android JSONArray.toString() would allocate the entire history first.
            val encoded = buildString {
                append('[')
                repeat(saved.length()) { i ->
                    val item = saved.getJSONObject(i).toString()
                    if (i != 0) append(',')
                    require(item.length < MAX_BYTES - length)
                    append(item)
                }
                append(']')
            }
            AiTaskResume(encoded, start, turn, project, conversation, owner, userRequest, readOnly,
                false, transcriptDigest(encoded))
        }

        internal fun decode(json: JSONObject?): AiTaskResume? {
            if (json == null) return null
            return optional {
                require(json.opt("version") == VERSION)
                val turn = json.opt("turn") as? Int ?: error("Invalid resume turn")
                val project = json.string("project")
                val conversation = json.string("conversation")
                val owner = json.string("owner")
                val request = json.string("userRequest")
                validateIdentity(turn, project, conversation, owner, request)
                val encoded = json.string("messages")
                val saved = AiTaskResume(encoded, json.opt("turnStart") as? Int ?: error("Invalid resume index"),
                    turn, project, conversation, owner, request, json.opt("readOnly") as? Boolean ?: error("Invalid mode"),
                    json.opt("uncertain") as? Boolean ?: error("Invalid boundary"), transcriptDigest(encoded))
                require(saved.checksum() == json.string("checksum"))
                validateMessages(JSONArray(encoded), saved.turnStart)
                saved
            }
        }

        private fun validateIdentity(turn: Int, project: String, conversation: String, owner: String, request: String) {
            require(turn in 1..1_000_000 && project.length in 1..200 && project.isNotBlank() && project.none(Char::isISOControl))
            require(conversation.length == 36 && UUID.fromString(conversation).toString() == conversation)
            require(digest.matches(owner) && request.length <= 16000)
        }

        private fun validateMessages(messages: JSONArray, start: Int) {
            require(messages.length() in 1..MAX_MESSAGES && start in 0 until messages.length())
            require(messages.getJSONObject(0).opt("role") == "user")
            val firstOfTurn = messages.getJSONObject(start)
            require(firstOfTurn.opt("role") == "user" && !firstOfTurn.has(AI_SKILL_SNAPSHOT))
            val pending = mutableSetOf<String>()
            repeat(messages.length()) { index ->
                val item = messages.getJSONObject(index)
                val text = item.string("content")
                require(text.length <= MAX_BYTES)
                when (item.string("role")) {
                    "user" -> {
                        require(pending.isEmpty() && item.keys().asSequence().all { it in userFields })
                        require(text != SCREEN_TEST_IMAGE_EVIDENCE && text != BROWSER_IMAGE_EVIDENCE)
                        validatedSkillSnapshot(item)
                        if (item.has("zako_steering")) require(index != start && item.length() == 3 &&
                            item.opt("zako_steering") == true && text.isNotBlank() && text.length <= 16000)
                        if (item.has("zako_memory_snapshot")) require(item.length() == 3 && item.opt("zako_memory_snapshot") == true)
                    }
                    "assistant" -> {
                        require(pending.isEmpty() && item.keys().asSequence().all { it in assistantFields })
                        if (item.has(AiProtocolHistory.OWNER_KEY)) require(digest.matches(item.string(AiProtocolHistory.OWNER_KEY)))
                        if (item.has("tool_calls")) {
                            val calls = item.getJSONArray("tool_calls")
                            require(calls.length() in 1..8)
                            repeat(calls.length()) { i ->
                                val call = calls.getJSONObject(i)
                                val id = call.string("id")
                                require(call.length() == 3 && call.opt("type") == "function" && pending.add(id))
                                require(id.length in 1..200 && id.isNotBlank() && id.none(Char::isISOControl))
                                val function = call.getJSONObject("function")
                                val name = function.string("name")
                                require(function.length() == 2 && name.length in 1..128 && name.isNotBlank() && name.none(Char::isISOControl))
                                require(function.string("arguments").length <= MAX_BYTES)
                            }
                        } else require(messages.optJSONObject(index + 1)?.opt("role") == "user")
                    }
                    "tool" -> require(item.length() == 3 && item.keys().asSequence().all { it in toolFields } &&
                        pending.remove(item.string("tool_call_id")))
                    else -> error("Unexpected resume role")
                }
            }
            require(pending.isEmpty())
        }

        private fun JSONObject.string(key: String) = opt(key) as? String ?: error("Invalid resume field")

        private fun transcriptDigest(text: String): String {
            require(text.length <= MAX_BYTES)
            return hash(text)
        }

        private fun hash(text: String): String {
            val bytes = text.toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_BYTES)
            return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        }

        private inline fun optional(block: () -> AiTaskResume): AiTaskResume? = try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: JSONException) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: IllegalStateException) { null }
    }
}
