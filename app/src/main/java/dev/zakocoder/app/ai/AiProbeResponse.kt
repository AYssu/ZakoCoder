package dev.zakocoder.app.ai

import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer

/** Opt-in, memory-only wire preview for connection tests; never enters request history. */
internal data class AiProbeResponse(val body: String, val truncated: Boolean)

internal class AiProbeResponseCapture(source: BufferedSource, private val redactor: AiLogRedactor) {
    private val prefix = Buffer()
    private var received = 0L
    val source: BufferedSource = object : ForwardingSource(source) {
        override fun read(sink: Buffer, byteCount: Long): Long {
            val offset = sink.size
            val count = super.read(sink, byteCount)
            if (count > 0) {
                received += count
                val keep = minOf(count, (LIMIT - prefix.size).coerceAtLeast(0))
                if (keep > 0) sink.copyTo(prefix, offset, keep)
            }
            return count
        }
    }.buffer()

    fun result(): AiProbeResponse {
        val text = redactor.clean(prefix.clone().readUtf8())
        return AiProbeResponse(text.take(4000), received > LIMIT || text.length > 4000)
    }

    companion object { const val LIMIT = 65536L }
}
