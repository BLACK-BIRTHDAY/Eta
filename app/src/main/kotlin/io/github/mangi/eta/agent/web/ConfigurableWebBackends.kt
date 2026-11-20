package io.github.mangi.eta.agent.web

import io.github.mangi.eta.agent.model.ProviderUrls
import io.github.mangi.eta.agent.model.VertexAiServiceAccountAuth
import io.github.mangi.eta.agent.model.VertexCredentialRotation
import io.github.mangi.eta.agent.model.VertexRotationOutcome
import io.github.mangi.eta.data.model.CustomWebFetchConfig
import io.github.mangi.eta.data.model.CustomWebSearchConfig
import io.github.mangi.eta.data.model.DeepSeekWebConfig
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.WebHttpMethod
import io.github.mangi.eta.data.model.WebToolBackend
import io.github.mangi.eta.data.provider.GeminiModelCapabilities
import java.net.URLEncoder
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal data class WebToolsRuntimeConfig(
    val searchBackend: WebToolBackend = WebToolBackend.BUILTIN,
    val fetchBackend: WebToolBackend = WebToolBackend.BUILTIN,
    val geminiBaseUrl: String = "",
    val geminiApiKey: String = "",
    val geminiModel: String = "gemini-3.8-flash",
    val geminiAutoGrounding: Boolean = false,
    val geminiProviderId: String = "",
    val deepSeekBaseUrl: String = DeepSeekWebConfig.DEFAULT_BASE_URL,
    val deepSeekApiKey: String = "",
    val customSearch: CustomWebSearchConfig = CustomWebSearchConfig(),
    val customSearchApiKey: String = "",
    val customFetch: CustomWebFetchConfig = CustomWebFetchConfig(),
    val customFetchApiKey: String = "",
)

internal data class RemoteFetchedDocument(
    val provider: String,
    val document: WebPageDocument,
    val status: Int,
    val charset: String,
    val decodingLossy: Boolean,
)

internal object ConfigurableWebBackends {
    private const val DEEPSEEK_MAX_QUERY_CHARS = 128
    private const val MAX_TITLE_CHARS = 512
    private const val MAX_SNIPPET_CHARS = 600
    private const val MAX_SUMMARY_CHARS = 1_200
    private const val MAX_RESULT_CHARS = 24_000
    private const val MAX_SCAN_ITEMS = 100

    fun searchGemini(
        transport: WebHttpTransport,
        baseUrl: String,
        apiKey: String,
        model: String,
        query: String,
        maxResults: Int,
        ensureActive: () -> Unit,
        providerId: String = "",
        waitDelay: (Long) -> Unit = { sleepInterruptibly(it, ensureActive) },
    ): SearchPage {
        validateLimit(maxResults)
        val trimmedQuery = validateQuery(query)
        val key = apiKey.trim()
        if (key.isEmpty()) {
            throw WebSearchException("SEARCH_AUTH_REQUIRED", "Google Gemini 搜索未配置 API Key，请在 Google Gemini 提供商中配置")
        }
        val effectiveBaseUrl = baseUrl.trim().ifEmpty { GeminiProviderSetting.DEFAULT_BASE_URL }
        val effectiveModel = model.trim().ifEmpty { "gemini-3.8-flash" }
        val isServiceAccount = VertexAiServiceAccountAuth.looksLikeServiceAccountJson(key)
        val isVertex = isServiceAccount || ProviderUrls.isVertexAiEndpoint(effectiveBaseUrl)
        val isModern = GeminiModelCapabilities.isModernGemini(VertexAiServiceAccountAuth.normalizeVertexModelId(effectiveModel))
        val thinkingConfig = JSONObject()
            .put("includeThoughts", false)
            .apply {
                if (!isModern) {
                    put("thinkingBudget", 0)
                }
            }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", trimmedQuery)))))
            .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            .put("generationConfig", JSONObject().put("thinkingConfig", thinkingConfig))
            .toString()
            .toByteArray(Charsets.UTF_8)

        if (isServiceAccount) {
            val pool = VertexAiServiceAccountAuth.parseServiceAccountPool(key)
            val poolKey = VertexCredentialRotation.poolKey(providerId, pool)
            return VertexCredentialRotation.executeWithRotation(
                poolKey = poolKey,
                pool = pool,
                checkCancelled = ensureActive,
                waitDelay = waitDelay,
                exhaustedFailure = { size, _ ->
                    WebRequestException(
                        "SEARCH_RATE_LIMITED",
                        "Google Gemini 搜索所有 $size 个服务账号凭据均连续触发限流（HTTP 429），请稍后重试",
                        429,
                    )
                },
            ) { activeEntry ->
                val endpoint = VertexAiServiceAccountAuth.buildStreamGenerateContentUrl(
                    baseUrl = effectiveBaseUrl,
                    model = effectiveModel,
                    credentials = activeEntry.credentials,
                )
                val token = VertexAiServiceAccountAuth.getAccessToken(activeEntry.credentials)
                val headers = mapOf(
                    "Accept" to "text/event-stream",
                    "Authorization" to "Bearer $token",
                    "x-goog-user-project" to activeEntry.credentials.projectId,
                )
                val response = transport.request(
                    rawUrl = endpoint,
                    method = "POST",
                    headers = headers,
                    body = body,
                    contentType = "application/json; charset=utf-8",
                )
                if (response.status == 429) {
                    VertexRotationOutcome.RateLimited429 {
                        WebRequestException("SEARCH_RATE_LIMITED", "Google Gemini 搜索请求触发限流，请稍后重试（HTTP 429）", 429)
                    }
                } else {
                    VertexRotationOutcome.Success(
                        decodeGeminiSearchPage(
                            endpoint = endpoint,
                            response = response,
                            trimmedQuery = trimmedQuery,
                            maxResults = maxResults,
                            ensureActive = ensureActive,
                        ),
                    )
                }
            }
        }

        val endpoint = if (isVertex) {
            VertexAiServiceAccountAuth.buildStreamGenerateContentUrl(
                baseUrl = effectiveBaseUrl,
                model = effectiveModel,
                credentials = null,
            )
        } else {
            ProviderUrls.geminiStreamGenerateContentUrl(effectiveBaseUrl, effectiveModel)
        }
        val headers = mutableMapOf(
            "Accept" to "text/event-stream",
            "x-goog-api-key" to key,
        )
        if (!endpoint.contains("generativelanguage.googleapis.com", ignoreCase = true)) {
            headers["Authorization"] = "Bearer $key"
        }
        val response = transport.request(
            rawUrl = endpoint,
            method = "POST",
            headers = headers,
            body = body,
            contentType = "application/json; charset=utf-8",
        )
        return decodeGeminiSearchPage(
            endpoint = endpoint,
            response = response,
            trimmedQuery = trimmedQuery,
            maxResults = maxResults,
            ensureActive = ensureActive,
        )
    }

