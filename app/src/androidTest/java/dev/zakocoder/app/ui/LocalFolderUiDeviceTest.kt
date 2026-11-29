package dev.zakocoder.app.ui

import android.graphics.Bitmap
import android.os.Environment
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.MainActivity
import dev.zakocoder.app.R
import dev.zakocoder.app.warmDeviceActivity
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Only a generated public-directory fixture is created; no existing storage is inspected. */
@SdkSuppress(minSdkVersion = 30)
class LocalFolderUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun <T> main(block: () -> T): T {
        val answer = AtomicReference<T>()
        instrumentation.runOnMainSync { answer.set(block()) }
        return answer.get()
    }
    private fun <T> nodes(block: (List<SemanticsNode>) -> T): T = main {
        val result = mutableListOf<SemanticsNode>()
        fun collect(node: SemanticsNode) { result += node; node.children.forEach(::collect) }
        fun visit(view: View) {
            if (!view.isShown) return
            if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
            if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
        }
        WindowInspector.getGlobalWindowViews().forEach(::visit)
        block(result)
    }
    private fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("\n") { it.text }.orEmpty()
    private fun shown(value: String) = nodes { all -> all.any { text(it) == value } }
    private fun click(value: String) = nodes { all ->
        val action = all.filter { text(it) == value }.mapNotNull { node ->
            generateSequence(node) { it.parent }.firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }
        }.last()
        assertTrue(action())
    }
    private fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 15000
        while (!condition()) { check(SystemClock.uptimeMillis() < end) { label }; Thread.sleep(40) }
        instrumentation.waitForIdleSync()
    }
    private fun capture(night: Boolean, stage: String) {
        Thread.sleep(500)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val output = File(context.cacheDir, "ui-review/local-folder").apply { mkdirs() }
            File(output, "${if (night) "night" else "day"}-$stage.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }
    @Test(timeout = 90000) fun dayAndNightCreateSelectAndRejectDuplicateFolder() {
        warmDeviceActivity()
        check(Environment.isExternalStorageManager()) { "Grant MANAGE_EXTERNAL_STORAGE before starting instrumentation" }
        val fixture = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ZakoFolderFixture-${UUID.randomUUID()}")
        check(fixture.mkdirs())
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for (night in listOf(false, true)) {
                    val selected = AtomicReference<String>()
                    val name = if (night) "夜间新目录" else "日间新目录"
                    scenario.onActivity { activity -> activity.setContent {
                        CompositionLocalProvider(LocalWorkbenchDark provides night) {
                            WorkbenchMiuixTheme(night) {
                                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                                    key(night) { LocalProjectBindingSheet(true, {}, selected::set, fixture.canonicalPath) }
                                }
                            }
                        }
                    } }
                    val create = context.getString(R.string.local_browser_create_folder)
                    await("Create folder action") { shown(create) && shown(fixture.canonicalPath) && !shown(context.getString(R.string.local_browser_loading)) }
                    click(create)
                    await("Folder name field") { nodes { all -> all.any { it.config.getOrNull(SemanticsActions.SetText) != null } } }
                    nodes { all -> assertTrue(all.last { it.config.getOrNull(SemanticsActions.SetText) != null }
                        .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(name))) }
                    capture(night, "create-dialog")
                    click(create)
                    await("New folder appears") { shown(name) }
                    assertTrue(File(fixture, name).isDirectory)
                    File(File(fixture, name), "retained.txt").writeText("retained fixture")
                    capture(night, "created")
                    click(create)
                    await("Duplicate name field") { nodes { all -> all.any { it.config.getOrNull(SemanticsActions.SetText) != null } } }
                    nodes { all -> assertTrue(all.last { it.config.getOrNull(SemanticsActions.SetText) != null }
                        .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(name))) }
                    click(create)
                    await("Duplicate rejected") { shown(context.getString(R.string.local_browser_create_failed)) }
                    assertEquals("retained fixture", File(File(fixture, name), "retained.txt").readText())
                    capture(night, "duplicate-error")
                    click(context.getString(R.string.local_browser_retry))
                    await("Folder list restored") { shown(name) }
                    click(name)
                    await("New folder navigated") { shown(File(fixture, name).canonicalPath) }
                    click(context.getString(R.string.local_browser_use))
                    await("Binding callback") { selected.get() != null }
                    assertEquals(File(fixture, name).canonicalPath, selected.get())
                }
            }
        } finally {
            fixture.deleteRecursively()
        }
    }
}
