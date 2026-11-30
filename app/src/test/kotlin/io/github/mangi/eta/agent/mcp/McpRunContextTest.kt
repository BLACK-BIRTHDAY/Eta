package io.github.mangi.eta.agent.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpRunContextTest {
    @Test
    fun enabledToolIsActiveRegardlessOfSchemaKeywords() {
        val definition = McpToolDefinition(
            name = "create_task",
            inputSchemaJson = """{"type":"object","anyOf":[]}""",
        )
        val server = McpServerSetting(
            id = "server",
            name = "Server",
            url = "https://example.com/mcp",
            tools = listOf(definition),
            enabledToolNames = setOf(definition.name),
        )

        assertEquals(listOf(definition), server.activeTools)
    }

    @Test
    fun snapshotUsesFrozenTokenAndReportsTruncatedOrUnsupportedContent() {
        val authorization = AtomicReference<String>()
        val server = localServer { exchange ->
            authorization.set(exchange.requestHeaders.getFirst("Authorization"))
            exchange.respond(
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[{"type":"resource_link","name":"Docs","uri":"https://example.com/docs"},{"type":"audio","mimeType":"audio/wav","data":"AA=="},{"type":"text","text":"${"x".repeat(70_000)}"}]}}""",
            )
        }
        try {
            val definition = McpToolDefinition(
                name = "search",
                inputSchemaJson = """{"type":"object"}""",
            )
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
                tools = listOf(definition),
                enabledToolNames = setOf(definition.name),
            )
            val executor = McpToolExecutor(
                McpRunSnapshot(
                    listOf(McpRunTool("mcp_server_search", setting, definition, "run-token"))
                )
            )

            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_search", "{}")
            )
            executor.close()
            val payload = JSONObject(result.content)

            assertEquals("Bearer run-token", authorization.get())
            assertTrue(result.sensitive)
            assertTrue(payload.getBoolean("truncated"))
            assertEquals(1, payload.getInt("omitted_items"))
            assertTrue(payload.getJSONArray("content").getString(0).contains("https://example.com/docs"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun closedExecutorDoesNotStartFirstRemoteCall() {
        val requests = AtomicInteger()
        val server = localServer { exchange ->
            requests.incrementAndGet()
            exchange.respond("""{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[]}}""")
        }
        try {
            val definition = McpToolDefinition("search", inputSchemaJson = """{"type":"object"}""")
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
            )
            val executor = McpToolExecutor(
                McpRunSnapshot(
                    listOf(McpRunTool("mcp_server_search", setting, definition, null))
                )
            )
            executor.close()

            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_search", "{}")
            )

            assertEquals("MCP_EXECUTOR_CLOSED", JSONObject(result.content).getString("code"))
            assertEquals(0, requests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun nonIdempotentToolIsNeverRetriedOnIOException() {
        val definitions = listOf(
            McpToolDefinition(
                name = "charge_generate",
                inputSchemaJson = """{"type":"object"}""",
                readOnlyHint = false,
                idempotentHint = false,
            ),
            McpToolDefinition(
                name = "unknown_side_effect",
                inputSchemaJson = """{"type":"object"}""",
            ),
        )
        val errors = listOf(
            ConnectException("Connection refused"),
            IOException("Connection reset"),
        )
        definitions.forEach { definition ->
            errors.forEach { failure ->
                val calls = AtomicInteger()
                val executor = McpToolExecutor(
                    snapshot = singleToolSnapshot(definition),
                    clientFactory = {
                        fakeClient(onCall = { _, _ ->
                            calls.incrementAndGet()
                            throw failure
                        })
                    },
                    retryDelayMs = 1L,
                )
                val result = executor.execute(
                    AgentModelClient.ToolCall("call-1", "mcp_server_tool", "{}"),
                )
                executor.close()
                val payload = JSONObject(result.content)
                assertFalse(payload.getBoolean("ok"))
                assertEquals("MCP_CALL_FAILED", payload.getString("code"))
                assertEquals(1, calls.get())
            }
        }
    }

    @Test
    fun timeoutHttpAndProtocolErrorsAreNeverRetriedEvenForReadOnlyTool() {
        val definition = McpToolDefinition(
            name = "read_only_fetch",
            inputSchemaJson = """{"type":"object"}""",
            readOnlyHint = true,
            idempotentHint = true,
        )
        val nonRetryableErrors: List<Throwable> = listOf(
            SocketTimeoutException("Read timed out"),
            InterruptedIOException("timeout"),
            McpHttpStatusException(502, "Bad Gateway"),
            McpHttpStatusException(503, "Service Unavailable"),
            McpHttpStatusException(504, "Gateway Timeout"),
            McpJsonRpcException(-32000, "Server busy"),
            McpProtocolCompatibilityException(IOException("legacy mismatch")),
        )
        nonRetryableErrors.forEach { failure ->
            val calls = AtomicInteger()
            val executor = McpToolExecutor(
                snapshot = singleToolSnapshot(definition),
                clientFactory = {
                    fakeClient(onCall = { _, _ ->
                        calls.incrementAndGet()
                        throw failure
                    })
                },
                retryDelayMs = 1L,
            )
            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_tool", "{}"),
            )
            executor.close()
            val payload = JSONObject(result.content)
            assertFalse(payload.getBoolean("ok"))
            assertEquals("MCP_CALL_FAILED", payload.getString("code"))
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun readOnlyOrIdempotentToolRetriesOnceOnConnectException() {
        val definitions = listOf(
            McpToolDefinition(
                name = "read_only_tool",
                inputSchemaJson = """{"type":"object"}""",
                readOnlyHint = true,
                idempotentHint = false,
            ),
            McpToolDefinition(
                name = "idempotent_tool",
                inputSchemaJson = """{"type":"object"}""",
                readOnlyHint = false,
                idempotentHint = true,
            ),
        )
        definitions.forEach { definition ->
            val calls = AtomicInteger()
            val closedClients = AtomicInteger()
            val executor = McpToolExecutor(
                snapshot = singleToolSnapshot(definition),
                clientFactory = {
                    fakeClient(
                        onCall = { _, _ ->
                            if (calls.incrementAndGet() == 1) {
                                throw ConnectException("Connection refused")
                            }
                            JSONObject("""{"resultType":"complete","content":[{"type":"text","text":"recovered"}]}""")
                        },
                        onClose = { closedClients.incrementAndGet() },
                    )
                },
                retryDelayMs = 1L,
            )
            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_tool", "{}"),
            )
            executor.close()
            val payload = JSONObject(result.content)
            assertTrue(payload.getBoolean("ok"))
            assertEquals("recovered", payload.getJSONArray("content").getString(0))
            assertEquals(2, calls.get())
            assertEquals(2, closedClients.get())
        }

        // 持续失败时最多重试 1 次（总计 2 次调用）
        val persistentCalls = AtomicInteger()
        val persistentExecutor = McpToolExecutor(
            snapshot = singleToolSnapshot(definitions.first()),
            clientFactory = {
                fakeClient(onCall = { _, _ ->
                    persistentCalls.incrementAndGet()
                    throw ConnectException("still down")
                })
            },
            retryDelayMs = 1L,
        )
        val failed = persistentExecutor.execute(
            AgentModelClient.ToolCall("call-1", "mcp_server_tool", "{}"),
        )
        persistentExecutor.close()
        assertEquals("MCP_CALL_FAILED", JSONObject(failed.content).getString("code"))
        assertEquals(2, persistentCalls.get())
    }

    @Test
    fun closedExecutorExitsImmediatelyWithoutRetrySleep() {
        val definition = McpToolDefinition(
            name = "read_only_tool",
            inputSchemaJson = """{"type":"object"}""",
            readOnlyHint = true,
        )
        val calls = AtomicInteger()
        val executorRef = AtomicReference<McpToolExecutor>()
        val executor = McpToolExecutor(
            snapshot = singleToolSnapshot(definition),
            clientFactory = {
                fakeClient(onCall = { _, _ ->
                    calls.incrementAndGet()
                    executorRef.get().close()
                    throw ConnectException("aborted by close")
                })
            },
        )
        executorRef.set(executor)

        val startedAt = System.nanoTime()
        val result = executor.execute(
            AgentModelClient.ToolCall("call-1", "mcp_server_tool", "{}"),
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertEquals(1, calls.get())
        assertEquals("MCP_EXECUTOR_CLOSED", JSONObject(result.content).getString("code"))
        assertTrue("Expected fast exit without 1500ms sleep, took ${elapsedMs}ms", elapsedMs < 500L)
    }

    private fun singleToolSnapshot(definition: McpToolDefinition): McpRunSnapshot {
        val setting = McpServerSetting(
            id = "server",
            name = "Server",
            url = "http://127.0.0.1:1/mcp",
            lastProtocolVersion = McpProtocolMode.LATEST,
            tools = listOf(definition),
            enabledToolNames = setOf(definition.name),
        )
        return McpRunSnapshot(
            listOf(McpRunTool("mcp_server_tool", setting, definition, null)),
        )
    }

    private fun fakeClient(
        onCall: (McpToolDefinition, JSONObject) -> JSONObject,
        onClose: () -> Unit = {},
    ): McpClient = object : McpClient {
        override fun discoverTools(): McpClient.Discovery =
            McpClient.Discovery(McpProtocolMode.LATEST, emptyList(), null)

        override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject =
            onCall(tool, arguments)

        override fun close() {
            onClose()
        }
    }

    private fun localServer(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp", handler)
            start()
        }

    private fun HttpServer.url(): String = "http://127.0.0.1:${address.port}/mcp"

    private fun HttpExchange.respond(body: String) {
        responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
