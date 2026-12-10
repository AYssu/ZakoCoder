package dev.zakocoder.app.runtime

import org.json.JSONArray
import org.json.JSONObject

/** A closed installation request: no command, URL, package name or license inferred from model text. */
internal data class AiEnvironmentInstall(
    val installUbuntu: Boolean,
    val bundleIds: Set<String>,
    val acceptAndroidLicense: Boolean,
) {
    companion object {
        fun parse(arguments: JSONObject): AiEnvironmentInstall {
            require(arguments.keys().asSequence().all {
                it in setOf("action", "install_ubuntu", "bundle_ids", "accept_android_license")
            }) { "environment_unknown_argument" }
            require(arguments.get("action") == "install") { "environment_invalid_action" }
            fun flag(name: String): Boolean {
                if (!arguments.has(name)) return false
                return (arguments.get(name) as? Boolean) ?: error("environment_invalid_boolean")
            }
            val rawIds = if (arguments.has("bundle_ids"))
                arguments.get("bundle_ids") as? JSONArray ?: error("environment_invalid_bundles") else JSONArray()
            require(rawIds.length() <= ToolBundles.catalog.size) { "environment_too_many_bundles" }
            val ids = (0 until rawIds.length()).map { index ->
                (rawIds.get(index) as? String)?.also { id ->
                    require(ToolBundles.catalog.any { it.id == id && !it.manual }) { "environment_unknown_bundle" }
                } ?: error("environment_invalid_bundle")
            }.toSet()
            return AiEnvironmentInstall(flag("install_ubuntu"), ids, flag("accept_android_license")).also {
                require(it.installUbuntu || it.bundleIds.isNotEmpty()) { "environment_empty_install" }
            }
        }
    }
}

internal object AiEnvironmentCatalog {
    private val arm64Only = setOf("android", "android-ndk", "flutter", "lsp-dart", "lsp-kotlin")

    fun supports(bundleId: String, abi: String?): Boolean =
        ToolBundles.catalog.any { it.id == bundleId && !it.manual } &&
            abi in setOf("arm64-v8a", "x86_64") && (bundleId !in arm64Only || abi == "arm64-v8a")

    fun missing(ids: Set<String>, checks: List<ToolCheck>): Set<String> = ids.filterTo(linkedSetOf()) { id ->
        ToolBundles.status(ToolBundles.catalog.single { it.id == id && !it.manual }, checks) != BundleStatus.Ready
    }

    /** Null means no fresh observation; never substitute previously cached Ready results. */
    fun snapshot(abi: String?, installed: Boolean?, checks: List<ToolCheck>, name: (Int) -> String): JSONObject {
        val observed = installed != null
        val catalog = ToolBundles.catalog.map { bundle ->
            val status = when (installed) {
                null -> BundleStatus.Unknown
                false -> BundleStatus.Missing
                true -> ToolBundles.status(bundle, checks)
            }
            JSONObject().put("id", bundle.id).put("name", name(bundle.title))
                .put("description", name(bundle.description)).put("status", status.name.lowercase())
                .put("install_supported", supports(bundle.id, abi))
                .put("requires_android_license", bundle.id == "android")
                .put("depends_on", JSONArray(if (bundle.id == "android-ndk") listOf("android") else emptyList<String>()))
                .put("tools", JSONArray(bundle.tools.sorted()))
        }
        return JSONObject().put("environment", "ubuntu_proot").put("abi", abi ?: JSONObject.NULL)
            .put("state", when (installed) { null -> "busy"; false -> "missing"; true -> "ready" })
            .put("checked", observed)
            .put("ubuntu", JSONObject().put("installed", installed ?: JSONObject.NULL))
            .put("bundles", JSONArray(catalog))
            .put("tools", JSONArray(checks.map {
                JSONObject().put("id", it.id).put("status", it.status.name.lowercase()).put("version", it.version.take(500))
            }))
    }
}
