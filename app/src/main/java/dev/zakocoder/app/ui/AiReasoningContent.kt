package dev.zakocoder.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.AiEntry
import kotlinx.coroutines.launch

/** Only publicly returned provider reasoning, never inferred or reconstructed hidden thoughts. */
@Composable
internal fun AiReasoningContent(entry: AiEntry, modifier: Modifier = Modifier, streaming: Boolean = false, displayedReasoning: String = entry.reasoning,
    onReadingInteraction: () -> Unit = {}, revealRequest: String? = null, trailingActions: (@Composable () -> Unit)? = null,
    onReadingResume: () -> Unit = {}) {
    if (entry.reasoning.isEmpty() && !entry.reasoningTruncated) return
    var expanded by remember(entry.id) { mutableStateOf(streaming || revealRequest != null) }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var follow by remember(entry.id) { mutableStateOf(true) }
    var pausedPreview by remember(entry.id) { mutableStateOf<String?>(null) }
    var resumeAtEnd by remember(entry.id) { mutableStateOf(false) }
    var resumedPreview by remember(entry.id) { mutableStateOf<String?>(null) }
    var revealingLatest by remember(entry.id) { mutableStateOf(false) }
    // Keep the live tail while the answer folds this card. On re-open, use the retained history preview.
    var liveTail by remember(entry.id) { mutableStateOf(streaming) }
    val preview = remember(displayedReasoning, liveTail) { AiReasoningPreview.of(displayedReasoning, liveTail) }
    val currentPreview by rememberUpdatedState(preview)
    val readingInteraction by rememberUpdatedState(onReadingInteraction)
    val readingResume by rememberUpdatedState(onReadingResume)
    val dragged by scroll.interactionSource.collectIsDraggedAsState()
    val awayFromEnd by remember { derivedStateOf { scroll.value < scroll.maxValue } }
    fun pauseReading() {
        if (follow || pausedPreview == null) {
            // Notify the conversation before adding the resume control changes this card's height.
            readingInteraction()
            pausedPreview = currentPreview
            follow = false
        }
    }
    LaunchedEffect(streaming) {
        expanded = streaming
        if (streaming) { liveTail = true; pausedPreview = null }
        follow = true
        resumeAtEnd = false
    }
    LaunchedEffect(revealRequest) {
        if (revealRequest != null) {
            expanded = true
            liveTail = streaming
            pausedPreview = null
            follow = false
            scroll.scrollTo(0)
        }
    }
    LaunchedEffect(dragged) { if (dragged) pauseReading() }
    val userScroll = remember(scroll, entry.id) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // Pause before the scroll mutation, not after a flow/recomposition observes it.
                // A concurrently arriving chunk must never win the race to the bottom.
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    pauseReading()
                    resumeAtEnd = available.y < 0f
                }
                return Offset.Zero
            }
        }
    }
    // Reaching the live edge during a drag is not permission to replace the text under
    // the finger. Resume only after both the gesture and its fling have settled there.
    LaunchedEffect(dragged, scroll.isScrollInProgress, resumeAtEnd) {
        if (!dragged && !scroll.isScrollInProgress && resumeAtEnd && !follow && !scroll.canScrollForward) {
            resumeAtEnd = false
            resumedPreview = currentPreview
            pausedPreview = null
            follow = true
            readingResume()
        }
    }
    LaunchedEffect(streaming, expanded, follow, displayedReasoning.length, scroll.maxValue) {
        if (streaming && expanded && follow && !dragged && !scroll.isScrollInProgress) {
            scroll.scrollTo(scroll.maxValue)
        }
    }
    val clipboard = LocalClipboardManager.current
    val angle by animateFloatAsState(if (expanded) 90f else 0f, tween(180), label = "reasoning-chevron")
    val disclosure = stringResource(if (expanded) R.string.mobile_expanded else R.string.mobile_collapsed)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.onSurface.copy(alpha = .025f), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback {
                readingInteraction()
                if (!expanded && !streaming && liveTail) {
                    liveTail = false
                    pausedPreview = null
                }
                expanded = !expanded
            }, modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { stateDescription = disclosure },
                contentPadding = PaddingValues(vertical = 4.dp)) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WorkbenchIcon(Glyph.Ai, Modifier.size(14.dp), tint = muted)
                    Text(stringResource(if (streaming) R.string.ai_reasoning_in_progress else R.string.ai_reasoning_title),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = muted)
                    if (!expanded && displayedReasoning.isNotBlank()) Text(
                        displayedReasoning.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty(),
                        modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp,
                        color = muted)
                }
                WorkbenchIcon(Glyph.Next, Modifier.size(14.dp).graphicsLayer { rotationZ = angle }, tint = muted,
                    description = stringResource(if (expanded) R.string.ai_reasoning_collapse else R.string.ai_reasoning_expand))
            }
            trailingActions?.invoke()
        }
        // Only a disclosure transition changes height over time. Incoming chunks keep their natural layout.
        AnimatedVisibility(visible = expanded,
            enter = fadeIn(tween(140)) + expandVertically(tween(180), expandFrom = Alignment.Top),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(160), shrinkTowards = Alignment.Top)) {
            Column(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.ai_reasoning_provider_hint),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Normal),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (entry.reasoning.isNotEmpty()) SelectionContainer {
                    ArrivalText(pausedPreview ?: preview, Modifier.fillMaxWidth().heightIn(max = 320.dp).nestedScroll(userScroll).verticalScroll(scroll).padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 17.sp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        // The jump to latest is navigation, not newly arriving output. Show that
                        // snapshot immediately; only subsequent chunks should reveal gradually.
                        animated = pausedPreview == null && !revealingLatest && preview != resumedPreview && LocalTextArrival.current, maxPendingLines = 2)
                }
                if (entry.reasoning.length > AiReasoningPreview.MAX_CHARS) Text(stringResource(
                    if (streaming && pausedPreview != null) R.string.ai_reading_reasoning_paused_preview
                    else if (streaming) R.string.ai_reasoning_live_preview_limited else R.string.ai_reasoning_preview_limited),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (entry.reasoningTruncated) Text(stringResource(R.string.ai_reasoning_retention_limited), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (streaming && !follow && (awayFromEnd || pausedPreview != null)) WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback {
                    readingInteraction()
                    scope.launch {
                        revealingLatest = true
                        resumedPreview = currentPreview
                        pausedPreview = null
                        try {
                            // Allow the latest bounded preview to be measured before targeting its end.
                            withFrameNanos { }
                            scroll.animateScrollTo(scroll.maxValue)
                            resumedPreview = currentPreview
                            follow = true
                            readingResume()
                        } finally { revealingLatest = false }
                    }
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.ai_reading_reasoning_latest)) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { clipboard.setText(AnnotatedString(entry.reasoning)) },
                        enabled = entry.reasoning.isNotEmpty()) {
                        Text(stringResource(R.string.ai_reasoning_copy), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
