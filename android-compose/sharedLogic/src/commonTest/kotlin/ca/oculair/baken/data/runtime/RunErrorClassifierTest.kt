package ca.oculair.baken.data.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * letta-mobile-bzvro.9 (F09): recorded-shape run errors classify into the kind the person can act
 * on; anything unrecognised stays the generic notice.
 */
class RunErrorClassifierTest {
    @Test
    fun rejectedKeysAndProviderFailuresNeverEchoTheResponse() {
        val failures = mapOf(
            "credit balance is too low" to RunErrorKind.CreditLimit,
            "permission_error" to RunErrorKind.ModelNotSupported,
            "fetch failed" to RunErrorKind.Network,
        )
        for ((reason, kind) in failures) {
            val body = """{"error":"$reason", "trace":"fake-secret"}"""
            val copy = TurnFailureNotices.messageFor(kind.family)
            assertEquals(copy, RunErrorClassifier.displayMessage(body))
            assertEquals(copy, TurnFailureNotices.forFailedTerminal(body, false)?.message)
            assertEquals(kind, RunErrorClassifier.classifyDisplayed(copy))
        }
        assertEquals(RunErrorAction.ProviderLogin, RunErrorKind.ProviderLogin.action)
    }

    @Test
    fun onlyStructuredAuthenticationFailuresOfferLogin() {
        val anthropic = """{"error":{"type":"authentication_error","message":"invalid x-api-key"}}"""
        val openAi = """{"error":{"code":"invalid_api_key"}}"""
        for (response in listOf(anthropic, openAi, "401 $anthropic", "authentication_error")) {
            assertEquals(RunErrorKind.ProviderLogin, RunErrorClassifier.classifyDisplayed(response))
        }
        val proxy = "<html>401 unauthorized</html>"
        val wrongStatus = """{"status":503,"error":{"type":"authentication_error"}}"""
        for (other in listOf(proxy, wrongStatus, "503 $openAi", "403 $anthropic", "429 $openAi", "401", "invalid api key")) {
            kotlin.test.assertNotEquals(RunErrorKind.ProviderLogin, RunErrorClassifier.classifyDisplayed(other))
        }
    }

    @Test
    fun phoneAppServerEnvelopeUsesOnlyTheInnermostAuthenticationEvidence() {
        val body = """
            {
              "error": {
                "error": {
                  "type": "llm_error",
                  "message": "authentication_error",
                  "detail": "authentication_error"
                },
                "run_id": "local-run-1"
              }
            }
        """.trimIndent()
        assertEquals(RunErrorKind.ProviderLogin, RunErrorClassifier.classifyDisplayed(body))
        val notice = checkNotNull(TurnFailureNotices.forFailedTerminal(body, false, kindHint = "app_server_error"))
        assertEquals("provider_login", notice.kind)
        assertEquals(RunErrorAction.ProviderLogin, RunErrorClassifier.classifyDisplayed(notice.message)?.action)
        val quoted = body.replace("authentication_error", "gateway unavailable; previous response: 401 unauthorized")
        val middle = body.replace("\"run_id\"", "\"status\":503,\"run_id\"")
        val inner = body.replace("\"type\"", "\"statusCode\":503,\"type\"")
        for (other in listOf(quoted, middle, inner, """{"status":503,"error":$body}""")) {
            kotlin.test.assertNotEquals(RunErrorKind.ProviderLogin, RunErrorClassifier.classifyDisplayed(other))
        }
    }

