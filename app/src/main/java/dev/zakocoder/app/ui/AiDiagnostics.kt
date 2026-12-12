package dev.zakocoder.app.ui

import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults

import androidx.core.graphics.drawable.toDrawable

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*
import kotlinx.coroutines.launch

@Suppress("DEPRECATION")
@Composable
internal fun AiRequestsPanel(state: AiState, modifier: Modifier = Modifier, usageState: AiUsageState? = null, onRefreshUsage: () -> Unit = {}) {
    var selected by remember(state.conversationId) { mutableStateOf<String?>(null) }
    var limits by remember { mutableStateOf(false) }
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
        item { AiTaskUsageContent(state) }
        item { AiSessionUsageSummary(usageState, state.projectId, state.conversationId, onRefreshUsage) }
        item { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.ai_request_retained, state.requests.size), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            WorkbenchIconButton(onClick = { limits = true }, modifier = Modifier.size(48.dp)) { WorkbenchIcon(Glyph.Info, Modifier.size(16.dp), description = stringResource(R.string.ai_data_details)) }
        } }
        if (state.taskDiagnostic.isNotBlank()) item {
            Text(state.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            DiagnosticCode(state.taskDiagnostic)
        }
        if (state.requests.isEmpty()) item { Text(stringResource(R.string.ai_requests_empty)) }
        items(state.requests.asReversed(), key = { it.id }) { request ->
            WorkbenchCard(modifier = Modifier.fillMaxWidth(), onClick = { selected = request.id }) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.ai_request_row, request.turn, request.round), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        WorkbenchIcon(Glyph.Next, Modifier.size(16.dp), description = stringResource(R.string.ai_request_details))
                    }
                    if (request.agent.isNotBlank()) Text(stringResource(R.string.ai_request_agent, request.agent), style = MaterialTheme.typography.labelSmall)
                    if (request.compaction) Text(stringResource(R.string.ai_phase_compacting), style = MaterialTheme.typography.labelSmall)
                    if (request.attempt > 1) Text(stringResource(R.string.ai_request_retry_badge, request.attempt, request.maxAttempts), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    val elapsed = requestElapsed(request)
                    val status = stringResource(request.failure?.label ?: if (request.complete) R.string.ai_phase_completed else R.string.ai_phase_receiving)
                    Text(stringResource(R.string.ai_request_state, status, request.status?.toString() ?: "—", elapsed),
                        color = if (request.failure != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth()) {
                        listOf(R.string.ai_token_input to request.inputTokens, R.string.ai_token_output to request.outputTokens, R.string.ai_token_cached to request.cachedTokens).forEach { (label, value) ->
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(value?.toString() ?: "—", style = MaterialTheme.typography.titleSmall, fontFamily = FontFamily.Monospace)
                                Text(stringResource(label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Text(stringResource(R.string.ai_request_brief, request.events, request.textChars + request.argumentChars, request.bytes), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    StreamChart(request)
                }
            }
        }
    }
    if (limits) WorkbenchAlertDialog(onDismissRequest = { limits = false }, title = { Text(stringResource(R.string.ai_data_details)) }, text = { Text(stringResource(R.string.ai_log_limits)) }, confirmButton = { WorkbenchDialogButton(onClick = { limits = false }) { Text(stringResource(R.string.close)) } })
    state.requests.find { it.id == selected }?.let { request ->
        AiFullScreen(stringResource(R.string.ai_request_details), { selected = null }) {
            val clipboard = LocalClipboardManager.current
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                SelectionContainer { Text(stringResource(R.string.ai_request_identity, request.id, request.model, request.origin,
                    java.text.DateFormat.getDateTimeInstance().format(java.util.Date(request.started)), request.finish.ifBlank { "—" }), style = MaterialTheme.typography.bodySmall) }
                Text(stringResource(R.string.ai_request_protocol, stringResource(protocolLabel(dev.zakocoder.app.ai.AiApiProtocol.entries.firstOrNull { it.name == request.apiProtocol } ?: dev.zakocoder.app.ai.AiApiProtocol.ChatCompletions))),
                    style = MaterialTheme.typography.bodySmall)
                val status = stringResource(request.failure?.label ?: if (request.complete) R.string.ai_phase_completed else R.string.ai_phase_receiving)
                Text(stringResource(R.string.ai_request_state, status, request.status?.toString() ?: "—", requestElapsed(request)), style = MaterialTheme.typography.bodySmall)
                request.failure?.let { Text(stringResource(it.label), color = MaterialTheme.colorScheme.error) }
                if (request.maxAttempts > 1) {
                    Text(stringResource(R.string.ai_request_retry_attempt, request.attempt, request.maxAttempts, request.retryDelayMs), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.ai_request_retry_group, request.retryGroup, request.retryReason.ifBlank { "—" }), style = MaterialTheme.typography.bodySmall)
                }
                if (request.diagnostic.isNotEmpty()) Text(stringResource(R.string.ai_request_diagnostic, request.diagnostic), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                if (request.estimatedContextTokens > 0) Text(stringResource(R.string.ai_context_estimated_request, tokenWindowLabel(request.estimatedContextTokens), tokenWindowLabel(request.contextWindowTokens.toLong()), tokenWindowLabel(request.contextOutputReserveTokens.toLong())), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.ai_request_metrics, request.contextChars, request.requestBytes, request.textChars, request.argumentChars, request.events, request.bytes), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.ai_request_latency, request.firstEvent?.toString() ?: "—", request.firstText?.toString() ?: "—"), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.ai_request_tokens, request.inputTokens?.toString() ?: stringResource(R.string.ai_usage_missing), request.outputTokens?.toString() ?: stringResource(R.string.ai_usage_missing), request.cachedTokens?.toString() ?: stringResource(R.string.ai_usage_missing)))
                StreamChart(request)
                Text(stringResource(R.string.ai_request_timeline), style = MaterialTheme.typography.labelLarge)
                DiagnosticCode(request.points.joinToString("\n") { "${it.ms / 1000.0} / ${it.events} / ${it.chars} / ${it.bytes}" })
                Text(stringResource(R.string.ai_request_body), style = MaterialTheme.typography.labelLarge)
                DiagnosticCode(request.request)
                Text(stringResource(R.string.ai_response_body), style = MaterialTheme.typography.labelLarge)
                DiagnosticCode(request.response)
                if (request.truncated) Text(stringResource(R.string.ai_log_truncated), color = MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.ai_log_limits), style = MaterialTheme.typography.bodySmall)
                WorkbenchSecondaryButton(onClick = { clipboard.setText(AnnotatedString(request.encode().toString(2))) }) { Text(stringResource(R.string.ai_log_copy)) }
            }
        }
    }
}

