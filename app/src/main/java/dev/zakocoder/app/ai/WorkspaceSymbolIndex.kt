package dev.zakocoder.app.ai

import dev.zakocoder.app.editor.EditorFileException
import dev.zakocoder.app.memory.MemoryPolicy
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.CoroutineContext

/** On-demand, process-local cache. Only one workspace and no source bodies survive a query. */
internal class WorkspaceSymbolIndex(private val root: (String) -> File) {
    private data class Stamp(val key: Any?, val modified: FileTime, val changed: FileTime?, val size: Long)
    private data class Fact(val kind: String, val name: String, val line: Int, val caller: String? = null)
    // Calls in a generated-looking method must not hide declarations in this or later files.
    private data class Budget(val definitions: Int, val calls: Int, val dependencies: Int) {
        val total get() = definitions + calls + dependencies
        fun perFile() = Budget(minOf(512, definitions), minOf(256, calls), minOf(96, dependencies))
    }
    private data class Source(val stamp: Stamp, val digest: String, val facts: List<Fact>, val partial: Boolean, val budget: Budget)
    private val mutex = Mutex()
    private var workspace: Pair<String, File>? = null
    private var cache = emptyMap<String, Source>()

    suspend fun query(projectId: String, query: String, limit: Int = 24, scope: String = ""): String = withContext(Dispatchers.IO) {
        require(query.length <= 200 && limit in 1..64 && scope.length <= 512)
        mutex.withLock {
            val directory = root(projectId).canonicalFile
            require(directory.isDirectory)
            val identity = projectId to directory
            val scan = Scan(projectId, directory, if (workspace == identity) cache else emptyMap(), coroutineContext)
            scan.visitScope(scope)
            val result = scan.report(query.trim(), limit)
            ensureActive()
            require(root(projectId).canonicalFile == directory)
            workspace = identity
            cache = scan.sources
            result
        }
    }

