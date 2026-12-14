package dev.zakocoder.app.ui

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.memory.*
import java.util.Date
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The library remains usable without a workspace; scope only controls where a memory applies. */
@Composable
internal fun AgentMemoryPage(
    controller: MemoryController,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    workspaceId: String? = null,
    workspaceName: String = "",
    onOrganize: () -> Unit = {},
    close: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val back = rememberWorkbenchBackMotion(onBack = close)
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var category by rememberSaveable { mutableIntStateOf(0) }
    var range by rememberSaveable { mutableIntStateOf(0) }
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }
    var editorId by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<AgentMemory?>(null) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var batchIds by rememberSaveable { mutableStateOf<List<String>?>(null) }
    val editable = state.loaded && !state.busy && !state.loading
    val saved = state.entries.filterNot { it.pending }
    val proposals = state.pendingVisible
    val scopeOptions = buildList {
        add(stringResource(R.string.agent_memory_scope_all))
        add(stringResource(R.string.agent_memory_scope_global))
        if (workspaceId != null) add(stringResource(R.string.agent_memory_scope_current))
        add(stringResource(R.string.agent_memory_scope_projects))
    }
    val rangeIndex = range.coerceAtMost(scopeOptions.lastIndex)
    val visible = (when (filter) {
        1 -> state.visible.filter { it.core }
        2 -> proposals
        else -> state.visible
    }).filter { entry ->
        (category == 0 || entry.category == MemoryCategory.entries[category - 1]) && when (rangeIndex) {
            0 -> true
            1 -> entry.workspaceId == null
            2 -> if (workspaceId != null) entry.workspaceId == workspaceId else entry.workspaceId != null
            else -> entry.workspaceId != null
        }
    }
    val batchCandidates = visible.filter { it.pending && !it.conflict && it.operation in setOf(MemoryOperation.Create, MemoryOperation.Update) }
        .distinctBy { if (it.operation == MemoryOperation.Update) it.targetId else it.id }.take(64)
    LaunchedEffect(controller) { controller.load() }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).then(back.modifier)
        .padding(contentPadding).consumeWindowInsets(contentPadding).imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            WorkbenchIconButton(onClick = back.close, modifier = Modifier.size(48.dp)) {
                WorkbenchIcon(Glyph.Back, description = stringResource(R.string.agent_memory_back))
            }
            Text(stringResource(R.string.agent_memory_title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            WorkbenchIconButton(onClick = rememberWorkbenchClickFeedback { settings = true }) {
                WorkbenchIcon(Glyph.Settings, description = stringResource(R.string.agent_memory_settings))
            }
            WorkbenchIconButton(onClick = rememberWorkbenchClickFeedback { adding = true; controller.clearError() }, enabled = editable) {
                WorkbenchIcon(Glyph.Add, description = stringResource(R.string.agent_memory_add))
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.agent_memory_subtitle), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            WorkbenchTextField(state.query, controller::search, Modifier.fillMaxWidth(),
                accessibilityLabel = stringResource(R.string.agent_memory_search),
                placeholder = { Text(stringResource(R.string.agent_memory_search)) },
                leadingIcon = { WorkbenchIcon(Glyph.Search, description = null) },
                trailingIcon = if (state.query.isNotEmpty()) ({
                    WorkbenchIconButton(onClick = rememberWorkbenchClickFeedback { controller.search("") }) {
                        WorkbenchIcon(Glyph.Close, description = stringResource(R.string.agent_memory_clear_search))
                    }
                }) else null, singleLine = true, enabled = state.loaded)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(R.string.agent_memory_filter_all to saved.size,
                    R.string.agent_memory_filter_core to saved.count { it.core },
                    R.string.agent_memory_filter_pending to state.proposals.size).forEachIndexed { index, (label, count) ->
                    Column(Modifier.weight(1f)) {
                        WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { filter = index },
                            modifier = Modifier.fillMaxWidth().semantics { selected = filter == index }) {
                            Text(stringResource(label, count), maxLines = 1, style = MaterialTheme.typography.labelMedium,
                                color = if (filter == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Box(Modifier.fillMaxWidth().height(2.dp).background(
                            if (filter == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MemoryChoice(stringResource(R.string.agent_memory_category), listOf(stringResource(R.string.agent_memory_category_all)) +
                    MemoryCategory.entries.map { memoryCategory(it) }, category, { category = it }, Modifier.weight(1f))
                MemoryChoice(stringResource(R.string.agent_memory_scope), scopeOptions, rangeIndex, { range = it }, Modifier.weight(1f))
            }
            if (state.activity.phase != MemoryActivityPhase.Idle) MemoryActivityLine(state.activity)
            state.error?.let { MemoryError(it) { controller.load() } }
        }
        // Keep this slot even when idle: asynchronous search does not displace the list.
        Box(Modifier.fillMaxWidth().height(2.dp)) {
            if (state.loading || state.searching || state.activity.phase == MemoryActivityPhase.Running)
                WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (filter == 2 && state.proposals.isNotEmpty()) item("pending-hint") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.agent_memory_pending_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.agent_memory_batch_hint), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        WorkbenchTextButton(enabled = editable && batchCandidates.isNotEmpty(), onClick = {
                            batchIds = batchCandidates.map { it.id }
                        }) { Text(stringResource(R.string.agent_memory_batch_review)) }
                    }
                }
            }
            if (!state.loading && !state.searching && state.loaded && visible.isEmpty()) item("empty") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    WorkbenchIcon(if (state.query.isNotBlank()) Glyph.Search else Glyph.File, description = null, modifier = Modifier.size(32.dp))
                    Text(stringResource(when {
                        state.query.isNotBlank() || category != 0 || range != 0 -> R.string.agent_memory_no_results
                        filter == 1 -> R.string.agent_memory_core_empty
                        filter == 2 -> R.string.agent_memory_pending_empty
                        else -> R.string.agent_memory_empty
                    }), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (filter == 0 && category == 0 && range == 0 && state.query.isBlank())
                        WorkbenchTextButton(enabled = editable, onClick = { adding = true }) { Text(stringResource(R.string.agent_memory_create_first)) }
                }
            }
            items(visible, key = { it.id }) { entry ->
                MemoryCard(entry, workspaceId, workspaceName, editable, open = { detailId = entry.id },
                    onEnabled = { controller.setEnabled(entry.id, it) })
            }
        }
    }
    state.entries.firstOrNull { it.id == detailId }?.let { entry ->
        MemoryDetail(entry, state.entries, state.uses, workspaceId, workspaceName, editable, state.error, controller,
            close = { detailId = null }, edit = { detailId = null; editorId = entry.id; controller.clearError() },
            remove = { deleting = entry }, accept = { scope.launch {
                controller.acceptProposal(entry.id).join()
                if (controller.state.value.error == null && controller.state.value.entries.none { it.id == entry.id && it.conflict }) detailId = null
            } })
    }
    if (adding || editorId != null) MemoryEditor(controller, state.entries.firstOrNull { it.id == editorId }, workspaceId, workspaceName) {
        adding = false; editorId = null
    }
    if (settings) MemorySettingsPage(controller, onOrganize, close = { settings = false })
    batchIds?.let { ids -> MemoryBatchReview(controller, ids, close = { batchIds = null }) }
    deleting?.let { entry ->
        WorkbenchAlertDialog(onDismissRequest = { if (!state.busy) deleting = null }, dismissible = !state.busy,
            title = { Text(stringResource(if (entry.pending) R.string.agent_memory_dismiss_title else R.string.agent_memory_delete_title)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(if (entry.pending) R.string.agent_memory_dismiss_hint else R.string.agent_memory_delete_hint, entry.title))
                state.error?.let { MemoryError(it) }
            } },
            confirmButton = { val finish = LocalWorkbenchDialogAction.current
                WorkbenchTextButton(enabled = !state.busy, onClick = { scope.launch {
                    (if (entry.pending) controller.dismissProposal(entry.id) else controller.remove(entry.id)).join()
                    if (controller.state.value.error == null) finish { deleting = null; detailId = null }
                } }) { Text(stringResource(if (entry.pending) R.string.agent_memory_confirm_dismiss else R.string.agent_memory_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { WorkbenchDialogButton(enabled = !state.busy, onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

@Composable
private fun MemoryCard(entry: AgentMemory, workspaceId: String?, workspaceName: String, editable: Boolean,
    open: () -> Unit, onEnabled: (Boolean) -> Unit) {
    WorkbenchCard(modifier = Modifier.fillMaxWidth(), onClick = open) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(entry.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(memoryCategory(entry.category), memoryScope(entry, workspaceId, workspaceName),
                        if (entry.core) stringResource(R.string.agent_memory_core_badge) else null).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (!entry.pending) {
                    val description = stringResource(R.string.agent_memory_enable_label, entry.title)
                    WorkbenchSwitch(entry.enabled, onEnabled, enabled = editable,
                        modifier = Modifier.semantics { contentDescription = description })
                } else WorkbenchIcon(Glyph.Next, description = stringResource(R.string.agent_memory_review), modifier = Modifier.size(18.dp))
            }
            if (entry.pending) Text(if (entry.conflict) stringResource(R.string.agent_memory_conflict_badge) else memoryOperation(entry.operation), style = MaterialTheme.typography.labelMedium,
                color = if (entry.conflict) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            Text(entry.content, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(memorySource(entry), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if (entry.outdated) stringResource(R.string.memory_outdated) else if (!entry.enabled && !entry.pending) stringResource(R.string.agent_memory_disabled)
                    else memoryDate(entry.updatedAt, "MM-dd"), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun MemoryDetail(entry: AgentMemory, entries: List<AgentMemory>, uses: List<MemoryUseRecord>, workspaceId: String?,
    workspaceName: String, editable: Boolean, error: MemoryFailure?, controller: MemoryController, close: () -> Unit, edit: () -> Unit,
    remove: () -> Unit, accept: () -> Unit) {
    val originals = entries.filter { !it.pending && (it.id == entry.targetId || it.id in entry.relatedIds) }
    val records = uses.filter { it.memoryId == entry.id }.sortedByDescending { it.usedAt }
    AiFullScreen(stringResource(R.string.agent_memory_details), close) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(entry.title, style = MaterialTheme.typography.titleMedium)
            Text("${memoryCategory(entry.category)} · ${memoryScope(entry, workspaceId, workspaceName)}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.agent_memory_source_updated, memorySource(entry), memoryDate(entry.updatedAt)),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (entry.source.startsWith("conversation:")) MemoryTextBlock(stringResource(R.string.agent_memory_source_conversation),
                entry.source.removePrefix("conversation:"))
            if (entry.pending) {
                Text(memoryOperation(entry.operation), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Text(stringResource(R.string.agent_memory_pending_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (entry.conflict) Text(stringResource(R.string.agent_memory_conflict), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
                val similar by produceState(emptyList<AgentMemory>(), entry.id, entries) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        MemoryChanges.reviewCandidates(entries, entry)
                    }
                }
                similar.forEach { item -> MemoryTextBlock(stringResource(R.string.recall_similar, item.title), item.content) }
                originals.forEach { original -> MemoryTextBlock(stringResource(R.string.agent_memory_before, original.title), original.content) }
                if (entry.operation != MemoryOperation.Delete) MemoryTextBlock(stringResource(R.string.agent_memory_after), entry.content)
                else Text(stringResource(R.string.agent_memory_delete_proposal_effect), style = MaterialTheme.typography.bodyMedium)
            } else {
                if (entry.core) Text(stringResource(R.string.agent_memory_core_badge), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                SelectionContainer { Text(entry.content, style = MaterialTheme.typography.bodyMedium) }
                val current by controller.state.collectAsStateWithLifecycle()
                val task = current.activeTask
                val ignored = entry.id in current.ignored
                val alternatives = remember(entry, entries) {
                    entries.filter { it.id != entry.id && !it.pending && it.enabled && it.workspaceId == entry.workspaceId &&
                        it.category == entry.category && it.title.equals(entry.title, ignoreCase = true) && it.content != entry.content }
                }
                if (alternatives.isNotEmpty()) {
                    Text(stringResource(R.string.memory_review_same_title), style = MaterialTheme.typography.labelLarge)
                    alternatives.take(3).forEach { other -> MemoryTextBlock(
                        stringResource(R.string.agent_memory_source_updated, memorySource(other), memoryDate(other.updatedAt)), other.content) }
                }
                if (entry.outdated) Text(stringResource(R.string.memory_outdated_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (task != null && entry.enabled && MemoryPolicy.isInScope(entry, current.activeWorkspace)) {
                        WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { controller.ignoreForTask(task, entry.id, !ignored) }, enabled = editable) {
                            Text(stringResource(if (ignored) R.string.memory_undo_ignore else R.string.memory_ignore_once))
                        }
                    }
                    if (entry.outdated || entry.enabled) WorkbenchTextButton(enabled = editable, onClick = rememberWorkbenchClickFeedback {
                        controller.setEnabled(entry.id, entry.outdated, outdated = !entry.outdated)
                    }) { Text(stringResource(if (entry.outdated) R.string.memory_reactivate else R.string.memory_mark_outdated)) }
                }
                if (ignored && entry.enabled) Text(stringResource(R.string.memory_ignore_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (entry.evidence.isNotBlank()) MemoryTextBlock(stringResource(R.string.agent_memory_evidence), entry.evidence)
            if (entry.rationale.isNotBlank()) MemoryTextBlock(stringResource(R.string.agent_memory_rationale), entry.rationale)
            if (entry.aliases.isNotEmpty()) MemoryTextBlock(stringResource(R.string.agent_memory_aliases), entry.aliases.joinToString(" · "))
            if (!entry.pending) {
                DetailGroup(stringResource(R.string.agent_memory_usage)) {
                    DetailRow(stringResource(R.string.agent_memory_use_count), records.size.toString())
                    GroupDivider()
                    DetailRow(stringResource(R.string.agent_memory_last_use), records.firstOrNull()?.let { memoryDate(it.usedAt) }
                        ?: stringResource(R.string.agent_memory_never_used))
                }
                if (records.isNotEmpty()) {
                    Text(stringResource(R.string.agent_memory_usage_records), style = MaterialTheme.typography.titleSmall)
                    records.take(8).forEach { record ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(memoryDate(record.usedAt), style = MaterialTheme.typography.bodySmall)
                            SelectionContainer { Text(stringResource(R.string.agent_memory_use_origin, record.conversationId, record.taskId),
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    }
                    Text(stringResource(R.string.agent_memory_usage_hint), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            error?.let { MemoryError(it) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            WorkbenchTextButton(enabled = editable, onClick = rememberWorkbenchClickFeedback(remove)) {
                Text(stringResource(if (entry.pending) R.string.agent_memory_dismiss else R.string.agent_memory_delete), color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.weight(1f))
            if (!entry.pending) WorkbenchTextButton(enabled = editable, onClick = rememberWorkbenchClickFeedback(edit)) { Text(stringResource(R.string.agent_memory_edit)) }
            if (entry.pending) WorkbenchPrimaryButton(enabled = editable && !entry.conflict, onClick = accept) {
                Text(stringResource(when (entry.operation) {
                    MemoryOperation.Delete -> R.string.agent_memory_confirm_delete
                    MemoryOperation.Merge -> R.string.agent_memory_confirm_merge
                    else -> R.string.agent_memory_confirm_save
                }))
            }
        }
    }
}

@Composable
private fun MemoryEditor(controller: MemoryController, entry: AgentMemory?, workspaceId: String?, workspaceName: String, close: () -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var title by rememberSaveable(entry?.id) { mutableStateOf(entry?.title.orEmpty()) }
    var content by rememberSaveable(entry?.id) { mutableStateOf(entry?.content.orEmpty()) }
    var core by rememberSaveable(entry?.id) { mutableStateOf(entry?.core ?: false) }
    var category by rememberSaveable(entry?.id) { mutableIntStateOf((entry?.category ?: MemoryCategory.Preference).ordinal) }
    var selectedWorkspace by rememberSaveable(entry?.id) { mutableStateOf(entry?.workspaceId) }
    var aliases by rememberSaveable(entry?.id) { mutableStateOf(entry?.aliases?.joinToString(", ").orEmpty()) }
    var discard by rememberSaveable { mutableStateOf(false) }
    val dirty = title != entry?.title.orEmpty() || content != entry?.content.orEmpty() || core != (entry?.core ?: false) ||
        category != (entry?.category ?: MemoryCategory.Preference).ordinal || selectedWorkspace != entry?.workspaceId || aliases != entry?.aliases?.joinToString(", ").orEmpty()
    val words = aliases.split(',', '，', '\n').map { it.trim() }.filter { it.isNotBlank() }.distinct()
    val aliasesValid = words.size <= MemoryPolicy.MAX_ALIASES && words.all { it.length <= 80 }
    val valid = title.isNotBlank() && content.isNotBlank() && title.length <= MemoryPolicy.MAX_TITLE && content.length <= MemoryPolicy.MAX_CONTENT && aliasesValid
    val workspaces = listOfNotNull(entry?.workspaceId, workspaceId).distinct()
    val rangeLabels = listOf(stringResource(R.string.agent_memory_scope_global)) + workspaces.map {
        if (it == workspaceId) workspaceName.ifBlank { stringResource(R.string.agent_memory_scope_current) }
        else stringResource(R.string.agent_memory_scope_saved_workspace)
    }
    AiFullScreen(stringResource(if (entry == null) R.string.agent_memory_add else R.string.agent_memory_edit), {
        if (!state.busy) { if (dirty) discard = true else close() }
    }, animateExit = !dirty && !state.busy) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            WorkbenchTextField(title, { title = it.take(MemoryPolicy.MAX_TITLE) }, Modifier.fillMaxWidth(),
                label = stringResource(R.string.agent_memory_name), singleLine = true, enabled = !state.busy)
            WorkbenchTextField(content, { content = it.take(MemoryPolicy.MAX_CONTENT) }, Modifier.fillMaxWidth(),
                label = stringResource(R.string.agent_memory_content), minLines = 5, maxLines = 12, enabled = !state.busy,
                supportingText = { Text(stringResource(R.string.agent_memory_content_count, content.length, MemoryPolicy.MAX_CONTENT)) })
            WorkbenchCard(Modifier.fillMaxWidth()) {
                MemoryChoice(stringResource(R.string.agent_memory_category), MemoryCategory.entries.map { memoryCategory(it) }, category,
                    { category = it }, enabled = !state.busy)
                GroupDivider()
                MemoryChoice(stringResource(R.string.agent_memory_scope), rangeLabels, workspaces.indexOf(selectedWorkspace) + 1,
                    { selectedWorkspace = if (it == 0) null else workspaces[it - 1] }, enabled = !state.busy)
            }
            if (workspaceId == null && entry?.workspaceId == null) Text(stringResource(R.string.agent_memory_scope_no_workspace),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            WorkbenchTextField(aliases, { aliases = it.take(1200) }, Modifier.fillMaxWidth(),
                label = stringResource(R.string.agent_memory_aliases), singleLine = true, enabled = !state.busy,
                supportingText = { Text(stringResource(if (aliasesValid) R.string.agent_memory_aliases_hint else R.string.agent_memory_aliases_invalid)) },
                isError = !aliasesValid)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.agent_memory_core), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.agent_memory_core_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                WorkbenchSwitch(core, { core = it }, enabled = !state.busy)
            }
            Text(stringResource(R.string.agent_memory_privacy), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            state.error?.let { MemoryError(it) }
        }
        Box(Modifier.fillMaxWidth().padding(16.dp)) {
            WorkbenchPrimaryButton(enabled = valid && !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { scope.launch {
                (if (entry == null) controller.add(title, content, core, category = MemoryCategory.entries[category], workspaceId = selectedWorkspace, aliases = words)
                else controller.update(entry.id, title, content, core, category = MemoryCategory.entries[category], workspaceId = selectedWorkspace, aliases = words)).join()
                if (controller.state.value.error == null) close()
            } }) { Text(stringResource(R.string.agent_memory_save)) }
        }
    }
    if (discard) WorkbenchAlertDialog(onDismissRequest = { discard = false },
        title = { Text(stringResource(R.string.agent_memory_discard_title)) }, text = { Text(stringResource(R.string.agent_memory_discard_hint)) },
        confirmButton = { WorkbenchDialogButton(onClick = { discard = false; close() }) { Text(stringResource(R.string.agent_memory_discard)) } },
        dismissButton = { WorkbenchDialogButton(onClick = { discard = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun MemoryChoice(title: String, labels: List<String>, selected: Int, onSelected: (Int) -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true) {
    // The preference reads its current value and chevron from the action color,
    // whose library default is too dim against this page's night background.
    MiuixTheme(colors = MiuixTheme.colorScheme.copy(onSurfaceVariantActions = MaterialTheme.colorScheme.onSurfaceVariant),
        textStyles = MiuixTheme.textStyles) {
        WindowDropdownPreference(title = title, items = labels, selectedIndex = selected,
            onSelectedIndexChange = onSelected, enabled = enabled, modifier = modifier.fillMaxWidth().heightIn(min = 48.dp),
            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp))
    }
}

@Composable
private fun MemoryTextBlock(title: String, content: String) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { heading() })
        WorkbenchCard(Modifier.fillMaxWidth()) {
            SelectionContainer { Text(content, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
internal fun MemoryError(error: MemoryFailure, retry: (() -> Unit)? = null) {
    WorkbenchCard(color = MaterialTheme.colorScheme.errorContainer) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(when (error) {
                MemoryFailure.Corrupt -> R.string.agent_memory_error_corrupt
                MemoryFailure.UnsupportedVersion -> R.string.agent_memory_error_version
                MemoryFailure.InvalidEntry -> R.string.agent_memory_error_invalid
                MemoryFailure.Capacity -> R.string.agent_memory_error_capacity
                MemoryFailure.ReadWrite -> R.string.agent_memory_error_io
                else -> R.string.agent_memory_error_conflict
            }), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
            if (retry != null) WorkbenchTextButton(onClick = retry) { Text(stringResource(R.string.agent_memory_reload)) }
        }
    }
}

@Composable
private fun memoryCategory(category: MemoryCategory): String = stringResource(when (category) {
    MemoryCategory.Preference -> R.string.agent_memory_category_preference
    MemoryCategory.Project -> R.string.agent_memory_category_project
    MemoryCategory.Experience -> R.string.agent_memory_category_experience
})

@Composable
private fun memoryScope(entry: AgentMemory, workspaceId: String?, workspaceName: String): String = when {
    entry.workspaceId == null -> stringResource(R.string.agent_memory_scope_global)
    entry.workspaceId == workspaceId -> workspaceName.ifBlank { stringResource(R.string.agent_memory_scope_current) }
    else -> stringResource(R.string.agent_memory_scope_saved_workspace)
}

@Composable
private fun memorySource(entry: AgentMemory): String = when {
    entry.source == "user" -> stringResource(R.string.agent_memory_user_source)
    entry.source.startsWith("conversation:") -> stringResource(R.string.agent_memory_assistant_source)
    else -> entry.source
}

@Composable
private fun memoryOperation(operation: MemoryOperation): String = stringResource(when (operation) {
    MemoryOperation.Create -> R.string.agent_memory_operation_create
    MemoryOperation.Update -> R.string.agent_memory_operation_update
    MemoryOperation.Delete -> R.string.agent_memory_operation_delete
    MemoryOperation.Merge -> R.string.agent_memory_operation_merge
})

internal fun memoryDate(time: Long, pattern: String = "yyyy-MM-dd HH:mm"): String = DateFormat.format(pattern, Date(time)).toString()


/** Only non-destructive suggestions can enter this view; every accepted member is preflighted atomically. */
@Composable
private fun MemoryBatchReview(controller: MemoryController, ids: List<String>, close: () -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var selectedIds by rememberSaveable(ids) { mutableStateOf(ids) }
    val suggestions = state.proposals.filter { it.id in ids }
    val selected = suggestions.filter { it.id in selectedIds }
    val valid = selected.isNotEmpty() && selected.size == selectedIds.size && selected.none { it.conflict || it.operation !in setOf(MemoryOperation.Create, MemoryOperation.Update) }
    AiFullScreen(stringResource(R.string.agent_memory_batch_review), { if (!state.busy) close() }) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.agent_memory_batch_description), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (selected.size != selectedIds.size) Text(stringResource(R.string.agent_memory_batch_changed),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            suggestions.forEach { proposal ->
                WorkbenchCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(proposal.title, style = MaterialTheme.typography.titleSmall)
                                Text(memoryOperation(proposal.operation), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            val selectLabel = stringResource(R.string.agent_memory_batch_select, proposal.title)
                            WorkbenchCheckbox(proposal.id in selectedIds, { checked ->
                                selectedIds = if (checked) (selectedIds + proposal.id).distinct() else selectedIds - proposal.id
                            }, enabled = !state.busy && !proposal.conflict, modifier = Modifier.semantics { contentDescription = selectLabel })
                        }
                        state.entries.firstOrNull { it.id == proposal.targetId && !it.pending }?.let { original ->
                            MemoryTextBlock(stringResource(R.string.agent_memory_before, original.title), original.content)
                        }
                        MemoryTextBlock(stringResource(R.string.agent_memory_after), proposal.content)
                        if (proposal.evidence.isNotBlank()) MemoryTextBlock(stringResource(R.string.agent_memory_evidence), proposal.evidence)
                        if (proposal.rationale.isNotBlank()) MemoryTextBlock(stringResource(R.string.agent_memory_rationale), proposal.rationale)
                        if (proposal.conflict) Text(stringResource(R.string.agent_memory_conflict), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            state.error?.let { MemoryError(it) }
        }
        Box(Modifier.fillMaxWidth().padding(16.dp)) {
            WorkbenchPrimaryButton(enabled = valid && !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                onClick = { scope.launch {
                    controller.acceptProposals(selectedIds).join()
                    if (controller.state.value.error == null && controller.state.value.proposals.none { it.id in selectedIds }) close()
                } }) { Text(stringResource(R.string.agent_memory_batch_confirm, selected.size)) }
        }
    }
}
