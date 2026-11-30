package io.github.mangi.eta.agent.videogen

import io.github.mangi.eta.agent.imagegen.GeneratedImageStore
import io.github.mangi.eta.agent.imagegen.ImageGenInputImage
import io.github.mangi.eta.agent.mcp.McpHttpClient
import io.github.mangi.eta.agent.mcp.McpHttpStatusException
import io.github.mangi.eta.agent.mcp.McpJsonRpcException
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.GflowMcpConfig
import io.github.mangi.eta.data.model.ImageGenAspectRatio
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpTransportType
import io.github.mangi.eta.data.repository.GflowConnectionTestResult
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal data class GflowMcpConnection(
    val endpointUrl: String,
    val bearerToken: String = "",
    val profile: String = "",
    val maxCredits: Int = GflowMcpConfig.DEFAULT_MAX_CREDITS,
) {
    override fun toString(): String =
        "GflowMcpConnection(endpointUrl=$endpointUrl, profile=$profile, maxCredits=$maxCredits, hasToken=${bearerToken.isNotBlank()})"
}

internal data class GflowUploadedMedia(
    val path: String,
    val relPath: String,
    val bytes: Long,
    val mimeType: String,
)

internal data class GflowGeneratedImage(
    val bytes: ByteArray,
    val mimeType: String,
    val remoteMediaId: String? = null,
    val remoteProjectId: String? = null,
    val remotePath: String? = null,
)

internal data class GflowDownloadedVideo(
    val tempFile: File,
    val bytes: Long,
    val mimeType: String,
    val remoteMediaId: String? = null,
    val remoteProjectId: String? = null,
    val remotePath: String? = null,
)

internal data class GflowVideoOperationResult(
    val videos: List<GflowDownloadedVideo>,
    val creditsSpent: Int? = null,
    val completedLinks: Int? = null,
    val totalLinks: Int? = null,
)

internal data class GflowVideoGenerateParams(
    val prompt: String,
    val mode: String = "t2v",
    val model: String = GflowMcpConfig.DEFAULT_VIDEO_MODEL,
    val aspect: String = "16:9",
    val duration: Int? = null,
    val resolution: String? = null,
    val initialFramePath: String? = null,
    val endFramePath: String? = null,
    val referenceImagePaths: List<String> = emptyList(),
    val count: Int = 1,
)

internal data class GflowVideoExtendParams(
    val source: String,
    val prompt: String,
    val duration: Int? = null,
    val referenceImagePaths: List<String> = emptyList(),
    val aspect: String? = null,
    val project: String? = null,
)

internal data class GflowVideoEditParams(
    val source: String,
    val prompt: String,
    val referenceImagePaths: List<String> = emptyList(),
    val model: String? = null,
    val aspect: String? = null,
    val resolution: String? = null,
    val project: String? = null,
)

internal data class GflowVideoChainParams(
    val prompts: List<String>,
    val model: String = GflowMcpConfig.DEFAULT_VIDEO_MODEL,
    val aspect: String = "16:9",
    val duration: Int? = null,
    val resolution: String? = null,
    val initialFramePath: String? = null,
    val referenceImagePaths: List<String> = emptyList(),
    val assemble: Boolean = true,
)

internal class GflowMcpException(
    val code: String,
    override val message: String,
    val httpCode: Int? = null,
    val charged: String? = null,
    val remediationHint: String? = null,
    val completedLinks: Int? = null,
    val totalLinks: Int? = null,
    val creditsSpent: Int? = null,
    val partialMediaPaths: List<String> = emptyList(),
    val partialMediaIds: List<String?> = emptyList(),
    val partialRemotePaths: List<String?> = emptyList(),
    val remoteProjectId: String? = null,
) : RuntimeException(message)

/**
 * 面向自部署 `gflow serve` 的 MCP + HTTP 媒体桥接客户端。
 *
 * 关键安全与可靠性保证：
 * - 所有 MCP 会话固定使用 `McpProtocolMode.LEGACY`（`"2025-11-25"` 有状态会话），确保 SEP-2663 `tasks/get` 与 `tasks/cancel` 稳定可用；
 * - 所有付费/生成/编辑/续写/超分/拼接/串联操作严格禁用网络与会话自动重试（`retryOnConnectionFailure(false)`、`allowSessionRetry = false`），杜绝重复扣费；
 * - 所有视频上传与下载全部采用流式传输（不把完整 MP4 读入内存）；
 * - 取消进行中的 SEP-2663 任务时，立即中断当前连接并用短超时独立连接发起最佳努力 `tasks/cancel`。
 */
internal object GflowMcpMediaClient {
    internal const val GFLOW_MAX_MCP_RESPONSE_BYTES = 16L * 1024L * 1024L
    internal const val DEFAULT_POLL_INTERVAL_MS = 3_000L
    internal const val DEFAULT_MAX_POLL_DURATION_MS = 960_000L
    private const val MAX_IMAGE_DOWNLOAD_BYTES = 32L * 1024L * 1024L
    private const val MAX_VIDEO_DOWNLOAD_BYTES = 512L * 1024L * 1024L
    private const val MAX_ERROR_BODY_BYTES = 16 * 1024
    private const val MAX_CONSECUTIVE_POLL_IO_ERRORS = 3
    private val FAILURE_STATUSES = setOf("error", "failed", "rate_limited", "invalid_tools", "throttled")
    private val SAFE_TOKEN_REGEX = Regex("[A-Za-z0-9._:-]{1,64}")

