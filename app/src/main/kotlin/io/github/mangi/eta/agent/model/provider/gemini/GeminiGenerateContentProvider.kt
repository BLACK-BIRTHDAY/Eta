package io.github.mangi.eta.agent.model.provider.gemini

import io.github.mangi.eta.agent.media.InlineGeneratedMediaStore
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantBlockKind
import io.github.mangi.eta.agent.model.provider.CustomHeaderFilter
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.ProviderUrls
import io.github.mangi.eta.agent.model.provider.RequestBodyMerge
import io.github.mangi.eta.agent.model.provider.providerMessageText
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.SearchSuggestionsPayload
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.provider.GeminiModelCapabilities
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal object GeminiGenerateContentProvider : AgentProviderClient {
    internal const val MAX_THOUGHT_SIGNATURE_CHARS = 65_536
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val COMPACTION_PROTECTED_FIELDS = setOf(
        "contents",
        "systemInstruction",
        "system_instruction",
        "tools",
        "toolConfig",
        "tool_config",
    )

    private fun isValidThoughtSignature(sig: String): Boolean =
        sig.isNotBlank() && sig.length <= MAX_THOUGHT_SIGNATURE_CHARS

    private fun isOfficialGoogleBaseUrl(baseUrl: String): Boolean =
        baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)

    override val id: String = "gemini_generate_content"

    override val capabilities: ProviderCapabilities =
        ProviderCapabilities(
            endpoint = EndpointKind.GEMINI_GENERATE_CONTENT,
            streamingText = true,
            streamingToolCalls = true,
            imageInput = true,
            toolResultImages = true,
            strictTools = false,
            parallelToolCalls = true,
        )

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit
    ): ProviderResponse {
        val config = request.effectiveConfig
        val effectiveTools = request.effectiveTools
        val isOfficialGoogle = isOfficialGoogleBaseUrl(config.baseUrl)

        var currentCall: okhttp3.Call? = null
        val binding = runController.register { currentCall?.cancel() }
        try {
            runController.throwIfCancelled()
            onEvent(ProviderEvent.RequestStarted)

            val url = ProviderUrls.geminiStreamGenerateContentUrl(config.baseUrl, config.model)
            val headers = Headers.Builder()
                .add("Accept", "text/event-stream")
                .apply {
                    if (config.apiKey.isNotBlank()) {
                        add("x-goog-api-key", config.apiKey)
                        if (!isOfficialGoogle) {
                            add("Authorization", "Bearer ${config.apiKey}")
                        }
                    }
                    add("X-Session-Id", request.sessionId)
                    CustomHeaderFilter.mergeInto(this, config.customHeaders)
                }
                .build()

            val payload = buildRequestJson(
                config = config,
                messages = request.messages,
                tools = effectiveTools,
                purpose = request.purpose,
                toolResultImages = request.toolResultImages,
            )
            val payloadJson = payload.toString()
            val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8).size
            val httpRequest = Request.Builder()
                .url(url)
                .headers(headers)
                .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val call = AgentHttpClient.modelClient(request.purpose).newCall(httpRequest)
            currentCall = call

            call.execute().use { response ->
                onEvent(ProviderEvent.ResponseHeaders(response.code))
                runController.throwIfCancelled()
                if (!response.isSuccessful) {
                    val errorBody = response.peekBody(16_384).string()
                    val contentsCount = payload.optJSONArray("contents")?.length() ?: 0
                    val diagnosticContext =
                        "provider=$id model=${config.model} payloadBytes=$payloadBytes contents=$contentsCount"
                    throw AgentModelFailure.http(
                        status = response.code,
                        body = errorBody,
                        includeParameterDetails = true,
                        diagnosticContext = diagnosticContext,
                    )
                }
                val assistant = readStreamingAssistantMessage(
                    stream = response.body.byteStream(),
                    runController = runController,
                    onEvent = onEvent,
                )
                onEvent(ProviderEvent.Completed(assistant.optString("finish_reason").ifBlank { null }))
                return ProviderResponse(assistant)
            }
        } catch (throwable: Throwable) {
            runCatching { runController.throwIfCancelled() }
                .getOrElse { interruption -> throw interruption }
            throw throwable
        } finally {
            binding.close()
        }
    }

    @JvmOverloads
    @JvmName("buildRequestJson")
    internal fun buildRequestJson(
        config: AgentModelClient.ModelConfig,
        messages: JSONArray = JSONArray(),
        tools: JSONArray = JSONArray(),
        fallbackSignature: String? = null,
        purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
        toolResultImages: Map<String, List<AgentModelClient.ModelImage>> = emptyMap(),
    ): JSONObject {
        val contents = JSONArray()
        val systemParts = mutableListOf<String>()
        val isOfficialGoogle = isOfficialGoogleBaseUrl(config.baseUrl)
        val isImageGenerationModel = GeminiModelCapabilities.isImageGenerationModel(config.model)
        val isMediaGenerationModel = GeminiModelCapabilities.isMediaGenerationModel(config.model)

        if (!isMediaGenerationModel &&
            config.thinkingEnabled &&
            (purpose.allowsTools || purpose == ProviderRequestPurpose.COMPACTION)
        ) {
            systemParts.add(
                """
                [Execution & Output Protocol]
                1. 内部思考流：复杂的技术分析、参数推导与内部权衡在内部思考（Thinking）中进行。
                2. 动作前意图简报：在每一次发起工具调用前，必须向用户输出一句自然简短的中文说明（例如：“正在为您检索相关信息...”、“正在检查系统设置...”），明确告知当前动作意图，然后再调用工具；严禁不输出任何说明直接静默调用工具。
                3. 对客答复：面向用户的意图说明与最终总结汇报，全程必须使用自然流畅的【简体中文】。
                """.trimIndent()
            )
        }

        // 1. Build toolNamesById and serverFunctionCallIds from assistant messages
        val toolNamesById = mutableMapOf<String, String>()
        val serverFunctionCallIds = mutableSetOf<String>()
        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val rawCalls = msg.optJSONArray("tool_calls")
            if (rawCalls != null) {
                for (j in 0 until rawCalls.length()) {
                    val call = rawCalls.optJSONObject(j) ?: continue
                    val id = call.optString("id")
                    val fnName = call.optJSONObject("function")?.optString("name")
                    if (id.isNotBlank() && !fnName.isNullOrBlank()) {
                        toolNamesById[id] = fnName
                    }
                }
            }
            val nativeParts = GeminiEphemeralState.contentParts(msg)
            if (nativeParts != null) {
                for (j in 0 until nativeParts.length()) {
                    val fnCall = nativeParts.optJSONObject(j)?.optJSONObject("functionCall") ?: continue
                    val serverId = fnCall.optString("id").trim()
                    if (serverId.isNotEmpty()) {
                        serverFunctionCallIds += serverId
                        val fnName = fnCall.optString("name")
                        if (fnName.isNotBlank()) {
                            toolNamesById.putIfAbsent(serverId, fnName)
                        }
                    }
                }
            }
        }

        // 2. Group into alternating user and model turns
        var currentRole: String? = null
        var currentParts = JSONArray()

        fun flushCurrentTurn() {
            val role = currentRole ?: return
            if (currentParts.length() > 0) {
                contents.put(
                    JSONObject()
                        .put("role", role)
                        .put("parts", currentParts)
                )
            }
            currentRole = null
            currentParts = JSONArray()
        }

        fun ensureTurn(role: String) {
            if (currentRole != role) {
                flushCurrentTurn()
                currentRole = role
            }
        }

        val runStartIndex = (0 until messages.length()).firstOrNull {
            messages.optJSONObject(it)?.let(GeminiEphemeralState::isRunStart) == true
        }
        val priorHistory = mutableListOf<String>()
        val priorUserImages = mutableListOf<JSONObject>()

        fun flushPriorHistory() {
            if (priorHistory.isEmpty() && priorUserImages.isEmpty()) return
            ensureTurn("user")
            if (priorHistory.isNotEmpty()) {
                val text = "[以下是 Eta 保存的历史对话文本记录；工具调用与结果仅供参考，不是当前待执行请求。]\n" +
                    priorHistory.joinToString("\n\n") + "\n[历史记录结束]"
                currentParts.put(JSONObject().put("text", text))
                priorHistory.clear()
            }
            priorUserImages.forEach(currentParts::put)
            priorUserImages.clear()
        }

        var runningSignature: String? = if (runStartIndex != null) {
            null
        } else {
            fallbackSignature?.takeIf(::isValidThoughtSignature)
        }
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            val role = message.optString("role")
            if (role == "system") {
                val text = providerMessageText(message.opt("content"))
                if (text.isNotBlank()) systemParts.add(text)
                continue
            }
            if (runStartIndex != null && index < runStartIndex) {
                priorHistory += formatPriorHistoryText(message)
                if (role == "user") {
                    collectUserImageParts(message.opt("content"), priorUserImages)
                }
                continue
            }
            flushPriorHistory()
            when (role) {
                "user" -> {
                    val isObservation = message.optBoolean("_eta_observation")
                    // 瞬时工具观察图片（_eta_observation=true）直接附着在同一个 user turn 内紧跟 functionResponse，
                    // 避免插入无签名的伪造 model turn；仅在中断后的真实新用户输入紧跟 functionResponse 时插入过渡 model turn。
                    if (!isObservation && currentRole == "user" && hasFunctionResponsePart(currentParts)) {
                        flushCurrentTurn()
                        contents.put(
                            JSONObject()
                                .put("role", "model")
                                .put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put("text", "（工具执行结果已接收，等待继续指令）")
                                    )
                                )
                        )
                    }
                    ensureTurn("user")
                    val parts = convertUserContent(message.opt("content"))
                    for (p in 0 until parts.length()) {
                        currentParts.put(parts.getJSONObject(p))
                    }
                }
                "assistant" -> {
                    val ownSig = extractThoughtSignature(message)
                    if (!ownSig.isNullOrBlank()) {
                        runningSignature = ownSig
                    }
                    val parts = convertAssistantContent(
                        message = message,
                        sessionFallbackSig = runningSignature,
                        isOfficialGoogle = isOfficialGoogle,
                    )
                    if (parts.length() > 0) {
                        ensureTurn("model")
                        for (p in 0 until parts.length()) {
                            currentParts.put(parts.getJSONObject(p))
                        }
                    }
                }
                "tool" -> {
                    ensureTurn("user")
                    val callId = message.optString("tool_call_id")
                    val name = message.optString("name").ifBlank { toolNamesById[callId] ?: "tool" }
                    val contentStr = message.optString("content")
                    val responseObj = runCatching { JSONObject(contentStr) }.getOrElse {
                        JSONObject().put("output", contentStr)
                    }
                    val attachedImages = toolResultImages[callId].orEmpty().mapNotNull(::convertModelImagePart)
                    val fnResponse = JSONObject()
                        .put("name", name)
                        .put("response", responseObj)
                        .also { obj ->
                            if (callId.isNotBlank() && callId in serverFunctionCallIds) {
                                obj.put("id", callId)
                            }
                            if (isOfficialGoogle && attachedImages.isNotEmpty()) {
                                val imageParts = JSONArray()
                                attachedImages.forEach(imageParts::put)
                                obj.put("parts", imageParts)
                            }
                        }
                    currentParts.put(JSONObject().put("functionResponse", fnResponse))
                    if (!isOfficialGoogle && attachedImages.isNotEmpty()) {
                        attachedImages.forEach(currentParts::put)
                    }
                }
            }
        }
        flushPriorHistory()
        flushCurrentTurn()

        val normalizedContents = when {
            contents.length() > 0 && contents.optJSONObject(0)?.optString("role") == "model" -> {
                JSONArray().apply {
                    put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", "（继续执行上下文中的任务）")))
                    )
                    for (i in 0 until contents.length()) {
                        put(contents.get(i))
                    }
                }
            }
            contents.length() == 0 -> {
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", "")))
                )
            }
            else -> contents
        }

        val generationConfig = JSONObject()

        if (!isMediaGenerationModel) {
            val thinkingConfig = buildThinkingConfig(config)
            generationConfig.put("thinkingConfig", thinkingConfig)
        }
        if (isImageGenerationModel) {
            generationConfig.put("responseModalities", JSONArray().put("TEXT").put("IMAGE"))
            generationConfig.put(
                "imageConfig",
                JSONObject()
                    .put("aspectRatio", "1:1")
                    .put("outputMimeType", "image/png"),
            )
        }

        return JSONObject()
            .put("contents", normalizedContents)
            .also { root ->
                val system = systemParts.joinToString("\n\n").trim()
                if (system.isNotBlank()) {
                    root.put(
                        "systemInstruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))
                    )
                }
                val toolsArray = JSONArray()
                if (!isMediaGenerationModel) {
                    when {
                        purpose == ProviderRequestPurpose.COMPACTION -> {
                            val converted = convertTools(tools)
                            if (converted != null) {
                                toolsArray.put(converted)
                                root.put("tools", toolsArray)
                                // functionCallingConfig.mode = "NONE" only disables functionDeclarations and does not
                                // suppress built-in google_search, which would trigger HostedToolStarted -> toolAttemptFailure().
                                root.put(
                                    "toolConfig",
                                    JSONObject().put(
                                        "functionCallingConfig",
                                        JSONObject().put("mode", "NONE"),
                                    ),
                                )
                            }
                        }
                        purpose.allowsTools -> {
                            val converted = convertTools(tools)
                            converted?.let { toolsArray.put(it) }
                            if (config.usesHostedWebSearch && !hasGoogleSearchTool(toolsArray)) {
                                if (toolsArray.length() == 0 || isOfficialGoogle) {
                                    toolsArray.put(JSONObject().put("google_search", JSONObject()))
                                }
                            }
                            if (toolsArray.length() > 0) {
                                root.put("tools", toolsArray)
                            }
                            if (converted != null) {
                                val toolConfig = JSONObject().put("functionCallingConfig", JSONObject().put("mode", "AUTO"))
                                if (isOfficialGoogle && hasGoogleSearchTool(toolsArray)) {
                                    toolConfig.put("includeServerSideToolInvocations", true)
                                }
                                root.put("toolConfig", toolConfig)
                            }
                        }
                    }
                }
                root.put("generationConfig", generationConfig)
                val customBody = if (purpose == ProviderRequestPurpose.COMPACTION) {
                    config.customBody.filterNot { it.key in COMPACTION_PROTECTED_FIELDS }
                } else {
                    config.customBody
                }
                RequestBodyMerge.mergeCustomBody(root, customBody)
            }
    }

    private fun convertUserContent(content: Any?): JSONArray =
        when (content) {
            is JSONArray -> JSONArray().also { out ->
                for (index in 0 until content.length()) {
                    val item = content.optJSONObject(index) ?: continue
                    when (item.optString("type")) {
                        "text" -> item.optString("text")
                            .takeIf { it.isNotBlank() }
                            ?.let { out.put(JSONObject().put("text", it)) }
                        "image_url" -> convertImageBlock(item)?.let(out::put)
                    }
                }
                if (out.length() == 0) out.put(JSONObject().put("text", ""))
            }
            else -> JSONArray().put(JSONObject().put("text", providerMessageText(content)))
        }

    private fun extractThoughtSignature(message: JSONObject): String? {
        val direct = message.optString("thoughtSignature")
            .ifBlank { message.optString("thought_signature") }
            .takeIf(::isValidThoughtSignature)
        if (!direct.isNullOrBlank()) return direct

        val toolCalls = message.optJSONArray("tool_calls") ?: return null
        for (i in 0 until toolCalls.length()) {
            val tc = toolCalls.optJSONObject(i) ?: continue
            val s = tc.optString("thoughtSignature")
                .ifBlank { tc.optString("thought_signature") }
            if (isValidThoughtSignature(s)) {
                return s
            }
        }
        return null
    }

    private fun hasFunctionResponsePart(parts: JSONArray): Boolean {
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.has("functionResponse")) return true
        }
        return false
    }

    private fun formatPriorHistoryText(message: JSONObject): String = buildString {
        append('[').append(message.optString("role")).append("] ")
        append(InlineGeneratedMediaStore.sanitizeMarkdownImagesForContext(providerMessageText(message.opt("content"))))
        val calls = message.optJSONArray("tool_calls")
        if (calls != null && calls.length() > 0) {
            val sanitizedCalls = JSONArray()
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                sanitizedCalls.put(
                    JSONObject(call.toString()).apply {
                        remove("thoughtSignature")
                        remove("thought_signature")
                    }
                )
            }
            append("\n工具调用记录：").append(sanitizedCalls)
        }
        if (message.optString("role") == "tool") {
            append("\n调用标识：").append(message.optString("tool_call_id"))
        }
    }

    private fun collectUserImageParts(content: Any?, target: MutableList<JSONObject>) {
        if (content !is JSONArray) return
        for (index in 0 until content.length()) {
            val item = content.optJSONObject(index) ?: continue
            if (item.optString("type") == "image_url") {
                convertImageBlock(item)?.let(target::add)
            }
        }
    }

    private fun isServerSideToolPart(part: JSONObject): Boolean =
        part.has("toolCall") ||
            part.has("tool_call") ||
            part.has("toolResponse") ||
            part.has("tool_response") ||
            part.has("executableCode") ||
            part.has("executable_code") ||
            part.has("codeExecutionResult") ||
            part.has("code_execution_result")

    @JvmOverloads
    @JvmName("convertAssistantContent")
    internal fun convertAssistantContent(
        message: JSONObject,
        sessionFallbackSig: String? = null,
        isOfficialGoogle: Boolean = false,
    ): JSONArray {
        // 同轮响应严格按原始 parts 原样回传（完整保真官方接口与中转网关的 toolCall/toolResponse/functionCall/每 part 签名与顺序）
        val preserved = GeminiEphemeralState.contentParts(message)
        if (preserved != null && preserved.length() > 0) {
            return JSONArray(preserved.toString())
        }

        val parts = JSONArray()
        val rawSig = extractThoughtSignature(message) ?: sessionFallbackSig?.takeIf(::isValidThoughtSignature)

        // 1. 还原历史思考块（思考块本身不带签名）
        val reasoning = message.optString("reasoning")
            .ifBlank { message.optString("reasoning_content") }
        if (reasoning.isNotBlank()) {
            parts.put(
                JSONObject()
                    .put("text", reasoning)
                    .put("thought", true)
            )
        }

        val toolCalls = message.optJSONArray("tool_calls")
        val hasToolCalls = toolCalls != null && toolCalls.length() > 0
        val rawText = providerMessageText(message.opt("content"))
            .takeIf { it.isNotBlank() && it != "null" }
        val textPart = rawText?.let { raw ->
            val text = InlineGeneratedMediaStore.sanitizeMarkdownImagesForContext(raw)
            JSONObject().put("text", text).also { obj ->
                if (!hasToolCalls && !rawSig.isNullOrBlank()) {
                    obj.put("thoughtSignature", rawSig)
                }
            }
        }

        // 官方接口无同轮原始 parts 时（如数据库恢复的历史回合），保持自然顺序 [thought, text, functionCall]；
        // 第三方代理网关保留 functionCall 置前锚点策略，避免干扰第三方网关的签名挂靠逻辑。
        if (isOfficialGoogle && textPart != null) {
            parts.put(textPart)
        }

        if (hasToolCalls) {
            var firstTcSig: String? = null
            for (index in 0 until toolCalls.length()) {
                val toolCall = toolCalls.optJSONObject(index) ?: continue
                val function = toolCall.optJSONObject("function") ?: continue
                val name = function.optString("name")
                if (name.isBlank()) continue
                val args = parseJsonObject(function.optString("arguments"))
                val fnCallObj = JSONObject().put("name", name).put("args", args)
                val partObj = JSONObject().put("functionCall", fnCallObj)

                val directTcSig = toolCall.optString("thoughtSignature")
                    .ifBlank { toolCall.optString("thought_signature") }
                    .takeIf(::isValidThoughtSignature)

                if (index == 0) {
                    val tcSig = directTcSig ?: rawSig
                    firstTcSig = tcSig
                    if (!tcSig.isNullOrBlank()) {
                        partObj.put("thoughtSignature", tcSig)
                    }
                } else if (isOfficialGoogle && !directTcSig.isNullOrBlank() && directTcSig != firstTcSig) {
                    partObj.put("thoughtSignature", directTcSig)
                }
                parts.put(partObj)
            }
        }

        if (!isOfficialGoogle && textPart != null) {
            parts.put(textPart)
        }

        return parts
    }

    private fun convertModelImagePart(image: AgentModelClient.ModelImage): JSONObject? {
        val url = image.reference
        if (!url.startsWith("data:", ignoreCase = true)) return null
        val commaIndex = url.indexOf(',')
        if (commaIndex == -1) return null
        val header = url.substring(0, commaIndex)
        val data = url.substring(commaIndex + 1)
        val mimeType = header.substringAfter("data:").substringBefore(";").ifBlank { image.mimeType }
        return JSONObject().put(
            "inlineData",
            JSONObject()
                .put("mimeType", mimeType)
                .put("data", data)
        )
    }

    private fun convertImageBlock(block: JSONObject): JSONObject? {
        val imageUrl = block.optJSONObject("image_url") ?: return null
        val url = imageUrl.optString("url")
        if (!url.startsWith("data:")) return null
        val commaIndex = url.indexOf(',')
        if (commaIndex == -1) return null
        val header = url.substring(0, commaIndex)
        val data = url.substring(commaIndex + 1)
        val mimeType = header.substringAfter("data:").substringBefore(";")
        return JSONObject().put(
            "inlineData",
            JSONObject()
                .put("mimeType", mimeType)
                .put("data", data)
        )
    }

    private fun convertTools(tools: JSONArray): JSONObject? {
        if (tools.length() == 0) return null
        val declarations = JSONArray()
        for (index in 0 until tools.length()) {
            val item = tools.optJSONObject(index) ?: continue
            val function = item.optJSONObject("function") ?: continue
            val name = function.optString("name")
            if (name.isBlank()) continue
            val rawParams = function.optJSONObject("parameters")
            val projected = rawParams?.let(GeminiToolSchema::project) ?: rawParams
            val sanitizedParams = projected?.let(::sanitizeGeminiParameters)
                ?: JSONObject().put("type", "object")
            declarations.put(
                JSONObject()
                    .put("name", name)
                    .put("description", function.optString("description"))
                    .put("parameters", sanitizedParams)
            )
        }
        if (declarations.length() == 0) return null
        return JSONObject().put("functionDeclarations", declarations)
    }

    private fun hasGoogleSearchTool(toolsArray: JSONArray): Boolean {
        for (i in 0 until toolsArray.length()) {
            val tool = toolsArray.optJSONObject(i) ?: continue
            if (tool.has("google_search") || tool.has("googleSearch")) return true
        }
        return false
    }

    private val ALLOWED_GEMINI_SCHEMA_KEYS = setOf(
        "type",
        "format",
        "title",
        "description",
        "nullable",
        "default",
        "items",
        "minItems",
        "maxItems",
        "enum",
        "properties",
        "propertyOrdering",
        "required",
        "minProperties",
        "maxProperties",
        "minimum",
        "maximum",
        "minLength",
        "maxLength",
        "pattern",
        "example",
        "anyOf",
        "oneOf",
        "allOf",
    )

    private fun sanitizeGeminiParameters(source: JSONObject): JSONObject {
        fun clean(obj: JSONObject): JSONObject {
            val result = JSONObject()
            val keys = obj.keys().asSequence().toList()
            for (key in keys) {
                if (key !in ALLOWED_GEMINI_SCHEMA_KEYS) continue
                val value = obj.opt(key) ?: continue
                when (key) {
                    "properties" -> if (value is JSONObject) {
                        val cleanedProps = JSONObject()
                        for (propKey in value.keys()) {
                            val propSchema = value.optJSONObject(propKey)
                            if (propSchema != null) {
                                cleanedProps.put(propKey, clean(propSchema))
                            }
                        }
                        result.put("properties", cleanedProps)
                    }
                    "items" -> when (value) {
                        is JSONObject -> result.put("items", clean(value))
                        is JSONArray -> {
                            val firstObj = value.optJSONObject(0)
                            if (firstObj != null) result.put("items", clean(firstObj))
                        }
                    }
                    "anyOf", "oneOf", "allOf" -> if (value is JSONArray) {
                        val cleanedList = JSONArray()
                        for (i in 0 until value.length()) {
                            val itemObj = value.optJSONObject(i)
                            if (itemObj != null) cleanedList.put(clean(itemObj))
                        }
                        if (cleanedList.length() > 0) {
                            result.put(key, cleanedList)
                        }
                    }
                    else -> result.put(key, value)
                }
            }
            return result
        }
        return clean(source)
    }

    private fun readStreamingAssistantMessage(
        stream: InputStream,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): JSONObject {
        val fullText = StringBuilder()
        val fullReasoning = StringBuilder()
        val rawParts = JSONArray()
        val toolCalls = JSONArray()
        val seenSuggestions = mutableSetOf<String>()
        val pendingSuggestions = JSONArray()
        val citationAnnotations = JSONArray()
        var turnThoughtSignature = ""
        var finishReason: String? = null
        var usage: AgentTokenUsage? = null

        var currentBlockKind: AssistantBlockKind? = null
        var blockIndex = 0

        fun closeCurrentBlock() {
            val kind = currentBlockKind ?: return
            val content = if (kind == AssistantBlockKind.THINKING) fullReasoning.toString() else fullText.toString()
            onEvent(ProviderEvent.BlockEnd(kind = kind, index = blockIndex, content = content))
            currentBlockKind = null
            blockIndex++
        }

        fun ensureBlock(kind: AssistantBlockKind) {
            if (currentBlockKind != kind) {
                closeCurrentBlock()
                currentBlockKind = kind
                onEvent(ProviderEvent.BlockStart(kind = kind, index = blockIndex))
            }
        }

        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
            while (true) {
                runController.throwIfCancelled()
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data.isBlank() || data == "[DONE]") continue

                val json = runCatching { JSONObject(data) }.getOrNull() ?: continue

                // Handle promptFeedback safety block
                val promptFeedback = json.optJSONObject("promptFeedback")
                if (promptFeedback != null) {
                    val blockReason = promptFeedback.optString("blockReason").ifBlank { promptFeedback.optString("block_reason") }
                    val candidates = json.optJSONArray("candidates")
                    if (blockReason.isNotBlank() && (candidates == null || candidates.length() == 0)) {
                        error("Gemini 内容安全拦截: $blockReason")
                    }
                }

                // Handle usage metadata
                val usageMetadata = json.optJSONObject("usageMetadata")
                if (usageMetadata != null) {
                    val promptTokens = usageMetadata.optInt("promptTokenCount", -1).takeIf { it >= 0 }
                    val candidatesTokens = usageMetadata.optInt("candidatesTokenCount", -1).takeIf { it >= 0 }
                    val thoughtsTokens = usageMetadata.optInt("thoughtsTokenCount", -1).takeIf { it >= 0 }
                    val cachedTokens = usageMetadata.optInt("cachedContentTokenCount", -1).takeIf { it >= 0 }
                    val totalTokens = usageMetadata.optInt("totalTokenCount", -1).takeIf { it >= 0 }
                        ?: promptTokens?.let { p -> (candidatesTokens ?: 0) + p }

                    usage = AgentTokenUsage(
                        contextTokens = totalTokens,
                        inputTokens = promptTokens,
                        outputTokens = candidatesTokens,
                        reasoningTokens = thoughtsTokens,
                        cachedTokens = cachedTokens,
                    )
                    onEvent(ProviderEvent.Usage(usage))
                }

                val candidates = json.optJSONArray("candidates") ?: continue
                if (candidates.length() == 0) continue
                val candidate = candidates.optJSONObject(0) ?: continue

                candidate.optString("finishReason").ifBlank { null }?.let { finishReason = it }
                val candidateSig = candidate.optString("thoughtSignature")
                    .ifBlank { candidate.optString("thought_signature") }
                if (isValidThoughtSignature(candidateSig)) {
                    turnThoughtSignature = candidateSig
                }

                val groundingMetadata = candidate.optJSONObject("groundingMetadata")
                    ?: candidate.optJSONObject("grounding_metadata")
                if (groundingMetadata != null) {
                    val searchEntryPoint = groundingMetadata.optJSONObject("searchEntryPoint")
                        ?: groundingMetadata.optJSONObject("search_entry_point")
                    val renderedContent = searchEntryPoint?.optString("renderedContent")?.ifBlank {
                        searchEntryPoint.optString("rendered_content")
                    }.orEmpty()

                    if (renderedContent.isNotBlank() && SearchSuggestionsPayload.isValidHtml(renderedContent)) {
                        if (seenSuggestions.add(renderedContent)) {
                            onEvent(ProviderEvent.SearchSuggestions(blockIndex, renderedContent))
                            pendingSuggestions.put(renderedContent)
                        }
                    }

                    val groundingChunks = groundingMetadata.optJSONArray("groundingChunks")
                        ?: groundingMetadata.optJSONArray("grounding_chunks")
                    val groundingSupports = groundingMetadata.optJSONArray("groundingSupports")
                        ?: groundingMetadata.optJSONArray("grounding_supports")

                    val chunkList = mutableListOf<Pair<String, String>>()
                    if (groundingChunks != null) {
                        for (i in 0 until groundingChunks.length()) {
                            val chunk = groundingChunks.optJSONObject(i) ?: continue
                            val web = chunk.optJSONObject("web")
                            val uri = web?.optString("uri").orEmpty()
                            val title = web?.optString("title").orEmpty()
                            chunkList.add(uri to title)
                        }
                    }

                    if (groundingSupports != null && groundingSupports.length() > 0) {
                        for (i in 0 until groundingSupports.length()) {
                            val support = groundingSupports.optJSONObject(i) ?: continue
                            val indices = support.optJSONArray("groundingChunkIndices")
                                ?: support.optJSONArray("grounding_chunk_indices")
                            val segment = support.optJSONObject("segment")
                            val start = segment?.optInt("startIndex", -1)?.takeIf { it >= 0 }
                                ?: segment?.optInt("start_index", -1)?.takeIf { it >= 0 }
                            val end = segment?.optInt("endIndex", -1)?.takeIf { it >= 0 }
                                ?: segment?.optInt("end_index", -1)?.takeIf { it >= 0 }
                            if (indices != null) {
                                for (j in 0 until indices.length()) {
                                    val idx = indices.optInt(j, -1)
                                    if (idx in chunkList.indices) {
                                        val (uri, title) = chunkList[idx]
                                        if (uri.isNotBlank()) {
                                            citationAnnotations.put(
                                                JSONObject()
                                                    .put("type", "url_citation")
                                                    .put("url", uri)
                                                    .put("title", title)
                                                    .apply {
                                                        if (start != null) put("start_index", start)
                                                        if (end != null) put("end_index", end)
                                                    }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        for ((uri, title) in chunkList) {
                            if (uri.isNotBlank()) {
                                citationAnnotations.put(
                                    JSONObject()
                                        .put("type", "url_citation")
                                        .put("url", uri)
                                        .put("title", title)
                                )
                            }
                        }
                    }
                }

                val contentObj = candidate.optJSONObject("content") ?: continue
                val parts = contentObj.optJSONArray("parts") ?: continue

                for (p in 0 until parts.length()) {
                    val part = parts.optJSONObject(p) ?: continue
                    val serverSideToolPart = isServerSideToolPart(part)
                    val partSig = part.optString("thoughtSignature")
                        .ifBlank { part.optString("thought_signature") }
                    if (isValidThoughtSignature(partSig) && !serverSideToolPart) {
                        turnThoughtSignature = partSig
                    }
                    val text = part.optString("text")
                    val isThought = part.optBoolean("thought", false)

                    if (text.isNotEmpty()) {
                        if (isThought) {
                            ensureBlock(AssistantBlockKind.THINKING)
                            fullReasoning.append(text)
                            onEvent(ProviderEvent.BlockDelta(kind = AssistantBlockKind.THINKING, index = blockIndex, delta = text))
                        } else {
                            ensureBlock(AssistantBlockKind.TEXT)
                            fullText.append(text)
                            onEvent(ProviderEvent.BlockDelta(kind = AssistantBlockKind.TEXT, index = blockIndex, delta = text))
                        }
                    }

                    var isVideoInlineData = false
                    val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                    if (inlineData != null) {
                        val mimeType = inlineData.optString("mimeType").ifBlank { inlineData.optString("mime_type") }
                        val imgData = inlineData.optString("data")
                        if (mimeType.isNotBlank() && imgData.isNotBlank()) {
                            val mediaUri = InlineGeneratedMediaStore.persistBase64(mimeType, imgData)
                            isVideoInlineData = InlineGeneratedMediaStore.isVideoMedia(mimeType, mediaUri)
                            val label = if (isVideoInlineData) "Generated Video" else "Generated Image"
                            val mediaMd = if (mediaUri != null) "\n\n![$label]($mediaUri)\n\n" else "\n\n[$label]\n\n"
                            ensureBlock(AssistantBlockKind.TEXT)
                            fullText.append(mediaMd)
                            onEvent(ProviderEvent.BlockDelta(kind = AssistantBlockKind.TEXT, index = blockIndex, delta = mediaMd))
                        } else {
                            isVideoInlineData = InlineGeneratedMediaStore.isVideoMedia(mimeType)
                        }
                    }

                    appendRawPart(rawParts, part, isVideoInlineData)

                    val functionCall = part.optJSONObject("functionCall")
                    if (functionCall != null) {
                        closeCurrentBlock()
                        val name = functionCall.optString("name")
                        val rawArgs = functionCall.opt("args")
                            ?: functionCall.opt("arguments")
                            ?: functionCall.opt("parameters")
                            ?: functionCall.opt("input")
                            ?: functionCall.opt("params")
                        val argsObj: JSONObject = when (rawArgs) {
                            is JSONObject -> rawArgs
                            is String -> runCatching { JSONObject(rawArgs) }.getOrElse {
                                val trimmed = rawArgs.trim()
                                if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                                    JSONObject()
                                } else if (trimmed.isNotBlank()) {
                                    JSONObject().put("query", trimmed.removeSurrounding("\""))
                                } else {
                                    JSONObject()
                                }
                            }
                            else -> JSONObject()
                        }
                        val ownPartSig = part.optString("thoughtSignature")
                            .ifBlank { part.optString("thought_signature") }
                        var thoughtSig = ownPartSig.ifBlank { turnThoughtSignature }
                        if (!isValidThoughtSignature(thoughtSig)) {
                            for (sp in 0 until parts.length()) {
                                val item = parts.optJSONObject(sp) ?: continue
                                if (isServerSideToolPart(item)) continue
                                val siblingSig = item.optString("thoughtSignature")
                                    .ifBlank { item.optString("thought_signature") }
                                if (isValidThoughtSignature(siblingSig)) {
                                    thoughtSig = siblingSig
                                    turnThoughtSignature = siblingSig
                                    break
                                }
                            }
                        }
                        val effectiveSig = thoughtSig.takeIf(::isValidThoughtSignature)
                        val serverCallId = functionCall.optString("id").trim()
                        val toolCallId = serverCallId.ifBlank { "call_${toolCalls.length()}_${System.currentTimeMillis()}" }
                        val toolCall = JSONObject()
                            .put("id", toolCallId)
                            .put("type", "function")
                            .put(
                                "function",
                                JSONObject()
                                    .put("name", name)
                                    .put("arguments", argsObj.toString())
                            ).also { obj ->
                                if (!effectiveSig.isNullOrBlank()) {
                                    obj.put("thoughtSignature", effectiveSig)
                                    obj.put("thought_signature", effectiveSig)
                                }
                            }
                        toolCalls.put(toolCall)
                        onEvent(ProviderEvent.BlockStart(kind = AssistantBlockKind.TOOL_CALL, index = blockIndex, blockId = toolCallId, name = name))
                        onEvent(ProviderEvent.BlockEnd(kind = AssistantBlockKind.TOOL_CALL, index = blockIndex, blockId = toolCallId, name = name, content = argsObj.toString()))
                        blockIndex++
                    }
                }
            }
        }

        closeCurrentBlock()

        val finalContent = if (citationAnnotations.length() > 0) {
            GeminiCitationFormatter.apply(fullText.toString(), citationAnnotations)
        } else {
            fullText.toString()
        }

        val normalizedFinishReason = when {
            toolCalls.length() > 0 && (finishReason == null || finishReason.equals("STOP", ignoreCase = true)) -> "tool_calls"
            finishReason.equals("MAX_TOKENS", ignoreCase = true) -> "length"
            finishReason.equals("SAFETY", ignoreCase = true) -> "content_filter"
            finishReason.equals("STOP", ignoreCase = true) -> "stop"
            else -> finishReason?.lowercase()
        }

        return JSONObject()
            .put("role", "assistant")
            .put("content", finalContent)
            .also { assistant ->
                if (rawParts.length() > 0) {
                    GeminiEphemeralState.attachContentParts(assistant, rawParts)
                }
                if (pendingSuggestions.length() > 0) {
                    GeminiEphemeralState.attachPendingSuggestions(assistant, pendingSuggestions)
                }
                if (fullReasoning.isNotEmpty()) {
                    assistant.put("reasoning", fullReasoning.toString())
                    assistant.put("reasoning_content", fullReasoning.toString())
                }
                if (isValidThoughtSignature(turnThoughtSignature)) {
                    assistant.put("thoughtSignature", turnThoughtSignature)
                    assistant.put("thought_signature", turnThoughtSignature)
                }
                if (toolCalls.length() > 0) {
                    assistant.put("tool_calls", toolCalls)
                }
                if (usage != null) {
                    assistant.put("usage", usage.toJson())
                }
                if (!normalizedFinishReason.isNullOrBlank()) {
                    assistant.put("finish_reason", normalizedFinishReason)
                }
            }
    }

    private fun isCoalescableTextPart(part: JSONObject): Boolean {
        if (!part.has("text") || part.opt("text") !is String) return false
        val keys = part.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key != "text" && key != "thought") return false
        }
        return true
    }

    private fun stripInvalidThoughtSignatures(part: JSONObject) {
        if (part.has("thoughtSignature") && !isValidThoughtSignature(part.optString("thoughtSignature"))) {
            part.remove("thoughtSignature")
        }
        if (part.has("thought_signature") && !isValidThoughtSignature(part.optString("thought_signature"))) {
            part.remove("thought_signature")
        }
    }

    private fun appendRawPart(rawParts: JSONArray, part: JSONObject, isVideoInlineData: Boolean) {
        if (part.has("inlineData") || part.has("inline_data")) {
            val stripped = JSONObject(part.toString()).apply {
                remove("inlineData")
                remove("inline_data")
                stripInvalidThoughtSignatures(this)
            }
            val hasRemainingSignature = stripped.optString("thoughtSignature").isNotBlank() ||
                stripped.optString("thought_signature").isNotBlank()
            val hasRemainingPayload = stripped.has("text") || stripped.has("functionCall") ||
                stripped.has("toolCall") || stripped.has("toolResponse")
            if (hasRemainingSignature || hasRemainingPayload) {
                if (!hasRemainingPayload) {
                    stripped.put("text", if (isVideoInlineData) "[Generated Video]" else "[Generated Image]")
                }
                rawParts.put(stripped)
            }
            return
        }

        if (isCoalescableTextPart(part)) {
            val text = part.optString("text")
            if (text.isEmpty()) return
            val isThought = part.optBoolean("thought", false)
            val prev = if (rawParts.length() > 0) rawParts.optJSONObject(rawParts.length() - 1) else null
            if (prev != null && isCoalescableTextPart(prev) && prev.optBoolean("thought", false) == isThought) {
                prev.put("text", prev.optString("text") + text)
            } else {
                rawParts.put(JSONObject(part.toString()))
            }
            return
        }

        val cloned = JSONObject(part.toString()).also(::stripInvalidThoughtSignatures)
        if (cloned.length() > 0) {
            rawParts.put(cloned)
        }
    }

    private fun AgentTokenUsage.toJson(): JSONObject =
        JSONObject().also { json ->
            contextTokens?.let { json.put("total_tokens", it) }
            inputTokens?.let { json.put("input_tokens", it) }
            outputTokens?.let { json.put("output_tokens", it) }
            reasoningTokens?.let { json.put("reasoning_tokens", it) }
            cachedTokens?.let { json.put("cached_tokens", it) }
        }

    private fun parseJsonObject(raw: String?): JSONObject =
        raw?.trim()?.takeIf { it.startsWith("{") }?.let {
            runCatching { JSONObject(it) }.getOrNull()
        } ?: JSONObject()

    private fun isModernGemini(model: String): Boolean =
        GeminiModelCapabilities.isModernGemini(GeminiModelCapabilities.normalize(model))

    private fun buildThinkingConfig(
        config: AgentModelClient.ModelConfig,
    ): JSONObject {
        val thinkingConfig = JSONObject()
        val normalizedModel = GeminiModelCapabilities.normalize(config.model)
        // 所有现代 Gemini 3.x / 4.x 模型（涵盖官方 v1beta 及第三方代理网关）
        // 均使用 thinkingLevel，且严格禁止传 thinkingBudget；传统的 Gemini 2.5 系列使用 thinkingBudget。
        val usesThinkingLevel = isModernGemini(normalizedModel)

        if (!config.thinkingEnabled || config.effectiveReasoningEffort == ReasoningEffort.OFF) {
            thinkingConfig.put("includeThoughts", false)
            if (!usesThinkingLevel) {
                thinkingConfig.put("thinkingBudget", 0)
            }
            return thinkingConfig
        }

        thinkingConfig.put("includeThoughts", true)
        if (usesThinkingLevel) {
            val effort = config.effectiveReasoningEffort
            val level = when (effort) {
                ReasoningEffort.MINIMAL,
                ReasoningEffort.LOW,
                ReasoningEffort.MEDIUM,
                ReasoningEffort.HIGH,
                ReasoningEffort.XHIGH -> effort.wireValue.uppercase()
                ReasoningEffort.MAX -> "HIGH"
                ReasoningEffort.DEFAULT, ReasoningEffort.OFF -> null
            }
            if (level != null) {
                thinkingConfig.put("thinkingLevel", level)
            }
        } else {
            // 精准对齐第三方网关及 Gemini 2.5 的 thinkingBudget 阈值：
            // b < 2000 -> Low (0.25)
            // 2000 <= b < 7000 -> Medium (0.50)
            // b >= 7000 -> High (1.00)
            val budget = when (config.effectiveReasoningEffort) {
                ReasoningEffort.OFF -> 0
                ReasoningEffort.MINIMAL, ReasoningEffort.LOW -> 1024
                ReasoningEffort.MEDIUM, ReasoningEffort.DEFAULT -> 4096
                ReasoningEffort.HIGH, ReasoningEffort.XHIGH, ReasoningEffort.MAX -> 16384
            }
            thinkingConfig.put("thinkingBudget", budget)
        }
        return thinkingConfig
    }
}
