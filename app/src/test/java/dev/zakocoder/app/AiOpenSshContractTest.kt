package dev.zakocoder.app

import dev.zakocoder.app.ai.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** SSH uses the existing Ubuntu command contract, never a second native connection manager. */
class AiOpenSshContractTest {
    @Test fun retiredNativeToolIsAbsentFromTheExecutableCatalog() {
        assertNull(AiTool.named("ssh_remote"))
        assertNull(AiToolRegistry.named("ssh_remote"))
        val tools = AiToolRegistry.definitions(screen = true, skills = true, delegation = true,
            browser = true, deviceShell = true)
        assertEquals(AiTool.entries.toSet(), tools.map { it.tool }.toSet())
        assertTrue(tools.none { it.wire == "ssh_remote" })
    }

    @Test fun ordinaryUbuntuSshCommandKeepsExistingValidationAndApproval() {
        val command = "ssh -o StrictHostKeyChecking=yes developer@server.example.invalid pwd"
        val args = JSONObject().put("command", command).put("timeout_seconds", 30)
        AiToolRegistry.validateArguments(AiTool.RunCommand, args, command)
        val policy = AiPermissionPresets.apply(AiPolicy(), AiPermissionPreset.Normal)
        assertEquals(AiPermission.Ask, policy.permission(AiTool.RunCommand, AiPermissionRisk.Unknown))
        assertEquals(AiPermission.Allow, AiPolicy(yolo = true).permission(AiTool.RunCommand))
        assertFalse(AiPlanning.allows(AiTool.RunCommand))
    }

    @Test fun defaultGuidanceUsesEnvironmentInstallerAndUbuntuWithoutNativeSshTool() {
        val prompt = AiController.systemForPackages()
        assertTrue(prompt.contains("environment_status"))
        assertTrue(prompt.contains("install_environment"))
        assertTrue(prompt.contains("OpenSSH"))
        assertTrue(prompt.contains("host-key checking enabled"))
        assertFalse(prompt.contains("ssh_remote"))
    }
}
