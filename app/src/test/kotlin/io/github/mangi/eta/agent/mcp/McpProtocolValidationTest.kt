package io.github.mangi.eta.agent.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpProtocolValidationTest {
    @Test
    fun modernDiscoveryUsesStatelessEnvelopeAndRoutingHeaders() {
        val requestBody = AtomicReference<String>()
        val methodHeader = AtomicReference<String>()
        val server = localServer { exchange ->
            requestBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
            methodHeader.set(exchange.requestHeaders.getFirst("Mcp-Method"))
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","ttlMs":30000,"tools":[{"name":"search","inputSchema":{"type":"object"}}]}}""",
            )
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(McpProtocolMode.LATEST, discovery.protocolVersion)
            assertEquals(30_000L, discovery.cacheTtlMs)
            assertEquals(listOf("search"), discovery.tools.map { it.name })
            assertEquals("tools/list", methodHeader.get())
            val body = JSONObject(requestBody.get())
            assertEquals("tools/list", body.getString("method"))
            assertEquals(
                McpProtocolMode.LATEST,
                body.getJSONObject("params").getJSONObject("_meta")
                    .getString("io.modelcontextprotocol/protocolVersion"),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun autoModeFallsBackToLegacySessionHandshake() {
        val requestIndex = AtomicInteger()
        val requestBodies = CopyOnWriteArrayList<String>()
        val deleteReceived = CountDownLatch(1)
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                deleteReceived.countDown()
                exchange.respond(200, "")
                return@localServer
            }
            requestBodies += exchange.requestBody.bufferedReader().use { it.readText() }
            when (requestIndex.getAndIncrement()) {
                0 -> exchange.respond(400, "bad protocol")
                1 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":2,"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                    mapOf("Mcp-Session-Id" to "session-1"),
                )
                2 -> exchange.respond(202, "")
                3 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"}}]}}""",
                )
                else -> exchange.respond(200, "")
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(McpProtocolMode.LEGACY, discovery.protocolVersion)
            assertEquals(listOf("legacy"), discovery.tools.map { it.name })
            assertEquals(null, discovery.cacheTtlMs)
            assertEquals(4, requestIndex.get())
            assertNull(JSONObject(requestBodies[1]).getJSONObject("params").optJSONObject("_meta"))
            assertNull(JSONObject(requestBodies[3]).getJSONObject("params").optJSONObject("_meta"))
            check(deleteReceived.await(2, TimeUnit.SECONDS)) { "legacy session was not released" }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun autoModeFallsBackWhenModernToolListReturnsLegacyResultShape() {
        val requestIndex = AtomicInteger()
        val methods = CopyOnWriteArrayList<String>()
        val versions = CopyOnWriteArrayList<String>()
        val server = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            methods += body.getString("method")
            versions += exchange.requestHeaders.getFirst("MCP-Protocol-Version")
            when (requestIndex.getAndIncrement()) {
                0 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"ignored-modern","inputSchema":{"type":"object"}}]}}""",
                )
                1 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":2,"result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                )
                2 -> exchange.respond(202, "")
                3 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"}}]}}""",
                )
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals("2024-11-05", discovery.protocolVersion)
            assertEquals(listOf("legacy"), discovery.tools.map { it.name })
            assertEquals(
                listOf("tools/list", "initialize", "notifications/initialized", "tools/list"),
                methods,
            )
            assertEquals(
                listOf(
                    McpProtocolMode.LATEST,
                    McpProtocolMode.LEGACY,
                    "2024-11-05",
                    "2024-11-05",
                ),
                versions,
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun legacyHandshakeUsesOlderVersionSelectedByServer() {
        val requestIndex = AtomicInteger()
        val subsequentVersions = CopyOnWriteArrayList<String>()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (requestIndex.getAndIncrement()) {
                0 -> exchange.respond(400, "legacy")
                1 -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                    mapOf("Mcp-Session-Id" to "session-1"),
                )
                2 -> {
                    subsequentVersions += exchange.requestHeaders.getFirst("MCP-Protocol-Version")
                    exchange.respond(202, "")
                }
                3 -> {
                    subsequentVersions += exchange.requestHeaders.getFirst("MCP-Protocol-Version")
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"}}]}}""",
                    )
                }
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals("2024-11-05", discovery.protocolVersion)
            assertEquals(listOf("2024-11-05", "2024-11-05"), subsequentVersions)
            assertEquals(listOf("legacy"), discovery.tools.map { it.name })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun modernJsonRpcHeaderErrorDoesNotFallBackToLegacy() {
        val requestCount = AtomicInteger()
        val server = localServer { exchange ->
            requestCount.incrementAndGet()
            exchange.respond(
                400,
                """{"jsonrpc":"2.0","id":1,"error":{"code":-32020,"message":"Header mismatch"}}""",
            )
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val failure = runCatching {
                McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            }.exceptionOrNull()

            assertNotNull(failure)
            assertEquals(1, requestCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun sseParserCombinesDataLinesAndReturnsAtFinalEvent() {
        val eventSent = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val server = localServer { exchange ->
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                output.write(
                    """data: {"jsonrpc":"2.0",
data: "id":1,"result":{"resultType":"complete","ttlMs":1000,"tools":[]}}

""".toByteArray()
                )
                output.flush()
                eventSent.countDown()
                releaseServer.await(5, TimeUnit.SECONDS)
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val result = executor.submit<McpHttpClient.Discovery> {
                McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            }
            check(eventSent.await(2, TimeUnit.SECONDS)) { "SSE event was not sent" }
            val discovery = result.get(2, TimeUnit.SECONDS)

            assertEquals(emptyList<String>(), discovery.tools.map { it.name })
        } finally {
            releaseServer.countDown()
            executor.shutdownNow()
            server.stop(0)
        }
    }

    @Test
    fun legacyToolCallReinitializesOnceAfterSession404() {
        val initializeCount = AtomicInteger()
        val toolCallCount = AtomicInteger()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (body.getString("method")) {
                "tools/list" -> if (exchange.requestHeaders.getFirst("MCP-Protocol-Version") == McpProtocolMode.LATEST) {
                    exchange.respond(400, "legacy")
                } else {
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true}}]}}""",
                    )
                }
                "initialize" -> {
                    val index = initializeCount.incrementAndGet()
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${if (index == 1) 2 else 5},"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                        mapOf("Mcp-Session-Id" to "session-$index"),
                    )
                }
                "notifications/initialized" -> exchange.respond(202, "")
                "tools/call" -> if (toolCallCount.incrementAndGet() == 1) {
                    exchange.respond(404, "expired")
                } else {
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":6,"result":{"content":[{"type":"text","text":"ok"}]}}""",
                    )
                }
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            McpHttpClient(configured, bearerToken = null).use { client ->
                val tool = client.discoverTools().tools.single()
                val result = client.callTool(tool, JSONObject())

                assertEquals("ok", result.getJSONArray("content").getJSONObject(0).getString("text"))
            }
            assertEquals(2, initializeCount.get())
            assertEquals(2, toolCallCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun legacyToolListReinitializesOnceAfterSession404() {
        val initializeCount = AtomicInteger()
        val legacyListCount = AtomicInteger()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (body.getString("method")) {
                "tools/list" -> if (exchange.requestHeaders.getFirst("MCP-Protocol-Version") == McpProtocolMode.LATEST) {
                    exchange.respond(400, "legacy")
                } else if (legacyListCount.incrementAndGet() == 1) {
                    exchange.respond(404, "expired")
                } else {
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"tools":[{"name":"legacy","inputSchema":{"type":"object"}}]}}""",
                    )
                }
                "initialize" -> {
                    val index = initializeCount.incrementAndGet()
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                        mapOf("Mcp-Session-Id" to "session-$index"),
                    )
                }
                "notifications/initialized" -> exchange.respond(202, "")
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }

            assertEquals(listOf("legacy"), discovery.tools.map { it.name })
            assertEquals(2, initializeCount.get())
            assertEquals(2, legacyListCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun closeCancelsActiveRequestWithoutWaitingForNetworkTimeout() {
        val requestStarted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val server = localServer { exchange ->
            requestStarted.countDown()
            releaseServer.await(5, TimeUnit.SECONDS)
            runCatching { exchange.respond(200, "{}") }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val client = McpHttpClient(configured, bearerToken = null)
            val result = executor.submit<Throwable?> {
                runCatching { client.discoverTools() }.exceptionOrNull()
            }
            check(requestStarted.await(2, TimeUnit.SECONDS)) { "request did not start" }

            val startedAt = System.nanoTime()
            client.close()
            val closeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            releaseServer.countDown()

            assertNotNull(result.get(2, TimeUnit.SECONDS))
            check(closeElapsedMs < 500L) { "close blocked for ${closeElapsedMs}ms" }
        } finally {
            releaseServer.countDown()
            executor.shutdownNow()
            server.stop(0)
        }
    }

    @Test
    fun endpointAcceptsUserConfiguredHttpAndHttpsUrls() {
        assertEquals("https", validateMcpEndpoint("https://example.com/mcp").scheme)
        assertEquals("http", validateMcpEndpoint("http://127.0.0.1:8080/mcp").scheme)
        assertEquals("http", validateMcpEndpoint("http://192.168.1.2:8080/mcp").scheme)
        assertEquals("user", validateMcpEndpoint("https://user@example.com/mcp").username)
        assertNotNull(runCatching { validateMcpEndpoint("not a url") }.exceptionOrNull())
    }

    @Test
    fun modernDiscoveryKeepsSchemaKeywordsWithoutAvailabilityGate() {
        val schema = JSONObject(
            """{"type":"object","anyOf":[{"required":["query"]},{"required":["filter"]}],"properties":{"query":{"${'$'}ref":"#/${'$'}defs/query"}},"${'$'}defs":{"query":{"type":"string"}}}"""
        )
        val server = localServer { exchange ->
            exchange.respond(
                200,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", 1)
                    .put(
                        "result",
                        JSONObject()
                            .put("resultType", "complete")
                            .put("ttlMs", 1_000)
                            .put(
                                "tools",
                                org.json.JSONArray().put(
                                    JSONObject()
                                        .put("name", "search notes / advanced")
                                        .put("inputSchema", schema)
                                )
                            )
                    )
                    .toString(),
            )
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val tool = McpHttpClient(configured, bearerToken = null).use {
                it.discoverTools().tools.single()
            }

            assertEquals("search notes / advanced", tool.name)
            assertEquals(schema.toString(), tool.inputSchemaJson)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun modernToolCallMirrorsAnnotatedParameters() {
        val nameHeader = AtomicReference<String>()
        val regionHeader = AtomicReference<String>()
        val pageHeader = AtomicReference<String>()
        val server = localServer { exchange ->
            nameHeader.set(exchange.requestHeaders.getFirst("Mcp-Name"))
            regionHeader.set(exchange.requestHeaders.getFirst("Mcp-Param-Region"))
            pageHeader.set(exchange.requestHeaders.getFirst("Mcp-Param-Page"))
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[]}}""",
            )
        }
        try {
            val configured = McpServerSetting(
                id = "test",
                name = "Test",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
            )
            val tool = McpToolDefinition(
                name = "执行任务",
                inputSchemaJson = """{"type":"object","properties":{"region":{"type":"string","x-mcp-header":"Region"},"page":{"type":"integer","x-mcp-header":"Page"}}}""",
            )

            McpHttpClient(configured, bearerToken = null).use { client ->
                client.callTool(
                    tool,
                    JSONObject().put("region", "华东").put("page", 42),
                )
            }

            assertEquals(encodeMcpHeaderValue("执行任务"), nameHeader.get())
            assertEquals(encodeMcpHeaderValue("华东"), regionHeader.get())
            assertEquals("42", pageHeader.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun discoveryExceedsLegacy128ToolAnd8PageLimitsAcrossSingleAndPaginatedResponses() {
        val singlePageTools = toolsArray(start = 0, count = 230)
        val singleServer = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            exchange.respond(
                200,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", body.getLong("id"))
                    .put(
                        "result",
                        JSONObject()
                            .put("resultType", "complete")
                            .put("ttlMs", 60_000L)
                            .put("tools", singlePageTools),
                    )
                    .toString(),
            )
        }
        try {
            val configured = McpServerSetting(id = "single", name = "Single", url = singleServer.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            assertEquals(230, discovery.tools.size)
            assertNull(discovery.truncation)
        } finally {
            singleServer.stop(0)
        }

        // 10 页 × 25 条 = 250 条，且故意使用空字符串 "" 作为首个 nextCursor（MCP 规范合法不透明游标）。
        val pageCalls = AtomicInteger()
        val seenCursors = CopyOnWriteArrayList<String?>()
        val pagedServer = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val params = body.getJSONObject("params")
            val cursor = if (params.has("cursor") && !params.isNull("cursor")) {
                params.getString("cursor")
            } else {
                null
            }
            seenCursors += cursor
            val pageIndex = pageCalls.getAndIncrement()
            val result = JSONObject()
                .put("resultType", "complete")
                .put("ttlMs", if (pageIndex == 0) 60_000L else 15_000L)
                .put("tools", toolsArray(start = pageIndex * 25, count = 25))
            if (pageIndex < 9) {
                result.put("nextCursor", if (pageIndex == 0) "" else "page-${pageIndex + 1}")
            }
            exchange.respond(
                200,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", body.getLong("id"))
                    .put("result", result)
                    .toString(),
            )
        }
        try {
            val configured = McpServerSetting(id = "paged", name = "Paged", url = pagedServer.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            assertEquals(250, discovery.tools.size)
            assertEquals(15_000L, discovery.cacheTtlMs)
            assertNull(discovery.truncation)
            assertEquals(10, pageCalls.get())
            assertEquals(listOf(null, "") + (2..9).map { "page-$it" }, seenCursors)
        } finally {
            pagedServer.stop(0)
        }
    }

    @Test
    fun discoveryReportsExplicitTruncationForDuplicateCursorPageLimitAndToolLimit() {
        val loopServer = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            exchange.respond(
                200,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", body.getLong("id"))
                    .put(
                        "result",
                        JSONObject()
                            .put("resultType", "complete")
                            .put("ttlMs", 10_000L)
                            .put("tools", toolsArray(start = 0, count = 2))
                            .put("nextCursor", "same-cursor"),
                    )
                    .toString(),
            )
        }
        try {
            val configured = McpServerSetting(id = "loop", name = "Loop", url = loopServer.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            assertEquals(4, discovery.tools.size)
            assertEquals(McpDiscoveryTruncation.CURSOR_LOOP, discovery.truncation)
        } finally {
            loopServer.stop(0)
        }

        val pageIndex = AtomicInteger()
        val pageLimitServer = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val current = pageIndex.getAndIncrement()
            exchange.respond(
                200,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", body.getLong("id"))
                    .put(
                        "result",
                        JSONObject()
                            .put("resultType", "complete")
                            .put("ttlMs", 10_000L)
                            .put("tools", toolsArray(start = current, count = 1))
                            .put("nextCursor", "cursor-$current"),
                    )
                    .toString(),
            )
        }
        try {
            val configured = McpServerSetting(id = "pages", name = "Pages", url = pageLimitServer.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            assertEquals(McpHttpClient.MAX_LIST_PAGES, discovery.tools.size)
            assertEquals(McpDiscoveryTruncation.PAGE_LIMIT, discovery.truncation)
        } finally {
            pageLimitServer.stop(0)
        }

        val oversizedTools = toolsArray(start = 0, count = McpHttpClient.MAX_DISCOVERED_TOOLS + 10)
        val toolLimitServer = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            exchange.respond(
                200,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", body.getLong("id"))
                    .put(
                        "result",
                        JSONObject()
                            .put("resultType", "complete")
                            .put("ttlMs", 10_000L)
                            .put("tools", oversizedTools),
                    )
                    .toString(),
            )
        }
        try {
            val configured = McpServerSetting(id = "tools", name = "Tools", url = toolLimitServer.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            assertEquals(McpHttpClient.MAX_DISCOVERED_TOOLS, discovery.tools.size)
            assertEquals(McpDiscoveryTruncation.TOOL_LIMIT, discovery.truncation)
        } finally {
            toolLimitServer.stop(0)
        }
    }

    @Test
    fun legacyNonIdempotentToolCallDoesNotRetryAfterSession404() {
        val initializeCount = AtomicInteger()
        val toolCallCount = AtomicInteger()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (body.getString("method")) {
                "tools/list" -> if (exchange.requestHeaders.getFirst("MCP-Protocol-Version") == McpProtocolMode.LATEST) {
                    exchange.respond(400, "legacy")
                } else {
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"tools":[{"name":"charge_tool","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":false,"idempotentHint":false}}]}}""",
                    )
                }
                "initialize" -> {
                    val index = initializeCount.incrementAndGet()
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                        mapOf("Mcp-Session-Id" to "session-$index"),
                    )
                }
                "notifications/initialized" -> exchange.respond(202, "")
                "tools/call" -> {
                    toolCallCount.incrementAndGet()
                    exchange.respond(404, "expired")
                }
            }
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val failure = McpHttpClient(configured, bearerToken = null).use { client ->
                val tool = client.discoverTools().tools.single()
                runCatching { client.callTool(tool, JSONObject()) }.exceptionOrNull()
            }

            assertTrue(failure is McpHttpStatusException)
            assertEquals(404, (failure as McpHttpStatusException).code)
            assertEquals(1, initializeCount.get())
            assertEquals(1, toolCallCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun customOkHttpClientIsUsedForRequestsAndSessionRelease() {
        val seenHeaders = CopyOnWriteArrayList<String>()
        val interceptedMethods = CopyOnWriteArrayList<String>()
        val deleteReceived = CountDownLatch(1)
        val server = localServer { exchange ->
            seenHeaders += "${exchange.requestMethod}:${exchange.requestHeaders.getFirst("X-Custom-Client")}"
            if (exchange.requestMethod == "DELETE") {
                deleteReceived.countDown()
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (body.getString("method")) {
                "initialize" -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                    mapOf("Mcp-Session-Id" to "custom-sess"),
                )
                "notifications/initialized" -> exchange.respond(202, "")
                "tools/call" -> exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"content":[{"type":"text","text":"ok"}]}}""",
                )
            }
        }
        val customClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("X-Custom-Client", "eta-custom")
                    .build()
                interceptedMethods += req.method
                chain.proceed(req)
            }
            .build()
        try {
            val configured = McpServerSetting(
                id = "custom",
                name = "Custom",
                url = server.url(),
                protocolMode = McpProtocolMode.LEGACY,
            )
            val result = McpHttpClient(
                server = configured,
                bearerToken = null,
                httpClient = customClient,
            ).use { client ->
                client.callToolRaw("echo", JSONObject().put("text", "hi"))
            }

            assertEquals("ok", result.getJSONArray("content").getJSONObject(0).getString("text"))
            assertTrue(deleteReceived.await(2, TimeUnit.SECONDS))
            assertTrue(seenHeaders.isNotEmpty())
            assertTrue(seenHeaders.all { it.endsWith(":eta-custom") })
            assertTrue("DELETE" in interceptedMethods)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun customMaxResponseBytesAllowsOverOneMiBJsonAndSseResponses() {
        val largeText = "a".repeat(1_200_000)
        val server = localServer { exchange ->
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val id = body.getLong("id")
            val mode = body.getJSONObject("params").getJSONObject("arguments").getString("mode")
            val payload = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put(
                    "result",
                    JSONObject().put(
                        "content",
                        JSONArray().put(
                            JSONObject().put("type", "text").put("text", largeText),
                        ),
                    ),
                )
                .toString()
            if (mode == "sse") {
                val sseBytes = "data: $payload\n\n".toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                runCatching {
                    exchange.sendResponseHeaders(200, sseBytes.size.toLong())
                    exchange.responseBody.use { it.write(sseBytes) }
                }
            } else {
                runCatching { exchange.respond(200, payload) }
            }
        }
        try {
            val configured = McpServerSetting(
                id = "large",
                name = "Large",
                url = server.url(),
                protocolMode = McpProtocolMode.LATEST,
            )
            McpHttpClient(configured, bearerToken = null).use { defaultClient ->
                assertNotNull(
                    runCatching {
                        defaultClient.callToolRaw("large", JSONObject().put("mode", "json"))
                    }.exceptionOrNull(),
                )
                assertNotNull(
                    runCatching {
                        defaultClient.callToolRaw("large", JSONObject().put("mode", "sse"))
                    }.exceptionOrNull(),
                )
            }
            McpHttpClient(
                server = configured,
                bearerToken = null,
                maxResponseBytes = 2L * 1024L * 1024L,
            ).use { expandedClient ->
                val jsonResult = expandedClient.callToolRaw("large", JSONObject().put("mode", "json"))
                val sseResult = expandedClient.callToolRaw("large", JSONObject().put("mode", "sse"))
                assertEquals(largeText.length, jsonResult.getJSONArray("content").getJSONObject(0).getString("text").length)
                assertEquals(largeText.length, sseResult.getJSONArray("content").getJSONObject(0).getString("text").length)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun callToolRawRespectsLegacyModeAndGatesSessionRetry() {
        val initializeCount = AtomicInteger()
        val toolCallCount = AtomicInteger()
        val seenSessions = CopyOnWriteArrayList<String?>()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            when (body.getString("method")) {
                "initialize" -> {
                    val index = initializeCount.incrementAndGet()
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"gflow","version":"1"}}}""",
                        mapOf("Mcp-Session-Id" to "sess-$index"),
                    )
                }
                "notifications/initialized" -> exchange.respond(202, "")
                "tools/call" -> {
                    seenSessions += exchange.requestHeaders.getFirst("Mcp-Session-Id")
                    when (toolCallCount.incrementAndGet()) {
                        1 -> exchange.respond(
                            200,
                            """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"structuredContent":{"status":"pending","task_id":"t-1"}}}""",
                        )
                        2 -> exchange.respond(404, "session expired")
                        3 -> exchange.respond(404, "session expired")
                        else -> exchange.respond(
                            200,
                            """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"structuredContent":{"credits":100}}}""",
                        )
                    }
                }
            }
        }
        try {
            val configured = McpServerSetting(
                id = "gflow",
                name = "GFLOW",
                url = server.url(),
                protocolMode = McpProtocolMode.LEGACY,
            )
            McpHttpClient(configured, bearerToken = null).use { client ->
                val first = client.callToolRaw(
                    toolName = "gflow_generate_image",
                    arguments = JSONObject().put("prompt", "cat"),
                    allowSessionRetry = false,
                )
                assertEquals("t-1", first.getJSONObject("structuredContent").getString("task_id"))

                val secondFailure = runCatching {
                    client.callToolRaw(
                        toolName = "gflow_generate_image",
                        arguments = JSONObject().put("prompt", "dog"),
                        allowSessionRetry = false,
                    )
                }.exceptionOrNull()
                assertTrue(secondFailure is McpHttpStatusException)
                assertEquals(404, (secondFailure as McpHttpStatusException).code)
            }
            assertEquals(1, initializeCount.get())
            assertEquals(2, toolCallCount.get())
            assertEquals(listOf("sess-1", "sess-1"), seenSessions)

            McpHttpClient(configured, bearerToken = null).use { retryClient ->
                val credits = retryClient.callToolRaw(
                    toolName = "gflow_get_credits",
                    arguments = JSONObject(),
                    allowSessionRetry = true,
                )
                assertEquals(100, credits.getJSONObject("structuredContent").getInt("credits"))
            }
            assertEquals(3, initializeCount.get())
            assertEquals(4, toolCallCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun getTaskAndCancelTaskSupportJsonSseAndLegacySessionRetry() {
        val initializeCount = AtomicInteger()
        val getTaskCount = AtomicInteger()
        val cancelTaskCount = AtomicInteger()
        val observedMethods = CopyOnWriteArrayList<String>()
        val observedTaskIds = CopyOnWriteArrayList<String>()
        val server = localServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respond(200, "")
                return@localServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val method = body.getString("method")
            when (method) {
                "initialize" -> {
                    val index = initializeCount.incrementAndGet()
                    exchange.respond(
                        200,
                        """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"gflow","version":"1"}}}""",
                        mapOf("Mcp-Session-Id" to "task-sess-$index"),
                    )
                }
                "notifications/initialized" -> exchange.respond(202, "")
                "tasks/get" -> {
                    observedMethods += exchange.requestHeaders.getFirst("Mcp-Method")
                    observedTaskIds += body.getJSONObject("params").getString("taskId")
                    when (getTaskCount.incrementAndGet()) {
                        1 -> exchange.respond(
                            200,
                            """{"jsonrpc":"2.0","id":${body.getLong("id")},"result":{"taskId":"task-42","status":"working"}}""",
                        )
                        2 -> exchange.respond(404, "expired")
                        else -> {
                            val sse = buildString {
                                append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progress\":50}}\n\n")
                                append("data: {\"jsonrpc\":\"2.0\",\"id\":${body.getLong("id")},\"result\":{\"taskId\":\"task-42\",\"status\":\"completed\",\"result\":{\"ok\":true}}}\n\n")
                            }.toByteArray(Charsets.UTF_8)
                            exchange.responseHeaders.set("Content-Type", "text/event-stream")
                            exchange.sendResponseHeaders(200, sse.size.toLong())
                            exchange.responseBody.use { it.write(sse) }
                        }
                    }
                }
                "tasks/cancel" -> {
                    observedMethods += exchange.requestHeaders.getFirst("Mcp-Method")
                    observedTaskIds += body.getJSONObject("params").getString("taskId")
                    cancelTaskCount.incrementAndGet()
                    val sse = "data: {\"jsonrpc\":\"2.0\",\"id\":${body.getLong("id")},\"result\":{\"taskId\":\"task-42\",\"status\":\"cancelled\"}}\n\n"
                        .toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, sse.size.toLong())
                    exchange.responseBody.use { it.write(sse) }
                }
            }
        }
        try {
            val configured = McpServerSetting(
                id = "tasks",
                name = "Tasks",
                url = server.url(),
                protocolMode = McpProtocolMode.LEGACY,
            )
            McpHttpClient(configured, bearerToken = null).use { client ->
                val working = client.getTask("task-42")
                assertEquals("working", working.getString("status"))

                val completed = client.getTask("task-42")
                assertEquals("completed", completed.getString("status"))
                assertTrue(completed.getJSONObject("result").getBoolean("ok"))

                val cancelled = client.cancelTask("task-42")
                assertEquals("cancelled", cancelled.getString("status"))
            }

            assertEquals(2, initializeCount.get())
            assertEquals(3, getTaskCount.get())
            assertEquals(1, cancelTaskCount.get())
            assertEquals(listOf("tasks/get", "tasks/get", "tasks/get", "tasks/cancel"), observedMethods)
            assertEquals(listOf("task-42", "task-42", "task-42", "task-42"), observedTaskIds)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun defaultHttpClientDisablesOkHttpRetryOnConnectionFailure() {
        val configured = McpServerSetting(
            id = "default-retry",
            name = "Default Retry",
            url = "http://127.0.0.1:8000/mcp",
        )
        assertFalse(McpHttpClient.DEFAULT_HTTP_CLIENT.retryOnConnectionFailure)
        McpHttpClient(configured, bearerToken = null).use { client ->
            assertSame(McpHttpClient.DEFAULT_HTTP_CLIENT, client.httpClient)
            assertFalse(client.httpClient.retryOnConnectionFailure)
        }
    }

    private fun toolsArray(start: Int, count: Int): JSONArray = JSONArray().apply {
        repeat(count) { offset ->
            put(
                JSONObject()
                    .put("name", "tool_${start + offset}")
                    .put("inputSchema", JSONObject().put("type", "object")),
            )
        }
    }

    private fun localServer(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp", handler)
            start()
        }

    private fun HttpServer.url(): String = "http://127.0.0.1:${address.port}/mcp"

    private fun HttpExchange.respond(
        status: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ) {
        headers.forEach(responseHeaders::set)
        if (body.isNotEmpty()) responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
