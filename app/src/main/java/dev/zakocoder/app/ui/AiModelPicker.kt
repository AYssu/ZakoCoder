package dev.zakocoder.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*

/** Anchored to the composer. Opening only reads nonsecret, locally saved profile summaries. */
@Composable
internal fun AiModelPicker(ai: AiController, close: () -> Unit, onManage: () -> Unit) {
    val state by ai.models.state.collectAsStateWithLifecycle()
    val task by ai.state.collectAsStateWithLifecycle()
    if (!LocalWorkbenchPageInteractive.current) return
    var closing by remember { mutableStateOf(false) }
    var navigate by remember { mutableStateOf<(() -> Unit)?>(null) }
    ComposerPopover(closing, alignRight = true, maxWidth = 240.dp, heightFraction = .4f, tag = "ai-model-popover",
        onDismiss = { closing = true }, onClosed = { close(); navigate?.invoke() }) {
        AiModelPickerContent(state, task.active || task.restoring, dismissing = closing,
            onSelect = ai.models::selectModel, onReasoning = ai.models::setReasoning,
            onRetry = ai.models::retry, onManage = { navigate = onManage; closing = true })
    }
}

@Composable
internal fun AiModelPickerContent(state: AiModelsState, locked: Boolean,
    onSelect: (String, String) -> Unit, onReasoning: (String, AiThinking, AiReasoningEffort?) -> Unit,
    onRetry: () -> Unit, onManage: () -> Unit, dismissing: Boolean = false) {
    // Exit keeps the current layout and colors; only interaction stops, without a lock notice or disabled-color flash.
    val editable = !locked && !state.loading && !state.saving && !state.probing && state.error.isEmpty()
    val active = state.catalog.active
    val choices = active?.let { (it.modelChoices + it.model).distinct() }.orEmpty()
    Column(Modifier.padding(vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.ai_choose_model),
                fontSize = 12.sp, modifier = Modifier.weight(1f).padding(vertical = 4.dp))
        }
        composerModelSummary(active)?.let { summary ->
            Text(summary, Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.fillMaxWidth().height(2.dp)) {
            if (state.loading || state.saving || state.probing) WorkbenchLinearProgressIndicator(Modifier.fillMaxSize())
        }
        if (locked) Text(stringResource(R.string.ai_models_task_locked), Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.error.isNotEmpty()) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(state.error, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { if (!dismissing) onRetry() }, enabled = !state.loading && !state.saving) { Text(stringResource(R.string.editor_retry)) }
        }
        key(active?.id) {
            // Initialize once per opening/profile. Selecting or saving must not reset a user's scroll.
            val viewport = rememberLazyListState(initialFirstVisibleItemIndex = choices.indexOf(active?.model).coerceAtLeast(0))
            LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 132.dp).testTag("ai-model-saved-list"), state = viewport) {
                if (active != null) {
                    items(choices, key = { "model:${active.id}:$it" }) { model ->
                        PickerRow(model, active.model == model, editable) { if (!dismissing) onSelect(active.id, model) }
                    }
                }
                if (choices.isEmpty()) item { Text(stringResource(R.string.ai_models_empty_hint), Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
        if (active != null) ReasoningStrengthSlider(active, editable) { thinking, effort ->
            if (!dismissing) onReasoning(active.id, thinking, effort)
        }
        WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { if (!dismissing) onManage() }, enabled = !locked, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.ai_manage_models), fontSize = 12.sp)
        }
    }
}

@Composable
private fun PickerRow(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
        .semantics { this.selected = selected }
        .roundedFeedback().clickable(enabled = enabled, role = Role.RadioButton, onClick = rememberWorkbenchClickFeedback(onClick)).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selected) WorkbenchIcon(Glyph.Check, size = 16.dp, tint = MaterialTheme.colorScheme.primary)
    }
}
