/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.koder

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/**
 * A minimal MCP (Model Context Protocol) server over stdio: JSON-RPC 2.0, one message per
 * line. Implemented by hand on purpose — no SDK dependency — so the whole KoDeR
 * integration (daemon pool + control API + MCP surface) can be lifted into the Kotlin
 * repository with zero new dependencies.
 *
 * Supported protocol surface: initialize, ping, tools/list, tools/call; notifications
 * are accepted and ignored. Tool handlers are supplied by the host (see the
 * `koder-mcp-server` CLI command).
 */
class KoderMcpServer(
    private val serverName: String,
    private val serverVersion: String,
    private val tools: List<McpTool>,
    /**
     * Where JSON-RPC responses go. The host normally captures the real stdout here and
     * redirects System.out elsewhere for the process lifetime, so that build output,
     * progress and logs can never pollute the protocol stream.
     */
    private val output: java.io.PrintStream = System.out,
) {

    class McpToolResult(val text: String, val isError: Boolean = false)

    /** A single MCP tool: name, description, JSON-Schema (as text) and a suspend handler. */
    class McpTool(
        val name: String,
        val description: String,
        val inputSchema: String,
        val handler: suspend (arguments: Map<String, Any?>) -> McpToolResult,
    )

    suspend fun run() {
        val input = System.`in`.bufferedReader()
        while (true) {
            val line = withContext(Dispatchers.IO) { input.readLine() } ?: break
            if (line.isBlank()) continue
            val response = try {
                handleMessage(line)
            } catch (t: Throwable) {
                respondError(null, -32603, "Internal error: $t")
            }
            if (response != null) {
                withContext(Dispatchers.IO) {
                    output.println(response)
                    output.flush()
                }
            }
        }
    }

    private suspend fun handleMessage(line: String): String? {
        val message = Json.parse(line)
        if (message !is Map<*, *>) return respondError(null, -32600, "Invalid request")
        val method = message["method"] as? String ?: return null // a response to a server request; none are sent
        val id = message["id"]
        if (method.startsWith("notifications/")) return null

        return when (method) {
            "initialize" -> respond(id) {
                put("protocolVersion", "2024-11-05")
                put("capabilities", mapOf("tools" to mapOf<String, Any?>()))
                put("serverInfo", mapOf("name" to serverName, "version" to serverVersion))
            }
            "ping" -> respond(id) { }
            "tools/list" -> respond(id) {
                put(
                    "tools",
                    tools.map { tool ->
                        mapOf(
                            "name" to tool.name,
                            "description" to tool.description,
                            "inputSchema" to Json.parse(tool.inputSchema),
                        )
                    },
                )
            }
            "tools/call" -> handleToolCall(message, id)
            else -> respondError(id, -32601, "Method not supported: $method")
        }
    }

    private suspend fun handleToolCall(message: Map<*, *>, id: Any?): String {
        val params = message["params"] as? Map<*, *> ?: return respondError(id, -32602, "Missing params")
        val name = params["name"] as? String ?: return respondError(id, -32602, "Missing tool name")
        val tool = tools.firstOrNull { it.name == name }
            ?: return respondError(id, -32602, "Unknown tool: $name")
        val rawArgs = params["arguments"]
        val arguments = if (rawArgs is Map<*, *>) rawArgs.entries.associate { it.key.toString() to it.value } else emptyMap()
        val result = try {
            tool.handler(arguments)
        } catch (t: Throwable) {
            McpToolResult("Error: $t", isError = true)
        }
        return respond(id) {
            put(
                "content",
                listOf(mapOf("type" to "text", "text" to result.text)),
            )
            put("isError", result.isError)
        }
    }

    private fun respond(id: Any?, build: MutableMap<String, Any?>.() -> Unit): String {
        val result = LinkedHashMap<String, Any?>()
        result.build()
        return Json.write(mapOf("jsonrpc" to "2.0", "id" to id, "result" to result))
    }

    private fun respondError(id: Any?, code: Int, message: String): String =
        Json.write(
            mapOf(
                "jsonrpc" to "2.0",
                "id" to id,
                "error" to mapOf("code" to code, "message" to message),
            ),
        )
}

/** A tiny HTTP client for the KoDeR REST API and any control surface. */
object KoderHttpClient {

    /** Returns the response body, or null on any transport failure (caller decides how fatal that is). */
    fun request(url: String, method: String = "GET", body: String? = null, timeoutMs: Int = 10_000): String? {
        return try {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            connection.requestMethod = method
            connection.connectTimeout = 3000
            connection.readTimeout = timeoutMs
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val response = connection.inputStream.bufferedReader().readText()
            connection.disconnect()
            response
        } catch (t: Throwable) {
            null
        }
    }

    /** URL-encodes one path segment (KoDeR function keys contain parentheses and angle brackets). */
    fun encodeSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
}
