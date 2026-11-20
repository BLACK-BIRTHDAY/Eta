package io.github.mangi.eta.agent.model

import java.util.concurrent.ConcurrentHashMap

/**
 * Vertex AI 服务账号凭据池的进程内 3x HTTP 429 轮换管理器。
 *
 * 仅在主进程内存中按端点保存当前活跃凭据指纹，绝不持久化到数据库或配置文件；
 * 每次请求内连续 3 次 HTTP 429 才触发切换，切换后立即清零退避延迟并尝试下一凭据。
 */
internal object VertexCredentialRotation {
    const val MAX_CONSECUTIVE_429_PER_CREDENTIAL = 3
    internal const val BASE_RETRY_DELAY_MS = 2_000L

    private val activeFingerprintByPoolKey = ConcurrentHashMap<String, String>()

    fun poolKey(providerId: String, pool: List<VertexCredentialEntry>): String {
        val trimmedId = providerId.trim()
        if (trimmedId.isNotEmpty()) {
            return "provider:$trimmedId"
        }
        val poolDigest = VertexAiServiceAccountAuth.sha256Hex(
            pool.joinToString(",") { it.fingerprint }
        )
        return "pool:$poolDigest"
    }

    fun resolveActiveEntry(
        poolKey: String,
        pool: List<VertexCredentialEntry>,
    ): VertexCredentialEntry {
        require(pool.isNotEmpty()) { "Vertex AI 凭据池不能为空" }
        val activeFp = activeFingerprintByPoolKey[poolKey]
        return pool.firstOrNull { it.fingerprint == activeFp } ?: pool.first()
    }

    fun resolveActiveFingerprint(
        poolKey: String,
        pool: List<VertexCredentialEntry>,
    ): String {
        if (pool.isEmpty()) return ""
        return resolveActiveEntry(poolKey, pool).fingerprint
    }

    fun setActiveCredential(providerId: String, fingerprint: String) {
        val trimmedId = providerId.trim()
        val trimmedFp = fingerprint.trim()
        if (trimmedId.isNotEmpty() && trimmedFp.isNotEmpty()) {
            activeFingerprintByPoolKey["provider:$trimmedId"] = trimmedFp
        }
    }

    fun reconcilePool(providerId: String, pool: List<VertexCredentialEntry>) {
        val trimmedId = providerId.trim()
        if (trimmedId.isEmpty()) return
        val key = "provider:$trimmedId"
        if (pool.size <= 1) {
            activeFingerprintByPoolKey.remove(key)
            return
        }
        activeFingerprintByPoolKey.compute(key) { _, current ->
            if (current != null && pool.any { it.fingerprint == current }) current else null
        }
    }

    fun advanceOnRateLimit(
        poolKey: String,
        pool: List<VertexCredentialEntry>,
        failedFingerprint: String,
    ): VertexCredentialEntry {
        require(pool.isNotEmpty()) { "Vertex AI 凭据池不能为空" }
        val nextFingerprint = activeFingerprintByPoolKey.compute(poolKey) { _, current ->
            if (current != null && current != failedFingerprint && pool.any { it.fingerprint == current }) {
                current
            } else {
                val failedIdx = pool.indexOfFirst { it.fingerprint == failedFingerprint }
                    .let { if (it >= 0) it else 0 }
                pool[(failedIdx + 1) % pool.size].fingerprint
            }
        }!!
        return pool.first { it.fingerprint == nextFingerprint }
    }

    internal fun findNextUntried(
        pool: List<VertexCredentialEntry>,
        current: VertexCredentialEntry,
        preferredNext: VertexCredentialEntry,
        triedFingerprints: Set<String>,
    ): VertexCredentialEntry? {
        if (preferredNext.fingerprint !in triedFingerprints) {
            return preferredNext
        }
        val startIdx = pool.indexOfFirst { it.fingerprint == current.fingerprint }.coerceAtLeast(0)
        for (offset in 1 until pool.size) {
            val candidate = pool[(startIdx + offset) % pool.size]
            if (candidate.fingerprint !in triedFingerprints) {
                return candidate
            }
        }
        return null
    }

    inline fun <T> executeWithRotation(
        poolKey: String,
        pool: List<VertexCredentialEntry>,
        crossinline checkCancelled: () -> Unit = {},
        crossinline waitDelay: (Long) -> Unit = {},
        crossinline exhaustedFailure: (poolSize: Int, lastFailure: Throwable?) -> Throwable,
        crossinline onRotated: (from: VertexCredentialEntry, to: VertexCredentialEntry, poolSize: Int) -> Unit = { _, _, _ -> },
        crossinline attempt: (VertexCredentialEntry) -> VertexRotationOutcome<T>,
    ): T {
        require(pool.isNotEmpty()) { "Vertex AI 凭据池不能为空" }
        if (pool.size == 1) {
            checkCancelled()
            return when (val outcome = attempt(pool[0])) {
                is VertexRotationOutcome.Success -> outcome.value
                is VertexRotationOutcome.RateLimited429 -> throw outcome.createFailure()
            }
        }

        val triedFingerprints = LinkedHashSet<String>(pool.size)
        var current: VertexCredentialEntry? = resolveActiveEntry(poolKey, pool)
        var lastFailureCreator: (() -> Throwable)? = null

        while (current != null && triedFingerprints.size < pool.size) {
            val entry = current
            triedFingerprints.add(entry.fingerprint)
            var consecutive429 = 0
            var nextEntry: VertexCredentialEntry? = null

            while (consecutive429 < MAX_CONSECUTIVE_429_PER_CREDENTIAL) {
                checkCancelled()
                when (val outcome = attempt(entry)) {
                    is VertexRotationOutcome.Success -> return outcome.value
                    is VertexRotationOutcome.RateLimited429 -> {
                        lastFailureCreator = outcome.createFailure
                        consecutive429 += 1
                        if (consecutive429 < MAX_CONSECUTIVE_429_PER_CREDENTIAL) {
                            val delayMs = BASE_RETRY_DELAY_MS shl (consecutive429 - 1)
                            waitDelay(delayMs)
                            checkCancelled()
                        } else {
                            val rotatedTo = advanceOnRateLimit(poolKey, pool, entry.fingerprint)
                            val candidate = findNextUntried(pool, entry, rotatedTo, triedFingerprints)
                            if (candidate != null) {
                                onRotated(entry, candidate, pool.size)
                            }
                            nextEntry = candidate
                            break
                        }
                    }
                }
            }
            current = nextEntry
        }

        throw exhaustedFailure(pool.size, lastFailureCreator?.invoke())
    }

    internal fun clearStateForTests() {
        activeFingerprintByPoolKey.clear()
    }
}
