package dev.zakocoder.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.*

/** Both dock menus keep their measured anchor, style and contents until the final fade frame. */
@Composable
internal fun ComposerPopover(closing: Boolean, alignRight: Boolean, maxWidth: Dp, heightFraction: Float,
    tag: String, onDismiss: () -> Unit, onClosed: () -> Unit, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize
    val width = with(density) { window.width.toDp() - 32.dp }.coerceIn(0.dp, maxWidth)
    val height = with(density) { (window.height * heightFraction).toDp() }
    val gap = with(density) { 4.dp.roundToPx() }
    val position = remember(gap, alignRight) { object : PopupPositionProvider {
        override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
            popupContentSize: IntSize): IntOffset {
            val x = if (alignRight) anchorBounds.right - popupContentSize.width + gap * 2 else anchorBounds.left - gap * 2
            val above = anchorBounds.top - popupContentSize.height - gap
            val y = if (above >= gap) above else anchorBounds.bottom + gap
            return IntOffset(x.coerceIn(gap, maxOf(gap, windowSize.width - popupContentSize.width - gap)),
                y.coerceIn(gap, maxOf(gap, windowSize.height - popupContentSize.height - gap)))
        }
    } }
    val progress = remember { Animatable(0f) }
    val latestClosed by rememberUpdatedState(onClosed)
    LaunchedEffect(closing) {
        progress.animateTo(if (closing) 0f else 1f, tween(160))
        if (closing) latestClosed()
    }
    Popup(popupPositionProvider = position, onDismissRequest = { if (!closing) onDismiss() }, properties = PopupProperties(focusable = true)) {
        val block = if (!closing) Modifier else Modifier.clearAndSetSemantics {}.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
        Box(block.graphicsLayer {
            alpha = progress.value
            scaleX = .97f + .03f * progress.value; scaleY = scaleX
            translationY = (1 - progress.value) * 5.dp.toPx()
        }.padding(8.dp)) {
            Surface(Modifier.width(width).heightIn(max = height).testTag(tag), color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                content = content)
        }
    }
}
