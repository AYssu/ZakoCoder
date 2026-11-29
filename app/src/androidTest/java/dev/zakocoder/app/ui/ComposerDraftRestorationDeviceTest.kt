package dev.zakocoder.app.ui

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.warmDeviceActivity
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/** The old String saver and new editor keep the same draft data in both directions. */
class ComposerDraftRestorationDeviceTest {
    @Suppress("DEPRECATION")
    @Test fun savedStringDraftSurvivesEditorMigrationAndCanBeReadByTheOldSaver() {
        warmDeviceActivity()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val visible = mutableStateOf(true)
        val modern = mutableStateOf(false)
        val restored = AtomicReference<TextFieldState>()
        val legacy = AtomicReference<String>()
        val ui = UpgradeUiHarness()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                val holder = rememberSaveableStateHolder()
                Column(Modifier.fillMaxSize()) {
                    if (!visible.value) Text("draft temporarily hidden")
                    else holder.SaveableStateProvider("conversation") {
                        if (modern.value) {
                            val editor by rememberSaveable(key = "composer-text", stateSaver = ComposerDraft.Saver) { mutableStateOf(TextFieldState()) }
                            SideEffect { restored.set(editor) }
                            Text("modern draft")
                        } else {
                            val input by rememberSaveable(key = "composer-text") { mutableStateOf("legacy draft 😀") }
                            SideEffect { legacy.set(input) }
                            Text("legacy draft")
                        }
                    }
                }
            } }
            ui.await("Legacy draft ready") { legacy.get() == "legacy draft 😀" }
            instrumentation.runOnMainSync { visible.value = false }
            ui.await("Legacy saved") { ui.has("draft temporarily hidden") }
            instrumentation.runOnMainSync { modern.value = true; visible.value = true }
            ui.await("Modern editor restored") { restored.get() != null }
            assertEquals("legacy draft 😀", restored.get().text.toString())
            instrumentation.runOnMainSync { restored.get().setTextAndPlaceCursorAtEnd("edited modern draft 😀") }
            instrumentation.runOnMainSync { visible.value = false }
            ui.await("Modern draft saved") { ui.has("draft temporarily hidden") }
            legacy.set(null)
            instrumentation.runOnMainSync { modern.value = false; visible.value = true }
            ui.await("Legacy saver can still read draft") { legacy.get() != null }
            assertEquals("edited modern draft 😀", legacy.get())
        }
    }
}
