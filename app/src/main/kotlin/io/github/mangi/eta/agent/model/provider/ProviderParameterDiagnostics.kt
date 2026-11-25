package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.AgentAppContext
import io.github.mangi.eta.core.AppStrings
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** 有界的服务端参数诊断，不承载失败分类或重试策略。 */
internal object ProviderParameterDiagnostics {
    internal const val HTTP_4XX_LOG_FILE_NAME = "eta_http_4xx.log"
    private const val HTTP_4XX_LOG_MAX_BYTES = 32 * 1024
    private const val HTTP_4XX_LOG_KEEP_BYTES = 16 * 1024
    private val logFileLock = Any()

    /**
     * 兼容多种服务端错误体结构：
     * - 标准对象：`{"error": {...}}`
     * - Google 流式数组包装：`[{"error": {...}}]`
     * - 错误数组：`{"errors": [{...}]}`
     * - 顶层错误对象：`{"code": ..., "message": ...}`
     */
    fun extractErrorObject(body: String): JSONObject? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        return when (trimmed[0]) {
            '{' -> {
                val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
                root.optJSONObject("error")
                    ?: root.optJSONArray("errors")?.optJSONObject(0)
                    ?: root.takeIf(::looksLikeErrorObject)
            }
            '[' -> {
                val array = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
                val first = array.optJSONObject(0) ?: return null
                first.optJSONObject("error")
                    ?: first.optJSONArray("errors")?.optJSONObject(0)
                    ?: first.takeIf(::looksLikeErrorObject)
            }
            else -> null
        }
    }

    private fun looksLikeErrorObject(obj: JSONObject): Boolean =
        obj.has("code") || obj.has("status") || obj.has("type") || obj.has("message") || obj.has("details")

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
        val separator = AppStrings.get(R.string.provider_param_separator, "；")
        return (codes.take(1) + fields.take(3).map {
            AppStrings.get(R.string.provider_param_field, "字段 %1\$s", it)
        }).joinToString(separator).ifEmpty { null }
    }

    /** 用于 logcat 与应用私有滚动日志排查的单行脱敏摘要，绝不输出原始请求体、凭据或超长编码块。 */
    fun redactedErrorSummary(
        status: Int,
        body: String,
        diagnosticContext: String = "",
    ): String {
        val error = extractErrorObject(body)
        val root = if (error == null && body.trimStart().startsWith("{")) {
            runCatching { JSONObject(body) }.getOrNull()
        } else {
            null
        }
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
                val rawErr = root?.opt("error")
                if (rawErr is String) rawErr.trim() else ""
            }
            .ifBlank {
                val trimmed = body.trim()
                val isJson = trimmed.startsWith("{") || trimmed.startsWith("[")
                if (!isJson && trimmed.isNotEmpty() && !trimmed.startsWith("<")) trimmed else ""
            }
        val sanitizedContext = sanitizeDiagnosticMessage(diagnosticContext, MAX_DIAGNOSTIC_CONTEXT_CHARS)
        val sanitizedMessage = sanitizeDiagnosticMessage(rawMessage, MAX_DIAGNOSTIC_MESSAGE_CHARS)
        return buildList {
            add("Provider HTTP $status")
            if (sanitizedContext.isNotEmpty()) add("ctx=[$sanitizedContext]")
            if (statusCode.isNotEmpty()) add("error=$statusCode")
            if (!params.isNullOrBlank() && params != statusCode) add("params=[$params]")
            if (sanitizedMessage.isNotEmpty()) add("msg=$sanitizedMessage")
        }.joinToString(" ")
    }

    /** 追加时间戳脱敏摘要到应用私有滚动日志（上限 32 KiB，超限裁剪至最新约 16 KiB，按行边界切分）。 */
    fun appendHttp4xxLog(
        summary: String,
        filesDir: File? = AgentAppContext.resolve()?.filesDir,
        timestamp: String = Instant.now().toString(),
    ) {
        val dir = filesDir ?: return
        val sanitizedLine = summary.replace('\n', ' ').replace('\r', ' ').trim()
        if (sanitizedLine.isEmpty()) return
        val entryBytes = "$timestamp $sanitizedLine\n".toByteArray(Charsets.UTF_8)
        synchronized(logFileLock) {
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, HTTP_4XX_LOG_FILE_NAME)
            val currentSize = if (file.exists()) file.length() else 0L
            if (currentSize + entryBytes.size > HTTP_4XX_LOG_MAX_BYTES) {
                val existing = if (file.exists()) file.readBytes() else ByteArray(0)
                val combined = ByteArray(existing.size + entryBytes.size).also {
                    System.arraycopy(existing, 0, it, 0, existing.size)
                    System.arraycopy(entryBytes, 0, it, existing.size, entryBytes.size)
                }
                val start = (combined.size - HTTP_4XX_LOG_KEEP_BYTES).coerceAtLeast(0)
                val lineStart = if (start > 0) {
                    val nl = (start until combined.size).firstOrNull { combined[it] == '\n'.code.toByte() }
                    if (nl != null && nl + 1 < combined.size) nl + 1 else -1
                } else {
                    0
                }
                val tail = if (lineStart in 0 until combined.size) {
                    combined.copyOfRange(lineStart, combined.size)
                } else {
                    entryBytes
                }
                file.writeBytes(tail)
            } else {
                FileOutputStream(file, true).use { it.write(entryBytes) }
            }
        }
    }

    private fun sanitizeDiagnosticMessage(raw: String, maxChars: Int): String {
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
        return if (redacted.length > maxChars) {
            redacted.take(maxChars) + "..."
        } else {
            redacted
        }
    }

    private fun safeParameterPath(raw: String): String? {
        if (raw.length > 192 || !parameterPath.matches(raw)) return null
        val segments = raw.split('.')
        if (segments.first().substringBefore('[') !in requestParameterRoots) return null
        val customField = AppStrings.get(R.string.provider_param_custom_field, "<自定义字段>")
        return segments.joinToString(".") { segment ->
            if (segment.substringBefore('[') in publicParameterNames) segment else customField
        }
    }

    private const val MAX_RAW_MESSAGE_SCAN_CHARS = 4_096
    private const val MAX_DIAGNOSTIC_CONTEXT_CHARS = 240
    private const val MAX_DIAGNOSTIC_MESSAGE_CHARS = 400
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
        "bad_request", "BAD_REQUEST", "validation_error", "invalid_input", "invalid_parameter",
        "request_too_large", "payload_too_large",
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
