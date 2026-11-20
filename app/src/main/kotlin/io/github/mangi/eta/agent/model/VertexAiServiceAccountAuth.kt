package io.github.mangi.eta.agent.model

import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Gemini Enterprise Agent Platform (Vertex AI) 服务账号认证与端点路由支持。
 *
 * 允许直接将 Google Cloud Service Account JSON 凭证填在 Provider 的 API Key 字段中（或从文件导入），
 * 运行时使用 Android/JDK 标准库零依赖签发 RS256 JWT，并向 oauth2.googleapis.com/token 换取
 * 1 小时有效期的 OAuth2 Bearer Token（带内存缓存与提前刷新缓冲）。
 */
internal object VertexAiServiceAccountAuth {
    private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()
    private const val DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"
    private const val REFRESH_BUFFER_MILLIS = 60_000L
    const val MAX_CREDENTIAL_POOL_SIZE = 32

    // 同时包含 cloud-platform（用于 aiplatform.googleapis.com 推理与 publisher 模型列表）
    // 与 generative-language.retriever（用于 generativelanguage.googleapis.com 模型元数据拉取）。
    val VERTEX_OAUTH_SCOPES = listOf(
        "https://www.googleapis.com/auth/cloud-platform",
        "https://www.googleapis.com/auth/generative-language.retriever",
    )

    data class ServiceAccountCredentials(
        val projectId: String,
        val clientEmail: String,
        val privateKeyPem: String,
        val privateKeyId: String? = null,
        val tokenUri: String = DEFAULT_TOKEN_URI,
        val defaultLocation: String = "global",
    )

    private data class CachedToken(
        val accessToken: String,
        val expiresAtMillis: Long,
    )

    private val tokenCache = ConcurrentHashMap<String, CachedToken>()

