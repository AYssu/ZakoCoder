package dev.zakocoder.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.ai.WorkspaceTaskStatus
import dev.zakocoder.app.ai.WorkspaceTasks
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference

private val WorkspaceTaskStatus.label get() = when (this) {
    WorkspaceTaskStatus.Pending -> R.string.center_pending
    WorkspaceTaskStatus.Starting -> R.string.center_starting
    WorkspaceTaskStatus.Running -> R.string.center_running
    WorkspaceTaskStatus.Completed -> R.string.center_done
    WorkspaceTaskStatus.Failed -> R.string.center_failed
    WorkspaceTaskStatus.Cancelled -> R.string.center_cancelled
    WorkspaceTaskStatus.Interrupted -> R.string.center_interrupted
    WorkspaceTaskStatus.Waiting -> R.string.center_answer
    WorkspaceTaskStatus.Blocked -> R.string.center_blocked
}

@Composable
internal fun WorkspaceTaskPage(host: Workbench, close: () -> Unit) {
    val center = host.taskCenter
    val queue by center.rows.collectAsStateWithLifecycle()
    val status by center.state.collectAsStateWithLifecycle()
    val app by host.state.collectAsStateWithLifecycle()
    val ai by host.ai.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val projects = app.workspaces
    var selected by remember { mutableStateOf(app.selectedId) }
    val current = projects.indexOfFirst { it.id == selected }.coerceAtLeast(0)
    var text by remember { mutableStateOf("") }
    var after by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var rejected by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val pending = queue.filter { it.status == WorkspaceTaskStatus.Pending }
    val mutableRows = queue.filter { it.status in setOf(WorkspaceTaskStatus.Pending, WorkspaceTaskStatus.Starting, WorkspaceTaskStatus.Running) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    AiFullScreen(stringResource(R.string.center_title), close) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text(stringResource(R.string.center_hint), style = MaterialTheme.typography.bodySmall, color = muted) }
            status.problem?.let { error -> item { Text(stringResource(error), color = MaterialTheme.colorScheme.error) } }
            if (projects.isEmpty()) item { Text(stringResource(R.string.center_need_project)) }
            else item {
                WorkbenchCard(Modifier.fillMaxWidth()) {
                    WindowDropdownPreference(title = stringResource(R.string.center_workspace), items = projects.map { it.name },
                        selectedIndex = current, onSelectedIndexChange = { index -> selected = projects[index].id })
                    if (mutableRows.isNotEmpty() || after != null) {
                        val choices = listOf(stringResource(R.string.center_independent)) + mutableRows.map { row ->
                            stringResource(R.string.center_row, queue.indexOf(row) + 1, row.text.lineSequence().first().take(24))
                        }
                        WindowDropdownPreference(title = stringResource(R.string.center_after), items = choices,
                            selectedIndex = mutableRows.indexOfFirst { it.id == after } + 1,
                            onSelectedIndexChange = { index -> after = mutableRows.getOrNull(index - 1)?.id })
                    }
                    WorkbenchTextField(text, { if (it.length <= WorkspaceTasks.TEXT_LIMIT) text = it },
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp), enabled = !saving,
                        label = stringResource(R.string.center_prompt), minLines = 2, maxLines = 5)
                    if (rejected) Text(stringResource(R.string.center_not_added), Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback {
                        val project = projects[current].id
                        saving = true
                        scope.launch {
                            try {
                                rejected = !center.add(project, text, after)
                                if (!rejected) { text = ""; after = null } else if (mutableRows.none { it.id == after }) after = null
                            } finally { saving = false }
                        }
                    }, enabled = status.loaded && status.problem == null && text.isNotBlank() && !saving, modifier = Modifier.fillMaxWidth()) {
                        WorkbenchIcon(Glyph.Add, Modifier.size(16.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.center_add))
                    }
                }
            }
            if (queue.isEmpty() && status.loaded && projects.isNotEmpty()) item { Text(stringResource(R.string.center_empty), color = muted) }
            itemsIndexed(queue, key = { _, row -> row.id }) { index, row ->
                WorkbenchCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val project = projects.find { it.id == row.project }
                        Text(stringResource(R.string.center_row, index + 1, project?.name ?: stringResource(R.string.center_missing)), style = MaterialTheme.typography.titleSmall)
                        Text(row.text, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        row.after?.let { parent -> Text(stringResource(R.string.center_requires, queue.indexOfFirst { it.id == parent } + 1), color = muted, style = MaterialTheme.typography.bodySmall) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(row.status.label), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                                color = if (row.status in setOf(WorkspaceTaskStatus.Failed, WorkspaceTaskStatus.Interrupted)) MaterialTheme.colorScheme.error else muted)
                            if (row in mutableRows) WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { center.cancel(row.id) }) { Text(stringResource(R.string.center_cancel)) }
                            if (row.conversation != null && project != null && (!status.running || ai.conversationId == row.conversation)) {
                                WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback {
                                    close(); host.openBackgroundConversation(row.project, row.conversation)
                                }, enabled = !ai.active || ai.conversationId == row.conversation) { Text(stringResource(R.string.center_view)) }
                            }
                        }
                    }
                }
            }
            if (!status.running && queue.size > mutableRows.size) item {
                WorkbenchTextButton(onClick = { center.clearFinished() }) { Text(stringResource(R.string.center_clear)) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.center_count, pending.size), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            if (status.running) WorkbenchTextButton(onClick = { center.pauseAfterCurrent() }, enabled = !status.pausing) {
                Text(stringResource(if (status.pausing) R.string.center_pausing else R.string.center_pause))
            } else WorkbenchPrimaryButton(onClick = { confirm = true }, enabled = status.problem == null && pending.isNotEmpty() && ai.configured && !ai.active && !app.busy && !saving) {
                Text(stringResource(R.string.center_start))
            }
        }
        if (confirm) WorkbenchAlertDialog(onDismissRequest = { confirm = false }, title = { Text(stringResource(R.string.center_start)) },
            text = { Text(stringResource(R.string.center_confirm, ai.model)) }, confirmButton = {
                WorkbenchDialogButton(onClick = { confirm = false; center.start() }) { Text(stringResource(R.string.center_start)) }
            }, dismissButton = { WorkbenchDialogButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } })
    }
}
