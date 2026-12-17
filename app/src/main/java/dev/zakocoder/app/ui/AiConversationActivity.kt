package dev.zakocoder.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*

internal data class AiDisplayActivity(
    val entries: List<AiEntry>,
    val tools: Map<String, List<AiToolEvent>>,
    val preparation: Map<String, List<AiEntry>>,
    /** Original provider entries; grouping never rewrites retained conversation history. */
    val reasoning: Map<String, List<AiEntry>> = emptyMap(),
)

internal fun AiDisplayActivity.reasoningStreaming(state: AiState, entryId: String): Boolean =
    state.active && state.reasoningEntryId != null &&
        (state.reasoningEntryId == entryId || reasoning[entryId].orEmpty().any { it.id == state.reasoningEntryId })

internal fun AiDisplayActivity.containsEntry(rowId: String, entryId: String): Boolean =
    rowId == entryId || reasoning[rowId].orEmpty().any { it.id == entryId }

internal fun AiState.isLiveRow(entry: AiEntry) = active && entry.turn == turn && entry.id !in resumedHistory

/** A model reply followed by tools is progress, even when that reply contains body text. */
internal fun AiDisplayActivity.finalAnswers(): Map<Int, AiEntry> = entries
    .filter { it.toolId != null || tools.containsKey(it.id) || it.role == AiRole.Assistant &&
        (it.text.isNotEmpty() || it.reasoning.isNotEmpty() || it.reasoningTruncated) }
    .associateBy { it.turn }
    .filterValues { it.role == AiRole.Assistant && it.toolId == null && !tools.containsKey(it.id) }

internal fun AiDisplayActivity.answerActionIds(state: AiState): Set<String> = finalAnswers()
    .filterKeys { it != state.turn || (!state.active && state.questionContinuation == null) }
    .values.mapTo(mutableSetOf()) { it.id }

/** Resolve retained timeline identities through the groups actually displayed by the conversation. */
internal fun AiDisplayActivity.focusRow(state: AiState, entryId: String): String? {
    val tool = state.timeline.firstOrNull { it.id == entryId }?.toolId
    return tools.entries.firstOrNull { (_, events) -> events.any { it.id == tool } }?.key
        ?: entries.firstOrNull { it.id == entryId }?.id
        ?: reasoning.entries.firstOrNull { (_, parts) -> parts.any { it.id == entryId } }?.key
        ?: preparation.entries.firstOrNull { (_, notices) -> notices.any { it.id == entryId } }?.key
}

/** Fold consecutive completed tools and known preparation notices; active work and decisions stay explicit. */
internal fun aiDisplayActivity(state: AiState, preparationTexts: Set<String>): AiDisplayActivity {
    fun sameGroup(a: AiEntry, b: AiEntry) = a.turn == b.turn &&
        (a.id in state.resumedHistory) == (b.id in state.resumedHistory)
    val events = state.events.associateBy { it.id }
    // A tool-only response creates an empty assistant transport entry. It has no visible
    // content and must not split the adjacent operations into separate rows.
    val visibleTimeline = state.timeline.filterNot { it.role == AiRole.Assistant && it.toolId == null &&
        it.text.isEmpty() && it.reasoning.isEmpty() && !it.reasoningTruncated && it.images.isEmpty() }
    val reasoning = linkedMapOf<String, List<AiEntry>>()
    val timeline = mutableListOf<AiEntry>()
    var reasoningIndex = 0
    fun hasReasoning(entry: AiEntry) = entry.role == AiRole.Assistant && entry.toolId == null &&
        entry.images.isEmpty() && (entry.reasoning.isNotEmpty() || entry.reasoningTruncated)
    while (reasoningIndex < visibleTimeline.size) {
        val first = visibleTimeline[reasoningIndex]
        val parts = mutableListOf(first)
        var next = reasoningIndex + 1
        if (hasReasoning(first)) {
            // A body terminates the run. Its preceding reasoning can share the same card,
            // but reasoning after that body belongs to a new section.
            while (parts.last().text.isEmpty() && next < visibleTimeline.size) {
                val candidate = visibleTimeline[next]
                if (!sameGroup(first, candidate) || !hasReasoning(candidate)) break
                parts += candidate
                next++
            }
        }
        timeline += if (parts.size == 1) first else {
            reasoning[first.id] = parts
            first.copy(text = parts.last().text,
                reasoning = parts.map { it.reasoning }.filter { it.isNotEmpty() }.joinToString("\n\n"),
                reasoningTruncated = parts.any { it.reasoningTruncated })
        }
        reasoningIndex = next
    }
    val entries = mutableListOf<AiEntry>()
    val groups = linkedMapOf<String, List<AiToolEvent>>()
    val notices = linkedMapOf<String, List<AiEntry>>()
    var index = 0
    fun completedTool(entry: AiEntry): AiToolEvent? = events[entry.toolId]?.takeIf {
        it.turn == entry.turn && (it.status == AiToolStatus.Succeeded ||
            (state.isLiveRow(entry) && it.status in setOf(AiToolStatus.Queued, AiToolStatus.Running))) &&
            it.tool != null && it.tool != AiTool.AskUser && entry.text.isEmpty() &&
            entry.reasoning.isEmpty() && !entry.reasoningTruncated
    }
    // Traverse only the current group. Copying every remaining suffix on each streamed
    // frame made an alternating assistant/tool history quadratic in the number of rows.
    fun consecutive(start: Int, match: (AiEntry) -> Boolean): List<AiEntry> {
        var end = start
        while (end < timeline.size && sameGroup(timeline[start], timeline[end]) && match(timeline[end])) end++
        return timeline.subList(start, end)
    }
    while (index < timeline.size) {
        val first = timeline[index]
        entries += first
        if (first.role == AiRole.Notice && first.toolId == null && first.text in preparationTexts) {
            val run = consecutive(index) {
                it.turn == first.turn && it.role == AiRole.Notice && it.toolId == null && it.text in preparationTexts
            }
            notices[first.id] = run
            index += run.size
            val completed = consecutive(index) { sameGroup(first, it) && completedTool(it) != null }
            if (completed.isNotEmpty()) {
                groups[first.id] = completed.map { requireNotNull(completedTool(it)) }
                index += completed.size
            }
        } else if (completedTool(first) != null) {
            val run = consecutive(index) { it.turn == first.turn && completedTool(it) != null }
            groups[first.id] = run.map { requireNotNull(completedTool(it)) }
            index += run.size
        } else index++
    }
    // Reasoning may be inserted between preparation and its first completed tool. Preserve its place,
    // but attach the known successful notices to that tool group rather than adding another row.
    val foldedPreparation = mutableSetOf<String>()
    entries.forEachIndexed { position, preparation ->
        val details = notices[preparation.id] ?: return@forEachIndexed
        if (groups.containsKey(preparation.id)) return@forEachIndexed
        for (nextIndex in position + 1 until entries.size) {
            val next = entries[nextIndex]
            if (!sameGroup(next, preparation)) break
            if (groups.containsKey(next.id)) {
                notices[next.id] = details + notices[next.id].orEmpty()
                foldedPreparation += preparation.id
                break
            }
            val reasoningOnly = next.role == AiRole.Assistant && next.text.isEmpty() &&
                (next.reasoning.isNotEmpty() || next.reasoningTruncated)
            if (!reasoningOnly) break
        }
    }
    foldedPreparation.forEach(notices::remove)
    return AiDisplayActivity(entries.filterNot { it.id in foldedPreparation }, groups, notices, reasoning)
}

