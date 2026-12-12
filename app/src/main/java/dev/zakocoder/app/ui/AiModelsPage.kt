package dev.zakocoder.app.ui

import androidx.activity.compose.BackHandler

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*
import java.net.URI

@Composable
internal fun AiModelsPage(ai: AiController, startAdding: Boolean = false, onStartAddingConsumed: () -> Unit = {},
    contentPadding: PaddingValues = PaddingValues(0.dp), close: () -> Unit) {
    val state by ai.models.state.collectAsStateWithLifecycle()
    val task by ai.state.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf(startAdding) }
    // Consume the navigation request; editor drafts intentionally remain memory-only.
    LaunchedEffect(startAdding) { if (startAdding) onStartAddingConsumed() }
    var profile by remember { mutableStateOf<AiProfile?>(null) }
    var deleting by remember { mutableStateOf<AiProfile?>(null) }
    val interactive = LocalWorkbenchPageInteractive.current
    val back = rememberWorkbenchBackMotion(enabled = interactive && !editing, onBack = close)
    Box(Modifier.fillMaxSize()) {
    WorkbenchRetainedPage(covered = editing) {
    Column(Modifier.fillMaxSize().then(back.modifier).padding(contentPadding)
        .consumeWindowInsets(contentPadding).imePadding()) {
        ModelNavigation(stringResource(R.string.ai_settings), back.close) {
            WorkbenchTextButton(onClick = { profile = null; ai.models.clearError(); editing = true }, enabled = !task.active && !state.loading && !state.saving && state.catalog.profiles.size < 32) {
                WorkbenchIcon(Glyph.Add, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text(stringResource(R.string.ai_models_add))
            }
        }
        if (state.loading || state.saving) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
        if (task.active) Text(stringResource(R.string.ai_models_task_locked), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
        if (state.error.isNotEmpty()) Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(state.error, Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            WorkbenchTextButton(onClick = ai.models::retry) { Text(stringResource(R.string.editor_retry)) }
        }
        if (!state.loading && state.error.isEmpty() && state.catalog.profiles.isEmpty()) Column(Modifier.weight(1f).fillMaxWidth().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(20.dp)) { Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) { WorkbenchIcon(Glyph.Ai, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary) } }
            Spacer(Modifier.height(24.dp))
            Text(stringResource(R.string.ai_models_empty), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.ai_models_empty_hint), Modifier.padding(top = 10.dp, bottom = 24.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            WorkbenchPrimaryButton(onClick = { profile = null; ai.models.clearError(); editing = true }, enabled = !task.active) { Text(stringResource(R.string.ai_models_add_first)) }
        } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text(stringResource(R.string.ai_models_list_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(state.catalog.profiles, key = { it.id }) { item ->
                val selected = item.id == state.catalog.activeId
                val edit = { profile = item; ai.models.clearError(); editing = true }
                WorkbenchCard(cornerRadius = 12.dp, color = MaterialTheme.colorScheme.surface, onClick = edit) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(item.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val editDescription = stringResource(R.string.ai_models_edit_named, item.name)
                            WorkbenchTextButton(onClick = edit,
                                modifier = Modifier.semantics { contentDescription = editDescription }) {
                                Text(stringResource(R.string.ai_models_edit), style = MaterialTheme.typography.bodySmall)
                            }
                            val deleteDescription = stringResource(R.string.ai_models_delete_named, item.name)
                            WorkbenchIconButton(onClick = { deleting = item }, enabled = !task.active && !state.saving) {
                                WorkbenchIcon(Glyph.Trash, Modifier.size(16.dp), description = deleteDescription)
                            }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(item.model, style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(URI(item.endpoint).host + " · " + stringResource(protocolLabel(item.protocol)),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.width(8.dp))
                            if (selected) Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                WorkbenchIcon(Glyph.Check, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                Text(stringResource(R.string.ai_models_in_use), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else WorkbenchTextButton(onClick = { ai.models.activate(item.id) },
                                enabled = !task.active && !state.saving) {
                                Text(stringResource(R.string.ai_models_use), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
    }
    if (editing) AiModelEditor(ai, profile, contentPadding = contentPadding) { editing = false }
    }
    deleting?.let { item -> WorkbenchAlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.ai_models_delete_title)) },
        text = { Text(stringResource(R.string.ai_models_delete_hint, item.name) + if (item.id == "legacy") "\n" + stringResource(R.string.ai_models_legacy_retained) else "") }, confirmButton = { WorkbenchDialogButton(onClick = { deleting = null; ai.models.delete(item.id) }) { Text(stringResource(R.string.file_delete)) } },
        dismissButton = { WorkbenchDialogButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } }) }
}

@Composable
private fun ModelNavigation(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit) {
    Surface(color = MaterialTheme.colorScheme.background) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            WorkbenchIconButton(onClick = back) { WorkbenchIcon(Glyph.Back, description = stringResource(R.string.ai_models_back)) }
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            actions()
        }
    }
}

@Composable
internal fun AiModelEditor(ai: AiController, original: AiProfile?, contentPadding: PaddingValues = PaddingValues(0.dp), close: () -> Unit) {
    val state by ai.models.state.collectAsStateWithLifecycle()
    val task by ai.state.collectAsStateWithLifecycle()
    var name by remember(original?.id) { mutableStateOf(original?.name.orEmpty()) }
    var endpoint by remember(original?.id) { mutableStateOf(original?.endpoint.orEmpty()) }
    var model by remember(original?.id) { mutableStateOf(original?.model.orEmpty()) }
    var modelChoices by remember(original?.id) { mutableStateOf(original?.modelChoices.orEmpty()) }
    var protocol by remember(original?.id) { mutableStateOf(original?.protocol ?: AiApiProtocol.ChatCompletions) }
    var key by remember { mutableStateOf("") }
    var keyOrigin by remember(original?.id) { mutableStateOf<String?>(null) }
    var originCleared by remember(original?.id) { mutableStateOf(false) }
    var clearKey by remember { mutableStateOf(false) }
    var maxEnabled by remember { mutableStateOf(original?.parameters?.maxTokens != null) }
    var maxTokens by remember { mutableStateOf(original?.parameters?.maxTokens?.toString() ?: "4096") }
    var tempEnabled by remember { mutableStateOf(original?.parameters?.temperature != null) }
    var temperature by remember { mutableStateOf(original?.parameters?.temperature?.toString() ?: "1.0") }
    var topEnabled by remember { mutableStateOf(original?.parameters?.topP != null) }
    var topP by remember { mutableStateOf(original?.parameters?.topP?.toString() ?: "1.0") }
    var picker by remember { mutableStateOf(false) }
    LaunchedEffect(state.available, picker) { if (picker && state.available.isNotEmpty()) modelChoices = state.available }
    var templates by remember { mutableStateOf(false) }
    var connectionDetails by remember(original?.id) { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var savingRevision by remember { mutableStateOf<Int?>(null) }
    val options = remember(original?.id) { ModelOptionsDraft(original) }
    val baseParameters = AiParameters(if (maxEnabled) maxTokens.toIntOrNull() else null, if (tempEnabled) temperature.toDoubleOrNull() else null, if (topEnabled) topP.toDoubleOrNull() else null)
    val parameters = runCatching { options.parameters(baseParameters) }.getOrDefault(baseParameters)
    val protocolParametersValid = protocolParametersSupported(protocol, parameters)
    val parametersValid = protocolParametersValid && options.valid() && (!maxEnabled || maxTokens.toIntOrNull() != null) && (!tempEnabled || temperature.toDoubleOrNull() != null) && (!topEnabled || topP.toDoubleOrNull() != null) && runCatching { parameters.validate() }.isSuccess
    val normalized = runCatching { AiConfigStore.endpoint(endpoint) }.getOrNull()
    val modelValid = model.isNotBlank() && model.length <= 200 &&
        (protocol != AiApiProtocol.Gemini || normalized != null && runCatching { AiProviderRouting.requestAddress(normalized, protocol, model) }.isSuccess)
    val valid = name.isNotBlank() && name.length <= 80 && normalized != null && modelValid && parametersValid
    val dirty = modelChoices != original?.modelChoices.orEmpty() || name != original?.name.orEmpty() || endpoint != original?.endpoint.orEmpty() || model != original?.model.orEmpty() || key.isNotEmpty() || clearKey || parameters != (original?.parameters ?: AiParameters(service = AiServiceOptions(usePreset = true))) || !parametersValid || options.dirty(original) || protocol != (original?.protocol ?: AiApiProtocol.ChatCompletions)
    val editable = !task.active && !state.saving
    fun changed() { ai.models.cancelProbe(); ai.models.clearError() }
    fun endpointOrigin(value: String): String? = runCatching { AiConfigStore.origin(value) }.getOrNull()
    fun updateEndpoint(value: String) {
        val nextOrigin = endpointOrigin(value)
        if (key.isNotEmpty() && nextOrigin != null && keyOrigin != nextOrigin) {
            key = ""
            keyOrigin = null
            originCleared = true
        }
        endpoint = value
        modelChoices = emptyList()
        changed()
    }
    fun updateKey(value: String) {
        key = value
        keyOrigin = value.takeIf { it.isNotEmpty() }?.let { endpointOrigin(endpoint) }
        if (value.isNotEmpty()) originCleared = false
        clearKey = false
        changed()
    }
    fun selectProtocol(value: AiApiProtocol) {
        val next = options.applyProtocol(parameters, value)
        maxEnabled = next.maxTokens != null; next.maxTokens?.let { maxTokens = it.toString() }
        tempEnabled = next.temperature != null; next.temperature?.let { temperature = it.toString() }
        topEnabled = next.topP != null; next.topP?.let { topP = it.toString() }
        protocol = value; modelChoices = emptyList(); changed()
    }
    fun selectModel(value: String) { options.modelChanged(value); model = value; changed() }
    fun draft() = AiModelDraft(original?.id, name, endpoint, model, if (clearKey) "" else key.takeIf { it.isNotEmpty() },
        parameters, options.context(), options.headers(), protocol, options.systemPrompt, modelChoices, keyOrigin)
    val clearNavigationFocus = rememberWorkbenchClearNavigationFocus()
    fun leave() { if (state.saving) return; clearNavigationFocus(); if (dirty) discard = true else close() }
    DisposableEffect(Unit) { onDispose { ai.models.cancelProbe() } }
    LaunchedEffect(state.revision) { if (savingRevision != null && state.revision > savingRevision!!) { key = ""; close() } }
    val back = rememberWorkbenchBackMotion(enabled = LocalWorkbenchPageInteractive.current && !state.saving,
        // A local function reference compares equal across captured dirty-state changes.
        // Use a lambda so the remembered callback sees the current unsaved draft.
        resetKey = discard, animateExit = !dirty && !state.saving, onBack = { leave() })
    // Saving must consume Back rather than falling through to the host Activity.
    BackHandler(enabled = LocalWorkbenchPageInteractive.current && state.saving) { }
    Column(Modifier.fillMaxSize().then(back.modifier).background(MaterialTheme.colorScheme.background)
        .padding(contentPadding).consumeWindowInsets(contentPadding).imePadding()) {
        ModelNavigation(stringResource(if (original == null) R.string.ai_models_add else R.string.ai_models_edit_title), back.close) {
            WorkbenchTextButton(onClick = { savingRevision = state.revision; ai.models.save(draft()) }, enabled = editable && !state.loading && valid) { Text(stringResource(R.string.editor_save)) }
        }
        if (state.saving) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.error.isNotEmpty()) Text(state.error, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (task.active) Text(stringResource(R.string.ai_models_task_locked), style = MaterialTheme.typography.bodySmall)
            ModelField(name, { name = it; changed() }, R.string.ai_models_name, enabled = editable)
            ModelSection(stringResource(R.string.ai_models_connection), insidePadding = 12.dp) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) { AiProtocolOptions(protocol, editable, ::selectProtocol) }
                    WorkbenchTextButton(onClick = { templates = true }, enabled = editable) {
                        Text(stringResource(R.string.ai_provider_choose), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (!protocolParametersValid) {
                    Text(stringResource(R.string.ai_protocol_parameters_invalid),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Text(stringResource(protocolParametersHint(protocol)), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                ModelField(endpoint, ::updateEndpoint, R.string.ai_endpoint, enabled = editable, error = endpoint.isNotEmpty() && normalized == null, keyboard = KeyboardType.Uri)
                if (original != null && normalized != null && runCatching { !sameModelOrigin(original.endpoint, normalized) }.getOrDefault(false) &&
                    (original.hasKey || original.headerNames.isNotEmpty())) Text(stringResource(R.string.ai_provider_origin_hint),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                WorkbenchTextField(key, ::updateKey, label = stringResource(if (original?.hasKey == true) R.string.ai_key_replace else R.string.ai_key),
                    visualTransformation = androidx.compose.ui.text.input.VisualTransformation.None, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, autoCorrectEnabled = false),
                    singleLine = true, enabled = editable, textStyle = LocalTextStyle.current.copy(fontSize = 13.sp), modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(stringResource(when {
                        originCleared -> R.string.ai_models_origin_changed
                        clearKey -> R.string.ai_models_key_cleared
                        original?.hasKey == true && key.isEmpty() -> R.string.ai_models_key_retained
                        else -> R.string.ai_models_key_private
                    }), fontSize = 11.sp) })
                if (original?.hasKey == true) Row(verticalAlignment = Alignment.CenterVertically) {
                    WorkbenchCheckbox(clearKey, { clearKey = it; key = ""; keyOrigin = null; originCleared = false; changed() }, enabled = editable)
                    Text(stringResource(R.string.ai_clear_key), fontSize = 12.sp)
                }
                val connectionDisclosure = stringResource(if (connectionDetails) R.string.copy_help_collapse else R.string.copy_help_expand)
                WorkbenchTextButton(onClick = { connectionDetails = !connectionDetails },
                    modifier = Modifier.fillMaxWidth().semantics { stateDescription = connectionDisclosure },
                    contentPadding = PaddingValues(vertical = 8.dp)) {
                    Text(stringResource(R.string.configuration_connection_details), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall)
                    WorkbenchIcon(if (connectionDetails) Glyph.ChevronDown else Glyph.Next,
                        Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (connectionDetails) {
                    AiServiceOptionsSection(protocol, options.service, editable, normalized ?: endpoint) {
                        options.service = it; changed()
                    }
                    if (normalized != null) AiProtocolRequestAddress(normalized, protocol, model,
                        AiServicePresets.resolve(options.service, normalized, protocol).streaming)
                }
            }
            ModelSection(stringResource(R.string.ai_models_model_section)) {
                ModelField(model, ::selectModel, R.string.ai_model, enabled = editable, error = model.isNotEmpty() && !modelValid)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.ai_models_manual_hint), Modifier.weight(1f), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    WorkbenchTextButton(onClick = { picker = true; ai.models.discover(draft()) }, enabled = editable && normalized != null && parametersValid) { WorkbenchIcon(Glyph.Refresh, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(5.dp)); Text(stringResource(R.string.ai_models_fetch)) }
                }
                // The value stays visible while the numeric controls remain in advanced options.
                AiModelContextSummary(model, options.windowTokens)
            }
            ModelSection(stringResource(R.string.ai_provider_prompt_title)) {
                AiProviderPromptField(options.systemPrompt, { options.systemPrompt = it; changed() }, editable)
            }
            ModelOptions(options, original, editable, protocol, generationContent = {
                ModelSection(stringResource(R.string.ai_models_parameters)) {
                    Text(stringResource(R.string.ai_models_parameters_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ParameterInput(R.string.ai_models_max_tokens, maxEnabled, { maxEnabled = it; changed() }, maxTokens, { maxTokens = it; changed() }, editable, maxTokens.toIntOrNull() in 1..32768, KeyboardType.Number)
                    ParameterInput(R.string.ai_models_temperature, tempEnabled, { tempEnabled = it; changed() }, temperature, { temperature = it; changed() }, editable, temperature.toDoubleOrNull()?.let { it.isFinite() && it in 0.0..2.0 } == true)
                    ParameterInput(R.string.ai_models_top_p, topEnabled, { topEnabled = it; changed() }, topP, { topP = it; changed() }, editable, topP.toDoubleOrNull()?.let { it.isFinite() && it > 0.0 && it <= 1.0 } == true)
                }
            }, hasError = !parametersValid, changed = ::changed)
            ModelSection(stringResource(R.string.ai_models_test_title)) {
                Text(stringResource(R.string.ai_models_test_hint), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.probeMessage.isNotEmpty() && !picker) Text(state.probeMessage, fontSize = 12.sp, color = if (state.probe == AiProbe.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                if (!picker && state.probeProgress != null) AiModelProbeProgressContent(state)
                if (state.probing) Row(verticalAlignment = Alignment.CenterVertically) { WorkbenchCircularProgressIndicator(size = 18.dp, strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text(stringResource(R.string.ai_models_testing), fontSize = 12.sp); Spacer(Modifier.weight(1f)); WorkbenchTextButton(onClick = ai.models::stopProbe) { Text(stringResource(R.string.cancel)) } }
                else WorkbenchSecondaryButton(onClick = { ai.models.test(draft()) }, enabled = editable && normalized != null && modelValid && parametersValid, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ai_models_test_button)) }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
    if (picker) {
        var query by remember { mutableStateOf("") }
        WorkbenchSheet(stringResource(R.string.ai_models_picker), { picker = false; ai.models.cancelProbe() }) {
        val dismissSheet = LocalWorkbenchSheetDismiss.current
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ModelField(query, { query = it }, R.string.ai_models_search)
            if (state.probe == AiProbe.Models) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.probeMessage.isNotEmpty()) Text(state.probeMessage, fontSize = 12.sp, color = if (state.probe == AiProbe.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            WorkbenchTextButton(onClick = { ai.models.discover(draft()) }, enabled = !state.probing) { Text(stringResource(R.string.ai_models_refresh)) }
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(state.available.filter { it.contains(query, ignoreCase = true) }, key = { it }) { id ->
                    val description = stringResource(R.string.ai_models_choose_named, id)
                    Row(Modifier.fillMaxWidth().semantics { contentDescription = description }.clickable { selectModel(id); picker = false }.heightIn(min = 48.dp).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(id, Modifier.weight(1f), fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                        if (id == model) WorkbenchIcon(Glyph.Check, tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            WorkbenchTextButton(onClick = dismissSheet) { Text(stringResource(R.string.ai_models_keep_manual)) }
        }
        }
    }
    if (templates) WorkbenchSheet(stringResource(R.string.ai_provider_choose), { templates = false }) {
        val finish = LocalWorkbenchSheetAction.current
        AiProviderPresetList(editable) { preset ->
            finish { updateEndpoint(preset.endpoint); selectProtocol(preset.protocol) }
        }
    }
    if (discard) WorkbenchAlertDialog(onDismissRequest = { discard = false }, title = { Text(stringResource(R.string.ai_models_discard_title)) }, text = { Text(stringResource(R.string.ai_models_discard_hint)) },
        confirmButton = { WorkbenchDialogButton(onClick = { key = ""; close() }) { Text(stringResource(R.string.ai_models_discard)) } }, dismissButton = { WorkbenchDialogButton(onClick = { discard = false }) { Text(stringResource(R.string.ai_models_keep_editing)) } })
}

private fun sameModelOrigin(first: String, second: String): Boolean =
    AiConfigStore.origin(first) == AiConfigStore.origin(second)

@Composable
private fun ModelSection(title: String, insidePadding: Dp = 16.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        WorkbenchCard(color = MaterialTheme.colorScheme.surface, cornerRadius = 12.dp) {
            Column(Modifier.fillMaxWidth().padding(insidePadding), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
        }
    }
}
@Composable
private fun ModelField(value: String, update: (String) -> Unit, label: Int, enabled: Boolean = true, error: Boolean = false, keyboard: KeyboardType = KeyboardType.Text) {
    val description = stringResource(label)
    WorkbenchTextField(value, update, Modifier.fillMaxWidth().semantics { contentDescription = description }, label = description, enabled = enabled, singleLine = true, isError = error,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false), textStyle = LocalTextStyle.current.copy(fontSize = 13.sp))
}
@Composable
private fun ParameterInput(label: Int, enabled: Boolean, toggle: (Boolean) -> Unit, value: String, update: (String) -> Unit, editable: Boolean, valid: Boolean, keyboard: KeyboardType = KeyboardType.Decimal) {
    val description = stringResource(R.string.ai_models_enable_parameter, stringResource(label))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), fontSize = 13.sp)
        WorkbenchSwitch(enabled, toggle, enabled = editable, modifier = Modifier.semantics { contentDescription = description })
    }
    if (enabled) WorkbenchTextField(value, update, Modifier.fillMaxWidth(),
        accessibilityLabel = stringResource(label), enabled = editable, singleLine = true, isError = !valid,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
        textStyle = MaterialTheme.typography.bodyMedium)
}
