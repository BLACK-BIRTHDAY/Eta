package io.github.mangi.eta.agent.model.provider.gemini

import io.github.mangi.eta.agent.media.InlineGeneratedMediaStore
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestHeaders
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.ProviderUrls

internal object GeminiInteractionsProvider : AgentProviderClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val POLLING_STATUSES = setOf("in_progress", "queued")
    private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
    private const val MAX_BACKGROUND_POLL_DURATION_MS = 10 * 60 * 1000L
    private const val MAX_BACKGROUND_POLL_ATTEMPTS = 180
    private const val MAX_POLL_JSON_BYTES = 160 * 1024 * 1024
    private const val MAX_FILE_POLL_ATTEMPTS = 60
    private const val FILE_POLL_DELAY_MS = 1_500L
    private const val MAX_MEDIA_REDIRECTS = 3

    private val cancelClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val mediaDownloadClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .readTimeout(AgentHttpClient.MODEL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    override val id: String = "gemini_interactions"
    override val capabilities = ProviderCapabilities(
        endpoint = EndpointKind.GEMINI_INTERACTIONS,
        streamingText = true,
        streamingToolCalls = true,
        imageInput = true,
        toolResultImages = false,
        strictTools = false,
        parallelToolCalls = true,
    )

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = completeWithOptions(
        request = request,
        runController = runController,
        onEvent = onEvent,
    )

    internal fun completeWithOptions(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
        pollDelay: (Long) -> Unit = runController::awaitRetryDelay,
        maxPollDurationMs: Long = MAX_BACKGROUND_POLL_DURATION_MS,
        nowMs: () -> Long = System::currentTimeMillis,
    ): ProviderResponse {
        val config = request.effectiveConfig
        val collectSearchSuggestions = config.supportsSearchSuggestions
        val pendingSuggestions = if (collectSearchSuggestions) {
            val previousAssistant = (request.messages.length() - 1 downTo 0).firstNotNullOfOrNull {
                request.messages.optJSONObject(it)?.takeIf { message -> message.optString("role") == "assistant" }
            }
            previousAssistant?.let(GeminiEphemeralState::pendingSuggestions) ?: JSONArray()
        } else {
            JSONArray()
        }
        val mediaUriResolver: (String, String) -> String? = { uri, mimeType ->
            resolveMediaUri(uri, mimeType, config, request.sessionId, runController, pollDelay)
        }
        return if (GeminiInteractionsRequest.usesBackgroundPolling(config)) {
            completeBackground(
                request = request,
                config = config,
                pendingSuggestions = pendingSuggestions,
                collectSearchSuggestions = collectSearchSuggestions,
                mediaUriResolver = mediaUriResolver,
                runController = runController,
                onEvent = onEvent,
                pollDelay = pollDelay,
                maxPollDurationMs = maxPollDurationMs,
                nowMs = nowMs,
            )
        } else {
            completeStreaming(
                request = request,
                config = config,
                pendingSuggestions = pendingSuggestions,
                collectSearchSuggestions = collectSearchSuggestions,
                mediaUriResolver = mediaUriResolver,
                runController = runController,
                onEvent = onEvent,
            )
        }
    }

    private fun completeStreaming(
        request: ProviderRequest,
        config: AgentModelClient.ModelConfig,
        pendingSuggestions: JSONArray,
        collectSearchSuggestions: Boolean,
        mediaUriResolver: (String, String) -> String?,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val headers = buildApiHeaders(config, request.sessionId, accept = "text/event-stream", includeContentType = true)
        val requestBodyJson = GeminiInteractionsRequest.build(config, request.messages, request.effectiveTools, request.purpose)
        val payloadJson = requestBodyJson.toString()
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8).size
        val diagnosticContext = buildRequestDiagnosticContext(config, requestBodyJson, payloadBytes, phase = "stream_post")
        val httpRequest = Request.Builder()
            .url(ProviderUrls.geminiInteractionsUrl(config.baseUrl))
            .headers(headers)
            .post(payloadJson.toRequestBody(jsonMediaType))
            .build()
        val call = AgentHttpClient.modelClient(request.purpose).newCall(httpRequest)
        val binding = runController.register { call.cancel() }
        try {
            runController.throwIfCancelled()
            onEvent(ProviderEvent.RequestStarted)
            call.execute().use { response ->
                onEvent(ProviderEvent.ResponseHeaders(response.code))
                runController.throwIfCancelled()
                if (!response.isSuccessful) {
                    throw AgentModelFailure.http(
                        response.code,
                        response.peekBody(16_384).string(),
                        includeParameterDetails = true,
                        diagnosticContext = diagnosticContext,
                    )
                }
                val assistant = GeminiInteractionsStream(
                    onEvent = onEvent,
                    pendingSuggestions = pendingSuggestions,
                    mediaUriResolver = mediaUriResolver,
                    collectSearchSuggestions = collectSearchSuggestions,
                ).read(response.body.byteStream(), runController)
                onEvent(ProviderEvent.Completed(assistant.optString("finish_reason")))
                return ProviderResponse(assistant)
            }
        } catch (failure: Throwable) {
            runController.throwIfCancelled()
            throw failure
        } finally {
            binding.close()
        }
    }

    private fun completeBackground(
        request: ProviderRequest,
        config: AgentModelClient.ModelConfig,
        pendingSuggestions: JSONArray,
        collectSearchSuggestions: Boolean,
        mediaUriResolver: (String, String) -> String?,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
        pollDelay: (Long) -> Unit,
        maxPollDurationMs: Long,
        nowMs: () -> Long,
    ): ProviderResponse {
        val postHeaders = buildApiHeaders(config, request.sessionId, accept = "application/json", includeContentType = true)
        val requestBodyJson = GeminiInteractionsRequest.build(config, request.messages, request.effectiveTools, request.purpose)
        val payloadJson = requestBodyJson.toString()
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8).size
        val postDiagnosticContext = buildRequestDiagnosticContext(config, requestBodyJson, payloadBytes, phase = "bg_post")
        val postRequest = Request.Builder()
            .url(ProviderUrls.geminiInteractionsUrl(config.baseUrl))
            .headers(postHeaders)
            .post(payloadJson.toRequestBody(jsonMediaType))
            .build()
        val httpClient = AgentHttpClient.modelClient(request.purpose)
        var activeInteractionId: String? = null
        var pollingActive = false
        try {
            runController.throwIfCancelled()
            onEvent(ProviderEvent.RequestStarted)
            var interaction = executeJsonRequest(
                client = httpClient,
                request = postRequest,
                runController = runController,
                diagnosticContext = postDiagnosticContext,
                onHeaders = { code -> onEvent(ProviderEvent.ResponseHeaders(code)) },
            )
            activeInteractionId = interaction.optString("id").trim().ifBlank { null }

            val deadlineMs = nowMs() + maxPollDurationMs
            var pollAttempt = 0
            pollingActive = interaction.optString("status").trim().lowercase() in POLLING_STATUSES
            while (pollingActive) {
                val interactionId = activeInteractionId ?: throw AgentModelFailure(
                    "GEMINI_STREAM_INVALID",
                    false,
                    "Gemini 后台任务缺少任务标识。",
                )
                if (nowMs() >= deadlineMs || pollAttempt >= MAX_BACKGROUND_POLL_ATTEMPTS) {
                    pollingActive = false
                    cancelInteractionBestEffort(config, request.sessionId, interactionId)
                    throw AgentModelFailure("MODEL_TIMEOUT", true, "Gemini 后台媒体生成等待超时，请稍后重试。")
                }
                val delayMs = when (pollAttempt) {
                    0 -> 2_000L
                    1 -> 3_000L
                    else -> 5_000L
                }
                pollDelay(delayMs)
                runController.throwIfCancelled()
                pollAttempt++

                val pollHeaders = buildApiHeaders(config, request.sessionId, accept = "application/json", includeContentType = false)
                val pollRequest = Request.Builder()
                    .url(ProviderUrls.geminiInteractionGetUrl(config.baseUrl, interactionId))
                    .headers(pollHeaders)
                    .get()
                    .build()
                val pollDiagnosticContext =
                    "provider=gemini_interactions phase=bg_poll model=${config.model.trim().removePrefix("models/")} pollAttempt=$pollAttempt"
                interaction = executeJsonRequest(
                    client = httpClient,
                    request = pollRequest,
                    runController = runController,
                    diagnosticContext = pollDiagnosticContext,
                )
                activeInteractionId = interaction.optString("id").trim().ifBlank { activeInteractionId }
                pollingActive = interaction.optString("status").trim().lowercase() in POLLING_STATUSES
            }

            val assistant = GeminiInteractionsStream.parseCompletedInteraction(
                interaction = interaction,
                onEvent = onEvent,
                pendingSuggestions = pendingSuggestions,
                mediaUriResolver = mediaUriResolver,
                collectSearchSuggestions = collectSearchSuggestions,
            )
            onEvent(ProviderEvent.Completed(assistant.optString("finish_reason")))
            return ProviderResponse(assistant)
        } catch (failure: Throwable) {
            val isCancelled = failure is AgentRunCancelledException ||
                failure is CancellationException ||
                runController.isCancelled
            if (isCancelled) {
                if (pollingActive) {
                    activeInteractionId?.let { id ->
                        cancelInteractionBestEffort(config, request.sessionId, id)
                    }
                }
                if (failure is CancellationException) throw failure
                runController.throwIfCancelled()
            }
            throw failure
        }
    }

    private fun executeJsonRequest(
        client: OkHttpClient,
        request: Request,
        runController: AgentRunController,
        diagnosticContext: String = "",
        onHeaders: ((Int) -> Unit)? = null,
    ): JSONObject {
        val call = client.newCall(request)
        val binding = runController.register { call.cancel() }
        try {
            runController.throwIfCancelled()
            call.execute().use { response ->
                onHeaders?.invoke(response.code)
                runController.throwIfCancelled()
                if (!response.isSuccessful) {
                    throw AgentModelFailure.http(
                        response.code,
                        response.peekBody(16_384).string(),
                        includeParameterDetails = true,
                        diagnosticContext = diagnosticContext,
                    )
                }
                val rawBody = readBoundedBytes(response, MAX_POLL_JSON_BYTES, runController)
                    ?.toString(Charsets.UTF_8)
                    ?: throw AgentModelFailure("GEMINI_STREAM_INVALID", false, "Gemini 响应超过容量限制。")
                return runCatching { JSONObject(rawBody) }.getOrElse {
                    throw AgentModelFailure("GEMINI_STREAM_INVALID", false, "Gemini 响应不是有效的 JSON 对象。")
                }
            }
        } finally {
            binding.close()
        }
    }

    internal fun buildRequestDiagnosticContext(
        config: AgentModelClient.ModelConfig,
        body: JSONObject,
        payloadBytes: Int,
        phase: String = "stream_post",
    ): String {
        val input = body.optJSONArray("input")
        val inputCount = input?.length() ?: 0
        val stepTypes = if (input != null && inputCount > 0) {
            (0 until inputCount).joinToString(",") { index ->
                val step = input.optJSONObject(index)
                val type = step?.optString("type").orEmpty().ifBlank { "?" }
                val sigFlag = if (step?.optString("signature")?.isNotBlank() == true) "+sig" else ""
                "$type$sigFlag"
            }
        } else {
            "none"
        }
        val toolCount = body.optJSONArray("tools")?.length() ?: 0
        val generation = body.optJSONObject("generation_config")
        val toolChoice = generation?.optString("tool_choice").orEmpty().ifBlank { "none" }
        val thinkingLevel = generation?.optString("thinking_level").orEmpty().ifBlank { "default" }
        val model = config.model.trim().removePrefix("models/")
        return "provider=gemini_interactions phase=$phase model=$model payloadBytes=$payloadBytes " +
            "inputSteps=$inputCount tools=$toolCount toolChoice=$toolChoice thinking=$thinkingLevel stepTypes=$stepTypes"
    }

    private fun cancelInteractionBestEffort(
        config: AgentModelClient.ModelConfig,
        sessionId: String,
        interactionId: String,
    ) {
        runCatching {
            val headers = buildApiHeaders(config, sessionId, accept = "application/json", includeContentType = true)
            val cancelRequest = Request.Builder()
                .url(ProviderUrls.geminiInteractionCancelUrl(config.baseUrl, interactionId))
                .headers(headers)
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            cancelClient.newCall(cancelRequest).execute().use { /* best-effort cancel */ }
        }
    }

    internal fun resolveMediaUri(
        uri: String,
        mimeType: String,
        config: AgentModelClient.ModelConfig,
        sessionId: String,
        runController: AgentRunController,
        pollDelay: (Long) -> Unit = runController::awaitRetryDelay,
    ): String? {
        val trimmed = uri.trim()
        if (trimmed.isBlank()) return null
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            val comma = trimmed.indexOf(',')
            if (comma <= 5) return null
            val header = trimmed.substring(5, comma)
            val dataMime = header.substringBefore(';').ifBlank { mimeType }
            val b64 = trimmed.substring(comma + 1)
            return InlineGeneratedMediaStore.persistBase64(dataMime, b64)
        }
        val normalizedFilePath = trimmed.removePrefix("/")
        if (normalizedFilePath.startsWith("files/", ignoreCase = true)) {
            val fileId = normalizedFilePath.substringAfter('/').trim()
            if (fileId.isBlank() || fileId.contains("..") || fileId.contains('?') || fileId.contains('#')) {
                return null
            }
            return resolveGeminiFile(fileId, mimeType, config, sessionId, runController, pollDelay)
        }
        val targetUrl = trimmed.toHttpUrlOrNull() ?: return null
        if (targetUrl.scheme != "https" && targetUrl.scheme != "http") return null
        return downloadMediaUrl(targetUrl, mimeType, config, sessionId, runController)
    }

    private fun resolveGeminiFile(
        fileId: String,
        fallbackMimeType: String,
        config: AgentModelClient.ModelConfig,
        sessionId: String,
        runController: AgentRunController,
        pollDelay: (Long) -> Unit,
    ): String? {
        var resolvedMime = fallbackMimeType
        val metaUrl = ProviderUrls.geminiFileUrl(config.baseUrl, fileId)
        for (attempt in 0 until MAX_FILE_POLL_ATTEMPTS) {
            runController.throwIfCancelled()
            val metaHeaders = buildApiHeaders(config, sessionId, accept = "application/json", includeContentType = false)
            val metaRequest = Request.Builder().url(metaUrl).headers(metaHeaders).get().build()
            val call = mediaDownloadClient.newCall(metaRequest)
            val binding = runController.register { call.cancel() }
            val state = try {
                call.execute().use { response ->
                    runController.throwIfCancelled()
                    if (!response.isSuccessful) return null
                    val body = readBoundedBytes(response, 1024 * 1024, runController)
                        ?.toString(Charsets.UTF_8) ?: return null
                    val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
                    val fileObj = json.optJSONObject("file") ?: json
                    val metaMime = fileObj.optString("mimeType").ifBlank { fileObj.optString("mime_type") }
                    if (metaMime.isNotBlank()) resolvedMime = metaMime
                    fileObj.optString("state").trim().uppercase()
                }
            } finally {
                binding.close()
            }
            when (state) {
                "", "ACTIVE" -> break
                "FAILED" -> throw AgentModelFailure("PROVIDER_STREAM_ERROR", false, "Gemini 生成的媒体文件处理失败。")
                "PROCESSING" -> {
                    if (attempt == MAX_FILE_POLL_ATTEMPTS - 1) return null
                    pollDelay(FILE_POLL_DELAY_MS)
                }
                else -> break
            }
        }
        val downloadUrl = ProviderUrls.geminiFileDownloadUrl(config.baseUrl, fileId).toHttpUrlOrNull() ?: return null
        return downloadMediaUrl(downloadUrl, resolvedMime, config, sessionId, runController)
    }

    private fun downloadMediaUrl(
        initialUrl: HttpUrl,
        fallbackMimeType: String,
        config: AgentModelClient.ModelConfig,
        sessionId: String,
        runController: AgentRunController,
    ): String? {
        var currentUrl = initialUrl
        for (hop in 0..MAX_MEDIA_REDIRECTS) {
            runController.throwIfCancelled()
            val headersBuilder = Headers.Builder()
                .set("User-Agent", "Eta")
                .set("Accept", "*/*")
            if (shouldAttachGeminiApiKey(currentUrl, config.baseUrl)) {
                if (config.apiKey.isNotBlank()) headersBuilder.add("x-goog-api-key", config.apiKey)
                ProviderRequestHeaders.mergeInto(headersBuilder, config.baseUrl, config.customHeaders, sessionId)
                headersBuilder.set("Accept", "*/*")
            }
            val httpRequest = Request.Builder()
                .url(currentUrl)
                .headers(headersBuilder.build())
                .get()
                .build()
            val call = mediaDownloadClient.newCall(httpRequest)
            val binding = runController.register { call.cancel() }
            try {
                call.execute().use { response ->
                    runController.throwIfCancelled()
                    if (response.code in REDIRECT_STATUSES) {
                        val location = response.header("Location")?.trim().orEmpty()
                        if (location.isBlank() || hop == MAX_MEDIA_REDIRECTS) return null
                        currentUrl = currentUrl.resolve(location) ?: return null
                        if (currentUrl.scheme != "https" && currentUrl.scheme != "http") return null
                        return@use
                    }
                    if (!response.isSuccessful) return null
                    val headerMime = response.header("Content-Type")?.substringBefore(';')?.trim().orEmpty()
                    val effectiveMime = if (
                        headerMime.startsWith("image/", ignoreCase = true) ||
                        headerMime.startsWith("video/", ignoreCase = true) ||
                        headerMime.startsWith("audio/", ignoreCase = true)
                    ) {
                        headerMime
                    } else {
                        fallbackMimeType
                    }
                    val maxBytes = if (InlineGeneratedMediaStore.isVideoMedia(effectiveMime)) {
                        InlineGeneratedMediaStore.MAX_GENERATED_VIDEO_BYTES
                    } else {
                        InlineGeneratedMediaStore.MAX_GENERATED_IMAGE_BYTES
                    }
                    val bytes = readBoundedBytes(response, maxBytes, runController) ?: return null
                    return InlineGeneratedMediaStore.persistBytes(effectiveMime, bytes)
                }
            } finally {
                binding.close()
            }
        }
        return null
    }

    internal fun shouldAttachGeminiApiKey(targetUrl: HttpUrl, configuredBaseUrl: String): Boolean {
        if (targetUrl.host.equals("generativelanguage.googleapis.com", ignoreCase = true)) {
            return targetUrl.isHttps
        }
        val base = configuredBaseUrl.trim().toHttpUrlOrNull() ?: return false
        return targetUrl.scheme.equals(base.scheme, ignoreCase = true) &&
            targetUrl.host.equals(base.host, ignoreCase = true) &&
            targetUrl.port == base.port
    }

    private fun buildApiHeaders(
        config: AgentModelClient.ModelConfig,
        sessionId: String,
        accept: String,
        includeContentType: Boolean,
    ): Headers = Headers.Builder().apply {
        if (config.apiKey.isNotBlank()) add("x-goog-api-key", config.apiKey)
        ProviderRequestHeaders.mergeInto(this, config.baseUrl, config.customHeaders, sessionId)
        if (includeContentType) set("Content-Type", "application/json; charset=utf-8")
        set("Accept", accept)
    }.build()

    private fun readBoundedBytes(
        response: Response,
        maxBytes: Int,
        runController: AgentRunController,
    ): ByteArray? {
        val contentLength = response.header("Content-Length")?.toLongOrNull()
        if (contentLength != null && contentLength > maxBytes.toLong()) return null
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        response.body.byteStream().use { input ->
            while (true) {
                runController.throwIfCancelled()
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    }
}