    private fun decodeGeminiSearchPage(
        endpoint: String,
        response: WebHttpResponse,
        trimmedQuery: String,
        maxResults: Int,
        ensureActive: () -> Unit,
    ): SearchPage {
        requireSearchApiSuccess(response, "Google Gemini")
        if (response.truncated) {
            throw WebRequestException("SEARCH_RESPONSE_TOO_LARGE", "搜索响应超过大小限制，请缩小查询范围")
        }
        val decoded = WebResponseDecoder.decode(response)
        if (decoded.lossy) {
            throw WebRequestException("SEARCH_ENCODING_ERROR", "搜索响应包含无法可靠解码的内容")
        }
        return parseGeminiSearchResults(
            endpoint = endpoint,
            rawText = decoded.text,
            trimmedQuery = trimmedQuery,
            maxResults = maxResults,
            ensureActive = ensureActive,
        )
    }

    private fun sleepInterruptibly(delayMs: Long, ensureActive: () -> Unit) {
        if (delayMs <= 0L) {
            ensureActive()
            return
        }
        var remaining = delayMs
        while (remaining > 0L) {
            ensureActive()
            val slice = minOf(remaining, 100L)
            try {
                Thread.sleep(slice)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                ensureActive()
                throw WebRequestException("WEB_CANCELLED", "网页请求已取消")
            }
            remaining -= slice
        }
        ensureActive()
    }

    fun searchDeepSeek(
        transport: WebHttpTransport,
        baseUrl: String,
        apiKey: String,
        query: String,
        maxResults: Int,
        ensureActive: () -> Unit,
    ): SearchPage {
        validateLimit(maxResults)
        val trimmedQuery = validateQuery(query)
        val key = apiKey.trim()
        if (key.isEmpty()) {
            throw WebSearchException("SEARCH_AUTH_REQUIRED", "DeepSeek 搜索未配置 API Key，请在网页搜索与读取设置或 DeepSeek 提供商中配置")
        }
        val endpoint = deepSeekEndpoint(baseUrl, "search")
        val reasons = linkedSetOf<String>()
        val effectiveQuery = if (trimmedQuery.length > DEEPSEEK_MAX_QUERY_CHARS) {
            reasons += "query_truncated"
            takeCompleteCharacters(trimmedQuery, DEEPSEEK_MAX_QUERY_CHARS)
        } else {
            trimmedQuery
        }
        val body = JSONObject()
            .put("query", effectiveQuery)
            .put("count", maxResults)
            .put("need_content", false)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val response = transport.request(
            rawUrl = endpoint,
            method = "POST",
            headers = mapOf(
                "Authorization" to "Bearer $key",
                "Accept" to "application/json",
            ),
            body = body,
            contentType = "application/json; charset=utf-8",
        )
        requireSearchApiSuccess(response, "DeepSeek")
        if (response.truncated) {
            throw WebRequestException("SEARCH_RESPONSE_TOO_LARGE", "搜索响应超过大小限制，请缩小查询范围")
        }
        val decoded = WebResponseDecoder.decode(response)
        if (decoded.lossy) {
            throw WebRequestException("SEARCH_ENCODING_ERROR", "搜索响应包含无法可靠解码的内容")
        }
        val root = runCatching { JSONObject(decoded.text) }.getOrElse {
            throw WebSearchException("SEARCH_PARSE_FAILED", "DeepSeek 搜索返回了无效的 JSON 响应")
        }
        val array = root.optJSONArray("results")
            ?: throw WebSearchException("SEARCH_PARSE_FAILED", "DeepSeek 搜索响应缺少 results 字段")
        return parseJsonSearchResults(
            provider = "deepseek",
            searchUrl = endpoint,
            array = array,
            maxResults = maxResults,
            initialReasons = reasons,
            titleField = "title",
            urlField = "url",
            snippetField = "snippet",
            ensureActive = ensureActive,
        )
    }

