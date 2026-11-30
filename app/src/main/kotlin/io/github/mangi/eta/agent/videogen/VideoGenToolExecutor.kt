package io.github.mangi.eta.agent.videogen

import android.content.Context
import io.github.mangi.eta.agent.imagegen.ImageGenException
import io.github.mangi.eta.agent.imagegen.ImageGenInputImage
import io.github.mangi.eta.agent.imagegen.ImageGenToolExecutor
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.VideoGenAspectRatio
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenModelPresets
import io.github.mangi.eta.data.model.VideoGenResolution
import io.github.mangi.eta.data.model.VideoGenRuntimeConfig
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * 执行 `generate_video` 工具调用：
 * - 支持 `generate` / `extend` / `edit` / `upscale` / `assemble` / `chain` 全部 6 种动作；
 * - 复用 `ImageGenToolExecutor` 的参考图白名单与压缩安全边界；
 * - 严格校验源视频引用：`latest_generated_video`（Room 可见历史优先 + 会话兜底）、`vid_...` 受管资产（优先复用远端 `remoteMediaId`/`remotePath` 免重复上传）或公共共享存储视频（流式上传，250 MB 上限）；
 * - 流式下载生成视频到临时文件并原子提交 `GeneratedVideoStore`，向模型返回精简 JSON，通过 `ToolResult.command` 回传 `GeneratedVideoActivityPayload`。
 */
