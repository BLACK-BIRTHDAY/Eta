package io.github.mangi.eta.agent.videogen

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject

/**
 * 通过既有的 `ToolActivityMessageUi.command` / `AgentEvent.ToolFinished.command` 通道传输的
 * AI 视频生成展示负载，零协议破坏、零数据库迁移，同时支持实时状态、历史恢复与归档回放。
 */
@Immutable
@Serializable
internal data class GeneratedVideoActivityPayload(
    val version: Int = VERSION,
    val action: String = "generate",
    val prompt: String = "",
    val model: String = "",
    val backend: String = "",
    val aspectRatio: String = "",
    val durationSec: Int? = null,
    val resolution: String = "",
    val status: String = "running",
    val error: String? = null,
    val charged: String? = null,
    val remediationHint: String? = null,
    val creditsSpent: Int? = null,
    val completedLinks: Int? = null,
    val totalLinks: Int? = null,
    val videos: List<GeneratedVideoItem> = emptyList(),
) {
    @Immutable
    @Serializable
    data class GeneratedVideoItem(
        val id: String,
        val filePath: String,
        val mimeType: String = "video/mp4",
        val width: Int = 0,
        val height: Int = 0,
        val durationMs: Long = 0L,
        val bytes: Long = 0L,
        val remoteMediaId: String? = null,
    )

    fun encode(): String = json.encodeToString(this)

    companion object {
        const val VERSION = 1
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun decode(raw: String?): GeneratedVideoActivityPayload? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            return runCatching {
                json.decodeFromString<GeneratedVideoActivityPayload>(trimmed)
            }.getOrNull()
        }

        fun initialFromArguments(argumentsJson: String): GeneratedVideoActivityPayload? =
            runCatching {
                val args = JSONObject(argumentsJson)
                val action = args.optString("action").trim().lowercase().ifEmpty { "generate" }
                val promptsArr = args.optJSONArray("prompts")
                val prompt = args.optString("prompt").trim().ifEmpty {
                    if (promptsArr != null && promptsArr.length() > 0) {
                        (0 until promptsArr.length())
                            .mapNotNull { promptsArr.optString(it).trim().takeIf(String::isNotEmpty) }
                            .joinToString(" → ")
                    } else {
                        ""
                    }
                }.take(400)
                val ratio = args.optString("aspect_ratio").trim()
                val resolution = args.optString("resolution").trim().ifEmpty { args.optString("scale").trim() }
                val model = args.optString("model").trim()
                val duration = if (args.has("duration") && !args.isNull("duration")) {
                    args.optInt("duration", 0).takeIf { it > 0 }
                } else {
                    null
                }
                val totalLinks = promptsArr?.length()?.takeIf { action == "chain" && it > 0 }
                GeneratedVideoActivityPayload(
                    action = action,
                    prompt = prompt,
                    model = model,
                    aspectRatio = ratio,
                    durationSec = duration,
                    resolution = resolution,
                    status = "running",
                    totalLinks = totalLinks,
                )
            }.getOrNull()
    }
}