    fun searchCustom(
        transport: WebHttpTransport,
        config: CustomWebSearchConfig,
        apiKey: String,
        query: String,
        maxResults: Int,
        ensureActive: () -> Unit,
    ): SearchPage {
        validateLimit(maxResults)
        val trimmedQuery = validateQuery(query)
        val rawUrlTemplate = config.url.trim()
        if (rawUrlTemplate.isEmpty()) {
            throw WebSearchException("SEARCH_CONFIG_INCOMPLETE", "自定义搜索未配置接口地址")
        }
        val targetUrl = buildCustomSearchUrl(rawUrlTemplate, config.method, trimmedQuery, maxResults)
        val headers = parseCustomHeaders(config.headersText, apiKey)
        val bodyBytes = if (config.method == WebHttpMethod.POST) {
            val template = config.bodyTemplate.trim().ifEmpty { CustomWebSearchConfig.DEFAULT_BODY_TEMPLATE }
            renderSearchBody(template, trimmedQuery, maxResults).toByteArray(Charsets.UTF_8)
        } else {
            null
        }
        val response = transport.request(
            rawUrl = targetUrl,
            method = config.method.name,
            headers = headers,
            body = bodyBytes,
            contentType = if (config.method == WebHttpMethod.POST) "application/json; charset=utf-8" else null,
        )
        requireSearchApiSuccess(response, "自定义")
        if (response.truncated) {
            throw WebRequestException("SEARCH_RESPONSE_TOO_LARGE", "搜索响应超过大小限制，请缩小查询范围")
        }
        val decoded = WebResponseDecoder.decode(response)
        if (decoded.lossy) {
            throw WebRequestException("SEARCH_ENCODING_ERROR", "搜索响应包含无法可靠解码的内容")
        }
        val parsedRoot = runCatching { JSONTokener(decoded.text).nextValue() }.getOrElse {
            throw WebSearchException("SEARCH_PARSE_FAILED", "自定义搜索接口未返回有效的 JSON")
        }
        val resultsNode = resolveJsonPath(parsedRoot, config.resultsPath.trim().ifEmpty { "results" })
        val array = resultsNode as? JSONArray
            ?: throw WebSearchException("SEARCH_PARSE_FAILED", "未在自定义搜索响应路径中找到结果数组")
        return parseJsonSearchResults(
            provider = "custom",
            searchUrl = response.finalUrl,
            array = array,
            maxResults = maxResults,
            initialReasons = emptySet(),
            titleField = config.titleField.trim().ifEmpty { "title" },
            urlField = config.urlField.trim().ifEmpty { "url" },
            snippetField = config.snippetField.trim().ifEmpty { "snippet" },
            ensureActive = ensureActive,
        )
    }

