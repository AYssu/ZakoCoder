package dev.zakocoder.app

import dev.zakocoder.app.ai.*
import org.junit.Assert.*
import org.junit.Test

class AiEnvironmentPolicyTest {
    @Test fun inspectionIsReadOnlyButInstallationHasExternalEffects() {
        assertFalse(AiTool.EnvironmentStatus.writes)
        assertTrue(AiPlanning.allows(AiTool.EnvironmentStatus))
        assertEquals(AiPermissionRisk.Read, AiPermissionRisks.classify(AiTool.EnvironmentStatus))
        assertEquals(AiPermission.Allow, AiPolicy().permission(AiTool.EnvironmentStatus))
        assertTrue(AiTool.InstallEnvironment.writes)
        assertFalse(AiPlanning.allows(AiTool.InstallEnvironment))
        assertEquals(AiPermissionRisk.Unknown, AiPermissionRisks.classify(AiTool.InstallEnvironment))
        assertEquals(AiPermission.Ask, AiPolicy().permission(AiTool.InstallEnvironment))
    }

    @Test fun installationUsesNormalAllowAskAndDenyRules() {
        val tool = AiTool.InstallEnvironment
        val risk = AiPermissionRisk.Unknown
        assertTrue(AiPolicy(yolo = true).skipsToolApproval(tool, false, false, risk))
        assertTrue(AiPolicy(default = AiPermission.Allow, overrides = emptyMap())
            .skipsToolApproval(tool, false, false, risk))
        assertFalse(AiPolicy().skipsToolApproval(tool, false, false, risk))
        assertTrue(AiPolicy().skipsToolApproval(tool, true, false, risk))
        val denied = AiPolicy(overrides = mapOf(tool to AiPermission.Deny))
        assertFalse(denied.skipsToolApproval(tool, false, false, risk))
        assertFalse("Task grants cannot bypass an explicit Deny", denied.skipsToolApproval(tool, true, false, risk))
        assertEquals(AiPermission.Deny, denied.permission(tool, risk))
    }

    @Test fun installationRiskRemainsUnknownOutsideFullAccess() {
        val tool = AiTool.InstallEnvironment
        listOf(AiPermissionPreset.Normal, AiPermissionPreset.Elevated, AiPermissionPreset.ReadOnly).forEach { mode ->
            val policy = AiPermissionPresets.apply(AiPolicy(), mode)
            assertEquals(mode.name, AiPermission.Ask, policy.permission(tool, AiPermissionRisk.Unknown))
            assertFalse(policy.skipsToolApproval(tool, false, false, AiPermissionRisk.Unknown))
        }
        val full = AiPermissionPresets.apply(AiPolicy(), AiPermissionPreset.Yolo)
        assertTrue(full.skipsToolApproval(tool, false, false, AiPermissionRisk.Unknown))
    }
}
