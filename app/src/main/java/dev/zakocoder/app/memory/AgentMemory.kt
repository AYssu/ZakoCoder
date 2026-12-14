package dev.zakocoder.app.memory

import java.util.Locale
import java.security.MessageDigest

internal enum class MemoryCategory { Preference, Project, Experience }
internal enum class MemoryOperation { Create, Update, Delete, Merge }
internal enum class MemoryActivityPhase { Idle, Queued, Running, Completed, Failed }
internal data class MemorySettings(val automaticEnabled: Boolean = false, val autoApply: Boolean = false)
internal data class MemoryActivity(
    val phase: MemoryActivityPhase = MemoryActivityPhase.Idle, val queued: Int = 0,
    val lastRunAt: Long? = null, val inputTokens: Long = 0, val outputTokens: Long = 0,
    val proposed: Int = 0, val error: String? = null, val usageReported: Boolean = false,
)
internal data class MemoryUseRecord(
    val id: String, val memoryId: String, val title: String, val conversationId: String,
    val taskId: String, val workspaceId: String?, val usedAt: Long,
)
internal data class MemoryDirectoryEntry(
    val id: String, val title: String, val category: MemoryCategory, val workspaceId: String?,
    val aliases: List<String>, val version: String, val summary: String = "",
)
internal data class MemoryStore(
    val entries: List<AgentMemory> = emptyList(), val settings: MemorySettings = MemorySettings(),
    val uses: List<MemoryUseRecord> = emptyList(), val activity: MemoryActivity = MemoryActivity(),
    val handledProposalIds: List<String> = emptyList(),
)

/** User-controlled reference data. Memory never grants tool permissions. */
internal data class AgentMemory(
    val id: String,
    val title: String,
    val content: String,
    val source: String,
    val createdAt: Long,
    val updatedAt: Long,
    val enabled: Boolean = true,
    val core: Boolean = false,
    val pending: Boolean = false,
    val category: MemoryCategory = MemoryCategory.Preference,
    val workspaceId: String? = null,
    val aliases: List<String> = emptyList(),
    val version: String = "1",
    val operation: MemoryOperation = MemoryOperation.Create,
    val targetId: String? = null,
    val expectedVersion: String? = null,
    val relatedIds: List<String> = emptyList(),
    val targetVersions: Map<String, String> = emptyMap(),
    val conflict: Boolean = false,
    val evidence: String = "",
    val rationale: String = "",
    val outdated: Boolean = false,
)

internal data class MemoryContextSnapshot(
    val core: List<AgentMemory>, val relevant: List<AgentMemory>,
    val directory: List<MemoryDirectoryEntry> = emptyList(),
) {
    /** Only actual bodies, never directory items, count as memory use. */
    val entries: List<AgentMemory> get() = core + relevant
    fun asContext(): String = buildString {
        append(entries.joinToString("\n\n") { "[${it.id}] ${it.title}\n${it.content}" })
        if (directory.isNotEmpty()) {
            if (isNotEmpty()) append("\n\n")
            append("Memory directory (metadata only; use read_memory to read bodies):\n")
            append(directory.joinToString("\n") {
                "[${it.id}] ${it.title} | ${it.category} | ${if (it.workspaceId == null) "global" else "current workspace"}" +
                    (if (it.aliases.isEmpty()) "" else " | ${it.aliases.joinToString(", ")}") + " | ${it.summary}"
            })
        }
    }
}

