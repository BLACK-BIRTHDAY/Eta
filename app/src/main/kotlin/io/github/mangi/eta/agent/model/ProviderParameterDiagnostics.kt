package io.github.mangi.eta.agent.model

import org.json.JSONObject

/** 有界的服务端参数诊断，不承载失败分类或重试策略。 */
internal object ProviderParameterDiagnostics {
    /** 只投影协议枚举和已知字段位置，服务端 message/description 可能回显请求内容。 */
    fun describe(error: JSONObject?): String? {
        if (error == null) return null
        val codes = listOf("status", "code", "type").map(error::optString)
            .filter { it in parameterErrorCodes }.distinct()
        val fields = linkedSetOf<String>()
        safeParameterPath(error.optString("param"))?.let(fields::add)
        val details = error.optJSONArray("details")
        for (index in 0 until (details?.length() ?: 0)) {
            val violations = details?.optJSONObject(index)?.optJSONArray("fieldViolations") ?: continue
            for (violation in 0 until violations.length()) {
                safeParameterPath(violations.optJSONObject(violation)?.optString("field").orEmpty())
                    ?.let(fields::add)
                if (fields.size >= 3) break
            }
            if (fields.size >= 3) break
        }
        return (codes.take(1) + fields.take(3).map { "字段 $it" }).joinToString("；").ifEmpty { null }
    }

    /** 用于 logcat 排查的单行脱敏摘要，绝不输出原始请求体、凭据或超长编码块。 */
    fun redactedErrorSummary(status: Int, body: String): String {
        val root = try {
            JSONObject(body)
        } catch (_: org.json.JSONException) {
            null
        }
        val error = root?.optJSONObject("error")
        val statusCode = listOf("status", "code", "type")
            .mapNotNull { key ->
                error?.optString(key)?.trim()?.takeIf { it.isNotEmpty() && it != status.toString() }
            }
            .distinct()
            .take(2)
            .joinToString("/")
        val params = describe(error)
        val rawMessage = error?.optString("message")?.trim().orEmpty()
            .ifBlank { root?.optString("message")?.trim().orEmpty() }
            .ifBlank {
                if (root == null) {
                    val trimmed = body.trim()
                    if (trimmed.isNotEmpty() && !trimmed.startsWith("<")) trimmed else ""
                } else {
                    ""
                }
            }
        val sanitizedMessage = sanitizeDiagnosticMessage(rawMessage)
        return buildList {
            add("Provider HTTP $status")
            if (statusCode.isNotEmpty()) add("error=$statusCode")
            if (!params.isNullOrBlank() && params != statusCode) add("params=[$params]")
            if (sanitizedMessage.isNotEmpty()) add("msg=$sanitizedMessage")
        }.joinToString(" ")
    }

    private fun sanitizeDiagnosticMessage(raw: String): String {
        if (raw.isBlank()) return ""
        val bounded = if (raw.length > MAX_RAW_MESSAGE_SCAN_CHARS) raw.take(MAX_RAW_MESSAGE_SCAN_CHARS) else raw
        val collapsed = bounded.replace(whitespaceRegex, " ").trim()
        val redacted = collapsed
            .replace(authHeaderRegex, "$1 [REDACTED]")
            .replace(googleApiKeyRegex, "[REDACTED_KEY]")
            .replace(providerSecretPrefixRegex, "[REDACTED_KEY]")
            .replace(jwtRegex, "[REDACTED_TOKEN]")
            .replace(secretKeyValueRegex, "$1=[REDACTED]")
            .replace(dataUrlBase64Regex, "data:[REDACTED_BASE64]")
            .replace(longBase64Regex, "[REDACTED_BLOB]")
            .replace(highEntropyTokenRegex, "[REDACTED_TOKEN]")
        return if (redacted.length > MAX_DIAGNOSTIC_MESSAGE_CHARS) {
            redacted.take(MAX_DIAGNOSTIC_MESSAGE_CHARS) + "..."
        } else {
            redacted
        }
    }

