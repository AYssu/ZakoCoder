package dev.zakocoder.app.floating

/** Window coordinates in the available display rectangle; all dimensions are physical pixels. */
internal object FloatingGeometry {
    data class Position(val x: Int, val y: Int)
    fun clamp(x: Int, y: Int, width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int) =
        Position(x.coerceIn(left, (right - width).coerceAtLeast(left)), y.coerceIn(top, (bottom - height).coerceAtLeast(top)))
    fun dock(x: Int, y: Int, width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int): Position {
        val edge = if (x + width / 2 >= left + (right - left) / 2) right - width else left
        return clamp(edge, y, width, height, left, top, right, bottom)
    }
}
