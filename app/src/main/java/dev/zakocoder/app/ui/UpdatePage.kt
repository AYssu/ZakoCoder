package dev.zakocoder.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import dev.zakocoder.app.ui.theme.LocalWorkbenchPalette
import top.yukonga.miuix.kmp.preference.SwitchPreference
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.runtime.StorageUsage
import dev.zakocoder.app.updates.*

@Composable
internal fun UpdateBindings(updates: AppUpdates, onOpen: () -> Unit) {
    val state by updates.state.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, updates) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) updates.resumed() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    if (state.prompt) WorkbenchAlertDialog(onDismissRequest = updates::dismissPrompt,
        title = { Text(stringResource(R.string.update_available, state.release?.tag.orEmpty())) },
        text = { Text(stringResource(R.string.update_security)) },
        confirmButton = { WorkbenchDialogButton(onClick = { updates.dismissPrompt(); onOpen() }) { Text(stringResource(R.string.update_view)) } },
        dismissButton = { WorkbenchDialogButton(onClick = updates::dismissPrompt) { Text(stringResource(R.string.update_later)) } })
}

@Composable
internal fun UpdatePage(updates: AppUpdates, onBack: () -> Unit) {
    val state by updates.state.collectAsStateWithLifecycle()
    AiFullScreen(stringResource(R.string.update_title), onBack) {
        UpdateContent(state, updates::configure, { updates.check() }, updates::download, updates::cancelDownload, updates::install)
    }
}

@Composable
internal fun UpdateContent(state: UpdateState, configure: (Boolean, UpdateChannel) -> Unit, check: () -> Unit,
    download: () -> Unit, cancel: () -> Unit, install: () -> Unit) {
    val busy = state.phase == UpdatePhase.Checking || state.phase == UpdatePhase.Downloading
    val release = state.release
    val palette = LocalWorkbenchPalette.current
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            WorkbenchBrandMark(Modifier.size(72.dp).clip(RoundedCornerShape(18.dp)))
            Text(release?.let { stringResource(R.string.update_available, it.tag) } ?: stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineSmall, fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Text(stringResource(R.string.update_current, state.currentVersion), style = MaterialTheme.typography.bodyMedium,
                color = palette.textSecondary, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center) }
            when {
                state.phase == UpdatePhase.Downloading -> {
                    WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth(),
                        progress = if (state.total > 0) ({ state.received.toFloat() / state.total }) else null)
                    Text(stringResource(R.string.update_downloading, StorageUsage.format(state.received), StorageUsage.format(state.total)),
                        style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    WorkbenchSecondaryButton(cancel, button) { Text(stringResource(R.string.cancel)) }
                }
                state.phase == UpdatePhase.Ready -> {
                    Text(stringResource(R.string.update_ready), style = MaterialTheme.typography.bodySmall, color = palette.primary)
                    WorkbenchPrimaryButton(install, button) { Text(stringResource(R.string.update_install)) }
                }
                release != null && !busy -> {
                    WorkbenchPrimaryButton(download, button) {
                        Text(stringResource(R.string.update_download, StorageUsage.format(release.apk.size)))
                    }
                }
                else -> {
                    if (state.phase == UpdatePhase.Current) Text(stringResource(R.string.update_latest),
                        style = MaterialTheme.typography.bodyMedium, color = palette.primary)
                    WorkbenchPrimaryButton(check, button, enabled = state.initialized && !busy) {
                        Text(stringResource(if (busy) R.string.update_checking else R.string.update_check))
                    }
                    if (busy) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
        if (release != null) DetailGroup(stringResource(R.string.update_notes)) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                key(release.tag, release.notes) { UpdateReleaseNotes(release.notes) }
            }
        }
        DetailGroup(stringResource(R.string.update_preferences)) {
            SwitchPreference(title = stringResource(R.string.update_automatic),
                summary = stringResource(R.string.update_automatic_hint), checked = state.automatic,
                enabled = state.initialized && !busy, onCheckedChange = { configure(it, state.channel) },
                modifier = button, insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp))
            GroupDivider()
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.update_channel), style = MaterialTheme.typography.bodyLarge)
                Row(Modifier.fillMaxWidth().selectableGroup().clip(RoundedCornerShape(14.dp))
                    .background(palette.surfaceSunken).padding(4.dp).height(IntrinsicSize.Min)) {
                    UpdateChannel.entries.forEach { channel ->
                        val selected = state.channel == channel
                        Box(Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                            .then(if (selected) Modifier.background(palette.surfaceRaised) else Modifier)
                            .selectable(selected, state.initialized && !busy, Role.RadioButton,
                                onClick = { if (!selected) configure(state.automatic, channel) })
                            .padding(horizontal = 8.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                            Text(stringResource(if (channel == UpdateChannel.Stable) R.string.update_stable else R.string.update_beta),
                                textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge,
                                color = if (selected) palette.primary else palette.textSecondary)
                        }
                    }
                }
            }
        }
        if (release != null && !busy && state.phase != UpdatePhase.Ready) {
            WorkbenchTextButton(check, button, enabled = state.initialized) { Text(stringResource(R.string.update_check)) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.update_security), style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
            CopyHelp(stringResource(R.string.update_security_details_title), stringResource(R.string.update_security_details_body))
        }
    }
}

/** Release text uses the bounded native renderer, never a WebView or remote image loader. */
@Composable
internal fun UpdateReleaseNotes(notes: String) {
    var link by remember { mutableStateOf<String?>(null) }
    var openFailed by remember { mutableStateOf(false) }
    val handler = LocalUriHandler.current
    if (notes.isBlank()) Text(stringResource(R.string.update_notes_empty), style = MaterialTheme.typography.bodyMedium)
    else AiMarkdown(notes, bodyFontSize = 14.sp, onLink = { openFailed = false; link = it })
    if (openFailed) Text(stringResource(R.string.terminal_preview_browser_failed),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    link?.let { destination ->
        WorkbenchAlertDialog(onDismissRequest = { link = null }, title = { Text(stringResource(R.string.ai_open_link)) },
            text = { Text(stringResource(R.string.ai_open_link_detail, destination)) },
            confirmButton = { WorkbenchDialogButton(onClick = {
                try {
                    if (AiMarkdownDocument.externalLink(destination)) handler.openUri(destination) else openFailed = true
                } catch (_: android.content.ActivityNotFoundException) { openFailed = true }
                catch (_: SecurityException) { openFailed = true }
                catch (_: IllegalArgumentException) { openFailed = true }
                finally { link = null }
            }) { Text(stringResource(R.string.ai_open_browser)) } },
            dismissButton = { WorkbenchDialogButton(onClick = { link = null }) { Text(stringResource(R.string.cancel)) } })
    }
}
