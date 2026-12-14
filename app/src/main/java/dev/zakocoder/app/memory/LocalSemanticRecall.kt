package dev.zakocoder.app.memory

import java.util.Locale
import kotlin.math.ln
import kotlin.math.sqrt

/** Offline, query-local index. Pass only documents the caller is allowed to see. */
internal object LocalSemanticRecall {
    data class Document(
        val id: String,
        val title: String,
        val content: String,
        val updatedAt: Long = 0L,
        val aliases: List<String> = emptyList(),
        val core: Boolean = false,
        val useCount: Int = 0,
        val lastUsedAt: Long = 0L,
    )
    data class Hit(val id: String, val score: Double)

    fun rank(
        entries: List<AgentMemory>, query: String, uses: List<MemoryUseRecord> = emptyList(),
        now: Long = System.currentTimeMillis(),
    ): List<AgentMemory> {
        val byId = entries.take(MemoryPolicy.MAX_ENTRIES).associateBy { it.id }
        val usage = uses.takeLast(MemoryPolicy.MAX_USES).groupBy { it.memoryId }
        val documents = byId.values.map { entry ->
            val records = usage[entry.id].orEmpty()
            Document(entry.id, entry.title, entry.content, entry.updatedAt, entry.aliases, entry.core,
                records.size, records.maxOfOrNull { it.usedAt } ?: 0L)
        }
        return search(documents, query, MemoryPolicy.MAX_ENTRIES, now).mapNotNull { byId[it.id] }
    }

    /** Includes only matches, except a blank query which ranks all items by importance. */
    fun search(
        documents: List<Document>, query: String, limit: Int = 8, now: Long = System.currentTimeMillis(),
    ): List<Hit> {
        if (limit <= 0 || documents.isEmpty()) return emptyList()
        val input = documents.take(MemoryPolicy.MAX_ENTRIES).distinctBy { it.id }
        val text = sample(query, MemoryPolicy.MAX_QUERY_CHARS).trim().lowercase(Locale.ROOT)
        if (text.isEmpty()) return input.map { Hit(it.id, importance(it, now)) }.sortedByDescending { it.score }.take(limit)

        val frequency = HashMap<String, Int>()
        val rows = input.map { doc ->
            val title = doc.title.take(MemoryPolicy.MAX_TITLE).lowercase(Locale.ROOT)
            val aliases = doc.aliases.take(MemoryPolicy.MAX_ALIASES).joinToString(" ") { it.take(80) }.lowercase(Locale.ROOT)
            val body = sample(doc.content, MemoryPolicy.MAX_CONTENT).lowercase(Locale.ROOT)
            val vector = HashMap<String, Double>()
            for (term in terms(body, 64)) vector[term] = 1.0
            for (term in terms(title, 20)) vector[term] = 2.5
            for (term in terms(aliases, 20)) vector[term] = 2.5
            for (term in vector.keys) frequency[term] = (frequency[term] ?: 0) + 1
            val exact = when {
                text == title -> 2.0
                text in title || text in aliases -> 1.4
                text in body -> 0.5
                else -> 0.0
            }
            Row(doc, vector, exact)
        }
        val queryVector = terms(text, MemoryPolicy.MAX_SEARCH_TERMS).filter { it in frequency }.associateWithTo(HashMap()) { 1.0 }
        fun normalize(vector: MutableMap<String, Double>) {
            var squared = 0.0
            for (item in vector.entries) {
                val idf = 1.0 + ln((rows.size + 1.0) / (frequency.getValue(item.key) + 1.0))
                val weight = item.value * idf
                item.setValue(weight)
                squared += weight * weight
            }
            val norm = sqrt(squared)
            for (item in vector.entries) item.setValue(item.value / norm)
        }
        normalize(queryVector)
        for (row in rows) {
            normalize(row.vector)
            row.direct = dot(queryVector, row.vector)
        }
        val context = relatedTerms(rows, frequency, queryVector)
        return rows.mapNotNull { row ->
            val indirect = dot(context, row.vector)
            if (row.exact == 0.0 && row.direct == 0.0 && indirect < 0.10) return@mapNotNull null
            val relevance = row.exact + row.direct + 0.30 * indirect
            Hit(row.doc.id, relevance * importance(row.doc, now))
        }.sortedByDescending { it.score }.take(limit)
    }

