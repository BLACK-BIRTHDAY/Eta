package io.github.mangi.eta.agent.model

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeminiModelFailureTest {
    @Test
    fun invalidArgumentsExposeOnlyKnownProtocolFieldsAndErrorCodes() {
        val body = """{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"private-prompt-fixture",
            "details":[{"fieldViolations":[{"field":"tools[12].parameters.properties.private_key_fixture",
            "description":"private-key-fixture"},{"field":"generation_config.thinking_level"}]}]}}"""
        val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
        assertTrue(failure.message.orEmpty().contains("INVALID_ARGUMENT"))
        assertTrue(failure.message.orEmpty().contains("tools[12].parameters.properties.<自定义字段>"))
        assertTrue(failure.message.orEmpty().contains("generation_config.thinking_level"))
        assertFalse(failure.message.orEmpty().contains("private"))
        assertFalse(failure.retryable)
        assertEquals("HTTP_400", failure.code)
    }

    @Test
    fun invalidOrUntrustedDiagnosticFieldsNeverLeakResponseText() {
        for (field in listOf("private_key_fixture", "input[0].text='private-key-fixture'", "input[9999999].text")) {
            val body = JSONObject().put("error", JSONObject()
                .put("code", "private-key-fixture").put("param", field).put("message", "private-prompt-fixture")).toString()
            val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
            assertEquals(AgentModelFailure.http(400, "{}").message, failure.message)
        }
    }

    @Test
    fun legacyErrorsKeepTheirMessageUnlessParameterDiagnosticsAreRequested() {
        val body = """{"error":{"code":"invalid_request","param":"input[0].type"}}"""
        assertEquals(AgentModelFailure.http(400, "{}").message, AgentModelFailure.http(400, body).message)
        val message = AgentModelFailure.http(400, body, includeParameterDetails = true).message.orEmpty()
        assertTrue(message.contains("invalid_request"))
        assertTrue(message.contains("input[0].type"))
    }

    @Test
    fun parameterDiagnosticsDoNotMaskBillingFailures() {
        val body = """{"error":{"status":"FAILED_PRECONDITION","message":"billing is required"}}"""
        val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
        assertTrue(failure.message.orEmpty().contains("额度或计费受限"))
        assertFalse(failure.retryable)
    }

    @Test
    fun invalidKeyAtHttp400IsAuthenticationFailureWithoutServerText() {
        val failure = AgentModelFailure.http(400,
            """{"error":{"status":"INVALID_ARGUMENT","message":"private-key-fixture","details":[{"reason":"API_KEY_INVALID"}]}}""")
        assertEquals("PROVIDER_AUTH_FAILED", failure.code)
        assertFalse(failure.retryable)
        assertFalse(failure.message.orEmpty().contains("private-key-fixture"))
    }

    @Test
    fun canonicalTransientStreamStatusesUseExistingRetryPolicy() {
        for (status in listOf("RESOURCE_EXHAUSTED", "UNAVAILABLE", "INTERNAL", "DEADLINE_EXCEEDED")) {
            assertTrue(AgentModelFailure.stream(JSONObject().put("status", status), "请求暂时失败").retryable)
        }
        assertFalse(AgentModelFailure.stream(JSONObject().put("status", "INVALID_ARGUMENT"), "参数无效").retryable)
    }

    @Test
    fun inputTokenOverflowHasExplicitNonRetryableFailure() {
        val failure = AgentModelFailure.http(400,
            """{"error":{"message":"The input token count (123) exceeds the maximum number of tokens allowed (100)."}}""")
        assertEquals("CONTEXT_OVERFLOW", failure.code)
        assertFalse(failure.retryable)
    }

    @Test
    fun generateContentCamelCaseParameterPathsAreProjectedWithoutLeakingServerMessage() {
        val body = """{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"secret prompt echo AIzaSyDummySecretKey1234567890",
            "details":[{"fieldViolations":[
                {"field":"contents[1].parts[0].functionCall.thoughtSignature","description":"secret desc"},
                {"field":"generationConfig.thinkingConfig.thinkingLevel"},
                {"field":"toolConfig.functionCallingConfig.includeServerSideToolInvocations"},
                {"field":"generationConfig.customSecretField"}
            ]}]}}"""
        val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
        val message = failure.message.orEmpty()
        assertEquals("HTTP_400", failure.code)
        assertFalse(failure.retryable)
        assertTrue(message.contains("INVALID_ARGUMENT"))
        assertTrue(message.contains("contents[1].parts[0].functionCall.thoughtSignature"))
        assertTrue(message.contains("generationConfig.thinkingConfig.thinkingLevel"))
        assertTrue(message.contains("toolConfig.functionCallingConfig.includeServerSideToolInvocations"))
        assertFalse(message.contains("secret"))
        assertFalse(message.contains("AIzaSy"))

        val imageFieldFailure = AgentModelFailure.http(
            400,
            """{"error":{"status":"INVALID_ARGUMENT","details":[{"fieldViolations":[{"field":"generationConfig.imageConfig.outputMimeType"},{"field":"systemInstruction.parts[0].privateField"}]}]}}""",
            includeParameterDetails = true,
        )
        assertTrue(imageFieldFailure.message.orEmpty().contains("generationConfig.imageConfig.outputMimeType"))
        assertTrue(imageFieldFailure.message.orEmpty().contains("systemInstruction.parts[0].<自定义字段>"))
        assertFalse(imageFieldFailure.message.orEmpty().contains("privateField"))
    }

    @Test
    fun redactedErrorSummaryExtractsStatusParamsAndSanitizesSecretsAndBase64() {
        val longBase64 = "A".repeat(80) + "=="
        val fakeJwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
        val body = """{
            "error": {
                "code": 400,
                "status": "INVALID_ARGUMENT",
                "message": "Invalid call with key=AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz1234 and Authorization: Bearer super-secret-token-value and sk-proj-1234567890abcdef and jwt $fakeJwt and data:image/png;base64,iVBORw0KGgoAAAANSUhEUg== and blob $longBase64",
                "details": [{"fieldViolations": [{"field": "contents[2].parts[0].thoughtSignature"}]}]
            }
        }"""

        val summary = ProviderParameterDiagnostics.redactedErrorSummary(400, body)
        assertTrue("Summary should include HTTP status: $summary", summary.contains("Provider HTTP 400"))
        assertTrue("Summary should include INVALID_ARGUMENT: $summary", summary.contains("INVALID_ARGUMENT"))
        assertTrue("Summary should include safe parameter path: $summary", summary.contains("contents[2].parts[0].thoughtSignature"))
        assertFalse("Summary must redact Google API key: $summary", summary.contains("AIzaSy"))
        assertFalse("Summary must redact Bearer token: $summary", summary.contains("super-secret-token-value"))
        assertFalse("Summary must redact sk- key: $summary", summary.contains("sk-proj-"))
        assertFalse("Summary must redact JWT: $summary", summary.contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"))
        assertFalse("Summary must redact data URL base64: $summary", summary.contains("iVBORw0KGgo"))
        assertFalse("Summary must redact long base64 blob: $summary", summary.contains(longBase64))
        assertFalse("Summary must be single-line: $summary", summary.contains("\n"))
    }

    @Test
    fun redactedErrorSummaryCapsLongMessagesAndIgnoresHtmlPages() {
        val longMsg = "Function call is missing a thought_signature. " + "detail ".repeat(80)
        val body = JSONObject().put("error", JSONObject().put("status", "INVALID_ARGUMENT").put("message", longMsg)).toString()
        val summary = ProviderParameterDiagnostics.redactedErrorSummary(400, body)
        assertTrue(summary.contains("Function call is missing a thought_signature."))
        assertTrue(summary.endsWith("..."))
        assertTrue("Summary length should stay bounded: ${summary.length}", summary.length < 340)

        val htmlSummary = ProviderParameterDiagnostics.redactedErrorSummary(403, "<html><body>Forbidden secret</body></html>")
        assertEquals("Provider HTTP 403", htmlSummary)
    }
}
