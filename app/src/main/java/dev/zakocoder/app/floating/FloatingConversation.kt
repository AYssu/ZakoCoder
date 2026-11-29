package dev.zakocoder.app.floating

import android.app.Service
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** User-started session only. The existing development service owns its lifetime and notification. */
class FloatingConversation(private val context: Context, private val failed: () -> Unit,
    private val content: @Composable (FloatingConversation) -> Unit) {
    data class State(val enabled: Boolean = false, val expanded: Boolean = false, val failed: Boolean = false)
    private val mutable = MutableStateFlow(State())
    val state = mutable.asStateFlow()
    private val handler = Handler(Looper.getMainLooper())
    private val appOps = context.getSystemService(android.app.AppOpsManager::class.java)
    private var watchingPermission = false
    private val permissionChanged = android.app.AppOpsManager.OnOpChangedListener { op, packageName ->
        if (op == android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW && packageName == context.packageName) handler.post {
            if (state.value.enabled && !allowed()) fail()
        }
    }
    private var manager: WindowManager? = null
    private var view: ComposeView? = null
    private var owner: WindowOwner? = null
    private var layout: WindowManager.LayoutParams? = null
    private var legacyInsets = android.graphics.Rect()
    private var dockRight = true
    private var dragX = 0f
    private var dragY = 0f
    private val idleDock = Runnable { if (!state.value.expanded) dock() }
    private fun main() = check(Looper.myLooper() == Looper.getMainLooper())
    fun allowed() = Settings.canDrawOverlays(context)
    fun enable(): Boolean {
        main()
        if (!allowed()) { mutable.value = State(failed = true); return false }
        return try {
            if (!watchingPermission) {
                appOps.startWatchingMode(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, context.packageName, permissionChanged)
                watchingPermission = true
            }
            mutable.value = mutable.value.copy(enabled = true, failed = false)
            true
        } catch (_: RuntimeException) { fail(); false }
    }
    // Coordinates and docking are physical display pixels, including in RTL locales.
    @android.annotation.SuppressLint("RtlHardcoded")
    fun attach(service: Service) {
        main()
        if (!state.value.enabled || view != null) return
        if (!allowed()) { fail(); return }
        val wm = service.getSystemService(WindowManager::class.java)
        val lifecycleOwner = WindowOwner()
        val compose = ComposeView(android.view.ContextThemeWrapper(service, dev.zakocoder.app.R.style.Theme_ZakoCoder)).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            setContent { content(this@FloatingConversation) }
        }
        if (android.os.Build.VERSION.SDK_INT < 30) {
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(compose) { _, insets ->
                val bars = insets.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
                val next = android.graphics.Rect(bars.left, bars.top, bars.right, bars.bottom)
                if (next != legacyInsets) { legacyInsets = next; handler.post { relayout() } }
                insets
            }
        }
        manager = wm; owner = lifecycleOwner; view = compose
        layout = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
        try {
            sizeWindow(initial = true)
            wm.addView(compose, layout)
            lifecycleOwner.resume()
            scheduleDock()
        } catch (_: RuntimeException) { fail() }
    }
    fun expand(expanded: Boolean) {
        main()
        if (!state.value.enabled || view == null || expanded == state.value.expanded) return
        handler.removeCallbacks(idleDock)
        layout?.let { if (expanded) dockRight = it.x + it.width / 2 >= bounds().centerX() }
        mutable.value = state.value.copy(expanded = expanded)
        if (!expanded) hideKeyboard()
        sizeWindow()
        if (!expanded) {
            layout?.let { it.x = if (dockRight) bounds().right - it.width else bounds().left }
            updateWindow(); scheduleDock()
        } else updateWindow()
    }
    fun beginDrag() { main(); handler.removeCallbacks(idleDock); layout?.let { dragX = it.x.toFloat(); dragY = it.y.toFloat() } }
    fun drag(dx: Float, dy: Float) {
        main()
        val params = layout ?: return
        dragX += dx; dragY += dy
        val area = bounds()
        val next = FloatingGeometry.clamp(dragX.toInt(), dragY.toInt(), params.width, params.height, area.left, area.top, area.right, area.bottom)
        dragX = dragX.coerceIn(area.left.toFloat(), (area.right - params.width).coerceAtLeast(area.left).toFloat())
        dragY = dragY.coerceIn(area.top.toFloat(), (area.bottom - params.height).coerceAtLeast(area.top).toFloat())
        params.x = next.x; params.y = next.y
        updateWindow()
    }
    fun endDrag() { main(); scheduleDock() }
    fun relayout() { main(); if (view != null) { sizeWindow(); updateWindow(); scheduleDock() } }
    private fun bounds(): android.graphics.Rect {
        val wm = requireNotNull(manager)
        if (android.os.Build.VERSION.SDK_INT < 30) {
            @Suppress("DEPRECATION")
            val metrics = android.util.DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
            return android.graphics.Rect(legacyInsets.left, legacyInsets.top,
                metrics.widthPixels - legacyInsets.right, metrics.heightPixels - legacyInsets.bottom)
        }
        val metrics = wm.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        return android.graphics.Rect(metrics.bounds.left + insets.left, metrics.bounds.top + insets.top,
            metrics.bounds.right - insets.right, metrics.bounds.bottom - insets.bottom)
    }
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun sizeWindow(initial: Boolean = false) {
        val params = layout ?: return
        val area = bounds()
        val expanded = state.value.expanded
        params.width = if (expanded) minOf(dp(360), area.width()) else dp(56).coerceAtMost(area.width())
        params.height = if (expanded) minOf(dp(520), area.height()) else dp(56).coerceAtMost(area.height())
        params.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            if (expanded) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (initial) { params.x = area.right - params.width; params.y = area.top + area.height() / 3 }
        val next = FloatingGeometry.clamp(params.x, params.y, params.width, params.height, area.left, area.top, area.right, area.bottom)
        params.x = next.x; params.y = next.y
    }
    private fun updateWindow() {
        val current = view ?: return
        try {
            if (!allowed()) { fail(); return }
            manager?.updateViewLayout(current, layout)
        } catch (_: RuntimeException) { fail() }
    }
    private fun scheduleDock() {
        handler.removeCallbacks(idleDock)
        if (state.value.enabled && !state.value.expanded) handler.postDelayed(idleDock, 3000)
    }
    private fun dock() {
        val params = layout ?: return
        val area = bounds()
        val next = FloatingGeometry.dock(params.x, params.y, params.width, params.height, area.left, area.top, area.right, area.bottom)
        dockRight = next.x + params.width / 2 >= area.centerX()
        params.x = next.x; params.y = next.y
        updateWindow()
    }
    private fun hideKeyboard(current: ComposeView? = view) {
        current?.windowToken?.let { token -> context.getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(token, 0) }
    }
    private fun fail() { close(); mutable.value = State(failed = true); failed() }
    fun close() {
        main()
        handler.removeCallbacks(idleDock)
        if (watchingPermission) {
            appOps.stopWatchingMode(permissionChanged)
            watchingPermission = false
        }
        val current = view
        view = null
        if (current != null) {
            hideKeyboard(current)
            try { manager?.removeViewImmediate(current) } catch (_: RuntimeException) { }
            current.disposeComposition()
        }
        owner?.destroy(); owner = null; manager = null; layout = null; legacyInsets = android.graphics.Rect()
        mutable.value = State()
    }
    private class WindowOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
        init { saved.performAttach(); saved.performRestore(null); registry.currentState = Lifecycle.State.CREATED }
        fun resume() { registry.currentState = Lifecycle.State.RESUMED }
        fun destroy() { registry.currentState = Lifecycle.State.DESTROYED }
    }
}