    /**
     * 判断传入的 apiKey 字符串是否为 JSON 对象或凭据池 JSON 数组形式的凭证。
     */
    fun looksLikeServiceAccountJson(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            return runCatching { JSONObject(trimmed) }.isSuccess
        }
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            return runCatching {
                val array = JSONArray(trimmed)
                for (i in 0 until array.length()) {
                    if (array.optJSONObject(i) != null) return@runCatching true
                }
                false
            }.getOrDefault(false)
        }
        return false
    }

    fun isServiceAccountJson(raw: String?): Boolean = looksLikeServiceAccountJson(raw)

    /**
     * 计算服务账号凭据的稳定去重指纹。
     */
    fun credentialFingerprint(credentials: ServiceAccountCredentials): String {
        val email = credentials.clientEmail.trim().lowercase()
        val keyId = credentials.privateKeyId?.trim().orEmpty()
        return if (keyId.isNotBlank()) {
            "$email|$keyId"
        } else {
            "$email|sha256:${sha256Hex("$email|${credentials.privateKeyPem.trim()}")}"
        }
    }

    internal fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 解析并校验 Service Account JSON 凭证（若为凭据池数组，返回首个凭据以保持向后兼容）。
     */
    fun parseServiceAccountJson(raw: String): ServiceAccountCredentials {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            return parseServiceAccountPool(trimmed).first().credentials
        }
        val json = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            error("无效的 JSON 服务账号凭证：${e.message ?: "JSON 解析失败"}")
        }
        return parseServiceAccountObject(json)
    }

    /**
     * 解析单个服务账号 JSON 对象或 JSON 数组形式的 Vertex Credential Pool，并按指纹去重与校验上限。
     */
    fun parseServiceAccountPool(raw: String): List<VertexCredentialEntry> {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) {
            error("服务账号 JSON 不能为空")
        }
        if (trimmed.startsWith("[")) {
            val array = try {
                JSONArray(trimmed)
            } catch (e: Exception) {
                error("无效的 JSON 服务账号凭证数组：${e.message ?: "JSON 解析失败"}")
            }
            if (array.length() == 0) {
                error("服务账号 JSON 数组不能为空")
            }
            val entries = mutableListOf<VertexCredentialEntry>()
            val seenFingerprints = LinkedHashSet<String>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i)
                    ?: error("服务账号 JSON 数组第 ${i + 1} 项不是有效的 JSON 对象")
                val entry = parseEntryFromObject(obj)
                if (seenFingerprints.add(entry.fingerprint)) {
                    entries.add(entry)
                }
            }
            if (entries.size > MAX_CREDENTIAL_POOL_SIZE) {
                error("Vertex AI 凭据池最多支持 $MAX_CREDENTIAL_POOL_SIZE 个服务账号凭据（当前 ${entries.size} 个）")
            }
            return entries
        }

        val obj = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            error("无效的 JSON 服务账号凭证：${e.message ?: "JSON 解析失败"}")
        }
        return listOf(parseEntryFromObject(obj))
    }

    /**
     * 序列化 Vertex Credential Pool：0 -> 空串；1 -> 单个原始 JSON 对象；2..32 -> JSON 数组。
     */
    fun serializeServiceAccountPool(entries: List<VertexCredentialEntry>): String {
        if (entries.isEmpty()) return ""
        if (entries.size == 1) return entries.single().rawJson
        require(entries.size <= MAX_CREDENTIAL_POOL_SIZE) {
            "Vertex AI 凭据池最多支持 $MAX_CREDENTIAL_POOL_SIZE 个服务账号凭据（当前 ${entries.size} 个）"
        }
        val array = JSONArray()
        for (entry in entries) {
            array.put(JSONObject(entry.rawJson))
        }
        return array.toString()
    }

    /**
     * 批量合并导入的原始服务账号 JSON 文本（支持单个对象与 JSON 数组），统计新增/重复/无效/超限数量。
     */
    fun mergeRawCredentials(
        existing: List<VertexCredentialEntry>,
        rawInputs: List<String>,
        maxPoolSize: Int = MAX_CREDENTIAL_POOL_SIZE,
    ): VertexCredentialMergeResult {
        val resultEntries = mutableListOf<VertexCredentialEntry>()
        val seenFingerprints = LinkedHashSet<String>()
        for (entry in existing) {
            if (resultEntries.size >= maxPoolSize) break
            if (seenFingerprints.add(entry.fingerprint)) {
                resultEntries.add(entry)
            }
        }

        var addedCount = 0
        var duplicateCount = 0
        var invalidCount = 0
        var cappedCount = 0

        fun addParsedObject(obj: JSONObject) {
            val entry = runCatching { parseEntryFromObject(obj) }.getOrNull()
            if (entry == null) {
                invalidCount += 1
                return
            }
            if (!seenFingerprints.add(entry.fingerprint)) {
                duplicateCount += 1
                return
            }
            if (resultEntries.size >= maxPoolSize) {
                seenFingerprints.remove(entry.fingerprint)
                cappedCount += 1
                return
            }
            resultEntries.add(entry)
            addedCount += 1
        }

        for (rawInput in rawInputs) {
            val trimmed = rawInput.trim()
            if (trimmed.isBlank()) {
                invalidCount += 1
                continue
            }
            if (trimmed.startsWith("[")) {
                val array = runCatching { JSONArray(trimmed) }.getOrNull()
                if (array == null || array.length() == 0) {
                    invalidCount += 1
                    continue
                }
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i)
                    if (obj == null) {
                        invalidCount += 1
                    } else {
                        addParsedObject(obj)
                    }
                }
            } else {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                if (obj == null) {
                    invalidCount += 1
                } else {
                    addParsedObject(obj)
                }
            }
        }

        return VertexCredentialMergeResult(
            entries = resultEntries,
            addedCount = addedCount,
            duplicateCount = duplicateCount,
            invalidCount = invalidCount,
            cappedCount = cappedCount,
        )
    }

    private fun parseEntryFromObject(json: JSONObject): VertexCredentialEntry {
        val credentials = parseServiceAccountObject(json)
        return VertexCredentialEntry(
            credentials = credentials,
            rawJson = json.toString(),
            fingerprint = credentialFingerprint(credentials),
        )
    }

    private fun parseServiceAccountObject(json: JSONObject): ServiceAccountCredentials {
        if (json.has("web") || json.has("installed")) {
            error("检测到 OAuth 客户端 JSON 而非服务账号（Service Account）密钥 JSON，请导入包含 private_key 与 client_email 的服务账号 JSON")
        }
        val projectId = json.optString("project_id").trim()
        val clientEmail = json.optString("client_email").trim()
        val privateKey = json.optString("private_key").trim()
        val privateKeyId = json.optString("private_key_id").trim().ifBlank { null }
        val tokenUri = json.optString("token_uri").trim().ifBlank { DEFAULT_TOKEN_URI }
        val location = json.optString("location")
            .ifBlank { json.optString("region") }
            .trim()
            .ifBlank { "global" }

        if (projectId.isBlank()) {
            error("服务账号 JSON 缺少 project_id 字段")
        }
        if (clientEmail.isBlank()) {
            error("服务账号 JSON 缺少 client_email 字段")
        }
        if (privateKey.isBlank() || !privateKey.contains("PRIVATE KEY")) {
            error("服务账号 JSON 缺少有效的 private_key (PEM) 字段")
        }

        return ServiceAccountCredentials(
            projectId = projectId,
            clientEmail = clientEmail,
            privateKeyPem = privateKey,
            privateKeyId = privateKeyId,
            tokenUri = tokenUri,
            defaultLocation = location,
        )
    }

    /**
     * 根据服务账号信息生成默认的 Vertex AI / Gemini Enterprise Base URL。
     */
    fun buildDefaultVertexBaseUrl(
        projectId: String,
        location: String = "global",
    ): String {
        val loc = location.trim().ifBlank { "global" }
        val host = vertexHostForLocation(loc)
        return "https://$host/v1/projects/${projectId.trim()}/locations/$loc"
    }

    fun vertexHostForLocation(location: String): String {
        val loc = location.trim().lowercase()
        return when {
            loc == "global" || loc == "us" -> "aiplatform.googleapis.com"
            loc == "eu" -> "aiplatform.eu.rep.googleapis.com"
            else -> "$loc-aiplatform.googleapis.com"
        }
    }

    /**
     * 从 Base URL 中提取用户指定的 location/region（若有），否则使用默认值。
     */
    fun resolveLocation(baseUrl: String, defaultLocation: String = "global"): String {
        val normalized = baseUrl.trim()
        Regex("""/locations/([^/?#]+)""", RegexOption.IGNORE_CASE)
            .find(normalized)
            ?.groupValues
            ?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        Regex("""^https?://([a-z0-9-]+)-aiplatform\.googleapis\.com""", RegexOption.IGNORE_CASE)
            .find(normalized)
            ?.groupValues
            ?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        if (normalized.contains("aiplatform.eu.rep.googleapis.com", ignoreCase = true)) {
            return "eu"
        }

        return defaultLocation.ifBlank { "global" }
    }

    /**
     * 从 Base URL 中提取用户显式指定的 projectId，否则回退到服务账号中的 project_id。
     */
    fun resolveProjectId(baseUrl: String, fallbackProjectId: String): String {
        Regex("""/projects/([^/?#]+)""", RegexOption.IGNORE_CASE)
            .find(baseUrl.trim())
            ?.groupValues
            ?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return fallbackProjectId
    }

    /**
     * 规范化 Vertex AI 的模型 ID（如去除 publishers/google/models/ 或 models/ 前缀）。
     */
    fun normalizeVertexModelId(model: String): String {
        val trimmed = model.trim()
            .removePrefix("models/")
            .replace(Regex("""^projects/[^/]+/locations/[^/]+/publishers/google/models/""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^publishers/google/models/""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^google/""", RegexOption.IGNORE_CASE), "")
        return trimmed.ifBlank { model.trim() }
    }

    private fun replaceUrlProjectId(url: String, projectId: String): String =
        Regex("""/projects/([^/?#]+)""", RegexOption.IGNORE_CASE)
            .replace(url) { "/projects/${Regex.escapeReplacement(projectId)}" }

    /**
     * 构造 Vertex AI / Gemini Enterprise 的 streamGenerateContent 完整 URL。
     */
    fun buildStreamGenerateContentUrl(
        baseUrl: String,
        model: String,
        credentials: ServiceAccountCredentials? = null,
    ): String {
        val canonicalModel = normalizeVertexModelId(model)
        val trimmedBase = baseUrl.trim().trimEnd('/')

        // 若用户在自定义 Base URL 中已经写到了 publishers/google/models
        if (trimmedBase.contains("/publishers/google/models", ignoreCase = true)) {
            val resolvedBase = if (credentials != null) {
                replaceUrlProjectId(trimmedBase, credentials.projectId)
            } else {
                trimmedBase
            }
            return "$resolvedBase/$canonicalModel:streamGenerateContent?alt=sse"
        }

        // 若用户在 Base URL 中已经包含 /projects/{project}/locations/{location}
        val projectInUrl = Regex("""/projects/([^/?#]+)/locations/([^/?#]+)""", RegexOption.IGNORE_CASE)
            .find(trimmedBase)
        if (projectInUrl != null) {
            val prefix = trimmedBase.substring(0, projectInUrl.range.last + 1)
            val resolvedPrefix = if (credentials != null) {
                replaceUrlProjectId(prefix, credentials.projectId)
            } else {
                prefix
            }
            return "$resolvedPrefix/publishers/google/models/$canonicalModel:streamGenerateContent?alt=sse"
        }

        // 使用当前活跃服务账号凭证的 project_id 与解析出的 location 组装标准 Vertex AI URL
        if (credentials != null) {
            val project = credentials.projectId
            val location = resolveLocation(trimmedBase, credentials.defaultLocation)
            // 如果用户填的是自定义反代域名（非 googleapis.com），保留用户的 scheme + host
            val isGoogleHost = trimmedBase.contains("googleapis.com", ignoreCase = true)
            val hostPrefix = if (isGoogleHost || trimmedBase.isBlank()) {
                "https://${vertexHostForLocation(location)}"
            } else {
                trimmedBase
            }
            val apiVersion = if (trimmedBase.endsWith("/v1beta1", ignoreCase = true)) "v1beta1" else "v1"
            val cleanHostPrefix = hostPrefix
                .removeSuffix("/v1")
                .removeSuffix("/v1beta")
                .removeSuffix("/v1beta1")
            return "$cleanHostPrefix/$apiVersion/projects/$project/locations/$location/publishers/google/models/$canonicalModel:streamGenerateContent?alt=sse"
        }

        // Express Key 或无 Project ID 的回退路径
        return "$trimmedBase/v1/publishers/google/models/$canonicalModel:streamGenerateContent?alt=sse"
    }

    /**
     * 签署 RS256 JWT（供单元测试及 OAuth2 令牌交换使用）。
     */
    internal fun createSignedJwt(
        credentials: ServiceAccountCredentials,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    ): String {
        val headerJson = JSONObject().apply {
            put("alg", "RS256")
            put("typ", "JWT")
            if (!credentials.privateKeyId.isNullOrBlank()) {
                put("kid", credentials.privateKeyId)
            }
        }
        val payloadJson = JSONObject().apply {
            put("iss", credentials.clientEmail)
            put("sub", credentials.clientEmail)
            put("aud", credentials.tokenUri)
            put("iat", nowEpochSeconds)
            put("exp", nowEpochSeconds + 3600L)
            put("scope", VERTEX_OAUTH_SCOPES.joinToString(" "))
        }

        val encoder = Base64.getUrlEncoder().withoutPadding()
        val headerB64 = encoder.encodeToString(headerJson.toString().toByteArray(Charsets.UTF_8))
        val payloadB64 = encoder.encodeToString(payloadJson.toString().toByteArray(Charsets.UTF_8))
        val signingInput = "$headerB64.$payloadB64"

        val privateKey = parsePkcs8PrivateKey(credentials.privateKeyPem)
        val signatureBytes = Signature.getInstance("SHA256withRSA").run {
            initSign(privateKey)
            update(signingInput.toByteArray(Charsets.UTF_8))
            sign()
        }
        val signatureB64 = encoder.encodeToString(signatureBytes)
        return "$signingInput.$signatureB64"
    }

    private fun parsePkcs8PrivateKey(pem: String) =
        runCatching {
            val normalizedPem = pem
                .replace("\\n", "\n")
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace(Regex("\\s+"), "")
            val keyBytes = Base64.getDecoder().decode(normalizedPem)
            val keySpec = PKCS8EncodedKeySpec(keyBytes)
            KeyFactory.getInstance("RSA").generatePrivate(keySpec)
        }.getOrElse { e ->
            error("解析服务账号 RSA 私钥失败：${e.message ?: e.javaClass.simpleName}")
        }

    /**
     * 获取有效的 OAuth2 Access Token（命中缓存且距过期 >60s 时直接返回）。
     */
    fun getAccessToken(
        credentials: ServiceAccountCredentials,
        nowMillis: Long = System.currentTimeMillis(),
    ): String {
        val cacheKey = "${credentialFingerprint(credentials)}|${credentials.tokenUri}"
        val cached = tokenCache[cacheKey]
        if (cached != null && nowMillis < cached.expiresAtMillis - REFRESH_BUFFER_MILLIS) {
            return cached.accessToken
        }

        val assertion = createSignedJwt(credentials, nowMillis / 1000L)
        val formBody = buildString {
            append("grant_type=")
            append(URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", "UTF-8"))
            append("&assertion=")
            append(URLEncoder.encode(assertion, "UTF-8"))
        }

        val request = Request.Builder()
            .url(credentials.tokenUri)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .post(formBody.toRequestBody(FORM_MEDIA_TYPE))
            .build()

        AgentHttpClient.client.newCall(request).execute().use { response ->
            val bodyStr = response.body.string()
            if (!response.isSuccessful) {
                error("Vertex AI 服务账号换取访问令牌失败 (HTTP ${response.code}): ${bodyStr.take(400)}")
            }
            val tokenJson = runCatching { JSONObject(bodyStr) }.getOrNull()
                ?: error("Vertex AI 令牌响应不是合法 JSON")
            val accessToken = tokenJson.optString("access_token").trim()
            if (accessToken.isBlank()) {
                error("Vertex AI 令牌响应缺少 access_token 字段")
            }
            val expiresInSeconds = tokenJson.optLong("expires_in", 3600L).coerceAtLeast(60L)
            tokenCache[cacheKey] = CachedToken(
                accessToken = accessToken,
                expiresAtMillis = nowMillis + expiresInSeconds * 1000L,
            )
            return accessToken
        }
    }

    internal fun clearCacheForTests() {
        tokenCache.clear()
    }
}