    internal val asyncMcpHttpClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal val syncMcpHttpClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(420, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal val cancelHttpClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal val mediaTransferHttpClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(300, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal fun deriveMediaBaseUrl(mcpEndpointUrl: String): String {
        val trimmed = mcpEndpointUrl.trim().trimEnd('/')
        val lower = trimmed.lowercase()
        return when {
            lower.endsWith("/mcp") -> trimmed.dropLast(4).trimEnd('/')
            lower.endsWith("/sse") -> trimmed.dropLast(4).trimEnd('/')
            else -> trimmed
        }
    }

    internal fun buildMediaFileUrl(mcpEndpointUrl: String, relPath: String): HttpUrl {
        val normalized = relPath.trim().replace('\\', '/')
        if (normalized.isEmpty() ||
            normalized.startsWith("/") ||
            normalized.contains(':') ||
            normalized.contains('\u0000')
        ) {
            throw GflowMcpException("GFLOW_INVALID_MEDIA_PATH", "服务端返回的媒体相对路径无效")
        }
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.any { it == "." || it == ".." }) {
            throw GflowMcpException("GFLOW_INVALID_MEDIA_PATH", "服务端返回的媒体路径包含非法目录跳转")
        }
        val base = deriveMediaBaseUrl(mcpEndpointUrl).toHttpUrlOrNull()
            ?: throw GflowMcpException("GFLOW_INVALID_URL", "GFLOW MCP 地址格式无效")
        return base.newBuilder().apply {
            addPathSegment("media")
            addPathSegment("files")
            segments.forEach(::addPathSegment)
        }.build()
    }

    internal fun mapImageAspectRatio(aspectRatio: ImageGenAspectRatio): String = when (aspectRatio) {
        ImageGenAspectRatio.AUTO, ImageGenAspectRatio.RATIO_1_1 -> "1:1"
        ImageGenAspectRatio.RATIO_16_9 -> "16:9"
        ImageGenAspectRatio.RATIO_9_16 -> "9:16"
        ImageGenAspectRatio.RATIO_4_3, ImageGenAspectRatio.RATIO_3_2 -> "4:3"
        ImageGenAspectRatio.RATIO_3_4, ImageGenAspectRatio.RATIO_2_3 -> "3:4"
    }

    fun probeAuthAndCredits(
        connection: GflowMcpConnection,
        runController: AgentRunController? = null,
        mcpHttpClient: OkHttpClient = asyncMcpHttpClient,
    ): GflowConnectionTestResult {
        runController?.throwIfCancelled()
        validateConnection(connection)
        return try {
            createMcpClient(connection, mcpHttpClient).use { client ->
                val binding = runController?.register { client.close() }
                try {
                    val authArgs = JSONObject().apply {
                        if (connection.profile.isNotBlank()) put("profile", connection.profile.trim())
                    }
                    val authRaw = client.callToolRaw("gflow_auth_status", authArgs, allowSessionRetry = true)
                    val authPayload = extractToolPayload(authRaw)
                    val authStatus = authPayload.optString("status").trim().lowercase()
                    val profileName = authPayload.optString("profile").trim().ifEmpty { connection.profile.trim() }
                    val email = authPayload.optString("user_email").trim()
                        .ifEmpty { authPayload.optString("email").trim() }
                        .takeIf { it.isNotEmpty() }
                    if (authRaw.optBoolean("isError", false) || authStatus != "authenticated") {
                        val err = parseGflowError(authPayload, fallbackMessage = "GFLOW 认证状态异常（$authStatus）")
                        return GflowConnectionTestResult(
                            ok = false,
                            authenticated = false,
                            profile = profileName,
                            userEmail = email,
                            endpointUrl = connection.endpointUrl.trim(),
                            message = err.message,
                            remediationHint = err.remediationHint,
                        )
                    }

                    val creditsArgs = JSONObject().put("refresh", false).apply {
                        if (connection.profile.isNotBlank()) put("profile", connection.profile.trim())
                    }
                    val creditsResult = runCatching {
                        val creditsRaw = client.callToolRaw("gflow_get_credits", creditsArgs, allowSessionRetry = true)
                        val creditsPayload = extractToolPayload(creditsRaw)
                        if (creditsRaw.optBoolean("isError", false) ||
                            creditsPayload.optString("status").trim().lowercase() in FAILURE_STATUSES
                        ) {
                            throw parseGflowError(creditsPayload, fallbackMessage = "读取积分余额失败")
                        }
                        creditsPayload
                    }
                    val creditsPayload = creditsResult.getOrNull()
                    val credits = creditsPayload?.nullableInt("credits")
                    val resolvedEmail = email ?: creditsPayload?.optString("email")?.trim()?.takeIf { it.isNotEmpty() }
                    val resolvedProfile = profileName.ifEmpty {
                        creditsPayload?.optString("profile")?.trim().orEmpty()
                    }
                    val summary = buildString {
                        append("已连接 Google Flow")
                        if (resolvedProfile.isNotEmpty()) append("（$resolvedProfile）")
                        if (credits != null) {
                            append(" · 剩余 $credits 积分")
                        } else if (creditsResult.isFailure) {
                            append(" · 已认证（余额暂不可读）")
                        }
                    }
                    GflowConnectionTestResult(
                        ok = true,
                        authenticated = true,
                        profile = resolvedProfile,
                        userEmail = resolvedEmail,
                        credits = credits,
                        endpointUrl = connection.endpointUrl.trim(),
                        message = summary,
                    )
                } finally {
                    binding?.close()
                }
            }
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (err: GflowMcpException) {
            GflowConnectionTestResult(
                ok = false,
                authenticated = false,
                profile = connection.profile.trim(),
                endpointUrl = connection.endpointUrl.trim(),
                message = err.message,
                remediationHint = err.remediationHint,
            )
        } catch (err: Exception) {
            if (runController?.isCancelled == true) throw AgentRunCancelledException()
            val mapped = mapTransportError("测试连接", err, chargedOnUnknown = "no")
            GflowConnectionTestResult(
                ok = false,
                authenticated = false,
                profile = connection.profile.trim(),
                endpointUrl = connection.endpointUrl.trim(),
                message = mapped.message,
                remediationHint = mapped.remediationHint,
            )
        }
    }

    fun uploadBytes(
        connection: GflowMcpConnection,
        bytes: ByteArray,
        mimeType: String,
        fileName: String,
        runController: AgentRunController? = null,
        httpClient: OkHttpClient = mediaTransferHttpClient,
    ): GflowUploadedMedia {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val url = "${deriveMediaBaseUrl(connection.endpointUrl)}/media/upload"
        val safeName = sanitizeUploadFileName(fileName, mimeType)
        val body = bytes.toRequestBody(mimeType.toMediaType())
        return executeUpload(connection, url, safeName, body, runController, httpClient)
    }

    fun uploadFile(
        connection: GflowMcpConnection,
        file: File,
        mimeType: String,
        runController: AgentRunController? = null,
        httpClient: OkHttpClient = mediaTransferHttpClient,
    ): GflowUploadedMedia {
        runController?.throwIfCancelled()
        validateConnection(connection)
        if (!file.isFile || !file.canRead()) {
            throw GflowMcpException("GFLOW_UPLOAD_FILE_MISSING", "待上传媒体文件不存在或不可读", charged = "no")
        }
        val url = "${deriveMediaBaseUrl(connection.endpointUrl)}/media/upload"
        val safeName = sanitizeUploadFileName(file.name, mimeType)
        val body = file.asRequestBody(mimeType.toMediaType())
        return executeUpload(connection, url, safeName, body, runController, httpClient)
    }

    fun downloadImageBytes(
        connection: GflowMcpConnection,
        relPath: String,
        runController: AgentRunController? = null,
        httpClient: OkHttpClient = mediaTransferHttpClient,
    ): Pair<ByteArray, String> {
        runController?.throwIfCancelled()
        val url = buildMediaFileUrl(connection.endpointUrl, relPath)
        val req = Request.Builder()
            .url(url)
            .get()
            .applyBearer(connection.bearerToken)
            .build()
        val call = httpClient.newCall(req)
        val binding = runController?.register { call.cancel() }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw GflowMcpException(
                        code = "GFLOW_DOWNLOAD_HTTP_${response.code}",
                        message = "从 GFLOW 服务端下载图片失败（HTTP ${response.code}）",
                        httpCode = response.code,
                    )
                }
                val body = response.body
                val contentLength = body.contentLength()
                if (contentLength > MAX_IMAGE_DOWNLOAD_BYTES) {
                    throw GflowMcpException("GFLOW_IMAGE_TOO_LARGE", "下载的图片体积超出限制（最大 32MB）")
                }
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                body.byteStream().use { input ->
                    while (true) {
                        runController?.throwIfCancelled()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        if (out.size() + read > MAX_IMAGE_DOWNLOAD_BYTES) {
                            throw GflowMcpException("GFLOW_IMAGE_TOO_LARGE", "下载的图片体积超出限制（最大 32MB）")
                        }
                        out.write(buffer, 0, read)
                    }
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) {
                    throw GflowMcpException("GFLOW_DOWNLOAD_EMPTY", "从 GFLOW 服务端下载的图片内容为空")
                }
                val headerMime = response.header("Content-Type")?.substringBefore(';')?.trim().orEmpty()
                return bytes to GeneratedImageStore.normalizeMimeType(headerMime, bytes)
            }
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (err: GflowMcpException) {
            throw err
        } catch (err: IOException) {
            if (runController?.isCancelled == true) throw AgentRunCancelledException()
            throw GflowMcpException("GFLOW_DOWNLOAD_IO", "从 GFLOW 服务端下载图片时发生网络错误")
        } finally {
            binding?.close()
        }
    }

