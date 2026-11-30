package com.c2.companion.mcp

import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.model.RiskLevel
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tools.C2ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Lightweight localhost-only (`127.0.0.1:8765`) bearer-authenticated JSON-RPC MCP endpoint.
 * Zero Ktor/WebRTC overhead for 2 GB RAM devices.
 */
class C2McpServer(
    private val store: C2EncryptedStore,
    private val toolRegistry: C2ToolRegistry,
    private val skillRepo: C2SkillRepository? = null,
    private val port: Int = 8765,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var scope: CoroutineScope? = null
    private var serverJob: Job? = null
    private var serverSocket: ServerSocket? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start(): Boolean {
        if (isRunning) return true
        return runCatching {
            val socket = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = newScope
            isRunning = true
            serverJob = newScope.launch {
                while (isActive && isRunning) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    launch { handleClient(client) }
                }
            }
            true
        }.getOrElse {
            stop()
            false
        }
    }

    fun stop() {
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        serverJob?.cancel()
        serverJob = null
        scope?.cancel()
        scope = null
    }

    private suspend fun handleClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(sock.getInputStream())
            val rawRequest = readHttpRequest(input) ?: return
            val expectedToken = store.getMcpToken()

            if (!isAuthorized(rawRequest.authHeader, expectedToken)) {
                writeHttp(sock, 401, """{"error":"Unauthorized"}""")
                return
            }

            if (rawRequest.method == "GET") {
                writeHttp(sock, 200, """{"status":"ok","server":"c2-mcp","version":"2.0.0"}""")
                return
            }

            val respJson = dispatchJsonRpc(rawRequest.body)
            writeHttp(sock, 200, respJson)
        }
    }

    internal suspend fun dispatchJsonRpc(bodyText: String): String {
        val reqObj = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull()
            ?: return jsonRpcError(null, -32700, "Parse error")
        val id = reqObj["id"] ?: JsonPrimitive(0)
        val method = reqObj["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val params = reqObj["params"] as? JsonObject ?: JsonObject(emptyMap())

        val resultObj: JsonObject = when (method) {
            "initialize" -> buildJsonObject {
                put("protocolVersion", "2024-11-05")
                put("serverInfo", buildJsonObject {
                    put("name", "c2-companion-local")
                    put("version", "2.0.0")
                })
                put("capabilities", buildJsonObject {
                    put("tools", buildJsonObject { put("listChanged", false) })
                    put("prompts", buildJsonObject { put("listChanged", false) })
                    put("resources", buildJsonObject { put("listChanged", false) })
                })
            }
            "tools/list" -> buildJsonObject {
                put("tools", toolRegistry.mcpToolsJson())
            }
            "prompts/list" -> buildJsonObject {
                put("prompts", buildJsonArray {
                    skillRepo?.getSkills()?.filter { it.enabled }?.forEach { skill ->
                        add(buildJsonObject {
                            put("name", skill.name)
                            put("description", skill.instruction.take(180))
                        })
                    }
                })
            }
            "resources/list" -> buildJsonObject {
                put("resources", buildJsonArray {
                    add(buildJsonObject {
                        put("uri", "c2://device/status")
                        put("name", "C2 Device Status")
                        put("mimeType", "text/plain")
                    })
                })
            }
            "tools/call" -> {
                val toolName = params["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                val risk = toolRegistry.riskFor(toolName, args)
                if (risk == RiskLevel.HIGH && !store.getAllowHeadlessHighRiskMcp()) {
                    buildJsonObject {
                        put("isError", true)
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", "Blocked: '$toolName' is HIGH-risk and unattended MCP high-risk execution is disabled in C2 Settings.")
                            })
                        })
                    }
                } else {
                    val outcome = toolRegistry.execute(toolName, args)
                    buildJsonObject {
                        put("isError", !outcome.ok)
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", outcome.summary)
                            })
                        })
                    }
                }
            }
            else -> return jsonRpcError(id, -32601, "Method not found: $method")
        }

        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", resultObj)
        }.toString()
    }

    private data class HttpRequest(
        val method: String,
        val authHeader: String?,
        val body: String,
    )

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var prev = 0
        var sep = 0
        var total = 0
        while (total < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            headerBuf.write(b)
            total++
            if ((prev == '\r'.code && b == '\n'.code) || (b == '\n'.code)) {
                sep++
                if ((headerBuf.size() >= 4 && String(headerBuf.toByteArray(), StandardCharsets.UTF_8).endsWith("\r\n\r\n")) ||
                    String(headerBuf.toByteArray(), StandardCharsets.UTF_8).endsWith("\n\n")
                ) {
                    break
                }
            } else {
                sep = 0
            }
            prev = b
        }

        val headerStr = String(headerBuf.toByteArray(), StandardCharsets.UTF_8)
        val lines = headerStr.split(Regex("\r?\n"))
        val requestLine = lines.firstOrNull().orEmpty()
        val method = requestLine.substringBefore(' ').uppercase()
        var contentLength = 0
        var authHeader: String? = null
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase()
                val v = line.substring(colon + 1).trim()
                when (k) {
                    "content-length" -> contentLength = v.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
                    "authorization" -> authHeader = v
                }
            }
        }
        val bodyBytes = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(bodyBytes, offset, contentLength - offset)
            if (read <= 0) break
            offset += read
        }
        return HttpRequest(method, authHeader, String(bodyBytes, 0, offset, StandardCharsets.UTF_8))
    }

    private fun writeHttp(sock: Socket, status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 $status OK\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        sock.getOutputStream().apply {
            write(headers.toByteArray(StandardCharsets.UTF_8))
            write(bytes)
            flush()
        }
    }

    companion object {
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 256 * 1024

        fun isAuthorized(authHeader: String?, expectedToken: String): Boolean {
            if (authHeader.isNullOrBlank() || expectedToken.isBlank()) return false
            val prefix = "Bearer "
            if (!authHeader.startsWith(prefix, ignoreCase = true)) return false
            val provided = authHeader.substring(prefix.length).trim()
            return MessageDigest.isEqual(
                provided.toByteArray(StandardCharsets.UTF_8),
                expectedToken.toByteArray(StandardCharsets.UTF_8),
            )
        }

        private fun jsonRpcError(id: kotlinx.serialization.json.JsonElement?, code: Int, msg: String): String {
            return buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id ?: JsonPrimitive(0))
                put("error", buildJsonObject {
                    put("code", code)
                    put("message", msg)
                })
            }.toString()
        }
    }
}
