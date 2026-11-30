package dev.zakocoder.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.ai.AiRole
import dev.zakocoder.app.floating.FloatingConversation

/** Bounded native overlay. Full history, attachments and interactive approvals open in the app. */
@Composable
internal fun FloatingConversationPanel(workbench: Workbench, floating: FloatingConversation) {
    val overlay by floating.state.collectAsStateWithLifecycle()
    val chat by workbench.ai.state.collectAsStateWithLifecycle()
    val app by workbench.state.collectAsStateWithLifecycle()
    val dark = isSystemInDarkTheme()
    WorkbenchMiuixTheme(dark) {
        val drag = Modifier.pointerInput(floating) {
            detectDragGestures(onDragStart = { floating.beginDrag() }, onDragEnd = floating::endDrag,
                onDragCancel = floating::endDrag) { change, amount -> change.consume(); floating.drag(amount.x, amount.y) }
        }
        if (!overlay.expanded) Surface(Modifier.fillMaxSize().then(drag).clickable { floating.expand(true) },
            shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.floating_short), color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        } else Surface(Modifier.fillMaxSize(), shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.fillMaxSize().imePadding().padding(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.floating_title), Modifier.weight(1f).heightIn(min = 48.dp).then(drag).padding(8.dp),
                        style = MaterialTheme.typography.titleSmall)
                    WorkbenchIconButton(onClick = { floating.expand(false) }) { WorkbenchIcon(Glyph.Down, description = stringResource(R.string.floating_collapse)) }
                    WorkbenchIconButton(onClick = { workbench.setFloatingConversation(false) }) { WorkbenchIcon(Glyph.Close, description = stringResource(R.string.floating_close)) }
                }
                Text(app.projects.singleOrNull { it.id == chat.projectId }?.name ?: stringResource(R.string.general_conversations),
                    Modifier.padding(horizontal = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                val entries = remember(chat.timeline) { chat.timeline.filter { it.role == AiRole.User || it.role == AiRole.Assistant }.takeLast(80) }
                val scroll = rememberLazyListState()
                var followTail by remember { mutableStateOf(true) }
                LaunchedEffect(scroll) {
                    snapshotFlow { scroll.isScrollInProgress to scroll.canScrollForward }.collect { (moving, more) ->
                        if (moving) followTail = !more
                    }
                }
                LaunchedEffect(entries.lastOrNull()?.id, entries.lastOrNull()?.text?.length) {
                    if (followTail && !scroll.isScrollInProgress && entries.isNotEmpty()) scroll.scrollToItem(entries.lastIndex)
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, contentPadding = PaddingValues(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(entries, key = { it.id }) { entry ->
                        Column(Modifier.fillMaxWidth().background(if (entry.role == AiRole.User) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface,
                            RoundedCornerShape(8.dp)).padding(8.dp)) {
                            Text(stringResource(if (entry.role == AiRole.User) R.string.ai_quote_user else R.string.ai_quote_assistant), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(entry.text.take(3000), maxLines = 12, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, lineHeight = 18.sp)
                        }
                    }
                }
                Text(stringResource(R.string.floating_preview_hint), Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (chat.active || chat.questionContinuation != null || chat.error.isNotBlank()) Text(
                    if (chat.error.isNotBlank()) chat.error else stringResource(chat.phase.label), Modifier.padding(8.dp), maxLines = 2,
                    style = MaterialTheme.typography.labelSmall, color = if (chat.error.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                val drafts = rememberSaveableStateHolder()
                val owners = remember { mutableListOf<String>() }
                val owner = "${chat.projectId}:${chat.conversationId}"
                LaunchedEffect(owner) {
                    owners.remove(owner); owners += owner
                    while (owners.size > 8) drafts.removeState(owners.removeAt(0))
                }
                drafts.SaveableStateProvider(owner) {
                    var input by rememberSaveable { mutableStateOf("") }
                    var failed by remember { mutableStateOf(false) }
                    val focus = LocalFocusManager.current
                    val keyboard = LocalSoftwareKeyboardController.current
                    val attachments = chat.pendingImages.isNotEmpty() || chat.references.isNotEmpty()
                    if (attachments) Text(stringResource(R.string.floating_attachment_hint), style = MaterialTheme.typography.labelSmall)
                    OutlinedTextField(input, { if (it.length <= 16000) { input = it; failed = false } else failed = true },
                        Modifier.fillMaxWidth(), maxLines = 4, label = { Text(stringResource(R.string.floating_input)) },
                        enabled = !chat.restoring && !chat.permissionsLoading && !chat.permissionsSaving)
                    if (failed) Text(stringResource(R.string.floating_send_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        WorkbenchTextButton(onClick = workbench::openFloatingConversationInApp, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.floating_open_app)) }
                        if (chat.active || chat.questionContinuation != null) WorkbenchTextButton(onClick = { workbench.stopFloatingConversation(chat.projectId, chat.conversationId) }) {
                            Text(stringResource(R.string.ai_stop))
                        } else WorkbenchTextButton(enabled = input.isNotBlank() && chat.configured && !app.busy && !attachments && !chat.imagesLoading && !chat.historyError &&
                            !chat.permissionsLoading && !chat.permissionsSaving && !chat.restoring, onClick = {
                            if (workbench.sendFloatingConversation(chat.projectId, chat.conversationId, input)) {
                                input = ""; failed = false; followTail = true
                                focus.clearFocus(); keyboard?.hide()
                            } else failed = true
                        }) { Text(stringResource(R.string.ai_send)) }
                    }
                }
            }
        }
    }
}
