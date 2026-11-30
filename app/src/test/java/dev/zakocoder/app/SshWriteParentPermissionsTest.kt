package dev.zakocoder.app

import dev.zakocoder.app.ssh.safeSshWriteParentPermissions
import org.junit.Assert.*
import org.junit.Test

class SshWriteParentPermissionsTest {
    @Test fun permissionsKeepStickyBitSeparateFromOrdinaryMode() {
        assertTrue(safeSshWriteParentPermissions(493)) // 0755
        assertFalse(safeSshWriteParentPermissions(511)) // 0777
        assertTrue(safeSshWriteParentPermissions(1023)) // 01777
        assertFalse(safeSshWriteParentPermissions(509)) // 0775
    }
}
