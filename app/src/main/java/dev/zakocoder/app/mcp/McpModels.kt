package dev.zakocoder.app.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

enum class McpTransport { StreamableHttp, Sse }

data class McpServer(
    val id: String = UUID.randomUUID().toString(), val name: String,
    val transport: McpTransport, val url: String = "",
    val headers: Map<String, String> = emptyMap(), val enabled: Boolean = false,
) {
    override fun toString() = "McpServer(id=$id, transport=$transport, enabled=$enabled, configuration=<redacted>)"
}

data class McpState(
    val servers: List<McpServer> = emptyList(), val loading: Boolean = true,
    val busy: Boolean = false, val running: Boolean = false, val error: String = "", val probeResult: String = "", val probeServerId: String = "", val probeProjectId: String = "",
    /** Transient connection checks, never persisted as configuration or permission. */
    val connections: Map<String, McpConnection> = emptyMap(),
)

enum class McpConnectionStatus { Checking, Ready, Failed }
data class McpConnection(val status: McpConnectionStatus, val detail: String = "", val manual: Boolean = false)

enum class McpProblem { InvalidConfig, Storage, Disabled, Unavailable, Protocol, Limit, Timeout, Closed }
class McpException(val problem: McpProblem, val reason: McpFailureReason? = null, val httpStatus: Int? = null) :
    Exception("MCP ${problem.name}${reason?.let { ":${it.name}" }.orEmpty()}")

/** Imports a server object or an application-style mcpServers map. Neither grants approval or enablement. */
object McpConfigParser {
    private const val MAX_CONFIG = 512 * 1024
    const val DEFAULT_IMPORT_NAME = "Imported MCP"

    /** singleName overrides only an unwrapped server's name; wrapped names are never rewritten. */
    fun parse(source: String, singleName: String = ""): List<McpServer> = guarded {
        checkConfig(source.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG, McpFailureReason.ConfigSize)
        McpJson.check(source)
        val root = guarded(McpFailureReason.ConfigShape) { JSONObject(source) }
        if (root.has("mcpServers")) {
            checkConfig(root.keys().asSequence().toSet() == setOf("mcpServers"), McpFailureReason.ConfigShape)
            val servers = root.get("mcpServers") as? JSONObject ?: throw McpException(McpProblem.InvalidConfig, McpFailureReason.ConfigShape)
            checkConfig(servers.length() in 1..32, McpFailureReason.ServerCount)
            servers.keys().asSequence().map { name ->
                val entry = servers.get(name) as? JSONObject ?: throw McpException(McpProblem.InvalidConfig, McpFailureReason.ConfigShape)
                server(entry, name)
            }.toList()
        } else {
            val name = singleName.trim().ifEmpty { optional(root, "name").ifBlank { DEFAULT_IMPORT_NAME } }
            listOf(server(root, name, single = true))
        }
    }
    private fun server(entry: JSONObject, name: String, single: Boolean = false): McpServer {
        val allowed = setOf("type", "transport", "url", "headers", "enabled", "disabled", "autoApprove") +
            if (single) setOf("name") else emptySet()
        checkConfig(entry.keys().asSequence().all { it in allowed }, McpFailureReason.UnknownField)
        // Validate even an overridden JSON name rather than accepting malformed configuration.
        if (entry.has("name")) optional(entry, "name")
        for (flag in listOf("enabled", "disabled")) if (entry.has(flag)) require(entry.get(flag) is Boolean)
        if (entry.has("autoApprove")) strings(entry.get("autoApprove"), 128)
        val type = optional(entry, "type")
        val declared = optional(entry, "transport")
        checkConfig(type.isEmpty() || declared.isEmpty() || type == declared, McpFailureReason.Transport)
        val transport = when ((type.ifEmpty { declared }).lowercase()) {
            "http", "streamable_http", "streamable-http", "streamablehttp" -> McpTransport.StreamableHttp
            "sse" -> McpTransport.Sse
            "" -> if (optional(entry, "url").isNotBlank()) McpTransport.StreamableHttp else throw McpException(McpProblem.InvalidConfig, McpFailureReason.Transport)
            else -> throw McpException(McpProblem.InvalidConfig, McpFailureReason.Transport)
        }
        return McpServer(name = name, transport = transport, url = optional(entry, "url"),
            headers = if (entry.has("headers")) stringMap(entry.get("headers")) else emptyMap()).also(::validate)
    }
    internal fun validate(server: McpServer) = guarded {
        require(server.id.length in 1..80 && server.id.all { it.isLetterOrDigit() || it in "-_" })
        require(server.name.isNotBlank() && server.name.length <= 100 && server.name.none(Char::isISOControl))
        require(server.headers.size <= 64)
        val reserved = setOf("host", "content-length", "content-type", "accept", "connection", "mcp-session-id", "mcp-protocol-version", "origin")
        val normalizedHeaders = server.headers.keys.map(String::lowercase)
        checkConfig(server.headers.all { (key, value) -> key.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) && key.lowercase() !in reserved && value.length <= 8192 && value.none { it == '\r' || it == '\n' || it == '\u0000' } }, McpFailureReason.Headers)
        checkConfig(normalizedHeaders.distinct().size == server.headers.size, McpFailureReason.Headers)
        // Proxy credentials belong to the application proxy, never to the MCP origin request.
        checkConfig("proxy-authorization" !in normalizedHeaders, McpFailureReason.Headers)
        // Plaintext HTTP stays supported for self-hosted LAN/loopback bridges; see the MCP docs.
        // Credentials are still confined to the configured origin by the session's sameOrigin check.
        endpoint(server.url)
    }

    fun endpoint(value: String, allowQuery: Boolean = false): URI = guarded(McpFailureReason.Url) {
        require(value.length in 1..2048 && value.none(Char::isISOControl))
        val uri = URI(value)
        checkConfig(uri.userInfo == null && (allowQuery || uri.query == null) && uri.fragment == null, McpFailureReason.UrlSecrets)
        require(!uri.host.isNullOrBlank())
        require(uri.port == -1 || uri.port in 1..65535)
        checkConfig(uri.scheme in setOf("https", "http"), McpFailureReason.Url)
        uri
    }
    internal fun sameOrigin(first: String, second: String): Boolean {
        val a = endpoint(first); val b = endpoint(second, allowQuery = true)
        fun port(uri: URI) = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80
        return a.scheme == b.scheme && a.host.equals(b.host, true) && port(a) == port(b)
    }
    private fun optional(json: JSONObject, field: String): String = if (json.has(field)) json.get(field) as? String ?: error("string") else ""
    private fun strings(value: Any, max: Int): List<String> {
        val values = value as? JSONArray ?: error("array")
        require(values.length() <= max)
        return (0 until values.length()).map { values.get(it) as? String ?: error("string") }
    }
    private fun stringMap(value: Any): Map<String, String> {
        val fields = value as? JSONObject ?: throw McpException(McpProblem.InvalidConfig, McpFailureReason.ConfigShape)
        require(fields.length() <= 64)
        return fields.keys().asSequence().associateWith { fields.get(it) as? String ?: error("string") }
    }
    private fun checkConfig(condition: Boolean, reason: McpFailureReason) {
        if (!condition) throw McpException(McpProblem.InvalidConfig, reason)
    }
    private inline fun <T> guarded(reason: McpFailureReason = McpFailureReason.Fields, block: () -> T): T = try { block() }
        catch (failure: McpException) { throw failure }
        catch (_: Exception) { throw McpException(McpProblem.InvalidConfig, reason) }
}