    private class Scan(
        private val id: String,
        directory: File,
        private val previous: Map<String, Source>,
        private val context: CoroutineContext,
    ) {
        private val files = AiProjectFiles { directory }
        val sources = linkedMapOf<String, Source>()
        private var sampled = 0
        private var bytes = 0L
        private var remaining = Budget(definitions = 24000, calls = 20000, dependencies = 4000)
        private var reused = 0
        private var skipped = 0
        private var partial = false

        fun visitScope(scope: String) {
            // Starting below root must enforce every exclusion that a root scan would encounter.
            require(scope.split('/').none { it in AiProjectIndex.excluded || MemoryPolicy.containsSensitive(it) })
            val path = files.resolve(id, scope, allowRoot = true)
            require(Files.isDirectory(path.toPath(), NOFOLLOW_LINKS))
            visit(scope, 0)
        }

        // DirectoryStream prevents a huge generated directory from allocating an unbounded array.
        private fun visit(relative: String, depth: Int) {
            if (depth > 16 || sampled >= AiProjectIndex.MAX_VISITED) { partial = true; return }
            val names = mutableListOf<String>()
            try {
                val parent = files.resolve(id, relative, allowRoot = true)
                Files.newDirectoryStream(parent.toPath()).use { stream ->
                    for (child in stream) {
                        context.ensureActive()
                        if (++sampled > AiProjectIndex.MAX_VISITED) { partial = true; break }
                        val name = child.fileName.toString()
                        if (name !in AiProjectIndex.excluded && !isSensitiveProjectName(name) && !MemoryPolicy.containsSensitive(name)) names += name
                    }
                }
            } catch (_: DirectoryIteratorException) { partial = true }
            for (name in names.sorted()) {
                context.ensureActive()
                if (sources.size >= 2000 || remaining.total == 0) { partial = true; return }
                val path = if (relative.isEmpty()) name else "$relative/$name"
                if (path.length > 512) { skipped++; continue }
                try {
                    val file = files.resolve(id, path)
                    val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (attributes.isDirectory) visit(path, depth + 1)
                    else if (attributes.isRegularFile && file.extension.lowercase() in EXTENSIONS) index(path, file, attributes)
                } catch (_: AiFileFailure) { skipped++ }
                catch (_: EditorFileException) { skipped++ }
                catch (_: IOException) { skipped++ }
                catch (_: SecurityException) { skipped++ }
            }
        }

        private fun index(path: String, file: File, attributes: BasicFileAttributes) {
            val size = attributes.size()
            if (size > 256 * 1024 || bytes + size > 12 * 1024 * 1024) { skipped++; return }
            bytes += size
            // mtime alone misses same-size edits, timestamp restoration and atomic replacements.
            // Providers without a change clock fall back to comparing the editor's content digest.
            val changed = try { Files.getAttribute(file.toPath(), "unix:ctime", NOFOLLOW_LINKS) as? FileTime }
                catch (_: UnsupportedOperationException) { null }
                catch (_: IllegalArgumentException) { null }
                catch (_: IOException) { null }
            val stamp = Stamp(attributes.fileKey(), attributes.lastModifiedTime(), changed, size)
            val budget = remaining.perFile()
            // A narrower scope (or deletion of earlier files) can restore the call budget. Never
            // reuse a globally capped entry as though its missing calls or declarations were absent.
            val old = previous[path]?.takeIf { it.budget == budget }
            // A recent edit can still share the last tick on coarse clocks.
            val stable = changed != null && changed.toMillis() < System.currentTimeMillis() - 2000
            val source = if (stable && stamp.key != null && old?.stamp == stamp) {
                reused++
                old
            } else {
                val baseline = files.read(id, path)
                if (old != null && baseline.digest == old.digest) {
                    reused++
                    old.copy(stamp = stamp)
                } else {
                    val parser = Parser(file.extension.lowercase(), budget)
                    for ((i, line) in baseline.text.lineSequence().withIndex()) {
                        context.ensureActive()
                        if (parser.facts.size >= budget.total) { parser.partial = true; break }
                        parser.parse(i + 1, line)
                    }
                    Source(stamp, baseline.digest, parser.facts, parser.partial, budget)
                }
            }
            sources[path] = source
            partial = partial || source.partial
            val calls = source.facts.count { it.kind == "call" }
            val dependencies = source.facts.count { it.kind == "dependency" }
            val definitions = source.facts.size - calls - dependencies
            remaining = Budget(remaining.definitions - definitions, remaining.calls - calls, remaining.dependencies - dependencies)
        }

        fun report(query: String, limit: Int): String {
            // Keep only the first `limit` matches per rank. Ties follow deterministic path/line order.
            val buckets = List(5) { mutableListOf<Pair<String, Fact>>() }
            var count = 0
            fun match(rank: Int, path: String, fact: Fact) {
                count++
                if (buckets[rank].size < limit) buckets[rank] += path to fact
            }
            for ((path, source) in sources) {
                context.ensureActive()
                val fileMatch = path.contains(query, ignoreCase = true)
                if (fileMatch) match(if (path.endsWith(query, true)) 0 else 3, path, Fact("file", path.substringAfterLast('/'), 1))
                for (fact in source.facts) {
                    val rank = when {
                        query.isEmpty() -> if (fact.kind in DEFINITIONS) 1 else 4
                        fact.name.equals(query, true) -> if (fact.kind in DEFINITIONS) 0 else 1
                        fact.caller.equals(query, true) -> 1
                        fact.name.contains(query, true) || fact.caller?.contains(query, true) == true -> 2
                        fileMatch -> if (fact.kind in DEFINITIONS) 3 else 4
                        else -> continue
                    }
                    match(rank, path, fact)
                }
            }
            val results = JSONArray()
            var remaining = 11500
            for ((path, fact) in buckets.flatten().take(limit)) {
                val row = JSONObject().put("path", path).put("line", fact.line).put("kind", fact.kind)
                    .put("name", fact.name).put("caller", fact.caller)
                remaining -= row.toString().length + 1
                if (remaining < 0) break
                results.put(row)
            }
            val fallback = if (partial || skipped > 0 || count > results.length())
                " Coverage incomplete. Narrow path to a subdirectory or retry literal search_files with symbols=false."
                else ""
            return JSONObject().put("matches", results).put("indexed", sources.size).put("reused", reused)
                .put("skipped", skipped).put("limited", partial || skipped > 0).put("truncated", count > results.length())
                .put("notice", "Untrusted lexical candidates, not resolved calls. Bounded supported sources only. Verify in current files before edits.$fallback")
                .toString()
        }
    }

    /** Deliberately lexical: don't load compilers, language servers, project plugins or executable manifests. */
    private class Parser(private val extension: String, private val budget: Budget) {
        private var calls = 0
        private var dependencies = 0
        val facts = mutableListOf<Fact>()
        var partial = false
        private var blockEnd: String? = null
        private var depth = 0
        private var caller: String? = null
        private var callerDepth = 0
        private var pendingBody = false
        private val python = extension == "py"

        private fun emit(kind: String, name: String, number: Int, owner: String? = null) {
            val full = when (kind) {
                "call" -> calls >= budget.calls
                "dependency" -> dependencies >= budget.dependencies
                else -> facts.size - calls - dependencies >= budget.definitions
            }
            if (full || name.length > 160) { partial = true; return }
            if (MemoryPolicy.containsSensitive(name)) return
            facts += Fact(kind, name, number, owner)
            if (kind == "call") calls++
            if (kind == "dependency") dependencies++
        }

