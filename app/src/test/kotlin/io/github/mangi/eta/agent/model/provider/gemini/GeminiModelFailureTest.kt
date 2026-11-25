package io.github.mangi.eta.agent.model.provider.gemini

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.ProviderParameterDiagnostics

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
        for (message in listOf(
            "The input token count (123) exceeds the maximum number of tokens allowed (100).",
            "Total token count (1500000) exceeds the maximum allowed (1048576).",
            "Request payload size exceeds the limit: 20971520 bytes.",
        )) {
            val failure = AgentModelFailure.http(400, JSONObject().put("error", JSONObject().put("message", message)).toString())
            assertEquals("CONTEXT_OVERFLOW", failure.code)
            assertFalse(failure.retryable)
        }
        val outputLimitConfigFailure = AgentModelFailure.http(
            400,
            """{"error":{"message":"max_output_tokens exceeds the allowed limit"}}""",
        )
        assertEquals("HTTP_400", outputLimitConfigFailure.code)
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
        assertTrue("Summary should preserve up to 400 chars of message: ${summary.length}", summary.length > 420)
        assertTrue("Summary length should stay bounded: ${summary.length}", summary.length < 520)

        val htmlSummary = ProviderParameterDiagnostics.redactedErrorSummary(403, "<html><body>Forbidden secret</body></html>")
        assertEquals("Provider HTTP 403", htmlSummary)
    }

    @Test
    fun streamingJsonArrayErrorBodyIsParsedForBothFailureAndRedactedSummary() {
        val arrayBody = """[
            {
                "error": {
                    "code": 400,
                    "status": "INVALID_ARGUMENT",
                    "message": "Function call is missing a thought_signature with key=AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz1234",
                    "details": [
                        {
                            "fieldViolations": [
                                {"field": "contents[4].parts[1].thoughtSignature"}
                            ]
                        }
                    ]
                }
            }
        ]"""

        val failure = AgentModelFailure.http(
            status = 400,
            body = arrayBody,
            includeParameterDetails = true,
            diagnosticContext = "provider=gemini_generate_content model=gemini-4-hydrogen payloadBytes=8192 contents=7",
        )
        assertEquals("HTTP_400", failure.code)
        assertFalse(failure.retryable)
        assertTrue(failure.message.orEmpty().contains("INVALID_ARGUMENT"))
        assertTrue(failure.message.orEmpty().contains("contents[4].parts[1].thoughtSignature"))
        assertFalse(failure.message.orEmpty().contains("AIzaSy"))

        val summary = ProviderParameterDiagnostics.redactedErrorSummary(
            status = 400,
            body = arrayBody,
            diagnosticContext = "provider=gemini_generate_content model=gemini-4-hydrogen payloadBytes=8192 contents=7",
        )
        assertTrue(summary.contains("Provider HTTP 400"))
        assertTrue(summary.contains("ctx=[provider=gemini_generate_content model=gemini-4-hydrogen payloadBytes=8192 contents=7]"))
        assertTrue(summary.contains("error=INVALID_ARGUMENT"))
        assertTrue(summary.contains("contents[4].parts[1].thoughtSignature"))
        assertTrue(summary.contains("Function call is missing a thought_signature"))
        assertFalse(summary.contains("AIzaSy"))
    }

    @Test
    fun interactionsApiErrorCodesAndTopLevelErrorObjectsAreProjected() {
        val codes = listOf(
            "bad_request",
            "validation_error",
            "invalid_input",
            "invalid_parameter",
            "request_too_large",
            "payload_too_large",
        )
        for (code in codes) {
            val wrapped = """{"error":{"code":"$code","message":"Invalid step input[3].content"}}"""
            val wrappedFailure = AgentModelFailure.http(400, wrapped, includeParameterDetails = true)
            assertEquals("HTTP_400", wrappedFailure.code)
            assertTrue("Expected $code in ${wrappedFailure.message}", wrappedFailure.message.orEmpty().contains(code))

            val topLevel = """{"code":"$code","param":"input[3].type","message":"Bad field"}"""
            val topFailure = AgentModelFailure.http(400, topLevel, includeParameterDetails = true)
            assertTrue("Expected $code in ${topFailure.message}", topFailure.message.orEmpty().contains(code))
            assertTrue("Expected input[3].type in ${topFailure.message}", topFailure.message.orEmpty().contains("input[3].type"))

            val summary = ProviderParameterDiagnostics.redactedErrorSummary(
                status = 400,
                body = topLevel,
                diagnosticContext = "provider=gemini_interactions model=gemini-4-hydrogen inputSteps=12",
            )
            assertTrue(summary.contains("ctx=[provider=gemini_interactions model=gemini-4-hydrogen inputSteps=12]"))
            assertTrue(summary.contains("error=$code"))
            assertTrue(summary.contains("msg=Bad field"))
        }
    }

    @Test
    fun appendHttp4xxLogNoOpsWithoutDirAndRollsOverAt32KiBOnLineBoundary() {
        // Null filesDir (JVM unit tests without Android context) must be a clean no-op
        ProviderParameterDiagnostics.appendHttp4xxLog("Provider HTTP 400 msg=test", filesDir = null)

        val tempDir = Files.createTempDirectory("eta-http-4xx-log-test").toFile()
        try {
            val logFile = File(tempDir, ProviderParameterDiagnostics.HTTP_4XX_LOG_FILE_NAME)
            ProviderParameterDiagnostics.appendHttp4xxLog(
                summary = "Provider HTTP 400\nctx=[provider=gemini_interactions]\nmsg=first entry",
                filesDir = tempDir,
                timestamp = "2026-11-23T11:00:00Z",
            )
            assertTrue(logFile.exists())
            val firstLines = logFile.readLines(Charsets.UTF_8)
            assertEquals(1, firstLines.size)
            assertEquals(
                "2026-11-23T11:00:00Z Provider HTTP 400 ctx=[provider=gemini_interactions] msg=first entry",
                firstLines[0],
            )

            // Append enough entries to exceed 32 KiB and trigger rolling trim to <= 16 KiB
            val pad = "x".repeat(180)
            for (i in 1..200) {
                ProviderParameterDiagnostics.appendHttp4xxLog(
                    summary = "Provider HTTP 400 seq=$i $pad",
                    filesDir = tempDir,
                    timestamp = "2026-11-23T11:01:%02dZ".format(i % 60),
                )
            }

            val finalBytes = logFile.length()
            assertTrue("Rolling log must stay <= 32 KiB, was $finalBytes", finalBytes <= 32 * 1024)
            assertTrue("Rolling log should retain recent entries (> 4 KiB), was $finalBytes", finalBytes > 4 * 1024)
            val lines = logFile.readLines(Charsets.UTF_8)
            assertTrue("Oldest entry should have been trimmed", lines.none { it.contains("msg=first entry") })
            assertTrue("Newest entry must be preserved", lines.last().contains("seq=200"))
            assertTrue(
                "Every surviving line must start on a clean timestamp boundary",
                lines.all { it.startsWith("2026-11-23T11:01:") },
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
