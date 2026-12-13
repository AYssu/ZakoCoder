package dev.zakocoder.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.WorkbenchState
import dev.zakocoder.app.ai.AiConversation
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private data class DrawerThreads(val project: String?, val conversation: String, val conversations: List<AiConversation>,
    val locked: Boolean, val loading: Boolean, val historyError: Boolean)

/** Only the conversation region scrolls; utility navigation belongs to the fixed drawer footer. */
@Composable
internal fun ConversationDrawer(workbench: Workbench, state: WorkbenchState, visible: Boolean, busy: Boolean,
    error: Boolean, onManage: () -> Unit, onOpen: (String, String?) -> Unit,
    searching: Boolean = false, onSearchDismiss: () -> Unit = {}) {
    val threads by remember(workbench) {
        workbench.ai.state.map { DrawerThreads(it.projectId, it.conversationId, it.conversations,
            it.active || it.restoring || it.permissionsSaving, it.permissionsLoading, it.historyError) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(DrawerThreads(null, "", emptyList(), true, true, false))
    var expanded by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var initialized by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Pair<String, String>?>(null) }
    var moving by remember { mutableStateOf<Pair<String, String>?>(null) }
    var moveBusy by remember { mutableStateOf(false) }
    var moveFailed by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var deleteBusy by remember { mutableStateOf(false) }
    var deleteFailed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(visible, state.selectedId) {
        if (visible && !initialized && state.selectedId != null) {
            expanded = listOfNotNull(state.selectedId); initialized = true
        }
    }
    val canCreate = !creating && !moveBusy && !deleteBusy && !busy && !state.busy && !threads.locked && !threads.loading && !threads.historyError
    if (searching) ConversationSearchSheet(state.projects,
        search = { query -> workbench.ai.searchConversations(state.projects.map { it.id }, query) },
        onHit = { project, conversation, entry ->
            onSearchDismiss()
            workbench.ai.focusConversationEntry(project, conversation, entry)
            onOpen(project, conversation)
        }, onDismiss = onSearchDismiss)
    deleting?.let { (project, conversation) ->
        WorkbenchAlertDialog(onDismissRequest = { if (!deleteBusy) deleting = null },
            title = { Text(stringResource(R.string.conversation_actions)) },
            text = { Column {
                Text(stringResource(R.string.ai_history_delete_detail))
                WorkbenchTextButton(enabled = canCreate, onClick = { deleting = null; moveFailed = false; moving = project to conversation }) {
                    Text(stringResource(R.string.conversation_move))
                }
            } },
            confirmButton = { WorkbenchDialogButton(enabled = canCreate && !deleteBusy, onClick = {
                deleteBusy = true
                deleting = null
                scope.launch {
                    try {
                        deleteFailed = !workbench.ai.deleteConversation(project, conversation)
                        if (!deleteFailed) revision++
                    } finally { deleteBusy = false }
                }
            }) { Text(stringResource(R.string.ai_history_delete), color = MaterialTheme.colorScheme.error) } },
            dismissButton = { WorkbenchDialogButton(enabled = !deleteBusy, onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } })
    }
    moving?.let { (source, conversation) ->
        WorkbenchAlertDialog(onDismissRequest = { if (!moveBusy) moving = null },
            title = { Text(stringResource(R.string.conversation_move)) },
            text = { Column {
                Text(stringResource(R.string.conversation_move_detail), style = MaterialTheme.typography.bodySmall)
                val destinations = state.workspaces.filterNot { it.id == source }
                if (destinations.isEmpty()) Text(stringResource(R.string.conversation_move_no_workspaces))
                destinations.forEach { target ->
                    WorkbenchTextButton(enabled = canCreate, onClick = {
                        moveBusy = true
                        scope.launch {
                            try {
                                val moved = workbench.moveConversation(source, conversation, target.id)
                                moveFailed = !moved
                                if (moved) { revision++; moving = null; onOpen(target.id, conversation) }
                            } finally { moveBusy = false }
                        }
                    }) { Text(target.name) }
                }
                if (moveBusy) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
                if (moveFailed) Text(stringResource(R.string.conversation_move_failed), color = MaterialTheme.colorScheme.error)
            } },
            confirmButton = {},
            dismissButton = { WorkbenchDialogButton(enabled = !moveBusy, onClick = { moving = null }) { Text(stringResource(R.string.cancel)) } })
    }
    Column(Modifier.fillMaxSize()) {
        WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback {
            creating = true
            scope.launch { try {
                workbench.generalConversationProject()?.let { onOpen(it, null) } ?: run { deleteFailed = true }
            } finally { creating = false } }
        }, enabled = canCreate,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 48.dp)) {
            WorkbenchIcon(Glyph.Add, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.drawer_new_conversation), Modifier.weight(1f), fontSize = 14.sp)
        }
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.drawer_conversations), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            WorkbenchTextButton(onClick = onManage, enabled = !busy) { Text(stringResource(R.string.drawer_manage_workspaces), fontSize = 12.sp) }
        }
        if (deleteFailed) Text(stringResource(R.string.drawer_delete_failed), Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (busy) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp))
        if (error) Text(stringResource(R.string.drawer_open_failed), Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp)) {
            if (state.projects.isEmpty()) item {
                Text(stringResource(R.string.drawer_no_workspaces), Modifier.padding(24.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            itemsIndexed(state.projects.sortedByDescending { it.general }, key = { _, project -> project.id }) { index, project ->
                val open = project.id in expanded
                val current = threads.project == project.id
                var stored by remember(project.id) { mutableStateOf<List<AiConversation>>(emptyList()) }
                var loading by remember(project.id) { mutableStateOf(true) }
                var failed by remember(project.id) { mutableStateOf(false) }
                var retry by remember(project.id) { mutableIntStateOf(0) }
                LaunchedEffect(open, visible, current, retry, revision) {
                    if (!open || !visible || current) return@LaunchedEffect
                    loading = true; failed = false
                    try { stored = workbench.ai.listConversations(project.id) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                    finally { loading = false }
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    val angle by animateFloatAsState(if (open) 90f else 0f, tween(180), label = "workspace-chevron")
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = rememberWorkbenchClickFeedback { expanded = if (open) expanded - project.id else expanded + project.id })
                        .heightIn(min = 48.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        WorkbenchIcon(Glyph.Projects, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(8.dp))
                        Text(project.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                        WorkbenchIcon(Glyph.Next, modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = angle },
                            description = stringResource(if (open) R.string.drawer_collapse_workspace else R.string.drawer_expand_workspace))
                    }
                    AnimatedVisibility(open) {
                        Column {
                            val isLoading = if (current) threads.loading else loading
                            val isFailed = if (current) threads.historyError else failed
                            val conversations = if (current) threads.conversations else stored
                            when {
                                isLoading -> Text(stringResource(R.string.loading), Modifier.padding(start = 40.dp, top = 12.dp, bottom = 12.dp), style = MaterialTheme.typography.bodySmall)
                                isFailed -> WorkbenchTextButton(onClick = { if (current) onManage() else retry++ }, modifier = Modifier.padding(start = 28.dp)) {
                                    Text(stringResource(R.string.drawer_history_retry), fontSize = 12.sp)
                                }
                                else -> {
                                    conversations.forEach { conversation ->
                                        val selected = current && threads.conversation == conversation.id
                                        Text(conversation.title.ifBlank { stringResource(R.string.ai_empty_conversation) },
                                            Modifier.fillMaxWidth().padding(start = 28.dp, end = 0.dp, top = 2.dp, bottom = 2.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .45f) else androidx.compose.ui.graphics.Color.Transparent)
                                                .semantics { this.selected = selected }
                                                .combinedClickable(enabled = !busy && !state.busy && !threads.loading && (!threads.locked || selected),
                                                    onClick = { onOpen(project.id, conversation.id) },
                                                    onLongClickLabel = stringResource(R.string.ai_history_delete),
                                                    onLongClick = if (canCreate) ({ deleteFailed = false; deleting = project.id to conversation.id }) else null)
                                                .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 14.dp),
                                            maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, lineHeight = 18.sp,
                                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { onOpen(project.id, null) }, enabled = canCreate,
                                        modifier = Modifier.padding(start = 28.dp).heightIn(min = 48.dp)) {
                                        WorkbenchIcon(Glyph.Add, modifier = Modifier.size(14.dp)); Spacer(Modifier.width(8.dp))
                                        Text(stringResource(if (project.general) R.string.drawer_new_conversation else R.string.drawer_new_in_workspace), fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                    if (index < state.projects.lastIndex) HorizontalDivider(
                        Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        thickness = .5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
                }
            }
        }
    }
}
