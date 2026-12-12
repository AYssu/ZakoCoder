package dev.zakocoder.app.ui

import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*

/** Memory-only drafts. In particular replacement headers must never use rememberSaveable. */
internal class ModelOptionsDraft(profile: AiProfile?) {
    var systemPrompt by mutableStateOf(profile?.systemPrompt.orEmpty())
    private var selectedModel = profile?.model.orEmpty().trim().lowercase(java.util.Locale.ROOT)
    var service by mutableStateOf(profile?.parameters?.service ?: AiServiceOptions(usePreset = true))
    var thinking by mutableStateOf(profile?.parameters?.thinking ?: AiThinking.Default)
    var effort by mutableStateOf(profile?.parameters?.reasoningEffort)
    var frequency by mutableStateOf(profile?.parameters?.frequencyPenalty?.toString().orEmpty())
    var presence by mutableStateOf(profile?.parameters?.presencePenalty?.toString().orEmpty())
    var seed by mutableStateOf(profile?.parameters?.seed?.toString().orEmpty())
    private val legacyContextChars = profile?.context?.maxContextChars ?: 96000
    var windowTokens by mutableStateOf((profile?.context?.contextWindowTokens ?: AiModelContextWindows.DEFAULT_TOKENS).toString())
    var automatic by mutableStateOf(profile?.context?.autoCompress ?: true)
    var threshold by mutableStateOf((profile?.context?.compressionThresholdPercent ?: 90).toString())
    var summaryChars by mutableStateOf((profile?.context?.summaryMaxChars ?: 6000).toString())
    var replaceHeaders by mutableStateOf(false)
    var headersText by mutableStateOf("")
    /** Editing/choosing another model resets only its window; reopening the same model preserves overrides. */
    fun modelChanged(model: String) {
        val normalized = model.trim().lowercase(java.util.Locale.ROOT)
        if (normalized == selectedModel) return
        selectedModel = normalized
        windowTokens = AiModelContextWindows.defaultTokens(model).toString()
    }
    fun applyProtocol(value: AiParameters, protocol: AiApiProtocol): AiParameters {
        val next = AiProtocolDefaults.parameters(value, protocol)
        service = next.service; thinking = next.thinking; effort = next.reasoningEffort
        frequency = next.frequencyPenalty?.toString().orEmpty(); presence = next.presencePenalty?.toString().orEmpty()
        seed = next.seed?.toString().orEmpty()
        return next
    }
    fun parameters(base: AiParameters) = base.copy(thinking = thinking, reasoningEffort = effort,
        frequencyPenalty = frequency.takeIf(String::isNotBlank)?.toDouble(), presencePenalty = presence.takeIf(String::isNotBlank)?.toDouble(), seed = seed.takeIf(String::isNotBlank)?.toInt(), service = service)
    fun context() = AiContextOptions(legacyContextChars, automatic, threshold.toInt(), summaryChars.toInt(), windowTokens.toInt()).also { it.validate() }
    fun headers(): Map<String, String>? = if (!replaceHeaders) null else {
        val pairs = headersText.lineSequence().filter(String::isNotBlank).map { line ->
            val colon = line.indexOf(':'); require(colon > 0)
            line.substring(0, colon).trim() to line.substring(colon + 1).trim()
        }.toList()
        require(pairs.map { it.first.lowercase(java.util.Locale.ROOT) }.distinct().size == pairs.size)
        pairs.toMap().also(AiRequestHeaders::validate)
    }
    fun valid() = runCatching { parameters(AiParameters()).validate(); context(); headers(); AiSystemPrompt.normalize(systemPrompt) }.isSuccess
    fun dirty(profile: AiProfile?) = runCatching {
        parameters(AiParameters()) != (profile?.parameters ?: AiParameters(service = AiServiceOptions(usePreset = true))).copy(maxTokens = null, temperature = null, topP = null) ||
            context() != (profile?.context ?: AiContextOptions()) || replaceHeaders ||
            AiSystemPrompt.normalize(systemPrompt) != AiSystemPrompt.normalize(profile?.systemPrompt.orEmpty())
    }.getOrDefault(true)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelOptions(draft: ModelOptionsDraft, profile: AiProfile?, editable: Boolean, protocol: AiApiProtocol = profile?.protocol ?: AiApiProtocol.ChatCompletions,
    generationContent: (@Composable ColumnScope.() -> Unit)? = null, hasError: Boolean = false, changed: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val disclosure = stringResource(if (open) R.string.copy_help_collapse else R.string.copy_help_expand)
    WorkbenchCard(onClick = { open = !open }, modifier = Modifier.semantics { stateDescription = disclosure }) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(stringResource(R.string.ai_options_title), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            WorkbenchIcon(if (open) Glyph.ChevronDown else Glyph.Next, Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (!open) {
        if (hasError || !draft.valid()) Text(stringResource(R.string.ai_options_invalid),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        generationContent?.invoke(this)
        WindowDropdownPreference(
            title = stringResource(R.string.ai_options_thinking),
            summary = stringResource(R.string.ai_options_thinking_hint),
            items = AiThinking.entries.map { mode -> stringResource(when (mode) {
                AiThinking.Default -> R.string.ai_options_provider_default
                AiThinking.Enabled -> R.string.ai_options_enabled
                AiThinking.Disabled -> R.string.ai_options_disabled
            }) },
            selectedIndex = AiThinking.entries.indexOf(draft.thinking),
            onSelectedIndexChange = { draft.thinking = AiThinking.entries[it]; changed() },
            enabled = editable, insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        )
        CopyHelp(stringResource(R.string.copy_ai_thinking_help_title), stringResource(R.string.copy_ai_thinking_help))
        val efforts = listOf<AiReasoningEffort?>(null) + AiReasoningEffort.entries
        WindowDropdownPreference(
            title = stringResource(R.string.ai_options_effort),
            items = efforts.map { if (it == null) stringResource(R.string.ai_options_provider_default) else stringResource(it.labelResource()) },
            selectedIndex = efforts.indexOf(draft.effort),
            onSelectedIndexChange = { draft.effort = efforts[it]; changed() },
            enabled = editable, insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        )
        OptionField(draft.frequency, { draft.frequency = it; changed() }, R.string.ai_options_frequency, editable,
            !ModelInputValidation.penalty(draft.frequency), R.string.ai_reading_number_penalty)
        OptionField(draft.presence, { draft.presence = it; changed() }, R.string.ai_options_presence, editable,
            !ModelInputValidation.penalty(draft.presence), R.string.ai_reading_number_penalty)
        OptionField(draft.seed, { draft.seed = it; changed() }, R.string.ai_options_seed, editable,
            !ModelInputValidation.seed(draft.seed), R.string.ai_reading_number_seed, KeyboardType.Number)
        HorizontalDivider()
        ContextBudgetOptions(draft, editable, changed)
        HorizontalDivider()
        Text(stringResource(R.string.ai_options_headers), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.ai_options_headers_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        CopyHelp(stringResource(R.string.copy_ai_headers_help_title), stringResource(R.string.copy_ai_headers_help))
        if (profile?.headerNames?.isNotEmpty() == true) Text(stringResource(R.string.ai_options_headers_saved, profile.headerNames.joinToString(", ")), style = MaterialTheme.typography.bodySmall)
        SwitchPreference(checked = draft.replaceHeaders,
            onCheckedChange = { draft.replaceHeaders = it; changed() },
            title = stringResource(R.string.ai_options_headers_replace), enabled = editable,
            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp))
        val headersInvalid = draft.replaceHeaders && runCatching { draft.headers() }.isFailure
        if (draft.replaceHeaders) WorkbenchTextField(draft.headersText, { draft.headersText = it.take(26000); changed() }, Modifier.fillMaxWidth(),
            label = stringResource(R.string.ai_options_headers_lines), minLines = 3, maxLines = 7, enabled = editable,
            isError = headersInvalid,
            visualTransformation = androidx.compose.ui.text.input.VisualTransformation.None, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            supportingText = { Text(stringResource(if (headersInvalid) R.string.ai_reading_headers_invalid else R.string.ai_options_headers_empty)) })
        if (!draft.valid()) Text(stringResource(R.string.ai_options_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun OptionField(value: String, update: (String) -> Unit, label: Int, editable: Boolean,
    invalid: Boolean, hint: Int, keyboard: KeyboardType = KeyboardType.Decimal) {
    WorkbenchTextField(value, update, Modifier.fillMaxWidth(), enabled = editable, singleLine = true,
        label = stringResource(label), isError = invalid,
        supportingText = if (invalid) { { Text(stringResource(hint)) } } else null,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false))
}

internal fun AiReasoningEffort.labelResource(): Int = when (this) {
    AiReasoningEffort.Low -> R.string.ai_effort_low
    AiReasoningEffort.Medium -> R.string.ai_effort_medium
    AiReasoningEffort.High -> R.string.ai_effort_high
    AiReasoningEffort.Max -> R.string.ai_effort_max
}
