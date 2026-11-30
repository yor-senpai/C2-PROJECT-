package com.c2.companion.mcp

import com.c2.companion.tools.C2ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * Lightweight local-only (127.0.0.1) authenticated JSON-RPC MCP server.
 * Off by default; never binds 0.0.0.0 to avoid exposing phone control publicly.
 */
class C2McpServer(
    private val registry: C2ToolRegistry,
    private val port: Int = 8765,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    val pairingToken: String = UUID.randomUUID().toString().replace("-", "").take(16)
    @Volatile var isRunning: Boolean = false
        private set

    fun start(scope: CoroutineScope) {
        if (isRunning) return
        acceptJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val ss = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                isRunning = true
                while (isActive && !ss.isClosed) {
                    val client = ss.accept()
                    launch { handleClient(client) }
                }
            }
            isRunning = false
        }
    }

    fun stop() {
        isRunning = false
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val writer = OutputStreamWriter(s.getOutputStream())
            val requestLine = reader.readLine() ?: return
            var authHeader = ""
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Authorization:", ignoreCase = true)) {
                    authHeader = line.substringAfter(":").trim()
                } else if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            if (authHeader != "Bearer $pairingToken") {
                writeHttp(writer, 401, """{"error":"unauthorized"}""")
                return
            }
            if (!requestLine.startsWith("POST")) {
                writeHttp(writer, 200, """{"status":"ok","server":"c2-mcp","tools":${registry.specs.size}}""")
                return
            }
            val buf = CharArray(contentLength.coerceIn(0, 65536))
            var read = 0
            while (read < buf.size) {
                val n = reader.read(buf, read, buf.size - read)
                if (n <= 0) break
                read += n
            }
            val body = String(buf, 0, read)
            val responseJson = handleJsonRpc(body)
            writeHttp(writer, 200, responseJson)
        }
    }

    private suspend fun handleJsonRpc(body: String): String {
        val req = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return """{"jsonrpc":"2.0","error":{"code":-32700,"message":"Parse error"}}"""
        val id = req["id"]
        val method = req["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val params = req["params"] as? JsonObject ?: JsonObject(emptyMap())

        val result = when (method) {
            "tools/list" -> buildJsonObject {
                put("tools", buildJsonArray {
                    registry.specs.forEach { spec ->
                        add(buildJsonObject {
                            put("name", spec.name)
                            put("description", spec.description)
                        })
                    }
                })
            }
            "tools/call" -> {
                val name = params["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                val res = registry.execute(name, args, userConfirmed = false)
                buildJsonObject {
                    put("ok", res.ok)
                    put("output", res.output)
                    put("requiresUserConfirmation", res.requiresUserConfirmation)
                }
            }
            else -> buildJsonObject { put("error", "Unknown method: $method") }
        }
        return buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            put("result", result)
        }.toString()
    }

    private fun writeHttp(writer: OutputStreamWriter, code: Int, body: String) {
        val status = if (code == 200) "200 OK" else "401 Unauthorized"
        writer.write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body")
        writer.flush()
    }
}