internal class VideoGenToolExecutor(
    context: Context,
    private val conversationId: String?,
    private val sessionKey: String,
    private val currentTurnUserImages: () -> List<AgentModelClient.ModelImage>,
    private val runController: AgentRunController,
    private val configProvider: (() -> VideoGenRuntimeConfig)? = null,
    private val asyncHttpClient: OkHttpClient = GflowMcpMediaClient.asyncMcpHttpClient,
    private val syncHttpClient: OkHttpClient = GflowMcpMediaClient.syncMcpHttpClient,
    private val transferHttpClient: OkHttpClient = GflowMcpMediaClient.mediaTransferHttpClient,
    private val cancelHttpClient: OkHttpClient = GflowMcpMediaClient.cancelHttpClient,
    private val pollIntervalMs: Long = GflowMcpMediaClient.DEFAULT_POLL_INTERVAL_MS,
    private val geminiLroHttpClient: OkHttpClient = GeminiVideoClient.lroHttpClient,
    private val geminiStreamHttpClient: OkHttpClient = GeminiVideoClient.streamHttpClient,
    private val geminiDownloadHttpClient: OkHttpClient = GeminiVideoClient.downloadHttpClient,
) {
    private val appContext = context.applicationContext

    private data class ResolvedVideoSource(
        val record: GeneratedVideoRecord?,
        val localFile: File,
        val mimeType: String,
    )

    fun execute(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        runController.throwIfCancelled()
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrElse {
            return failure("INVALID_ARGUMENTS", "视频生成工具参数不是合法的 JSON")
        }
        val action = args.optString("action").trim().lowercase().ifEmpty { "generate" }
        if (action !in SUPPORTED_ACTIONS) {
            return failure("UNSUPPORTED_ACTION", "不支持的视频操作：$action（仅支持 generate/extend/edit/upscale/assemble/chain）")
        }

        val config = configProvider?.invoke()
            ?: runBlocking { ImageGenSettingsRepository.resolveVideoGenRuntimeConfig(appContext) }
        if (!config.enabled) {
            return failure("VIDEO_GEN_DISABLED", "AI 视频生成功能尚未启用，请前往「设置 → AI 视频」开启")
        }
        if (config.endpointUrl.isBlank()) {
            val missingMsg = when (config.backend) {
                VideoGenBackend.GFLOW_MCP -> "未配置 GFLOW MCP 服务地址，请前往「设置 → AI 视频」填写或关联 MCP 服务器"
                VideoGenBackend.GEMINI -> "未配置 Google Gemini 视频接口地址，请前往「设置 → AI 视频」检查或关联 Gemini 服务商"
            }
            return failure("VIDEO_GEN_MISSING_ENDPOINT", missingMsg)
        }
        if (config.backend == VideoGenBackend.GEMINI && config.apiKey.isBlank()) {
            return failure("VIDEO_GEN_MISSING_API_KEY", "未配置 Google Gemini 视频 API Key，请前往「设置 → AI 视频」填写或关联 Gemini 服务商")
        }
        ImageGenSettingsRepository.validateEndpointUrl(config.endpointUrl)?.let { err ->
            return failure("VIDEO_GEN_INVALID_URL", err)
        }

        val effectiveModel = args.optString("model").trim().ifEmpty { config.model }
        val effectiveConfig = config.copy(model = effectiveModel)
        val connection = GflowMcpConnection(
            endpointUrl = effectiveConfig.endpointUrl,
            bearerToken = effectiveConfig.bearerToken,
            profile = effectiveConfig.profile,
            maxCredits = effectiveConfig.maxCredits,
        )

        val prompt = args.optString("prompt").trim()
        val displayPrompt = prompt.ifEmpty {
            val promptsArr = args.optJSONArray("prompts")
            if (promptsArr != null && promptsArr.length() > 0) {
                (0 until promptsArr.length())
                    .mapNotNull { promptsArr.optString(it).trim().takeIf(String::isNotEmpty) }
                    .joinToString(" → ")
            } else {
                ""
            }
        }
        val aspectArg = args.optString("aspect_ratio").trim()
        val effectiveAspect = if (aspectArg.isNotEmpty()) {
            VideoGenAspectRatio.fromWireValue(aspectArg)
        } else {
            effectiveConfig.defaultAspectRatio
        }
        val rawDuration = if (args.has("duration") && !args.isNull("duration")) {
            args.optInt("duration", 0).takeIf { it > 0 }
        } else {
            null
        }
        val resolutionArg = args.optString("resolution").trim()
        val effectiveResolution = if (resolutionArg.isNotEmpty()) {
            VideoGenResolution.fromWireValue(resolutionArg)
        } else {
            effectiveConfig.effectiveDefaultResolution
        }

        return try {
            when (effectiveConfig.backend) {
                VideoGenBackend.GFLOW_MCP -> when (action) {
                    "generate" -> executeGenerate(args, effectiveConfig, connection, prompt, effectiveAspect, rawDuration, effectiveResolution)
                    "extend" -> executeExtend(args, effectiveConfig, connection, prompt, aspectArg, rawDuration, effectiveResolution)
                    "edit" -> executeEdit(args, effectiveConfig, connection, prompt, aspectArg, resolutionArg, effectiveResolution)
                    "upscale" -> executeUpscale(args, effectiveConfig, connection)
                    "assemble" -> executeAssemble(args, effectiveConfig, connection)
                    "chain" -> executeChain(args, effectiveConfig, connection, effectiveAspect, rawDuration, effectiveResolution)
                    else -> failure("UNSUPPORTED_ACTION", "不支持的视频操作：$action")
                }
                VideoGenBackend.GEMINI -> when (action) {
                    "generate" -> executeGeminiGenerate(args, effectiveConfig, prompt, effectiveAspect, rawDuration, effectiveResolution)
                    "edit", "extend" -> executeGeminiEditOrExtend(args, effectiveConfig, action, prompt, aspectArg, rawDuration, resolutionArg)
                    "upscale", "assemble", "chain" -> failure(
                        code = "UNSUPPORTED_ACTION",
                        message = "当前后端为 Google Gemini，不支持 $action 操作（仅支持 generate / edit / extend；超分、拼接与多段串联需切换至 GFLOW MCP 后端）",
                        payload = GeneratedVideoActivityPayload(
                            action = action,
                            prompt = displayPrompt.take(600),
                            model = effectiveModel,
                            backend = effectiveConfig.backend.wireValue,
                            aspectRatio = effectiveAspect.wireValue,
                            durationSec = rawDuration,
                            resolution = effectiveResolution.wireValue,
                            status = "failed",
                            error = "Google Gemini 后端不支持 $action 操作",
                        ),
                    )
                    else -> failure("UNSUPPORTED_ACTION", "不支持的视频操作：$action")
                }
            }
        } catch (error: GeminiVideoException) {
            AndroidAgentLogger.warn("generate_video gemini failed: action=$action, code=${error.code}, http=${error.httpCode}")
            failure(
                code = error.code,
                message = error.message,
                remediationHint = error.remediationHint,
                payload = GeneratedVideoActivityPayload(
                    action = action,
                    prompt = displayPrompt.take(600),
                    model = effectiveModel,
                    backend = effectiveConfig.backend.wireValue,
                    aspectRatio = effectiveAspect.wireValue,
                    durationSec = rawDuration,
                    resolution = effectiveResolution.wireValue,
                    status = "failed",
                    error = error.message,
                    remediationHint = error.remediationHint,
                ),
            )
        } catch (error: ImageGenException) {
            failure(
                code = error.code,
                message = error.message,
                charged = error.charged ?: "no",
                remediationHint = error.remediationHint,
                payload = GeneratedVideoActivityPayload(
                    action = action,
                    prompt = displayPrompt.take(600),
                    model = effectiveModel,
                    backend = effectiveConfig.backend.wireValue,
                    aspectRatio = effectiveAspect.wireValue,
                    durationSec = rawDuration,
                    resolution = effectiveResolution.wireValue,
                    status = "failed",
                    error = error.message,
                    charged = error.charged ?: "no",
                    remediationHint = error.remediationHint,
                ),
            )
        } catch (error: GflowMcpException) {
            AndroidAgentLogger.warn("generate_video failed: action=$action, code=${error.code}, http=${error.httpCode}")
            val status = if (error.code == "GFLOW_TASK_CANCELLED") "cancelled" else "failed"
            val partialSaved = if (
                error.partialMediaPaths.isNotEmpty() &&
                error.code != "GFLOW_TASK_CANCELLED" &&
                !runController.isCancelled
            ) {
                savePartialVideosBestEffort(
                    connection = connection,
                    error = error,
                    action = action,
                    prompt = displayPrompt,
                    config = effectiveConfig,
                    aspectRatio = effectiveAspect.wireValue,
                    resolution = effectiveResolution.wireValue,
                )
            } else {
                emptyList()
            }
            failure(
                code = error.code,
                message = error.message,
                charged = error.charged,
                remediationHint = error.remediationHint,
                completedLinks = error.completedLinks,
                totalLinks = error.totalLinks,
                creditsSpent = error.creditsSpent,
                partialVideos = partialSaved,
                payload = GeneratedVideoActivityPayload(
                    action = action,
                    prompt = displayPrompt.take(600),
                    model = effectiveModel,
                    backend = effectiveConfig.backend.wireValue,
                    aspectRatio = effectiveAspect.wireValue,
                    durationSec = rawDuration,
                    resolution = effectiveResolution.wireValue,
                    status = status,
                    error = error.message,
                    charged = error.charged,
                    remediationHint = error.remediationHint,
                    creditsSpent = error.creditsSpent,
                    completedLinks = error.completedLinks,
                    totalLinks = error.totalLinks,
                    videos = partialSaved.map { rec ->
                        GeneratedVideoActivityPayload.GeneratedVideoItem(
                            id = rec.id,
                            filePath = rec.filePath,
                            mimeType = rec.mimeType,
                            width = rec.width,
                            height = rec.height,
                            durationMs = rec.durationMs,
                            bytes = rec.bytes,
                            remoteMediaId = rec.remoteMediaId,
                        )
                    },
                ),
            )
        } catch (throwable: Exception) {
            runController.throwIfCancelled()
            AndroidAgentLogger.warn("generate_video unexpected error: action=$action, type=${throwable.safeLogType()}")
            val msg = "视频生成执行失败（${throwable.javaClass.simpleName}）"
            failure(
                code = "VIDEO_GEN_ERROR",
                message = msg,
                payload = GeneratedVideoActivityPayload(
                    action = action,
                    prompt = displayPrompt.take(600),
                    model = effectiveModel,
                    backend = effectiveConfig.backend.wireValue,
                    aspectRatio = effectiveAspect.wireValue,
                    durationSec = rawDuration,
                    resolution = effectiveResolution.wireValue,
                    status = "failed",
                    error = msg,
                ),
            )
        }
    }

    private fun executeGenerate(
        args: JSONObject,
        config: VideoGenRuntimeConfig,
        connection: GflowMcpConnection,
        prompt: String,
        aspect: VideoGenAspectRatio,
        rawDuration: Int?,
        resolution: VideoGenResolution,
    ): AgentModelClient.ToolResult {
        if (prompt.isEmpty()) {
            return failure("EMPTY_PROMPT", "生成视频缺少 prompt 提示词参数")
        }
        val capability = config.capability
        val initialFrameRef = args.optString("initial_frame").trim()
        val endFrameRef = args.optString("end_frame").trim()
        val rawRefs = args.optJSONArray("reference_images")
        val requestedMode = args.optString("mode").trim().lowercase()
        val mode = when {
            requestedMode in setOf("t2v", "i2v", "r2v") -> requestedMode
            initialFrameRef.isNotEmpty() -> "i2v"
            rawRefs != null && rawRefs.length() > 0 -> "r2v"
            else -> "t2v"
        }
        if (mode == "i2v" && initialFrameRef.isEmpty()) {
            return failure("MISSING_INITIAL_FRAME", "i2v（图生视频）模式必须提供 initial_frame 首帧图片")
        }
        if (mode == "r2v" && (rawRefs == null || rawRefs.length() == 0)) {
            return failure("MISSING_REFERENCE_IMAGES", "r2v（参考图生视频）模式必须提供至少 1 张 reference_images")
        }

        val initialFrameServerPath = initialFrameRef.takeIf { it.isNotEmpty() }?.let { ref ->
            val img = resolveSingleImageRef(ref)
            uploadInputImage(connection, img, "initial_frame")
        }
        val endFrameServerPath = endFrameRef.takeIf { it.isNotEmpty() }?.let { ref ->
            val img = resolveSingleImageRef(ref)
            uploadInputImage(connection, img, "end_frame")
        }
        val refServerPaths = if (rawRefs != null && rawRefs.length() > 0) {
            resolveAndUploadRefImages(connection, rawRefs, capability.maxReferenceImages)
        } else {
            emptyList()
        }

        val defaultDuration = if (
            mode == "r2v" &&
            !capability.sendsNativeResolutionParam &&
            8 in capability.supportedDurations
        ) {
            8
        } else {
            config.effectiveDefaultDurationSec
        }
        val baseDuration = capability.clampDuration(rawDuration ?: defaultDuration)
        val clampedDuration = if (endFrameServerPath != null && baseDuration > 10) 10 else baseDuration
        val clampedResolution = capability.clampResolution(resolution)
        val nativeResolution = capability.nativeGenerateResolution(clampedResolution)
        val resolutionParam = if (capability.sendsNativeResolutionParam) nativeResolution.wireValue else null

        val rawOpResult = GflowMcpMediaClient.generateVideo(
            connection = connection,
            params = GflowVideoGenerateParams(
                prompt = prompt,
                mode = mode,
                model = config.model,
                aspect = aspect.wireValue,
                duration = clampedDuration,
                resolution = resolutionParam,
                initialFramePath = initialFrameServerPath,
                endFramePath = endFrameServerPath,
                referenceImagePaths = refServerPaths,
                count = 1,
            ),
            tempFileFactory = { GeneratedVideoStore.createTempFile(appContext) },
            runController = runController,
            mcpHttpClient = asyncHttpClient,
            transferHttpClient = transferHttpClient,
            cancelClient = cancelHttpClient,
            pollIntervalMs = pollIntervalMs,
        )
        val (finalOpResult, finalResolution, upscaleWarning) = if (capability.requiresAutoUpscale(clampedResolution)) {
            autoUpscaleGflowResult(
                connection = connection,
                opResult = rawOpResult,
                targetResolution = clampedResolution,
                fallbackResolution = nativeResolution,
            )
        } else {
            Triple(rawOpResult, clampedResolution.wireValue, null)
        }
        return commitAndBuildSuccess(
            action = "generate",
            prompt = prompt,
            config = config,
            aspectRatio = aspect.wireValue,
            durationSec = clampedDuration,
            resolution = finalResolution,
            opResult = finalOpResult,
            upscaleWarning = upscaleWarning,
        )
    }

    private fun executeExtend(
        args: JSONObject,
        config: VideoGenRuntimeConfig,
        connection: GflowMcpConnection,
        prompt: String,
        aspectArg: String,
        rawDuration: Int?,
        effectiveResolution: VideoGenResolution,
    ): AgentModelClient.ToolResult {
        if (prompt.isEmpty()) {
            return failure("EMPTY_PROMPT", "续写视频缺少 prompt 提示词参数")
        }
        val sourceRef = args.optString("source_video").trim().ifEmpty { "latest_generated_video" }
        val resolvedSource = resolveVideoSource(sourceRef)
        val refServerPaths = resolveAndUploadRefImages(connection, args.optJSONArray("reference_images"), maxCount = 3)
        val (sourceArg, projectId) = resolveRemoteVideoArgument(
            connection = connection,
            source = resolvedSource,
            preferLocalServerPath = false,
            requireMediaId = false,
        )
        val duration = rawDuration?.coerceIn(3, 10)
        val aspect = aspectArg.takeIf { it.isNotEmpty() }?.let { VideoGenAspectRatio.fromWireValue(it).wireValue }

        val rawOpResult = GflowMcpMediaClient.extendVideo(
            connection = connection,
            params = GflowVideoExtendParams(
                source = sourceArg,
                prompt = prompt,
                duration = duration,
                referenceImagePaths = refServerPaths,
                aspect = aspect,
                project = projectId,
            ),
            tempFileFactory = { GeneratedVideoStore.createTempFile(appContext) },
            runController = runController,
            mcpHttpClient = asyncHttpClient,
            transferHttpClient = transferHttpClient,
            cancelClient = cancelHttpClient,
            pollIntervalMs = pollIntervalMs,
        )
        val clampedRes = config.capability.clampResolution(effectiveResolution)
        val (finalOpResult, finalResolution, upscaleWarning) = if (config.capability.requiresAutoUpscale(clampedRes)) {
            autoUpscaleGflowResult(
                connection = connection,
                opResult = rawOpResult,
                targetResolution = clampedRes,
                fallbackResolution = config.capability.nativeGenerateResolution(clampedRes),
            )
        } else {
            Triple(rawOpResult, resolvedSource.record?.resolution.orEmpty(), null)
        }
        return commitAndBuildSuccess(
            action = "extend",
            prompt = prompt,
            config = config,
            aspectRatio = aspect ?: resolvedSource.record?.aspectRatio.orEmpty(),
            durationSec = duration,
            resolution = finalResolution,
            opResult = finalOpResult,
            upscaleWarning = upscaleWarning,
        )
    }

    private fun executeEdit(
        args: JSONObject,
        config: VideoGenRuntimeConfig,
        connection: GflowMcpConnection,
        prompt: String,
        aspectArg: String,
        resolutionArg: String,
        effectiveResolution: VideoGenResolution,
    ): AgentModelClient.ToolResult {
        if (prompt.isEmpty()) {
            return failure("EMPTY_PROMPT", "编辑视频缺少 prompt 提示词参数")
        }
        val sourceRef = args.optString("source_video").trim().ifEmpty { "latest_generated_video" }
        val resolvedSource = resolveVideoSource(sourceRef)
        val refServerPaths = resolveAndUploadRefImages(connection, args.optJSONArray("reference_images"), maxCount = 5)
        val editModel = args.optString("model").trim().ifEmpty {
            if (config.capability.supportsEdit) config.model else "omni-1.2"
        }
        val editCapability = VideoGenModelPresets.resolveCapability(VideoGenBackend.GFLOW_MCP, editModel)
        val clampedTargetRes = editCapability.clampResolution(effectiveResolution)
        val nativeEditRes = editCapability.nativeGenerateResolution(clampedTargetRes)
        val needsAutoUpscale = editCapability.requiresAutoUpscale(clampedTargetRes)
        val sendNativeRes = if (resolutionArg.isNotEmpty() && !needsAutoUpscale) nativeEditRes.wireValue else null
        val hasLocalOnlyOptions = refServerPaths.isNotEmpty() || aspectArg.isNotEmpty() || sendNativeRes != null
        val (sourceArg, projectId) = resolveRemoteVideoArgument(
            connection = connection,
            source = resolvedSource,
            preferLocalServerPath = hasLocalOnlyOptions,
            requireMediaId = false,
        )
        val aspect = aspectArg.takeIf { it.isNotEmpty() }?.let { VideoGenAspectRatio.fromWireValue(it).wireValue }

        val rawOpResult = GflowMcpMediaClient.editVideo(
            connection = connection,
            params = GflowVideoEditParams(
                source = sourceArg,
                prompt = prompt,
                referenceImagePaths = refServerPaths,
                model = editModel,
                aspect = aspect,
                resolution = sendNativeRes,
                project = if (hasLocalOnlyOptions) null else projectId,
            ),
            tempFileFactory = { GeneratedVideoStore.createTempFile(appContext) },
            runController = runController,
            mcpHttpClient = asyncHttpClient,
            transferHttpClient = transferHttpClient,
            cancelClient = cancelHttpClient,
            pollIntervalMs = pollIntervalMs,
        )
        val (finalOpResult, finalResolution, upscaleWarning) = if (needsAutoUpscale) {
            autoUpscaleGflowResult(
                connection = connection,
                opResult = rawOpResult,
                targetResolution = clampedTargetRes,
                fallbackResolution = nativeEditRes,
            )
        } else {
            Triple(rawOpResult, sendNativeRes ?: resolvedSource.record?.resolution.orEmpty(), null)
        }
        return commitAndBuildSuccess(
            action = "edit",
            prompt = prompt,
            config = config.copy(model = editModel),
            aspectRatio = aspect ?: resolvedSource.record?.aspectRatio.orEmpty(),
            durationSec = null,
            resolution = finalResolution,
            opResult = finalOpResult,
            upscaleWarning = upscaleWarning,
        )
    }

    private fun executeUpscale(
        args: JSONObject,
        config: VideoGenRuntimeConfig,
        connection: GflowMcpConnection,
    ): AgentModelClient.ToolResult {
        val rawScale = args.optString("scale").trim().lowercase().ifEmpty { "1080p" }
        if (rawScale !in SUPPORTED_VIDEO_SCALES) {
            return failure("INVALID_SCALE", "视频超分仅支持 1080p / 720p / 270p / 4k，收到：$rawScale")
        }
        val sourceRef = args.optString("source_video").trim().ifEmpty { "latest_generated_video" }
        val resolvedSource = resolveVideoSource(sourceRef)
        val (mediaId, projectId) = resolveRemoteVideoArgument(
            connection = connection,
            source = resolvedSource,
            preferLocalServerPath = false,
            requireMediaId = true,
        )
        val opResult = GflowMcpMediaClient.upscaleVideo(
            connection = connection,
            mediaId = mediaId,
            scale = rawScale,
            project = projectId,
            tempFileFactory = { GeneratedVideoStore.createTempFile(appContext) },
            runController = runController,
            mcpHttpClient = syncHttpClient,
            transferHttpClient = transferHttpClient,
        )
        return commitAndBuildSuccess(
            action = "upscale",
            prompt = args.optString("prompt").trim().ifEmpty { resolvedSource.record?.prompt.orEmpty() },
            config = config,
            aspectRatio = resolvedSource.record?.aspectRatio.orEmpty(),
            durationSec = null,
            resolution = rawScale,
            opResult = opResult,
        )
    }

    private fun executeAssemble(
        args: JSONObject,
        config: VideoGenRuntimeConfig,
        connection: GflowMcpConnection,
    ): AgentModelClient.ToolResult {
        val clipsArray = args.optJSONArray("clips")
        if (clipsArray == null || clipsArray.length() < 2) {
            return failure("INVALID_CLIPS", "视频拼接（assemble）至少需要传入 2 段 clips")
        }
        val resolvedClipArgs = mutableListOf<String>()
        for (i in 0 until clipsArray.length()) {
            runController.throwIfCancelled()
            val ref = clipsArray.optString(i).trim()
            if (ref.isEmpty()) continue
            val source = resolveVideoSource(ref)
            val (clipArg, _) = resolveRemoteVideoArgument(
                connection = connection,
                source = source,
                preferLocalServerPath = true,
                requireMediaId = false,
            )
            resolvedClipArgs += clipArg
        }
        if (resolvedClipArgs.size < 2) {
            return failure("INVALID_CLIPS", "视频拼接（assemble）至少需要 2 段有效视频片段")
        }
        val opResult = GflowMcpMediaClient.assembleVideo(
            connection = connection,
            clips = resolvedClipArgs,
            outFile = "assembled_${UUID.randomUUID().toString().take(8)}.mp4",
            tempFileFactory = { GeneratedVideoStore.createTempFile(appContext) },
            runController = runController,
            mcpHttpClient = syncHttpClient,
            transferHttpClient = transferHttpClient,
        )
        return commitAndBuildSuccess(
            action = "assemble",
            prompt = args.optString("prompt").trim().ifEmpty { "拼接 ${resolvedClipArgs.size} 段视频" },
            config = config,
            aspectRatio = "",
            durationSec = null,
            resolution = "",
            opResult = opResult,
        )
    }

    private fun executeChain(
        args: JSONObject,
        config: VideoGenRuntimeConfig,
        connection: GflowMcpConnection,
        aspect: VideoGenAspectRatio,
        rawDuration: Int?,
        resolution: VideoGenResolution,
    ): AgentModelClient.ToolResult {
        val promptsArr = args.optJSONArray("prompts")
        val prompts = buildList {
            if (promptsArr != null) {
                for (i in 0 until promptsArr.length()) {
                    val p = promptsArr.optString(i).trim()
                    if (p.isNotEmpty()) add(p)
                }
            }
        }
        if (prompts.size !in 2..10) {
            return failure("INVALID_CHAIN_PROMPTS", "视频串联（chain）需要提供 2~10 段 prompts，当前数量：${prompts.size}")
        }
        val capability = config.capability
        val initialFrameServerPath = args.optString("initial_frame").trim()
            .takeIf { it.isNotEmpty() }
            ?.let { ref -> uploadInputImage(connection, resolveSingleImageRef(ref), "chain_initial") }
        val refServerPaths = resolveAndUploadRefImages(
            connection = connection,
            array = args.optJSONArray("reference_images"),
            maxCount = capability.maxReferenceImages,
        )
        val clampedDuration = rawDuration?.let { capability.clampDuration(it) } ?: config.effectiveDefaultDurationSec
        val clampedResolution = capability.clampResolution(resolution)
        val nativeResolution = capability.nativeGenerateResolution(clampedResolution)
        val resolutionParam = if (capability.sendsNativeResolutionParam) nativeResolution.wireValue else null
        val assemble = args.optBoolean("assemble", true)

        val opResult = GflowMcpMediaClient.chainVideo(
            connection = connection,
            params = GflowVideoChainParams(
                prompts = prompts,
                model = config.model,
                aspect = aspect.wireValue,
                duration = clampedDuration,
                resolution = resolutionParam,
                initialFramePath = initialFrameServerPath,
                referenceImagePaths = refServerPaths,
                assemble = assemble,
            ),
            tempFileFactory = { GeneratedVideoStore.createTempFile(appContext) },
            runController = runController,
            mcpHttpClient = asyncHttpClient,
            transferHttpClient = transferHttpClient,
            cancelClient = cancelHttpClient,
            pollIntervalMs = pollIntervalMs,
        )
        return commitAndBuildSuccess(
            action = "chain",
            prompt = prompts.joinToString(" → "),
            config = config,
            aspectRatio = aspect.wireValue,
            durationSec = clampedDuration,
            resolution = nativeResolution.wireValue,
            opResult = opResult,
        )
    }

    private fun executeGeminiGenerate(
        args: JSONObject,
        config: VideoGenRuntimeConfig,
        prompt: String,
        aspect: VideoGenAspectRatio,
        rawDuration: Int?,
        resolution: VideoGenResolution,
    ): AgentModelClient.ToolResult {
        if (prompt.isEmpty()) {
            return failure("EMPTY_PROMPT", "生成视频缺少 prompt 提示词参数")
        }
        val capability = config.capability
        val initialFrameRef = args.optString("initial_frame").trim()
        val endFrameRef = args.optString("end_frame").trim()
        val rawRefs = args.optJSONArray("reference_images")
        val requestedMode = args.optString("mode").trim().lowercase()
        val mode = when {
            requestedMode in setOf("t2v", "i2v", "r2v") -> requestedMode
            initialFrameRef.isNotEmpty() -> "i2v"
            rawRefs != null && rawRefs.length() > 0 -> "r2v"
            else -> "t2v"
        }
        if (mode == "i2v" && initialFrameRef.isEmpty()) {
            return failure("MISSING_INITIAL_FRAME", "i2v（图生视频）模式必须提供 initial_frame 首帧图片")
        }
        if (mode == "r2v" && (rawRefs == null || rawRefs.length() == 0)) {
            return failure("MISSING_REFERENCE_IMAGES", "r2v（参考图生视频）模式必须提供至少 1 张 reference_images")
        }
        if (endFrameRef.isNotEmpty() && !capability.supportsEndFrame) {
            throw GeminiVideoException(
                code = "END_FRAME_UNSUPPORTED",
                message = "当前模型（${config.model}）不支持尾帧（end_frame）参数，请省略尾帧或切换至 Veo 模型",
            )
        }

        val startFrame = initialFrameRef.takeIf { it.isNotEmpty() }?.let(::resolveSingleImageRef)
        val endFrame = endFrameRef.takeIf { it.isNotEmpty() }?.let(::resolveSingleImageRef)
        val refImages = resolveRefImages(rawRefs, capability.maxReferenceImages)

        val count = if (args.has("count") && !args.isNull("count")) {
            args.optInt("count", 1).coerceIn(1, 4)
        } else {
            1
        }
        val clampedDuration = capability.clampDuration(rawDuration ?: config.effectiveDefaultDurationSec)
        val clampedResolution = capability.clampResolution(resolution)
        val geminiConnection = GeminiVideoConnection(
            baseUrl = config.endpointUrl,
            apiKey = config.apiKey,
            customHeaders = config.customHeaders,
        )

        val downloaded = GeminiVideoClient.generateVideo(
            connection = geminiConnection,
            params = GeminiVideoGenerateParams(
                model = config.model,
                prompt = prompt,
                aspectRatio = aspect.wireValue,
                durationSeconds = clampedDuration,
                resolution = clampedResolution.wireValue,
                count = count,
                startFrame = startFrame,
                endFrame = endFrame,
                referenceImages = refImages,
            ),
            tempFileFactory = { GeneratedVideoStore.createTempFile(appContext) },
            runController = runController,
            lroClient = geminiLroHttpClient,
            downloadClient = geminiDownloadHttpClient,
            pollIntervalMs = pollIntervalMs,
        )
        return commitGeminiSuccess(
            action = "generate",
            prompt = prompt,
            config = config,
            aspectRatio = aspect.wireValue,
            durationSec = clampedDuration,
            resolution = clampedResolution.wireValue,
            downloaded = downloaded,
        )
    }

    private fun executeGeminiEditOrExtend(
        args: JSONObject,
        config: VideoGenRuntimeConfig,
        action: String,
        prompt: String,
        aspectArg: String,
        rawDuration: Int?,
        resolutionArg: String,
    ): AgentModelClient.ToolResult {
        if (prompt.isEmpty()) {
            val label = if (action == "edit") "编辑" else "续写"
            return failure("EMPTY_PROMPT", "${label}视频缺少 prompt 提示词参数")
        }
        val capability = config.capability
        if (action == "edit" && !capability.supportsEdit) {
            return failure(
                code = "VIDEO_EDIT_UNSUPPORTED",
                message = "当前模型（${config.model}）不支持视频编辑，请切换至 Gemini Omni 模型（如 gemini-omni-1.2-flash）",
            )
        }
        if (action == "extend" && !capability.supportsExtend) {
            return failure(
                code = "VIDEO_EXTEND_UNSUPPORTED",
                message = "当前模型（${config.model}）不支持视频续写，请切换至 Gemini Omni 模型（如 gemini-omni-1.2-flash）",
            )
        }
        val sourceRef = args.optString("source_video").trim().ifEmpty { "latest_generated_video" }
        val resolvedSource = resolveVideoSource(sourceRef)
        val refImages = resolveRefImages(args.optJSONArray("reference_images"), capability.maxReferenceImages)

        val explicitAspect = aspectArg.takeIf { it.isNotEmpty() }?.let { VideoGenAspectRatio.fromWireValue(it).wireValue }
        val explicitResolution = resolutionArg.takeIf { it.isNotEmpty() }?.let {
            capability.clampResolution(VideoGenResolution.fromWireValue(it)).wireValue
        }
        val effectiveDuration = rawDuration?.let { capability.clampDuration(it) }
            ?: if (action == "extend") config.effectiveDefaultDurationSec else null
        val effectiveAspect = explicitAspect ?: if (action == "extend") {
            resolvedSource.record?.aspectRatio?.takeIf { it.isNotBlank() } ?: config.defaultAspectRatio.wireValue
        } else {
            null
        }
        val effectiveResolution = explicitResolution ?: if (action == "extend") {
            resolvedSource.record?.resolution?.takeIf { it.isNotBlank() } ?: config.effectiveDefaultResolution.wireValue
        } else {
            null
        }

        val reusableRemoteFileId = resolvedSource.record
            ?.takeIf { it.backend.equals(VideoGenBackend.GEMINI.wireValue, ignoreCase = true) }
            ?.remoteMediaId
            ?.trim()
            ?.takeIf { it.startsWith("files/") }

        val geminiConnection = GeminiVideoConnection(
            baseUrl = config.endpointUrl,
            apiKey = config.apiKey,
            customHeaders = config.customHeaders,
        )
        val downloaded = GeminiVideoClient.editOrExtendVideo(
            connection = geminiConnection,
            params = GeminiVideoEditOrExtendParams(
                action = action,
                model = config.model,
                prompt = prompt,
                sourceLocalFile = resolvedSource.localFile,
                sourceMimeType = resolvedSource.mimeType,
                sourceRemoteFileId = reusableRemoteFileId,
                referenceImages = refImages,
                aspectRatio = effectiveAspect,
                durationSeconds = effectiveDuration,
                resolution = effectiveResolution,
            ),
            tempFileFactory = { GeneratedVideoStore.createTempFile(appContext) },
            runController = runController,
            streamClient = geminiStreamHttpClient,
            downloadClient = geminiDownloadHttpClient,
            pollIntervalMs = pollIntervalMs,
        )
        return commitGeminiSuccess(
            action = action,
            prompt = prompt,
            config = config,
            aspectRatio = effectiveAspect ?: resolvedSource.record?.aspectRatio.orEmpty(),
            durationSec = effectiveDuration,
            resolution = effectiveResolution ?: resolvedSource.record?.resolution.orEmpty(),
            downloaded = downloaded,
        )
    }

    private fun commitGeminiSuccess(
        action: String,
        prompt: String,
        config: VideoGenRuntimeConfig,
        aspectRatio: String,
        durationSec: Int?,
        resolution: String,
        downloaded: List<GeminiDownloadedVideo>,
    ): AgentModelClient.ToolResult {
        runController.throwIfCancelled()
        val savedRecords = GeneratedVideoStore.saveStagedVideosBatch(
            context = appContext,
            inputs = downloaded.map { item ->
                GeneratedVideoStagedInput(
                    tempFile = item.tempFile,
                    mimeType = item.mimeType,
                    prompt = prompt,
                    action = action,
                    backend = VideoGenBackend.GEMINI.wireValue,
                    model = config.model,
                    aspectRatio = aspectRatio,
                    resolution = resolution,
                    remoteMediaId = item.remoteMediaId,
                )
            },
            sessionKey = sessionKey,
            beforeCommit = { runController.throwIfCancelled() },
        )
        val payload = GeneratedVideoActivityPayload(
            action = action,
            prompt = prompt.take(600),
            model = config.model,
            backend = VideoGenBackend.GEMINI.wireValue,
            aspectRatio = aspectRatio,
            durationSec = durationSec,
            resolution = resolution,
            status = "completed",
            videos = savedRecords.map { rec ->
                GeneratedVideoActivityPayload.GeneratedVideoItem(
                    id = rec.id,
                    filePath = rec.filePath,
                    mimeType = rec.mimeType,
                    width = rec.width,
                    height = rec.height,
                    durationMs = rec.durationMs,
                    bytes = rec.bytes,
                    remoteMediaId = rec.remoteMediaId,
                )
            },
        )
        val videosJson = JSONArray()
        savedRecords.forEach { rec ->
            videosJson.put(
                JSONObject()
                    .put("id", rec.id)
                    .put("width", rec.width)
                    .put("height", rec.height)
                    .put("duration_ms", rec.durationMs)
                    .put("bytes", rec.bytes)
                    .put("mime_type", rec.mimeType),
            )
        }
        val resultJson = JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("count", savedRecords.size)
            .put("model", config.model)
            .put("backend", VideoGenBackend.GEMINI.wireValue)
            .put("videos", videosJson)
            .put(
                "display_note",
                "视频已直接渲染在用户聊天界面中，无需输出 Markdown 视频链接或本地路径；如需编辑或续写请传 source_video=\"latest_generated_video\" 或具体视频 id。",
            )
            .toString()
        return AgentModelClient.ToolResult(
            content = resultJson,
            command = payload.encode(),
        )
    }

    private fun resolveRefImages(
        array: JSONArray?,
        maxCount: Int,
    ): List<ImageGenInputImage> {
        if (array == null || array.length() == 0) return emptyList()
        val images = mutableListOf<ImageGenInputImage>()
        for (i in 0 until array.length()) {
            runController.throwIfCancelled()
            val raw = array.optString(i).trim()
            if (raw.isEmpty()) continue
            images += ImageGenToolExecutor.resolveReferenceImageToken(
                context = appContext,
                conversationId = conversationId,
                sessionKey = sessionKey,
                currentTurnUserImages = currentTurnUserImages,
                runController = runController,
                raw = raw,
            )
            if (images.size > maxCount) {
                throw ImageGenException("TOO_MANY_REFERENCE_IMAGES", "当前操作最多支持 $maxCount 张参考图，请减少参考图数量")
            }
        }
        return images
    }

    /**
     * Google Flow 原生直出最高 720p；当用户选择 1080p 或 4k 时，自动追加 `gflow_upscale_video`。
     * 若目标模型的 Flow 下载菜单不支持该档位或超分失败，优雅保留已生成的 720p 原片并附带提示，绝不丢片。
     */
    private fun autoUpscaleGflowResult(
        connection: GflowMcpConnection,
        opResult: GflowVideoOperationResult,
        targetResolution: VideoGenResolution,
        fallbackResolution: VideoGenResolution,
    ): Triple<GflowVideoOperationResult, String, String?> {
        if (opResult.videos.isEmpty()) {
            return Triple(opResult, fallbackResolution.wireValue, null)
        }
        val upgraded = mutableListOf<GflowDownloadedVideo>()
        var allUpscaled = true
        var firstWarning: String? = null
        var extraCredits = 0
        for (original in opResult.videos) {
            runController.throwIfCancelled()
            val mediaId = original.remoteMediaId?.trim().orEmpty()
            if (mediaId.isEmpty()) {
                upgraded += original
                allUpscaled = false
                if (firstWarning == null) {
                    firstWarning = "未获取到 Flow media_id，无法自动超分至 ${targetResolution.wireValue}，已保留 ${fallbackResolution.wireValue} 原片"
                }
                continue
            }
            try {
                val up = GflowMcpMediaClient.upscaleVideo(
                    connection = connection,
                    mediaId = mediaId,
                    scale = targetResolution.wireValue,
                    project = original.remoteProjectId,
                    tempFileFactory = { GeneratedVideoStore.createTempFile(appContext) },
                    runController = runController,
                    mcpHttpClient = syncHttpClient,
                    transferHttpClient = transferHttpClient,
                )
                val upVideo = up.videos.firstOrNull()
                if (upVideo != null) {
                    runCatching { original.tempFile.delete() }
                    upgraded += upVideo.copy(
                        remoteMediaId = upVideo.remoteMediaId ?: original.remoteMediaId,
                        remoteProjectId = upVideo.remoteProjectId ?: original.remoteProjectId,
                    )
                    up.creditsSpent?.let { extraCredits += it }
                } else {
                    upgraded += original
                    allUpscaled = false
                    if (firstWarning == null) {
                        firstWarning = "自动超分至 ${targetResolution.wireValue} 未返回文件，已保留 ${fallbackResolution.wireValue} 原片"
                    }
                }
            } catch (err: GflowMcpException) {
                if (err.code == "GFLOW_TASK_CANCELLED" || runController.isCancelled) {
                    runCatching { original.tempFile.delete() }
                    upgraded.forEach { runCatching { it.tempFile.delete() } }
                    throw err
                }
                AndroidAgentLogger.warn(
                    "generate_video auto-upscale fallback: scale=${targetResolution.wireValue}, code=${err.code}",
                )
                upgraded += original
                allUpscaled = false
                if (firstWarning == null) {
                    firstWarning = "自动超分至 ${targetResolution.wireValue} 失败（${err.message}），已保留 ${fallbackResolution.wireValue} 原片"
                }
            } catch (err: Exception) {
                if (runController.isCancelled) {
                    runCatching { original.tempFile.delete() }
                    upgraded.forEach { runCatching { it.tempFile.delete() } }
                    runController.throwIfCancelled()
                }
                AndroidAgentLogger.warn(
                    "generate_video auto-upscale unexpected fallback: scale=${targetResolution.wireValue}, type=${err.safeLogType()}",
                )
                upgraded += original
                allUpscaled = false
                if (firstWarning == null) {
                    firstWarning = "自动超分至 ${targetResolution.wireValue} 失败（${err.javaClass.simpleName}），已保留 ${fallbackResolution.wireValue} 原片"
                }
            }
        }
        val mergedCredits = when {
            opResult.creditsSpent != null -> opResult.creditsSpent + extraCredits
            extraCredits > 0 -> extraCredits
            else -> null
        }
        val finalResult = opResult.copy(
            videos = upgraded,
            creditsSpent = mergedCredits,
        )
        val effectiveRes = if (allUpscaled) targetResolution.wireValue else fallbackResolution.wireValue
        return Triple(finalResult, effectiveRes, firstWarning)
    }

    private fun commitAndBuildSuccess(
        action: String,
        prompt: String,
        config: VideoGenRuntimeConfig,
        aspectRatio: String,
        durationSec: Int?,
        resolution: String,
        opResult: GflowVideoOperationResult,
        upscaleWarning: String? = null,
    ): AgentModelClient.ToolResult {
        runController.throwIfCancelled()
        val savedRecords = GeneratedVideoStore.saveStagedVideosBatch(
            context = appContext,
            inputs = opResult.videos.map { downloaded ->
                GeneratedVideoStagedInput(
                    tempFile = downloaded.tempFile,
                    mimeType = downloaded.mimeType,
                    prompt = prompt,
                    action = action,
                    backend = config.backend.wireValue,
                    model = config.model,
                    aspectRatio = aspectRatio,
                    resolution = resolution,
                    remoteMediaId = downloaded.remoteMediaId,
                    remoteProjectId = downloaded.remoteProjectId,
                    remotePath = downloaded.remotePath,
                    creditsSpent = opResult.creditsSpent,
                )
            },
            sessionKey = sessionKey,
            beforeCommit = { runController.throwIfCancelled() },
        )
        val payload = GeneratedVideoActivityPayload(
            action = action,
            prompt = prompt.take(600),
            model = config.model,
            backend = config.backend.wireValue,
            aspectRatio = aspectRatio,
            durationSec = durationSec,
            resolution = resolution,
            status = "completed",
            creditsSpent = opResult.creditsSpent,
            completedLinks = opResult.completedLinks,
            totalLinks = opResult.totalLinks,
            videos = savedRecords.map { rec ->
                GeneratedVideoActivityPayload.GeneratedVideoItem(
                    id = rec.id,
                    filePath = rec.filePath,
                    mimeType = rec.mimeType,
                    width = rec.width,
                    height = rec.height,
                    durationMs = rec.durationMs,
                    bytes = rec.bytes,
                    remoteMediaId = rec.remoteMediaId,
                )
            },
        )
        val videosJson = JSONArray()
        savedRecords.forEach { rec ->
            videosJson.put(
                JSONObject()
                    .put("id", rec.id)
                    .put("width", rec.width)
                    .put("height", rec.height)
                    .put("duration_ms", rec.durationMs)
                    .put("bytes", rec.bytes)
                    .put("mime_type", rec.mimeType),
            )
        }
        val resultJson = JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("count", savedRecords.size)
            .put("model", config.model)
            .put("backend", config.backend.wireValue)
            .put("videos", videosJson)
            .apply {
                opResult.creditsSpent?.let { put("credits_spent", it) }
                opResult.completedLinks?.let { put("completed_links", it) }
                opResult.totalLinks?.let { put("total_links", it) }
                if (!upscaleWarning.isNullOrBlank()) {
                    put("upscale_warning", upscaleWarning)
                }
            }
            .put(
                "display_note",
                "视频已直接渲染在用户聊天界面中，无需输出 Markdown 视频链接或本地路径；如需续写、编辑或超分请传 source_video=\"latest_generated_video\" 或具体视频 id。",
            )
            .toString()
        return AgentModelClient.ToolResult(
            content = resultJson,
            command = payload.encode(),
        )
    }

    private fun resolveSingleImageRef(raw: String): ImageGenInputImage {
        val list = ImageGenToolExecutor.resolveReferenceImageToken(
            context = appContext,
            conversationId = conversationId,
            sessionKey = sessionKey,
            currentTurnUserImages = currentTurnUserImages,
            runController = runController,
            raw = raw,
        )
        return list.firstOrNull()
            ?: throw ImageGenException("REFERENCE_IMAGE_NOT_FOUND", "未能解析到有效的参考图片（$raw）")
    }

    private fun resolveAndUploadRefImages(
        connection: GflowMcpConnection,
        array: JSONArray?,
        maxCount: Int,
    ): List<String> {
        if (array == null || array.length() == 0) return emptyList()
        val images = mutableListOf<ImageGenInputImage>()
        for (i in 0 until array.length()) {
            runController.throwIfCancelled()
            val raw = array.optString(i).trim()
            if (raw.isEmpty()) continue
            images += ImageGenToolExecutor.resolveReferenceImageToken(
                context = appContext,
                conversationId = conversationId,
                sessionKey = sessionKey,
                currentTurnUserImages = currentTurnUserImages,
                runController = runController,
                raw = raw,
            )
            if (images.size > maxCount) {
                throw ImageGenException("TOO_MANY_REFERENCE_IMAGES", "当前操作最多支持 $maxCount 张参考图，请减少参考图数量")
            }
        }
        return images.mapIndexed { idx, img ->
            uploadInputImage(connection, img, "ref_$idx")
        }
    }

    private fun uploadInputImage(
        connection: GflowMcpConnection,
        image: ImageGenInputImage,
        prefix: String,
    ): String {
        val ext = when (image.mimeType.lowercase()) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/webp" -> "webp"
            else -> "png"
        }
        return GflowMcpMediaClient.uploadBytes(
            connection = connection,
            bytes = image.bytes,
            mimeType = image.mimeType,
            fileName = "${prefix}_${UUID.randomUUID().toString().take(8)}.$ext",
            runController = runController,
            httpClient = transferHttpClient,
        ).path
    }

    private fun resolveVideoSource(raw: String): ResolvedVideoSource {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw GflowMcpException("VIDEO_SOURCE_MISSING", "缺少源视频引用参数", charged = "no")
        }
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            throw GflowMcpException(
                "UNSUPPORTED_VIDEO_REFERENCE_FORMAT",
                "视频引用不支持 data URL，请传 latest_generated_video、视频 ID（vid_...）或公共存储视频路径",
                charged = "no",
            )
        }
        return when (trimmed.lowercase()) {
            "latest_generated_video", "previous_generated_video", "last_generated_video" -> {
                val rec = loadLatestConversationGeneratedVideoRecord()
                    ?: throw GflowMcpException("VIDEO_SOURCE_NOT_FOUND", "当前会话中未找到最近生成的视频，请先生成视频或指定视频 ID", charged = "no")
                ResolvedVideoSource(rec, File(rec.filePath), rec.mimeType)
            }
            else -> if (trimmed.startsWith("vid_") && !trimmed.contains(File.separatorChar) && !trimmed.contains('/')) {
                val rec = GeneratedVideoStore.findById(appContext, trimmed)
                    ?: throw GflowMcpException("VIDEO_SOURCE_NOT_FOUND", "找不到指定的生成视频资产（$trimmed）", charged = "no")
                ResolvedVideoSource(rec, File(rec.filePath), rec.mimeType)
            } else {
                resolveAllowedLocalVideoFile(trimmed)
            }
        }
    }

    private fun resolveAllowedLocalVideoFile(path: String): ResolvedVideoSource {
        val file = File(path.removePrefix("file://").trim())
        if (!file.isFile || !file.canRead()) {
            throw GflowMcpException("VIDEO_SOURCE_NOT_FOUND", "找不到指定的视频文件", charged = "no")
        }
        val canonical = runCatching { file.canonicalFile }.getOrNull()
            ?: throw GflowMcpException("VIDEO_SOURCE_NOT_FOUND", "视频文件路径无效", charged = "no")
        val managed = GeneratedVideoStore.isManagedGeneratedFile(appContext, canonical)
        val inPublicStorage = ImageGenToolExecutor.isPublicSharedStoragePath(canonical.path)
        if (!managed && !inPublicStorage) {
            throw GflowMcpException("VIDEO_PATH_FORBIDDEN", "出于隐私保护，不允许将应用私有目录视频文件上传", charged = "no")
        }
        val ext = canonical.extension.lowercase()
        if (ext !in ALLOWED_VIDEO_EXTENSIONS) {
            throw GflowMcpException("UNSUPPORTED_VIDEO_EXTENSION", "不支持的视频文件格式（.$ext），仅支持 mp4/webm/mov/mkv/m4v", charged = "no")
        }
        val size = canonical.length()
        if (size <= 0L || size > MAX_LOCAL_VIDEO_REF_BYTES) {
            throw GflowMcpException("VIDEO_SOURCE_TOO_LARGE", "源视频体积超出限制（最大 250MB）", charged = "no")
        }
        val managedRec = if (managed) {
            GeneratedVideoStore.loadAll(appContext).firstOrNull { it.filePath == canonical.path }
        } else {
            null
        }
        return ResolvedVideoSource(
            record = managedRec,
            localFile = canonical,
            mimeType = managedRec?.mimeType ?: videoMimeForExtension(ext),
        )
    }

    /**
     * 解析发往 GFLOW 服务端的源视频参数（远端 media_id / 远端 server path / 流式上传后的 path）。
     *
     * @return Pair(sourceArg, projectIdOrNull)
     */
    private fun resolveRemoteVideoArgument(
        connection: GflowMcpConnection,
        source: ResolvedVideoSource,
        preferLocalServerPath: Boolean,
        requireMediaId: Boolean,
    ): Pair<String, String?> {
        val rec = source.record
        val mediaId = rec?.remoteMediaId?.trim()?.takeIf { it.isNotEmpty() }
        val projectId = rec?.remoteProjectId?.trim()?.takeIf { it.isNotEmpty() }
        val remotePath = rec?.remotePath?.trim()?.takeIf { it.isNotEmpty() }

        if (requireMediaId) {
            if (mediaId == null) {
                throw GflowMcpException(
                    code = "VIDEO_REMOTE_MEDIA_ID_MISSING",
                    message = "该视频缺少 Google Flow 远端资产 ID，仅支持对 GFLOW 生成的视频执行超分",
                    charged = "no",
                )
            }
            return mediaId to projectId
        }
        if (preferLocalServerPath) {
            if (remotePath != null) return remotePath to projectId
            // 需要服务端本地文件（例如带参考图的 edit 或拼接）时，流式上传本地 MP4 到 /media/upload。
            val uploaded = GflowMcpMediaClient.uploadFile(
                connection = connection,
                file = source.localFile,
                mimeType = source.mimeType,
                runController = runController,
                httpClient = transferHttpClient,
            )
            return uploaded.path to null
        }
        if (mediaId != null) return mediaId to projectId
        if (remotePath != null) return remotePath to projectId
        val uploaded = GflowMcpMediaClient.uploadFile(
            connection = connection,
            file = source.localFile,
            mimeType = source.mimeType,
            runController = runController,
            httpClient = transferHttpClient,
        )
        return uploaded.path to null
    }

    private fun loadLatestConversationGeneratedVideoRecord(): GeneratedVideoRecord? {
        val convId = conversationId?.takeIf { it.isNotBlank() }
        if (convId != null) {
            val latestTool = runBlocking {
                runCatching {
                    EtaDatabase.get(appContext).conversationDao()
                        .latestSuccessfulToolMessage(convId, VideoGenToolCatalog.TOOL_NAME)
                }.getOrNull()
            }
            if (latestTool != null) {
                val payload = GeneratedVideoActivityPayload.decode(latestTool.content)
                if (payload != null) {
                    for (item in payload.videos.asReversed()) {
                        val managed = GeneratedVideoStore.findById(appContext, item.id)
                        if (managed != null) return managed
                    }
                }
            }
        }
        val sessionLatestId = GeneratedVideoStore.latestGeneratedId(sessionKey) ?: return null
        return GeneratedVideoStore.findById(appContext, sessionLatestId)
    }

    private fun videoMimeForExtension(ext: String): String = when (ext.lowercase()) {
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        else -> "video/mp4"
    }

    private fun savePartialVideosBestEffort(
        connection: GflowMcpConnection,
        error: GflowMcpException,
        action: String,
        prompt: String,
        config: VideoGenRuntimeConfig,
        aspectRatio: String,
        resolution: String,
    ): List<GeneratedVideoRecord> {
        val stagedInputs = mutableListOf<GeneratedVideoStagedInput>()
        return try {
            error.partialMediaPaths.forEachIndexed { idx, relPath ->
                if (runController.isCancelled) return@forEachIndexed
                val tempFile = GeneratedVideoStore.createTempFile(appContext)
                val downloaded = runCatching {
                    GflowMcpMediaClient.downloadVideoToFile(
                        connection = connection,
                        relPath = relPath,
                        tempFile = tempFile,
                        runController = runController,
                        httpClient = transferHttpClient,
                    )
                }.onFailure {
                    runCatching { if (tempFile.exists()) tempFile.delete() }
                }.getOrNull() ?: return@forEachIndexed
                stagedInputs += GeneratedVideoStagedInput(
                    tempFile = downloaded.tempFile,
                    mimeType = downloaded.mimeType,
                    prompt = prompt,
                    action = action,
                    backend = config.backend.wireValue,
                    model = config.model,
                    aspectRatio = aspectRatio,
                    resolution = resolution,
                    remoteMediaId = error.partialMediaIds.getOrNull(idx),
                    remoteProjectId = error.remoteProjectId,
                    remotePath = error.partialRemotePaths.getOrNull(idx) ?: relPath,
                    creditsSpent = error.creditsSpent,
                )
            }
            if (stagedInputs.isEmpty() || runController.isCancelled) {
                stagedInputs.forEach { runCatching { if (it.tempFile.exists()) it.tempFile.delete() } }
                return emptyList()
            }
            GeneratedVideoStore.saveStagedVideosBatch(
                context = appContext,
                inputs = stagedInputs,
                sessionKey = sessionKey,
                beforeCommit = { runController.throwIfCancelled() },
            )
        } catch (_: Throwable) {
            stagedInputs.forEach { runCatching { if (it.tempFile.exists()) it.tempFile.delete() } }
            emptyList()
        }
    }

    private fun failure(
        code: String,
        message: String,
        charged: String? = null,
        remediationHint: String? = null,
        completedLinks: Int? = null,
        totalLinks: Int? = null,
        creditsSpent: Int? = null,
        partialVideos: List<GeneratedVideoRecord> = emptyList(),
        payload: GeneratedVideoActivityPayload? = null,
    ): AgentModelClient.ToolResult = AgentModelClient.ToolResult(
        content = JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .apply {
                if (!charged.isNullOrBlank()) put("charged", charged)
                if (!remediationHint.isNullOrBlank()) put("remediation_hint", remediationHint)
                completedLinks?.let { put("completed_links", it) }
                totalLinks?.let { put("total_links", it) }
                creditsSpent?.let { put("credits_spent", it) }
                if (partialVideos.isNotEmpty()) {
                    val arr = JSONArray()
                    partialVideos.forEach { rec ->
                        arr.put(
                            JSONObject()
                                .put("id", rec.id)
                                .put("width", rec.width)
                                .put("height", rec.height)
                                .put("duration_ms", rec.durationMs)
                                .put("bytes", rec.bytes)
                                .put("mime_type", rec.mimeType),
                        )
                    }
                    put("videos", arr)
                }
            }
            .toString(),
        command = payload?.encode(),
    )

    companion object {
        private const val MAX_LOCAL_VIDEO_REF_BYTES = 250L * 1024L * 1024L
        private val SUPPORTED_ACTIONS = setOf("generate", "extend", "edit", "upscale", "assemble", "chain")
        private val SUPPORTED_VIDEO_SCALES = setOf("1080p", "720p", "270p", "4k")
        private val ALLOWED_VIDEO_EXTENSIONS = setOf("mp4", "webm", "mov", "mkv", "m4v")
    }
}
