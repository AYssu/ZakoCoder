package dev.zakocoder.app.runtime

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Project-owned package data only. The executable search path, Linux user and Git identity remain shared. */
internal class WorkspaceEnvironment(private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences("workspace-environments-v1", Context.MODE_PRIVATE) }
    private fun directory(id: String): File {
        require(UUID.fromString(id).toString() == id)
        val root = File(context.noBackupFilesDir, "workspace-packages")
        require(!Files.isSymbolicLink(root.toPath()))
        return File(root, id).also { require(!Files.isSymbolicLink(it.toPath())) }
    }
    suspend fun enabled(id: String): Boolean = withContext(Dispatchers.IO) { prefs.getBoolean(id, false) }
    // KTX edit returns Unit. A failed synchronous commit must not be shown as a saved preference.
    @android.annotation.SuppressLint("UseKtx")
    private fun persist(id: String, value: Boolean?) {
        val editor = prefs.edit()
        if (value == null) editor.remove(id) else editor.putBoolean(id, value)
        check(editor.commit())
    }
    suspend fun set(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        val folder = directory(id)
        if (enabled) Files.createDirectories(folder.toPath())
        persist(id, enabled)
    }
    suspend fun forget(id: String) = withContext(Dispatchers.IO) {
        persist(id, null)
        PrivateFiles.deleteTree(directory(id))
    }
    suspend fun apply(id: String, args: MutableList<String>) {
        if (!enabled(id)) return
        val source = directory(id)
        Files.createDirectories(source.toPath())
        val base = "/opt/zako-packages-$id"
        args.addAll(args.indexOf("/usr/bin/env"), listOf("-b", "${source.absolutePath}:$base"))
        args += listOf("PIP_CACHE_DIR=$base/pip", "npm_config_cache=$base/npm", "GRADLE_USER_HOME=$base/gradle",
            "GOMODCACHE=$base/go-mod", "GOCACHE=$base/go-build", "PUB_CACHE=$base/pub")
    }
}
