package dev.zakocoder.app.ui

import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.Color
import dev.zakocoder.app.ui.theme.LocalWorkbenchPalette
import kotlinx.coroutines.launch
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
            val palette = LocalWorkbenchPalette.current
            if (!overlay.expanded) Surface(
                Modifier.fillMaxSize().padding(4.dp).then(drag).clickable { floating.expand(true) },
                shape = RoundedCornerShape(16.dp), color = palette.surfaceRaised,
                contentColor = palette.onPrimary, shadowElevation = 2.dp,
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Image(painterResource(R.drawable.floating_brand),
                        contentDescription = stringResource(R.string.floating_title), modifier = Modifier.size(44.dp))
                    if (chat.active) Box(Modifier.align(Alignment.TopEnd).padding(6.dp)
                        .size(6.dp).background(palette.primary, CircleShape))
                }
            } else Surface(
                Modifier.fillMaxSize().padding(4.dp), shape = RoundedCornerShape(16.dp),
                color = palette.surfaceRaised, contentColor = palette.textPrimary,
                border = BorderStroke(1.dp, palette.borderHairline), shadowElevation = 2.dp,
            ) {
                Column(Modifier.fillMaxSize().imePadding()) {
                    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).heightIn(min = 56.dp).then(drag), verticalArrangement = Arrangement.Center) {
                            Text(stringResource(R.string.floating_title), style = MaterialTheme.typography.titleSmall)
                            Text(app.projects.singleOrNull { it.id == chat.projectId }?.name ?: stringResource(R.string.general_conversations),
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                        }
                        WorkbenchIconButton(onClick = workbench::openFloatingConversationInApp) {
                            WorkbenchIcon(Glyph.OpenWindow, description = stringResource(R.string.floating_open_app))
                        }
                        WorkbenchIconButton(onClick = { floating.expand(false) }) {
                            WorkbenchIcon(Glyph.Minus, description = stringResource(R.string.floating_collapse))
                        }
                        WorkbenchIconButton(onClick = { workbench.setFloatingConversation(false) }) {
                            WorkbenchIcon(Glyph.Close, description = stringResource(R.string.floating_close))
                        }
                    }
                    HorizontalDivider(color = palette.divider)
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
                    val scope = rememberCoroutineScope()
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        if (entries.isEmpty() && maxHeight >= 160.dp) Column(
                            Modifier.align(Alignment.Center).padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            WorkbenchIcon(Glyph.Ai, Modifier.size(32.dp), tint = palette.primary)
                            Text(stringResource(R.string.floating_empty_title), style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(R.string.floating_empty_hint), style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary)
                        }
                        LazyColumn(Modifier.fillMaxSize(), state = scroll,
                            contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            items(entries, key = { it.id }) { entry ->
                                val user = entry.role == AiRole.User
                                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (user) Alignment.End else Alignment.Start) {
                                    if (!user) Text(stringResource(R.string.ai_quote_assistant),
                                        Modifier.padding(bottom = 4.dp), style = MaterialTheme.typography.labelSmall,
                                        color = palette.textSecondary)
                                    SelectionContainer {
                                        Text(entry.text.take(3000),
                                            Modifier.widthIn(max = 280.dp)
                                                .background(if (user) palette.surfaceAccent else Color.Transparent, RoundedCornerShape(12.dp))
                                                .padding(horizontal = if (user) 12.dp else 0.dp, vertical = if (user) 8.dp else 0.dp),
                                            maxLines = 12, overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (user) palette.onPrimaryContainer else palette.textPrimary)
                                    }
                                }
                            }
                        }
                        if (!followTail && scroll.canScrollForward) WorkbenchTextButton(
                            modifier = Modifier.align(Alignment.BottomCenter), onClick = {
                                followTail = true
                                scope.launch { if (entries.isNotEmpty()) scroll.scrollToItem(entries.lastIndex) }
                            },
                        ) { Text(stringResource(R.string.floating_latest)) }
                    }
                    if (chat.active || chat.questionContinuation != null || chat.error.isNotBlank()) Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.size(6.dp).background(if (chat.error.isNotBlank()) palette.danger else palette.primary, CircleShape))
                        Text(if (chat.error.isNotBlank()) chat.error else stringResource(chat.phase.label),
                            maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                            color = if (chat.error.isNotBlank()) palette.dangerText else palette.textSecondary)
                    }
                    HorizontalDivider(color = palette.divider)
                    val attachments = chat.pendingImages.isNotEmpty() || chat.references.isNotEmpty()
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (attachments) Text(stringResource(R.string.floating_attachment_hint),
                            style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextField(input, { if (it.length <= 16000) { input = it; failed = false } else failed = true },
                                Modifier.weight(1f), maxLines = 4,
                                placeholder = { Text(stringResource(R.string.floating_input), style = MaterialTheme.typography.bodyMedium) },
                                textStyle = MaterialTheme.typography.bodyMedium,
                                shape = RoundedCornerShape(12.dp),
                                colors = TextFieldDefaults.colors(
                                    focusedContainerColor = palette.surfaceSunken, unfocusedContainerColor = palette.surfaceSunken,
                                    disabledContainerColor = palette.surfaceSunken,
                                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                                    disabledIndicatorColor = Color.Transparent,
                                ),
                                enabled = !chat.restoring && !chat.permissionsLoading && !chat.permissionsSaving)
                            val stopDescription = stringResource(R.string.ai_stop)
                            val stopping = chat.active || chat.questionContinuation != null
                            FilledIconButton(
                                modifier = Modifier.size(48.dp), shape = RoundedCornerShape(12.dp),
                                enabled = stopping || (input.isNotBlank() && chat.configured && !app.busy && !attachments && !chat.imagesLoading && !chat.historyError &&
                                    !chat.permissionsLoading && !chat.permissionsSaving && !chat.restoring),
                                onClick = {
                                    if (stopping) workbench.stopFloatingConversation(chat.projectId, chat.conversationId)
                                    else if (workbench.sendFloatingConversation(chat.projectId, chat.conversationId, input)) {
                                        input = ""; failed = false; followTail = true
                                        focus.clearFocus(); keyboard?.hide()
                                    } else failed = true
                                },
                            ) {
                                if (stopping) Box(Modifier.size(16.dp).background(LocalContentColor.current, RoundedCornerShape(4.dp))
                                    .semantics { contentDescription = stopDescription })
                                else WorkbenchIcon(Glyph.Up, description = stringResource(R.string.ai_send), tint = LocalContentColor.current)
                            }
                        }
                        if (failed) Text(stringResource(R.string.floating_send_failed), color = palette.dangerText,
                            style = MaterialTheme.typography.labelSmall)
                        Text(stringResource(R.string.floating_preview_hint), Modifier.padding(horizontal = 4.dp),
                            style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                    }
                }
            }
        }
    }
}
