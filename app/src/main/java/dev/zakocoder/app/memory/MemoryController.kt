package dev.zakocoder.app.memory

import android.content.Context
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class MemoryState(
    val entries: List<AgentMemory> = emptyList(), val query: String = "", val loading: Boolean = true,
    val busy: Boolean = false, val error: MemoryFailure? = null, val loaded: Boolean = false,
    val visible: List<AgentMemory> = emptyList(), val searching: Boolean = false,
    val pendingVisible: List<AgentMemory> = emptyList(),
    val settings: MemorySettings = MemorySettings(), val uses: List<MemoryUseRecord> = emptyList(),
    val activity: MemoryActivity = MemoryActivity(),
) { val proposals: List<AgentMemory> get() = entries.filter { it.pending } }

internal class MemoryController(private val repository: MemoryRepository, private val scope: CoroutineScope) {
    constructor(context: Context, scope: CoroutineScope) : this(MemoryRepository(context), scope)
    private val mutable = MutableStateFlow(MemoryState())
    private val operations = Mutex()
    private val searchGeneration = AtomicLong()
    private var searchJob: Job? = null
    private val searchLock = Any()
    val state: StateFlow<MemoryState> = mutable.asStateFlow()

    fun load(): Job = scope.launch { operations.withLock {
        mutable.update { it.copy(loading = true, error = null) }
        try { publish(repository.loadStore()); refreshSearch(false) }
        catch (failure: CancellationException) { throw failure }
        catch (failure: MemoryStorageException) { mutable.update { it.copy(error = failure.failure, loaded = false) } }
        finally { mutable.update { it.copy(loading = false) } }
    } }
    private fun publish(store: MemoryStore) {
        val entries = store.entries.map { proposal ->
            if (!proposal.pending || proposal.operation == MemoryOperation.Create) proposal else proposal.copy(conflict =
                (listOfNotNull(proposal.targetId) + proposal.relatedIds).any { id ->
                    store.entries.none { it.id == id && !it.pending && it.workspaceId == proposal.workspaceId && it.version == proposal.targetVersions[id] }
                })
        }
        mutable.update { it.copy(entries = entries, loaded = true,
        settings = store.settings, uses = store.uses, activity = store.activity, loading = false) } }
    fun search(query: String) { mutable.update { it.copy(query = query.take(MemoryPolicy.MAX_QUERY_CHARS)) }; refreshSearch(true) }
    fun clearError() { mutable.update { if (it.loaded) it.copy(error = null) else it } }

