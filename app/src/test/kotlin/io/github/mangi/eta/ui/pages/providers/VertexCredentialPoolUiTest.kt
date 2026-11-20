package io.github.mangi.eta.ui.pages.providers

import io.github.mangi.eta.agent.model.VertexAiServiceAccountAuth
import io.github.mangi.eta.agent.model.VertexCredentialRotation
import io.github.mangi.eta.data.model.GeminiProviderSetting
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VertexCredentialPoolUiTest {

    @Before
    fun setUp() {
        VertexAiServiceAccountAuth.clearCacheForTests()
        VertexCredentialRotation.clearStateForTests()
    }

    @After
    fun tearDown() {
        VertexAiServiceAccountAuth.clearCacheForTests()
        VertexCredentialRotation.clearStateForTests()
    }

    private fun saJson(
        projectId: String,
        email: String = "sa@$projectId.iam.gserviceaccount.com",
        keyId: String = "kid-$projectId",
    ): String = JSONObject()
        .put("type", "service_account")
        .put("project_id", projectId)
        .put("private_key_id", keyId)
        .put(
            "private_key",
            "-----BEGIN PRIVATE KEY-----\nMIIBVAIBADANBgkqhkiG9w0BAQEFAASCAT4wggE6AgEAAkEAtest\n-----END PRIVATE KEY-----",
        )
        .put("client_email", email)
        .toString()

    private fun emptyGeminiDraft(apiKey: String = "", name: String = ""): ProviderConfigDraft =
        ProviderConfigDraft.from(
            GeminiProviderSetting(
                id = "gemini-test",
                name = name,
                apiKey = apiKey,
            )
        )

    @Test
    fun applyImportAppendsFilesAndArraysWithPartialFailureSummary() {
        val sa1 = saJson("proj-alpha")
        val sa2 = saJson("proj-beta")
        val sa3 = saJson("proj-gamma")
        val invalid = """{"project_id":"missing-fields"}"""

        // 1. 首次导入单个文件：自动填充名称与 Vertex Base URL，序列化为单个 JSON 对象
        val (draft1, merge1) = applyVertexCredentialImport(
            draft = emptyGeminiDraft(),
            rawInputs = listOf(sa1),
            providerId = "gemini-test",
        )
        assertEquals(1, merge1.addedCount)
        assertEquals("Gemini Enterprise (proj-alpha)", draft1.name)
        assertTrue(draft1.baseUrl.contains("/projects/proj-alpha/locations/global"))
        assertTrue(draft1.apiKey.trim().startsWith("{"))

        // 2. 追加多个输入（含数组、重复项与无效项）：部分成功，序列化为 JSON 数组
        val arrayPayload = JSONArray().put(JSONObject(sa1)).put(JSONObject(sa2)).toString()
        val (draft2, merge2) = applyVertexCredentialImport(
            draft = draft1,
            rawInputs = listOf(arrayPayload, invalid, sa3),
            providerId = "gemini-test",
        )
        assertEquals(2, merge2.addedCount)
        assertEquals(1, merge2.duplicateCount)
        assertEquals(1, merge2.invalidCount)
        assertEquals(0, merge2.cappedCount)
        assertTrue(draft2.apiKey.trim().startsWith("["))

        val pool = parseDraftCredentialPool(draft2.apiKey)
        assertEquals(listOf("proj-alpha", "proj-beta", "proj-gamma"), pool.map { it.credentials.projectId })
        val summary = formatVertexCredentialMergeSummary(merge2)
        assertTrue(summary.contains("新增 2 个"))
        assertTrue(summary.contains("跳过重复 1 个"))
        assertTrue(summary.contains("跳过无效 1 个"))
    }

    @Test
    fun promoteCredentialUpdatesInMemoryPointerAndMovesItemToIndexZero() {
        val sa1 = saJson("proj-1")
        val sa2 = saJson("proj-2")
        val sa3 = saJson("proj-3")
        val (draft, _) = applyVertexCredentialImport(
            draft = emptyGeminiDraft(name = "Vertex"),
            rawInputs = listOf(sa1, sa2, sa3),
            providerId = "prov-ui",
        )
        val poolBefore = parseDraftCredentialPool(draft.apiKey)
        val fp2 = poolBefore[1].fingerprint

        val promotedDraft = promoteVertexCredentialAsActive(
            draft = draft,
            fingerprint = fp2,
            providerId = "prov-ui",
        )
        val poolAfter = parseDraftCredentialPool(promotedDraft.apiKey)
        assertEquals(listOf("proj-2", "proj-1", "proj-3"), poolAfter.map { it.credentials.projectId })

        val poolKey = VertexCredentialRotation.poolKey("prov-ui", poolAfter)
        assertEquals(fp2, VertexCredentialRotation.resolveActiveFingerprint(poolKey, poolAfter))
    }

    @Test
    fun removeCredentialRevertsToSingleObjectOrEmptyAndReconcilesActivePointer() {
        val sa1 = saJson("proj-1")
        val sa2 = saJson("proj-2")
        val (draft, _) = applyVertexCredentialImport(
            draft = emptyGeminiDraft(name = "Vertex"),
            rawInputs = listOf(sa1, sa2),
            providerId = "prov-del",
        )
        val pool = parseDraftCredentialPool(draft.apiKey)
        VertexCredentialRotation.setActiveCredential("prov-del", pool[1].fingerprint)

        // 删除活跃凭据 proj-2 -> 只剩 proj-1，序列化回退为单 JSON 对象，且活跃指针回退到 proj-1
        val afterFirstDelete = removeVertexCredential(draft, pool[1].fingerprint, providerId = "prov-del")
        assertTrue(afterFirstDelete.apiKey.trim().startsWith("{"))
        val remainingPool = parseDraftCredentialPool(afterFirstDelete.apiKey)
        assertEquals(listOf("proj-1"), remainingPool.map { it.credentials.projectId })
        assertEquals(
            remainingPool[0].fingerprint,
            resolveActiveDraftFingerprint(remainingPool, "prov-del"),
        )

        // 再删除最后一个凭据 -> apiKey 变为空串，但未保存前不清除运行时已保存池的活跃指针
        val afterSecondDelete = removeVertexCredential(afterFirstDelete, remainingPool[0].fingerprint, providerId = "prov-del")
        assertEquals("", afterSecondDelete.apiKey)
        assertTrue(parseDraftCredentialPool(afterSecondDelete.apiKey).isEmpty())
        val poolKey = VertexCredentialRotation.poolKey("prov-del", pool)
        assertEquals(pool[1].fingerprint, VertexCredentialRotation.resolveActiveFingerprint(poolKey, pool))
    }

    @Test
    fun validateServiceAccountPoolSupportsValidPoolsAndRejectsInvalidOrOversizedPools() {
        val sa1 = saJson("proj-1")
        val sa2 = saJson("proj-2")
        val validArray = JSONArray().put(JSONObject(sa1)).put(JSONObject(sa2)).toString()
        assertNull(validateProviderDraftServiceAccount(validArray))
        assertNull(validateProviderDraftServiceAccount("AIzaSyNormalApiKey"))

        val invalidArray = JSONArray().put(JSONObject(sa1)).put(JSONObject().put("project_id", "bad")).toString()
        assertNotNull(validateProviderDraftServiceAccount(invalidArray))

        val oversized = JSONArray()
        for (i in 0..VertexAiServiceAccountAuth.MAX_CREDENTIAL_POOL_SIZE) {
            oversized.put(JSONObject(saJson("proj-$i")))
        }
        assertNotNull(validateProviderDraftServiceAccount(oversized.toString()))
    }
}
