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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val RECEIPT_PAGE_SIZE = 4

@Composable
internal fun AiVerificationPanel(state: AiState, turn: Int, onLogs: (String) -> Unit,
    onChanges: () -> Unit, onRestore: () -> Unit) {
    if (turn <= 0 || turn == state.turn && (state.active || state.questionContinuation != null)) return
    // A streaming reply in a later turn must not repeatedly parse older command outputs.
    val events = remember(state.events, turn) { state.events.filter { it.turn == turn } }
    val links = remember(state.timeline, turn) { state.timeline.filter { it.turn == turn && it.toolId != null } }
    val agents = remember(state.agentRecords, turn) { state.agentRecords.filter { it.turn == turn } }
    val edits = remember(state.changes, turn) { state.changes.filter { it.turn == turn } }
    if (events.isEmpty() && agents.isEmpty() && edits.isEmpty()) return
    val timing = state.turnTimings.lastOrNull { it.turn == turn }
    key(state.projectId, state.conversationId, turn) {
        val evidence by produceState<AiVerification?>(null, events, links, agents, edits, timing,
            state.commandChanges, state.historyTrimmed, state.commandReviewLimited) {
            value = withContext(Dispatchers.Default) { aiVerification(state, turn) }
        }
        val summary = evidence?.takeIf { it.hasEvidence }
        if (summary != null) {
            var expanded by rememberSaveable { mutableStateOf(false) }
            val statuses = listOf(summary.build, summary.tests, summary.device)
            val passed = statuses.count { it == AiVerificationStatus.Passed }
            val failed = AiVerificationStatus.Failed in statuses
            val qualifier = when {
                failed -> stringResource(R.string.verification_issues)
                summary.limited -> stringResource(R.string.verification_partial)
                passed > 0 -> stringResource(R.string.verification_pass_count, passed)
                else -> stringResource(R.string.verification_unverified)
            }
            val muted = MaterialTheme.colorScheme.onSurfaceVariant
            val arrow by animateFloatAsState(if (expanded) 180f else 0f, tween(160), label = "verification-arrow")
            val description = stringResource(if (expanded) R.string.mobile_expanded else R.string.mobile_collapsed)
            WorkbenchCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { stateDescription = description }
                    .clickable(role = Role.Button, onClickLabel = stringResource(if (expanded) R.string.verification_collapse else R.string.verification_expand),
                        onClick = rememberWorkbenchClickFeedback { expanded = !expanded })
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WorkbenchIcon(Glyph.History, Modifier.size(16.dp), tint = muted)
                    Text(stringResource(R.string.verification_title), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    Text(qualifier, style = MaterialTheme.typography.bodySmall, color = if (failed) MaterialTheme.colorScheme.error else muted)
                    WorkbenchIcon(Glyph.ChevronDown, Modifier.size(16.dp).rotate(arrow), tint = muted)
                }
                AnimatedVisibility(expanded, enter = fadeIn(tween(140)) + expandVertically(tween(180)),
                    exit = fadeOut(tween(100)) + shrinkVertically(tween(160))) {
                    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val details = listOfNotNull(
                            summary.durationMillis?.let { stringResource(R.string.verification_duration, turnUsageDuration(timing)) },
                            summary.changedPaths.size.takeIf { it > 0 }?.let { stringResource(R.string.verification_files, it) },
                            summary.agents.takeIf { it > 0 }?.let { stringResource(R.string.verification_agents, summary.completedAgents, it) },
                            summary.failedTools.takeIf { it > 0 }?.let { stringResource(R.string.verification_failed_tools, it) },
                        )
                        if (details.isNotEmpty()) Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = muted)
                        CheckResult(R.string.project_build, summary.build, AiVerificationKind.Build, summary)
                        CheckResult(R.string.project_test, summary.tests, AiVerificationKind.Test, summary)
                        CheckResult(R.string.verification_device, summary.device, AiVerificationKind.Device, summary)
                        Text(stringResource(if (summary.limited) R.string.verification_limited else R.string.verification_scope),
                            style = MaterialTheme.typography.bodySmall, color = muted)
                        if (summary.commands.isNotEmpty()) CommandReceipts(summary.commands, events, onLogs)
                        // These actions open the current task's review sheets, never a previous turn's snapshot.
                        if (turn == state.turn && summary.changedPaths.isNotEmpty() && state.projectId != null &&
                            !state.restoring && !state.historyError && !state.permissionsLoading) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                WorkbenchTextButton(rememberWorkbenchClickFeedback(onChanges)) { Text(stringResource(R.string.verification_changes)) }
                                if (!state.checkpointId.isNullOrBlank()) {
                                    WorkbenchTextButton(rememberWorkbenchClickFeedback(onRestore)) { Text(stringResource(R.string.verification_checkpoint)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckResult(label: Int, status: AiVerificationStatus, kind: AiVerificationKind, summary: AiVerification) {
    val text = when {
        status == AiVerificationStatus.Passed -> R.string.verification_passed
        status == AiVerificationStatus.Failed -> R.string.ai_status_failed
        summary.commands.any { it.kind == kind } -> R.string.verification_unverified
        summary.limited -> R.string.verification_unknown
        else -> R.string.verification_not_run
    }
    val color = when (status) {
        AiVerificationStatus.Passed -> MaterialTheme.colorScheme.onSurface
        AiVerificationStatus.Failed -> MaterialTheme.colorScheme.error
        AiVerificationStatus.Unverified -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        if (status == AiVerificationStatus.Passed) WorkbenchIcon(Glyph.Check, Modifier.size(16.dp), tint = color)
        Text(stringResource(text), style = MaterialTheme.typography.labelMedium, color = color)
    }
}

@Composable
private fun CommandReceipts(commands: List<AiVerificationCommand>, events: List<AiToolEvent>, onLogs: (String) -> Unit) {
    var limit by rememberSaveable { mutableIntStateOf(RECEIPT_PAGE_SIZE) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.verification_receipts), style = MaterialTheme.typography.labelLarge)
        for (receipt in commands.takeLast(limit).asReversed()) {
            val event = events.firstOrNull { it.id == receipt.eventId } ?: continue
            val exit = receipt.exitCode?.let { stringResource(R.string.verification_exit, it) }
                ?: stringResource(if (receipt.status == AiVerificationStatus.Failed) R.string.ai_status_failed else event.status.label)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.verification_logs),
                    onClick = rememberWorkbenchClickFeedback { onLogs(receipt.eventId) })
                .padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WorkbenchIcon(aiToolGlyph(event.tool), Modifier.size(16.dp), tint = muted)
                Text(receipt.command, Modifier.weight(1f), fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(exit, style = MaterialTheme.typography.labelMedium,
                    color = if (receipt.status == AiVerificationStatus.Failed) MaterialTheme.colorScheme.error else muted)
                WorkbenchIcon(Glyph.Next, Modifier.size(16.dp), tint = muted)
            }
        }
        if (commands.size > limit) WorkbenchTextButton(rememberWorkbenchClickFeedback { limit += RECEIPT_PAGE_SIZE }) {
            Text(stringResource(R.string.verification_remaining, minOf(RECEIPT_PAGE_SIZE, commands.size - limit)))
        }
    }
}

@Composable
internal fun AutoVerificationSwitch(state: AiState, controller: AiController) {
    val editable = state.projectId != null && !state.active && !state.restoring && !state.historyError &&
        !state.permissionsLoading && !state.permissionsSaving && state.questionContinuation == null
    val toggle = rememberWorkbenchClickFeedback { controller.setAutoVerify(!state.autoVerify) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(state.autoVerify, enabled = editable, role = Role.Switch, onValueChange = { toggle() }),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.verification_auto_title), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            WorkbenchSwitch(state.autoVerify, null, modifier = Modifier.clearAndSetSemantics {}, enabled = editable)
        }
        Text(stringResource(R.string.verification_auto_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.autoVerify && state.policy.permission(AiTool.RunCommand) == AiPermission.Deny) {
            Text(stringResource(R.string.verification_auto_denied), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
        }
    }
}
