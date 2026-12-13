package dev.zakocoder.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.ai.*
import dev.zakocoder.app.ui.theme.LocalWorkbenchPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Checkbox as MiuixCheckbox

private data class CheckpointDecision(
    val checkpoint: AiCheckpoint,
    val recovery: AiCheckpointRecovery?,
    val workspaceRevision: Int,
    val selections: List<AiCheckpointSelection>,
    val keep: Boolean = false,
)

@Composable
internal fun AiCheckpointSheet(workbench: Workbench,
    onFork: (suspend (conversation: String, turn: Int) -> Boolean)? = null, close: () -> Unit) {
    val ai by workbench.ai.state.collectAsStateWithLifecycle()
    key(ai.projectId) { AiCheckpointContent(workbench, close, onFork) }
}

@Composable
private fun AiCheckpointContent(workbench: Workbench, close: () -> Unit,
    onFork: (suspend (conversation: String, turn: Int) -> Boolean)?) {
    val ai by workbench.ai.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var records by remember { mutableStateOf(emptyList<AiCheckpoint>()) }
    var changes by remember { mutableStateOf(emptyList<AiCheckpointChange>()) }
    var selected by remember { mutableStateOf<AiCheckpoint?>(null) }
    var review by remember { mutableStateOf<AiReview?>(null) }
    var expandedScope by remember { mutableStateOf(false) }
    var restoreFailed by remember { mutableStateOf(false) }
    var recovery by remember { mutableStateOf<AiCheckpointRecovery?>(null) }
    var decision by remember { mutableStateOf<CheckpointDecision?>(null) }
    var applying by remember { mutableStateOf(false) }
    var selectionError by remember { mutableStateOf(false) }
    var notice by remember(selected?.id) { mutableIntStateOf(0) }
    var forkTarget by remember { mutableStateOf<AiCheckpoint?>(null) }
    var forking by remember { mutableStateOf(false) }
    var forkFailed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    // Missing = unselected, empty set = entire file, non-empty set = only these reviewed hunks.
    var picks by remember(selected?.id, revision, ai.workspaceRevision) { mutableStateOf(emptyMap<String, Set<String>>()) }
    var expanded by remember(selected?.id, revision, ai.workspaceRevision) { mutableStateOf<String?>(null) }
    val expandedChange = changes.firstOrNull { it.path == expanded }
    val hunks = key(expandedChange) {
        produceState<List<AiCheckpointHunk>?>(null) {
            if (expandedChange != null) value = withContext(Dispatchers.Default) { expandedChange.hunks() }
        }.value
    }
    val busy = applying || ai.restoring || forking
    val canAct = !busy && !loading && !failed && !restoreFailed && !ai.active && selected?.restored == false
    fun choose(path: String, selection: Set<String>?) {
        notice = 0
        picks = if (selection == null) picks - path else picks + (path to selection)
    }
    fun confirm(keep: Boolean, full: Boolean = false) {
        val checkpoint = selected ?: return
        if (full != picks.isEmpty()) return
        val targets = changes.mapNotNull { change -> picks[change.path]?.let { AiCheckpointSelection(change, it) } }
        if (canAct && targets.size == picks.size && (targets.isNotEmpty() || !keep)) {
            decision = CheckpointDecision(checkpoint, recovery, ai.workspaceRevision, targets, keep)
        }
    }
    LaunchedEffect(ai.projectId, revision, selected?.id, ai.workspaceRevision) {
        loading = true; failed = false
        changes = emptyList(); recovery = null
        try {
            val key = selected?.id
            records = workbench.ai.checkpointList()
            val item = records.firstOrNull { it.id == key }
            selected = item
            if (item == null) Unit
            else if (!item.sealed && !item.restored) {
                recovery = workbench.ai.reviewInterruptedCheckpoint(item.id)
                changes = recovery!!.changes
            } else changes = workbench.ai.checkpointChanges(item.id)
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    WorkbenchSheet(stringResource(R.string.ai_checkpoints), close, dismissible = !busy) {
        if (selected == null) Text(stringResource(R.string.ai_checkpoint_file_only), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            if (selected != null) WorkbenchTextButton(enabled = !busy, onClick = { restoreFailed = false; selected = null }) {
                WorkbenchIcon(Glyph.Left, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.editor_back))
            }
            WorkbenchTextButton(onClick = { expandedScope = !expandedScope }) {
                Text(stringResource(if (expandedScope) R.string.ai_checkpoint_scope_less else R.string.ai_checkpoint_scope_more))
            }
        }
        if (expandedScope) Text(stringResource(R.string.ai_checkpoint_scope), style = MaterialTheme.typography.bodySmall)
        if (loading || applying) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
        if (applying && decision == null) Text(stringResource(R.string.checkpoint_selection_processing), style = MaterialTheme.typography.bodySmall)
        if (notice != 0 && !loading && !failed && !applying) Text(stringResource(notice), style = MaterialTheme.typography.bodySmall)
        if (restoreFailed) {
            Text(stringResource(if (selectionError) R.string.checkpoint_selection_conflict else R.string.ai_checkpoint_conflict), color = MaterialTheme.colorScheme.error)
            records.firstOrNull { it.id == selected?.id }?.takeIf { it.restoredCount > 0 }?.let { Text(stringResource(R.string.ai_checkpoint_partial, it.restoredCount)) }
            WorkbenchTextButton(enabled = !busy, onClick = { restoreFailed = false; revision++ }) { Text(stringResource(R.string.ai_checkpoint_review_again)) }
        }
        if (failed) {
            Text(stringResource(R.string.ai_checkpoint_load_error), color = MaterialTheme.colorScheme.error)
            WorkbenchTextButton(onClick = { revision++ }) { Text(stringResource(R.string.editor_retry)) }
        }
        if (selected?.sealed == false && selected?.restored != true) Text(stringResource(R.string.ai_checkpoint_interrupted_review), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (recovery?.limited == true) Text(stringResource(R.string.ai_checkpoint_limited), color = MaterialTheme.colorScheme.error)
        recovery?.takeIf { it.restoredCount > 0 }?.let { Text(stringResource(R.string.ai_checkpoint_partial, it.restoredCount)) }
        if (selected != null) {
            val checkpoint = selected!!
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(ai.conversations.firstOrNull { it.id == checkpoint.conversation }?.title
                    ?: stringResource(R.string.ai_checkpoint_conversation, checkpoint.conversation.take(8)),
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.project_validation_turn, checkpoint.turn), style = MaterialTheme.typography.labelMedium)
            }
            if (checkpoint.conversation == ai.conversationId) ai.timeline.firstOrNull {
                it.turn == checkpoint.turn && it.role == AiRole.User
            }?.let { Text(it.text, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        if (selected != null && changes.any { it.selectable }) Text(stringResource(R.string.checkpoint_select_hint),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (selected == null) {
                if (records.isEmpty() && !loading && !failed) item { Text(stringResource(R.string.ai_checkpoint_empty)) }
                items(records, key = { it.id }) { item ->
                    WorkbenchCard(color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(), enabled = !loading && !failed, onClick = { selected = item }) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(ai.conversations.firstOrNull { it.id == item.conversation }?.title
                            ?: stringResource(R.string.ai_checkpoint_conversation, item.conversation.take(8)),
                            style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(item.created)))
                        Text(if (!item.sealed && !item.restored) stringResource(R.string.ai_checkpoint_unsealed_row, item.turn) else stringResource(R.string.ai_checkpoint_row, item.turn, item.changed), style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(if (item.conversation == ai.conversationId) R.string.ai_checkpoint_current_conversation else R.string.ai_checkpoint_other_conversation),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (item.conversation == ai.conversationId) ai.timeline.firstOrNull { it.turn == item.turn && it.role == AiRole.User }
                            ?.let { Text(it.text, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        if (!item.sealed && !item.restored) Text(stringResource(R.string.ai_checkpoint_unsealed), style = MaterialTheme.typography.bodySmall)
                        if (item.limited) Text(stringResource(R.string.ai_checkpoint_limited), style = MaterialTheme.typography.bodySmall)
                        if (item.restoredCount > 0 && !item.restored) Text(stringResource(R.string.ai_checkpoint_partial, item.restoredCount), style = MaterialTheme.typography.bodySmall)
                        if (item.keptCount > 0) Text(stringResource(R.string.checkpoint_selection_kept_count, item.keptCount), style = MaterialTheme.typography.bodySmall)
                        if (item.restored) Text(stringResource(if (item.selectionApplied) R.string.checkpoint_selection_resolved else R.string.ai_checkpoint_restored), style = MaterialTheme.typography.bodySmall)
                    } }
                }
            } else {
                if (changes.isEmpty() && !loading && !failed) item { Text(stringResource(R.string.ai_no_changes)) }
                changes.forEach { change ->
                    val path = change.path
                    val chosen = picks[path]
                    item(key = "file:$path") {
                        CheckpointChangeRow(change, chosen, expanded == path, canAct, !loading && !failed && !busy,
                            toggle = { choose(path, if (chosen == null) emptySet() else null) },
                            expand = { expanded = if (expanded == path) null else path },
                            review = { review = AiReview(path, change.before, change.after, change.directory, change.beforeMode, change.afterMode) })
                    }
                    if (expanded == path) {
                        item(key = "hint:$path") {
                            if (hunks == null) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
                            else Text(stringResource(R.string.checkpoint_hunks_hint), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (hunks != null) items(hunks.size, key = { hunks[it].id }) { index ->
                            val block = hunks[index]
                            val checked = chosen != null && (chosen.isEmpty() || block.id in chosen)
                            CheckpointHunkRow(block, index, checked, canAct, toggle = {
                                val current = if (chosen != null && chosen.isEmpty()) hunks.map { it.id }.toSet() else chosen.orEmpty()
                                val next = if (checked) current - block.id else current + block.id
                                choose(path, next.takeIf { it.isNotEmpty() })
                            }, review = { review = AiReview(path, block.before, block.after) })
                        }
                    }
                }
            }
        }
        if (forkFailed) Text(stringResource(R.string.ai_checkpoint_fork_failed), color = MaterialTheme.colorScheme.error)
        if (picks.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.checkpoint_selection_count, picks.values.count { it.isEmpty() },
                    picks.values.sumOf { it.size }), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                WorkbenchTextButton(enabled = !busy, onClick = { picks = emptyMap() }) { Text(stringResource(R.string.checkpoint_selection_clear)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WorkbenchTextButton(modifier = Modifier.weight(1f), enabled = canAct, onClick = { confirm(false) }) {
                    Text(stringResource(R.string.checkpoint_selection_undo), color = if (canAct) MaterialTheme.colorScheme.error else LocalContentColor.current)
                }
                WorkbenchSecondaryButton(modifier = Modifier.weight(1f), enabled = canAct, onClick = { confirm(true) }) {
                    Text(stringResource(R.string.checkpoint_selection_keep))
                }
            }
        } else {
            if (selected != null && onFork != null) WorkbenchTextButton(onClick = { forkTarget = selected },
                enabled = !loading && !failed && !busy && !ai.active) { Text(stringResource(R.string.ai_checkpoint_fork)) }
            if (selected != null && (changes.isNotEmpty() || (recovery?.restoredCount ?: 0) > 0)) {
                WorkbenchSecondaryButton(onClick = { confirm(keep = false, full = true) }, enabled = canAct) {
                    Text(stringResource(if (selected?.selectionApplied == true) R.string.checkpoint_selection_remaining else R.string.ai_checkpoint_restore))
                }
            }
        }
    }
    forkTarget?.let { target ->
        WorkbenchAlertDialog(onDismissRequest = { if (!forking) forkTarget = null },
            dismissible = !forking,
            title = { Text(stringResource(R.string.ai_checkpoint_fork)) },
            text = { Text(stringResource(R.string.ai_checkpoint_fork_detail, target.turn)) },
            confirmButton = { val finish = LocalWorkbenchDialogAction.current
                WorkbenchTextButton(enabled = !forking && !ai.active && !ai.restoring, onClick = {
                if (onFork != null) {
                    forking = true
                    forkFailed = false
                    scope.launch {
                        try {
                            if (onFork(target.conversation, target.turn)) finish { forkTarget = null; close() }
                            else { forkFailed = true; finish { forkTarget = null } }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { forkFailed = true; finish { forkTarget = null } }
                        finally { forking = false }
                    }
                }
            }) { Text(stringResource(R.string.ai_checkpoint_fork)) } },
            dismissButton = { WorkbenchDialogButton(enabled = !forking, onClick = { forkTarget = null }) { Text(stringResource(R.string.cancel)) } })
    }
    review?.let { AiCodeReview(it, workbench.editor.languages) { review = null } }
    decision?.let { request ->
        CheckpointConfirm(request, enabled = canAct && request.workspaceRevision == ai.workspaceRevision,
            dismiss = { decision = null }, approve = {
                decision = null
                val current = workbench.ai.state.value
                if (applying || current.active || current.restoring || current.workspaceRevision != request.workspaceRevision ||
                    selected?.id != request.checkpoint.id || current.projectId != ai.projectId) return@CheckpointConfirm
                applying = true
                notice = 0
                selectionError = request.selections.isNotEmpty()
                scope.launch {
                    try {
                        val key = request.checkpoint.id
                        restoreFailed = if (request.selections.isEmpty()) !workbench.ai.restoreCheckpoint(key, request.recovery)
                            else !workbench.ai.restoreSelected(key, request.selections, request.keep, request.recovery)
                        if (!restoreFailed) {
                            if (request.selections.isEmpty()) selected = null
                            else notice = if (request.keep) R.string.checkpoint_selection_kept else R.string.checkpoint_selection_undone
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { restoreFailed = true }
                    finally {
                        applying = false
                        // The controller also publishes a workspace revision on every attempted write.
                        if (workbench.ai.state.value.workspaceRevision == request.workspaceRevision) revision++
                    }
                }
            })
    }
}

@Composable
private fun CheckpointChangeRow(change: AiCheckpointChange, chosen: Set<String>?, expanded: Boolean,
    enabled: Boolean, canReview: Boolean, toggle: () -> Unit, expand: () -> Unit, review: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (change.selectable) {
            val state = when {
                chosen == null -> ToggleableState.Off
                chosen.isEmpty() -> ToggleableState.On
                else -> ToggleableState.Indeterminate
            }
            val label = stringResource(R.string.checkpoint_select_file, change.path)
            Box(Modifier.size(48.dp).semantics { contentDescription = label }
                .triStateToggleable(state, enabled = enabled, role = Role.Checkbox, onClick = rememberWorkbenchClickFeedback(toggle)),
                contentAlignment = Alignment.Center) {
                MiuixCheckbox(state = state, enabled = enabled, onClick = null)
            }
        } else Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            WorkbenchIcon(if (change.directory) Glyph.Projects else Glyph.File, tint = muted)
        }
        Column(Modifier.weight(1f).clickable(enabled = canReview, role = Role.Button,
            onClick = rememberWorkbenchClickFeedback(review)).heightIn(min = 48.dp).padding(vertical = 4.dp),
            verticalArrangement = Arrangement.Center) {
            Text(if (change.directory) stringResource(R.string.ai_checkpoint_directory_path, change.path) else change.path,
                style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val detail = when {
                change.kept -> stringResource(R.string.checkpoint_kept_file)
                change.restored -> stringResource(R.string.checkpoint_undone_file)
                chosen != null && chosen.isNotEmpty() -> stringResource(R.string.checkpoint_selected_hunks, chosen.size)
                change.directory -> null
                change.before == null -> stringResource(R.string.checkpoint_new_file)
                change.after == null -> stringResource(R.string.checkpoint_deleted_file)
                chosen != null -> stringResource(R.string.checkpoint_whole_file)
                else -> null
            }
            if (detail != null) Text(detail, style = MaterialTheme.typography.labelSmall,
                color = if (chosen != null) MaterialTheme.colorScheme.primary else muted)
        }
        if (change.selectable && change.before != null && change.after != null && change.before != change.after) {
            val angle by animateFloatAsState(if (expanded) 180f else 0f, tween(160), label = "checkpoint-hunks")
            WorkbenchIconButton(onClick = rememberWorkbenchClickFeedback(expand), enabled = canReview) {
                WorkbenchIcon(Glyph.ChevronDown, Modifier.size(16.dp).rotate(angle), description = stringResource(
                    if (expanded) R.string.checkpoint_collapse_hunks else R.string.checkpoint_expand_hunks, change.path))
            }
        }
    }
}

@Composable
private fun CheckpointHunkRow(block: AiCheckpointHunk, index: Int, checked: Boolean, enabled: Boolean,
    toggle: () -> Unit, review: () -> Unit) {
    val palette = LocalWorkbenchPalette.current
    WorkbenchCard(modifier = Modifier.fillMaxWidth(), color = if (checked) palette.surfaceAccent else palette.surfaceSunken) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val feedback = rememberWorkbenchClickFeedback(toggle)
            Row(Modifier.weight(1f).toggleable(checked, enabled = enabled, role = Role.Checkbox,
                onValueChange = { feedback() }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                WorkbenchCheckbox(checked, onCheckedChange = null, enabled = enabled)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.checkpoint_hunk_lines, block.oldStart, block.newStart),
                        style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    if (block.before.isNotEmpty()) HunkPreview(block.before, removed = true)
                    if (block.after.isNotEmpty()) HunkPreview(block.after, removed = false)
                }
            }
            WorkbenchIconButton(enabled = enabled, onClick = rememberWorkbenchClickFeedback(review)) {
                WorkbenchIcon(Glyph.OpenWindow, Modifier.size(16.dp), description = stringResource(R.string.checkpoint_hunk_detail, index + 1))
            }
        }
    }
}

@Composable
private fun HunkPreview(text: String, removed: Boolean) {
    val lines = text.take(240).trimEnd('\n', '\r').ifEmpty { stringResource(R.string.checkpoint_hunk_break) }
    val palette = LocalWorkbenchPalette.current
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        WorkbenchIcon(if (removed) Glyph.Minus else Glyph.Add, Modifier.size(16.dp),
            description = stringResource(if (removed) R.string.ai_review_before else R.string.ai_review_after),
            tint = if (removed) palette.dangerText else palette.successText)
        Text(lines + if (text.length > 240) "…" else "", style = MaterialTheme.typography.bodySmall,
            color = palette.textPrimary, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun CheckpointConfirm(request: CheckpointDecision, enabled: Boolean, dismiss: () -> Unit, approve: () -> Unit) {
    val full = request.selections.isEmpty()
    val title = stringResource(when {
        request.keep -> R.string.checkpoint_selection_keep
        !full -> R.string.checkpoint_selection_undo
        request.checkpoint.selectionApplied -> R.string.checkpoint_selection_remaining
        else -> R.string.ai_checkpoint_restore
    })
    WorkbenchAlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!full && request.recovery != null) Text(stringResource(R.string.checkpoint_selection_interrupted))
            Text(stringResource(when {
                request.keep -> R.string.checkpoint_selection_keep_detail
                !full -> R.string.checkpoint_selection_undo_detail
                request.recovery != null -> R.string.ai_checkpoint_interrupted_confirm
                request.checkpoint.selectionApplied -> R.string.checkpoint_selection_remaining_detail
                else -> R.string.ai_checkpoint_restore_detail
            }))
            if (!full) LazyColumn(Modifier.fillMaxWidth().heightIn(max = 200.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(request.selections, key = { it.change.path }) { selection ->
                    Text(selection.change.path, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    Text(if (selection.hunks.isNotEmpty()) stringResource(R.string.checkpoint_selected_hunks, selection.hunks.size)
                        else stringResource(R.string.checkpoint_whole_file), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }, confirmButton = {
        WorkbenchDialogButton(enabled = enabled, onClick = approve) {
            Text(title, color = if (enabled && !request.keep) MaterialTheme.colorScheme.error else LocalContentColor.current)
        }
    }, dismissButton = { WorkbenchDialogButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}