@Composable
internal fun AiPreparationActivity(entries: List<AiEntry>) {
    var expanded by remember(entries.first().id) { mutableStateOf(false) }
    Column {
        ActivityDisclosure(stringResource(R.string.ai_activity_preparation), expanded) { expanded = !expanded }
        ActivityChildren(expanded) {
            entries.forEach { Text(it.text, Modifier.padding(bottom = 4.dp), fontSize = 11.sp,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
internal fun AiReadActivity(events: List<AiToolEvent>, preparation: List<AiEntry> = emptyList(),
    revealToolId: String? = null, revealRequest: String? = null, highlightTool: Boolean = false, active: Boolean = false, entrances: Map<String, Long> = emptyMap()) {
    val matched = revealToolId?.takeIf { id -> events.any { it.id == id } }
    var chosen by remember(events.first().id) { mutableStateOf<Boolean?>(null) }
    val expanded = chosen ?: (active || matched != null)
    val appeared = remember(events.first().id) { events.map { it.id }.toMutableSet() }
    LaunchedEffect(revealRequest, matched) { if (revealRequest != null && matched != null) chosen = true }
    val parts = buildList {
        val reads = events.filter { it.tool == AiTool.ReadFile }.map { it.target }.distinct().size
        val searches = events.count { it.tool == AiTool.SearchFiles }
        val directories = events.count { it.tool == AiTool.ListFiles }
        val otherTools = events.filter { it.tool !in setOf(AiTool.ReadFile, AiTool.SearchFiles, AiTool.ListFiles) }
        val grouped = otherTools.groupBy { requireNotNull(it.tool) }
        val primary = setOf(AiTool.WriteFile, AiTool.EditFile, AiTool.MakeDirectory, AiTool.RunCommand, AiTool.SendTerminalInput)
        grouped.filterKeys { it in primary }.forEach { (tool, calls) ->
            val label = stringResource(tool.label)
            add(if (calls.size > 1) stringResource(R.string.ai_activity_tool_calls, label, calls.size) else label)
        }
        if (reads > 0) add(stringResource(R.string.ai_activity_read_files, reads))
        if (searches > 0) add(stringResource(R.string.ai_activity_searches, searches))
        if (directories > 0) add(stringResource(R.string.ai_activity_directories, directories))
        grouped.filterKeys { it !in primary }.forEach { (tool, calls) ->
            val label = stringResource(tool.label)
            add(if (calls.size > 1) stringResource(R.string.ai_activity_tool_calls, label, calls.size) else label)
        }
    }
    Column {
        ActivityDisclosure(parts.joinToString(" · "), expanded) { chosen = !expanded }
        ActivityChildren(expanded) {
            preparation.forEach { Text(it.text, fontSize = 11.sp, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
            events.forEach { event -> key(event.id) {
                val enter = remember(event.id) { active && appeared.add(event.id) }
                ProcessArrival(enter, entrances[event.id]) {
                    AiToolCard(event, revealRequest = revealRequest.takeIf { event.id == matched },
                        highlighted = highlightTool && event.id == matched)
                }
            } }
        }
    }
}

@Composable
private fun ActivityChildren(expanded: Boolean, content: @Composable ColumnScope.() -> Unit) {
    AnimatedVisibility(expanded, enter = fadeIn(tween(140)) + expandVertically(tween(180)),
        exit = fadeOut(tween(100)) + shrinkVertically(tween(160))) {
        Column(Modifier.padding(start = 20.dp), content = content)
    }
}

@Composable
private fun ActivityDisclosure(label: String, expanded: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).roundedFeedback().clickable(role = Role.Button, onClick = rememberWorkbenchClickFeedback(onClick)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        WorkbenchIcon(Glyph.History, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, fontSize = 11.sp, lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        WorkbenchIcon(if (expanded) Glyph.ChevronDown else Glyph.Next, Modifier.size(12.dp),
            description = stringResource(if (expanded) R.string.ai_tool_collapse else R.string.ai_tool_details),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