@Composable
private fun StreamChart(request: AiRequestLog) {
    val color = MaterialTheme.colorScheme.primary
    val points = request.points
    if (points.size < 2) return
    Canvas(Modifier.fillMaxWidth().height(42.dp)) {
        if (points.size < 2) return@Canvas
        val maxTime = points.last().ms.coerceAtLeast(1)
        val maxChars = points.last().chars.coerceAtLeast(1)
        val path = Path()
        points.forEachIndexed { index, point ->
            val x = point.ms.toFloat() / maxTime * size.width
            val y = size.height - point.chars.toFloat() / maxChars * (size.height - 4f) - 2f
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color, style = Stroke(width = 3f))
    }
}
@Composable
private fun DiagnosticCode(text: String) {
    SelectionContainer {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
            items(text.chunked(2048)) { chunk -> Text(chunk, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 17.sp) }
        }
    }
}
private fun skillCategoryLabel(category: AiSkillCategory): Int = when (category) {
    AiSkillCategory.Coding -> R.string.ai_skills_coding
    AiSkillCategory.Environment -> R.string.ai_skills_category_environment
    AiSkillCategory.Security -> R.string.ai_skills_category_security
    AiSkillCategory.ReverseEngineering -> R.string.ai_skills_category_reverse
    AiSkillCategory.Graphics -> R.string.ai_skills_category_graphics
    AiSkillCategory.Research -> R.string.ai_skills_category_research
    AiSkillCategory.SkillManagement -> R.string.ai_skills_category_management
    AiSkillCategory.Expression -> R.string.ai_skills_expression
    AiSkillCategory.Project -> R.string.ai_skills_global_custom
}

