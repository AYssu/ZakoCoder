package dev.zakocoder.app.ai

import dev.zakocoder.app.settings.NetworkProxy
import dev.zakocoder.app.diagnostics.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// A single response must leave room for the user request and other entries in 512k history.
internal const val AI_RESPONSE_TEXT_LIMIT = 256000

private val CHAT_REASONING_DIAGNOSTIC_KEYS = setOf("reasoning_content", "reasoning", "reasoning_details", CHAT_REASONING_DETAILS_KEY)

private fun scrubChatDiagnosticReasoning(value: Any?): Any? = when (value) {
    is JSONObject -> JSONObject().apply {
        value.keys().forEach { name ->
            put(name, if (name in CHAT_REASONING_DIAGNOSTIC_KEYS) "[reasoning content omitted]"
            else scrubChatDiagnosticReasoning(value.get(name)))
        }
    }
    is JSONArray -> JSONArray().apply { repeat(value.length()) { put(scrubChatDiagnosticReasoning(value.get(it))) } }
    else -> value
}


/** Map only fixed local failure labels; never persist an exception/provider message. */
private fun diagnosticCode(value: String): DiagnosticCode? = when (value) {
    "dns_resolution_failed" -> DiagnosticCode.NameResolutionFailed
    "tls_failed" -> DiagnosticCode.TlsFailed
    "connect_failed" -> DiagnosticCode.ConnectFailed
    "network_read_or_connect_timeout", "request_timeout" -> DiagnosticCode.Timeout
    "stream_eof", "missing_done", "missing_completion" -> DiagnosticCode.StreamIncomplete
    "malformed_json", "malformed_model_catalog", "invalid_response_structure", "missing_body" -> DiagnosticCode.MalformedResponse
    "invalid_request_configuration", "invalid_proxy" -> DiagnosticCode.InvalidConfiguration
    "network_io_failed" -> DiagnosticCode.Io
    // Wire-level rejections stay bucketed: the code is a fixed label, never provider text.
    else -> when {
        value.contains("identity") || value.startsWith("duplicate_tool_id") ||
            value.startsWith("incomplete_tool_identity") || value.startsWith("invalid_tool_identity") -> DiagnosticCode.ProtocolIdentity
        value.contains("snapshot") || value.contains("incomplete_output_item") -> DiagnosticCode.ProtocolSnapshot
        value.contains("unsupported") || value.contains("unknown_output_item") || value.contains("type_mismatch") -> DiagnosticCode.ProtocolUnsupported
        value.startsWith("responses_") || value.startsWith("chat_") || value.startsWith("anthropic_") ||
            value.startsWith("gemini_") || value.startsWith("provider_") || value.startsWith("unexpected_") ||
            value.startsWith("invalid_") || value.startsWith("tool_") -> DiagnosticCode.ProtocolPayload
        else -> null
    }
}

data class AiCall(val id: String, val name: String, val arguments: String)
/** Provider reasoning is opaque protocol context, never an assistant's displayed answer. */
data class AiReply(val text: String, val calls: List<AiCall>, val reasoningContent: String? = null, val responsesOutput: String? = null, val providerOutput: String? = null, val providerProtocol: String? = null, val chatReasoningDetails: String? = null, val replayOwner: String? = null) {
    fun asAssistantMessage(): JSONObject = JSONObject().put("role", "assistant").put("content", text).apply {
        replayOwner?.let { put(AiProtocolHistory.OWNER_KEY, it) }
        reasoningContent?.let { put("reasoning_content", it) }
        if (calls.isNotEmpty()) put("tool_calls", JSONArray(calls.map { call ->
            JSONObject().put("id", call.id).put("type", "function")
                .put("function", JSONObject().put("name", call.name).put("arguments", call.arguments))
        }))
        chatReasoningDetails?.let { put(CHAT_REASONING_DETAILS_KEY, JSONArray(it)) }
        responsesOutput?.let { put(RESPONSES_OUTPUT_KEY, JSONArray(it)) }
        providerOutput?.let { put(PROVIDER_OUTPUT_KEY, JSONObject().put("protocol", requireNotNull(providerProtocol)).put("output", JSONArray(it))) }
    }
}