    private data class Row(val doc: Document, val vector: MutableMap<String, Double>, val exact: Double, var direct: Double = 0.0)

    // One sparse term co-occurrence projection Aᵀ(Aq) over the strongest document rows of A.
    // Do not materialize the vocabulary² matrix, keep unrelated documents or expand recursively.
    private fun relatedTerms(
        rows: List<Row>, frequency: Map<String, Int>, query: Map<String, Double>,
    ): Map<String, Double> {
        val context = HashMap<String, Double>()
        val anchors = rows.filter { it.direct >= 0.20 }.sortedByDescending { it.direct }.take(8)
        for (row in anchors) {
            for ((term, weight) in row.vector) {
                if (term in query || term.first().isDigit()) continue
                if (frequency.getValue(term) !in 2..minOf(rows.size - 1, maxOf(2, rows.size / 2))) continue
                context[term] = (context[term] ?: 0.0) + row.direct * weight
            }
        }
        val scale = sqrt(context.values.sumOf { it * it }).coerceAtLeast(1.0)
        for (item in context.entries) item.setValue(item.value / scale)
        return context
    }

    private fun dot(a: Map<String, Double>, b: Map<String, Double>): Double {
        if (a.size > b.size) return dot(b, a)
        var sum = 0.0
        for ((term, weight) in a) sum += weight * (b[term] ?: 0.0)
        return sum
    }

    // Frequency saturates; time-sensitive influence halves in 30 days. Neither creates relevance.
    private fun importance(doc: Document, now: Long): Double {
        val timestamp = maxOf(0L, doc.updatedAt, doc.lastUsedAt)
        val ageDays = (now.toDouble() - timestamp).coerceAtLeast(0.0) / 86_400_000.0
        val frequency = ln(1.0 + doc.useCount.coerceIn(0, 32)) / ln(33.0)
        return 1.0 + (if (doc.core) 0.22 else 0.0) + (0.12 + 0.18 * frequency) / (1.0 + ageDays / 30.0)
    }

    private fun sample(text: String, max: Int): String = if (text.length <= max) text else
        text.take(max / 2) + " " + text.takeLast(max / 2 - 1)

    // Canonical intent dimensions help a new installation without a co-occurrence corpus.
    private val concepts = listOf(
        "build compile compilation compiling packaging assemble 构建 编译 打包",
        "test tests testing verify verification 测试 验证 自测",
        "release publish deploy deployment 发布 部署 上线 发版",
        "crash crashes crashing 闪退 崩溃",
        "error errors failed failure failures exception exceptions 异常 失败 报错 错误",
        "performance latency jank slow 卡顿 延迟 性能 耗时",
        "dependency dependencies deps 依赖",
        "debug debugging 调试 排查",
        "terminal shell 终端",
        "delete remove deletion 删除 移除",
        "search find lookup 搜索 查找 检索",
        "rollback revert undo 回滚 撤销 撤回",
        "cache caching 缓存",
        "chinese 中文 汉语",
        "login signin 登录 登陆",
        "database db 数据库",
        "package 包名 安装包",
        "compiler 编译器",
        "review inspection 审查 审阅",
    ).flatMap { group -> group.split(' ').map { it to group.substringBefore(' ') } }.toMap()
    private val ignored = setOf("the", "to", "in", "of", "on", "it", "for", "and", "is", "with", "use", "this", "that",
        "please", "how", "帮我", "一下", "一个", "使用", "请问", "这个", "什么", "如何", "怎么", "可以", "需要")

    private fun Char.isHan() = this in '\u4e00'..'\u9fff' || this in '\u3400'..'\u4dbf' || this in '\uf900'..'\ufaff'

    private val phrases = concepts.keys.filter { it.length > 2 && it.first().isHan() }.groupBy { it.first() }

    /** Keep one useful passage per message. No second corpus or durable copy of the history. */
    internal class PassageQuery(query: String) {
        private val literal = query.trim().take(200)
        private val wanted = terms(literal.lowercase(Locale.ROOT), MemoryPolicy.MAX_SEARCH_TERMS)