    fun downloadVideoToFile(
        connection: GflowMcpConnection,
        relPath: String,
        tempFile: File,
        maxBytes: Long = MAX_VIDEO_DOWNLOAD_BYTES,
        runController: AgentRunController? = null,
        httpClient: OkHttpClient = mediaTransferHttpClient,
    ): GflowDownloadedVideo {
        runController?.throwIfCancelled()
        val url = buildMediaFileUrl(connection.endpointUrl, relPath)
        val req = Request.Builder()
            .url(url)
            .get()
            .applyBearer(connection.bearerToken)
            .build()
        val call = httpClient.newCall(req)
        val binding = runController?.register { call.cancel() }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw GflowMcpException(
                        code = "GFLOW_DOWNLOAD_HTTP_${response.code}",
                        message = "从 GFLOW 服务端下载视频失败（HTTP ${response.code}）",
                        httpCode = response.code,
                    )
                }
                val body = response.body
                val declaredLength = body.contentLength()
                if (declaredLength > maxBytes) {
                    throw GflowMcpException("GFLOW_VIDEO_TOO_LARGE", "下载的视频体积超出本地安全上限")
                }
                tempFile.parentFile?.mkdirs()
                var totalWritten = 0L
                val buffer = ByteArray(64 * 1024)
                body.byteStream().use { input ->
                    BufferedOutputStream(FileOutputStream(tempFile), 64 * 1024).use { output ->
                        while (true) {
                            runController?.throwIfCancelled()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            totalWritten += read
                            if (totalWritten > maxBytes) {
                                throw GflowMcpException("GFLOW_VIDEO_TOO_LARGE", "下载的视频体积超出本地安全上限")
                            }
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }
                if (totalWritten <= 0L) {
                    throw GflowMcpException("GFLOW_DOWNLOAD_EMPTY", "从 GFLOW 服务端下载的视频内容为空")
                }
                val headerMime = response.header("Content-Type")?.substringBefore(';')?.trim().orEmpty()
                val mime = normalizeVideoMimeType(headerMime, relPath)
                return GflowDownloadedVideo(
                    tempFile = tempFile,
                    bytes = totalWritten,
                    mimeType = mime,
                )
            }
        } catch (throwable: Throwable) {
            runCatching { if (tempFile.exists()) tempFile.delete() }
            if (throwable is AgentRunCancelledException) throw throwable
            if (runController?.isCancelled == true) throw AgentRunCancelledException()
            if (throwable is GflowMcpException) throw throwable
            throw GflowMcpException("GFLOW_DOWNLOAD_IO", "从 GFLOW 服务端下载视频时发生网络错误")
        } finally {
            binding?.close()
        }
    }

    fun generateImage(
        connection: GflowMcpConnection,
        prompt: String,
        model: String,
        aspectRatio: ImageGenAspectRatio,
        count: Int,
        referenceImages: List<ImageGenInputImage> = emptyList(),
        runController: AgentRunController? = null,
        mcpHttpClient: OkHttpClient = asyncMcpHttpClient,
        transferHttpClient: OkHttpClient = mediaTransferHttpClient,
        cancelClient: OkHttpClient = cancelHttpClient,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        maxPollDurationMs: Long = DEFAULT_MAX_POLL_DURATION_MS,
    ): List<GflowGeneratedImage> {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val uploadedRefPaths = referenceImages.mapIndexed { idx, ref ->
            runController?.throwIfCancelled()
            val ext = extensionForImageMime(ref.mimeType)
            uploadBytes(
                connection = connection,
                bytes = ref.bytes,
                mimeType = ref.mimeType,
                fileName = "ref_${idx}_${UUID.randomUUID().toString().take(8)}.$ext",
                runController = runController,
                httpClient = transferHttpClient,
            ).path
        }

        val args = JSONObject()
            .put("prompt", prompt)
            .put("model", model.trim().ifEmpty { GflowMcpConfig.DEFAULT_IMAGE_MODEL })
            .put("aspect", mapImageAspectRatio(aspectRatio))
            .put("count", count.coerceIn(1, 4))
            .put("wait", false)
        if (uploadedRefPaths.isNotEmpty()) {
            args.put("reference_images", JSONArray(uploadedRefPaths))
        }
        if (connection.profile.isNotBlank()) {
            args.put("profile", connection.profile.trim())
        }

        val payload = executeAsyncTask(
            connection = connection,
            toolName = "gflow_generate_image",
            arguments = args,
            actionLabel = "GFLOW 生图",
            runController = runController,
            mcpHttpClient = mcpHttpClient,
            cancelClient = cancelClient,
            pollIntervalMs = pollIntervalMs,
            maxPollDurationMs = maxPollDurationMs,
        )

        val relPaths = extractMediaPaths(payload)
        if (relPaths.isEmpty()) {
            throw GflowMcpException("GFLOW_EMPTY_OUTPUT", "GFLOW 生图已完成但未返回可下载的图片路径")
        }
        val rawFiles = extractRawFiles(payload)
        val mediaId = payload.nullableString("flow_media_id") ?: payload.nullableString("media_id")
        val mediaIds = payload.optJSONArray("media_ids")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf(String::isNotEmpty) }
        }.orEmpty()
        val projectId = payload.nullableString("flow_project_id") ?: payload.nullableString("project_id")

        return relPaths.mapIndexed { index, relPath ->
            runController?.throwIfCancelled()
            val (bytes, mime) = downloadImageBytes(connection, relPath, runController, transferHttpClient)
            GflowGeneratedImage(
                bytes = bytes,
                mimeType = mime,
                remoteMediaId = mediaIds.getOrNull(index) ?: if (index == 0) mediaId else null,
                remoteProjectId = projectId,
                remotePath = rawFiles.getOrNull(index) ?: relPath,
            )
        }
    }

    fun upscaleImage(
        connection: GflowMcpConnection,
        mediaId: String,
        scale: String = "2k",
        project: String? = null,
        runController: AgentRunController? = null,
        mcpHttpClient: OkHttpClient = syncMcpHttpClient,
        transferHttpClient: OkHttpClient = mediaTransferHttpClient,
    ): GflowGeneratedImage {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val args = JSONObject()
            .put("media_id", mediaId.trim())
            .put("scale", scale.trim().lowercase())
        if (!project.isNullOrBlank()) args.put("project", project.trim())
        if (connection.profile.isNotBlank()) args.put("profile", connection.profile.trim())

        val payload = executeSyncTool(
            connection = connection,
            toolName = "gflow_upscale_image",
            arguments = args,
            actionLabel = "GFLOW 图片超分",
            chargedOnUnknown = "no",
            runController = runController,
            mcpHttpClient = mcpHttpClient,
        )
        val relPath = extractMediaPaths(payload).firstOrNull()
            ?: throw GflowMcpException("GFLOW_EMPTY_OUTPUT", "GFLOW 图片超分已完成但未返回可下载的图片路径")
        val (bytes, mime) = downloadImageBytes(connection, relPath, runController, transferHttpClient)
        return GflowGeneratedImage(
            bytes = bytes,
            mimeType = mime,
            remoteMediaId = payload.nullableString("media_id") ?: mediaId.trim(),
            remoteProjectId = payload.nullableString("project_id") ?: project?.trim(),
            remotePath = payload.nullableString("path") ?: relPath,
        )
    }

    fun generateVideo(
        connection: GflowMcpConnection,
        params: GflowVideoGenerateParams,
        tempFileFactory: () -> File,
        runController: AgentRunController? = null,
        mcpHttpClient: OkHttpClient = asyncMcpHttpClient,
        transferHttpClient: OkHttpClient = mediaTransferHttpClient,
        cancelClient: OkHttpClient = cancelHttpClient,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        maxPollDurationMs: Long = DEFAULT_MAX_POLL_DURATION_MS,
    ): GflowVideoOperationResult {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val args = JSONObject()
            .put("prompt", params.prompt)
            .put("mode", params.mode)
            .put("model", params.model.trim().ifEmpty { GflowMcpConfig.DEFAULT_VIDEO_MODEL })
            .put("aspect", params.aspect)
            .put("count", params.count.coerceIn(1, 2))
            .put("wait", false)
        params.duration?.let { args.put("duration", it) }
        params.resolution?.takeIf { it.isNotBlank() }?.let { args.put("resolution", it) }
        params.initialFramePath?.takeIf { it.isNotBlank() }?.let { args.put("initial_frame", it) }
        params.endFramePath?.takeIf { it.isNotBlank() }?.let { args.put("end_frame", it) }
        if (params.referenceImagePaths.isNotEmpty()) {
            args.put("reference_images", JSONArray(params.referenceImagePaths))
        }
        if (connection.maxCredits > 0) args.put("max_credits", connection.maxCredits)
        if (connection.profile.isNotBlank()) args.put("profile", connection.profile.trim())

        val payload = executeAsyncTask(
            connection = connection,
            toolName = "gflow_generate_video",
            arguments = args,
            actionLabel = "GFLOW 视频生成",
            runController = runController,
            mcpHttpClient = mcpHttpClient,
            cancelClient = cancelClient,
            pollIntervalMs = pollIntervalMs,
            maxPollDurationMs = maxPollDurationMs,
        )
        return downloadVideosFromPayload(connection, payload, tempFileFactory, runController, transferHttpClient)
    }

    fun extendVideo(
        connection: GflowMcpConnection,
        params: GflowVideoExtendParams,
        tempFileFactory: () -> File,
        runController: AgentRunController? = null,
        mcpHttpClient: OkHttpClient = asyncMcpHttpClient,
        transferHttpClient: OkHttpClient = mediaTransferHttpClient,
        cancelClient: OkHttpClient = cancelHttpClient,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        maxPollDurationMs: Long = DEFAULT_MAX_POLL_DURATION_MS,
    ): GflowVideoOperationResult {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val args = JSONObject()
            .put("source", params.source)
            .put("prompt", params.prompt)
            .put("wait", false)
        params.duration?.let { args.put("duration", it) }
        if (params.referenceImagePaths.isNotEmpty()) {
            args.put("reference_images", JSONArray(params.referenceImagePaths))
        }
        params.aspect?.takeIf { it.isNotBlank() }?.let { args.put("aspect", it) }
        params.project?.takeIf { it.isNotBlank() }?.let { args.put("project", it) }
        if (connection.maxCredits > 0) args.put("max_credits", connection.maxCredits)
        if (connection.profile.isNotBlank()) args.put("profile", connection.profile.trim())

        val payload = executeAsyncTask(
            connection = connection,
            toolName = "gflow_extend_video",
            arguments = args,
            actionLabel = "GFLOW 视频续写",
            runController = runController,
            mcpHttpClient = mcpHttpClient,
            cancelClient = cancelClient,
            pollIntervalMs = pollIntervalMs,
            maxPollDurationMs = maxPollDurationMs,
        )
        return downloadVideosFromPayload(connection, payload, tempFileFactory, runController, transferHttpClient)
    }

    fun editVideo(
        connection: GflowMcpConnection,
        params: GflowVideoEditParams,
        tempFileFactory: () -> File,
        runController: AgentRunController? = null,
        mcpHttpClient: OkHttpClient = asyncMcpHttpClient,
        transferHttpClient: OkHttpClient = mediaTransferHttpClient,
        cancelClient: OkHttpClient = cancelHttpClient,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        maxPollDurationMs: Long = DEFAULT_MAX_POLL_DURATION_MS,
    ): GflowVideoOperationResult {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val args = JSONObject()
            .put("source", params.source)
            .put("prompt", params.prompt)
            .put("wait", false)
        if (params.referenceImagePaths.isNotEmpty()) {
            args.put("reference_images", JSONArray(params.referenceImagePaths))
        }
        params.model?.takeIf { it.isNotBlank() }?.let { args.put("model", it) }
        params.aspect?.takeIf { it.isNotBlank() }?.let { args.put("aspect", it) }
        params.resolution?.takeIf { it.isNotBlank() }?.let { args.put("resolution", it) }
        params.project?.takeIf { it.isNotBlank() }?.let { args.put("project", it) }
        if (connection.maxCredits > 0) args.put("max_credits", connection.maxCredits)
        if (connection.profile.isNotBlank()) args.put("profile", connection.profile.trim())

        val payload = executeAsyncTask(
            connection = connection,
            toolName = "gflow_edit_video",
            arguments = args,
            actionLabel = "GFLOW 视频编辑",
            runController = runController,
            mcpHttpClient = mcpHttpClient,
            cancelClient = cancelClient,
            pollIntervalMs = pollIntervalMs,
            maxPollDurationMs = maxPollDurationMs,
        )
        return downloadVideosFromPayload(connection, payload, tempFileFactory, runController, transferHttpClient)
    }

    fun upscaleVideo(
        connection: GflowMcpConnection,
        mediaId: String,
        scale: String = "1080p",
        project: String? = null,
        tempFileFactory: () -> File,
        runController: AgentRunController? = null,
        mcpHttpClient: OkHttpClient = syncMcpHttpClient,
        transferHttpClient: OkHttpClient = mediaTransferHttpClient,
    ): GflowVideoOperationResult {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val normalizedScale = scale.trim().lowercase()
        val args = JSONObject()
            .put("media_id", mediaId.trim())
            .put("scale", normalizedScale)
        if (!project.isNullOrBlank()) args.put("project", project.trim())
        if (connection.profile.isNotBlank()) args.put("profile", connection.profile.trim())

        val payload = executeSyncTool(
            connection = connection,
            toolName = "gflow_upscale_video",
            arguments = args,
            actionLabel = "GFLOW 视频超分",
            chargedOnUnknown = if (normalizedScale == "4k") "maybe" else "no",
            runController = runController,
            mcpHttpClient = mcpHttpClient,
        )
        val result = downloadVideosFromPayload(
            connection = connection,
            payload = payload,
            tempFileFactory = tempFileFactory,
            runController = runController,
            transferHttpClient = transferHttpClient,
            fallbackMediaId = mediaId.trim(),
            fallbackProjectId = project?.trim(),
        )
        return result
    }

    fun assembleVideo(
        connection: GflowMcpConnection,
        clips: List<String>,
        outFile: String? = null,
        tempFileFactory: () -> File,
        runController: AgentRunController? = null,
        mcpHttpClient: OkHttpClient = syncMcpHttpClient,
        transferHttpClient: OkHttpClient = mediaTransferHttpClient,
    ): GflowVideoOperationResult {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val safeOutFile = sanitizeAssembleOutFile(outFile)
        val args = JSONObject()
            .put("clips", JSONArray(clips))
            .put("out_file", safeOutFile)
        if (connection.profile.isNotBlank()) args.put("profile", connection.profile.trim())

        val payload = executeSyncTool(
            connection = connection,
            toolName = "gflow_video_assemble",
            arguments = args,
            actionLabel = "GFLOW 视频拼接",
            chargedOnUnknown = "no",
            runController = runController,
            mcpHttpClient = mcpHttpClient,
        )
        return downloadVideosFromPayload(connection, payload, tempFileFactory, runController, transferHttpClient)
    }

    fun chainVideo(
        connection: GflowMcpConnection,
        params: GflowVideoChainParams,
        tempFileFactory: () -> File,
        runController: AgentRunController? = null,
        mcpHttpClient: OkHttpClient = asyncMcpHttpClient,
        transferHttpClient: OkHttpClient = mediaTransferHttpClient,
        cancelClient: OkHttpClient = cancelHttpClient,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        maxPollDurationMs: Long = DEFAULT_MAX_POLL_DURATION_MS,
    ): GflowVideoOperationResult {
        runController?.throwIfCancelled()
        validateConnection(connection)
        val args = JSONObject()
            .put("prompts", JSONArray(params.prompts))
            .put("model", params.model.trim().ifEmpty { GflowMcpConfig.DEFAULT_VIDEO_MODEL })
            .put("aspect", params.aspect)
            .put("assemble", params.assemble)
            .put("wait", false)
        params.duration?.let { args.put("duration", it) }
        params.resolution?.takeIf { it.isNotBlank() }?.let { args.put("resolution", it) }
        params.initialFramePath?.takeIf { it.isNotBlank() }?.let { args.put("initial_frame", it) }
        if (params.referenceImagePaths.isNotEmpty()) {
            args.put("reference_images", JSONArray(params.referenceImagePaths))
        }
        if (connection.maxCredits > 0) args.put("max_credits", connection.maxCredits)
        if (connection.profile.isNotBlank()) args.put("profile", connection.profile.trim())

        val payload = executeAsyncTask(
            connection = connection,
            toolName = "gflow_chain_video",
            arguments = args,
            actionLabel = "GFLOW 串联视频生成",
            runController = runController,
            mcpHttpClient = mcpHttpClient,
            cancelClient = cancelClient,
            pollIntervalMs = pollIntervalMs,
            maxPollDurationMs = maxPollDurationMs,
        )
        return downloadChainVideosFromPayload(connection, payload, tempFileFactory, runController, transferHttpClient)
    }

    // -------------------------------------------------------------------------
    // 内部协议执行：SEP-2663 异步轮询、同步调用、取消、上传与解析
    // -------------------------------------------------------------------------

    private fun executeAsyncTask(
        connection: GflowMcpConnection,
        toolName: String,
        arguments: JSONObject,
        actionLabel: String,
        runController: AgentRunController?,
        mcpHttpClient: OkHttpClient,
        cancelClient: OkHttpClient,
        pollIntervalMs: Long,
        maxPollDurationMs: Long,
    ): JSONObject {
        runController?.throwIfCancelled()
        var activeTaskId: String? = null
        try {
            createMcpClient(connection, mcpHttpClient).use { client ->
                val binding = runController?.register { client.close() }
                try {
                    val submitRaw = try {
                        // 严禁对生成类工具做会话或网络自动重试，避免重复扣费。
                        client.callToolRaw(toolName, arguments, allowSessionRetry = false)
                    } catch (err: Exception) {
                        if (runController?.isCancelled == true) throw AgentRunCancelledException()
                        throw mapTransportError(actionLabel, err, chargedOnUnknown = "maybe")
                    }
                    val submitPayload = extractToolPayload(submitRaw)
                    if (submitRaw.optBoolean("isError", false) ||
                        submitPayload.optString("status").trim().lowercase() in FAILURE_STATUSES
                    ) {
                        throw parseGflowError(submitPayload, fallbackMessage = "${actionLabel}提交失败")
                    }
                    val submitStatus = submitPayload.optString("status").trim().lowercase()
                    if (submitStatus in setOf("completed", "ok", "succeeded")) {
                        return submitPayload
                    }
                    val taskId = submitPayload.optString("task_id").trim()
                    if (taskId.isEmpty()) {
                        throw GflowMcpException(
                            code = "GFLOW_MISSING_TASK_ID",
                            message = "${actionLabel}未返回 task_id，无法跟踪任务进度",
                            charged = "maybe",
                        )
                    }
                    activeTaskId = taskId

                    val deadlineMs = System.currentTimeMillis() + maxPollDurationMs
                    var consecutivePollIoErrors = 0
                    while (true) {
                        if (pollIntervalMs > 0L) {
                            if (runController != null) {
                                runController.awaitRetryDelay(pollIntervalMs)
                            } else {
                                Thread.sleep(pollIntervalMs)
                            }
                        }
                        runController?.throwIfCancelled()

                        val taskState = try {
                            client.getTask(taskId).also { consecutivePollIoErrors = 0 }
                        } catch (err: Exception) {
                            if (runController?.isCancelled == true) throw AgentRunCancelledException()
                            if (err is McpHttpStatusException || err is McpJsonRpcException) {
                                throw mapTransportError(actionLabel, err, chargedOnUnknown = "maybe")
                            }
                            consecutivePollIoErrors += 1
                            if (consecutivePollIoErrors >= MAX_CONSECUTIVE_POLL_IO_ERRORS ||
                                System.currentTimeMillis() >= deadlineMs
                            ) {
                                throw mapTransportError(actionLabel, err, chargedOnUnknown = "maybe")
                            }
                            continue
                        }

                        val taskStatus = taskState.optString("status").trim().lowercase()
                        when (taskStatus) {
                            "completed" -> {
                                activeTaskId = null
                                val toolResult = taskState.optJSONObject("result") ?: taskState
                                val finalPayload = extractToolPayload(toolResult)
                                val finalStatus = finalPayload.optString("status").trim().lowercase()
                                if (toolResult.optBoolean("isError", false) || finalStatus in FAILURE_STATUSES) {
                                    throw parseGflowError(finalPayload, fallbackMessage = "${actionLabel}执行失败")
                                }
                                return finalPayload
                            }
                            "cancelled", "failed" -> {
                                activeTaskId = null
                                val statusMsg = taskState.nullableString("statusMessage")
                                val innerResult = taskState.optJSONObject("result")
                                if (innerResult != null) {
                                    val innerPayload = extractToolPayload(innerResult)
                                    if (innerPayload.has("error")) {
                                        throw parseGflowError(
                                            innerPayload,
                                            fallbackMessage = statusMsg ?: "${actionLabel}已中断（$taskStatus）",
                                        )
                                    }
                                }
                                val inferredCharged = inferChargedFromStatusMessage(statusMsg)
                                throw GflowMcpException(
                                    code = if (taskStatus == "cancelled") "GFLOW_TASK_CANCELLED" else "GFLOW_TASK_FAILED",
                                    message = statusMsg ?: "${actionLabel}已中断（$taskStatus）",
                                    charged = inferredCharged,
                                    remediationHint = if (inferredCharged == "maybe") {
                                        "任务提交后被中断，请在 Google Flow 项目中核对生成记录后再决定是否重试。"
                                    } else {
                                        null
                                    },
                                )
                            }
                            else -> {
                                if (System.currentTimeMillis() >= deadlineMs) {
                                    activeTaskId = null
                                    throw GflowMcpException(
                                        code = "GFLOW_POLL_TIMEOUT",
                                        message = "${actionLabel}轮询超时，任务可能仍在 GFLOW 服务端运行",
                                        charged = "maybe",
                                        remediationHint = "请勿立即重复提交，可在 GFLOW 项目中查看已完成结果。",
                                    )
                                }
                            }
                        }
                    }
                } finally {
                    binding?.close()
                }
            }
        } catch (cancelled: AgentRunCancelledException) {
            val taskId = activeTaskId
            if (!taskId.isNullOrBlank()) {
                sendBestEffortCancel(connection, taskId, cancelClient)
            }
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            val taskId = activeTaskId
            if (!taskId.isNullOrBlank()) {
                sendBestEffortCancel(connection, taskId, cancelClient)
            }
            throw AgentRunCancelledException()
        }
    }

    private fun executeSyncTool(
        connection: GflowMcpConnection,
        toolName: String,
        arguments: JSONObject,
        actionLabel: String,
        chargedOnUnknown: String,
        runController: AgentRunController?,
        mcpHttpClient: OkHttpClient,
    ): JSONObject {
        runController?.throwIfCancelled()
        createMcpClient(connection, mcpHttpClient).use { client ->
            val binding = runController?.register { client.close() }
            try {
                val raw = try {
                    client.callToolRaw(toolName, arguments, allowSessionRetry = false)
                } catch (err: Exception) {
                    if (runController?.isCancelled == true) throw AgentRunCancelledException()
                    throw mapTransportError(actionLabel, err, chargedOnUnknown = chargedOnUnknown)
                }
                val payload = extractToolPayload(raw)
                if (raw.optBoolean("isError", false) ||
                    payload.optString("status").trim().lowercase() in FAILURE_STATUSES
                ) {
                    throw parseGflowError(payload, fallbackMessage = "${actionLabel}失败")
                }
                return payload
            } finally {
                binding?.close()
            }
        }
    }

    internal fun sendBestEffortCancel(
        connection: GflowMcpConnection,
        taskId: String,
        cancelClient: OkHttpClient = cancelHttpClient,
    ): String? {
        return runCatching {
            createMcpClient(connection, cancelClient).use { client ->
                client.cancelTask(taskId)
                val statusMsg = runCatching { client.getTask(taskId).nullableString("statusMessage") }.getOrNull()
                val charged = inferChargedFromStatusMessage(statusMsg)
                runCatching {
                    AndroidAgentLogger.info(
                        "GFLOW task cancelled: taskId=${taskId.take(16)}, charged=${charged ?: "unknown"}"
                    )
                }
                statusMsg
            }
        }.onFailure { err ->
            runCatching {
                AndroidAgentLogger.warn("GFLOW best-effort tasks/cancel failed: type=${err.safeLogType()}")
            }
        }.getOrNull()
    }

    private fun executeUpload(
        connection: GflowMcpConnection,
        url: String,
        safeFileName: String,
        body: okhttp3.RequestBody,
        runController: AgentRunController?,
        httpClient: OkHttpClient,
    ): GflowUploadedMedia {
        val req = Request.Builder()
            .url(url)
            .post(body)
            .header("X-Filename", safeFileName)
            .applyBearer(connection.bearerToken)
            .build()
        val call = httpClient.newCall(req)
        val binding = runController?.register { call.cancel() }
        try {
            call.execute().use { response ->
                val rawBody = readBoundedErrorText(response)
                if (!response.isSuccessful) {
                    val parsed = runCatching { JSONObject(rawBody) }.getOrNull()
                    val detail = parsed?.optString("detail")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: parsed?.optString("error")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: "HTTP ${response.code}"
                    throw GflowMcpException(
                        code = "GFLOW_UPLOAD_HTTP_${response.code}",
                        message = "上传参考媒体到 GFLOW 失败（$detail）",
                        httpCode = response.code,
                        charged = "no",
                    )
                }
                val json = runCatching { JSONObject(rawBody) }.getOrElse {
                    throw GflowMcpException("GFLOW_UPLOAD_INVALID_JSON", "GFLOW 上传接口返回了无效 JSON", charged = "no")
                }
                val serverPath = json.optString("path").trim()
                val relPath = json.optString("rel_path").trim()
                if (serverPath.isEmpty()) {
                    throw GflowMcpException("GFLOW_UPLOAD_MISSING_PATH", "GFLOW 上传响应缺少服务端文件路径", charged = "no")
                }
                return GflowUploadedMedia(
                    path = serverPath,
                    relPath = relPath,
                    bytes = json.optLong("bytes", 0L),
                    mimeType = json.optString("mime_type").trim(),
                )
            }
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (err: GflowMcpException) {
            throw err
        } catch (err: IOException) {
            if (runController?.isCancelled == true) throw AgentRunCancelledException()
            throw GflowMcpException("GFLOW_UPLOAD_IO", "上传参考媒体到 GFLOW 时发生网络异常", charged = "no")
        } finally {
            binding?.close()
        }
    }

    private fun downloadVideosFromPayload(
        connection: GflowMcpConnection,
        payload: JSONObject,
        tempFileFactory: () -> File,
        runController: AgentRunController?,
        transferHttpClient: OkHttpClient,
        fallbackMediaId: String? = null,
        fallbackProjectId: String? = null,
    ): GflowVideoOperationResult {
        val relPaths = extractMediaPaths(payload)
        if (relPaths.isEmpty()) {
            throw GflowMcpException("GFLOW_EMPTY_OUTPUT", "GFLOW 任务已完成但未返回可下载的视频路径")
        }
        val rawFiles = extractRawFiles(payload)
        val mediaId = payload.nullableString("flow_media_id")
            ?: payload.nullableString("media_id")
            ?: fallbackMediaId
        val projectId = payload.nullableString("flow_project_id")
            ?: payload.nullableString("project_id")
            ?: fallbackProjectId
        val downloaded = mutableListOf<GflowDownloadedVideo>()
        try {
            relPaths.forEachIndexed { index, relPath ->
                runController?.throwIfCancelled()
                val tmp = tempFileFactory()
                val item = downloadVideoToFile(
                    connection = connection,
                    relPath = relPath,
                    tempFile = tmp,
                    runController = runController,
                    httpClient = transferHttpClient,
                )
                downloaded += item.copy(
                    remoteMediaId = mediaId,
                    remoteProjectId = projectId,
                    remotePath = rawFiles.getOrNull(index) ?: relPath,
                )
            }
        } catch (throwable: Throwable) {
            downloaded.forEach { runCatching { if (it.tempFile.exists()) it.tempFile.delete() } }
            throw throwable
        }
        return GflowVideoOperationResult(
            videos = downloaded,
            creditsSpent = payload.nullableInt("credits_spent"),
            completedLinks = payload.nullableInt("completed_links"),
            totalLinks = payload.nullableInt("total_links"),
        )
    }

    private fun downloadChainVideosFromPayload(
        connection: GflowMcpConnection,
        payload: JSONObject,
        tempFileFactory: () -> File,
        runController: AgentRunController?,
        transferHttpClient: OkHttpClient,
    ): GflowVideoOperationResult {
        val assembledRel = payload.nullableString("assembled_media_path")
        val assembledRaw = payload.nullableString("assembled_file")
        val projectId = payload.nullableString("flow_project_id")
        val primaryMediaId = payload.nullableString("flow_media_id")
        val creditsSpent = payload.nullableInt("credits_spent")
        val completedLinks = payload.nullableInt("completed_links")
        val totalLinks = payload.nullableInt("total_links")

        if (!assembledRel.isNullOrBlank()) {
            val tmp = tempFileFactory()
            val item = downloadVideoToFile(
                connection = connection,
                relPath = assembledRel,
                tempFile = tmp,
                runController = runController,
                httpClient = transferHttpClient,
            )
            return GflowVideoOperationResult(
                videos = listOf(
                    item.copy(
                        remoteMediaId = primaryMediaId,
                        remoteProjectId = projectId,
                        remotePath = assembledRaw ?: assembledRel,
                    ),
                ),
                creditsSpent = creditsSpent,
                completedLinks = completedLinks,
                totalLinks = totalLinks,
            )
        }

        // 未拼接（assemble=false）或仅成功单段时，逐段下载 clips 并保留各段 flow_media_id。
        val clipsArr = payload.optJSONArray("clips")
        val downloaded = mutableListOf<GflowDownloadedVideo>()
        try {
            if (clipsArr != null && clipsArr.length() > 0) {
                for (i in 0 until clipsArr.length()) {
                    runController?.throwIfCancelled()
                    val clip = clipsArr.optJSONObject(i) ?: continue
                    val rel = clip.nullableString("media_path")
                        ?: deriveRelativeFallback(clip.nullableString("file"))
                        ?: continue
                    val tmp = tempFileFactory()
                    val item = downloadVideoToFile(
                        connection = connection,
                        relPath = rel,
                        tempFile = tmp,
                        runController = runController,
                        httpClient = transferHttpClient,
                    )
                    downloaded += item.copy(
                        remoteMediaId = clip.nullableString("flow_media_id") ?: primaryMediaId,
                        remoteProjectId = projectId,
                        remotePath = clip.nullableString("file") ?: rel,
                    )
                }
            }
            if (downloaded.isEmpty()) {
                return downloadVideosFromPayload(
                    connection = connection,
                    payload = payload,
                    tempFileFactory = tempFileFactory,
                    runController = runController,
                    transferHttpClient = transferHttpClient,
                )
            }
        } catch (throwable: Throwable) {
            downloaded.forEach { runCatching { if (it.tempFile.exists()) it.tempFile.delete() } }
            throw throwable
        }
        return GflowVideoOperationResult(
            videos = downloaded,
            creditsSpent = creditsSpent,
            completedLinks = completedLinks,
            totalLinks = totalLinks,
        )
    }

    internal fun extractToolPayload(toolResult: JSONObject): JSONObject {
        toolResult.optJSONObject("structuredContent")?.let { return it }
        val content = toolResult.optJSONArray("content")
        if (content != null) {
            for (i in 0 until content.length()) {
                val item = content.optJSONObject(i) ?: continue
                val text = item.optString("text").trim()
                if (text.startsWith("{")) {
                    runCatching { JSONObject(text) }.getOrNull()?.let { return it }
                }
            }
        }
        return toolResult
    }

    internal fun extractMediaPaths(payload: JSONObject): List<String> {
        val out = mutableListOf<String>()
        val mediaPaths = payload.optJSONArray("media_paths")
        if (mediaPaths != null) {
            for (i in 0 until mediaPaths.length()) {
                val p = mediaPaths.optString(i).trim()
                if (p.isNotEmpty()) out += p.replace('\\', '/')
            }
        }
        if (out.isNotEmpty()) return out
        payload.nullableString("assembled_media_path")?.let { return listOf(it.replace('\\', '/')) }
        for (raw in extractRawFiles(payload)) {
            deriveRelativeFallback(raw)?.let { out += it }
        }
        return out
    }

    private fun extractRawFiles(payload: JSONObject): List<String> {
        val out = mutableListOf<String>()
        val files = payload.optJSONArray("files")
        if (files != null) {
            for (i in 0 until files.length()) {
                val p = files.optString(i).trim()
                if (p.isNotEmpty()) out += p
            }
        }
        if (out.isEmpty()) {
            payload.nullableString("output_file")?.let { out += it }
            payload.nullableString("path")?.let { if (it !in out) out += it }
            payload.nullableString("assembled_file")?.let { if (it !in out) out += it }
        }
        return out
    }

    internal fun deriveRelativeFallback(rawPath: String?): String? {
        val normalized = rawPath?.trim()?.replace('\\', '/') ?: return null
        if (normalized.isEmpty()) return null
        val isAbsolute = normalized.startsWith("/") ||
            (normalized.length >= 2 && normalized[1] == ':')
        if (!isAbsolute) return normalized
        val markers = listOf("/output/", "/images/", "/videos/", "/_eta_uploads/")
        for (marker in markers) {
            val idx = normalized.lowercase().indexOf(marker)
            if (idx >= 0) {
                val rel = if (marker == "/output/") {
                    normalized.substring(idx + marker.length)
                } else {
                    normalized.substring(idx + 1)
                }.trimStart('/')
                if (rel.isNotEmpty()) return rel
            }
        }
        return null
    }

    internal fun parseGflowError(
        payload: JSONObject,
        fallbackMessage: String,
    ): GflowMcpException {
        val errObj = payload.optJSONObject("error")
        val rawErrText = if (errObj == null) payload.nullableString("error") else null
        val message = errObj?.nullableString("message")
            ?: errObj?.nullableString("detail")
            ?: errObj?.nullableString("title")
            ?: rawErrText
            ?: payload.nullableString("message")
            ?: fallbackMessage
        val remediationHint = errObj?.nullableString("remediation_hint")
            ?: payload.nullableString("remediation_hint")
        val charged = (errObj?.nullableString("charged") ?: payload.nullableString("charged"))
            ?.lowercase()
            ?.takeIf { it in setOf("no", "maybe", "yes") }
        val httpStatus = errObj?.nullableInt("status")
        val rawType = errObj?.nullableString("type")
            ?: errObj?.nullableString("code")
            ?: payload.nullableString("status")
        val codeToken = rawType
            ?.substringAfterLast('/')
            ?.substringAfterLast('#')
            ?.replace('-', '_')
            ?.uppercase()
            ?.takeIf { SAFE_TOKEN_REGEX.matches(it) }
            ?: "ERROR"
        val partialPaths = extractMediaPaths(payload)
        val rawFiles = extractRawFiles(payload)
        val clipsArr = payload.optJSONArray("clips")
        val clipMetaByRelPath = buildMap {
            if (clipsArr != null) {
                for (i in 0 until clipsArr.length()) {
                    val clip = clipsArr.optJSONObject(i) ?: continue
                    val rel = clip.nullableString("media_path")?.replace('\\', '/')
                        ?: deriveRelativeFallback(clip.nullableString("file"))
                        ?: continue
                    put(rel, clip.nullableString("flow_media_id") to clip.nullableString("file"))
                }
            }
        }
        val fallbackMediaId = payload.nullableString("flow_media_id") ?: payload.nullableString("media_id")
        val partialMediaIds = partialPaths.map { rel -> clipMetaByRelPath[rel]?.first ?: fallbackMediaId }
        val partialRemotePaths = partialPaths.mapIndexed { idx, rel ->
            clipMetaByRelPath[rel]?.second ?: rawFiles.getOrNull(idx) ?: rel
        }
        return GflowMcpException(
            code = if (codeToken.startsWith("GFLOW_")) codeToken else "GFLOW_$codeToken",
            message = message,
            httpCode = httpStatus,
            charged = charged,
            remediationHint = remediationHint,
            completedLinks = payload.nullableInt("completed_links"),
            totalLinks = payload.nullableInt("total_links"),
            creditsSpent = payload.nullableInt("credits_spent"),
            partialMediaPaths = partialPaths,
            partialMediaIds = partialMediaIds,
            partialRemotePaths = partialRemotePaths,
            remoteProjectId = payload.nullableString("flow_project_id") ?: payload.nullableString("project_id"),
        )
    }

    private fun mapTransportError(
        label: String,
        err: Exception,
        chargedOnUnknown: String,
    ): GflowMcpException = when (err) {
        is GflowMcpException -> err
        is McpHttpStatusException -> when (err.code) {
            401, 403 -> GflowMcpException(
                code = "GFLOW_HTTP_${err.code}",
                message = "${label}失败：GFLOW Bearer Token 无效或未授权（HTTP ${err.code}）",
                httpCode = err.code,
                charged = "no",
                remediationHint = "请检查 GFLOW MCP 设置中的 Bearer Token 或关联的 MCP 服务器凭据。",
            )
            404 -> GflowMcpException(
                code = "GFLOW_HTTP_404",
                message = "${label}失败：GFLOW MCP 路径不存在或会话已过期（HTTP 404）",
                httpCode = 404,
                charged = chargedOnUnknown,
            )
            else -> GflowMcpException(
                code = "GFLOW_HTTP_${err.code}",
                message = "${label}失败：GFLOW 服务返回 HTTP ${err.code}",
                httpCode = err.code,
                charged = chargedOnUnknown,
            )
        }
        is McpJsonRpcException -> GflowMcpException(
            code = "GFLOW_RPC_${err.code}",
            message = err.message ?: "${label}返回 MCP 协议错误（code=${err.code}）",
            charged = chargedOnUnknown,
        )
        is SocketTimeoutException -> GflowMcpException(
            code = "GFLOW_TIMEOUT",
            message = "${label}请求超时（未自动重试以避免重复扣费）",
            charged = chargedOnUnknown,
            remediationHint = if (chargedOnUnknown != "no") {
                "请求已发出但未在超时内收到响应，请先核对 Google Flow 项目记录。"
            } else {
                null
            },
        )
        else -> GflowMcpException(
            code = "GFLOW_NETWORK_ERROR",
            message = "${label}连接失败：${err.message?.take(120) ?: err.javaClass.simpleName}",
            charged = chargedOnUnknown,
        )
    }

    private fun inferChargedFromStatusMessage(statusMessage: String?): String? {
        val lower = statusMessage?.lowercase().orEmpty()
        return when {
            lower.contains("nothing was charged") || lower.contains("before it was submitted") -> "no"
            lower.contains("may have been spent") || lower.contains("may still run") || lower.contains("abandoned") -> "maybe"
            else -> null
        }
    }

    private fun validateConnection(connection: GflowMcpConnection) {
        ImageGenSettingsRepository.validateEndpointUrl(connection.endpointUrl)?.let { err ->
            throw GflowMcpException("GFLOW_INVALID_URL", err, charged = "no")
        }
    }

    private fun createMcpClient(
        connection: GflowMcpConnection,
        httpClient: OkHttpClient,
    ): McpHttpClient {
        val token = connection.bearerToken.trim().takeIf { it.isNotEmpty() }
        val server = McpServerSetting(
            id = "gflow_mcp_media",
            name = "GFLOW MCP",
            url = connection.endpointUrl.trim(),
            transportType = McpTransportType.HTTP,
            protocolMode = McpProtocolMode.LEGACY,
            authorizationType = if (token != null) McpAuthorizationType.BEARER else McpAuthorizationType.NONE,
        )
        return McpHttpClient(
            server = server,
            bearerToken = token,
            httpClient = httpClient,
            maxResponseBytes = GFLOW_MAX_MCP_RESPONSE_BYTES,
        )
    }

    private fun Request.Builder.applyBearer(bearerToken: String): Request.Builder = apply {
        bearerToken.trim().takeIf { it.isNotEmpty() }?.let { token ->
            header("Authorization", "Bearer $token")
        }
    }

    private fun readBoundedErrorText(response: okhttp3.Response): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        response.body.byteStream().use { input ->
            while (out.size() < MAX_ERROR_BODY_BYTES) {
                val read = input.read(buf, 0, minOf(buf.size, MAX_ERROR_BODY_BYTES - out.size()))
                if (read <= 0) break
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun sanitizeUploadFileName(raw: String, mimeType: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(80)
        if (base.contains('.')) return base
        val ext = when {
            mimeType.startsWith("image/") -> extensionForImageMime(mimeType)
            mimeType.contains("webm", ignoreCase = true) -> "webm"
            mimeType.contains("quicktime", ignoreCase = true) -> "mov"
            mimeType.contains("matroska", ignoreCase = true) -> "mkv"
            else -> "mp4"
        }
        return "${base.ifEmpty { "upload" }}.$ext"
    }

    private fun sanitizeAssembleOutFile(raw: String?): String {
        val candidate = raw?.trim()
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
            ?.takeIf { it.isNotBlank() && !it.startsWith(".") && it.endsWith(".mp4", ignoreCase = true) }
        return candidate ?: "assembled_${UUID.randomUUID().toString().take(8)}.mp4"
    }

    private fun extensionForImageMime(mimeType: String): String = when (mimeType.lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        else -> "png"
    }

    private fun normalizeVideoMimeType(headerMime: String, relPath: String): String {
        val lowerHeader = headerMime.lowercase()
        if (lowerHeader.startsWith("video/") || lowerHeader == "image/gif") return lowerHeader
        return when (relPath.substringAfterLast('.', "").lowercase()) {
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "gif" -> "image/gif"
            else -> "video/mp4"
        }
    }

    private fun JSONObject.nullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.nullableInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key)
        return if (raw is Number) raw.toInt() else (raw as? String)?.trim()?.toIntOrNull()
    }
}
