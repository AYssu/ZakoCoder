package dev.zakocoder.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.memory.MemoryActivity
import dev.zakocoder.app.memory.MemoryActivityPhase
import dev.zakocoder.app.memory.MemoryController

@Composable
internal fun MemorySettingsPage(controller: MemoryController, onOrganize: () -> Unit, close: () -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle()
    var confirmAutoApply by rememberSaveable { mutableStateOf(false) }
    val working = state.activity.phase == MemoryActivityPhase.Running
    AiFullScreen(stringResource(R.string.agent_memory_settings), close) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.agent_memory_automation_intro), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            DetailGroup(stringResource(R.string.agent_memory_automation_title)) {
                MemorySettingToggle(stringResource(R.string.agent_memory_automatic), stringResource(R.string.agent_memory_automatic_hint),
                    state.settings.automaticEnabled, state.loaded && !state.busy, controller::setAutomaticEnabled)
                GroupDivider()
                MemorySettingToggle(stringResource(R.string.agent_memory_auto_apply), stringResource(R.string.agent_memory_auto_apply_hint),
                    state.settings.autoApply, state.loaded && !state.busy) {
                    if (it) confirmAutoApply = true else controller.setAutoApply(false)
                }
            }
            DetailGroup(stringResource(R.string.agent_memory_organize_title)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.agent_memory_organize_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (state.activity.phase != MemoryActivityPhase.Idle) MemoryActivityLine(state.activity)
                    if (working) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
                    WorkbenchPrimaryButton(onClick = rememberWorkbenchClickFeedback(onOrganize), enabled = state.loaded && !state.busy && !working,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.agent_memory_organize_now)) }
                }
            }
            state.error?.let { MemoryError(it) }
            DetailGroup(stringResource(R.string.agent_memory_about)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.agent_memory_intro), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.agent_memory_privacy), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(R.string.agent_memory_usage_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (confirmAutoApply) WorkbenchAlertDialog(onDismissRequest = { confirmAutoApply = false },
        title = { Text(stringResource(R.string.agent_memory_auto_apply_confirm)) },
        text = { Text(stringResource(R.string.agent_memory_auto_apply_warning)) },
        confirmButton = { WorkbenchDialogButton(onClick = { controller.setAutoApply(true); confirmAutoApply = false }) {
            Text(stringResource(R.string.agent_memory_auto_apply_enable))
        } },
        dismissButton = { WorkbenchDialogButton(onClick = { confirmAutoApply = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun MemorySettingToggle(title: String, hint: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Any) {
    val click = rememberWorkbenchClickFeedback { change(!checked) }
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = click).padding(16.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        WorkbenchSwitch(checked, { change(it) }, enabled = enabled)
    }
}

@Composable
internal fun MemoryActivityLine(activity: MemoryActivity) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(when (activity.phase) {
            MemoryActivityPhase.Idle -> R.string.agent_memory_activity_idle
            MemoryActivityPhase.Queued -> R.string.agent_memory_activity_queued
            MemoryActivityPhase.Running -> R.string.agent_memory_activity_running
            MemoryActivityPhase.Completed -> R.string.agent_memory_activity_completed
            MemoryActivityPhase.Failed -> R.string.agent_memory_activity_failed
        }), style = MaterialTheme.typography.bodySmall,
            color = if (activity.phase == MemoryActivityPhase.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (activity.phase == MemoryActivityPhase.Completed) Text(
            if (activity.usageReported) stringResource(R.string.agent_memory_activity_summary, activity.proposed, activity.inputTokens, activity.outputTokens)
            else stringResource(R.string.agent_memory_activity_summary_unknown, activity.proposed),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        activity.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        activity.lastRunAt?.let { Text(stringResource(R.string.agent_memory_last_organized, memoryDate(it)),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
