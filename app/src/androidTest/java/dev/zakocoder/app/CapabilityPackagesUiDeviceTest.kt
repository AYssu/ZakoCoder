package dev.zakocoder.app

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.zakocoder.app.ui.*
import dev.zakocoder.app.test.R as TestR
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Render-only fixture: never installs apps, grants accessibility/root, or reads user projects. */
@SdkSuppress(minSdkVersion = 30)
class CapabilityPackagesUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    @Before fun foreground() = warmDeviceActivity()

    private fun <T> nodes(block: (List<SemanticsNode>) -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync {
            val all = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) { all += node; node.children.forEach(::collect) }
            fun visit(view: android.view.View) {
                if (!view.isShown) return
                if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
                if (view is android.view.ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
            }
            android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::visit)
            result.set(block(all))
        }
        return result.get()
    }
    /** Match the title first, then its nearest preference row containing one real toggle. */
    private fun switchControl(all: List<SemanticsNode>, label: String): SemanticsNode? {
        fun controls(node: SemanticsNode): List<SemanticsNode> = buildList {
            // Disabled native switches can retain state while removing OnClick.
            if (node.config.getOrNull(SemanticsProperties.ToggleableState) != null) add(node)
            node.children.forEach { addAll(controls(it)) }
        }
        return all.asSequence().filter {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true ||
                label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }.firstNotNullOfOrNull { title ->
            generateSequence(title) { it.parent }.firstNotNullOfOrNull { controls(it).singleOrNull() }
        }
    }
    private fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("\n") { it.text }.orEmpty()
    private fun matches(node: SemanticsNode, label: String) = text(node) == label ||
        label in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    private fun has(label: String) = nodes { all -> all.any { matches(it, label) } }
    private fun await(label: String, predicate: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 15000
        while (!predicate()) {
            if (SystemClock.uptimeMillis() >= until) throw AssertionError(label)
            Thread.sleep(50)
        }
    }
    private fun click(label: String) {
        await("Control: $label") { has(label) }
        await("Enabled control: $label") {
            nodes { all ->
                var node = all.lastOrNull { matches(it, label) } as SemanticsNode?
                while (node != null && node.config.getOrNull(SemanticsActions.OnClick) == null) node = node.parent
                node != null && node.config.getOrNull(SemanticsProperties.Disabled) == null
            }
        }
        nodes { all ->
            var node = all.last { matches(it, label) } as SemanticsNode?
            while (node != null && node.config.getOrNull(SemanticsActions.OnClick) == null) node = node.parent
            val control = requireNotNull(node)
            assertNull("Enabled: $label", control.config.getOrNull(SemanticsProperties.Disabled))
            assertTrue(control.config[SemanticsActions.OnClick].action?.invoke() == true)
        }
    }
    private fun edit(label: String, value: String) {
        await("Editable field: $label") { has(label) }
        nodes { all ->
            var node = all.last { matches(it, label) } as SemanticsNode?
            while (node != null && node.config.getOrNull(SemanticsActions.SetText) == null) node = node.parent
            assertTrue(requireNotNull(node).config[SemanticsActions.SetText].action
                ?.invoke(androidx.compose.ui.text.AnnotatedString(value)) == true)
        }
        await("Edited value committed: $label") {
            // Password semantics may contain transformed bullets rather than the raw draft.
            editableValue(label)?.length == value.length
        }
        instrumentation.runOnMainSync {}
    }
    private fun editableValue(label: String): String? = nodes { all ->
        var node = all.lastOrNull { matches(it, label) } as SemanticsNode?
        while (node != null && node.config.getOrNull(SemanticsActions.SetText) == null) node = node.parent
        node?.config?.getOrNull(SemanticsProperties.EditableText)?.text
    }
    private fun reveal(label: String) {
        // Expansion is a recomposition, not an immediate mutation of the semantics tree.
        await("Reveal content composed: $label") { has(label) }
        var diagnostic = "No target geometry"
        repeat(30) {
            val visible = nodes { all ->
                val target = all.lastOrNull { matches(it, label) } ?: return@nodes false
                var scroll: SemanticsNode? = target
                while (scroll != null && scroll.config.getOrNull(SemanticsActions.ScrollBy) == null) scroll = scroll.parent
                val viewport = scroll?.boundsInWindow
                val targetTop = target.layoutInfo.coordinates.localToWindow(Offset.Zero).y
                val targetBottom = targetTop + target.layoutInfo.coordinates.size.height
                // Use the actual clipped scroll viewport, including this Sheet's system insets.
                // A fixed 100px bottom margin cannot be satisfied by some final list items.
                val visibleTop = (viewport?.top ?: 0f) + 4f
                val visibleBottom = (viewport?.bottom ?: context.resources.displayMetrics.heightPixels.toFloat()) - 4f
                val axis = scroll?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                diagnostic = "target=$targetTop..$targetBottom viewport=$visibleTop..$visibleBottom " +
                    "scroll=${axis?.value?.invoke()}/${axis?.maxValue?.invoke()}"
                if (targetTop >= visibleTop && targetBottom <= visibleBottom) return@nodes true
                val delta = when {
                    targetBottom > visibleBottom -> targetBottom - visibleBottom + 8f
                    targetTop < visibleTop -> targetTop - visibleTop - 8f
                    else -> 0f
                }
                scroll?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f, delta)
                false
            }
            if (visible) return
            instrumentation.runOnMainSync {}; SystemClock.sleep(120)
        }
        throw AssertionError("Could not reveal: $label; $diagnostic")
    }
    @Test(timeout = 120000) fun lightGlobalCapabilitiesWithoutWorkspace() = review(false)
    @Test(timeout = 120000) fun darkGlobalCapabilitiesWithoutWorkspace() = review(true)

    private fun review(dark: Boolean) {
        val screen = AtomicBoolean()
        val shell = AtomicBoolean()
        val browser = AtomicBoolean()
        val details = AtomicBoolean()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            var fixtureGeneration = 0
            // Synchronize with committed composition instead of the preceding fixture.
            fun show(content: @Composable () -> Unit) {
                val generation = ++fixtureGeneration
                val committed = AtomicBoolean()
                instrumentation.runOnMainSync { activity.setContent {
                    val current = LocalConfiguration.current
                    val widthPx = LocalWindowInfo.current.containerSize.width
                    val configuration = remember(current, dark) { Configuration(current).apply {
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                            if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                    } }
                    CompositionLocalProvider(LocalConfiguration provides configuration, LocalWorkbenchDark provides dark,
                        LocalDensity provides Density(widthPx.coerceAtLeast(1) / 393f, 1f)) {
                        WorkbenchMiuixTheme(dark) {
                            // Each unrelated fixture must have its own draft state. Revisions inside
                            // a fixture still recompose normally, exercising real successful-save cleanup.
                            key(generation) {
                                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() }
                            }
                        }
                    }
                    SideEffect { committed.set(true) }
                } }
                // setContent posts composition. Existing labels may still belong to the preceding
                // fixture, so waiting only for a shared label can edit a draft that is about to vanish.
                await("Fixture $generation committed") { committed.get() }
                instrumentation.runOnMainSync {}
            }
            fun packages(model: CapabilityPackagesUiModel) {
                show { CapabilityPackagesSheet(model, onScreenEnabled = { screen.set(it) },
                    onScreenDetails = { details.set(true) }, onDismiss = {},
                    onDeviceShellEnabled = { shell.set(it) }, onBrowserEnabled = { browser.set(it) }) }
            }
            packages(CapabilityPackagesUiModel())
            await("Global capabilities available without workspace") { has(context.getString(R.string.virtual_screen_title)) }
            assertFalse(has(instrumentation.context.getString(TestR.string.capability_packages_no_project)))
            nodes { all ->
                val labels = listOf(R.string.capability_device_shell_title, R.string.virtual_screen_title,
                    R.string.browser_title).map(context::getString)
                assertEquals(3, all.count { it.config.getOrNull(SemanticsProperties.ToggleableState) != null })
                labels.forEach { label ->
                    val control = requireNotNull(switchControl(all, label)) { "Switch: $label" }
                    assertEquals(androidx.compose.ui.state.ToggleableState.Off,
                        control.config[SemanticsProperties.ToggleableState])
                    assertNull("Global capability is available without a workspace: $label",
                        control.config.getOrNull(SemanticsProperties.Disabled))
                }
            }
            capture(dark, "no-project")
            packages(CapabilityPackagesUiModel(rootReady = true))
            await("All packages default off") { has(context.getString(R.string.virtual_screen_title)) }
            nodes { all ->
                val labels = listOf(R.string.capability_device_shell_title, R.string.virtual_screen_title,
                    R.string.browser_title).map(context::getString)
                assertEquals(3, all.count { it.config.getOrNull(SemanticsProperties.ToggleableState) != null })
                labels.forEach { label ->
                    val control = requireNotNull(switchControl(all, label)) { "Switch: $label" }
                    assertEquals(androidx.compose.ui.state.ToggleableState.Off,
                        control.config[SemanticsProperties.ToggleableState])
                    assertNull(control.config.getOrNull(SemanticsProperties.Disabled))
                    assertTrue(control.config[SemanticsActions.OnClick].action?.invoke() == true)
                }
            }
            assertTrue(screen.get()); assertTrue(shell.get()); assertTrue(browser.get())
            capture(dark, "packages-default-off")
            packages(CapabilityPackagesUiModel(screenEnabled = true, rootReady = true))
            val screenConfigure = context.getString(R.string.virtual_screen_configure)
            reveal(screenConfigure); click(screenConfigure); assertTrue(details.get())
            capture(dark, "screen-enabled")
        }
    }

    private fun capture(dark: Boolean, name: String) {
        instrumentation.runOnMainSync {}
        // A passing semantic callback can precede the Sheet expansion animation. Wait for
        // actual window-relative geometry to settle before treating the screenshot as evidence.
        SystemClock.sleep(400)
        var previous = emptyList<Pair<String, Int>>()
        var stable = 0
        val until = SystemClock.uptimeMillis() + 5000
        while (stable < 3 && SystemClock.uptimeMillis() < until) {
            val geometry = nodes { all -> all.filter { text(it).isNotBlank() }.map {
                text(it) to it.layoutInfo.coordinates.localToWindow(Offset.Zero).y.toInt()
            } }
            stable = if (geometry == previous) stable + 1 else 0
            previous = geometry
            SystemClock.sleep(80)
        }
        assertTrue("Sheet layout settled before $name", stable >= 3)
        val raw = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.cacheDir, "ui-review/capability-packages/${if (dark) "dark" else "light"}-$name.png")
                .apply { parentFile!!.mkdirs() }.outputStream().use { assertTrue(raw.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { raw.recycle() }
    }
}
