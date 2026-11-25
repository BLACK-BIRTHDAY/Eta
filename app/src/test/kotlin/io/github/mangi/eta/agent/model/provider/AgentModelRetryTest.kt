package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class AgentModelRetryTest {
    @Test
    fun retriesAreBoundedAndBackoffIsPerModelRound() {
        val delays = mutableListOf<Long>()
        val retry = AgentModelRetry { _, delay -> delays += delay }
        var calls = 0
        val failure = assertThrows(AgentModelFailure::class.java) {
            complete(retry, provider { _, _ -> calls++; throw SocketTimeoutException("timeout") })
        }
        assertEquals(11, calls)
        val expectedDelays = listOf(
            2_000L, 4_000L, 8_000L, 16_000L, 32_000L,
            64_000L, 128_000L, 256_000L, 512_000L, 1_024_000L,
        )
        assertEquals(expectedDelays, delays)
        assertTrue(failure.message.orEmpty().contains("已重试 10 次"))
        delays.clear()
        calls = 0
        val result = complete(retry, provider { _, _ ->
            if (calls++ == 0) throw IOException("connection reset")
            response()
        })
        assertEquals(2, result.round)
        assertEquals(listOf(2_000L), delays)
    }

    @Test
    fun cancellationDuringBackoffStopsBeforeAnotherRequest() {
        val controller = AgentRunController()
        var calls = 0
        assertThrows(AgentRunCancelledException::class.java) {
            complete(
                AgentModelRetry { control, _ -> control.cancel() },
                provider { _, _ -> calls++; throw SocketTimeoutException() },
                controller,
            )
        }
        assertEquals(1, calls)
    }

    @Test
    fun callbackFailuresAndHostedToolFailuresDoNotReplayProvider() {
        val noRetry = AgentModelRetry { _, _ -> fail("不应重试") }
        val callbackFailure = IOException("checkpoint write failed")
        val thrown = assertThrows(IOException::class.java) {
            complete(noRetry, provider { _, emit ->
                emit(ProviderEvent.RequestStarted)
                response()
            }, onProviderEvent = { _, _ -> throw callbackFailure })
        }
        assertSame(callbackFailure, thrown)
        assertThrows(AgentModelFailure::class.java) {
            complete(noRetry, provider { _, emit ->
                emit(ProviderEvent.HostedToolStarted("search-1", "web_search"))
                throw SocketTimeoutException()
            })
        }
    }

    @Test
    fun classifiesTransientFailuresWithoutRetryingPermanentFailures() {
        for (status in listOf(408, 429, 500, 502, 503, 504, 529)) {
            assertTrue(AgentModelFailure.http(status, "").retryable)
        }
        for (status in listOf(400, 401, 403, 404)) {
            assertFalse(AgentModelFailure.http(status, "").retryable)
        }
        assertFalse(AgentModelFailure.http(429, """{"error":{"code":"insufficient_quota"}}""").retryable)
        assertNull(AgentModelFailure.transport(SSLHandshakeException("certificate")))
        assertNull(AgentModelFailure.transport(org.json.JSONException("invalid JSON")))
        assertTrue(AgentModelFailure.stream(JSONObject().put("type", "overloaded_error"), "过载").retryable)
        assertFalse(AgentModelFailure.stream(JSONObject().put("type", "authentication_error"), "认证失败").retryable)
        assertFalse(AgentModelFailure.http(503, "secret request text").message.orEmpty().contains("secret"))
    }

    @Test
    fun emptyResponseRetriesAreCappedAtTwoAndRespectHostedToolAndNonRetryableValidators() {
        val delays = mutableListOf<Long>()
        val events = mutableListOf<AgentEvent>()
        var discarded = 0
        var calls = 0
        val retry = AgentModelRetry { _, delay -> delays += delay }

        // 1. Persistent MODEL_EMPTY_RESPONSE stops after 2 retries (3 total calls, NOT 11)
        val failure = assertThrows(AgentModelFailure::class.java) {
            complete(
                retry = retry,
                provider = provider { _, _ -> calls++; emptyResponse() },
                onEvent = events::add,
                discardAttemptReasoning = { discarded++ },
                validateResponse = ::rejectEmptyResponse,
            )
        }
        assertEquals(3, calls)
        assertEquals(listOf(2_000L, 4_000L), delays)
        assertEquals(2, discarded)
        assertEquals(AgentModelRetry.CODE_EMPTY_RESPONSE, failure.code)
        assertFalse(failure.retryable)
        assertEquals(
            "模型未返回正文或工具调用，请检查服务商状态。 已重试 2 次仍未恢复，已保留此前完成的工具结果。",
            failure.message,
        )
        val scheduled = events.filterIsInstance<AgentEvent.ModelRetryScheduled>()
        assertEquals(2, scheduled.size)
        assertEquals(listOf(1, 2), scheduled.map { it.attempt })
        assertEquals(listOf(2, 2), scheduled.map { it.maxAttempts })
        assertEquals(listOf(2_000, 4_000), scheduled.map { it.delayMs })
        assertEquals(listOf("MODEL_EMPTY_RESPONSE", "MODEL_EMPTY_RESPONSE"), scheduled.map { it.reasonCode })

        // 2. Transient MODEL_EMPTY_RESPONSE succeeds on 3rd attempt (after 2 retries)
        delays.clear()
        discarded = 0
        calls = 0
        val recovered = complete(
            retry = retry,
            provider = provider { _, _ -> if (++calls <= 2) emptyResponse() else response() },
            discardAttemptReasoning = { discarded++ },
            validateResponse = ::rejectEmptyResponse,
        )
        assertEquals(3, calls)
        assertEquals(3, recovered.round)
        assertEquals(2, discarded)
        assertEquals(listOf(2_000L, 4_000L), delays)

        // 3. HostedToolStarted before MODEL_EMPTY_RESPONSE still never retries
        val noRetry = AgentModelRetry { _, _ -> fail("不应重试") }
        var hostedCalls = 0
        val hostedFailure = assertThrows(AgentModelFailure::class.java) {
            complete(
                retry = noRetry,
                provider = provider { _, emit ->
                    hostedCalls++
                    emit(ProviderEvent.HostedToolStarted("search-1", "google_search"))
                    emptyResponse()
                },
                validateResponse = ::rejectEmptyResponse,
            )
        }
        assertEquals(1, hostedCalls)
        assertEquals(AgentModelRetry.CODE_EMPTY_RESPONSE, hostedFailure.code)
        assertFalse(hostedFailure.retryable)

        // 4. Non-retryable validator failures (MODEL_CONTENT_FILTER, MODEL_OUTPUT_LIMIT) fail immediately with 0 retries
        for (code in listOf("MODEL_CONTENT_FILTER", "MODEL_OUTPUT_LIMIT")) {
            var nonRetryCalls = 0
            val nonRetryFailure = assertThrows(AgentModelFailure::class.java) {
                complete(
                    retry = noRetry,
                    provider = provider { _, _ -> nonRetryCalls++; emptyResponse() },
                    validateResponse = { throw AgentModelFailure(code, false, "fatal $code") },
                )
            }
            assertEquals(1, nonRetryCalls)
            assertEquals(code, nonRetryFailure.code)
            assertFalse(nonRetryFailure.retryable)
        }
    }

    private fun rejectEmptyResponse(response: ProviderResponse) {
        if (response.assistantMessage.optString("content").isBlank()) {
            throw AgentModelFailure(
                AgentModelRetry.CODE_EMPTY_RESPONSE,
                true,
                "模型未返回正文或工具调用，请检查服务商状态。",
            )
        }
    }

    private fun complete(
        retry: AgentModelRetry,
        provider: AgentProviderClient,
        controller: AgentRunController = AgentRunController(),
        onEvent: (AgentEvent) -> Unit = {},
        onProviderEvent: (Int, ProviderEvent) -> Unit = { _, _ -> },
        discardAttemptReasoning: () -> Unit = {},
        validateResponse: (ProviderResponse) -> Unit = {},
    ) = retry.complete(
        initialRound = 1,
        request = ProviderRequest(
            AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "test-key", model = "test-model", systemPrompt = ""),
            JSONArray(), JSONArray(),
        ),
        provider = provider,
        controller = controller,
        onEvent = onEvent,
        onProviderEvent = onProviderEvent,
        discardAttemptReasoning = discardAttemptReasoning,
        validateResponse = validateResponse,
    )

    private fun response() = ProviderResponse(JSONObject().put("content", "完成").put("finish_reason", "stop"))

    private fun emptyResponse() = ProviderResponse(JSONObject().put("content", "").put("finish_reason", "stop"))

    private fun provider(action: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse) =
        object : AgentProviderClient {
            override val id = "test"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, true, false, false, false)
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ) = action(request, onEvent)
        }
}
