package dev.zakocoder.app.ui

import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import top.yukonga.miuix.kmp.basic.DropdownDefaults
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.popup.WindowDropdownPopup

/** Keep the popup composed through dismissal so Miuix can finish its exit transition. */
@Composable
internal fun WorkbenchActionMenu(expanded: Boolean, onDismissRequest: () -> Unit,
    items: List<DropdownItem>, onCancelled: () -> Unit = {}, keyboardIndependent: Boolean = false) {
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val entries = items.mapIndexed { index, item ->
        val icon = item.icon
        item.copy(enabled = item.enabled && pending == null,
            // Own the icon cell here: callers must not accidentally drop Miuix's
            // spacing by ignoring the Modifier supplied to their icon lambda.
            icon = if (icon == null) null else { _ ->
                // WindowDropdownPopup exposes no dialog-content slot. Its first icon
                // supplies that window's LocalView, without installing an effect per row.
                if (keyboardIndependent && index == 0) KeepActionMenuIndependentOfIme()
                Box(Modifier.width(32.dp).height(20.dp), contentAlignment = Alignment.CenterStart) {
                    icon(Modifier.size(20.dp))
                }
            },
            onClick = rememberWorkbenchClickFeedback { if (pending == null) { pending = item.onClick; onDismissRequest() } })
    }
    WindowDropdownPopup(entries = listOf(DropdownEntry(entries)), show = expanded,
        onDismiss = onDismissRequest, onDismissFinished = {
            val action = pending
            pending = null
            if (action != null) action() else onCancelled()
        }, maxHeight = 420.dp,
        dropdownColors = DropdownDefaults.dropdownColors(), collapseOnSelection = true)
}

/** A focusable, non-input menu must receive Back before the terminal's open IME. */
@Composable
private fun KeepActionMenuIndependentOfIme() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        val alreadySet = (window?.attributes?.flags?.and(flag) ?: 0) != 0
        window?.addFlags(flag)
        onDispose {
            if (!alreadySet) window?.clearFlags(flag)
        }
    }
}

@Composable
internal fun WorkbenchTurnMenu(turns: List<Int>, selected: Int, expanded: Boolean,
    setExpanded: (Boolean) -> Unit, select: (Int) -> Unit) {
    val label = dev.zakocoder.app.R.string.project_validation_turn
    WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { setExpanded(true) }) {
        androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(label, selected))
    }
    WorkbenchActionMenu(expanded, { setExpanded(false) }, turns.map { turn ->
        DropdownItem(text = androidx.compose.ui.res.stringResource(label, turn), onClick = { select(turn) })
    })
}
