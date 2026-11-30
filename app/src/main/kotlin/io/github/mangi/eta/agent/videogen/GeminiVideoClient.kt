package io.github.mangi.eta.agent.videogen

import io.github.mangi.eta.agent.imagegen.ImageGenInputImage
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.CustomHeaderFilter
import io.github.mangi.eta.agent.model.provider.ProviderUrls
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenModelPresets
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal data class GeminiVideoConnection(
    val baseUrl: String,
    val apiKey: String,
    val customHeaders: List<CustomHeader> = emptyList(),
) {
    override fun toString(): String =
        "GeminiVideoConnection(baseUrl=$baseUrl, hasApiKey=${apiKey.isNotBlank()}, customHeaders=${customHeaders.size})"
}

internal data class GeminiVideoGenerateParams(
    val model: String,
    val prompt: String,
    val aspectRatio: String = "16:9",
    val durationSeconds: Int? = null,
    val resolution: String? = null,
    val count: Int = 1,
    val startFrame: ImageGenInputImage? = null,
    val endFrame: ImageGenInputImage? = null,
    val referenceImages: List<ImageGenInputImage> = emptyList(),
)

internal data class GeminiVideoEditOrExtendParams(
    val action: String,
    val model: String,
    val prompt: String,
    val sourceLocalFile: File,
    val sourceMimeType: String = "video/mp4",
    val sourceRemoteFileId: String? = null,
    val referenceImages: List<ImageGenInputImage> = emptyList(),
    val aspectRatio: String? = null,
    val durationSeconds: Int? = null,
    val resolution: String? = null,
)

internal data class GeminiDownloadedVideo(
    val tempFile: File,
    val bytes: Long,
    val mimeType: String,
    val remoteMediaId: String? = null,
)

internal class GeminiVideoException(
    val code: String,
    override val message: String,
    val httpCode: Int? = null,
    val remediationHint: String? = null,
) : RuntimeException(message)

/**
 * Google Gemini 原生视频协议客户端（同时兼容官方 Google Gemini API 与 `aistudio2api` 代理）：
 * - `generate`：`POST /v1beta/models/{model}:predictLongRunning` + 轮询 `GET /v1beta/{operationName}` + 流式下载；
 * - `edit` / `extend`：Gemini Files API 可续传流式上传（`POST /upload/v1beta/files`）+ `POST /v1beta/models/{model}:streamGenerateContent?alt=sse`（同时兼容 SSE 与 JSON 响应）；
 * - 所有付费/生成请求禁止自动重试（`retryOnConnectionFailure(false)`）与自动重定向；下载仅在最多 3 跳安全重定向下流式落盘，绝不将整段视频装入内存。
 */
internal object GeminiVideoClient {
    internal const val DEFAULT_POLL_INTERVAL_MS = 3_000L
    internal const val DEFAULT_MAX_POLL_DURATION_MS = 600_000L
    private const val FILE_PROCESSING_MAX_WAIT_MS = 120_000L
    private const val MAX_REDIRECTS = 3
    private const val MAX_CONSECUTIVE_POLL_IO_ERRORS = 3
    private const val MAX_VIDEO_DOWNLOAD_BYTES = 250L * 1024L * 1024L
    private const val MAX_VIDEO_UPLOAD_BYTES = 250L * 1024L * 1024L
    private const val MAX_JSON_RESPONSE_BYTES = 16 * 1024 * 1024
    private const val MAX_STREAM_EVENT_BYTES = 80 * 1024 * 1024
    private const val MAX_ERROR_BODY_BYTES = 16 * 1024
    private const val IO_BUFFER_BYTES = 64 * 1024
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val SAFE_TOKEN_REGEX = Regex("[A-Za-z0-9._:-]{1,64}")
    private val FILE_PATH_REGEX = Regex("(?:^|/)v1(?:beta)?/files/([A-Za-z0-9._-]+)(?::download)?/?$")
    private val RAW_FILE_ID_REGEX = Regex("^files/([A-Za-z0-9._-]+)(?::download)?$")
    private val DATA_VIDEO_REGEX = Regex(
        "data:(video/[A-Za-z0-9.+-]+);base64,([A-Za-z0-9+/=\\r\\n]+)",
        RegexOption.IGNORE_CASE,
    )
    private val HTML_VIDEO_SRC_REGEX = Regex(
        "<(?:video|source)\\b[^>]*\\bsrc\\s*=\\s*[\"']([^\"'<>\\s]+)[\"']",
        RegexOption.IGNORE_CASE,
    )
    private val MARKDOWN_VIDEO_URL_REGEX = Regex(
        "!?\\[[^\\]]*\\]\\((https?://[^)\\s]+(?:\\.(?:mp4|webm|mov)|:download\\?alt=media)[^)\\s]*)\\)",
        RegexOption.IGNORE_CASE,
    )
    private val SECRET_REDACT_REGEX = Regex(
        "(?:AIza[0-9A-Za-z_-]{16,}|Bearer\\s+[A-Za-z0-9._~+/=-]{8,}|sk-[A-Za-z0-9_-]{12,})",
        RegexOption.IGNORE_CASE,
    )

