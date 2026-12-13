package dev.zakocoder.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*

@Composable
internal fun AiAgentSettings(state: AiState, controller: AiController) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val label = stringResource(R.string.ai_auto_delegate)
        val editable = state.projectId != null && !state.active && !state.restoring && !state.historyError &&
            !state.permissionsLoading && !state.permissionsSaving
        val toggle = rememberWorkbenchClickFeedback { controller.setAutomaticDelegation(!state.automaticDelegation) }
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = label }
            .toggleable(state.automaticDelegation, enabled = editable, role = Role.Switch, onValueChange = { toggle() }),
            verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            WorkbenchSwitch(state.automaticDelegation, null, enabled = editable, modifier = Modifier.clearAndSetSemantics {})
        }
        Text(stringResource(R.string.ai_auto_delegate_hint), style = MaterialTheme.typography.bodySmall, color = muted)
        AnimatedVisibility(state.automaticDelegation) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!state.permissionsLoading && !AiSubagents.available(state.policy)) {
                    Text(stringResource(R.string.ai_child_blocked), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                } else {
                    Text(stringResource(R.string.ai_child_roles), style = MaterialTheme.typography.labelLarge)
                    Text(stringResource(R.string.ai_task_limits_hint), style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
        }
        if (state.active) Text(stringResource(R.string.ai_child_busy), style = MaterialTheme.typography.bodySmall, color = muted)
        AutoVerificationSwitch(state, controller)
        AiAgentTeamPanel(state, controller)
        AiTaskUsageContent(state)
    }
}

@Composable
internal fun AiTaskUsageContent(state: AiState) {
    val usage = state.taskUsage
    if (usage.requests == 0 && usage.tools == 0) return
    Text(stringResource(R.string.ai_task_usage, usage.requests, usage.tools, usage.tokens, usage.elapsedMs), style = MaterialTheme.typography.bodySmall)
    if (usage.estimatedRequests > 0) Text(stringResource(R.string.ai_task_usage_estimated, usage.estimatedRequests),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