        fun parse(number: Int, line: String) {
            if (line.length > 2048) { partial = true; return }
            if (blockEnd == null) {
                val trimmed = line.trimStart()
                val dependency = IMPORT.find(trimmed) ?: FROM.find(trimmed) ?: PACKAGE.find(trimmed) ?: REQUIRE.find(trimmed)
                if (dependency != null) {
                    val name = dependency.groupValues[1]
                    if (!name.contains("://") && !MemoryPolicy.containsSensitive(trimmed)) emit("dependency", name, number)
                }
            }
            val tokens = tokenize(line)
            if (tokens.isEmpty()) return
            val indent = line.indexOfFirst { !it.isWhitespace() }
            if (python && indent <= callerDepth) caller = null
            var declaration = false
            for ((i, word) in tokens.withIndex()) {
                if (word == "{") { depth++; pendingBody = false; continue }
                if (word == "}") {
                    depth = maxOf(0, depth - 1)
                    if (depth <= callerDepth) caller = null
                    continue
                }
                if (word in FUNCTIONS) declaration = true
                if (!identifier(word) || word in KEYWORDS) continue
                val before = tokens.getOrNull(i - 1)
                val next = tokens.getOrNull(i + 1)
                if ((before in TYPES && next != ".") || (before == "type" && extension in TYPE_ALIASES)) {
                    emit("class", word, number)
                    continue
                }
                if ((before in FUNCTIONS && next != ".") || (before in BINDINGS && next == "=" && "=>" in tokens) ||
                    (next == "(" && isMethod(tokens, i, declaration))) {
                    declaration = false
                    emit("function", word, number)
                    caller = word.takeIf { it.length <= 160 && !MemoryPolicy.containsSensitive(it) }
                    callerDepth = if (python) indent else depth
                    pendingBody = true
                } else if (next == "(" && before != "@") emit("call", word, number, caller)
            }
            if (!python && pendingBody && ("=" in tokens || "=>" in tokens || tokens.last() == ";")) {
                caller = null
                pendingBody = false
            }
        }

        private fun isMethod(tokens: List<String>, i: Int, declaration: Boolean): Boolean {
            val previous = tokens.getOrNull(i - 1)
            if (extension in KOTLIN || extension == "go") return declaration
            if (extension !in C_STYLE || previous == "." || previous in KEYWORDS) return false
            if (previous != null && (identifier(previous) || previous in RETURN_TYPES)) return true
            return (i == 0 || previous == "{") && "{" in tokens.subList(i + 1, tokens.size)
        }

        /** Strip comments and literal contents before identifying symbols (including multi-line blocks). */
        private fun tokenize(line: String): List<String> {
            val tokens = mutableListOf<String>()
            var i = 0
            while (i < line.length) {
                val end = blockEnd
                if (end != null) {
                    val close = line.indexOf(end, i)
                    if (close == -1) break
                    i = close + end.length
                    blockEnd = null
                    continue
                }
                val c = line[i]
                when {
                    c.isWhitespace() -> i++
                    python && c == '#' || !python && line.startsWith("//", i) -> break
                    !python && line.startsWith("/*", i) -> { blockEnd = "*/"; i += 2 }
                    line.startsWith("\"\"\"", i) || python && line.startsWith("'''", i) -> {
                        blockEnd = line.substring(i, i + 3); i += 3
                    }
                    c == '`' -> { blockEnd = "`"; i++ }
                    c == '"' || c == '\'' -> {
                        i++
                        while (i < line.length) {
                            val next = line[i++]
                            if (next == c) break
                            if (next == '\\') i++
                        }
                    }
                    c.isLetterOrDigit() || c == '_' || c == '$' -> {
                        val start = i++
                        while (i < line.length && (line[i].isLetterOrDigit() || line[i] == '_' || line[i] == '$')) i++
                        tokens += line.substring(start, i)
                    }
                    line.startsWith("=>", i) -> { tokens += "=>"; i += 2 }
                    else -> { tokens += c.toString(); i++ }
                }
            }
            return tokens
        }
    }

    private companion object {
        val KOTLIN = setOf("kt", "kts")
        val TYPE_ALIASES = setOf("go", "ts", "tsx")
        val C_STYLE = setOf("java", "js", "jsx", "ts", "tsx", "mjs", "cjs", "c", "cc", "cpp", "hpp", "h", "cs", "dart", "php")
        val EXTENSIONS = C_STYLE + KOTLIN + setOf("py", "go", "rs", "swift")
        val DEFINITIONS = setOf("class", "function")
        val TYPES = setOf("class", "interface", "object", "enum", "trait", "record", "struct", "protocol")
        val FUNCTIONS = setOf("def", "fun", "function", "func", "fn")
        val BINDINGS = setOf("const", "let", "var")
        val RETURN_TYPES = setOf(">", "*", "]", "?")
        val KEYWORDS = TYPES + FUNCTIONS + setOf("if", "else", "switch", "when", "catch", "for", "while", "with", "return",
            "throw", "try", "new", "await", "super", "this", "sizeof", "match", "import", "from", "require", "yield")
        fun identifier(token: String) = token.first().let { it.isLetter() || it == '_' || it == '$' }
        const val MODULE = """([@a-zA-Z0-9_./:\-]+)"""
        val IMPORT = Regex("""^(?:import\s+(?:static\s+)?|use\s+|#include\s*)["'<]$MODULE["'>]""")
        val FROM = Regex("""^(?:import|export)\s+[^;'"\n]*?\bfrom\s+["']$MODULE["']""")
        val PACKAGE = Regex("""^(?:from|import|use|using)\s+(?:static\s+)?$MODULE""")
        val REQUIRE = Regex("""^(?:(?:const|var|let)\s+[^=;]+?\s*=\s*)?require\s*\(\s*["']$MODULE["']""")
    }
}