internal object MemoryPolicy {
    const val SCHEMA = 2
    const val MAX_ENTRIES = 1024
    const val MAX_TITLE = 80
    const val MAX_CONTENT = 2000
    const val MAX_SOURCE = 240
    const val MAX_FILE_BYTES = 8 * 1024 * 1024
    const val MAX_CONTEXT_CHARS = 6000
    const val MAX_CORE_CHARS = 2400
    const val MAX_RELEVANT = 6
    const val MAX_QUERY_CHARS = 4000
    const val MAX_SEARCH_TERMS = 64
    const val MAX_DIRECTORY = 32
    const val MAX_USES = 1024
    const val MAX_ALIASES = 12
    private val secretPattern = Regex(
        """(?:sk-[A-Za-z0-9_-]{16,}|(?:gh[pousr]_|github_pat_)[A-Za-z0-9_]{20,}|-----BEGIN [A-Z ]*PRIVATE KEY-----|(?:api[_ -]?key|password|passwd|authorization|access[_ -]?token|refresh[_ -]?token|cookie|secret|密码|密钥)["']?\s*[:=：]\s*["']?[^\s"']{6,}|[?&](?:token|key|api_key|access_token)=[^\s&#]{6,}|(?:Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{12,})""",
        RegexOption.IGNORE_CASE,
    )
    fun containsSensitive(value: String): Boolean = secretPattern.containsMatchIn(value)
    fun isSafe(entry: AgentMemory): Boolean = !containsSensitive(listOf(entry.title, entry.content, entry.aliases.joinToString(" "), entry.evidence, entry.rationale).joinToString("\n"))
    fun isInScope(entry: AgentMemory, workspaceId: String?): Boolean =
        entry.workspaceId == null || (workspaceId != null && entry.workspaceId == workspaceId)
    fun fingerprint(title: String, content: String, workspaceId: String?): String =
        MessageDigest.getInstance("SHA-256").digest(
            listOf(workspaceId.orEmpty(), title, content).joinToString("\n") { it.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ") }.toByteArray()
        ).joinToString("") { "%02x".format(it) }
    /** Workspace ids, aliases, filenames and code can differ by case or whitespace. */
    fun proposalId(identity: String, title: String, content: String, workspaceId: String?): String {
        val fields = listOf(workspaceId.orEmpty(), identity, title.trim(), content.trim())
        val bytes = fields.joinToString("") { "${it.length}:$it" }.toByteArray()
        return "p2-" + MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private val tokenPattern = Regex("[\\p{L}\\p{N}_+.#-]+")

    fun validate(entry: AgentMemory) {
        require(entry.id.matches(Regex("[A-Za-z0-9-]{1,80}")))
        require(entry.title.isNotBlank() && entry.title.length <= MAX_TITLE)
        require(entry.content.isNotBlank() && entry.content.length <= MAX_CONTENT)
        require(entry.source.isNotBlank() && entry.source.length <= MAX_SOURCE)
        require(entry.createdAt >= 0 && entry.updatedAt >= entry.createdAt)
        require(!entry.pending || !entry.enabled)
        require(!entry.outdated || (!entry.enabled && !entry.pending))
        require(entry.workspaceId == null || (entry.workspaceId.isNotBlank() && entry.workspaceId.length <= 160 && '\u0000' !in entry.workspaceId))
        require(entry.evidence.length <= 1000 && entry.rationale.length <= 240)
        require(listOf(entry.evidence, entry.rationale).none { '\u0000' in it })
        require(entry.version.isNotBlank() && entry.version.length <= 80)
        require(entry.aliases.size <= MAX_ALIASES && entry.aliases.all { it.isNotBlank() && it.length <= 80 && '\u0000' !in it })
        require(entry.relatedIds.size <= 16 && entry.targetVersions.size <= 17)
        require(entry.relatedIds.distinct().size == entry.relatedIds.size)
        require(entry.relatedIds.all { it.matches(Regex("[A-Za-z0-9-]{1,80}")) })
        require(entry.targetId == null || entry.targetId.matches(Regex("[A-Za-z0-9-]{1,80}")))
        require(entry.targetVersions.all { (id, version) -> id.matches(Regex("[A-Za-z0-9-]{1,80}")) && version.isNotBlank() && version.length <= 80 })
        require(!entry.pending || (entry.operation == MemoryOperation.Create || entry.targetId != null))
        require(listOf(entry.title, entry.content, entry.source).none { '\u0000' in it })
    }

    /** Keep the deterministic lexical subset for consolidation's read/validate handshake and pending items. */
    fun search(entries: List<AgentMemory>, query: String): List<AgentMemory> {
        val text = query.trim().take(MAX_QUERY_CHARS).lowercase(Locale.ROOT)
        if (text.isEmpty()) return entries.sortedByDescending { it.updatedAt }
        val terms = queryTerms(text)
        return entries.map { it to score(it, text, terms) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<AgentMemory, Int>> { it.second }.thenByDescending { it.first.updatedAt })
            .map { it.first }
    }

    private val requestPrefix = Regex("""^(?:(?:请问|请帮我|可以|能否|帮我|麻烦|please\b|can you\b)\s*){1,3}""")

    /** Caller supplies the permitted corpus before building any co-occurrence vectors. */
    fun recall(entries: List<AgentMemory>, query: String, uses: List<MemoryUseRecord> = emptyList(),
        now: Long = System.currentTimeMillis()): List<AgentMemory> {
        val text = query.take(MAX_QUERY_CHARS).trim().lowercase(Locale.ROOT)
        val bounded = entries.take(MAX_ENTRIES)
        if (text.isEmpty()) return LocalSemanticRecall.rank(bounded, text, uses, now)

        // Remove conversational prefixes before segmentation: e.g. 帮我打包 and 帮我打开
        // otherwise share the misleading bigram 我打. Preserve literal names and partial ids below.
        val intent = requestPrefix.replaceFirst(text, "").ifBlank { text }
        val ranked = LocalSemanticRecall.rank(bounded, intent, uses, now)
        val semanticRank = ranked.mapIndexed { index, entry -> entry.id to index }.toMap()
        val terms = queryTerms(intent)
        val fullTerms = if (intent == text) terms else queryTerms(text)
        return bounded.mapNotNull { entry ->
            val lexical = score(entry, intent, terms)
            val rank = semanticRank[entry.id]
            if (rank == null && lexical == 0 && (intent == text || score(entry, text, fullTerms) == 0)) return@mapNotNull null
            val exact = entry.title.equals(text, true) || entry.aliases.any { it.equals(text, true) }
            // Saturate lexical evidence: a stray term cannot outrank a strong translated hit,
            // while full names and aliases remain unambiguous even for heavily used alternatives.
            val semantic = if (rank == null) 0.0 else 8.0 / (8.0 + rank)
            val combined = semantic + lexical / (8.0 + lexical) + if (exact) 2.0 else 0.0
            entry to combined
        }.sortedWith(compareByDescending<Pair<AgentMemory, Double>> { it.second }.thenByDescending { it.first.updatedAt })
            .map { it.first }
    }

    fun context(entries: List<AgentMemory>, query: String, workspaceId: String? = null,
        uses: List<MemoryUseRecord> = emptyList()): MemoryContextSnapshot {
        val available = entries.filter { it.enabled && !it.pending && isInScope(it, workspaceId) && isSafe(it) }
        var used = 0
        val core = available.filter { it.core }.sortedBy { it.id }.filter { entry ->
            val cost = cost(entry)
            if (used + cost <= MAX_CORE_CHARS) { used += cost; true } else false
        }
        val relevant = emptyList<AgentMemory>()
        // Matched items lead, followed by important items not covered by the query.
        val sentIds = core.mapTo(mutableSetOf()) { it.id }
        val usage = uses.takeLast(MAX_USES).filter { it.workspaceId == null || it.workspaceId == workspaceId }
        val ranked = recall(available, query, usage) +
            if (query.take(MAX_QUERY_CHARS).isBlank()) emptyList() else recall(available, "", usage)
        val directory = mutableListOf<MemoryDirectoryEntry>()
        for (entry in ranked) {
            if (directory.size >= MAX_DIRECTORY) break
            if (!sentIds.add(entry.id)) continue
            val item = MemoryDirectoryEntry(entry.id, entry.title, entry.category, entry.workspaceId, entry.aliases.take(3), entry.version, entry.content.replace(Regex("\\s+"), " ").take(80))
            val cost = entry.id.length + entry.title.length + item.aliases.sumOf { it.length + 2 } + item.summary.length + 65
            if (used + cost + 100 > MAX_CONTEXT_CHARS) continue
            used += cost
            directory += item
        }
        return MemoryContextSnapshot(core, relevant, directory)
    }

    private fun cost(entry: AgentMemory): Int = entry.id.length + entry.title.length + entry.content.length + 8

    /** Bound scoring even for a long unspaced request; retain both the opening and final intent. */
    internal fun queryTerms(query: String): Set<String> {
        val candidates = linkedSetOf<String>()
        tokenPattern.findAll(query.take(MAX_QUERY_CHARS)).forEach { match ->
            val word = match.value
            // Very long whole words cannot match a normal title and are costly to compare.
            if (word.length <= 80) candidates.add(word)
            // Chinese requests often have no spaces; use adjacent ideographs for local recall.
            if (word.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) {
                word.windowed(2).filter { pair -> pair.all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } }
                    .forEach(candidates::add)
            }
        }
        if (candidates.size <= MAX_SEARCH_TERMS) return candidates
        val half = MAX_SEARCH_TERMS / 2
        return (candidates.take(half) + candidates.toList().takeLast(MAX_SEARCH_TERMS - half)).toSet()
    }

    private fun score(entry: AgentMemory, query: String, terms: Set<String>): Int {
        val title = entry.title.lowercase(Locale.ROOT)
        val content = entry.content.lowercase(Locale.ROOT)
        val aliases = entry.aliases.joinToString(" ").lowercase(Locale.ROOT)
        return (if (query in title || query in aliases) 12 else if (query in content) 8 else 0) + terms.sumOf { term ->
            (if (term in title) 4 else 0) + (if (term in aliases) 5 else 0) + (if (term in content) 1 else 0)
        }
    }
}
