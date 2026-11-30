package dev.zakocoder.app.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.Saver
import kotlin.reflect.KProperty

/** One editor owns text, selection and composition. Programmatic actions replace its draft.
 * Keep the old mutable-state String save format for activity/process restoration across upgrades.
 */
internal class ComposerDraft(private val editor: TextFieldState) {
    operator fun getValue(owner: Any?, property: KProperty<*>): String = editor.text.toString()
    operator fun setValue(owner: Any?, property: KProperty<*>, text: String) {
        if (text != editor.text.toString()) editor.setTextAndPlaceCursorAtEnd(text)
    }
    companion object {
        val Saver = Saver<TextFieldState, String>(save = { it.text.toString() }, restore = { TextFieldState(it) })
    }
}

/** Errors belong to the input that produced them; later edits cannot show a stale command error. */
internal class ComposerDraftError(private val editor: TextFieldState) {
    private var error by mutableStateOf<Pair<String, Int?>?>(null)
    operator fun getValue(owner: Any?, property: KProperty<*>): Int? = error?.takeIf { it.first == editor.text.toString() }?.second
    operator fun setValue(owner: Any?, property: KProperty<*>, value: Int?) { error = editor.text.toString() to value }
}
