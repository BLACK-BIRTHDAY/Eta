package io.github.mangi.eta.agent.model.provider.gemini

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.media.InlineGeneratedMediaStore
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.SearchSuggestionsBudget
import io.github.mangi.eta.agent.runtime.SearchSuggestionsPayload
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import java.io.InputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AssistantBlockKind
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.readProviderSse

/** 按 step index 构建完整回放步骤，完成事件只决定终态，不能代替流内累积。 */
internal class GeminiInteractionsStream(
    private val onEvent: (ProviderEvent) -> Unit,
    private val pendingSuggestions: JSONArray = JSONArray(),
    private val mediaUriResolver: ((uri: String, mimeType: String) -> String?)? = null,
    private val collectSearchSuggestions: Boolean = true,
) {
    private sealed class RenderedPart {
        class Text(val item: JSONObject) : RenderedPart()
        class Media(val markdown: String) : RenderedPart()
    }

    private data class StepState(
        val index: Int,
        val step: JSONObject,
        val arguments: StringBuilder = StringBuilder(),
        var hasArgumentDelta: Boolean = false,
        var stopped: Boolean = false,
        val renderedParts: MutableList<RenderedPart> = mutableListOf(),
    ) {
        val type: String get() = step.getString("type")
        val kind: AssistantBlockKind? get() = when (type) {
            "model_output" -> AssistantBlockKind.TEXT
            "thought" -> AssistantBlockKind.THINKING
            "function_call" -> AssistantBlockKind.TOOL_CALL
            else -> null
        }
    }

    private val steps = sortedMapOf<Int, StepState>()
    private val searchCalls = mutableSetOf<String>()
    private val searchResults = mutableSetOf<String>()
    private var usage = AgentTokenUsage()
    private var assistant: JSONObject? = null
    private var receivedChars = 0L

    fun read(stream: InputStream, controller: AgentRunController): JSONObject {
        readProviderSse(stream, controller, onEvent = ::accept)
        return assistant ?: throw AgentModelFailure.incompleteStream(
            AppStrings.get(R.string.provider_err_gemini_incomplete, "Gemini 响应提前结束，未收到完整终态。"),
        )
    }

    private fun accept(eventName: String, data: String): Boolean {
        if (data.trim() == "[DONE]") {
            throw AgentModelFailure.incompleteStream(
                AppStrings.get(R.string.provider_err_gemini_missing_completed, "Gemini 响应缺少完成事件。"),
            )
        }
        receivedChars += data.length
        if (data.length > MAX_EVENT_CHARS || receivedChars > MAX_STREAM_CHARS) malformed("GEMINI_STREAM_LIMIT")
        val event = parseObject(data)
        val type = string(event, "event_type")
        if (eventName.isNotBlank() && eventName != type) malformed()
        event.optJSONObject("metadata")?.optJSONObject("total_usage")?.let(::mergeUsage)
        when (type) {
            "step.start" -> start(index(event), event.optJSONObject("step") ?: malformed())
            "step.delta" -> delta(index(event), event.optJSONObject("delta") ?: malformed())
            "step.stop" -> {
                stop(index(event))
                event.optJSONObject("usage")?.let(::mergeUsage)
            }
            "interaction.created" -> {
                val interaction = event.optJSONObject("interaction") ?: malformed()
                interaction.optJSONObject("usage")?.let(::mergeUsage)
            }
            "interaction.status_update" -> {
                string(event, "status")
                event.optJSONObject("usage")?.let(::mergeUsage)
            }
            "interaction.completed" -> {
                finish(event.optJSONObject("interaction") ?: malformed())
                return false
            }
            "error" -> throw AgentModelFailure.stream(
                event.optJSONObject("error") ?: JSONObject(),
                AppStrings.get(R.string.provider_err_gemini_stream_failed, "Gemini 流式响应失败。"),
            )
            // 新增事件可以忽略；已知步骤里的未知输出必须明确失败。
        }
        return true
    }

    private fun start(index: Int, raw: JSONObject) {
        if (index in steps || steps.size >= MAX_STEPS) malformed()
        val step = JSONObject(raw.toString())
        val type = string(step, "type")
        if (type !in setOf("model_output", "thought", "function_call", "google_search_call", "google_search_result")) {
            malformed("GEMINI_UNSUPPORTED_OUTPUT")
        }
        validateSignature(step)
        if (step.has("signature") && step.optString("signature").isBlank()) {
            step.remove("signature")
        }
        val state = StepState(index, step)
        steps[index] = state
        when (type) {
            "thought" -> {
                val items = step.optJSONArray("summary") ?: JSONArray().also { step.put("summary", it) }
                validateThoughtSummaryContents(items)
                onEvent(ProviderEvent.BlockStart(AssistantBlockKind.THINKING, index))
                val initial = plainText(items)
                if (initial.isNotEmpty()) onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, index, initial))
            }
            "model_output" -> {
                val incoming = step.optJSONArray("content") ?: JSONArray()
                validateModelOutputContents(incoming)
                val stored = JSONArray()
                step.put("content", stored)
                onEvent(ProviderEvent.BlockStart(AssistantBlockKind.TEXT, index))
                for (itemIndex in 0 until incoming.length()) {
                    val item = incoming.getJSONObject(itemIndex)
                    when (item.getString("type")) {
                        "text" -> {
                            val textItem = JSONObject(item.toString())
                            stored.put(textItem)
                            state.renderedParts += RenderedPart.Text(textItem)
                            val value = textItem.getString("text")
                            if (value.isNotEmpty()) onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, index, value))
                        }
                        in MEDIA_TYPES -> {
                            val markdown = resolveMediaMarkdown(item, mediaUriResolver)
                            state.renderedParts += RenderedPart.Media(markdown)
                            lightweightMediaStepItem(item)?.let(stored::put)
                            onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, index, markdown))
                        }
                    }
                }
            }
            "function_call" -> {
                val id = string(step, "id")
                val name = string(step, "name")
                if (steps.values.any { it !== state && it.type == type && it.step.optString("id") == id }) malformed()
                if (step.has("arguments") && step.optJSONObject("arguments") == null) malformed()
                onEvent(ProviderEvent.BlockStart(AssistantBlockKind.TOOL_CALL, index, id, name))
            }
            "google_search_call" -> {
                val id = string(step, "id")
                if (step.has("arguments") && step.optJSONObject("arguments") == null) malformed()
                if (step.has("search_type") && step.opt("search_type") !is String) malformed()
                if (!searchCalls.add(id)) malformed()
                onEvent(ProviderEvent.HostedToolStarted(id, "web_search"))
            }
            "google_search_result" -> {
                val id = string(step, "call_id")
                if (id !in searchCalls || !searchResults.add(id)) malformed()
                validateSearchResults(step)
            }
        }
    }

    private fun delta(index: Int, delta: JSONObject) {
        val state = steps[index]?.takeUnless { it.stopped } ?: malformed()
        when (val deltaType = string(delta, "type")) {
            "text" -> {
                requireType(state, "model_output")
                val value = string(delta, "text", allowEmpty = true)
                val part = lastTextPart(state)
                part.put("text", part.getString("text") + value)
                onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, index, value))
            }
            "text_annotation_delta" -> {
                requireType(state, "model_output")
                val incoming = delta.optJSONArray("annotations") ?: malformed()
                val part = lastTextPart(state)
                val annotations = part.optJSONArray("annotations") ?: JSONArray().also { part.put("annotations", it) }
                for (item in 0 until incoming.length()) {
                    annotations.put(incoming.optJSONObject(item) ?: malformed())
                }
            }
            in MEDIA_TYPES -> {
                requireType(state, "model_output")
                validateMediaItem(delta)
                val markdown = resolveMediaMarkdown(delta, mediaUriResolver)
                state.renderedParts += RenderedPart.Media(markdown)
                lightweightMediaStepItem(delta)?.let { state.step.getJSONArray("content").put(it) }
                onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, index, markdown))
            }
            "thought_summary" -> {
                requireType(state, "thought")
                val item = delta.optJSONObject("content") ?: malformed()
                val items = JSONArray().put(item)
                validateThoughtSummaryContents(items)
                val summary = state.step.optJSONArray("summary") ?: JSONArray().also { state.step.put("summary", it) }
                if (item.getString("type") == "text") {
                    summary.put(JSONObject(item.toString()))
                    onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, index, item.getString("text")))
                } else {
                    lightweightMediaStepItem(item)?.let(summary::put)
                }
            }
            "thought_signature" -> {
                requireType(state, "thought")
                // 签名是完整的不透明值，后来的非空签名替换之前值，绝不能被空串覆盖。
                val sig = string(delta, "signature", allowEmpty = true)
                if (sig.isNotBlank()) state.step.put("signature", sig)
            }
            "arguments_delta" -> {
                requireType(state, "function_call")
                val value = string(delta, "arguments", allowEmpty = true)
                state.hasArgumentDelta = true
                state.arguments.append(value)
                if (state.arguments.length > MAX_ARGUMENT_CHARS) malformed("GEMINI_ARGUMENT_LIMIT")
                onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TOOL_CALL, index, value))
            }
            "google_search_call", "google_search_result" -> {
                requireType(state, deltaType)
                validateSignature(delta)
                val fields = if (state.type == "google_search_call") setOf("arguments", "search_type", "signature")
                    else setOf("result", "is_error", "signature")
                for (key in delta.keys()) {
                    if (key !in fields) continue
                    when (key) {
                        "arguments" -> {
                            val incoming = delta.optJSONObject(key) ?: malformed()
                            state.step.put(key, mergeSearchArguments(state.step.optJSONObject(key), incoming))
                        }
                        "search_type" -> {
                            val searchType = string(delta, key, allowEmpty = true)
                            if (searchType.isNotBlank()) state.step.put(key, searchType)
                        }
                        "signature" -> {
                            val sig = string(delta, key, allowEmpty = true)
                            if (sig.isNotBlank()) state.step.put(key, sig)
                        }
                        "is_error" -> {
                            if (delta.opt(key) !is Boolean) malformed()
                            state.step.put(key, delta.get(key))
                        }
                        "result" -> {
                            val incoming = delta.optJSONArray(key) ?: malformed()
                            val target = state.step.optJSONArray(key) ?: JSONArray().also { state.step.put(key, it) }
                            for (item in 0 until incoming.length()) target.put(incoming.get(item))
                        }
                    }
                }
                if (state.type == "google_search_result") validateSearchResults(state.step)
            }
            else -> malformed("GEMINI_UNSUPPORTED_OUTPUT")
        }
    }

    private fun stop(index: Int) {
        val state = steps[index]?.takeUnless { it.stopped } ?: malformed()
        state.stopped = true
        if (state.step.has("signature") && state.step.optString("signature").isBlank()) {
            state.step.remove("signature")
        }
        if (state.type == "thought" && state.step.optJSONArray("summary")?.length() == 0) {
            state.step.remove("summary")
        }
        if (state.type == "function_call") {
            val args = if (state.hasArgumentDelta) parseObject(state.arguments.toString())
                else state.step.optJSONObject("arguments") ?: malformed()
            state.step.put("arguments", args)
        }
        if (state.type == "google_search_call") {
            if (!state.step.has("arguments")) state.step.put("arguments", JSONObject())
        }
        if (state.type == "google_search_result") {
            if (!state.step.has("result")) state.step.put("result", JSONArray())
            onEvent(ProviderEvent.HostedToolFinished(state.step.getString("call_id"), "web_search", !state.step.optBoolean("is_error")))
        }
        state.kind?.let { kind ->
            onEvent(ProviderEvent.BlockEnd(
                kind, index,
                blockId = state.step.optString("id").ifBlank { null },
                name = state.step.optString("name").ifBlank { null },
                content = when (kind) {
                    AssistantBlockKind.TEXT -> formattedContent(state)
                    AssistantBlockKind.THINKING -> plainText(state.step.optJSONArray("summary"))
                    AssistantBlockKind.TOOL_CALL -> state.step.getJSONObject("arguments").toString()
                },
                replaceContent = kind == AssistantBlockKind.TEXT,
            ))
        }
    }

    private fun finish(interaction: JSONObject) {
        val status = string(interaction, "status")
        interaction.optJSONObject("usage")?.let(::mergeUsage)
        if (status == "failed" || status == "cancelled") {
            val errors = interaction.optJSONArray("errors")
            throw AgentModelFailure.stream(
                errors?.optJSONObject(0) ?: interaction.optJSONObject("error") ?: JSONObject(),
                AppStrings.get(R.string.provider_err_gemini_request_failed, "Gemini 请求未成功完成。"),
            )
        }
        if (status !in setOf("completed", "requires_action", "incomplete", "budget_exceeded")) malformed()
        // 累计用量可能先于正文到达；终态统一发布，确保展示层已有对应的正文块。
        if (!usage.isEmpty) onEvent(ProviderEvent.Usage(usage))
        if (status == "incomplete" || status == "budget_exceeded") {
            // 明确的预算终态不能作为成功回答，也不能按网络中断重试或执行已生成的工具调用。
            emitSuggestions(JSONObject())
            throw AgentModelFailure(
                "MODEL_OUTPUT_LIMIT",
                false,
                AppStrings.get(
                    R.string.provider_err_gemini_output_limit,
                    "Gemini 输出未完整生成，可能已达到输出或执行预算；请调整输出上限或思考档位后重试。",
                ),
            )
        }
        if (steps.values.any { !it.stopped }) {
            throw AgentModelFailure.incompleteStream(
                AppStrings.get(R.string.provider_err_gemini_step_incomplete, "Gemini 输出步骤未完整结束。"),
            )
        }
        val calls = steps.values.filter { it.type == "function_call" }
        if (status == "requires_action" && calls.isEmpty()) malformed()
        if (calls.isNotEmpty() && status != "requires_action") {
            throw AgentModelFailure.incompleteStream(
                AppStrings.get(R.string.provider_err_gemini_tool_call_incomplete, "Gemini 工具调用缺少可执行的完整终态。"),
            )
        }
        if (searchCalls != searchResults) {
            throw AgentModelFailure.incompleteStream(
                AppStrings.get(R.string.provider_err_gemini_search_incomplete, "Gemini 搜索步骤未完整结束。"),
            )
        }
        val reason = when (status) {
            "requires_action" -> "tool_calls"
            else -> "stop"
        }
        val rawSteps = JSONArray()
        val texts = mutableListOf<String>()
        val thoughts = mutableListOf<String>()
        for (state in steps.values) {
            if (state.type != "model_output" || (state.step.optJSONArray("content")?.length() ?: 0) > 0) {
                rawSteps.put(state.step)
            }
            when (state.type) {
                "model_output" -> texts += formattedContent(state)
                "thought" -> thoughts += plainText(state.step.optJSONArray("summary"))
            }
        }
        val result = JSONObject().put("role", "assistant").put("content", texts.joinToString("\n"))
            .put("finish_reason", reason)
        if (thoughts.any(String::isNotEmpty)) result.put("reasoning_content", thoughts.joinToString("\n"))
        if (calls.isNotEmpty()) {
            result.put("tool_calls", JSONArray().also { target ->
                calls.forEach { call -> target.put(JSONObject()
                    .put("id", call.step.getString("id")).put("type", "function")
                    .put("function", JSONObject().put("name", call.step.getString("name"))
                        .put("arguments", call.step.getJSONObject("arguments").toString()))) }
            })
        }
        GeminiEphemeralState.attachSteps(result, rawSteps)
        emitSuggestions(result)
        assistant = result
    }

    private fun emitSuggestions(assistant: JSONObject) {
        if (!collectSearchSuggestions) return
        val textSteps = steps.values.filter { it.type == "model_output" && hasVisibleContent(it) }
        val candidates = mutableListOf<Pair<Int, String>>()
        for (index in 0 until pendingSuggestions.length()) {
            candidates += (-1 to pendingSuggestions.optString(index))
        }
        for (state in steps.values.filter { it.type == "google_search_result" }) {
            val results = state.step.optJSONArray("result") ?: continue
            for (index in 0 until results.length()) {
                val html = results.optJSONObject(index)?.optString("search_suggestions").orEmpty()
                candidates += (state.index to html)
            }
        }
        val selected = selectNewestSuggestions(candidates)
        val budget = SearchSuggestionsBudget()
        val deferred = JSONArray()
        for ((afterIndex, html) in selected) {
            val target = textSteps.firstOrNull { it.index > afterIndex } ?: textSteps.lastOrNull()
            if (!budget.accept(0, target?.index ?: 0, html)) continue
            if (target != null) onEvent(ProviderEvent.SearchSuggestions(target.index, html))
            else deferred.put(html)
        }
        GeminiEphemeralState.attachPendingSuggestions(assistant, deferred)
    }

    private fun mergeUsage(raw: JSONObject) {
        usage = mergeUsageSnapshot(raw, usage, strict = true)
    }

    private fun validateSearchResults(step: JSONObject) {
        if (step.has("is_error") && step.opt("is_error") !is Boolean) malformed()
        if (!step.has("result")) return
        val results = step.optJSONArray("result") ?: malformed()
        for (index in 0 until results.length()) {
            val result = results.optJSONObject(index) ?: malformed()
            if (result.has("search_suggestions")) {
                val html = string(result, "search_suggestions", allowEmpty = true)
                if (collectSearchSuggestions && html.isNotBlank() && !SearchSuggestionsPayload.isValidHtml(html)) {
                    logDroppedSuggestion("oversized_html")
                }
            }
        }
    }

    private fun validateSignature(value: JSONObject) {
        if (value.has("signature")) string(value, "signature", allowEmpty = true)
    }

    private fun validateThoughtSummaryContents(items: JSONArray) {
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: malformed()
            when (string(item, "type")) {
                "text" -> string(item, "text", allowEmpty = true)
                "image" -> validateMediaItem(item)
                else -> malformed("GEMINI_UNSUPPORTED_OUTPUT")
            }
        }
    }

    private fun validateModelOutputContents(items: JSONArray) {
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: malformed()
            when (string(item, "type")) {
                "text" -> string(item, "text", allowEmpty = true)
                in MEDIA_TYPES -> validateMediaItem(item)
                else -> malformed("GEMINI_UNSUPPORTED_OUTPUT")
            }
        }
    }

    private fun validateMediaItem(item: JSONObject) {
        if (item.has("mime_type") && item.opt("mime_type") !is String) malformed()
        if (item.has("mimeType") && item.opt("mimeType") !is String) malformed()
        if (item.has("data") && item.opt("data") !is String) malformed()
        if (item.has("uri") && item.opt("uri") !is String) malformed()
    }

    private fun lastTextPart(state: StepState): JSONObject {
        val last = state.renderedParts.lastOrNull()
        if (last is RenderedPart.Text) return last.item
        val part = JSONObject().put("type", "text").put("text", "")
        state.step.getJSONArray("content").put(part)
        state.renderedParts += RenderedPart.Text(part)
        return part
    }

    private fun formattedContent(state: StepState): String = state.renderedParts.joinToString("") { part ->
        when (part) {
            is RenderedPart.Text -> GeminiCitationFormatter.apply(
                part.item.getString("text"),
                part.item.optJSONArray("annotations") ?: JSONArray(),
            )
            is RenderedPart.Media -> part.markdown
        }
    }

    private fun hasVisibleContent(state: StepState): Boolean = state.renderedParts.any { part ->
        when (part) {
            is RenderedPart.Text -> part.item.optString("text").isNotBlank()
            is RenderedPart.Media -> part.markdown.isNotBlank()
        }
    }

    private fun plainText(items: JSONArray?): String {
        if (items == null) return ""
        return buildString {
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                if (item.optString("type").let { it.isEmpty() || it == "text" }) {
                    append(item.optString("text"))
                }
            }
        }
    }

    private fun index(event: JSONObject): Int {
        val value = event.opt("index") as? Number ?: malformed()
        return value.toInt().takeIf { it >= 0 && it.toDouble() == value.toDouble() } ?: malformed()
    }

    private fun requireType(state: StepState, type: String) {
        if (state.type != type) malformed()
    }

    private fun string(value: JSONObject, key: String, allowEmpty: Boolean = false): String =
        (value.opt(key) as? String)?.takeIf { allowEmpty || it.isNotBlank() } ?: malformed()

    private fun parseObject(value: String): JSONObject = try {
        val parsed = Json.parseToJsonElement(value)
        if (parsed !is JsonObject) malformed()
        JSONObject(parsed.toString())
    } catch (_: IllegalArgumentException) {
        malformed()
    } catch (_: org.json.JSONException) {
        malformed()
    }

    internal companion object {
        private val MEDIA_TYPES = setOf("image", "video", "audio")
        private val PARSEABLE_POLL_STATUSES = setOf(
            "completed", "incomplete", "requires_action", "idle", "requires_continuation",
        )
        private val ERROR_POLL_STATUSES = setOf("failed", "cancelled", "budget_exceeded")
        private const val MAX_EVENT_CHARS = 32 * 1024 * 1024
        private const val MAX_STREAM_CHARS = 64 * 1024 * 1024
        private const val MAX_ARGUMENT_CHARS = 1024 * 1024
        private const val MAX_STEPS = 2048

        fun parseCompletedInteraction(
            interaction: JSONObject,
            onEvent: (ProviderEvent) -> Unit,
            pendingSuggestions: JSONArray = JSONArray(),
            mediaUriResolver: ((uri: String, mimeType: String) -> String?)? = null,
            collectSearchSuggestions: Boolean = true,
        ): JSONObject {
            val status = (interaction.opt("status") as? String)?.trim()?.lowercase().orEmpty()
            if (status in ERROR_POLL_STATUSES) {
                val errorObj = interaction.optJSONArray("errors")?.optJSONObject(0)
                    ?: interaction.optJSONObject("error")
                    ?: JSONObject()
                val message = when (status) {
                    "cancelled" -> "Gemini 后台任务已取消。"
                    "budget_exceeded" -> "Gemini 后台任务超出执行预算。"
                    else -> "Gemini 后台任务执行失败。"
                }
                throw AgentModelFailure.stream(errorObj, message)
            }
            if (status !in PARSEABLE_POLL_STATUSES) {
                malformed("GEMINI_STREAM_INVALID")
            }

            val usage = interaction.optJSONObject("usage")
                ?.let { mergeUsageSnapshot(it, AgentTokenUsage(), strict = false) }
                ?: AgentTokenUsage()

            val responseSteps = extractResponseSteps(interaction)
            val rawSteps = JSONArray()
            val texts = mutableListOf<String>()
            val thoughts = mutableListOf<String>()
            val calls = mutableListOf<JSONObject>()
            val textBlockIndices = mutableListOf<Int>()
            val collectedSuggestions = mutableListOf<Pair<Int, String>>()
            var blockIndex = 0

            for (step in responseSteps) {
                when (step.optString("type")) {
                    "thought" -> {
                        val summaryText = extractSummaryText(step)
                        rawSteps.put(JSONObject(step.toString()))
                        if (summaryText.isNotEmpty()) {
                            onEvent(ProviderEvent.BlockStart(AssistantBlockKind.THINKING, blockIndex))
                            onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, blockIndex, summaryText))
                            onEvent(ProviderEvent.BlockEnd(AssistantBlockKind.THINKING, blockIndex, content = summaryText))
                            thoughts += summaryText
                            blockIndex++
                        }
                    }
                    "model_output" -> {
                        val (rendered, lightweightStep) = renderModelOutputStep(step, mediaUriResolver)
                        rawSteps.put(lightweightStep)
                        if (rendered.isNotEmpty()) {
                            onEvent(ProviderEvent.BlockStart(AssistantBlockKind.TEXT, blockIndex))
                            onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, blockIndex, rendered))
                            onEvent(
                                ProviderEvent.BlockEnd(
                                    AssistantBlockKind.TEXT,
                                    blockIndex,
                                    content = rendered,
                                    replaceContent = true,
                                )
                            )
                            texts += rendered
                            textBlockIndices += blockIndex
                            blockIndex++
                        }
                    }
                    "function_call" -> {
                        val name = step.optString("name").trim()
                        if (name.isBlank()) continue
                        val id = step.optString("id").ifBlank { "call_${calls.size}" }
                        val argsObj = step.optJSONObject("arguments")
                            ?: step.optString("arguments").takeIf { it.isNotBlank() }?.let { rawArgs ->
                                runCatching { JSONObject(rawArgs) }.getOrNull()
                            }
                            ?: JSONObject()
                        val normalizedStep = JSONObject(step.toString())
                            .put("id", id)
                            .put("name", name)
                            .put("arguments", argsObj)
                        rawSteps.put(normalizedStep)
                        calls += JSONObject()
                            .put("id", id)
                            .put("type", "function")
                            .put("function", JSONObject().put("name", name).put("arguments", argsObj.toString()))
                        onEvent(ProviderEvent.BlockStart(AssistantBlockKind.TOOL_CALL, blockIndex, id, name))
                        onEvent(
                            ProviderEvent.BlockEnd(
                                AssistantBlockKind.TOOL_CALL,
                                blockIndex,
                                blockId = id,
                                name = name,
                                content = argsObj.toString(),
                            )
                        )
                        blockIndex++
                    }
                    "google_search_call" -> rawSteps.put(JSONObject(step.toString()))
                    "google_search_result" -> {
                        rawSteps.put(JSONObject(step.toString()))
                        if (collectSearchSuggestions) {
                            val results = step.optJSONArray("result")
                            if (results != null) {
                                for (i in 0 until results.length()) {
                                    val html = results.optJSONObject(i)?.optString("search_suggestions").orEmpty()
                                    if (html.isNotBlank() && SearchSuggestionsPayload.isValidHtml(html)) {
                                        collectedSuggestions += (blockIndex to html)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!usage.isEmpty) onEvent(ProviderEvent.Usage(usage))

            val reason = when {
                calls.isNotEmpty() || status == "requires_action" -> "tool_calls"
                status == "incomplete" -> "length"
                else -> "stop"
            }
            val result = JSONObject()
                .put("role", "assistant")
                .put("content", texts.joinToString("\n"))
                .put("finish_reason", reason)
            if (thoughts.any(String::isNotEmpty)) {
                result.put("reasoning_content", thoughts.joinToString("\n"))
            }
            if (calls.isNotEmpty()) {
                result.put("tool_calls", JSONArray().also { arr -> calls.forEach(arr::put) })
            }
            if (rawSteps.length() > 0) {
                GeminiEphemeralState.attachSteps(result, rawSteps)
            }

            if (collectSearchSuggestions) {
                val candidates = mutableListOf<Pair<Int, String>>()
                for (index in 0 until pendingSuggestions.length()) {
                    candidates += (-1 to pendingSuggestions.optString(index))
                }
                candidates += collectedSuggestions
                val selected = selectNewestSuggestions(candidates)
                val budget = SearchSuggestionsBudget()
                val deferred = JSONArray()
                for ((afterBlock, html) in selected) {
                    val target = textBlockIndices.firstOrNull { it >= afterBlock } ?: textBlockIndices.lastOrNull()
                    if (!budget.accept(0, target ?: 0, html)) continue
                    if (target != null) onEvent(ProviderEvent.SearchSuggestions(target, html))
                    else deferred.put(html)
                }
                GeminiEphemeralState.attachPendingSuggestions(result, deferred)
            }
            return result
        }

        private fun extractResponseSteps(interaction: JSONObject): List<JSONObject> {
            val stepsArray = interaction.optJSONArray("steps")
            if (stepsArray != null && stepsArray.length() > 0) {
                val allSteps = (0 until stepsArray.length()).mapNotNull { stepsArray.optJSONObject(it) }
                val lastInputIndex = allSteps.indexOfLast {
                    val stepType = it.optString("type")
                    stepType == "user_input" || stepType == "function_result"
                }
                val fromSteps = if (lastInputIndex >= 0) allSteps.drop(lastInputIndex + 1) else allSteps
                if (fromSteps.isNotEmpty() || interaction.optJSONArray("outputs") == null) {
                    return fromSteps
                }
            }
            val outputsArray = interaction.optJSONArray("outputs") ?: return emptyList()
            val coerced = mutableListOf<JSONObject>()
            var pendingContent = JSONArray()
            fun flushContent() {
                if (pendingContent.length() == 0) return
                coerced += JSONObject().put("type", "model_output").put("content", pendingContent)
                pendingContent = JSONArray()
            }
            for (index in 0 until outputsArray.length()) {
                val item = outputsArray.optJSONObject(index) ?: continue
                when (item.optString("type")) {
                    "thought", "function_call", "model_output", "google_search_call", "google_search_result" -> {
                        flushContent()
                        coerced += item
                    }
                    "text", in MEDIA_TYPES -> pendingContent.put(item)
                }
            }
            flushContent()
            return coerced
        }

        private fun extractSummaryText(thoughtStep: JSONObject): String {
            val summary = thoughtStep.optJSONArray("summary") ?: return ""
            return buildString {
                for (index in 0 until summary.length()) {
                    val item = summary.optJSONObject(index) ?: continue
                    if (item.optString("type").let { it.isEmpty() || it == "text" }) {
                        append(item.optString("text"))
                    }
                }
            }
        }

        private fun renderModelOutputStep(
            step: JSONObject,
            mediaUriResolver: ((uri: String, mimeType: String) -> String?)?,
        ): Pair<String, JSONObject> {
            val storedContent = JSONArray()
            val rendered = StringBuilder()
            val contentArray = step.optJSONArray("content")
            if (contentArray != null) {
                for (index in 0 until contentArray.length()) {
                    val item = contentArray.optJSONObject(index) ?: continue
                    when (item.optString("type")) {
                        "text" -> {
                            val text = item.optString("text")
                            val annotations = item.optJSONArray("annotations") ?: JSONArray()
                            rendered.append(GeminiCitationFormatter.apply(text, annotations))
                            storedContent.put(JSONObject(item.toString()))
                        }
                        in MEDIA_TYPES -> {
                            rendered.append(resolveMediaMarkdown(item, mediaUriResolver))
                            lightweightMediaStepItem(item)?.let(storedContent::put)
                        }
                    }
                }
            } else if (step.has("text")) {
                val text = step.optString("text")
                val annotations = step.optJSONArray("annotations") ?: JSONArray()
                rendered.append(GeminiCitationFormatter.apply(text, annotations))
                storedContent.put(JSONObject().put("type", "text").put("text", text))
            }
            val lightweight = JSONObject().put("type", "model_output").put("content", storedContent)
            if (step.has("signature")) lightweight.put("signature", step.optString("signature"))
            return rendered.toString() to lightweight
        }

        internal fun resolveMediaMarkdown(
            item: JSONObject,
            mediaUriResolver: ((uri: String, mimeType: String) -> String?)?,
        ): String {
            val type = item.optString("type").lowercase()
            val mimeType = item.optString("mime_type")
                .ifBlank { item.optString("mimeType") }
                .ifBlank { defaultMimeType(type) }
            val data = item.optString("data")
            val uri = item.optString("uri")
            val persistedUri = when {
                data.isNotBlank() -> InlineGeneratedMediaStore.persistBase64(mimeType, data)
                uri.isNotBlank() -> mediaUriResolver?.invoke(uri, mimeType)
                else -> null
            }
            val isVideo = type == "video" || InlineGeneratedMediaStore.isVideoMedia(mimeType, persistedUri)
            val isAudio = !isVideo && (type == "audio" || mimeType.startsWith("audio/", ignoreCase = true))
            return when {
                isVideo -> if (persistedUri != null) "\n\n![Generated Video]($persistedUri)\n\n" else "\n\n[Generated Video]\n\n"
                isAudio -> if (persistedUri != null) "\n\n[Generated Audio]($persistedUri)\n\n" else "\n\n[Generated Audio]\n\n"
                else -> if (persistedUri != null) "\n\n![Generated Image]($persistedUri)\n\n" else "\n\n[Generated Image]\n\n"
            }
        }

        private fun lightweightMediaStepItem(item: JSONObject): JSONObject? {
            val uri = item.optString("uri")
            if (uri.isBlank()) return null
            val type = item.optString("type")
            val mimeType = item.optString("mime_type").ifBlank { item.optString("mimeType") }
            return JSONObject().put("type", type).put("uri", uri).apply {
                if (mimeType.isNotBlank()) put("mime_type", mimeType)
            }
        }

        private fun defaultMimeType(type: String): String = when (type) {
            "video" -> "video/mp4"
            "audio" -> "audio/wav"
            else -> "image/png"
        }

        private fun mergeUsageSnapshot(
            raw: JSONObject,
            current: AgentTokenUsage,
            strict: Boolean,
        ): AgentTokenUsage {
            fun token(key: String, previous: Int?): Int? {
                if (!raw.has(key)) return previous
                val value = raw.opt(key) as? Number ?: if (strict) malformed() else return previous
                val parsed = value.toLong()
                    .takeIf { it in 0..Int.MAX_VALUE.toLong() && it.toDouble() == value.toDouble() }
                    ?.toInt()
                return parsed ?: if (strict) malformed() else previous
            }
            return AgentTokenUsage(
                contextTokens = token("total_tokens", current.contextTokens),
                inputTokens = token("total_input_tokens", current.inputTokens),
                outputTokens = token("total_output_tokens", current.outputTokens),
                reasoningTokens = token("total_thought_tokens", current.reasoningTokens),
                cachedTokens = token("total_cached_tokens", current.cachedTokens),
            )
        }

        private fun mergeSearchArguments(existing: JSONObject?, incoming: JSONObject): JSONObject {
            if (existing == null) return JSONObject(incoming.toString())
            val merged = JSONObject(existing.toString())
            for (key in incoming.keys()) {
                if (key == "queries") {
                    val incomingQueries = incoming.optJSONArray("queries")
                    val existingQueries = merged.optJSONArray("queries")
                    if (incomingQueries != null && existingQueries != null) {
                        val seen = linkedSetOf<String>()
                        val combined = JSONArray()
                        for (i in 0 until existingQueries.length()) {
                            val value = existingQueries.optString(i)
                            if (seen.add(value)) combined.put(existingQueries.get(i))
                        }
                        for (i in 0 until incomingQueries.length()) {
                            val value = incomingQueries.optString(i)
                            if (seen.add(value)) combined.put(incomingQueries.get(i))
                        }
                        merged.put("queries", combined)
                        continue
                    }
                }
                merged.put(key, incoming.get(key))
            }
            return merged
        }

        private data class SuggestionCandidate(
            val afterIndex: Int,
            val html: String,
            val bytes: Int,
        )

        private fun selectNewestSuggestions(
            rawCandidates: List<Pair<Int, String>>,
        ): List<Pair<Int, String>> {
            val dedupedNewestFirst = LinkedHashMap<String, SuggestionCandidate>()
            var dropped = false
            for (index in rawCandidates.lastIndex downTo 0) {
                val (afterIndex, html) = rawCandidates[index]
                if (html.isBlank()) continue
                if (!SearchSuggestionsPayload.isValidHtml(html)) {
                    dropped = true
                    continue
                }
                if (html !in dedupedNewestFirst) {
                    dedupedNewestFirst[html] = SuggestionCandidate(
                        afterIndex = afterIndex,
                        html = html,
                        bytes = html.toByteArray(Charsets.UTF_8).size,
                    )
                }
            }
            val keptNewestFirst = mutableListOf<SuggestionCandidate>()
            var totalBytes = 0
            for (candidate in dedupedNewestFirst.values) {
                if (keptNewestFirst.size >= SearchSuggestionsPayload.MAX_FRAGMENTS ||
                    totalBytes + candidate.bytes > SearchSuggestionsPayload.MAX_ROUND_BYTES
                ) {
                    dropped = true
                    break
                }
                keptNewestFirst += candidate
                totalBytes += candidate.bytes
            }
            if (dropped) logDroppedSuggestion("evicted_or_invalid")
            return keptNewestFirst.asReversed().map { it.afterIndex to it.html }
        }

        private fun logDroppedSuggestion(reason: String) {
            runCatching {
                AndroidAgentLogger.warnThrottled("gemini_search_suggestions_dropped") {
                    "Dropped optional Gemini search_suggestions fragment ($reason)"
                }
            }
        }

        private fun malformed(code: String = "GEMINI_STREAM_INVALID"): Nothing =
            throw AgentModelFailure(code, false, when (code) {
                "GEMINI_UNSUPPORTED_OUTPUT" -> AppStrings.get(
                    R.string.provider_err_gemini_unsupported_output,
                    "Gemini 返回了当前不支持的输出类型。",
                )
                "GEMINI_SEARCH_SUGGESTIONS_LIMIT" -> AppStrings.get(
                    R.string.provider_err_gemini_search_suggestions_limit,
                    "Gemini 搜索建议超过展示容量限制。",
                )
                else -> AppStrings.get(
                    R.string.provider_err_gemini_stream_invalid,
                    "Gemini 流式响应格式无效或超过容量限制。",
                )
            })
    }
}