    internal val lroHttpClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal val streamHttpClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(480, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal val downloadHttpClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun generateVideo(
        connection: GeminiVideoConnection,
        params: GeminiVideoGenerateParams,
        tempFileFactory: () -> File,
        runController: AgentRunController? = null,
        lroClient: OkHttpClient = lroHttpClient,
        downloadClient: OkHttpClient = downloadHttpClient,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        maxPollDurationMs: Long = DEFAULT_MAX_POLL_DURATION_MS,
    ): List<GeminiDownloadedVideo> {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val model = params.model.trim()
        if (model.isEmpty()) {
            throw GeminiVideoException("VIDEO_GEN_MISSING_MODEL", "未配置 Google Gemini 视频模型 ID")
        }
        val prompt = params.prompt.trim()
        if (prompt.isEmpty()) {
            throw GeminiVideoException("EMPTY_PROMPT", "视频生成提示词不能为空")
        }
        val capability = VideoGenModelPresets.resolveCapability(VideoGenBackend.GEMINI, model)
        if (params.endFrame != null && !capability.supportsEndFrame) {
            throw GeminiVideoException(
                code = "END_FRAME_UNSUPPORTED",
                message = "当前模型（$model）不支持尾帧（end_frame）参数，请省略尾帧或切换至 Veo 模型",
            )
        }
        if (params.referenceImages.size > capability.maxReferenceImages) {
            throw GeminiVideoException(
                code = "TOO_MANY_REFERENCE_IMAGES",
                message = "当前模型（$model）最多支持 ${capability.maxReferenceImages} 张参考图，本次传入了 ${params.referenceImages.size} 张",
            )
        }

        val normalizedParams = params.copy(
            model = model,
            prompt = prompt,
            count = params.count.coerceIn(1, 4),
        )
        val submitUrl = parseRequiredUrl(ProviderUrls.geminiPredictLongRunningUrl(connection.baseUrl, model))
        val bodyJson = buildPredictLongRunningBody(normalizedParams).toString()
        val submitReq = Request.Builder()
            .url(submitUrl)
            .apply { applyGeminiAuthHeaders(this, submitUrl, connection.baseUrl, connection.apiKey, connection.customHeaders) }
            .header("Content-Type", "application/json; charset=utf-8")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val initialText = executeForJsonBody(submitReq, "Gemini 视频提交", runController, lroClient)
        val initialJson = parseJsonObject(initialText, "Gemini 视频提交响应格式无效")
        if (initialJson.has("error") && !initialJson.isNull("error")) {
            throw buildOperationError(initialJson.optJSONObject("error"))
        }

        val finalJson = if (initialJson.optBoolean("done", false)) {
            initialJson
        } else {
            val operationName = initialJson.optString("name").trim()
            if (operationName.isEmpty()) {
                throw GeminiVideoException("GEMINI_VIDEO_INVALID_OPERATION", "服务端未返回有效的异步任务名称（name）")
            }
            validateOperationName(operationName)
            pollVideoOperation(
                connection = connection,
                operationName = operationName,
                runController = runController,
                lroClient = lroClient,
                pollIntervalMs = pollIntervalMs,
                maxPollDurationMs = maxPollDurationMs,
            )
        }

        return materializeOperationVideos(
            connection = connection,
            operationJson = finalJson,
            tempFileFactory = tempFileFactory,
            runController = runController,
            downloadClient = downloadClient,
        )
    }

    fun editOrExtendVideo(
        connection: GeminiVideoConnection,
        params: GeminiVideoEditOrExtendParams,
        tempFileFactory: () -> File,
        runController: AgentRunController? = null,
        streamClient: OkHttpClient = streamHttpClient,
        downloadClient: OkHttpClient = downloadHttpClient,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    ): List<GeminiDownloadedVideo> {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val action = params.action.trim().lowercase()
        if (action != "edit" && action != "extend") {
            throw GeminiVideoException("UNSUPPORTED_ACTION", "不支持的 Gemini 视频编辑动作：$action")
        }
        val model = params.model.trim()
        if (model.isEmpty()) {
            throw GeminiVideoException("VIDEO_GEN_MISSING_MODEL", "未配置 Google Gemini 视频模型 ID")
        }
        val prompt = params.prompt.trim()
        if (prompt.isEmpty()) {
            throw GeminiVideoException("EMPTY_PROMPT", "视频提示词不能为空")
        }
        val capability = VideoGenModelPresets.resolveCapability(VideoGenBackend.GEMINI, model)
        if (params.referenceImages.size > capability.maxReferenceImages) {
            throw GeminiVideoException(
                code = "TOO_MANY_REFERENCE_IMAGES",
                message = "当前模型（$model）最多支持 ${capability.maxReferenceImages} 张参考图，本次传入了 ${params.referenceImages.size} 张",
            )
        }
        val normalizedParams = params.copy(action = action, model = model, prompt = prompt)

        val remoteId = normalizedParams.sourceRemoteFileId?.trim()?.takeIf { it.startsWith("files/") }
        if (remoteId != null) {
            val reusedUri = canonicalFileUri(remoteId)
            try {
                return callEditOrExtendGenerateContent(
                    connection = connection,
                    params = normalizedParams,
                    fileUri = reusedUri,
                    tempFileFactory = tempFileFactory,
                    runController = runController,
                    streamClient = streamClient,
                    downloadClient = downloadClient,
                )
            } catch (err: GeminiVideoException) {
                if (err.httpCode !in setOf(400, 403, 404) || !normalizedParams.sourceLocalFile.isFile) {
                    throw err
                }
                // 远端文件已过期或跨端点不可用时，自动回退为流式重新上传本地视频文件并执行一次。
            }
        }

        val uploadedUri = uploadGeminiFileResumable(
            connection = connection,
            file = normalizedParams.sourceLocalFile,
            mimeType = normalizedParams.sourceMimeType.ifBlank { "video/mp4" },
            runController = runController,
            httpClient = streamClient,
            pollIntervalMs = pollIntervalMs,
        )
        return callEditOrExtendGenerateContent(
            connection = connection,
            params = normalizedParams,
            fileUri = uploadedUri,
            tempFileFactory = tempFileFactory,
            runController = runController,
            streamClient = streamClient,
            downloadClient = downloadClient,
        )
    }

    internal fun uploadGeminiFileResumable(
        connection: GeminiVideoConnection,
        file: File,
        mimeType: String,
        runController: AgentRunController? = null,
        httpClient: OkHttpClient = streamHttpClient,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    ): String {
        runController?.throwIfCancelled()
        validateConnection(connection)
        if (!file.isFile || !file.canRead()) {
            throw GeminiVideoException("VIDEO_SOURCE_NOT_FOUND", "找不到要上传的本地源视频文件")
        }
        val size = file.length()
        if (size <= 0L || size > MAX_VIDEO_UPLOAD_BYTES) {
            throw GeminiVideoException("VIDEO_SOURCE_TOO_LARGE", "源视频体积无效或超出限制（最大 250MB）")
        }
        val effectiveMime = mimeType.trim().ifEmpty { "video/mp4" }
        val displayName = file.name.ifBlank { "source_video.mp4" }

        val startUrl = parseRequiredUrl(ProviderUrls.geminiFileUploadUrl(connection.baseUrl))
        val metadataBody = JSONObject()
            .put(
                "file",
                JSONObject()
                    .put("displayName", displayName)
                    .put("mimeType", effectiveMime),
            )
            .toString()
        val startReq = Request.Builder()
            .url(startUrl)
            .apply { applyGeminiAuthHeaders(this, startUrl, connection.baseUrl, connection.apiKey, connection.customHeaders) }
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Header-Content-Length", size.toString())
            .header("X-Goog-Upload-Header-Content-Type", effectiveMime)
            .header("X-Goog-Upload-File-Name", sanitizeHeaderFileName(displayName))
            .header("Content-Type", "application/json; charset=utf-8")
            .post(metadataBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val rawUploadUrl = executeCancellableCall(httpClient, startReq, runController).use { response ->
            checkNoRedirectAndSuccess(response, "Gemini 文件上传初始化", runController)
            response.header("X-Goog-Upload-URL")?.trim().orEmpty()
        }
        if (rawUploadUrl.isEmpty()) {
            throw GeminiVideoException("GEMINI_UPLOAD_MISSING_URL", "Gemini 文件上传初始化未返回 X-Goog-Upload-URL")
        }
        val uploadUrl = resolveUploadSessionUrl(rawUploadUrl, connection.baseUrl)
        val baseUrlObj = parseRequiredUrl(connection.baseUrl)

        val uploadReqBuilder = Request.Builder()
            .url(uploadUrl)
            .header("X-Goog-Upload-Offset", "0")
            .header("X-Goog-Upload-Command", "upload, finalize")
            .header("Content-Type", effectiveMime)
            .post(file.asRequestBody(effectiveMime.toMediaType()))
        if (shouldAttachAuthForTarget(uploadUrl, baseUrlObj)) {
            applyGeminiAuthHeaders(uploadReqBuilder, uploadUrl, connection.baseUrl, connection.apiKey, connection.customHeaders)
        }

        val finalizeText = executeForJsonBody(uploadReqBuilder.build(), "Gemini 文件上传", runController, httpClient)
        val finalizeJson = parseJsonObject(finalizeText, "Gemini 文件上传响应格式无效")
        val fileObj = finalizeJson.optJSONObject("file") ?: finalizeJson
        val fileName = fileObj.optString("name").trim()
        val rawUri = fileObj.optString("uri").trim()
        val state = fileObj.optString("state").trim()

        if (state.equals("PROCESSING", ignoreCase = true) && fileName.isNotEmpty()) {
            awaitUploadedFileActive(
                connection = connection,
                fileName = fileName,
                runController = runController,
                httpClient = httpClient,
                pollIntervalMs = pollIntervalMs,
            )
        } else if (state.equals("FAILED", ignoreCase = true)) {
            throw GeminiVideoException("GEMINI_FILE_PROCESSING_FAILED", "上传的源视频在服务端处理失败")
        }

        val resolvedUri = rawUri.ifEmpty {
            if (fileName.isNotEmpty()) canonicalFileUri(fileName) else ""
        }
        if (resolvedUri.isEmpty()) {
            throw GeminiVideoException("GEMINI_UPLOAD_MISSING_URI", "Gemini 文件上传完成但未返回有效 file.uri / file.name")
        }
        return resolvedUri
    }

    internal fun buildPredictLongRunningBody(params: GeminiVideoGenerateParams): JSONObject {
        val instance = JSONObject().put("prompt", params.prompt)
        params.startFrame?.let { frame ->
            instance.put("image", encodeVideoImageInput(frame))
        }
        params.endFrame?.let { frame ->
            instance.put("lastFrame", encodeVideoImageInput(frame))
        }
        if (params.referenceImages.isNotEmpty()) {
            val refs = JSONArray()
            params.referenceImages.forEach { ref ->
                refs.put(
                    JSONObject()
                        .put("image", encodeVideoImageInput(ref))
                        .put("referenceType", "asset"),
                )
            }
            instance.put("referenceImages", refs)
        }

        val parameters = JSONObject()
            .put("numberOfVideos", params.count.coerceIn(1, 4))
        params.aspectRatio.trim().takeIf { it.isNotEmpty() }?.let {
            parameters.put("aspectRatio", it)
        }
        params.durationSeconds?.takeIf { it > 0 }?.let {
            parameters.put("durationSeconds", it)
        }
        params.resolution?.trim()?.takeIf { it.isNotEmpty() }?.let {
            parameters.put("resolution", it)
        }

        return JSONObject()
            .put("instances", JSONArray().put(instance))
            .put("parameters", parameters)
    }

    internal fun buildEditOrExtendBody(
        params: GeminiVideoEditOrExtendParams,
        fileUri: String,
    ): JSONObject {
        val parts = JSONArray().apply {
            put(
                JSONObject().put(
                    "fileData",
                    JSONObject()
                        .put("mimeType", params.sourceMimeType.ifBlank { "video/mp4" })
                        .put("fileUri", fileUri),
                ),
            )
            params.referenceImages.forEach { ref ->
                put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", ref.mimeType)
                            .put("data", ref.toBase64()),
                    ),
                )
            }
            put(JSONObject().put("text", params.prompt))
        }

        val genConfig = JSONObject()
            .put("videoConfig", JSONObject().put("task", params.action.lowercase()))

        val videoFormat = JSONObject()
        params.aspectRatio?.trim()?.takeIf { it.isNotEmpty() }?.let {
            videoFormat.put("aspectRatio", it)
        }
        params.durationSeconds?.takeIf { it > 0 }?.let {
            videoFormat.put("duration", "${it}s")
        }
        params.resolution?.trim()?.takeIf { it.isNotEmpty() }?.let {
            videoFormat.put("resolution", it)
        }
        if (videoFormat.length() > 0) {
            genConfig.put("responseFormat", JSONObject().put("video", videoFormat))
        }

        return JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", genConfig)
    }