/** Count-only projection, independent of the request/response previews retained in local history. */
internal class RequestDiagnosticTrace(
    private val events: DiagnosticEvents?, private val group: DiagnosticId,
    private val protocol: AiApiProtocol, private val attempt: Int
) {
    private val id = DiagnosticId.create()
    private val started = System.nanoTime()
    private var record: AiRequestLog? = null
    private var headers = false
    private var firstByte = false
    private var finished = false
    private var lastProgress = 0L
    init { publish(DiagnosticOutcome.Started) }

    @Synchronized fun update(value: AiRequestLog) {
        if (finished) return
        record = value
        if (!headers && value.status != null) { headers = true; publish(DiagnosticOutcome.Headers) }
        if (!firstByte && (value.firstEvent != null || value.bytes > 0)) {
            firstByte = true; publish(DiagnosticOutcome.FirstByte)
        }
        if (value.complete) {
            finish(when (value.failure) { null -> DiagnosticOutcome.Succeeded; AiFailure.Cancelled -> DiagnosticOutcome.Cancelled; else -> DiagnosticOutcome.Failed }, value.failure, diagnosticCode(value.diagnostic))
        } else if (firstByte && value.elapsed - lastProgress >= 1_000) {
            lastProgress = value.elapsed
            publish(DiagnosticOutcome.Progress)
        }
    }

    @Synchronized fun finish(outcome: DiagnosticOutcome, failure: AiFailure? = null, code: DiagnosticCode? = null) {
        if (finished) return
        finished = true
        publish(outcome, failure, code)
    }

    private fun publish(outcome: DiagnosticOutcome, failure: AiFailure? = null, code: DiagnosticCode? = null) {
        val value = record
        events?.record(DiagnosticEvent(DiagnosticStage.Request, outcome, id, owner = group,
            protocol = protocol, attempt = attempt, failure = failure, code = code, httpStatus = value?.status,
            bytes = value?.bytes, events = value?.events,
            elapsedMillis = maxOf(value?.elapsed ?: 0L, (System.nanoTime() - started) / 1_000_000),
            requestBytes = value?.requestBytes, inputTokens = value?.inputTokens,
            outputTokens = value?.outputTokens, cachedTokens = value?.cachedTokens))
    }
}
class AiTransportException(val status: Int? = null, val kind: AiFailure = AiFailure.Protocol, val diagnostic: String = "invalid_response", val retryAfterMillis: Long? = null) : IOException("AI request failed: ${kind.name}") {
    companion object {
        /** Status-only exception: provider error bodies never enter exceptions or persisted request logs. */
        internal fun http(status: Int, retryAfterMillis: Long? = null) = AiTransportException(
            status, if (status == 402) AiFailure.Billing else AiFailure.Http, "http_status_$status", retryAfterMillis)
    }
}
class ChatTransport(private val client: OkHttpClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
    .retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build(),
    private val retryDelay: suspend (Long) -> Unit = { delay(it) }, private val maxAttempts: Int = AiRetryPolicy.MAX_ATTEMPTS) {
    init { require(maxAttempts in 1..AiRetryPolicy.MAX_ATTEMPTS) }
    private val safeClient = client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    // Settings change rarely, so cache the last (raw -> client) mapping instead of cloning per request.
    // Guarded because requests run on the IO dispatcher and can overlap across model probes/tasks.
    private val proxyLock = Any()
    private var proxyRaw: String? = null
    private var proxyClient: OkHttpClient? = null
    private var diagnostics: DiagnosticEvents? = null

    /** Controller-owned copy also covers model probes without changing transport test construction. */
    internal fun withDiagnostics(events: DiagnosticEvents): ChatTransport =
        ChatTransport(client, retryDelay, maxAttempts).also { it.diagnostics = events }

    /** Background aftercare has its own durable retry budget; do not multiply HTTP attempts. */
    internal fun singleAttempt(): ChatTransport = ChatTransport(client, retryDelay, 1).also { it.diagnostics = diagnostics }

    /**
     * Returns the base client when no proxy is configured (never mutating it), or a derived client
     * carrying the HTTP/SOCKS5 proxy. An invalid stored value is rejected by [NetworkProxy.parse];
     * callers map it to a network failure instead of silently going direct.
     */
    private fun clientFor(raw: String): OkHttpClient {
        if (raw.isBlank()) {
            // Disabling the proxy must clear the process-wide binding immediately; otherwise a
            // later SOCKS5 authentication elsewhere could still receive the old pair.
            NetworkProxy.configureSocksAuthentication(null)
            return safeClient
        }
        synchronized(proxyLock) {
            // OkHttp delegates SOCKS5 username/password authentication to the JDK global
            // authenticator. Bind it to this exact endpoint on every call (never a previous pair).
            NetworkProxy.configureSocksAuthentication(raw)
            if (proxyRaw == raw) return requireNotNull(proxyClient)
            val derived = safeClient.newBuilder().proxy(NetworkProxy.javaProxy(raw)).build()
            proxyRaw = raw
            proxyClient = derived
            return derived
        }
    }

    suspend fun request(config: AiConfig, messages: JSONArray, tools: JSONArray, forceTool: String? = null, proxy: String = "",
        imageData: (suspend (AiImageAttachment) -> String)? = null, toolDelta: (List<AiCallDraft>) -> Unit = {}, observe: (AiRequestLog) -> Unit = {}, reasoningDelta: (String) -> Unit = {},
        onRetry: (AiRetryEvent) -> Unit = {}, onRetryReset: () -> Unit = {}, cacheKey: String? = null, beforeAttempt: () -> Unit = {}, probeResponse: ((String, Boolean) -> Unit)? = null, delta: (String) -> Unit): AiReply = withContext(Dispatchers.IO) {
        val frozenMessages = messages.toString()
        val frozenTools = tools.toString()
        val frozenConfig = config.copy(requestHeaders = config.requestHeaders.toMap())
        val group = java.util.UUID.randomUUID().toString()
        var attempt = 1
        var precedingDelay = 0L
        var precedingReason = ""
        val diagnosticGroup = DiagnosticId.create()
        while (true) {
            currentCoroutineContext().ensureActive()
            var replacementStarted = false
            fun beginReplacement() {
                if (attempt > 1 && !replacementStarted) { onRetryReset(); replacementStarted = true }
            }
            beforeAttempt()
            val trace = RequestDiagnosticTrace(diagnostics, diagnosticGroup, frozenConfig.protocol, attempt)
            try {
                val reply = requestAttempt(frozenConfig, JSONArray(frozenMessages), JSONArray(frozenTools), forceTool, proxy,
                    imageData, { drafts ->
                        if (drafts.any { it.name.isNotEmpty() || it.arguments.isNotEmpty() }) beginReplacement()
                        if (attempt == 1 || replacementStarted) toolDelta(drafts)
                    },
                    { record -> trace.update(record); observe(record) },
                    { fragment -> if (fragment.isNotEmpty()) beginReplacement(); reasoningDelta(fragment) },
                    group, attempt, precedingDelay, precedingReason, cacheKey, probeResponse,
                    { fragment -> if (fragment.isNotEmpty()) beginReplacement(); delta(fragment) })
                // A successful empty replacement must not leave an earlier failed answer visible.
                beginReplacement()
                trace.finish(DiagnosticOutcome.Succeeded)
                return@withContext reply.copy(replayOwner = AiProtocolHistory.owner(frozenConfig))
            } catch (cancelled: CancellationException) { trace.finish(DiagnosticOutcome.Cancelled, AiFailure.Cancelled); throw cancelled }
            catch (error: AiTransportException) {
                trace.finish(DiagnosticOutcome.Failed, error.kind, diagnosticCode(error.diagnostic))
                currentCoroutineContext().ensureActive()
                val wait = if (attempt >= maxAttempts) null else AiRetryPolicy.delayMillis(attempt, error, kotlin.random.Random.nextLong(251))
                if (wait == null) throw error
                diagnostics?.record(DiagnosticEvent(DiagnosticStage.Request, DiagnosticOutcome.Retry, diagnosticGroup,
                    protocol = frozenConfig.protocol, failure = error.kind, attempt = attempt + 1, httpStatus = error.status, delayMillis = wait))
                onRetry(AiRetryEvent(attempt + 1, maxAttempts, wait, error.diagnostic, error.status))
                retryDelay(wait)
                currentCoroutineContext().ensureActive()
                precedingDelay = wait; precedingReason = error.diagnostic; attempt++
            } catch (error: Exception) {
                trace.finish(DiagnosticOutcome.Failed, AiFailure.Internal)
                throw error
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable retry state")
    }

    private suspend fun requestAttempt(originalConfig: AiConfig, messages: JSONArray, tools: JSONArray, forceTool: String?, proxy: String,
        imageData: (suspend (AiImageAttachment) -> String)?, toolDelta: (List<AiCallDraft>) -> Unit, observe: (AiRequestLog) -> Unit, reasoningDelta: (String) -> Unit,
        retryGroup: String, attempt: Int, retryDelayMs: Long, retryReason: String, cacheKey: String?, probeResponse: ((String, Boolean) -> Unit)?, delta: (String) -> Unit): AiReply = withContext(Dispatchers.IO) {
        val config = AiServiceRequestPolicy.effectiveConfig(originalConfig, forceTool)
        AiRequestHeaders.validate(config.requestHeaders)
        val redactor = AiLogRedactor(config.key, config.requestHeaders.values)
        fun clean(value: String): String = redactor.clean(value)
        val returns = ServerReturnCollector(redactor)
        val started = System.nanoTime()
        fun elapsed() = (System.nanoTime() - started) / 1000000
        var record = AiRequestLog(model = clean(config.model), origin = AiConfigStore.endpoint(config.endpoint).toHttpUrl().let { "${it.scheme}://${it.host}:${it.port}" },
            retryGroup = retryGroup, attempt = attempt, maxAttempts = maxAttempts, retryDelayMs = retryDelayMs, retryReason = retryReason, apiProtocol = config.protocol.name,
            contextChars = messages.toString().length, estimatedContextTokens = tokenBudget(config, messages, tools).inputTokens,
            contextWindowTokens = config.context.contextWindowTokens, contextOutputReserveTokens = config.parameters.maxTokens ?: minOf(8192, config.context.contextWindowTokens / 4))
        val lock = Any()
        fun update(change: (AiRequestLog) -> AiRequestLog) = synchronized(lock) {
            record = change(record).copy(elapsed = elapsed()); observe(record)
        }
        fun classify(error: Exception): AiFailure = when (error) {
            is AiTransportException -> error.kind
            is java.net.SocketTimeoutException, is java.io.InterruptedIOException -> AiFailure.IdleTimeout
            is IOException -> AiFailure.Network
            else -> AiFailure.Protocol
        }
        fun diagnostic(error: Exception): String = when (error) {
            is AiTransportException -> error.diagnostic
            is java.net.UnknownHostException -> "dns_resolution_failed"
            is javax.net.ssl.SSLException -> "tls_failed"
            is java.net.ConnectException -> "connect_failed"
            is java.net.SocketTimeoutException -> "network_read_or_connect_timeout"
            is java.io.InterruptedIOException -> "request_timeout"
            is java.io.EOFException -> "stream_eof"
            is org.json.JSONException -> "malformed_json"
            is IOException -> "network_io_failed"
            else -> "invalid_response_structure"
        }
        val imageMessages = wireImageMessages(messages, imageData)
        val wireMessages = AiProtocolHistory.messages(imageMessages.messages, config)
        val diagnosticMessages by lazy(LazyThreadSafetyMode.NONE) { AiProtocolHistory.messages(imageMessages.diagnosticMessages, config) }
        var address = ""
        val body = try {
            address = AiProviderRouting.requestUrl(config)
            when (config.protocol) {
            AiApiProtocol.Responses -> AiResponsesWire.request(config, wireMessages, tools, forceTool)
            AiApiProtocol.Anthropic -> AiAnthropicWire.request(config, wireMessages, tools, forceTool)
            AiApiProtocol.Gemini -> AiGeminiWire.request(config, wireMessages, tools, forceTool)
            AiApiProtocol.ChatCompletions -> JSONObject().put("model", config.model).put("messages", wireMessages).put("stream", true).apply { if (tools.length() > 0) put("tools", tools) }
            .put("stream_options", JSONObject().put("include_usage", true)).apply {
            config.parameters.validate()
            config.parameters.maxTokens?.let { put("max_tokens", it) }
            config.parameters.temperature?.let { put("temperature", it) }
            config.parameters.topP?.let { put("top_p", it) }
            config.parameters.frequencyPenalty?.let { put("frequency_penalty", it) }
            config.parameters.presencePenalty?.let { put("presence_penalty", it) }
            config.parameters.seed?.let { put("seed", it) }
            config.parameters.reasoningEffort?.let { put("reasoning_effort", it.wire) }
            if (config.parameters.thinking != AiThinking.Default) put("thinking", JSONObject().put("type", if (config.parameters.thinking == AiThinking.Enabled) "enabled" else "disabled"))
            forceTool?.let {
                put("tool_choice", JSONObject().put("type", "function").put("function", JSONObject().put("name", it)))
            }
        }
        }.also { AiServiceRequestPolicy.apply(config, it, cacheKey) } } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            val mapped = if (error is AiTransportException) error else AiTransportException(kind = AiFailure.RequestConfiguration, diagnostic = "invalid_request_configuration")
            update { it.copy(complete = true, failure = mapped.kind, diagnostic = mapped.diagnostic) }
            throw mapped
        }
        val payload = body.toString()
        // Large text-only requests would rebuild and parse an entire second provider payload
        // just to discard the bulk of it. Keep the byte count and the explicit omission marker.
        val omitPreview = payload.length > 240000 && (0 until messages.length()).none { messages.getJSONObject(it).has("zako_images") }
        val diagnosticPayload = if (omitPreview) "" else AiChatReasoning.diagnostic(when (config.protocol) {
            AiApiProtocol.Responses -> AiResponsesWire.diagnostic(AiResponsesWire.request(config, diagnosticMessages, tools, forceTool).also { AiServiceRequestPolicy.apply(config, it, cacheKey) })
            AiApiProtocol.Anthropic -> AiAnthropicWire.diagnostic(body)
            AiApiProtocol.Gemini -> AiGeminiWire.diagnostic(body)
            AiApiProtocol.ChatCompletions -> JSONObject(body.toString()).put("messages", scrubChatDiagnosticReasoning(diagnosticMessages))
        }).toString()
        val bytes = payload.toByteArray(Charsets.UTF_8)
        update { it.copy(request = clean(diagnosticPayload).take(240000), requestBytes = bytes.size,
            truncated = omitPreview || diagnosticPayload.length > 240000 || imageMessages.omitted > 0) }
        if (bytes.size > AI_REQUEST_MAX_BYTES) { update { it.copy(complete = true, failure = AiFailure.LocalResourceLimit, diagnostic = "local_request_32mib_limit") }; throw AiTransportException(kind = AiFailure.LocalResourceLimit, diagnostic = "local_request_32mib_limit") }
        // Resolve before enqueueing: transport errors are classified by the existing failure kinds.
        val http = try { clientFor(proxy) } catch (_: IllegalArgumentException) {
            update { it.copy(complete = true, failure = AiFailure.Network, diagnostic = "invalid_proxy") }
            throw AiTransportException(kind = AiFailure.Network, diagnostic = "invalid_proxy")
        }
        val request = AiProviderRouting.headers(Request.Builder().url(address), config)
            .post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation {
                // Publish ownership cancellation before socket callbacks can report its IOException.
                update { if (it.complete) it else it.copy(complete = true, failure = AiFailure.Cancelled, diagnostic = "cancelled") }
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val kind = classify(e)
                    update { if (it.complete) it else it.copy(complete = true, failure = kind, diagnostic = diagnostic(e)) }
                    if (continuation.isActive) continuation.resumeWithException(AiTransportException(kind = kind, diagnostic = diagnostic(e)))
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val reply = response.use {
                            returns.identify(it.header("x-request-id") ?: it.header("request-id") ?: it.header("x-goog-request-id"))
                            update { item -> item.copy(status = it.code, serverReturn = returns.snapshot("")) }
                            val originalSource = it.body?.source()
                            val capture = if (probeResponse != null && originalSource != null)
                                AiProbeResponseCapture(originalSource, redactor) else null
                            val source = capture?.source ?: originalSource
                            try {
                                if (!it.isSuccessful) {
                                    if (capture != null) {
                                        try { source?.request(AiProbeResponseCapture.LIMIT + 1) }
                                        catch (_: IOException) { /* Keep the original HTTP classification. */ }
                                    } else {
                                        returns.inspect { returns.rejected(source) }
                                        update { item -> if (item.complete) item else item.copy(serverReturn = returns.snapshot("")) }
                                    }
                                    throw AiTransportException.http(it.code, AiRetryPolicy.retryAfterMillis(it.header("Retry-After")))
                                }
                                if (source == null) throw AiTransportException(diagnostic = "missing_body")
                                if (config.parameters.service.streaming) {
                                    val fallback = capture ?: AiProbeResponseCapture(source, redactor)
                                    readProvider(if (capture == null) fallback.source else source, call, config, returns, fallback,
                                        ::elapsed, ::clean, ::update, delta, reasoningDelta, toolDelta)
                                } else {
                                    readComplete(source, call, config, returns, ::elapsed, ::clean, ::update, delta, reasoningDelta, toolDelta)
                                }
                            } finally {
                                capture?.result()?.let { preview -> probeResponse?.invoke(preview.body, preview.truncated) }
                            }
                        }
                        update { if (it.complete) it else it.copy(complete = true) }
                        if (continuation.isActive) continuation.resume(reply)
                    } catch (error: Exception) {
                        val kind = classify(error)
                        update { if (it.complete) it else it.copy(complete = true, failure = kind, diagnostic = diagnostic(error)) }
                        if (continuation.isActive) continuation.resumeWithException(if (error is AiTransportException) error else AiTransportException(kind = kind, diagnostic = diagnostic(error)))
                    }
                }
            })
        }
    }
    /** Typed provider events share request ownership, logging, cancellation and retry boundaries. */
    private fun readProvider(source: okio.BufferedSource, call: Call, config: AiConfig, returns: ServerReturnCollector,
        fallback: AiProbeResponseCapture, elapsed: () -> Long,
        clean: (String) -> String, update: ((AiRequestLog) -> AiRequestLog) -> Unit,
        delta: (String) -> Unit, reasoningDelta: (String) -> Unit, toolDelta: (List<AiCallDraft>) -> Unit): AiReply {
        var firstEvent: Long? = null; var firstText: Long? = null
        var events = 0; var bytes = 0L; var lastPublished = -100L
        var drafts = emptyList<AiCallDraft>()
        val textDelta: (String) -> Unit = { fragment ->
            if (fragment.isNotEmpty()) { firstText = firstText ?: elapsed(); delta(fragment) }
        }
        val draftDelta: (List<AiCallDraft>) -> Unit = { drafts = it }
        val stream: AiProviderStream = when (config.protocol) {
            AiApiProtocol.Responses -> AiResponsesStream(textDelta, reasoningDelta, draftDelta)
            AiApiProtocol.Anthropic -> AiAnthropicStream(textDelta, reasoningDelta, draftDelta)
            AiApiProtocol.Gemini -> AiGeminiStream(textDelta, reasoningDelta, draftDelta)
            AiApiProtocol.ChatCompletions -> AiChatStream(textDelta, reasoningDelta, draftDelta)
        }
        fun publish(force: Boolean = false) {
            val now = elapsed()
            if (!force && now - lastPublished < 100) return
            lastPublished = now
            toolDelta(drafts)
            val previewLimit = 16000 + ((config.requestHeaders.values + config.key).maxOfOrNull { it.length * 2 } ?: 0) + 1024
            val publicText = stream.text
            val preview = buildString {
                append(publicText.take(previewLimit))
                for (draft in drafts) {
                    if (length >= previewLimit) break
                    append("\n${draft.name}: ")
                    append(draft.arguments.take((previewLimit - length).coerceAtLeast(0)))
                }
            }
            update { record ->
                val point = AiStreamPoint(now, events, stream.textChars + stream.argumentChars, bytes)
                val points = if (record.points.lastOrNull()?.ms?.let { ms -> now / 1000 > ms / 1000 } != false)
                    (record.points + point).takeLast(256) else record.points.dropLast(1) + point
                if (record.complete) return@update record
                record.copy(firstEvent = firstEvent, firstText = firstText, events = events, textChars = stream.textChars,
                    serverReturn = returns.snapshot(publicText, drafts.isNotEmpty() || stream.argumentChars > 0),
                    argumentChars = stream.argumentChars, bytes = bytes, inputTokens = stream.inputTokens,
                    outputTokens = stream.outputTokens, cachedTokens = stream.cachedTokens, finish = stream.finish,
                    response = clean(preview).take(16000), truncated = record.truncated || stream.textChars + stream.argumentChars > 16000 || record.points.size >= 256,
                    points = points)
            }
        }
        fun dispatch(data: String) {
            bytes += data.toByteArray().size
            if (data == "[DONE]") {
                if (stream is AiChatStream) stream.markDone()
                else if (!stream.done) throw AiTransportException(diagnostic = "missing_done")
                return
            }
            firstEvent = firstEvent ?: elapsed(); events++
            val hadDrafts = drafts.isNotEmpty()
            val event = try { JSONObject(data) } catch (e: org.json.JSONException) {
                returns.inspect { returns.document(data) }; throw e
            }
            try { stream.accept(event) } catch (e: Exception) {
                if (e !is CancellationException) returns.inspect { returns.event(event) }
                throw e
            }
            if (call.isCanceled()) throw AiTransportException(kind = AiFailure.Cancelled, diagnostic = "cancelled")
            publish(force = !hadDrafts && drafts.isNotEmpty())
        }
        try {
            val frames = AiSseReader(source) { if (call.isCanceled()) throw AiTransportException(kind = AiFailure.Cancelled, diagnostic = "cancelled") }
            while (!stream.done) {
                val data = frames.next() ?: break
                if (data.isNotEmpty()) dispatch(data)
            }
            return stream.reply()
        } catch (e: Exception) {
            if (events == 0 && e !is CancellationException && !call.isCanceled()) returns.inspect { fallback.rejectedDocument(returns) }
            throw e
        } finally { publish(force = true) }
    }

    private fun readComplete(source: okio.BufferedSource, call: Call, config: AiConfig, returns: ServerReturnCollector, elapsed: () -> Long,
        clean: (String) -> String, update: ((AiRequestLog) -> AiRequestLog) -> Unit,
        delta: (String) -> Unit, reasoningDelta: (String) -> Unit, toolDelta: (List<AiCallDraft>) -> Unit): AiReply {
        // Bound the complete document before allocating a JSON tree; cancellation closes the socket.
        source.request(AI_REQUEST_MAX_BYTES.toLong() + 1)
        if (source.buffer.size > AI_REQUEST_MAX_BYTES)
            throw AiTransportException(kind = AiFailure.OutputLimit, diagnostic = "response_document_limit")
        val bytes = source.buffer.size
        val raw = source.readUtf8()
        val parser = org.json.JSONTokener(raw)
        val body = try {
            val parsed = parser.nextValue() as? JSONObject ?: throw AiTransportException(diagnostic = "invalid_response_structure")
            if (parser.nextClean() != '\u0000') throw AiTransportException(diagnostic = "invalid_response_structure")
            parsed
        } catch (e: Exception) {
            if (e !is CancellationException) {
                returns.inspect { returns.document(raw) }
                update { if (it.complete) it else it.copy(serverReturn = returns.snapshot("")) }
            }
            throw e
        }
        val stream: AiProviderStream
        val reply = try {
            stream = AiCompleteResponse.decode(config.protocol, body) { observed ->
                val now = elapsed()
                update { it.copy(firstEvent = now, events = 1, bytes = bytes,
                    inputTokens = observed.inputTokens, outputTokens = observed.outputTokens,
                    cachedTokens = observed.cachedTokens, finish = observed.finish) }
            }
            stream.reply()
        } catch (e: Exception) {
            if (e !is CancellationException) {
                returns.inspect { returns.event(body) }
                update { if (it.complete) it else it.copy(serverReturn = returns.snapshot("")) }
            }
            throw e
        }
        if (call.isCanceled()) throw AiTransportException(kind = AiFailure.Cancelled, diagnostic = "cancelled")
        val now = elapsed()
        // No partial JSON response or unvalidated tool drafts can reach the conversation.
        stream.reasoning.takeIf { it.isNotEmpty() }?.let(reasoningDelta)
        if (reply.text.isNotEmpty()) delta(reply.text)
        toolDelta(reply.calls.mapIndexed { index, value -> liveCallDraft(index, value.name, value.arguments) })
        update { it.copy(firstEvent = now, firstText = now.takeIf { reply.text.isNotEmpty() }, events = 1,
            bytes = bytes, textChars = stream.textChars, argumentChars = stream.argumentChars,
            inputTokens = stream.inputTokens, outputTokens = stream.outputTokens, cachedTokens = stream.cachedTokens,
            serverReturn = returns.snapshot(reply.text, reply.calls.isNotEmpty()),
            finish = stream.finish, response = clean(reply.text).take(16000),
            truncated = it.truncated || reply.text.length > 16000,
            points = listOf(AiStreamPoint(now, 1, stream.textChars + stream.argumentChars, bytes))) }
        return reply
    }

    suspend fun models(config: AiConfig, proxy: String = ""): List<String> = withContext(Dispatchers.IO) {
        val http = try { clientFor(proxy) } catch (_: IllegalArgumentException) {
            throw AiTransportException(kind = AiFailure.Network, diagnostic = "invalid_proxy")
        }
        val found = linkedSetOf<String>()
        val seenPages = mutableSetOf<String>()
        var page: String? = null
        repeat(10) {
            currentCoroutineContext().ensureActive()
            val url = AiProviderRouting.modelsUrl(config).newBuilder().apply {
                page?.let { token -> addQueryParameter(if (config.protocol == AiApiProtocol.Gemini) "pageToken" else "after_id", token) }
            }.build()
            val request = AiProviderRouting.headers(Request.Builder().url(url), config).build()
            val json: JSONObject =         suspendCancellableCoroutine { continuation ->
            val call = http.newBuilder().callTimeout(20, TimeUnit.SECONDS).build().newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(AiTransportException()) }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            if (!it.isSuccessful) throw AiTransportException.http(it.code)
                            val source = it.body?.source() ?: throw AiTransportException()
                            source.request(1024 * 1024 + 1L)
                            if (source.buffer.size > 1024 * 1024) throw AiTransportException()
                            JSONObject(source.readUtf8())
                        }
                        if (continuation.isActive) continuation.resume(result)
                    } catch (error: Exception) { if (continuation.isActive) continuation.resumeWithException(if (error is AiTransportException) error else AiTransportException()) }
                }
            })
            }
            found += AiProviderRouting.modelIds(json, config.protocol)
            if (found.size > 5000) throw AiTransportException(diagnostic = "model_catalog_limit")
            page = AiProviderRouting.nextPage(json, config.protocol) ?: return@withContext found.sorted().take(2000)
            if (!seenPages.add(requireNotNull(page))) throw AiTransportException(diagnostic = "model_catalog_pagination_loop")
        }
        throw AiTransportException(diagnostic = "model_catalog_page_limit")
    }

}