    fun add(title: String, content: String, core: Boolean = false, source: String = "user",
        category: MemoryCategory = MemoryCategory.Preference, workspaceId: String? = null, aliases: List<String> = emptyList()): Job = change { store ->
        requireSafe(title, content, aliases)
        val now = System.currentTimeMillis()
        val candidate = AgentMemory(UUID.randomUUID().toString(), title.trim(), content.trim(), source.trim(), now, now,
            core = core, category = category, workspaceId = workspaceId, aliases = normalizeAliases(aliases))
        if (duplicate(store.entries, candidate)) store else store.copy(entries = store.entries + candidate)
    }
    fun propose(title: String, content: String, source: String): Job = proposeChange("create", title, content, source)
    fun proposeChange(operation: String, title: String, content: String, source: String, targetId: String? = null,
        workspaceId: String? = null, category: MemoryCategory? = null, aliases: List<String>? = null,
        expectedVersion: String? = null, relatedIds: List<String> = emptyList(), relatedVersions: Map<String, String> = emptyMap(),
        allowAutomaticApply: Boolean = true, evidence: String = "", rationale: String = "",
    ): Job = change { store ->
        val targetBefore = store.entries.firstOrNull { it.id == targetId && !it.pending }
        val effectiveAliases = aliases ?: targetBefore?.aliases.orEmpty()
        val effectiveCategory = category ?: targetBefore?.category ?: MemoryCategory.Preference
        requireSafe(title, content, effectiveAliases)
        if (MemoryPolicy.containsSensitive(evidence + "\n" + rationale)) throw MemoryStorageException(MemoryFailure.InvalidEntry)
        val op = MemoryOperation.entries.firstOrNull { it.name.equals(operation, ignoreCase = true) }
            ?: throw MemoryStorageException(MemoryFailure.InvalidEntry)
        if ((op == MemoryOperation.Create && targetId != null) || (op != MemoryOperation.Create && targetId == null)) throw MemoryStorageException(MemoryFailure.InvalidEntry)
        if ((op != MemoryOperation.Merge && relatedIds.isNotEmpty()) || (op == MemoryOperation.Merge && relatedIds.none { it != targetId })) throw MemoryStorageException(MemoryFailure.InvalidEntry)
        val targets = (listOfNotNull(targetId) + relatedIds).distinct()
        fun idFor(versions: Map<String, String>): String {
            val identity = listOf(source, op.name, targetId.orEmpty(), versions.toSortedMap().entries.joinToString { "${it.key}=${it.value}" },
                effectiveCategory.name, effectiveAliases.joinToString("\u001f")).joinToString("\u001e")
            return "p-" + MemoryPolicy.fingerprint(identity, listOf(title, content).joinToString("\n---\n"), workspaceId).take(60)
        }
        // Replay must be recognized before resolving deleted/merged-away targets.
        val declaredVersions = targets.mapNotNull { id ->
            (if (id == targetId) expectedVersion else relatedVersions[id])?.let { id to it }
        }.toMap()
        if (declaredVersions.size == targets.size && idFor(declaredVersions) in store.handledProposalIds) return@change store
        val versions = targets.associateWith { id ->
            val target = store.entries.firstOrNull { it.id == id && !it.pending }
                ?: throw MemoryStorageException(MemoryFailure.InvalidEntry)
            if (target.workspaceId != workspaceId) throw MemoryStorageException(MemoryFailure.InvalidEntry)
            if (id == targetId) expectedVersion ?: target.version else relatedVersions[id] ?: target.version
        }
        val now = System.currentTimeMillis()
        val proposalId = idFor(versions)
        if (proposalId in store.handledProposalIds || store.entries.any { it.id == proposalId }) store else {
            val candidate = AgentMemory(proposalId, title.trim(), content.trim(), source.trim(), now, now, enabled = false,
                pending = true, category = effectiveCategory, workspaceId = workspaceId, aliases = normalizeAliases(effectiveAliases), operation = op,
                targetId = targetId, expectedVersion = targetId?.let(versions::get), relatedIds = relatedIds.distinct().filterNot { it == targetId },
                targetVersions = versions, evidence = evidence, rationale = rationale)
            if (op == MemoryOperation.Create && duplicate(store.entries, candidate)) store else {
                val next = store.copy(entries = store.entries + candidate)
                // Users explicitly opt in. Destructive operations and protected core entries always remain pending.
                if (allowAutomaticApply && store.settings.autoApply && op in setOf(MemoryOperation.Create, MemoryOperation.Update) &&
                    targets.none { id -> store.entries.any { it.id == id && it.core } }) MemoryChanges.accept(next, proposalId) else next
            }
        }
    }
    fun update(id: String, title: String, content: String, core: Boolean, category: MemoryCategory? = null,
        workspaceId: String? = UNCHANGED_SCOPE, aliases: List<String>? = null): Job = change { store ->
        requireSafe(title, content, aliases.orEmpty())
        store.copy(entries = store.entries.map { if (it.id == id) it.copy(title = title.trim(), content = content.trim(), core = core,
            category = category ?: it.category, workspaceId = if (workspaceId == UNCHANGED_SCOPE) it.workspaceId else workspaceId, aliases = aliases?.let(::normalizeAliases) ?: it.aliases,
            version = UUID.randomUUID().toString(), updatedAt = maxOf(System.currentTimeMillis(), it.updatedAt + 1), conflict = false) else it })
    }
    fun remove(id: String): Job = change { it.copy(entries = it.entries.filterNot { e -> e.id == id }) }
    fun dismissProposal(id: String): Job = change { store ->
        store.copy(entries = store.entries.filterNot { it.id == id && it.pending },
            handledProposalIds = (store.handledProposalIds + id).distinct().takeLast(512))
    }
    fun acceptProposal(id: String): Job = change { MemoryChanges.accept(it, id) }
    fun acceptProposals(ids: List<String>): Job = change { MemoryChanges.acceptAll(it, ids) }
    fun setEnabled(id: String, enabled: Boolean): Job = change { store -> store.copy(entries = store.entries.map {
        if (it.id == id && !it.pending) it.copy(enabled = enabled, version = UUID.randomUUID().toString(),
            updatedAt = maxOf(System.currentTimeMillis(), it.updatedAt + 1)) else it
    }) }
    fun setAutomaticEnabled(enabled: Boolean): Job = change { it.copy(settings = it.settings.copy(automaticEnabled = enabled)) }
    fun setAutoApply(enabled: Boolean): Job = change { it.copy(settings = it.settings.copy(autoApply = enabled)) }
    fun setActivity(activity: MemoryActivity): Job = change { it.copy(activity = activity) }
    suspend fun settings(): MemorySettings = repository.loadStore().settings