        fun locate(text: String, check: () -> Unit): IntRange? {
            if (literal.isBlank()) return null
            check()
            val exact = text.indexOf(literal, ignoreCase = true)
            if (exact >= 0) return exact until exact + literal.length
            if (wanted.isEmpty()) return null
            var best: IntRange? = null
            var score = 0
            // Overlap adjacent windows so intent terms either side of a boundary can vote together.
            var offset = 0
            while (offset < text.length) {
                check()
                val end = minOf(offset + 300, text.length)
                val chunk = text.substring(offset, end)
                val matches = terms(chunk.lowercase(Locale.ROOT), 320).intersect(wanted)
                if (matches.size > score) {
                    val token = matches.first()
                    val forms = aliasesByConcept[token] ?: listOf(token)
                    val found = forms.mapNotNull { form ->
                        val at = chunk.indexOf(form, ignoreCase = true)
                        if (at < 0) null else (offset + at until offset + at + form.length)
                    }.minByOrNull { it.first }
                    if (found != null) { best = found; score = matches.size }
                    if (score == wanted.size) break
                }
                if (end == text.length) break
                offset += 200
            }
            return best
        }
    }

    private val aliasesByConcept = concepts.keys.groupBy { concepts.getValue(it) }

    private fun terms(text: String, limit: Int): Set<String> {
        if (text.isEmpty()) return emptySet()
        val terms = LinkedHashSet<String>()
        var i = 0
        while (i < text.length) {
            val start = i
            val ch = text[i++]
            val term = when {
                ch.isHan() -> {
                    if (i >= text.length || !text[i].isHan()) continue
                    phrases[ch]?.firstOrNull { text.startsWith(it, start) }?.let { terms += concepts.getValue(it) }
                    text.substring(start, i + 1)
                }
                ch.isLetterOrDigit() -> {
                    while (i < text.length && text[i].isLetterOrDigit() && !text[i].isHan()) i++
                    if (text.startsWith("++", i)) i += 2 else if (text.getOrNull(i) == '#') i++
                    if (i - start !in 2..80) continue
                    text.substring(start, i)
                }
                else -> continue
            }
            if (term !in ignored) terms += concepts[term] ?: term
        }
        if (terms.size <= limit) return terms
        return (terms.take(limit / 2) + terms.toList().takeLast(limit / 2)).toSet()
    }

    private val polarity = Regex("""\b(no|not|never|avoid|disable[d]?|without|don't|mustn't)\b|不|禁|勿|切勿|避免|关闭|停用""")
    private val numbers = Regex("""\d+(?:\.\d+)*""")

    /** Review hints only; never use similarity alone as authority to mutate or drop an entry. */
    fun similar(entries: List<AgentMemory>, candidate: AgentMemory): List<AgentMemory> {
        val body = candidate.content.take(MemoryPolicy.MAX_CONTENT).trim().lowercase(Locale.ROOT)
        val expected = terms(body, 128)
        val negative = polarity.containsMatchIn(body)
        val versions = numbers.findAll(body).map { it.value }.toList()
        return entries.asSequence().take(MemoryPolicy.MAX_ENTRIES).filter {
            it.id != candidate.id && !it.pending && it.enabled && it.workspaceId == candidate.workspaceId &&
                it.category == candidate.category && MemoryPolicy.isSafe(it)
        }.mapNotNull { entry ->
            val other = entry.content.take(MemoryPolicy.MAX_CONTENT).trim().lowercase(Locale.ROOT)
            if (other == body && body.isNotEmpty()) return@mapNotNull entry to 1.0
            if (expected.size < 2 || polarity.containsMatchIn(other) != negative ||
                numbers.findAll(other).map { it.value }.toList() != versions) return@mapNotNull null
            val observed = terms(other, 128)
            val overlap = expected.count { it in observed }
            if (overlap < 2) return@mapNotNull null
            val similarity = 2.0 * overlap / (expected.size + observed.size)
            if (similarity >= 0.84) entry to similarity else null
        }.sortedByDescending { it.second }.take(3).map { it.first }.toList()
    }
}
