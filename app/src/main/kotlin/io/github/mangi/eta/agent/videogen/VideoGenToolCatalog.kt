package io.github.mangi.eta.agent.videogen

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import io.github.mangi.eta.data.model.VideoGenBackend
import org.json.JSONArray
import org.json.JSONObject

/**
 * AI 视频生成、续写、编辑、超分、拼接与多段串联统一工具 Schema。
 *
 * 仅在用户在「设置 → AI 视频」启用后注入模型工具列表，避免未配置时占用上下文 Token，
 * 并按后端（GFLOW MCP vs Google Gemini）裁剪动作集合与参数说明。
 */
internal object VideoGenToolCatalog {
    const val TOOL_NAME = "generate_video"

    val names: Set<String> = setOf(TOOL_NAME)

    fun appendTo(
        target: JSONArray,
        backend: VideoGenBackend = VideoGenBackend.GFLOW_MCP,
    ) {
        when (backend) {
            VideoGenBackend.GFLOW_MCP -> appendGflowSchema(target)
            VideoGenBackend.GEMINI -> appendGeminiSchema(target)
        }
    }

    private fun appendGflowSchema(target: JSONArray) {
        val properties = JSONObject()
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("generate", "extend", "edit", "upscale", "assemble", "chain")))
                    .put(
                        "description",
                        "执行动作，默认 generate：generate（文/图/参考图生视频）、extend（续写已有视频）、edit（按提示词编辑视频）、upscale（超分/导出 1080p/720p/270p/4k）、assemble（无积分消耗拼接多段视频）、chain（多段串联生成并可选自动拼接）。",
                    ),
            )
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("description", "视频生成、续写或编辑提示词（generate/extend/edit 必填），描述主体动作、镜头运镜、光影风格与声音氛围。"),
            )
            .put(
                "prompts",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string"))
                    .put("description", "action=chain 时的分段提示词数组（2~10 段，按时间顺序依次承接画面生成）。"),
            )
            .put(
                "mode",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("t2v", "i2v", "r2v")))
                    .put("description", "action=generate 时的生成模式（省略时按 initial_frame / reference_images 自动推断）。"),
            )
            .put(
                "aspect_ratio",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("16:9", "9:16")))
                    .put("description", "画面比例；省略时遵循用户默认设置。"),
            )
            .put(
                "duration",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 3)
                    .put("maximum", 15)
                    .put("description", "单段视频时长（秒）；Omni 支持 3~15 秒，Veo Lite 支持 4/6/8 秒，extend 支持 3~10 秒。"),
            )
            .put(
                "resolution",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("720p", "1080p", "4k", "360p")))
                    .put("description", "生成分辨率（Omni 原生直出 720p/360p，Veo 原生直出 720p；选择 1080p 或 4k 时自动在 720p 生成后追加超分，1080p 免费、4k 约耗 Ultra 积分；省略时遵循用户默认设置）。"),
            )
            .put(
                "model",
                JSONObject()
                    .put("type", "string")
                    .put("description", "可选模型覆盖（如 omni-1.2、veo-lite、veo-lite-lp）；省略时使用用户默认模型。"),
            )
            .put(
                "initial_frame",
                JSONObject()
                    .put("type", "string")
                    .put("description", "首帧参考图（i2v 或 chain 可用）：支持 latest_user_image、latest_generated_image、img_... 或公共存储图片路径。"),
            )
            .put(
                "end_frame",
                JSONObject()
                    .put("type", "string")
                    .put("description", "尾帧参考图（i2v 可选）：支持 latest_user_image、latest_generated_image、img_... 或公共存储图片路径。"),
            )
            .put(
                "reference_images",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string"))
                    .put("description", "角色/物体/风格参考图列表（r2v/extend/edit/chain 可用），支持 latest_user_image、latest_generated_image、img_... 或公共存储图片路径。"),
            )
            .put(
                "source_video",
                JSONObject()
                    .put("type", "string")
                    .put("description", "源视频引用（extend/edit/upscale 必填）：支持 \"latest_generated_video\"、已生成视频 ID（vid_...）或公共存储视频绝对路径。"),
            )
            .put(
                "clips",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string"))
                    .put("description", "action=assemble 时的视频片段引用列表（至少 2 段），每项支持 latest_generated_video、vid_... 或公共存储视频路径。"),
            )
            .put(
                "scale",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("1080p", "720p", "270p", "4k")))
                    .put("description", "action=upscale 时的目标规格（默认 1080p；1080p/720p/270p 免费，4k 会消耗 Ultra 积分）。"),
            )
            .put(
                "assemble",
                JSONObject()
                    .put("type", "boolean")
                    .put("description", "action=chain 时是否在完成后自动无缝拼接为单条 MP4（默认 true）。"),
            )
        target.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "使用用户配置的 Google Flow (GFLOW MCP) 生成、续写、编辑、超分、拼接或串联 AI 视频。视频生成耗时较长（通常 2~5 分钟）且可能消耗积分，请务必在单次调用中提供完整清晰的提示词，不要无故重复调用。结果会直接展示在聊天卡片中，无需伪造视频链接。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", properties),
            ),
        )
    }

    private fun appendGeminiSchema(target: JSONArray) {
        val properties = JSONObject()
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("generate", "edit", "extend")))
                    .put(
                        "description",
                        "执行动作，默认 generate：generate（文/图/参考图生视频）、edit（按提示词编辑已有视频，需 Omni 模型）、extend（续写已有视频，需 Omni 模型）。注意：upscale / assemble / chain 仅 GFLOW MCP 后端支持。",
                    ),
            )
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("description", "视频生成、编辑或续写提示词（必填），描述主体动作、镜头运镜、光影风格与声音氛围。"),
            )
            .put(
                "mode",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("t2v", "i2v", "r2v")))
                    .put("description", "action=generate 时的生成模式（省略时按 initial_frame / reference_images 自动推断）。"),
            )
            .put(
                "aspect_ratio",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("16:9", "9:16")))
                    .put("description", "画面比例；省略时遵循用户默认设置。"),
            )
            .put(
                "duration",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 3)
                    .put("maximum", 15)
                    .put("description", "单段视频时长（秒）；Omni 1.2 支持 3~15 秒，Omni 1.1 支持 3~10 秒，Veo 3.1 支持 4/6/8 秒。"),
            )
            .put(
                "resolution",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("360p", "720p", "1080p", "4k")))
                    .put("description", "目标分辨率（Omni 支持 360p/720p/1080p/4k，Veo 3.1 支持 720p/1080p/4k；省略时遵循用户默认设置）。"),
            )
            .put(
                "count",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 4)
                    .put("description", "action=generate 时一次生成的视频条数（1~4，默认 1）。"),
            )
            .put(
                "model",
                JSONObject()
                    .put("type", "string")
                    .put("description", "可选模型覆盖（如 gemini-omni-1.2-flash、gemini-omni-1.1-flash、veo-3.1-generate-preview、veo-3.1-fast-generate-preview）；省略时使用用户默认模型。"),
            )
            .put(
                "initial_frame",
                JSONObject()
                    .put("type", "string")
                    .put("description", "首帧参考图（i2v 可用）：支持 latest_user_image、latest_generated_image、img_... 或公共存储图片路径。"),
            )
            .put(
                "end_frame",
                JSONObject()
                    .put("type", "string")
                    .put("description", "尾帧参考图（仅 Veo 模型 i2v 支持；Omni 模型不支持 end_frame）：支持 latest_user_image、latest_generated_image、img_... 或公共存储图片路径。"),
            )
            .put(
                "reference_images",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string"))
                    .put("description", "角色/物体/风格参考图列表（Omni 最多 7 张，Veo 最多 3 张），支持 latest_user_image、latest_generated_image、img_... 或公共存储图片路径。"),
            )
            .put(
                "source_video",
                JSONObject()
                    .put("type", "string")
                    .put("description", "源视频引用（edit / extend 必填）：支持 \"latest_generated_video\"、已生成视频 ID（vid_...）或公共存储视频绝对路径。"),
            )
        target.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "使用用户配置的 Google Gemini 视频接口生成、编辑或续写 AI 视频。仅支持 generate / edit / extend（upscale 超分、assemble 拼接、chain 串联需切换至 GFLOW MCP 后端）；Omni 模型不支持 end_frame 尾帧参数。视频生成耗时较长（通常 1~5 分钟），请务必在单次调用中提供完整清晰的提示词，不要无故重复调用。结果会直接展示在聊天卡片中，无需伪造视频链接。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", properties),
            ),
        )
    }
}