    fun fetchDeepSeek(
        transport: WebHttpTransport,
        baseUrl: String,
        apiKey: String,
        targetUrl: String,
        ensureActive: () -> Unit,
    ): RemoteFetchedDocument {
        val validatedUrl = WebHttpTransport.validateUrl(targetUrl).toString()
        val key = apiKey.trim()
        if (key.isEmpty()) {
            throw WebRequestException("WEB_AUTH_REQUIRED", "DeepSeek 网页读取未配置 API Key")
        }
        val endpoint = deepSeekEndpoint(baseUrl, "fetch")
        val body = JSONObject().put("url", validatedUrl).toString().toByteArray(Charsets.UTF_8)
        val response = transport.request(
            rawUrl = endpoint,
            method = "POST",
            headers = mapOf(
                "Authorization" to "Bearer $key",
                "Accept" to "application/json",
            ),
            body = body,
            contentType = "application/json; charset=utf-8",
        )
        requireFetchApiSuccess(response)
        val decoded = WebResponseDecoder.decode(response)
        ensureActive()
        val json = runCatching { JSONObject(decoded.text) }.getOrElse {
            throw WebPageContentException("WEB_PARSE_FAILED", "DeepSeek 读取返回了无效的 JSON")
        }
        val content = json.optString("content", "").trim()
        if (content.isEmpty()) {
            throw WebPageContentException("EMPTY_PAGE_CONTENT", "DeepSeek 未提取到可用的网页正文")
        }
        val rawTitle = json.optString("title", "").trim().takeIf { it.isNotEmpty() }
        val document = buildMarkdownDocument(
            content = content,
            rawTitle = rawTitle,
            finalUrl = validatedUrl,
            sourceTruncated = response.truncated,
            decodingLossy = decoded.lossy,
            ensureActive = ensureActive,
        )
        return RemoteFetchedDocument(
            provider = "deepseek",
            document = document,
            status = response.status,
            charset = decoded.charset,
            decodingLossy = decoded.lossy,
        )
    }

