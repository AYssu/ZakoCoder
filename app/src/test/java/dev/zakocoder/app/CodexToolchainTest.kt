package dev.zakocoder.app

import dev.zakocoder.app.runtime.*
import org.junit.Assert.*
import org.junit.Test

class CodexToolchainTest {
    @Test fun optionalCodexPackageUsesOnlyDownloadDependenciesAndCanBeRepaired() {
        val bundle = ToolBundles.catalog.single { it.id == "codex" }
        assertFalse(bundle.manual)
        assertFalse(ToolBundles.recommended(bundle, emptySet()))
        val packages = ToolBundles.packages(setOf("codex"), emptyList())
        assertEquals(CodexToolchain.packages.toSet(), packages.toSet())
        assertFalse(packages.any { it in setOf("nodejs", "npm") })
        assertTrue(DevelopmentTools.installScript(packages).contains("apt-get"))
        val tool = DevelopmentTools.catalog.single { it.id == "codex" }
        for (status in ToolStatus.entries) {
            val parsed = DevelopmentTools.parse("ZAKO_TOOL\tcodex\t${status.name}\tcodex-cli 0.172.0", listOf(tool))
            assertEquals(status, parsed.single().status)
            assertEquals(status == ToolStatus.Ready, ToolBundles.status(bundle, parsed) == BundleStatus.Ready)
        }
        assertTrue(ToolBundles.packages(setOf("codex"), listOf(ToolCheck("codex", ToolStatus.Ready, "codex-cli 0.173.0"))).isEmpty())
    }
}
