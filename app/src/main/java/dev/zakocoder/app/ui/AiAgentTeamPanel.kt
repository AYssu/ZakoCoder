package dev.zakocoder.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val roleTitles = linkedMapOf(
    "scout" to R.string.ai_child_scout, "planner" to R.string.team_planner,
    "worker" to R.string.team_worker, "reviewer" to R.string.ai_child_reviewer,
    "verifier" to R.string.ai_child_verifier,
)
private const val PAGE_SIZE = 5

private fun agentStatusLabel(status: String) = when (status) {
    "running" -> R.string.team_running
    "completed" -> R.string.team_completed
    "completed_with_tool_errors" -> R.string.team_partial
    "failed" -> R.string.team_failed
    "limited" -> R.string.team_limited
    "cancelled" -> R.string.team_cancelled
    "interrupted" -> R.string.team_interrupted
    else -> R.string.team_unknown
}

@Composable
internal fun AgentTurnSummary(state: AiState, turn: Int, onOpen: () -> Unit) {
    val records = state.agentRecords.filter { it.turn == turn }
    if (records.isEmpty()) return
    val active = records.count { it.status == "running" }
    val completed = records.count { it.status == "completed" }
    val attention = records.size - active - completed
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.team_open),
            onClick = rememberWorkbenchClickFeedback(onOpen)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (active > 0) WorkbenchCircularProgressIndicator(Modifier.size(16.dp), size = 16.dp, strokeWidth = 2.dp)
        else WorkbenchIcon(Glyph.Ai, Modifier.size(16.dp), tint = muted)
        Text(stringResource(R.string.team_summary, records.size, active, completed) +
            if (attention == 0) "" else stringResource(R.string.team_attention, attention),
            Modifier.weight(1f), color = muted, style = MaterialTheme.typography.bodySmall)
        WorkbenchIcon(Glyph.Next, Modifier.size(16.dp), tint = muted)
    }
}

@Composable
internal fun AiAgentTeamPanel(state: AiState, controller: AiController) {
    key(state.projectId, state.conversationId) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val records = remember(state.agentRecords) { state.agentRecords.sortedByDescending { it.started } }
            if (records.isNotEmpty()) AgentRecords(records, state, controller)
            else if (state.automaticDelegation) Text(stringResource(R.string.team_empty),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            var routing by rememberSaveable { mutableStateOf(false) }
            WorkbenchCard(Modifier.fillMaxWidth()) {
                AgentDisclosure(Glyph.Settings, stringResource(R.string.team_routes),
                    if (state.agentRoutes.isEmpty()) stringResource(R.string.team_inherit)
                    else stringResource(R.string.team_route_count, state.agentRoutes.size),
                    routing, { routing = !routing }) {
                    AgentModelRoutes(state, controller)
                }
            }
        }
    }
}

@Composable
private fun AgentDisclosure(glyph: Glyph, title: String, subtitle: String, expanded: Boolean,
    toggle: () -> Unit, status: @Composable () -> Unit = {}, detail: @Composable () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val description = stringResource(if (expanded) R.string.mobile_expanded else R.string.mobile_collapsed)
    val angle by animateFloatAsState(if (expanded) 180f else 0f, tween(160), label = "agent-disclosure")
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { stateDescription = description }
        .clickable(role = Role.Button, onClick = rememberWorkbenchClickFeedback(toggle))
        .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WorkbenchIcon(glyph, Modifier.size(16.dp), tint = muted)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = muted,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        status()
        WorkbenchIcon(Glyph.ChevronDown, Modifier.size(16.dp).rotate(angle), tint = muted)
    }
    AnimatedVisibility(expanded, enter = fadeIn(tween(140)) + expandVertically(tween(180)),
        exit = fadeOut(tween(100)) + shrinkVertically(tween(160))) {
        Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) { detail() }
    }
}

