package dev.zakocoder.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*
import java.text.DateFormat
import java.util.Date

@Composable
private fun requestState(r: AiRequestLog): String {
    val label = stringResource(when {
        r.failure == AiFailure.Cancelled -> R.string.ai_failure_cancelled
        !r.serverReturn?.error.isNullOrBlank() -> R.string.request_return_error
        r.failure != null -> R.string.request_failed_short
        r.complete -> R.string.ai_phase_completed
        else -> R.string.ai_phase_receiving
    })
    return r.status?.let { stringResource(R.string.request_status_http, label, it) } ?: label
}

private fun emptyReturn(r: AiRequestLog) = when {
    !r.complete -> R.string.request_waiting
    r.failure == AiFailure.Cancelled -> R.string.ai_failure_cancelled
    r.diagnostic == "dns_resolution_failed" -> R.string.request_dns_failed
    r.diagnostic == "tls_failed" -> R.string.request_tls_failed
    r.diagnostic == "connect_failed" -> R.string.request_connect_failed
    r.status == null && r.failure == AiFailure.Network -> R.string.request_no_connection
    r.status == null -> r.failure?.label ?: R.string.request_no_connection
    r.serverReturn == null -> R.string.request_not_retained
    r.serverReturn.toolOnly -> R.string.request_tools_only
    r.serverReturn.interrupted -> R.string.request_incomplete
    else -> R.string.request_no_body
}

