package dev.zakocoder.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*

@Composable
internal fun ResumeProgressBar(state: AiState, onChanges: () -> Unit, onLog: (String) -> Unit,
    onAgents: () -> Unit, onResume: () -> Unit) {
    val summary = remember(state) { resumeProgress(state) }
    var details by remember(state.projectId, state.conversationId, state.turn) { mutableStateOf(false) }
    val uncertain = state.resumePoint?.uncertain == true
    val caption = listOfNotNull(
        if (summary.written > 0) stringResource(R.string.resume_writes, summary.written) else null,
        if (summary.review.isNotEmpty()) stringResource(R.string.resume_checks, summary.review.size) else null,
        if (summary.drafts > 0) stringResource(R.string.resume_drafts, summary.drafts) else null,
        if (summary.limited) stringResource(R.string.verification_partial) else null,
    ).joinToString(" · ").ifEmpty { stringResource(R.string.resume_inspect) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Button,
            onClick = rememberWorkbenchClickFeedback { details = true }), verticalAlignment = Alignment.CenterVertically) {
            Text(caption, modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall)
            WorkbenchIcon(Glyph.Next, Modifier.size(16.dp))
        }
        WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback(onResume), enabled = !state.historyError && !state.restoring &&
            !state.permissionsLoading && !state.permissionsSaving) { Text(stringResource(R.string.ai_resume_task)) }
    }
    if (details) WorkbenchSheet(stringResource(R.string.resume_inspect), { details = false }) {
        val finish = LocalWorkbenchSheetAction.current
        if (uncertain) Text(stringResource(R.string.ai_resume_uncertain), style = MaterialTheme.typography.bodySmall)
        if (summary.limited) Text(stringResource(R.string.verification_limited), style = MaterialTheme.typography.bodySmall)
        if (summary.written > 0) {
            Text(stringResource(R.string.resume_recorded, summary.written))
            WorkbenchTextButton(onClick = { finish(onChanges) }) { Text(stringResource(R.string.verification_changes)) }
        } else Text(stringResource(R.string.resume_no_writes))
        if (summary.review.isNotEmpty()) {
            Text(stringResource(R.string.resume_checks, summary.review.size))
            summary.review.forEachIndexed { index, event ->
                val status = when {
                    event.exitCode != null -> stringResource(R.string.verification_exit, event.exitCode)
                    event.status == AiToolStatus.Succeeded -> stringResource(R.string.verification_unknown)
                    else -> stringResource(event.status.label)
                }
                WorkbenchTextButton(onClick = { finish { onLog(event.id) } }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.resume_operation, index + 1, stringResource(requireNotNull(event.tool).label), status), Modifier.weight(1f))
                    WorkbenchIcon(Glyph.Next, Modifier.size(16.dp))
                }
            }
        }
        if (summary.drafts > 0) {
            Text(stringResource(R.string.resume_expired, summary.drafts))
            WorkbenchTextButton(onClick = { finish(onAgents) }) { Text(stringResource(R.string.ai_agent_settings)) }
        }
    }
}
