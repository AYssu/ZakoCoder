package dev.zakocoder.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.AiEntry

@Composable
internal fun AiMessageRetryDialog(entry: AiEntry, edit: Boolean, onDismiss: () -> Unit, onConfirm: (String?) -> Unit,
    later: Int = 0, mayRepeat: Boolean = true) {
    var text by remember(entry.id) { mutableStateOf(entry.originalInput) }
    val editing = edit || entry.originalInput.length > 16000
    val valid = text.length <= 16000 && (text.isNotBlank() || entry.images.isNotEmpty())
    WorkbenchAlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(if (editing) R.string.ai_message_edit else R.string.ai_message_retry_title)) },
        text = {
            Column(Modifier.imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (later > 0) Text(stringResource(R.string.ai_message_retry_later, later))
                if (mayRepeat) Text(stringResource(R.string.ai_message_retry_notice))
                if (editing) WorkbenchTextField(text, { text = it }, label = stringResource(R.string.ai_message_edit_label),
                    modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8, isError = !valid,
                    supportingText = { Text(stringResource(R.string.ai_message_edit_limit)) })
            }
        }, confirmButton = { WorkbenchDialogButton(onClick = { onConfirm(if (editing) text else null) }, enabled = valid) {
            Text(stringResource(R.string.ai_message_retry))
        } }, dismissButton = { WorkbenchDialogButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun AiReplyPicker(index: Int, count: Int, enabled: Boolean, onSelect: (Int, Boolean) -> Unit) {
    var deleting by remember { mutableStateOf(false) }
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically) {
        WorkbenchIconButton({ onSelect(index - 1, false) }, enabled = enabled && index > 0) {
            WorkbenchIcon(Glyph.Back, Modifier.size(16.dp), description = stringResource(R.string.ai_reply_previous))
        }
        Text(stringResource(R.string.ai_reply_position, index + 1, count), color = tint, fontSize = 12.sp)
        WorkbenchIconButton({ onSelect(index + 1, false) }, enabled = enabled && index < count - 1) {
            WorkbenchIcon(Glyph.Next, Modifier.size(16.dp), description = stringResource(R.string.ai_reply_next))
        }
        WorkbenchIconButton({ deleting = true }, enabled = enabled) {
            WorkbenchIcon(Glyph.Trash, Modifier.size(15.dp), description = stringResource(R.string.ai_reply_delete), tint = tint)
        }
    }
    if (deleting) WorkbenchAlertDialog(onDismissRequest = { deleting = false },
        title = { Text(stringResource(R.string.ai_reply_delete)) },
        text = { Text(stringResource(R.string.ai_reply_delete_detail)) },
        confirmButton = { WorkbenchDialogButton(onClick = {
            deleting = false
            onSelect(if (index > 0) index - 1 else 1, true)
        }, enabled = enabled) { Text(stringResource(R.string.ai_reply_delete)) } },
        dismissButton = { WorkbenchDialogButton(onClick = { deleting = false }) { Text(stringResource(R.string.cancel)) } })
}