@Composable
@Suppress("DEPRECATION")
internal fun RequestDetail(request: AiRequestLog, requests: List<AiRequestLog>, onSelect: (String) -> Unit, close: () -> Unit) {
    val log = request.serverReturn
    val text = log?.text.orEmpty()
    val error = log?.error.orEmpty()
    val hasBody = text.isNotBlank() || error.isNotBlank()
    val serverId = log?.requestId?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.request_server_id, it) }
    val note = when {
        log?.clipped == true -> stringResource(R.string.request_return_clipped)
        request.failure == AiFailure.Cancelled -> stringResource(R.string.ai_failure_cancelled)
        log?.interrupted == true || (text.isNotEmpty() && request.failure != null) -> stringResource(R.string.request_incomplete)
        !request.complete -> stringResource(R.string.ai_phase_receiving)
        else -> null
    }
    val clipboard = LocalClipboardManager.current
    var copyFailed by remember { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val owner = when {
        request.compaction -> stringResource(R.string.ai_phase_compacting)
        request.agent.isNotBlank() -> request.agent
        else -> stringResource(R.string.request_owner_main)
    }
    AiFullScreen(stringResource(R.string.ai_request_details), close, action = {
        WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback {
            val content = listOfNotNull(text.takeIf { it.isNotBlank() }, error.takeIf { it.isNotBlank() }, serverId, note).joinToString("\n\n")
            copyFailed = try { clipboard.setText(AnnotatedString(content)); false } catch (_: RuntimeException) { true }
        }, enabled = hasBody, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.ai_log_copy)) }
    }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                val color = if (request.failure != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WorkbenchIcon(if (request.complete && request.failure == null) Glyph.Check else Glyph.Info, modifier = Modifier.size(18.dp), tint = color)
                    Text(requestState(request), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = color)
                    Text(stringResource(R.string.request_status_elapsed, requestElapsed(request)), style = MaterialTheme.typography.bodySmall, color = muted)
                }
                Text(stringResource(R.string.request_scope, request.turn, owner, request.attempt), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = muted)
            }
            if (copyFailed) item { Text(stringResource(R.string.request_log_copy_failed), color = MaterialTheme.colorScheme.error) }
            if (note != null && hasBody) item { Text(note, style = MaterialTheme.typography.bodySmall, color = muted) }
            if (hasBody) item { Text(stringResource(R.string.request_server_log), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge, color = muted) }
            if (error.isNotBlank()) items(logChunks(error)) { ReturnText(it) }
            if (serverId != null) item { ReturnText(serverId, secondary = true) }
            if (text.isNotBlank()) {
                if (error.isNotBlank()) item { Text(stringResource(R.string.request_log_partial), style = MaterialTheme.typography.labelLarge, color = muted) }
                items(logChunks(text)) { ReturnText(it) }
            }
            if (!hasBody) item { ReturnText(stringResource(emptyReturn(request))) }
            if (request.status != null && request.failure != null && error.isBlank() &&
                request.failure !in setOf(AiFailure.Cancelled, AiFailure.Http, AiFailure.Network)) item {
                Text(stringResource(request.failure.label), style = MaterialTheme.typography.bodySmall, color = muted)
            }
            item {
                DetailSection(R.string.request_section_info) {
                    Text(stringResource(R.string.ai_request_tokens, request.inputTokens?.toString() ?: stringResource(R.string.ai_usage_missing), request.outputTokens?.toString() ?: stringResource(R.string.ai_usage_missing), request.cachedTokens?.toString() ?: stringResource(R.string.ai_usage_missing)))
                    if (request.estimatedContextTokens > 0) Text(stringResource(R.string.ai_context_estimated_request, tokenWindowLabel(request.estimatedContextTokens), tokenWindowLabel(request.contextWindowTokens.toLong()), tokenWindowLabel(request.contextOutputReserveTokens.toLong())))
                    Text(stringResource(R.string.ai_request_identity, request.id, request.model, request.origin,
                        DateFormat.getDateTimeInstance().format(Date(request.started)), request.finish.ifBlank { "—" }))
                    AiApiProtocol.entries.firstOrNull { it.name == request.apiProtocol }?.let { Text(stringResource(R.string.ai_request_protocol, stringResource(protocolLabel(it)))) }
                    if (request.diagnostic.isNotBlank()) Text(stringResource(R.string.request_client_diagnostic, request.diagnostic))
                }
            }
            if (request.maxAttempts > 1) item {
                DetailSection(R.string.request_section_retry) {
                    Text(stringResource(R.string.ai_request_retry_attempt, request.attempt, request.maxAttempts, request.retryDelayMs))
                    Text(stringResource(R.string.ai_request_retry_group, request.retryGroup, request.retryReason.ifBlank { "—" }))
                    requests.filter { it.id != request.id && it.retryGroup.isNotEmpty() && it.retryGroup == request.retryGroup }.forEach { other ->
                        WorkbenchTextButton(onClick = { onSelect(other.id) }) {
                            Text(stringResource(R.string.ai_request_retry_badge, other.attempt, other.maxAttempts) + " · " + requestState(other))
                        }
                    }
                }
            }
            item {
                DetailSection(R.string.request_section_timing) {
                    Text(stringResource(R.string.ai_request_metrics, request.contextChars, request.requestBytes, request.textChars, request.argumentChars, request.events, request.bytes))
                    Text(stringResource(R.string.ai_request_latency, request.firstEvent?.toString() ?: "—", request.firstText?.toString() ?: "—"))
                    StreamChart(request)
                    if (request.points.isNotEmpty()) {
                        Text(stringResource(R.string.ai_request_timeline))
                        Text(request.points.joinToString("\n") { "${it.ms / 1000.0} / ${it.events} / ${it.chars} / ${it.bytes}" }, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

private fun logChunks(text: String) = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 4096, text.length)
        if (end < text.length) {
            val line = text.lastIndexOf('\n', end - 1)
            if (line > start + 2048) end = line + 1
            if (text[end - 1].isHighSurrogate()) end--
        }
        add(text.substring(start, end))
        start = end
    }
}

@Composable
private fun ReturnText(content: String, secondary: Boolean = false) {
    SelectionContainer {
        Text(content, Modifier.fillMaxWidth(), fontSize = if (secondary) 12.sp else 14.sp, lineHeight = 21.sp,
            color = if (secondary) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun DetailSection(title: Int, content: @Composable ColumnScope.() -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    WorkbenchCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
        Column {
            WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { expanded = !expanded }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(title), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
                WorkbenchIcon(if (expanded) Glyph.ChevronDown else Glyph.Next, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AnimatedVisibility(expanded) {
                androidx.compose.material3.ProvideTextStyle(MaterialTheme.typography.bodySmall) {
                    SelectionContainer { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content) }
                }
            }
        }
    }
}
