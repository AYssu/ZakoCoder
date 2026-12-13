package dev.zakocoder.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.AiModelsState
import dev.zakocoder.app.ai.AiProbe
import kotlinx.coroutines.delay

/** Same grouped form vocabulary as model configuration; bounded output scrolls independently. */
@Composable
internal fun AiModelProbeProgressContent(state: AiModelsState) {
    val progress = state.probeProgress ?: return
    var clock by remember(progress.startedAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.probe, progress.startedAt) {
        while (state.probe == AiProbe.Testing) { clock = System.currentTimeMillis(); delay(100) }
    }
    val elapsed = if (state.probe == AiProbe.Testing) (clock - progress.startedAt).coerceAtLeast(progress.elapsedMs) else progress.elapsedMs
    val stage = when {
        state.probe == AiProbe.Cancelled -> R.string.ai_probe_cancelled
        state.probe == AiProbe.Passed -> R.string.ai_probe_verified
        state.probe == AiProbe.Failed -> R.string.ai_probe_failed
        progress.events > 0 -> R.string.ai_probe_receiving
        progress.status != null -> R.string.ai_probe_waiting
        else -> R.string.ai_probe_connecting
    }
    WorkbenchCard(modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.ai_probe_live_title), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(stringResource(stage), style = MaterialTheme.typography.bodySmall,
                color = if (state.probe == AiProbe.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            val checks = dev.zakocoder.app.ai.AiModelProbeChecks.from(state)
            Text(stringResource(if (checks.connected) R.string.ai_probe_connection_passed else R.string.ai_probe_connection_unverified),
                style = MaterialTheme.typography.bodySmall)
            Text(stringResource(if (checks.toolsVerified) R.string.ai_probe_tools_passed else R.string.ai_probe_tools_unverified),
                style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.ai_probe_thinking_unverified), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.ai_probe_elapsed, elapsed / 1000.0), style = MaterialTheme.typography.labelSmall)
                progress.status?.let { Text(stringResource(R.string.ai_probe_http, it), style = MaterialTheme.typography.labelSmall) }
                Text(stringResource(R.string.ai_probe_events, progress.events), style = MaterialTheme.typography.labelSmall)
                progress.firstEventMs?.let { Text(stringResource(R.string.ai_probe_first_event, it), style = MaterialTheme.typography.labelSmall) }
            }
            val failed = state.probe == AiProbe.Failed
            val response = if (failed) progress.responseBody else progress.preview
            var expanded by remember(progress.startedAt) { mutableStateOf(false) }
            if (failed || response.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (failed) WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (expanded) R.string.ai_probe_hide_response else R.string.ai_probe_show_response))
                } else Text(stringResource(R.string.ai_probe_response), style = MaterialTheme.typography.labelMedium)
                if (!failed || expanded) {
                    SelectionContainer {
                        Text(response.ifEmpty { stringResource(R.string.ai_probe_no_response) },
                            modifier = Modifier.fillMaxWidth().heightIn(max = 176.dp).verticalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                    if (if (failed) progress.responseTruncated else progress.truncated)
                        Text(stringResource(R.string.ai_probe_truncated), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(stringResource(R.string.ai_probe_no_execution), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