    suspend fun contextFor(query: String, workspaceId: String? = null): MemoryContextSnapshot {
        val entries = repository.load()
        return withContext(Dispatchers.Default) { MemoryPolicy.context(entries, query, workspaceId) }
    }
    suspend fun searchFor(query: String, limit: Int = 8, workspaceId: String? = null): List<AgentMemory> {
        val entries = repository.load()
        return withContext(Dispatchers.Default) {
            MemoryPolicy.search(entries.filter { it.enabled && !it.pending && MemoryPolicy.isInScope(it, workspaceId) &&
                MemoryPolicy.isSafe(it) }, query).take(limit.coerceIn(0, 16))
        }
    }
    suspend fun readForConsolidation(workspaceId: String?): List<AgentMemory> = repository.load().filter {
        it.enabled && !it.pending && MemoryPolicy.isInScope(it, workspaceId) && MemoryPolicy.isSafe(it)
    }
    suspend fun readFor(ids: List<String>, workspaceId: String? = null): List<AgentMemory> {
        val selected = ids.distinct().take(8).toSet()
        return repository.load().filter { it.id in selected && it.enabled && !it.pending &&
            MemoryPolicy.isInScope(it, workspaceId) && MemoryPolicy.isSafe(it) }
    }
    fun recordUse(ids: List<String>, conversationId: String, taskId: String, workspaceId: String?): Job = if (ids.isEmpty()) scope.launch {} else change { store ->
        val now = System.currentTimeMillis()
        val records = store.entries.filter { it.id in ids && it.enabled && !it.pending && MemoryPolicy.isInScope(it, workspaceId) }
            .map { MemoryUseRecord(UUID.randomUUID().toString(), it.id, it.title, conversationId, taskId, workspaceId, now) }
        store.copy(uses = (store.uses + records).distinctBy { Triple(it.memoryId, it.conversationId, it.taskId) }.takeLast(MemoryPolicy.MAX_USES))
    }

    private fun refreshSearch(debounce: Boolean) {
        synchronized(searchLock) {
            val generation = searchGeneration.incrementAndGet()
            searchJob?.cancel()
            mutable.update { it.copy(searching = true) }
            searchJob = scope.launch {
                if (debounce) delay(120)
                val snapshot = mutable.value
                val (visible, pendingVisible) = withContext(Dispatchers.Default) {
                    MemoryPolicy.search(snapshot.entries.filterNot { it.pending }, snapshot.query) to
                        MemoryPolicy.search(snapshot.entries.filter { it.pending }, snapshot.query)
                }
                mutable.update { current ->
                    if (generation != searchGeneration.get() || current.query != snapshot.query || current.entries !== snapshot.entries) current
                    else current.copy(visible = visible, pendingVisible = pendingVisible, searching = false)
                }
            }
        }
    }
    private fun change(block: (MemoryStore) -> MemoryStore): Job = scope.launch { operations.withLock {
        mutable.update { it.copy(busy = true, error = null) }
        try { publish(repository.changeStore(block)); refreshSearch(false) }
        catch (failure: CancellationException) { throw failure }
        catch (failure: MemoryStorageException) { mutable.update { it.copy(error = failure.failure,
            loaded = it.loaded && failure.failure !in setOf(MemoryFailure.Corrupt, MemoryFailure.UnsupportedVersion)) } }
        catch (_: IllegalArgumentException) { mutable.update { it.copy(error = MemoryFailure.InvalidEntry) } }
        finally { mutable.update { it.copy(busy = false, loading = false) } }
    } }
    private fun requireSafe(title: String, content: String, aliases: List<String>) {
        if (MemoryPolicy.containsSensitive(listOf(title, content, aliases.joinToString(" ")).joinToString("\n")))
            throw MemoryStorageException(MemoryFailure.InvalidEntry)
    }
    private companion object { const val UNCHANGED_SCOPE = "__unchanged_memory_scope__" }
    private fun normalizeAliases(values: List<String>): List<String> = values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    private fun duplicate(entries: List<AgentMemory>, candidate: AgentMemory): Boolean = entries.any {
        it.category == candidate.category && MemoryPolicy.fingerprint(it.title, it.content, it.workspaceId) ==
            MemoryPolicy.fingerprint(candidate.title, candidate.content, candidate.workspaceId)
    }
}

