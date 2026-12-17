package com.phoebe.app.ai

import com.phoebe.app.ai.llm.LlmChatClient
import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.ai.llm.LlmErrorKind
import com.phoebe.app.ai.llm.LlmException
import com.phoebe.app.ai.llm.LlmMessage
import com.phoebe.app.ai.llm.LlmRole
import com.phoebe.app.ai.llm.LlmStreamEvent
import com.phoebe.app.platform.createPlatformHttpClient
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Integration tests against the REAL LLM endpoint configured through environment variables
 * (PHOEBE_TEST_LLM_*). Every test skips cleanly (prints SKIPPED) when the credentials are
 * absent, so CI without the env file stays green.
 */
class LlmRealEndpointIntegrationTest {

    private companion object {
        val endpoint: LlmEndpoint? by lazy {
            val url = System.getenv("PHOEBE_TEST_LLM_URL")?.trim().orEmpty()
            val key = System.getenv("PHOEBE_TEST_LLM_KEY")?.trim().orEmpty()
            val model = System.getenv("PHOEBE_TEST_LLM_MODEL")?.trim().orEmpty()
            if (url.isBlank() || key.isBlank() || model.isBlank()) {
                println("SKIPPED: PHOEBE_TEST_LLM_* env vars not set")
                null
            } else {
                LlmEndpoint(baseUrl = url, apiKey = key, model = model)
            }
        }
    }

    /** Early-return skip: without credentials the test body simply does not run. */
    private fun requireEndpoint(): LlmEndpoint? =
        endpoint ?: run {
            println("SKIPPED: PHOEBE_TEST_LLM_* env vars not set")
            null
        }

    private fun client(): LlmChatClient = LlmChatClient(createPlatformHttpClient())

    @Test
    fun completeReturnsContentAndUsage() {
        val endpoint = requireEndpoint() ?: return
        runBlocking {
            val started = System.currentTimeMillis()
            val completion = client().complete(
                endpoint = endpoint,
                messages = listOf(LlmMessage(LlmRole.User, "Reply with the single word OK.")),
                timeoutMs = 120_000L,
            )
            println("COMPLETE content='${completion.content}' usage=${completion.usage} durationMs=${System.currentTimeMillis() - started}")
            assertTrue(completion.content.isNotBlank(), "Expected non-blank completion content")
            assertTrue(completion.usage != null, "Expected usage to be reported")
        }
    }

    @Test
    fun streamYieldsDeltaAndCompleted() {
        val endpoint = requireEndpoint() ?: return
        runBlocking {
            val events = client().stream(
                endpoint = endpoint,
                messages = listOf(LlmMessage(LlmRole.User, "Reply with the single word OK.")),
                timeoutMs = 120_000L,
            ).toList()
            val deltas = events.filterIsInstance<LlmStreamEvent.Delta>()
            val completed = events.filterIsInstance<LlmStreamEvent.Completed>()
            println("STREAM deltas=${deltas.size} completed=${completed.size} text='${completed.firstOrNull()?.completion?.content}'")
            assertTrue(deltas.isNotEmpty(), "Expected at least one Delta event")
            assertTrue(completed.isNotEmpty(), "Expected a Completed event")
        }
    }

    @Test
    fun wrongApiKeyYieldsUnauthorized() {
        val endpoint = requireEndpoint() ?: return
        runBlocking {
            val bad = endpoint.copy(apiKey = "phoebe-test-invalid-key")
            val exception = runCatching {
                client().complete(
                    endpoint = bad,
                    messages = listOf(LlmMessage(LlmRole.User, "Reply with the single word OK.")),
                    timeoutMs = 60_000L,
                )
            }.exceptionOrNull()
            println("UNAUTHORIZED error=${exception?.message}")
            assertTrue(exception is LlmException, "Expected LlmException, got ${exception?.javaClass}")
            assertTrue(
                (exception as LlmException).kind == LlmErrorKind.Unauthorized,
                "Expected Unauthorized, got ${exception.kind}",
            )
        }
    }
}