    private fun safeParameterPath(raw: String): String? {
        if (raw.length > 192 || !parameterPath.matches(raw)) return null
        val segments = raw.split('.')
        if (segments.first().substringBefore('[') !in requestParameterRoots) return null
        return segments.joinToString(".") { segment ->
            if (segment.substringBefore('[') in publicParameterNames) segment else "<自定义字段>"
        }
    }

    private const val MAX_RAW_MESSAGE_SCAN_CHARS = 4_096
    private const val MAX_DIAGNOSTIC_MESSAGE_CHARS = 240
    private val whitespaceRegex = Regex("""\s+""")
    private val authHeaderRegex = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{6,}""")
    private val googleApiKeyRegex = Regex("""\bAIza[0-9A-Za-z_-]{16,}\b""")
    private val providerSecretPrefixRegex = Regex("""\b(?:sk-[A-Za-z0-9_-]{12,}|ya29\.[A-Za-z0-9._-]{12,}|ghp_[A-Za-z0-9]{12,}|xox[baprs]-[A-Za-z0-9-]{10,})\b""")
    private val jwtRegex = Regex("""\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}(?:\.[A-Za-z0-9_-]*)?\b""")
    private val secretKeyValueRegex = Regex("""(?i)\b(api[_-]?key|access[_-]?token|refresh[_-]?token|authorization|x-goog-api-key|key|token|secret|password)\s*[:=]\s*(?!Bearer\b|Basic\b|\[REDACTED)["']?[^\s"',;}{&]+["']?""")
    private val dataUrlBase64Regex = Regex("""(?i)data:[a-z0-9.+-]+/[a-z0-9.+-]+;base64,[A-Za-z0-9+/=]+""")
    private val longBase64Regex = Regex("""(?<![A-Za-z0-9._-])[A-Za-z0-9+/=]{48,}(?![A-Za-z0-9._-])""")
    private val highEntropyTokenRegex = Regex("""(?<![A-Za-z0-9._-])(?=[A-Za-z0-9_-]*[0-9])(?=[A-Za-z0-9_-]*[A-Z])(?=[A-Za-z0-9_-]*[a-z])[A-Za-z0-9_-]{40,}(?![A-Za-z0-9._-])""")

    private val parameterErrorCodes = setOf(
        "INVALID_ARGUMENT", "FAILED_PRECONDITION", "invalid_request", "invalid_argument",
        "invalid_request_error", "unsupported_parameter", "model_not_found",
    )
    private val requestParameterRoots = setOf(
        "model", "input", "system_instruction", "tools", "generation_config", "response_format",
        "stream", "store", "previous_interaction_id", "background", "safety_settings", "service_tier",
        "tool_config", "response_modalities",
        "contents", "systemInstruction", "toolConfig", "generationConfig", "safetySettings",
        "cachedContent", "responseModalities", "responseFormat",
    )
    private val publicParameterNames = requestParameterRoots + setOf(
        "content", "type", "role", "name", "description", "parameters", "properties", "items",
        "required", "additionalProperties", "oneOf", "anyOf", "allOf", "enum", "const", "format",
        "minimum", "maximum", "minItems", "maxItems", "minLength", "maxLength", "pattern",
        "thinking_level", "thinking_summaries", "tool_choice", "max_output_tokens", "temperature", "top_p",
        "text", "data", "uri", "mime_type", "schema", "arguments", "result", "call_id", "signature",
        "parts", "functionCall", "functionResponse", "toolCall", "toolResponse",
        "thoughtSignature", "thought_signature", "thinkingConfig", "thinkingLevel", "thinkingBudget",
        "includeThoughts", "functionCallingConfig", "functionDeclarations", "mode",
        "includeServerSideToolInvocations", "include_server_side_tool_invocations",
        "imageConfig", "aspectRatio", "outputMimeType", "inlineData", "mimeType", "videoConfig",
    )
    private val parameterPath = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\[[0-9]{1,6}])?(?:\\.[A-Za-z_][A-Za-z0-9_]*(?:\\[[0-9]{1,6}])?)*")
}
