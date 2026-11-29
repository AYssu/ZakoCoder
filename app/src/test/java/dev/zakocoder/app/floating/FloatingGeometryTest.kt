package dev.zakocoder.app.floating

import org.junit.Assert.*
import org.junit.Test

class FloatingGeometryTest {
    @Test fun dockingChoosesNearestEdgeAndRespectsSystemInsets() {
        assertEquals(FloatingGeometry.Position(12, 100), FloatingGeometry.dock(80, 100, 56, 56, 12, 30, 388, 760))
        assertEquals(FloatingGeometry.Position(332, 704), FloatingGeometry.dock(310, 900, 56, 56, 12, 30, 388, 760))
    }
    @Test fun rotationAndOversizedWindowsAlwaysHaveAValidPosition() {
        assertEquals(FloatingGeometry.Position(0, 24), FloatingGeometry.clamp(-100, -200, 360, 520, 0, 24, 320, 480))
        assertEquals(FloatingGeometry.Position(320, 24), FloatingGeometry.clamp(999, -10, 360, 200, 0, 24, 680, 280))
    }
}