    fun fetchCustom(
        transport: WebHttpTransport,
        config: CustomWebFetchConfig,
        apiKey: String,
        targetUrl: String,
        ensureActive: () -> Unit,
    ): RemoteFetchedDocument {
        val validatedUrl = WebHttpTransport.validateUrl(targetUrl).toString()
        val rawUrlTemplate = config.url.trim()
        if (rawUrlTemplate.isEmpty()) {
            throw WebRequestException("WEB_CONFIG_INCOMPLETE", "自定义网页读取未配置接口地址")
        }
        val requestUrl = buildCustomFetchUrl(rawUrlTemplate, config.method, validatedUrl)
        val headers = parseCustomHeaders(config.headersText, apiKey)
        val bodyBytes = if (config.method == WebHttpMethod.POST) {
            val template = config.bodyTemplate.trim().ifEmpty { CustomWebFetchConfig.DEFAULT_BODY_TEMPLATE }
            renderFetchBody(template, validatedUrl).toByteArray(Charsets.UTF_8)
        } else {
            null
        }
        val response = transport.request(
            rawUrl = requestUrl,
            method = config.method.name,
            headers = headers,
            body = bodyBytes,
            contentType = if (config.method == WebHttpMethod.POST) "application/json; charset=utf-8" else null,
        )
        requireFetchApiSuccess(response)
        val decoded = WebResponseDecoder.decode(response)
        ensureActive()
        val mime = decoded.contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        val contentField = config.contentField.trim()
        val parsedJson = if (contentField.isNotEmpty() || mime.contains("json")) {
            runCatching { JSONTokener(decoded.text).nextValue() as? JSONObject }.getOrNull()
        } else {
            null
        }
        val document = if (parsedJson != null && contentField.isNotEmpty()) {
            val content = (resolveJsonPath(parsedJson, contentField) as? String)?.trim().orEmpty()
            if (content.isEmpty()) {
                throw WebPageContentException("EMPTY_PAGE_CONTENT", "自定义读取接口未返回有效正文")
            }
            val titleField = config.titleField.trim()
            val rawTitle = if (titleField.isNotEmpty()) {
                (resolveJsonPath(parsedJson, titleField) as? String)?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            buildMarkdownDocument(
                content = content,
                rawTitle = rawTitle,
                finalUrl = validatedUrl,
                sourceTruncated = response.truncated,
                decodingLossy = decoded.lossy,
                ensureActive = ensureActive,
            )
        } else {
            val extracted = WebPageContent.extract(
                text = decoded.text,
                contentType = decoded.contentType.ifBlank { "text/markdown" },
                finalUrl = validatedUrl,
                sourceTruncated = response.truncated,
                ensureActive = ensureActive,
            )
            if ( extracted.content.isBlank()) {
                throw WebPageContentException("EMPTY_PAGE_CONTENT", "自定义读取接口返回的正文为空")
            }
            if (decoded.lossy) {
                extracted.copy(
                    truncated = true,
                    truncationReasons = extracted.truncationReasons + "decoding_lossy",
                )
            } else {
                extracted
            }
        }
        return RemoteFetchedDocument(
            provider = "custom",
            document = document,
            status = response.status,
            charset = decoded.charset,
            decodingLossy = decoded.lossy,
        )
    }

    internal fun deepSeekEndpoint(rawBaseUrl: String, tool: String): String {
        val candidate = rawBaseUrl.trim().ifEmpty { DeepSeekWebConfig.DEFAULT_BASE_URL }.trimEnd('/')
        val validated = WebHttpTransport.validateUrl(candidate).toString().trimEnd('/')
        return when {
            validated.endsWith("/v1/tools/$tool") || validated.endsWith("/tools/$tool") -> validated
            validated.endsWith("/v1/tools") || validated.endsWith("/tools") -> "$validated/$tool"
            validated.endsWith("/v1") -> "$validated/tools/$tool"
            else -> "$validated/v1/tools/$tool"
        }
    }

    internal fun parseCustomHeaders(headersText: String, apiKey: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        headersText.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            val separator = line.indexOf(':')
            if (separator <= 0) {
                throw WebRequestException("INVALID_ARGUMENT", "自定义请求头格式应为 Header: Value")
            }
            val name = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            if (name.isEmpty()) {
                throw WebRequestException("INVALID_ARGUMENT", "自定义请求头名称不能为空")
            }
            result[name] = value
        }
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isNotEmpty() && result.keys.none { it.equals("Authorization", ignoreCase = true) }) {
            result["Authorization"] = "Bearer $trimmedKey"
        }
        return result
    }

    internal fun resolveJsonPath(root: Any?, path: String): Any? {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "$") return root
        var current: Any? = root
        val segments = trimmed.removePrefix("$.").split('.').filter { it.isNotEmpty() }
        for (segment in segments) {
            current = when (val node = current) {
                is JSONObject -> if (node.isNull(segment)) null else node.opt(segment)
                is JSONArray -> {
                    val index = segment.toIntOrNull() ?: return null
                    if (index !in 0 until node.length() || node.isNull(index)) null else node.opt(index)
                }
                else -> return null
            }
            if (current == null || current === JSONObject.NULL) return null
        }
        return current
    }

    internal fun parseGeminiSearchResults(
        endpoint: String,
        rawText: String,
        trimmedQuery: String,
        maxResults: Int,
        ensureActive: () -> Unit,
    ): SearchPage {
        val jsonObjects = mutableListOf<JSONObject>()
        val trimmed = rawText.trim()
        if (trimmed.startsWith("{")) {
            runCatching { JSONObject(trimmed) }.getOrNull()?.let { jsonObjects.add(it) }
        } else if (trimmed.startsWith("[")) {
            runCatching { JSONArray(trimmed) }.getOrNull()?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { jsonObjects.add(it) }
                }
            }
        }
        if (jsonObjects.isEmpty()) {
            trimmed.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.startsWith("data:")) {
                    val data = line.removePrefix("data:").trim()
                    if (data.isNotBlank() && data != "[DONE]") {
                        runCatching { JSONObject(data) }.getOrNull()?.let { jsonObjects.add(it) }
                    }
                }
            }
        }
        if (jsonObjects.isEmpty()) {
            throw WebSearchException("SEARCH_PARSE_FAILED", "Google Gemini 搜索返回了无效的响应")
        }

        for (json in jsonObjects) {
            val errorObj = json.optJSONObject("error")
            if (errorObj != null) {
                val msg = errorObj.optString("message").ifBlank { "Gemini 接口返回错误" }
                throw WebSearchException("SEARCH_API_ERROR", msg)
            }
            val promptFeedback = json.optJSONObject("promptFeedback")
            val blockReason = promptFeedback?.optString("blockReason")?.ifBlank { promptFeedback.optString("block_reason") }
            if (!blockReason.isNullOrBlank()) {
                throw WebSearchException("SEARCH_SAFETY_BLOCKED", "Gemini 内容安全拦截: $blockReason")
            }
        }

        val fullAnswer = StringBuilder()
        val chunks = mutableListOf<Pair<String, String>>()
        val chunkSupports = mutableMapOf<Int, MutableList<String>>()

        for (json in jsonObjects) {
            ensureActive()
            val candidates = json.optJSONArray("candidates") ?: continue
            for (c in 0 until candidates.length()) {
                val candidate = candidates.optJSONObject(c) ?: continue

                val contentObj = candidate.optJSONObject("content")
                val parts = contentObj?.optJSONArray("parts")
                if (parts != null) {
                    for (p in 0 until parts.length()) {
                        val part = parts.optJSONObject(p) ?: continue
                        val isThought = part.optBoolean("thought", false)
                        if (!isThought) {
                            val text = part.optString("text")
                            if (text.isNotEmpty()) {
                                fullAnswer.append(text)
                            }
                        }
                    }
                }

                val groundingMetadata = candidate.optJSONObject("groundingMetadata")
                    ?: candidate.optJSONObject("grounding_metadata")
                    ?: json.optJSONObject("groundingMetadata")
                    ?: json.optJSONObject("grounding_metadata")

                if (groundingMetadata != null) {
                    val groundingChunks = groundingMetadata.optJSONArray("groundingChunks")
                        ?: groundingMetadata.optJSONArray("grounding_chunks")
                    if (groundingChunks != null && groundingChunks.length() > 0) {
                        val currentOffset = chunks.size
                        for (i in 0 until groundingChunks.length()) {
                            val chunkObj = groundingChunks.optJSONObject(i) ?: continue
                            val web = chunkObj.optJSONObject("web")
                            val uri = web?.optString("uri").orEmpty().trim()
                            val title = web?.optString("title").orEmpty().trim()
                            chunks.add(uri to title)
                        }
                        val groundingSupports = groundingMetadata.optJSONArray("groundingSupports")
                            ?: groundingMetadata.optJSONArray("grounding_supports")
                        if (groundingSupports != null) {
                            for (i in 0 until groundingSupports.length()) {
                                val support = groundingSupports.optJSONObject(i) ?: continue
                                val segment = support.optJSONObject("segment")
                                val segmentText = segment?.optString("text")?.trim().orEmpty()
                                val indices = support.optJSONArray("groundingChunkIndices")
                                    ?: support.optJSONArray("grounding_chunk_indices")
                                if (indices != null && segmentText.isNotEmpty()) {
                                    for (j in 0 until indices.length()) {
                                        val chunkIndex = indices.optInt(j, -1)
                                        if (chunkIndex >= 0) {
                                            chunkSupports.getOrPut(currentOffset + chunkIndex) { mutableListOf() }.add(segmentText)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val reasons = linkedSetOf<String>()
        val results = mutableListOf<SearchResult>()
        val seen = hashSetOf<String>()
        var skipped = 0
        var chars = 0
        val trimmedAnswer = fullAnswer.toString().trim()

        for (chunkIndex in chunks.indices) {
            ensureActive()
            val (uri, chunkTitle) = chunks[chunkIndex]
            val validatedUrl = runCatching { WebHttpTransport.validateUrl(uri).toString() }.getOrNull()
            if (validatedUrl == null) {
                skipped++
                reasons += "invalid_result"
                continue
            }
            if (!seen.add(validatedUrl)) continue
            if (results.size >= maxResults) {
                reasons += "result_limit"
                continue
            }
            val rawTitle = chunkTitle.ifBlank { validatedUrl }
            val title = takeCompleteCharacters(rawTitle, MAX_TITLE_CHARS)
            val segments = chunkSupports[chunkIndex]?.distinct().orEmpty()
            val rawSnippet = if (segments.isNotEmpty()) segments.joinToString(" ") else trimmedAnswer
            val snippet = takeCompleteCharacters(rawSnippet.trim(), MAX_SNIPPET_CHARS)
            if (title.length != rawTitle.length || snippet.length != rawSnippet.trim().length) {
                reasons += "text_limit"
            }
            val summary = if (results.isEmpty() && trimmedAnswer.isNotBlank() && trimmedAnswer != snippet) {
                val s = takeCompleteCharacters(trimmedAnswer, MAX_SUMMARY_CHARS)
                if (s.length != trimmedAnswer.length) {
                    reasons += "text_limit"
                }
                s
            } else {
                null
            }
            val cost = title.length + snippet.length + (summary?.length ?: 0) + validatedUrl.length
            if (chars + cost > MAX_RESULT_CHARS) {
                reasons += "output_limit"
                continue
            }
            results += SearchResult(
                title = title,
                url = validatedUrl,
                snippet = snippet,
                summary = summary,
            )
            chars += cost
        }

        if (results.isEmpty() && trimmedAnswer.isNotBlank()) {
            val snippet = takeCompleteCharacters(trimmedAnswer, MAX_SNIPPET_CHARS)
            val summary = takeCompleteCharacters(trimmedAnswer, MAX_SUMMARY_CHARS)
            if (snippet.length != trimmedAnswer.length || summary.length != trimmedAnswer.length) {
                reasons += "text_limit"
            }
            val fallbackUrl = "https://www.google.com/search?q=" + URLEncoder.encode(trimmedQuery, "UTF-8")
            results += SearchResult(
                title = "Google Search",
                url = fallbackUrl,
                snippet = snippet,
                summary = summary,
            )
        }

        ensureActive()
        return SearchPage(
            provider = "gemini_grounding",
            searchUrl = endpoint,
            results = results,
            limited = reasons.isNotEmpty(),
            scope = "api",
            limitReasons = reasons.toList(),
            skippedResults = skipped,
        )
    }

    private fun parseJsonSearchResults(
        provider: String,
        searchUrl: String,
        array: JSONArray,
        maxResults: Int,
        initialReasons: Set<String>,
        titleField: String,
        urlField: String,
        snippetField: String,
        ensureActive: () -> Unit,
    ): SearchPage {
        val reasons = LinkedHashSet(initialReasons)
        if (array.length() > MAX_SCAN_ITEMS) reasons += "scan_limit"
        val results = mutableListOf<SearchResult>()
        val seen = hashSetOf<String>()
        var skipped = 0
        var chars = 0
        val scanCount = minOf(array.length(), MAX_SCAN_ITEMS)
        for (index in 0 until scanCount) {
            ensureActive()
            val item = array.optJSONObject(index)
            if (item == null) {
                skipped++
                reasons += "invalid_result"
                continue
            }
            val rawUrl = optStringByPath(item, urlField)
            val validatedUrl = rawUrl?.let { candidate ->
                runCatching { WebHttpTransport.validateUrl(candidate).toString() }.getOrNull()
            }
            val rawTitle = optStringByPath(item, titleField).orEmpty().trim()
            if (validatedUrl == null || rawTitle.isBlank()) {
                skipped++
                reasons += "invalid_result"
                continue
            }
            if (!seen.add(validatedUrl)) continue
            if (results.size >= maxResults) {
                reasons += "result_limit"
                continue
            }
            val rawSnippet = optStringByPath(item, snippetField)
                ?.takeIf { it.isNotBlank() }
                ?: optStringByPath(item, "summary")?.takeIf { it.isNotBlank() }
                ?: optStringByPath(item, "content")?.takeIf { it.isNotBlank() }
                ?: optStringByPath(item, "description").orEmpty()
            val rawSummary = optStringByPath(item, "summary")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != rawSnippet.trim() }
            val title = takeCompleteCharacters(rawTitle, MAX_TITLE_CHARS)
            val snippet = takeCompleteCharacters(rawSnippet.trim(), MAX_SNIPPET_CHARS)
            val summary = rawSummary?.let { takeCompleteCharacters(it, MAX_SUMMARY_CHARS) }
            if (title.length != rawTitle.length ||
                snippet.length != rawSnippet.trim().length ||
                (rawSummary != null && summary?.length != rawSummary.length)
            ) {
                reasons += "text_limit"
            }
            val siteName = optStringByPath(item, "site_name")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { takeCompleteCharacters(it, 120) }
            val date = optStringByPath(item, "date")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { takeCompleteCharacters(it, 64) }
            val authority = if (item.has("authority") && !item.isNull("authority")) {
                item.optInt("authority", -1).takeIf { it >= 0 }
            } else {
                null
            }
            val rerankScore = if (item.has("rerank_score") && !item.isNull("rerank_score")) {
                item.optDouble("rerank_score").takeIf { !it.isNaN() && !it.isInfinite() }
            } else {
                null
            }
            val cost = title.length + snippet.length + (summary?.length ?: 0) + validatedUrl.length
            if (chars + cost > MAX_RESULT_CHARS) {
                reasons += "output_limit"
                continue
            }
            results += SearchResult(
                title = title,
                url = validatedUrl,
                snippet = snippet,
                summary = summary,
                siteName = siteName,
                date = date,
                authority = authority,
                rerankScore = rerankScore,
            )
            chars += cost
        }
        ensureActive()
        return SearchPage(
            provider = provider,
            searchUrl = searchUrl,
            results = results,
            limited = reasons.isNotEmpty(),
            scope = "api",
            limitReasons = reasons.toList(),
            skippedResults = skipped,
        )
    }

    private fun buildMarkdownDocument(
        content: String,
        rawTitle: String?,
        finalUrl: String,
        sourceTruncated: Boolean,
        decodingLossy: Boolean,
        ensureActive: () -> Unit,
    ): WebPageDocument {
        val extracted = WebPageContent.extract(
            text = content,
            contentType = "text/markdown",
            finalUrl = finalUrl,
            sourceTruncated = sourceTruncated,
            ensureActive = ensureActive,
        )
        val title = rawTitle?.let { takeCompleteCharacters(it, WebPageContent.MAX_TITLE_CHARS) }
        val titleTruncated = rawTitle != null && title != null && title.length < rawTitle.length
        val reasons = if (decodingLossy) extracted.truncationReasons + "decoding_lossy" else extracted.truncationReasons
        return extracted.copy(
            title = title ?: extracted.title,
            titleTruncated = titleTruncated || extracted.titleTruncated,
            truncated = extracted.truncated || decodingLossy,
            truncationReasons = reasons,
        )
    }

    private fun buildCustomSearchUrl(
        template: String,
        method: WebHttpMethod,
        query: String,
        maxResults: Int,
    ): String {
        val encodedQuery = URLEncoder.encode(query, Charsets.UTF_8.name())
        val hasPlaceholder = "{{query}}" in template || "{{raw_query}}" in template || "{{count}}" in template
        val interpolated = template
            .replace("{{query}}", encodedQuery)
            .replace("{{raw_query}}", query)
            .replace("{{count}}", maxResults.toString())
        val base = WebHttpTransport.validateUrl(interpolated)
        return if (method == WebHttpMethod.GET && !hasPlaceholder && base.queryParameter("q") == null) {
            base.newBuilder().addQueryParameter("q", query).build().toString()
        } else {
            base.toString()
        }
    }

    private fun buildCustomFetchUrl(
        template: String,
        method: WebHttpMethod,
        targetUrl: String,
    ): String {
        val encodedUrl = URLEncoder.encode(targetUrl, Charsets.UTF_8.name())
        val hasPlaceholder = "{{url}}" in template || "{{raw_url}}" in template
        val interpolated = template
            .replace("{{url}}", encodedUrl)
            .replace("{{raw_url}}", targetUrl)
        val base = WebHttpTransport.validateUrl(interpolated)
        return if (method == WebHttpMethod.GET && !hasPlaceholder && base.queryParameter("url") == null) {
            base.newBuilder().addQueryParameter("url", targetUrl).build().toString()
        } else {
            base.toString()
        }
    }

    private fun renderSearchBody(template: String, query: String, maxResults: Int): String {
        val quotedQuery = JSONObject.quote(query)
        val escapedInner = quotedQuery.substring(1, quotedQuery.length - 1)
        return template
            .replace("{{query_json}}", quotedQuery)
            .replace("\"{{query}}\"", quotedQuery)
            .replace("{{query}}", escapedInner)
            .replace("{{count}}", maxResults.toString())
    }

    private fun renderFetchBody(template: String, targetUrl: String): String {
        val quotedUrl = JSONObject.quote(targetUrl)
        val escapedInner = quotedUrl.substring(1, quotedUrl.length - 1)
        return template
            .replace("{{url_json}}", quotedUrl)
            .replace("\"{{url}}\"", quotedUrl)
            .replace("{{url}}", escapedInner)
    }

    private fun optStringByPath(root: JSONObject, path: String): String? {
        val value = resolveJsonPath(root, path) ?: return null
        return when (value) {
            is String -> value
            else -> value.toString()
        }
    }

    private fun requireSearchApiSuccess(response: WebHttpResponse, providerLabel: String) {
        if (response.status in 200..299) return
        throw when (response.status) {
            400 -> WebRequestException("SEARCH_INVALID_REQUEST", "${providerLabel}搜索请求参数无效（HTTP 400）", 400)
            401 -> WebRequestException("SEARCH_AUTH_FAILED", "${providerLabel}搜索鉴权失败，请检查 API Key（HTTP 401）", 401)
            402 -> WebRequestException("SEARCH_INSUFFICIENT_BALANCE", "${providerLabel}账号余额不足（HTTP 402）", 402)
            403 -> WebRequestException("WEB_ACCESS_DENIED", "${providerLabel}搜索请求被拒绝（HTTP 403）", 403)
            408, 504 -> WebRequestException("WEB_TIMEOUT", "${providerLabel}搜索服务响应超时（HTTP ${response.status}）", response.status)
            429 -> WebRequestException("SEARCH_RATE_LIMITED", "${providerLabel}搜索请求触发限流，请稍后重试（HTTP 429）", 429)
            else -> WebRequestException("WEB_HTTP_ERROR", "${providerLabel}搜索请求失败（HTTP ${response.status}）", response.status)
        }
    }

    private fun requireFetchApiSuccess(response: WebHttpResponse) {
        if (response.status in 200..299) return
        throw when (response.status) {
            401, 403 -> WebRequestException("WEB_ACCESS_DENIED", "网页读取服务拒绝访问（HTTP ${response.status}）", response.status)
            402 -> WebRequestException("WEB_INSUFFICIENT_BALANCE", "网页读取服务账号余额不足（HTTP 402）", 402)
            404 -> WebRequestException("WEB_NOT_FOUND", "网页读取服务未能提取该网址的正文（HTTP 404）", 404)
            408, 504 -> WebRequestException("WEB_TIMEOUT", "网页读取服务超时（HTTP ${response.status}）", response.status)
            429 -> WebRequestException("WEB_RATE_LIMITED", "网页读取服务触发限流（HTTP 429）", 429)
            else -> WebRequestException("WEB_HTTP_ERROR", "网页读取服务请求失败（HTTP ${response.status}）", response.status)
        }
    }

    private fun validateQuery(query: String): String {
        if (query.isBlank() || query.length > PublicWebSearch.MAX_QUERY_CHARS || '\u0000' in query ||
            !Charsets.UTF_8.newEncoder().canEncode(query)
        ) {
            throw WebSearchException("INVALID_ARGUMENT", "query 必须为 1 到 2000 个字符的有效文本")
        }
        return query.trim()
    }

    private fun validateLimit(maxResults: Int) {
        if (maxResults !in 1..10) {
            throw WebSearchException("INVALID_ARGUMENT", "max_results 必须为 1 到 10")
        }
    }
}
