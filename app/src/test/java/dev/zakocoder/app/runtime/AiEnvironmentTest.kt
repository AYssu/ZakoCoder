package dev.zakocoder.app.runtime

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiEnvironmentTest {
    @Test fun installationIsRestrictedToCatalogIdsAndDoesNotInferLicenseAgreement() {
        val request = AiEnvironmentInstall.parse(JSONObject().put("action", "install")
            .put("install_ubuntu", true).put("bundle_ids", JSONArray(listOf("python", "node", "python"))))
        assertTrue(request.installUbuntu)
        assertEquals(setOf("python", "node"), request.bundleIds)
        assertFalse(request.acceptAndroidLicense)
        val sdk = AiEnvironmentInstall.parse(JSONObject().put("action", "install")
            .put("bundle_ids", JSONArray(listOf("android"))))
        assertFalse(sdk.acceptAndroidLicense)
    }

    @Test fun arbitraryCommandsUnknownIdsAndCoercedFlagsAreRejected() {
        val invalid = listOf(
            JSONObject().put("action", "install").put("install_ubuntu", true).put("command", "apt install anything"),
            JSONObject().put("action", "install").put("bundle_ids", JSONArray(listOf("python; rm -rf /"))),
            JSONObject().put("action", "install").put("bundle_ids", JSONArray(listOf(1))),
            JSONObject().put("action", "install").put("bundle_ids", "python"),
            JSONObject().put("action", "install").put("install_ubuntu", "true"),
            JSONObject().put("action", "install").put("install_ubuntu", true).put("accept_android_license", 1),
            JSONObject().put("action", "install"),
            JSONObject().put("action", "status").put("install_ubuntu", true),
        )
        invalid.forEach { args -> assertThrows(RuntimeException::class.java) { AiEnvironmentInstall.parse(args) } }
    }

    @Test fun absentUbuntuStillReturnsEntireCatalogAndNoStaleReadyTools() {
        val result = AiEnvironmentCatalog.snapshot("arm64-v8a", false, emptyList()) { "label-$it" }
        assertEquals("missing", result.getString("state"))
        assertTrue(result.getBoolean("checked"))
        assertFalse(result.getJSONObject("ubuntu").getBoolean("installed"))
        assertEquals(ToolBundles.catalog.size, result.getJSONArray("bundles").length())
        val bundles = result.getJSONArray("bundles")
        for (i in 0 until bundles.length()) assertEquals("missing", bundles.getJSONObject(i).getString("status"))
        assertEquals(0, result.getJSONArray("tools").length())
    }

    @Test fun busyObservationIsExplicitlyUnknownAndNeverReportsCachedReady() {
        val result = AiEnvironmentCatalog.snapshot("x86_64", null, emptyList()) { "label-$it" }
        assertEquals("busy", result.getString("state"))
        assertFalse(result.getBoolean("checked"))
        assertTrue(result.getJSONObject("ubuntu").isNull("installed"))
        val bundles = result.getJSONArray("bundles")
        for (i in 0 until bundles.length()) assertEquals("unknown", bundles.getJSONObject(i).getString("status"))
    }

    @Test fun readyBundlesAreSkippedButMissingAndBrokenBundlesRemainInTheInstallSelection() {
        val readyNode = listOf(ToolCheck("node", ToolStatus.Ready, "v22"), ToolCheck("npm", ToolStatus.Ready, "10"))
        assertEquals(setOf("python"), AiEnvironmentCatalog.missing(setOf("node", "python"), readyNode))
        assertTrue(AiEnvironmentCatalog.missing(setOf("node"), readyNode).isEmpty())
        assertEquals(setOf("node"), AiEnvironmentCatalog.missing(setOf("node"), readyNode.map {
            if (it.id == "npm") it.copy(status = ToolStatus.Broken) else it
        }))
        assertEquals(setOf("node"), AiEnvironmentCatalog.missing(setOf("node"), emptyList()))
    }

    @Test fun freshProbeResultsRemainDistinctFromArchitectureAndSdkLicenseRequirements() {
        val checks = listOf(ToolCheck("node", ToolStatus.Ready, "v22"), ToolCheck("npm", ToolStatus.Broken, "v8"))
        val result = AiEnvironmentCatalog.snapshot("x86_64", true, checks) { "label-$it" }
        val array = result.getJSONArray("bundles")
        val bundles = (0 until array.length()).associate { array.getJSONObject(it).let { b -> b.getString("id") to b } }
        assertEquals("broken", bundles.getValue("node").getString("status"))
        assertTrue(bundles.getValue("node").getBoolean("install_supported"))
        for (id in listOf("android", "android-ndk", "flutter", "lsp-dart", "lsp-kotlin")) {
            assertFalse(bundles.getValue(id).getBoolean("install_supported"))
            assertTrue(AiEnvironmentCatalog.supports(id, "arm64-v8a"))
        }
        assertTrue(bundles.getValue("android").getBoolean("requires_android_license"))
        assertFalse(bundles.getValue("python").getBoolean("requires_android_license"))
        assertEquals("android", bundles.getValue("android-ndk").getJSONArray("depends_on").getString(0))
        assertFalse(AiEnvironmentCatalog.supports("node", null))
        assertFalse(AiEnvironmentCatalog.supports("unregistered", "arm64-v8a"))
        assertEquals(2, result.getJSONArray("tools").length())
    }
}