    @Test
    fun recordedErrorPayloadsClassify() {
        val table = listOf(
            // Anthropic overloaded / OpenAI rate limit, as loop_error messages carry them.
            Case("Rate limit exceeded: 429 Too Many Requests", kind = RunErrorKind.RateLimited),
            Case("Error code: 529 - {'type': 'error', 'error': {'type': 'overloaded_error'}}", kind = RunErrorKind.RateLimited),
            Case("LLM call failed", apiError = "RATE_LIMIT_EXCEEDED", kind = RunErrorKind.RateLimited),
            // Letta Cloud credit exhaustion and OpenAI quota.
            Case("Request failed", apiError = "CREDIT_LIMIT_EXCEEDED", kind = RunErrorKind.CreditLimit),
            Case("You exceeded your current quota (insufficient_quota)", kind = RunErrorKind.CreditLimit),
            Case("Error code: 429 - insufficient_quota", kind = RunErrorKind.CreditLimit),
            Case("Model gpt-9 is not supported for this agent", apiError = "MODEL_NOT_SUPPORTED", kind = RunErrorKind.ModelNotSupported),
            Case("The model `claude-x` does not exist (model_not_found)", kind = RunErrorKind.ModelNotSupported),
            Case("prompt is too long: 210000 tokens > 200000 maximum", kind = RunErrorKind.ContextWindowExceeded),
            Case("This model's maximum context length is 128000 tokens", kind = RunErrorKind.ContextWindowExceeded),
            Case("run stopped", stopReason = "context_window_overflow_in_system_prompt", kind = RunErrorKind.ContextWindowExceeded),
            Case("fetch failed: ECONNRESET", kind = RunErrorKind.Network),
            Case("Request timed out", kind = RunErrorKind.Timeout),
            Case("Model provider error: Provider finish_reason: content_filter", kind = RunErrorKind.ContentFilter),
            Case("Model provider error: upstream 500", kind = RunErrorKind.ProviderError),
            Case("Something unexpected happened", kind = RunErrorKind.Other),
        )
        table.forEach { case ->
            assertEquals(case.kind, RunErrorClassifier.classify(case.message, case.stopReason, case.apiError), case.message)
        }
    }

    @Test
    fun eachKindOffersItsAction() {
        assertEquals(RunErrorAction.Retry, RunErrorKind.RateLimited.action)
        assertEquals(RunErrorAction.Retry, RunErrorKind.Network.action)
        assertEquals(RunErrorAction.SwitchModel, RunErrorKind.CreditLimit.action)
        assertEquals(RunErrorAction.SwitchModel, RunErrorKind.ModelNotSupported.action)
        assertEquals(RunErrorAction.Compact, RunErrorKind.ContextWindowExceeded.action)
        assertEquals(RunErrorAction.None, RunErrorKind.ConnectionLost.action)
        assertEquals(RunErrorAction.None, RunErrorKind.Other.action)
    }

    @Test
    fun aFailureRowsFixedCopyMapsBackToItsKind() {
        listOf(
            RunErrorKind.RateLimited, RunErrorKind.CreditLimit, RunErrorKind.ModelNotSupported,
            RunErrorKind.ContextWindowExceeded, RunErrorKind.Network,
        )
            .forEach { kind ->
                val copy = TurnFailureNotices.messageFor(kind.family)
                assertEquals(kind, RunErrorClassifier.classifyDisplayed(copy), kind.name)
            }
    }

    @Test
    fun theGenericNoticeHasNoAction() {
        assertEquals(RunErrorKind.Other, RunErrorClassifier.classifyDisplayed(TurnFailureNotices.GENERIC_MESSAGE))
        assertNull(RunErrorClassifier.classifyDisplayed("  "))
    }

    @Test
    fun aClassifiedFailureKeepsItsFamilyThroughTheNotice() {
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = "Error code: 402 - payment required: out of credits",
            deliveredAssistantContent = false,
        )!!
        assertEquals("credit_limit", notice.kind)
        assertEquals(RunErrorKind.CreditLimit, RunErrorClassifier.classifyDisplayed(notice.message))
        // A sanitized family on the wire is trusted as-is.
        val hinted = TurnFailureNotices.forFailedTerminal(
            reason = "copy", deliveredAssistantContent = false, kindHint = "context_window_exceeded",
        )!!
        assertEquals("context_window_exceeded", hinted.kind)
    }

    private data class Case(
        val message: String,
        val stopReason: String? = null,
        val apiError: String? = null,
        val kind: RunErrorKind,
    )

    /** The text a worker's turn ended with on 2026-12-30. */
    @Test
    fun aPromptFlaggedByTheProviderIsARefusal() {
        val text = "litellm.APIError: Invalid prompt: your prompt was flagged as potentially violating our usage policy. " +
            "Please try again with a different prompt"
        assertEquals(RunErrorKind.ContentFilter, RunErrorClassifier.classify(text, stopReason = "llm_error"))
    }
}
