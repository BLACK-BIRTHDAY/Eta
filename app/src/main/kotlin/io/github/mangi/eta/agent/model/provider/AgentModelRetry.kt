package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController

/** 重试只包围模型请求；完整响应返回前不提交历史或执行本地工具。 */
internal class AgentModelRetry(
    private val waitBeforeRetry: (AgentRunController, Long) -> Unit = { controller, delay ->
        controller.awaitRetryDelay(delay)
    },
) {
    data class Result(val round: Int, val response: ProviderResponse)

    fun complete(
        initialRound: Int,
        request: ProviderRequest,
        provider: AgentProviderClient,
        controller: AgentRunController,
        onEvent: (AgentEvent) -> Unit,
        onProviderEvent: (Int, ProviderEvent) -> Unit,
        discardAttemptReasoning: () -> Unit,
        validateResponse: (ProviderResponse) -> Unit = {},
    ): Result {
        var round = initialRound
        var retries = 0
        var emptyResponseRetries = 0
        while (true) {
            controller.throwIfCancelled()
            onEvent(AgentEvent.RoundStarted(round, request.messages.length()))
            var hostedToolStarted = false
            var callbackFailed = false
            try {
                val response = provider.complete(request, controller) { event ->
                    if (event is ProviderEvent.HostedToolStarted) hostedToolStarted = true
                    try {
                        onProviderEvent(round, event)
                    } catch (failure: Exception) {
                        callbackFailed = true
                        throw failure
                    }
                }
                validateResponse(response)
                return Result(round, response)
            } catch (failure: Exception) {
                controller.throwIfCancelled()
                if (callbackFailed || Thread.currentThread().isInterrupted) throw failure
                val classified = AgentModelFailure.transport(failure) ?: throw failure
                if (hostedToolStarted) throw AgentModelFailure(
                    classified.code, false, classified.message.orEmpty(), classified,
                )
                if (!classified.retryable) throw classified
                val isEmptyResponse = classified.code == CODE_EMPTY_RESPONSE
                val maxRetriesForFailure = if (isEmptyResponse) MAX_EMPTY_RESPONSE_RETRIES else MAX_RETRIES
                val currentAttempt = if (isEmptyResponse) emptyResponseRetries else retries
                if (retries == MAX_RETRIES || currentAttempt == maxRetriesForFailure) {
                    val exhaustedRetries = if (isEmptyResponse && emptyResponseRetries == MAX_EMPTY_RESPONSE_RETRIES) {
                        MAX_EMPTY_RESPONSE_RETRIES
                    } else {
                        retries
                    }
                    throw AgentModelFailure(
                        classified.code, false,
                        "${classified.message} 已重试 $exhaustedRetries 次仍未恢复，已保留此前完成的工具结果。",
                        classified,
                    )
                }
                retries += 1
                if (isEmptyResponse) emptyResponseRetries += 1
                val attemptNumber = if (isEmptyResponse) emptyResponseRetries else retries
                val delayMs = BASE_DELAY_MS shl (attemptNumber - 1)
                onEvent(AgentEvent.ModelRetryScheduled(round, attemptNumber, maxRetriesForFailure, delayMs.toInt(), classified.code))
                waitBeforeRetry(controller, delayMs)
                controller.throwIfCancelled()
                // 展示保留失败尝试，模型上下文与最终思考摘要只接纳成功尝试。
                discardAttemptReasoning()
                round += 1
            }
        }
    }

    companion object {
        internal const val MAX_RETRIES = 10
        internal const val MAX_EMPTY_RESPONSE_RETRIES = 2
        internal const val CODE_EMPTY_RESPONSE = "MODEL_EMPTY_RESPONSE"
        private const val BASE_DELAY_MS = 2_000L
    }
}