@Composable
private fun AgentRecords(records: List<AiAgentRecord>, state: AiState, controller: AiController) {
    // The enclosing sheet already scrolls vertically. Page the history rather than nesting a second scroller.
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var requestedPage by rememberSaveable { mutableIntStateOf(0) }
    val pages = (records.size + PAGE_SIZE - 1) / PAGE_SIZE
    val selectedIndex = records.indexOfFirst { it.id == selected }
    val page = if (selectedIndex >= 0) selectedIndex / PAGE_SIZE else requestedPage.coerceIn(0, pages - 1)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.team_heading, records.size), Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleSmall)
        if (pages > 1) {
            WorkbenchIconButton(rememberWorkbenchClickFeedback { selected = null; requestedPage = page - 1 }, enabled = page > 0) {
                WorkbenchIcon(Glyph.Left, description = stringResource(R.string.ai_full_text_previous))
            }
            Text(stringResource(R.string.ai_full_text_page, page + 1, pages), style = MaterialTheme.typography.bodySmall)
            WorkbenchIconButton(rememberWorkbenchClickFeedback { selected = null; requestedPage = page + 1 }, enabled = page + 1 < pages) {
                WorkbenchIcon(Glyph.Right, description = stringResource(R.string.ai_full_text_next))
            }
        }
    }
    WorkbenchCard(Modifier.fillMaxWidth()) {
        records.drop(page * PAGE_SIZE).take(PAGE_SIZE).forEach { record -> key(record.id) {
            val expanded = selected == record.id
            val glyph = when (record.role) {
                "planner" -> Glyph.History
                "scout" -> Glyph.Search
                "verifier" -> Glyph.Check
                "worker" -> Glyph.File
                "reviewer" -> Glyph.Shield
                else -> Glyph.Ai
            }
            val title = roleTitles[record.role]?.let { stringResource(it) } ?: record.role
            AgentDisclosure(glyph, stringResource(R.string.team_turn, record.turn, title), record.task, expanded, {
                requestedPage = page
                selected = if (expanded) null else record.id
            }, status = {
                val color = when (record.status) {
                    "running" -> MaterialTheme.colorScheme.primary
                    "failed", "interrupted", "completed_with_tool_errors" -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Column(horizontalAlignment = Alignment.End, modifier = Modifier.widthIn(max = 116.dp)) {
                    Text(stringResource(agentStatusLabel(record.status)), style = MaterialTheme.typography.labelMedium, color = color)
                    if (record.role == "worker" && record.status != "running") {
                        val live = state.active && record.turn == state.turn && controller.currentAgent(record.id)
                        val badge = when {
                            record.conflicted -> R.string.agent_apply_conflict
                            record.drafts.isNotEmpty() && !live -> R.string.agent_apply_expired
                            record.drafts.isNotEmpty() -> R.string.agent_apply_pending
                            record.discarded.isNotEmpty() -> R.string.agent_apply_discarded
                            else -> null
                        }
                        if (record.applied.isNotEmpty()) Text(stringResource(R.string.agent_applied_count, record.applied.size),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (badge != null || record.applied.isEmpty()) Text(stringResource(badge ?: R.string.agent_apply_unknown),
                            style = MaterialTheme.typography.labelSmall, color = if (record.conflicted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }) {
                AgentDetails(record, state.active && state.turn == record.turn && !state.restoring && controller.currentAgent(record.id), controller)
            }
        } }
    }
}

@Composable
private fun AgentDetails(record: AiAgentRecord, canControl: Boolean, controller: AiController) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val running = record.status == "running"
    val stats = stringResource(R.string.team_stats, record.rounds, record.tools, record.errors)
    if (record.model.isNotBlank()) Text(record.model,
        color = muted, style = MaterialTheme.typography.labelMedium)
    Text(stats, color = muted, style = MaterialTheme.typography.bodySmall)
    if (record.started > 0 && record.finished >= record.started) {
        Text(stringResource(R.string.ai_tool_elapsed, record.finished - record.started),
            color = muted, style = MaterialTheme.typography.labelSmall)
    }
    if (record.previous != null) Text(stringResource(R.string.team_followup),
        style = MaterialTheme.typography.labelMedium, color = muted)
    if (record.applied.isNotEmpty()) Text(stringResource(R.string.agent_applied_files, record.applied.joinToString("、")), style = MaterialTheme.typography.bodySmall)
    if (record.discarded.isNotEmpty()) Text(stringResource(R.string.agent_discarded_files, record.discarded.joinToString("、")), style = MaterialTheme.typography.bodySmall)
    if (canControl && !running && record.drafts.isNotEmpty()) {
        Text(stringResource(R.string.team_pending_drafts), color = muted, style = MaterialTheme.typography.bodySmall)
    } else if (!canControl && record.drafts.isNotEmpty()) {
        Text(stringResource(R.string.agent_unmerged_drafts, record.drafts.size), color = muted, style = MaterialTheme.typography.bodySmall)
    } else if (canControl) {
        // Unsaved instructions belong to this disclosure only, never to saved activity state.
        var instruction by remember(record.id) { mutableStateOf("") }
        var submitted by remember(record.id, running) { mutableStateOf<Boolean?>(null) }
        val focus = LocalFocusManager.current
        val tooLong = instruction.trim().length > 4000
        WorkbenchTextField(instruction, { instruction = it; submitted = null }, Modifier.fillMaxWidth(),
            label = stringResource(R.string.team_instruction), maxLines = 4, isError = tooLong,
            supportingText = if (tooLong) { { Text(stringResource(R.string.team_too_long)) } } else null)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (running) WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { controller.cancelAgent(record.id) }) {
                Text(stringResource(R.string.team_stop), color = MaterialTheme.colorScheme.error)
            }
            val action = when {
                running -> R.string.team_follow
                instruction.isBlank() -> R.string.team_restart
                else -> R.string.team_continue
            }
            WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback {
                val accepted = controller.followAgent(record.id, instruction.trim())
                submitted = accepted
                if (accepted) {
                    instruction = ""
                    focus.clearFocus()
                }
            }, enabled = !tooLong && (if (running) instruction.isNotBlank() else submitted != true)) {
                Text(stringResource(action))
            }
        }
        submitted?.let { accepted ->
            Text(stringResource(if (accepted) R.string.team_accepted else R.string.team_declined),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall, color = if (accepted) muted else MaterialTheme.colorScheme.error)
        }
    }
    SelectionContainer {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(record.task, style = MaterialTheme.typography.bodySmall)
            if (record.actions.isNotEmpty()) {
                Text(stringResource(R.string.team_actions), style = MaterialTheme.typography.labelLarge)
                record.actions.forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = muted)
                }
            }
            if (record.drafts.isNotEmpty()) {
                Text(stringResource(R.string.team_drafts), style = MaterialTheme.typography.labelLarge)
                record.drafts.forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = muted)
                }
            }
            if (record.result.isNotBlank()) {
                Text(stringResource(R.string.team_result), style = MaterialTheme.typography.labelLarge)
                Text(record.result, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun AgentModelRoutes(state: AiState, controller: AiController) {
    val models by controller.models.state.collectAsStateWithLifecycle()
    val profiles = models.catalog.profiles
    val editable = state.projectId != null && !state.active && !state.restoring && !state.historyError &&
        !state.permissionsSaving && !state.permissionsLoading && !models.loading && !models.saving &&
        !models.probing && models.error.isEmpty()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Text(stringResource(R.string.team_route_hint), style = MaterialTheme.typography.bodySmall, color = muted)
    if (models.loading || models.saving) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
    if (models.error.isNotEmpty()) {
        Text(models.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        WorkbenchTextButton(rememberWorkbenchClickFeedback { controller.models.retry() }, enabled = !models.loading && !models.saving) {
            Text(stringResource(R.string.editor_retry))
        }
    } else if (!models.loading && profiles.isEmpty()) {
        Text(stringResource(R.string.team_no_models), style = MaterialTheme.typography.bodySmall, color = muted)
    }
    val roles = roleTitles.keys.toList()
    var role by rememberSaveable { mutableStateOf(roles.first()) }
    val saved = state.agentRoutes[role]
    val savedProfile = profiles.firstOrNull { it.id == saved?.profileId }
    val endpoint = remember(savedProfile) { savedProfile?.let(::agentRouteEndpoint) }
    val missing = saved != null && (savedProfile == null || saved.endpoint != endpoint ||
        (saved.model != savedProfile.model && saved.model !in savedProfile.modelChoices) ||
        (savedProfile.protocol == AiApiProtocol.Gemini && saved.effort == AiReasoningEffort.Max))
    RouteChoice(stringResource(R.string.team_role), roleTitles.values.map { stringResource(it) }, roles.indexOf(role), true) {
        role = roles[it]
    }
    if (missing && !models.loading && models.error.isEmpty()) {
        Text(stringResource(R.string.team_route_missing), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error)
    }
    key(role, models.catalog, saved) {
        var draft by remember { mutableStateOf(saved.takeUnless { missing }) }
        val profile = profiles.firstOrNull { it.id == draft?.profileId }
        val names = listOf(stringResource(R.string.team_inherit)) + profiles.mapIndexed { index, item ->
            stringResource(R.string.team_profile_label, index + 1, item.name)
        }
        RouteChoice(stringResource(R.string.team_profile), names, profiles.indexOfFirst { it.id == profile?.id } + 1,
            editable && profiles.isNotEmpty()) { index ->
            draft = profiles.getOrNull(index - 1)?.let {
                AiAgentRoute(it.id, it.model, endpoint = agentRouteEndpoint(it))
            }
        }
        val route = draft
        if (profile != null && route != null) {
            val choices = remember(profile) { (profile.modelChoices + profile.model).distinct() }
            AgentModelChoices(choices, route.model, editable) { draft = route.copy(model = it) }
            val efforts = listOf<AiReasoningEffort?>(null) + AiReasoningEffort.entries.filterNot {
                profile.protocol == AiApiProtocol.Gemini && it == AiReasoningEffort.Max
            }
            RouteChoice(stringResource(R.string.ai_options_effort), efforts.map {
                stringResource(it?.labelResource() ?: R.string.team_profile_effort)
            }, efforts.indexOf(route.effort), editable) { draft = route.copy(effort = efforts[it]) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (saved != null) WorkbenchTextButton(rememberWorkbenchClickFeedback { controller.setAgentRoute(role, null) },
                enabled = editable) { Text(stringResource(R.string.team_reset)) }
            WorkbenchTextButton(rememberWorkbenchClickFeedback { controller.setAgentRoute(role, draft) },
                enabled = editable && draft != saved && (!missing || draft != null)) { Text(stringResource(R.string.editor_save)) }
        }
    }
}

@Composable
private fun RouteChoice(label: String, items: List<String>, index: Int, editable: Boolean, select: (Int) -> Unit) {
    val view = LocalView.current
    MiuixTheme(colors = MiuixTheme.colorScheme.copy(onSurfaceVariantActions = MaterialTheme.colorScheme.onSurfaceVariant),
        textStyles = MiuixTheme.textStyles) {
        WindowDropdownPreference(title = label, items = items, selectedIndex = index,
            onSelectedIndexChange = { if (editable && it in items.indices && it != index) view.withWorkbenchClickFeedback { select(it) } },
            enabled = editable, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            insideMargin = PaddingValues(horizontal = 8.dp, vertical = 8.dp))
    }
}

@Composable
private fun AgentModelChoices(choices: List<String>, current: String, editable: Boolean, select: (String) -> Unit) {
    Text(stringResource(R.string.ai_models_picker), style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.semantics { heading() })
    key(choices) {
        val viewport = rememberLazyListState(initialFirstVisibleItemIndex = choices.indexOf(current).coerceAtLeast(0))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 168.dp).selectableGroup(), state = viewport) {
            items(choices, key = { it }) { name ->
                val selected = name == current
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected, enabled = editable, role = Role.RadioButton,
                        onClick = rememberWorkbenchClickFeedback { select(name) }).padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    if (selected) WorkbenchIcon(Glyph.Check, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}