    internal fun applyGeminiAuthHeaders(
        builder: Request.Builder,
        url: HttpUrl,
        @Suppress("UNUSED_PARAMETER") baseUrl: String,
        apiKey: String,
        customHeaders: List<CustomHeader>,
    ): Request.Builder {
        val merged = Headers.Builder()
        CustomHeaderFilter.mergeInto(merged, customHeaders)
        merged.build().forEach { (name, value) ->
            if (!name.equals("content-type", ignoreCase = true)) {
                builder.header(name, value)
            }
        }
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isNotEmpty()) {
            builder.header("x-goog-api-key", trimmedKey)
            if (!ProviderUrls.isOfficialGeminiHost(url.host)) {
                builder.header("Authorization", "Bearer $trimmedKey")
            }
        }
        return builder
    }

    internal fun resolveDownloadUrl(rawUri: String, baseUrl: String): HttpUrl {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty() || trimmed.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            throw GeminiVideoException("GEMINI_INVALID_DOWNLOAD_URL", "服务端返回的视频下载地址无效")
        }
        val baseHttp = parseRequiredUrl(baseUrl)
        val rawFileMatch = RAW_FILE_ID_REGEX.matchEntire(trimmed)
        if (rawFileMatch != null) {
            return parseRequiredUrl(ProviderUrls.geminiFileDownloadUrl(baseUrl, rawFileMatch.groupValues[1]))
        }
        if (trimmed.startsWith("/")) {
            return resolveRelativeAgainstBaseRoot(trimmed, baseUrl)
        }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw GeminiVideoException("GEMINI_INVALID_DOWNLOAD_URL", "服务端返回的视频下载地址格式无效")
        val filePathMatch = FILE_PATH_REGEX.find(parsed.encodedPath)
        if (filePathMatch != null) {
            val fileId = filePathMatch.groupValues[1]
            val parsedIsOfficial = ProviderUrls.isOfficialGeminiHost(parsed.host)
            val baseIsOfficial = ProviderUrls.isOfficialGeminiHost(baseHttp.host)
            if (parsedIsOfficial && !baseIsOfficial) {
                return parseRequiredUrl(ProviderUrls.geminiFileDownloadUrl(baseUrl, fileId))
            }
            if (!parsed.encodedPath.endsWith(":download") &&
                (parsedIsOfficial || isLoopbackHost(parsed.host) || shouldAttachAuthForTarget(parsed, baseHttp))
            ) {
                return parseRequiredUrl(ProviderUrls.geminiFileDownloadUrl(baseUrl, fileId))
            }
        }
        if (isLoopbackHost(parsed.host) && !isLoopbackHost(baseHttp.host)) {
            return rewriteLoopbackOrigin(parsed, baseUrl)
        }
        return parsed
    }

    internal fun resolveUploadSessionUrl(rawUploadUrl: String, baseUrl: String): HttpUrl {
        val trimmed = rawUploadUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            throw GeminiVideoException("GEMINI_UPLOAD_INVALID_URL", "服务端返回的上传会话地址无效")
        }
        val baseHttp = parseRequiredUrl(baseUrl)
        val resolved = if (trimmed.startsWith("/")) {
            resolveRelativeAgainstBaseRoot(trimmed, baseUrl)
        } else {
            val parsed = trimmed.toHttpUrlOrNull()
                ?: throw GeminiVideoException("GEMINI_UPLOAD_INVALID_URL", "服务端返回的上传会话地址格式无效")
            if (isLoopbackHost(parsed.host) && !isLoopbackHost(baseHttp.host)) {
                rewriteLoopbackOrigin(parsed, baseUrl)
            } else {
                parsed
            }
        }
        ImageGenSettingsRepository.validateEndpointUrl(resolved.toString())?.let { err ->
            throw GeminiVideoException("GEMINI_UPLOAD_INVALID_URL", err)
        }
        return resolved
    }

    internal fun extractRemoteFileId(uri: String?): String? {
        val trimmed = uri?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        RAW_FILE_ID_REGEX.matchEntire(trimmed)?.let { return "files/${it.groupValues[1]}" }
        val path = trimmed.toHttpUrlOrNull()?.encodedPath ?: trimmed.substringBefore('?')
        FILE_PATH_REGEX.find(path)?.let { return "files/${it.groupValues[1]}" }
        return null
    }

    private fun callEditOrExtendGenerateContent(
        connection: GeminiVideoConnection,
        params: GeminiVideoEditOrExtendParams,
        fileUri: String,
        tempFileFactory: () -> File,
        runController: AgentRunController?,
        streamClient: OkHttpClient,
        downloadClient: OkHttpClient,
    ): List<GeminiDownloadedVideo> {
        val url = parseRequiredUrl(ProviderUrls.geminiStreamGenerateContentUrl(connection.baseUrl, params.model))
        val bodyJson = buildEditOrExtendBody(params, fileUri).toString()
        val request = Request.Builder()
            .url(url)
            .apply { applyGeminiAuthHeaders(this, url, connection.baseUrl, connection.apiKey, connection.customHeaders) }
            .header("Accept", "text/event-stream, application/json")
            .header("Content-Type", "application/json; charset=utf-8")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val label = if (params.action == "edit") "Gemini 视频编辑" else "Gemini 视频续写"
        val results = mutableListOf<GeminiDownloadedVideo>()
        val seenUris = LinkedHashSet<String>()
        var blockReason: String? = null
        var abnormalFinishReason: String? = null
        try {
            executeCancellableCall(streamClient, request, runController).use { response ->
                checkNoRedirectAndSuccess(response, label, runController)
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("text/event-stream")) {
                    parseSseVideoResponse(
                        response = response,
                        connection = connection,
                        tempFileFactory = tempFileFactory,
                        runController = runController,
                        downloadClient = downloadClient,
                        seenUris = seenUris,
                        results = results,
                        onBlockReason = { if (blockReason == null) blockReason = it },
                        onAbnormalFinish = { if (abnormalFinishReason == null) abnormalFinishReason = it },
                    )
                } else {
                    val rawText = readBoundedText(response, MAX_STREAM_EVENT_BYTES, runController)
                    val trimmed = rawText.trim()
                    when {
                        trimmed.startsWith("data:") || trimmed.startsWith("event:") -> {
                            parseSseLines(
                                lines = trimmed.lineSequence(),
                                connection = connection,
                                tempFileFactory = tempFileFactory,
                                runController = runController,
                                downloadClient = downloadClient,
                                seenUris = seenUris,
                                results = results,
                                onBlockReason = { if (blockReason == null) blockReason = it },
                                onAbnormalFinish = { if (abnormalFinishReason == null) abnormalFinishReason = it },
                            )
                        }
                        trimmed.startsWith("[") -> {
                            val arr = runCatching { JSONArray(trimmed) }.getOrElse {
                                throw GeminiVideoException("GEMINI_VIDEO_PARSE_ERROR", "$label 响应 JSON 数组解析失败")
                            }
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i) ?: continue
                                extractVideosFromGenerateContentJson(
                                    root = obj,
                                    connection = connection,
                                    tempFileFactory = tempFileFactory,
                                    runController = runController,
                                    downloadClient = downloadClient,
                                    seenUris = seenUris,
                                    results = results,
                                    onBlockReason = { if (blockReason == null) blockReason = it },
                                    onAbnormalFinish = { if (abnormalFinishReason == null) abnormalFinishReason = it },
                                )
                            }
                        }
                        else -> {
                            val obj = parseJsonObject(trimmed, "$label 响应格式无效")
                            extractVideosFromGenerateContentJson(
                                root = obj,
                                connection = connection,
                                tempFileFactory = tempFileFactory,
                                runController = runController,
                                downloadClient = downloadClient,
                                seenUris = seenUris,
                                results = results,
                                onBlockReason = { if (blockReason == null) blockReason = it },
                                onAbnormalFinish = { if (abnormalFinishReason == null) abnormalFinishReason = it },
                            )
                        }
                    }
                }
            }
            if (results.isEmpty()) {
                val reasonDetail = blockReason?.let { "（内容拦截：$it）" }
                    ?: abnormalFinishReason?.let { "（结束原因：$it）" }
                    ?: ""
                throw GeminiVideoException(
                    code = if (blockReason != null || abnormalFinishReason != null) {
                        "GEMINI_VIDEO_BLOCKED"
                    } else {
                        "GEMINI_VIDEO_EMPTY_OUTPUT"
                    },
                    message = "${label}未返回视频数据$reasonDetail，请检查模型是否支持该操作或调整提示词",
                )
            }
            return results
        } catch (throwable: Throwable) {
            cleanupDownloadedVideos(results)
            throw throwable
        }
    }

    private fun parseSseVideoResponse(
        response: Response,
        connection: GeminiVideoConnection,
        tempFileFactory: () -> File,
        runController: AgentRunController?,
        downloadClient: OkHttpClient,
        seenUris: MutableSet<String>,
        results: MutableList<GeminiDownloadedVideo>,
        onBlockReason: (String) -> Unit,
        onAbnormalFinish: (String) -> Unit,
    ) {
        val body = response.body
        BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
            val dataBuffer = StringBuilder()
            fun flushEvent() {
                if (dataBuffer.isEmpty()) return
                val payload = dataBuffer.toString().trim()
                dataBuffer.setLength(0)
                if (payload.isEmpty() || payload == "[DONE]") return
                val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return
                extractVideosFromGenerateContentJson(
                    root = obj,
                    connection = connection,
                    tempFileFactory = tempFileFactory,
                    runController = runController,
                    downloadClient = downloadClient,
                    seenUris = seenUris,
                    results = results,
                    onBlockReason = onBlockReason,
                    onAbnormalFinish = onAbnormalFinish,
                )
            }

            while (true) {
                runController?.throwIfCancelled()
                val line = reader.readLine() ?: break
                when {
                    line.isEmpty() -> flushEvent()
                    line.startsWith(":") -> Unit
                    line.startsWith("data:") -> {
                        val content = line.substring(5).removePrefix(" ")
                        if (dataBuffer.length + content.length > MAX_STREAM_EVENT_BYTES) {
                            throw GeminiVideoException("GEMINI_VIDEO_RESPONSE_TOO_LARGE", "服务端返回的视频流数据过大，超出本地安全限制")
                        }
                        if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                        dataBuffer.append(content)
                    }
                }
            }
            flushEvent()
        }
    }

    private fun parseSseLines(
        lines: Sequence<String>,
        connection: GeminiVideoConnection,
        tempFileFactory: () -> File,
        runController: AgentRunController?,
        downloadClient: OkHttpClient,
        seenUris: MutableSet<String>,
        results: MutableList<GeminiDownloadedVideo>,
        onBlockReason: (String) -> Unit,
        onAbnormalFinish: (String) -> Unit,
    ) {
        val dataBuffer = StringBuilder()
        fun flushEvent() {
            if (dataBuffer.isEmpty()) return
            val payload = dataBuffer.toString().trim()
            dataBuffer.setLength(0)
            if (payload.isEmpty() || payload == "[DONE]") return
            val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return
            extractVideosFromGenerateContentJson(
                root = obj,
                connection = connection,
                tempFileFactory = tempFileFactory,
                runController = runController,
                downloadClient = downloadClient,
                seenUris = seenUris,
                results = results,
                onBlockReason = onBlockReason,
                onAbnormalFinish = onAbnormalFinish,
            )
        }
        lines.forEach { line ->
            runController?.throwIfCancelled()
            when {
                line.isEmpty() -> flushEvent()
                line.startsWith(":") -> Unit
                line.startsWith("data:") -> {
                    val content = line.substring(5).removePrefix(" ")
                    if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                    dataBuffer.append(content)
                }
            }
        }
        flushEvent()
    }

    private fun extractVideosFromGenerateContentJson(
        root: JSONObject,
        connection: GeminiVideoConnection,
        tempFileFactory: () -> File,
        runController: AgentRunController?,
        downloadClient: OkHttpClient,
        seenUris: MutableSet<String>,
        results: MutableList<GeminiDownloadedVideo>,
        onBlockReason: (String) -> Unit,
        onAbnormalFinish: (String) -> Unit,
    ) {
        if (root.has("error") && !root.isNull("error")) {
            throw buildOperationError(root.optJSONObject("error"))
        }
        root.optJSONObject("promptFeedback")?.optString("blockReason")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            onBlockReason(it)
        }
        val candidates = root.optJSONArray("candidates") ?: return
        for (i in 0 until candidates.length()) {
            runController?.throwIfCancelled()
            val candidate = candidates.optJSONObject(i) ?: continue
            val finishReason = candidate.optString("finishReason").trim()
            if (finishReason.isNotEmpty() && finishReason !in NORMAL_FINISH_REASONS) {
                onAbnormalFinish(finishReason)
            }
            val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: continue
            for (j in 0 until parts.length()) {
                runController?.throwIfCancelled()
                val part = parts.optJSONObject(j) ?: continue
                if (part.optBoolean("thought", false)) continue

                val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                if (inline != null) {
                    val mime = inline.optString("mimeType").ifBlank { inline.optString("mime_type") }.trim()
                    val data = inline.optString("data").trim()
                    if (data.isNotEmpty() && isVideoInlinePart(mime, data)) {
                        val tempFile = tempFileFactory()
                        val written = decodeBase64ToFile(data, tempFile, MAX_VIDEO_DOWNLOAD_BYTES, runController)
                        val resolvedMime = normalizeVideoMime(mime, tempFile)
                        results += GeminiDownloadedVideo(
                            tempFile = tempFile,
                            bytes = written,
                            mimeType = resolvedMime,
                            remoteMediaId = null,
                        )
                        continue
                    }
                }

                val fileData = part.optJSONObject("fileData") ?: part.optJSONObject("file_data")
                if (fileData != null) {
                    val fileUri = fileData.optString("fileUri").ifBlank { fileData.optString("file_uri") }.trim()
                    val mime = fileData.optString("mimeType").ifBlank { fileData.optString("mime_type") }.trim()
                    if (fileUri.isNotEmpty() && isVideoFilePart(mime, fileUri) && seenUris.add(fileUri)) {
                        val tempFile = tempFileFactory()
                        val downloaded = downloadVideoToFile(
                            connection = connection,
                            rawUri = fileUri,
                            tempFile = tempFile,
                            runController = runController,
                            httpClient = downloadClient,
                            fallbackMimeType = mime.ifBlank { "video/mp4" },
                        )
                        results += downloaded
                        continue
                    }
                }

                val text = part.optString("text")
                if (text.isNotEmpty()) {
                    extractVideosFromText(
                        text = text,
                        connection = connection,
                        tempFileFactory = tempFileFactory,
                        runController = runController,
                        downloadClient = downloadClient,
                        seenUris = seenUris,
                        results = results,
                    )
                }
            }
        }
    }

    private fun extractVideosFromText(
        text: String,
        connection: GeminiVideoConnection,
        tempFileFactory: () -> File,
        runController: AgentRunController?,
        downloadClient: OkHttpClient,
        seenUris: MutableSet<String>,
        results: MutableList<GeminiDownloadedVideo>,
    ) {
        DATA_VIDEO_REGEX.findAll(text).forEach { match ->
            runController?.throwIfCancelled()
            val mime = match.groupValues[1].lowercase()
            val b64 = match.groupValues[2]
            val tempFile = tempFileFactory()
            val written = decodeBase64ToFile(b64, tempFile, MAX_VIDEO_DOWNLOAD_BYTES, runController)
            results += GeminiDownloadedVideo(
                tempFile = tempFile,
                bytes = written,
                mimeType = normalizeVideoMime(mime, tempFile),
                remoteMediaId = null,
            )
        }
        val candidateUrls = LinkedHashSet<String>()
        HTML_VIDEO_SRC_REGEX.findAll(text).forEach { match ->
            val src = match.groupValues[1].trim()
            if (src.isNotEmpty() && !src.startsWith("data:", ignoreCase = true)) {
                candidateUrls += src
            }
        }
        MARKDOWN_VIDEO_URL_REGEX.findAll(text).forEach { match ->
            val src = match.groupValues[1].trim()
            if (src.isNotEmpty()) candidateUrls += src
        }
        candidateUrls.forEach { rawUrl ->
            runController?.throwIfCancelled()
            if (seenUris.add(rawUrl)) {
                val tempFile = tempFileFactory()
                results += downloadVideoToFile(
                    connection = connection,
                    rawUri = rawUrl,
                    tempFile = tempFile,
                    runController = runController,
                    httpClient = downloadClient,
                    fallbackMimeType = "video/mp4",
                )
            }
        }
    }

    private fun pollVideoOperation(
        connection: GeminiVideoConnection,
        operationName: String,
        runController: AgentRunController?,
        lroClient: OkHttpClient,
        pollIntervalMs: Long,
        maxPollDurationMs: Long,
    ): JSONObject {
        val pollUrl = parseRequiredUrl(ProviderUrls.geminiOperationUrl(connection.baseUrl, operationName))
        val deadline = System.currentTimeMillis() + maxPollDurationMs.coerceAtLeast(1_000L)
        var consecutiveIoErrors = 0

        while (true) {
            runController?.throwIfCancelled()
            if (System.currentTimeMillis() >= deadline) {
                throw GeminiVideoException(
                    code = "GEMINI_VIDEO_TIMEOUT",
                    message = "Gemini 视频生成轮询超时（超过 ${maxPollDurationMs / 1000L} 秒），请稍后重试",
                )
            }
            sleepInterruptibly(pollIntervalMs.coerceAtLeast(1L), runController)

            val pollReq = Request.Builder()
                .url(pollUrl)
                .apply { applyGeminiAuthHeaders(this, pollUrl, connection.baseUrl, connection.apiKey, connection.customHeaders) }
                .get()
                .build()

            val responseText = try {
                executeForJsonBody(pollReq, "Gemini 视频轮询", runController, lroClient).also {
                    consecutiveIoErrors = 0
                }
            } catch (err: GeminiVideoException) {
                if (err.code == "GEMINI_VIDEO_NETWORK_ERROR" && ++consecutiveIoErrors < MAX_CONSECUTIVE_POLL_IO_ERRORS) {
                    continue
                }
                throw err
            }

            val json = parseJsonObject(responseText, "Gemini 视频轮询响应格式无效")
            if (json.has("error") && !json.isNull("error")) {
                throw buildOperationError(json.optJSONObject("error"))
            }
            if (json.optBoolean("done", false)) {
                return json
            }
        }
    }

    private fun awaitUploadedFileActive(
        connection: GeminiVideoConnection,
        fileName: String,
        runController: AgentRunController?,
        httpClient: OkHttpClient,
        pollIntervalMs: Long,
    ) {
        val statusUrl = parseRequiredUrl(ProviderUrls.geminiFileUrl(connection.baseUrl, fileName))
        val deadline = System.currentTimeMillis() + FILE_PROCESSING_MAX_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            sleepInterruptibly(pollIntervalMs.coerceAtLeast(1L), runController)
            val req = Request.Builder()
                .url(statusUrl)
                .apply { applyGeminiAuthHeaders(this, statusUrl, connection.baseUrl, connection.apiKey, connection.customHeaders) }
                .get()
                .build()
            val text = executeForJsonBody(req, "Gemini 文件状态查询", runController, httpClient)
            val obj = parseJsonObject(text, "Gemini 文件状态响应无效")
            val state = obj.optString("state").trim()
            if (state.equals("ACTIVE", ignoreCase = true) || state.isEmpty()) return
            if (state.equals("FAILED", ignoreCase = true)) {
                throw GeminiVideoException("GEMINI_FILE_PROCESSING_FAILED", "上传的源视频在服务端处理失败")
            }
        }
        throw GeminiVideoException("GEMINI_FILE_PROCESSING_TIMEOUT", "等待服务端处理源视频超时，请稍后重试")
    }

    private fun materializeOperationVideos(
        connection: GeminiVideoConnection,
        operationJson: JSONObject,
        tempFileFactory: () -> File,
        runController: AgentRunController?,
        downloadClient: OkHttpClient,
    ): List<GeminiDownloadedVideo> {
        if (operationJson.has("error") && !operationJson.isNull("error")) {
            throw buildOperationError(operationJson.optJSONObject("error"))
        }
        val responseObj = operationJson.optJSONObject("response")
            ?: throw GeminiVideoException("GEMINI_VIDEO_EMPTY_OUTPUT", "Gemini 视频任务已完成但未返回 response 数据")
        val genVideoResp = responseObj.optJSONObject("generateVideoResponse")
        val candidates = collectVideoObjects(responseObj, genVideoResp)
        if (candidates.isEmpty()) {
            val filteredCount = genVideoResp?.optInt("raiMediaFilteredCount", 0) ?: 0
            val filteredReasons = genVideoResp?.optJSONArray("raiMediaFilteredReasons")
            val reasonText = buildString {
                if (filteredReasons != null && filteredReasons.length() > 0) {
                    append(
                        (0 until filteredReasons.length())
                            .mapNotNull { filteredReasons.optString(it).trim().takeIf(String::isNotEmpty) }
                            .joinToString("; ")
                            .take(200),
                    )
                }
            }
            val msg = if (filteredCount > 0 || reasonText.isNotEmpty()) {
                val detail = if (reasonText.isNotEmpty()) "：$reasonText" else ""
                "Gemini 视频被安全策略拦截$detail"
            } else {
                "Gemini 视频任务已完成，但未返回任何视频样本"
            }
            throw GeminiVideoException(
                code = if (filteredCount > 0 || reasonText.isNotEmpty()) "GEMINI_VIDEO_BLOCKED" else "GEMINI_VIDEO_EMPTY_OUTPUT",
                message = msg,
            )
        }

        val results = mutableListOf<GeminiDownloadedVideo>()
        try {
            candidates.forEach { videoObj ->
                runController?.throwIfCancelled()
                val mime = videoObj.optString("mimeType").ifBlank { videoObj.optString("mime_type") }.trim()
                val uri = videoObj.optString("uri")
                    .ifBlank { videoObj.optString("fileUri") }
                    .ifBlank { videoObj.optString("file_uri") }
                    .ifBlank { videoObj.optString("gcsUri") }
                    .trim()
                val inlineObj = videoObj.optJSONObject("inlineData") ?: videoObj.optJSONObject("inline_data")
                val b64 = videoObj.optString("bytesBase64Encoded")
                    .ifBlank { videoObj.optString("bytes_base64_encoded") }
                    .ifBlank { inlineObj?.optString("data").orEmpty() }
                    .trim()
                val effectiveMime = mime.ifBlank {
                    inlineObj?.optString("mimeType").orEmpty().ifBlank { inlineObj?.optString("mime_type").orEmpty() }
                }.ifBlank { "video/mp4" }

                if (uri.isNotEmpty()) {
                    val tempFile = tempFileFactory()
                    results += downloadVideoToFile(
                        connection = connection,
                        rawUri = uri,
                        tempFile = tempFile,
                        runController = runController,
                        httpClient = downloadClient,
                        fallbackMimeType = effectiveMime,
                    )
                } else if (b64.isNotEmpty()) {
                    val tempFile = tempFileFactory()
                    val bytes = decodeBase64ToFile(b64, tempFile, MAX_VIDEO_DOWNLOAD_BYTES, runController)
                    results += GeminiDownloadedVideo(
                        tempFile = tempFile,
                        bytes = bytes,
                        mimeType = normalizeVideoMime(effectiveMime, tempFile),
                        remoteMediaId = null,
                    )
                }
            }
            if (results.isEmpty()) {
                throw GeminiVideoException("GEMINI_VIDEO_EMPTY_OUTPUT", "Gemini 视频结果中缺少可下载的 URI 或内联视频数据")
            }
            return results
        } catch (throwable: Throwable) {
            cleanupDownloadedVideos(results)
            throw throwable
        }
    }

    private fun collectVideoObjects(responseObj: JSONObject, genVideoResp: JSONObject?): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val samples = genVideoResp?.optJSONArray("generatedSamples")
        if (samples != null) {
            for (i in 0 until samples.length()) {
                val sample = samples.optJSONObject(i) ?: continue
                val video = sample.optJSONObject("video") ?: sample
                out += video
            }
        }
        if (out.isEmpty()) {
            val videos = responseObj.optJSONArray("videos")
                ?: genVideoResp?.optJSONArray("videos")
            if (videos != null) {
                for (i in 0 until videos.length()) {
                    val item = videos.optJSONObject(i) ?: continue
                    out += item.optJSONObject("video") ?: item
                }
            }
        }
        if (out.isEmpty()) {
            val predictions = responseObj.optJSONArray("predictions")
            if (predictions != null) {
                for (i in 0 until predictions.length()) {
                    val item = predictions.optJSONObject(i) ?: continue
                    out += item.optJSONObject("video") ?: item
                }
            }
        }
        return out
    }

    internal fun downloadVideoToFile(
        connection: GeminiVideoConnection,
        rawUri: String,
        tempFile: File,
        runController: AgentRunController?,
        httpClient: OkHttpClient = downloadHttpClient,
        fallbackMimeType: String = "video/mp4",
    ): GeminiDownloadedVideo {
        val baseHttp = parseRequiredUrl(connection.baseUrl)
        var currentUrl = resolveDownloadUrl(rawUri, connection.baseUrl)
        ImageGenSettingsRepository.validateEndpointUrl(currentUrl.toString())?.let { err ->
            throw GeminiVideoException("GEMINI_INVALID_DOWNLOAD_URL", err)
        }
        val remoteId = extractRemoteFileId(rawUri) ?: extractRemoteFileId(currentUrl.toString())

        try {
            for (hop in 0..MAX_REDIRECTS) {
                runController?.throwIfCancelled()
                val reqBuilder = Request.Builder().url(currentUrl).get()
                if (shouldAttachAuthForTarget(currentUrl, baseHttp)) {
                    applyGeminiAuthHeaders(reqBuilder, currentUrl, connection.baseUrl, connection.apiKey, connection.customHeaders)
                }
                executeCancellableCall(httpClient, reqBuilder.build(), runController).use { response ->
                    if (response.code in REDIRECT_STATUS_CODES) {
                        if (hop == MAX_REDIRECTS) {
                            throw GeminiVideoException("GEMINI_DOWNLOAD_TOO_MANY_REDIRECTS", "视频下载重定向次数过多")
                        }
                        val location = response.header("Location")?.trim().orEmpty()
                        val nextUrl = currentUrl.resolve(location)
                            ?: throw GeminiVideoException("GEMINI_INVALID_REDIRECT", "视频下载重定向地址无效")
                        if (currentUrl.isHttps && !nextUrl.isHttps) {
                            throw GeminiVideoException("GEMINI_INSECURE_REDIRECT", "禁止视频下载从 HTTPS 降级重定向到 HTTP")
                        }
                        ImageGenSettingsRepository.validateEndpointUrl(nextUrl.toString())?.let { err ->
                            throw GeminiVideoException("GEMINI_INVALID_REDIRECT", err)
                        }
                        currentUrl = nextUrl
                        return@use
                    }
                    if (!response.isSuccessful) {
                        val rawErr = readBoundedText(response, MAX_ERROR_BODY_BYTES, runController)
                        val (code, msg) = buildSafeHttpError("Gemini 视频下载", response.code, rawErr)
                        throw GeminiVideoException(code, msg, httpCode = response.code)
                    }
                    val body = response.body
                    val declaredLength = body.contentLength()
                    if (declaredLength > MAX_VIDEO_DOWNLOAD_BYTES) {
                        throw GeminiVideoException("GEMINI_VIDEO_TOO_LARGE", "服务端返回的视频体积超过 250MB 安全限制")
                    }
                    var totalBytes = 0L
                    val buffer = ByteArray(IO_BUFFER_BYTES)
                    body.byteStream().use { input ->
                        BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_BYTES).use { output ->
                            while (true) {
                                runController?.throwIfCancelled()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                totalBytes += read
                                if (totalBytes > MAX_VIDEO_DOWNLOAD_BYTES) {
                                    throw GeminiVideoException("GEMINI_VIDEO_TOO_LARGE", "服务端返回的视频体积超过 250MB 安全限制")
                                }
                                output.write(buffer, 0, read)
                            }
                            output.flush()
                        }
                    }
                    if (totalBytes <= 0L) {
                        throw GeminiVideoException("GEMINI_VIDEO_EMPTY_DOWNLOAD", "下载的视频文件为空")
                    }
                    val headerMime = response.header("Content-Type")
                        ?.substringBefore(';')
                        ?.trim()
                        ?.lowercase()
                        .orEmpty()
                    val mime = normalizeVideoMime(
                        declared = if (headerMime.startsWith("video/")) headerMime else fallbackMimeType,
                        file = tempFile,
                    )
                    return GeminiDownloadedVideo(
                        tempFile = tempFile,
                        bytes = totalBytes,
                        mimeType = mime,
                        remoteMediaId = remoteId,
                    )
                }
            }
            throw GeminiVideoException("GEMINI_DOWNLOAD_TOO_MANY_REDIRECTS", "视频下载重定向次数过多")
        } catch (throwable: Throwable) {
            runCatching { if (tempFile.exists()) tempFile.delete() }
            throw throwable
        }
    }

    internal fun decodeBase64ToFile(
        base64: String,
        destFile: File,
        maxBytes: Long,
        runController: AgentRunController?,
    ): Long {
        val cleaned = base64.substringAfter("base64,", base64)
        var totalBytes = 0L
        val chunkBuilder = StringBuilder(IO_BUFFER_BYTES)
        val decoder = Base64.getDecoder()
        try {
            BufferedOutputStream(FileOutputStream(destFile), IO_BUFFER_BYTES).use { output ->
                fun flushDecodedChunk(final: Boolean) {
                    if (chunkBuilder.isEmpty()) return
                    val usableLen = if (final) chunkBuilder.length else (chunkBuilder.length / 4) * 4
                    if (usableLen == 0) return
                    val slice = chunkBuilder.substring(0, usableLen)
                    chunkBuilder.delete(0, usableLen)
                    val decoded = try {
                        decoder.decode(slice)
                    } catch (e: IllegalArgumentException) {
                        throw GeminiVideoException("GEMINI_VIDEO_INVALID_BASE64", "服务端返回的内联视频 Base64 数据损坏")
                    }
                    totalBytes += decoded.size
                    if (totalBytes > maxBytes) {
                        throw GeminiVideoException("GEMINI_VIDEO_TOO_LARGE", "服务端返回的内联视频体积超过 250MB 安全限制")
                    }
                    if (decoded.isNotEmpty()) {
                        output.write(decoded)
                    }
                }

                for (index in cleaned.indices) {
                    if (index and 0x3FFF == 0) runController?.throwIfCancelled()
                    val ch = cleaned[index]
                    if (!ch.isWhitespace()) {
                        chunkBuilder.append(ch)
                        if (chunkBuilder.length >= IO_BUFFER_BYTES) {
                            flushDecodedChunk(final = false)
                        }
                    }
                }
                flushDecodedChunk(final = true)
                output.flush()
            }
            if (totalBytes <= 0L) {
                throw GeminiVideoException("GEMINI_VIDEO_EMPTY_OUTPUT", "内联视频解码后内容为空")
            }
            return totalBytes
        } catch (throwable: Throwable) {
            runCatching { if (destFile.exists()) destFile.delete() }
            throw throwable
        }
    }

    private fun encodeVideoImageInput(image: ImageGenInputImage): JSONObject = JSONObject().put(
        "inlineData",
        JSONObject()
            .put("mimeType", image.mimeType)
            .put("data", image.toBase64()),
    )

    private fun validateConnection(connection: GeminiVideoConnection) {
        if (connection.apiKey.isBlank()) {
            throw GeminiVideoException("VIDEO_GEN_MISSING_API_KEY", "未配置 Google Gemini API Key，请前往「设置 → AI 视频」填写或关联 Gemini 服务商")
        }
        ImageGenSettingsRepository.validateEndpointUrl(connection.baseUrl)?.let { err ->
            throw GeminiVideoException("VIDEO_GEN_INVALID_URL", err)
        }
    }

    private fun validateOperationName(operationName: String) {
        if (operationName.contains("..") ||
            operationName.contains('\\') ||
            operationName.contains('?') ||
            operationName.contains('#') ||
            operationName.any { it == '\r' || it == '\n' || it == '\u0000' }
        ) {
            throw GeminiVideoException("GEMINI_VIDEO_INVALID_OPERATION", "服务端返回的操作名称包含非法字符")
        }
    }

    private fun canonicalFileUri(fileNameOrId: String): String {
        val cleanId = fileNameOrId.trim().removePrefix("/").removePrefix("files/")
        return ProviderUrls.geminiFileUrl(GeminiProviderSetting.DEFAULT_BASE_URL, cleanId)
    }

    private fun resolveRelativeAgainstBaseRoot(relativePath: String, baseUrl: String): HttpUrl {
        val rootStr = ProviderUrls.stripGeminiVersionSuffix(baseUrl)
        val rootUrl = parseRequiredUrl(rootStr)
        val rootPath = rootUrl.encodedPath.trimEnd('/')
        val combined = if (rootPath.isNotEmpty() && rootPath != "/" && !relativePath.startsWith("$rootPath/")) {
            "${rootUrl.scheme}://${rootUrl.host}${portSuffix(rootUrl)}$rootPath$relativePath"
        } else {
            "${rootUrl.scheme}://${rootUrl.host}${portSuffix(rootUrl)}$relativePath"
        }
        return parseRequiredUrl(combined)
    }

    private fun rewriteLoopbackOrigin(parsed: HttpUrl, baseUrl: String): HttpUrl {
        val rootUrl = parseRequiredUrl(ProviderUrls.stripGeminiVersionSuffix(baseUrl))
        val rootPath = rootUrl.encodedPath.trimEnd('/')
        val rawPath = parsed.encodedPath
        val mergedPath = if (rootPath.isNotEmpty() && rootPath != "/" && !rawPath.startsWith("$rootPath/")) {
            "$rootPath$rawPath"
        } else {
            rawPath
        }
        val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
        return parseRequiredUrl("${rootUrl.scheme}://${rootUrl.host}${portSuffix(rootUrl)}$mergedPath$query")
    }

    private fun shouldAttachAuthForTarget(targetUrl: HttpUrl, baseUrl: HttpUrl): Boolean {
        if (targetUrl.scheme.equals(baseUrl.scheme, ignoreCase = true) &&
            targetUrl.host.equals(baseUrl.host, ignoreCase = true) &&
            targetUrl.port == baseUrl.port
        ) {
            return true
        }
        // 官方 Gemini 文件端点重定向到官方主机 /files/ 路径时允许保留 API Key；绝不将代理 Key 发送给第三方主机。
        return ProviderUrls.isOfficialGeminiHost(baseUrl.host) &&
            ProviderUrls.isOfficialGeminiHost(targetUrl.host) &&
            targetUrl.encodedPath.contains("/files/")
    }

    private fun portSuffix(url: HttpUrl): String {
        val isDefault = (url.scheme == "https" && url.port == 443) || (url.scheme == "http" && url.port == 80)
        return if (isDefault) "" else ":${url.port}"
    }

    private fun isLoopbackHost(host: String): Boolean {
        val lower = host.trim().lowercase()
        return lower == "localhost" || lower == "127.0.0.1" || lower == "::1" || lower == "[::1]"
    }

    private fun parseRequiredUrl(raw: String): HttpUrl =
        raw.toHttpUrlOrNull() ?: throw GeminiVideoException("VIDEO_GEN_INVALID_URL", "Gemini 接口地址格式无效")

    private fun executeForJsonBody(
        request: Request,
        label: String,
        runController: AgentRunController?,
        httpClient: OkHttpClient,
    ): String = executeCancellableCall(httpClient, request, runController).use { response ->
        checkNoRedirectAndSuccess(response, label, runController)
        readBoundedText(response, MAX_JSON_RESPONSE_BYTES, runController)
    }

    private fun checkNoRedirectAndSuccess(
        response: Response,
        label: String,
        runController: AgentRunController?,
    ) {
        if (response.code in REDIRECT_STATUS_CODES) {
            throw GeminiVideoException(
                code = "HTTP_${response.code}_REDIRECT_BLOCKED",
                message = "${label}触发重定向（HTTP ${response.code}），出于安全考虑已拦截",
                httpCode = response.code,
            )
        }
        if (!response.isSuccessful) {
            val rawErr = readBoundedText(response, MAX_ERROR_BODY_BYTES, runController)
            val (code, msg) = buildSafeHttpError(label, response.code, rawErr)
            throw GeminiVideoException(code, msg, httpCode = response.code)
        }
    }

    private fun executeCancellableCall(
        httpClient: OkHttpClient,
        request: Request,
        runController: AgentRunController?,
    ): Response {
        runController?.throwIfCancelled()
        val call = httpClient.newCall(request)
        val binding = runController?.register { call.cancel() }
        return try {
            call.execute()
        } catch (err: IOException) {
            runController?.throwIfCancelled()
            throw GeminiVideoException(
                code = "GEMINI_VIDEO_NETWORK_ERROR",
                message = "Gemini 视频服务网络请求失败：${err.javaClass.simpleName}",
            )
        } finally {
            binding?.close()
        }
    }

    private fun readBoundedText(
        response: Response,
        maxBytes: Int,
        runController: AgentRunController?,
    ): String {
        val body = response.body
        val declared = body.contentLength()
        if (declared > maxBytes && maxBytes != MAX_ERROR_BODY_BYTES) {
            throw GeminiVideoException("GEMINI_VIDEO_RESPONSE_TOO_LARGE", "服务端返回数据过大，超出本地安全限制")
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        body.byteStream().use { input ->
            while (true) {
                runController?.throwIfCancelled()
                val read = input.read(buffer)
                if (read <= 0) break
                val remaining = maxBytes - out.size()
                if (remaining <= 0) {
                    if (maxBytes == MAX_ERROR_BODY_BYTES) break
                    throw GeminiVideoException("GEMINI_VIDEO_RESPONSE_TOO_LARGE", "服务端返回数据过大，超出本地安全限制")
                }
                val toWrite = minOf(read, remaining)
                out.write(buffer, 0, toWrite)
                if (toWrite < read) {
                    if (maxBytes == MAX_ERROR_BODY_BYTES) break
                    throw GeminiVideoException("GEMINI_VIDEO_RESPONSE_TOO_LARGE", "服务端返回数据过大，超出本地安全限制")
                }
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun parseJsonObject(raw: String, fallbackMessage: String): JSONObject =
        runCatching { JSONObject(raw) }.getOrElse {
            throw GeminiVideoException("GEMINI_VIDEO_PARSE_ERROR", fallbackMessage)
        }

    private fun buildOperationError(errorObj: JSONObject?): GeminiVideoException {
        val rawStatus = errorObj?.optString("status")?.trim().orEmpty()
        val rawCode = errorObj?.opt("code")?.toString()?.trim().orEmpty()
        val safeStatus = sanitizeToken(rawStatus.ifEmpty { rawCode })
        val rawMsg = errorObj?.optString("message")?.trim().orEmpty()
        val safeMsg = sanitizeErrorMessage(rawMsg)
        val code = if (safeStatus != null) "GEMINI_VIDEO_$safeStatus" else "GEMINI_VIDEO_FAILED"
        val message = buildString {
            append("Gemini 视频任务失败")
            if (safeStatus != null) append("（").append(safeStatus).append("）")
            if (safeMsg.isNotEmpty()) append("：").append(safeMsg)
        }
        return GeminiVideoException(code = code, message = message)
    }

    private fun buildSafeHttpError(label: String, httpCode: Int, rawBody: String): Pair<String, String> {
        val parsed = runCatching { JSONObject(rawBody) }.getOrNull()
        val errObj = parsed?.optJSONObject("error")
        val rawStatus = errObj?.optString("status")?.trim()?.takeIf { it.isNotEmpty() }
            ?: errObj?.opt("code")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val safeStatus = sanitizeToken(rawStatus)
        val stableCode = if (safeStatus != null) "HTTP_${httpCode}_$safeStatus" else "HTTP_$httpCode"
        val hint = when (httpCode) {
            400, 422 -> "请求参数、模型规格或提示词不受支持"
            401 -> "API Key 无效或未授权"
            403 -> "无权访问该视频模型或账号权限不足"
            404 -> "模型 ID、文件或任务不存在"
            429 -> "请求过于频繁或额度已用尽，请稍后重试"
            in 500..599 -> "上游 Gemini 视频服务暂时异常，请稍后重试"
            else -> "服务返回错误"
        }
        val summary = if (safeStatus != null) {
            "${label}失败（HTTP $httpCode / $safeStatus）：$hint"
        } else {
            "${label}失败（HTTP $httpCode）：$hint"
        }
        return stableCode to summary
    }

    private fun isVideoInlinePart(mimeType: String, base64Data: String): Boolean {
        val lower = mimeType.lowercase()
        if (lower.startsWith("video/")) return true
        if (lower.isNotEmpty() && lower != "application/octet-stream") return false
        val prefix = runCatching {
            val snippet = base64Data.take(64).filterNot(Char::isWhitespace)
            val aligned = snippet.take((snippet.length / 4) * 4)
            if (aligned.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(aligned)
        }.getOrDefault(ByteArray(0))
        return sniffVideoMimeFromBytes(prefix) != null
    }

    private fun isVideoFilePart(mimeType: String, fileUri: String): Boolean {
        val lower = mimeType.lowercase()
        if (lower.startsWith("video/")) return true
        if (lower.isNotEmpty() && lower != "application/octet-stream") return false
        val uriLower = fileUri.lowercase()
        return uriLower.contains("/files/") ||
            uriLower.startsWith("files/") ||
            uriLower.endsWith(".mp4") ||
            uriLower.endsWith(".webm") ||
            uriLower.endsWith(".mov") ||
            uriLower.contains(":download")
    }

    private fun normalizeVideoMime(declared: String, file: File): String {
        val lower = declared.trim().lowercase()
        if (lower.startsWith("video/")) return lower
        val head = ByteArray(16)
        val count = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (count >= 4) {
            sniffVideoMimeFromBytes(head.copyOf(count))?.let { return it }
        }
        return "video/mp4"
    }

    private fun sniffVideoMimeFromBytes(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
        ) {
            return "video/mp4"
        }
        if (bytes.size >= 4 &&
            bytes[0] == 0x1A.toByte() &&
            bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xDF.toByte() &&
            bytes[3] == 0xA3.toByte()
        ) {
            return "video/webm"
        }
        return null
    }

    private fun sanitizeToken(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        return trimmed.takeIf { it.isNotEmpty() && SAFE_TOKEN_REGEX.matches(it) }
    }

    private fun sanitizeErrorMessage(raw: String): String {
        if (raw.isEmpty()) return ""
        return SECRET_REDACT_REGEX.replace(raw, "[redacted]")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(300)
    }

    private fun sanitizeHeaderFileName(name: String): String =
        name.filter { it in ' '..'~' && it != '"' && it != '\\' }.ifBlank { "video.mp4" }

    private fun sleepInterruptibly(delayMs: Long, runController: AgentRunController?) {
        if (runController != null) {
            runController.awaitRetryDelay(delayMs)
            return
        }
        try {
            Thread.sleep(delayMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AgentRunCancelledException()
        }
    }

    private fun cleanupDownloadedVideos(videos: List<GeminiDownloadedVideo>) {
        videos.forEach { item ->
            runCatching { if (item.tempFile.exists()) item.tempFile.delete() }
        }
    }

    private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    private val NORMAL_FINISH_REASONS = setOf("STOP", "FINISH_REASON_UNSPECIFIED", "MAX_TOKENS")
}