/** Preflight every member before changing any file-equivalent memory object. */
internal object MemoryChanges {
    /** Batch is a single repository transaction; preflight against one immutable snapshot. */
    fun acceptAll(store: MemoryStore, ids: List<String>): MemoryStore {
        val selected = ids.distinct()
        require(selected.isNotEmpty() && selected.size <= 64)
        val proposals = selected.map { id -> store.entries.firstOrNull { it.id == id && it.pending }
            ?: throw MemoryStorageException(MemoryFailure.InvalidEntry) }
        require(proposals.all { it.operation == MemoryOperation.Create || it.operation == MemoryOperation.Update })
        val targetIds = proposals.mapNotNull { it.targetId }
        require(targetIds.distinct().size == targetIds.size)
        proposals.forEach { proposal ->
            if (!MemoryPolicy.isSafe(proposal)) throw MemoryStorageException(MemoryFailure.InvalidEntry)
            if (proposal.targetId != null && store.entries.none { it.id == proposal.targetId && !it.pending &&
                    it.workspaceId == proposal.workspaceId && it.version == proposal.targetVersions[proposal.targetId] })
                throw MemoryStorageException(MemoryFailure.InvalidEntry)
        }
        return selected.fold(store) { current, id -> accept(current, id) }
    }

    fun accept(store: MemoryStore, proposalId: String): MemoryStore {
        val proposal = store.entries.firstOrNull { it.id == proposalId && it.pending } ?: return store
        if (!MemoryPolicy.isSafe(proposal)) throw MemoryStorageException(MemoryFailure.InvalidEntry)
        val targets = (listOfNotNull(proposal.targetId) + proposal.relatedIds).distinct()
        val conflict = targets.any { id ->
            val entry = store.entries.firstOrNull { it.id == id && !it.pending }
            entry == null || entry.workspaceId != proposal.workspaceId || entry.version != proposal.targetVersions[id]
        }
        if (conflict) return store.copy(entries = store.entries.map { if (it.id == proposalId) it.copy(conflict = true) else it })
        val now = System.currentTimeMillis()
        val base = store.entries.filterNot { it.id == proposalId }
        val next = when (proposal.operation) {
            MemoryOperation.Create -> base + proposal.copy(enabled = true, pending = false, updatedAt = maxOf(now, proposal.updatedAt), version = UUID.randomUUID().toString())
            MemoryOperation.Delete -> base.filterNot { it.id == proposal.targetId }
            MemoryOperation.Update, MemoryOperation.Merge -> base.filterNot { proposal.operation == MemoryOperation.Merge && it.id in proposal.relatedIds }
                .map { if (it.id == proposal.targetId) it.copy(title = proposal.title, content = proposal.content, category = proposal.category,
                    aliases = proposal.aliases, source = proposal.source, evidence = proposal.evidence, rationale = proposal.rationale, version = UUID.randomUUID().toString(), updatedAt = maxOf(now, it.updatedAt + 1)) else it }
        }
        return store.copy(entries = next, handledProposalIds = (store.handledProposalIds + proposalId).distinct().takeLast(512))
    }
}