@Composable
internal fun AiSkillsPanel(state: AiState, controller: AiController, modifier: Modifier = Modifier) {
    var query by rememberSaveable { mutableStateOf("") }
    var viewing by remember { mutableStateOf<AiSkill?>(null) }
    var deleting by remember { mutableStateOf<AiSkill?>(null) }
    var deleteBusy by remember { mutableStateOf(false) }
    var deleteFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var confirmingReset by remember { mutableStateOf(false) }
    var skillSettings by rememberSaveable { mutableStateOf(false) }
    val canRetry = !state.active && !state.permissionsLoading && !state.skillsLoading
    val editable = canRetry && !state.historyError && !state.skillError
    val refreshLabel = stringResource(R.string.ai_skills_refresh)
    val normalizedQuery = query.trim()
    val categoryLabels = AiSkillCategory.entries.associateWith { stringResource(skillCategoryLabel(it)) }
    val filtered = remember(state.skills, normalizedQuery, categoryLabels) {
        state.skills.filter { normalizedQuery.isBlank() || it.name.contains(normalizedQuery, true) ||
            it.description.contains(normalizedQuery, true) || categoryLabels.getValue(it.category).contains(normalizedQuery, true) }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val searchLabel = stringResource(R.string.ai_skills_search)
        WorkbenchTextField(value = query, onValueChange = { query = it.take(200) }, label = searchLabel, singleLine = true,
            leadingIcon = { WorkbenchIcon(Glyph.Search, description = null) },
            trailingIcon = if (query.isNotEmpty()) ({
                WorkbenchIconButton(onClick = { query = "" }) {
                    WorkbenchIcon(Glyph.Close, description = stringResource(R.string.ai_skills_clear_search))
                }
            }) else null,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = searchLabel })
        AiCustomSkillActions(state, controller) {
            Text(stringResource(R.string.ai_skills_selected, state.enabledSkills.size, AiSkills.MAX_ENABLED),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f))
            WorkbenchTextButton(onClick = { controller.refreshGlobalSkills() }, enabled = canRetry,
                modifier = Modifier.semantics { contentDescription = refreshLabel }) {
                Text(stringResource(R.string.refresh))
            }
            WorkbenchIconButton(onClick = { skillSettings = true }) {
                WorkbenchIcon(Glyph.Settings, Modifier.size(20.dp), description = stringResource(R.string.ai_skills_settings))
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 12.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.skillsLoading) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.ai_skills_loading_local), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    if (state.skillError) {
                        Text(stringResource(R.string.ai_skills_global_error), color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                        WorkbenchTextButton(onClick = { confirmingReset = true }, enabled = canRetry) {
                            Text(stringResource(R.string.ai_skills_reset_configuration))
                        }
                    }
                    if (!state.skillsLoading && filtered.isEmpty()) Text(stringResource(R.string.ai_skills_empty))
                    state.enabledSkills.filter { path -> state.skills.none { it.path == path && it.valid } }.forEach { path ->
                        Text(stringResource(R.string.ai_skill_missing, path), color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                        WorkbenchTextButton(onClick = { controller.enableGlobalSkill(path, false) }, enabled = editable) { Text(stringResource(R.string.remove)) }
                    }
                }
            }
            AiSkillCategory.entries.forEach { category ->
                val skills = filtered.filter { it.category == category }
                if (skills.isNotEmpty()) {
                    item(key = category.name) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.ai_skills_category_count, categoryLabels.getValue(category), skills.size),
                                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            if (category == AiSkillCategory.Project) Text(stringResource(R.string.ai_skills_global_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(skills, key = { it.path }) { skill ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.Top) {
                            val maySelect = skill.path in state.enabledSkills || state.enabledSkills.size < AiSkills.MAX_ENABLED ||
                                (skill.path in AiBuiltinSkills.expressionStyles && state.enabledSkills.any { it in AiBuiltinSkills.expressionStyles })
                            val toggleLabel = stringResource(R.string.ai_skill_toggle, skill.name)
                            CheckboxPreference(title = skill.name,
                                checked = skill.path in state.enabledSkills,
                                onCheckedChange = { controller.enableGlobalSkill(skill.path, it) },
                                enabled = skill.valid && editable && maySelect,
                                summary = if (skill.valid) skill.description else stringResource(R.string.ai_skill_invalid),
                                summaryColor = BasicComponentDefaults.summaryColor(color = if (skill.valid)
                                    MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error),
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = toggleLabel },
                                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                bottomAction = {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (skill.recommended) Text(stringResource(R.string.ai_skill_recommended),
                                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                        if (!skill.builtIn) Text(skill.path, fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                })
                            WorkbenchIconButton(onClick = { viewing = skill }, enabled = skill.valid) {
                                WorkbenchIcon(Glyph.Info, Modifier.size(18.dp), description = stringResource(R.string.ai_skill_view, skill.name))
                            }
                            if (!skill.builtIn) WorkbenchIconButton(onClick = { deleting = skill; deleteFailed = false }, enabled = editable && !deleteBusy) {
                                WorkbenchIcon(Glyph.Trash, Modifier.size(18.dp), description = stringResource(R.string.ai_skill_delete_named, skill.name),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        HorizontalDivider(Modifier.padding(start = 48.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
    if (skillSettings) WorkbenchSheet(stringResource(R.string.ai_skills_settings), { skillSettings = false }) {
        Text(stringResource(R.string.ai_skills_detail), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        SwitchPreference(checked = state.skillOnDemand,
            onCheckedChange = { controller.setGlobalSkillOnDemand(it) }, enabled = editable,
            title = stringResource(R.string.ai_skill_on_demand), summary = stringResource(R.string.ai_skill_on_demand_hint),
            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp))
        val finish = LocalWorkbenchSheetAction.current
        WorkbenchSecondaryButton(onClick = { finish { controller.recommendedGlobalSkills() } }, enabled = editable,
            modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.ai_skills_recommended))
        }
    }
    if (confirmingReset) WorkbenchAlertDialog(onDismissRequest = { confirmingReset = false },
        title = { Text(stringResource(R.string.ai_skills_reset_configuration)) },
        text = { Text(stringResource(R.string.ai_skills_reset_explanation)) },
        confirmButton = { WorkbenchDialogButton(onClick = {
            confirmingReset = false
            controller.resetGlobalSkillSelection()
        }, enabled = canRetry) { Text(stringResource(R.string.ai_skills_recommended)) } },
        dismissButton = { WorkbenchDialogButton(onClick = { confirmingReset = false }) { Text(stringResource(R.string.cancel)) } })
    viewing?.let { skill ->
        var text by remember(skill.path) { mutableStateOf<String?>(null) }
        var failed by remember(skill.path) { mutableStateOf(false) }
        LaunchedEffect(skill.path) {
            // Frontmatter belongs to the Skill metadata already shown above, not Markdown.
            try { text = controller.skillText(skill.path) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
        }
        AiFullScreen(skill.name, { viewing = null }) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(if (skill.builtIn) R.string.ai_skill_builtin_source else R.string.ai_skill_global_source), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(skill.description, style = MaterialTheme.typography.bodyMedium)
                if (!skill.builtIn) WorkbenchTextButton(onClick = { deleting = skill; deleteFailed = false }, enabled = editable && !deleteBusy) {
                    Text(stringResource(R.string.ai_skill_delete), color = MaterialTheme.colorScheme.error)
                }
                if (failed) Text(stringResource(R.string.ai_skill_invalid), color = MaterialTheme.colorScheme.error)
                else if (text == null) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
                else AiMarkdown(text.orEmpty()) {}
            }
        }
    }
    deleting?.let { skill -> WorkbenchAlertDialog(onDismissRequest = { if (!deleteBusy) deleting = null }, dismissible = !deleteBusy,
        title = { Text(stringResource(R.string.ai_skill_delete)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.ai_skill_delete_confirm, skill.name))
            if (deleteFailed) Text(stringResource(R.string.ai_skill_delete_error), color = MaterialTheme.colorScheme.error)
            if (deleteBusy) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
        } },
        confirmButton = { val finish = LocalWorkbenchDialogAction.current
            WorkbenchTextButton(enabled = editable && !deleteBusy, onClick = {
            deleteBusy = true; deleteFailed = false
            scope.launch {
                try {
                    if (controller.deleteGlobalSkill(skill.path)) {
                        finish {
                            if (viewing?.path == skill.path) viewing = null
                            deleting = null
                        }
                    } else deleteFailed = true
                } finally { deleteBusy = false }
            }
        }) { Text(stringResource(R.string.ai_skill_delete_action), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { WorkbenchDialogButton(enabled = !deleteBusy, onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } }) }
}
@Composable
internal fun AiFullScreen(title: String, close: () -> Unit, animateExit: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    var requestDismiss by remember { mutableStateOf(close) }
    Dialog(onDismissRequest = { requestDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = androidx.compose.ui.platform.LocalView.current
        val dark = LocalWorkbenchDark.current
        DisposableEffect(view, dark) {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let { window ->
                // Reveal the actual retained parent page as this full-screen surface moves.
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                window.setDimAmount(0f)
                window.setBackgroundDrawable(android.graphics.Color.TRANSPARENT.toDrawable())
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            onDispose { }
        }
        val back = rememberWorkbenchBackMotion(dialogWindow = true, animateExit = animateExit, onBack = close)
        SideEffect { requestDismiss = back.close }
        Surface(Modifier.fillMaxSize().then(back.modifier), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).imePadding()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    WorkbenchIconButton(onClick = back.close) { WorkbenchIcon(Glyph.Back, description = stringResource(R.string.close)) }
                    Text(title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                content()
            }
        }
    }
}

@Composable
private fun requestElapsed(request: AiRequestLog): Long {
    val now by produceState(System.currentTimeMillis(), request.id, request.complete) {
        while (!request.complete) { value = System.currentTimeMillis(); kotlinx.coroutines.delay(500) }
    }
    return if (request.complete) request.elapsed else maxOf(request.elapsed, now - request.started)
}

@Composable
internal fun AiSectionTab(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback(onClick), modifier = modifier, colors = ButtonDefaults.textButtonColors(contentColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(IntrinsicSize.Max)) {
            Text(label, maxLines = 1, fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal, fontSize = 12.sp)
            Spacer(Modifier.height(4.dp))
            Surface(Modifier.fillMaxWidth().height(2.dp), color = if (selected) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent) { }
        }
    }
}
