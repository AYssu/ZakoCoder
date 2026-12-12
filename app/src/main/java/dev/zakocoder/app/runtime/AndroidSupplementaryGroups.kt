package dev.zakocoder.app.runtime

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/** PRoot's fake root identity does not translate Android's supplementary group IDs. */
internal object AndroidSupplementaryGroups {
    private const val MAX_GROUP_BYTES = 1024 * 1024

    internal fun parseProcessGroups(status: String): Set<Long> {
        val groups = status.lineSequence().singleOrNull { it.startsWith("Groups:") }
            ?: error("Process supplementary groups unavailable")
        val value = groups.substringAfter(':').trim()
        if (value.isEmpty()) return emptySet()
        return value.split(Regex("\\s+")).map { token ->
            require(token.all { it in '0'..'9' }) { "Invalid supplementary group ID" }
            val id = token.toLongOrNull()
            require(id != null && id in 0..4_294_967_294L) { "Invalid supplementary group ID" }
            id
        }.toSortedSet()
    }

    /** Called on IO with /proc/self/status from the application process, never a shell/run-as UID. */
    @Synchronized
    fun prepare(root: File, processStatus: String) {
        val groups = parseProcessGroups(processStatus)
        if (groups.isEmpty()) return
        val boundary = root.canonicalFile.toPath()
        val etc = File(root, "etc").canonicalFile
        require(etc.toPath().startsWith(boundary) && etc.toPath() != boundary) { "Group directory outside runtime" }
        val path = File(etc, "group").toPath()
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Runtime group database unavailable" }
        // Append through the original inode: preserve the guest file's owner and permission bits.
        FileChannel.open(path, READ, WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use {
                val size = channel.size()
                require(size <= MAX_GROUP_BYTES) { "Runtime group database too large" }
                val buffer = ByteBuffer.allocate(size.toInt())
                while (buffer.hasRemaining()) check(channel.read(buffer) >= 0) { "Runtime group database changed" }
                val content = String(buffer.array(), Charsets.UTF_8)
                val entries = content.lineSequence().map { it.split(':') }.filter { it.size == 4 }.toList()
                val knownIds = entries.mapNotNull { it[2].toLongOrNull() }.toSet()
                val missing = groups - knownIds
                if (missing.isEmpty()) return
                val names = entries.map { it[0] }.toMutableSet()
                val addition = buildString {
                    if (content.isNotEmpty() && !content.endsWith('\n')) append('\n')
                    for (id in missing) {
                        val stem = "android_gid_$id"
                        var name = stem
                        var suffix = 1
                        while (!names.add(name)) name = "${stem}_${suffix++}"
                        // A name only, with no members; never grant sudo/admin group membership.
                        append(name).append(":x:").append(id).append(":\n")
                    }
                }.toByteArray(Charsets.UTF_8)
                require(size + addition.size <= MAX_GROUP_BYTES) { "Runtime group database too large" }
                check(channel.size() == size) { "Runtime group database changed" }
                channel.position(size)
                val output = ByteBuffer.wrap(addition)
                while (output.hasRemaining()) channel.write(output)
                channel.force(true)
            }
        }
    }
}
