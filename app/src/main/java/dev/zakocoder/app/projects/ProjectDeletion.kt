package dev.zakocoder.app.projects

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Reconcile a crash between reversible directory staging and the durable registry commit.
 * Only projects still present in the registry are restored. Other staged directories are retained.
 * Called on IO during repository load, before the application publishes any workspace.
 */
internal fun recoverInterruptedProjectDeletions(base: File, registered: Set<String>) {
    val staged = base.listFiles().orEmpty().filter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
    for (id in registered) {
        require(UUID.fromString(id).toString() == id)
        val target = File(base, id)
        if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) continue
        val candidates = staged.filter { file ->
            if (!file.name.startsWith("$id.deleting-")) false else {
                val suffix = file.name.removePrefix("$id.deleting-")
                val epoch = suffix.substringBefore('-')
                val token = suffix.substringAfter('-', "")
                epoch.toLongOrNull()?.let { it >= 0 } == true &&
                    runCatching { UUID.fromString(token).toString() == token }.getOrDefault(false)
            }
        }
        if (candidates.size > 1) throw IOException("Ambiguous interrupted project deletion")
        candidates.singleOrNull()?.let { Files.move(it.toPath(), target.toPath()) }
    }
}
