package io.github.mangi.eta.agent.model

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class VertexCredentialRotationTest {

    @Before
    fun setUp() {
        VertexCredentialRotation.clearStateForTests()
    }

    @After
    fun tearDown() {
        VertexCredentialRotation.clearStateForTests()
    }

    private fun entry(index: Int): VertexCredentialEntry {
        val creds = VertexAiServiceAccountAuth.ServiceAccountCredentials(
            projectId = "proj-$index",
            clientEmail = "sa$index@proj-$index.iam.gserviceaccount.com",
            privateKeyPem = "-----BEGIN PRIVATE KEY-----k$index-----END PRIVATE KEY-----",
            privateKeyId = "kid-$index",
        )
        return VertexCredentialEntry(
            credentials = creds,
            rawJson = """{"project_id":"proj-$index"}""",
            fingerprint = VertexAiServiceAccountAuth.credentialFingerprint(creds),
        )
    }

    @Test
    fun singleCredentialInvokesAttemptOnceAndThrows429Directly() {
        val pool = listOf(entry(1))
        val poolKey = VertexCredentialRotation.poolKey("prov-1", pool)
        val attempts = AtomicInteger(0)
        val delays = mutableListOf<Long>()

        try {
            VertexCredentialRotation.executeWithRotation<String>(
                poolKey = poolKey,
                pool = pool,
                waitDelay = { delays.add(it) },
                exhaustedFailure = { _, _ -> IllegalStateException("should not exhaust") },
            ) {
                attempts.incrementAndGet()
                VertexRotationOutcome.RateLimited429 { AgentModelFailure("HTTP_429", retryable = true, "429") }
            }
            fail("Expected 429 failure")
        } catch (expected: AgentModelFailure) {
            assertEquals("HTTP_429", expected.code)
            assertTrue(expected.retryable)
        }
        assertEquals(1, attempts.get())
        assertTrue(delays.isEmpty())
    }

    @Test
    fun rotatesAfterThreeConsecutive429sResetsBackoffAndPersistsActivePointerAcrossRequests() {
        val pool = listOf(entry(1), entry(2), entry(3))
        val poolKey = VertexCredentialRotation.poolKey("prov-rot", pool)
        val delays = mutableListOf<Long>()
        val rotations = mutableListOf<Pair<String, String>>()
        val attemptedProjects = mutableListOf<String>()
        val callCount = AtomicInteger(0)

        val result = VertexCredentialRotation.executeWithRotation(
            poolKey = poolKey,
            pool = pool,
            waitDelay = { delays.add(it) },
            exhaustedFailure = { size, _ -> IllegalStateException("exhausted $size") },
            onRotated = { from, to, _ -> rotations.add(from.credentials.projectId to to.credentials.projectId) },
        ) { active ->
            attemptedProjects.add(active.credentials.projectId)
            val n = callCount.incrementAndGet()
            if (n <= 3) {
                VertexRotationOutcome.RateLimited429 { RuntimeException("429 #$n") }
            } else {
                VertexRotationOutcome.Success("ok-${active.credentials.projectId}")
            }
        }

        assertEquals("ok-proj-2", result)
        assertEquals(listOf("proj-1", "proj-1", "proj-1", "proj-2"), attemptedProjects)
        // 仅在同凭据第 1->2 与 2->3 次重试之间退避；切到 proj-2 时立即发起请求（无额外延迟）
        assertEquals(listOf(2_000L, 4_000L), delays)
        assertEquals(listOf("proj-1" to "proj-2"), rotations)
        assertEquals("proj-2", VertexCredentialRotation.resolveActiveEntry(poolKey, pool).credentials.projectId)

        // 下一次请求应直接从内存活跃指针 proj-2 开始
        val nextProjects = mutableListOf<String>()
        val result2 = VertexCredentialRotation.executeWithRotation(
            poolKey = poolKey,
            pool = pool,
            exhaustedFailure = { _, _ -> IllegalStateException("exhausted") },
        ) { active ->
            nextProjects.add(active.credentials.projectId)
            VertexRotationOutcome.Success("ok")
        }
        assertEquals("ok", result2)
        assertEquals(listOf("proj-2"), nextProjects)
    }

    @Test
    fun two429sFollowedBySuccessDoesNotRotateAndResetsPerRequestCounter() {
        val pool = listOf(entry(1), entry(2))
        val poolKey = VertexCredentialRotation.poolKey("prov-reset", pool)
        val attempt = AtomicInteger(0)

        // 请求 1：2 次 429 后第 3 次成功 -> 仍在 proj-1
        val res1 = VertexCredentialRotation.executeWithRotation(
            poolKey = poolKey,
            pool = pool,
            exhaustedFailure = { _, _ -> IllegalStateException("exhausted") },
        ) { active ->
            if (attempt.incrementAndGet() <= 2) {
                VertexRotationOutcome.RateLimited429 { RuntimeException("429") }
            } else {
                VertexRotationOutcome.Success(active.credentials.projectId)
            }
        }
        assertEquals("proj-1", res1)
        assertEquals("proj-1", VertexCredentialRotation.resolveActiveEntry(poolKey, pool).credentials.projectId)

        // 请求 2：重新从 0 计数，再出现 2 次 429 后成功 -> 仍不切换
        attempt.set(0)
        val res2 = VertexCredentialRotation.executeWithRotation(
            poolKey = poolKey,
            pool = pool,
            exhaustedFailure = { _, _ -> IllegalStateException("exhausted") },
        ) { active ->
            if (attempt.incrementAndGet() <= 2) {
                VertexRotationOutcome.RateLimited429 { RuntimeException("429") }
            } else {
                VertexRotationOutcome.Success(active.credentials.projectId)
            }
        }
        assertEquals("proj-1", res2)
    }

    @Test
    fun fullPoolExhaustionTriesEachCredentialThreeTimesAndWrapsCircularly() {
        val pool = listOf(entry(1), entry(2), entry(3))
        val poolKey = VertexCredentialRotation.poolKey("prov-ex", pool)
        VertexCredentialRotation.setActiveCredential("prov-ex", pool[1].fingerprint) // 从 proj-2 开始

        val tried = mutableListOf<String>()
        val delays = mutableListOf<Long>()

        try {
            VertexCredentialRotation.executeWithRotation<String>(
                poolKey = poolKey,
                pool = pool,
                waitDelay = { delays.add(it) },
                exhaustedFailure = { size, last ->
                    IllegalStateException("all $size exhausted: ${last?.message}")
                },
            ) { active ->
                tried.add(active.credentials.projectId)
                VertexRotationOutcome.RateLimited429 { RuntimeException("429-${active.credentials.projectId}") }
            }
            fail("Expected exhaustion failure")
        } catch (expected: IllegalStateException) {
            assertEquals("all 3 exhausted: 429-proj-1", expected.message)
        }

        assertEquals(
            listOf(
                "proj-2", "proj-2", "proj-2",
                "proj-3", "proj-3", "proj-3",
                "proj-1", "proj-1", "proj-1",
            ),
            tried,
        )
        // 每个凭据内部退避 2 次（2s, 4s），共 6 次退避；切换间无退避
        assertEquals(listOf(2_000L, 4_000L, 2_000L, 4_000L, 2_000L, 4_000L), delays)
        // 指针循环回到起点 proj-2，供下一次请求使用
        assertEquals("proj-2", VertexCredentialRotation.resolveActiveEntry(poolKey, pool).credentials.projectId)
    }

    @Test
    fun non429ExceptionPropagatesImmediatelyWithoutRotation() {
        val pool = listOf(entry(1), entry(2))
        val poolKey = VertexCredentialRotation.poolKey("prov-err", pool)
        val boom = IllegalArgumentException("500 internal")
        val calls = AtomicInteger(0)

        try {
            VertexCredentialRotation.executeWithRotation<String>(
                poolKey = poolKey,
                pool = pool,
                exhaustedFailure = { _, _ -> IllegalStateException("should not exhaust") },
            ) {
                calls.incrementAndGet()
                throw boom
            }
            fail("Expected boom")
        } catch (actual: IllegalArgumentException) {
            assertSame(boom, actual)
        }
        assertEquals(1, calls.get())
        assertEquals("proj-1", VertexCredentialRotation.resolveActiveEntry(poolKey, pool).credentials.projectId)
    }

    @Test
    fun advanceOnRateLimitCompareAndAdvancePreventsConcurrentDoubleSkip() {
        val pool = listOf(entry(1), entry(2), entry(3))
        val poolKey = VertexCredentialRotation.poolKey("prov-concurrent", pool)
        val startGate = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(4)

        try {
            val futures = (1..4).map {
                executor.submit<VertexCredentialEntry> {
                    startGate.await(5, TimeUnit.SECONDS)
                    VertexCredentialRotation.advanceOnRateLimit(poolKey, pool, pool[0].fingerprint)
                }
            }
            startGate.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS).credentials.projectId }
            assertEquals(listOf("proj-2", "proj-2", "proj-2", "proj-2"), results)
            assertEquals("proj-2", VertexCredentialRotation.resolveActiveEntry(poolKey, pool).credentials.projectId)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun reconcilePoolPreservesValidActiveAndClearsRemovedOrSingleEntry() {
        val e1 = entry(1)
        val e2 = entry(2)
        val e3 = entry(3)
        val key = VertexCredentialRotation.poolKey("prov-rec", listOf(e1, e2))

        VertexCredentialRotation.setActiveCredential("prov-rec", e2.fingerprint)
        VertexCredentialRotation.reconcilePool("prov-rec", listOf(e1, e2, e3))
        assertEquals(e2.fingerprint, VertexCredentialRotation.resolveActiveFingerprint(key, listOf(e1, e2, e3)))

        // 删除活跃凭据 e2 后，回退到首个可用凭据 e1
        VertexCredentialRotation.reconcilePool("prov-rec", listOf(e1, e3))
        assertEquals(e1.fingerprint, VertexCredentialRotation.resolveActiveFingerprint(key, listOf(e1, e3)))
    }
}
