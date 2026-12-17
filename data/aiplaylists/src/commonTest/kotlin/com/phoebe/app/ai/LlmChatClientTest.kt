package com.phoebe.app.ai

import com.phoebe.app.ai.llm.LlmChatClient
import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.ai.llm.LlmErrorKind
import com.phoebe.app.ai.llm.LlmException
import com.phoebe.app.ai.llm.LlmMessage
import com.phoebe.app.ai.llm.LlmRole
import com.phoebe.app.ai.llm.LlmStreamEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LlmChatClientTest {

    private val endpoint = LlmEndpoint(
        baseUrl = "https://llm.example.test/v1",
        apiKey = "test-key",
        model = "test-model",
    )

    private val messages = listOf(
        LlmMessage(LlmRole.System, "You are a playlist assistant."),
        LlmMessage(LlmRole.User, "Make a playlist about rain."),
    )

    private fun client(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): Pair<LlmChatClient, MockEngine> {
        val engine = MockEngine(handler)
        val httpClient = HttpClient(engine) {
            install(HttpTimeout)
        }
        return LlmChatClient(httpClient) to engine
    }

    private fun successBody(): String = """
        {
          "choices": [
            {
              "message": {"role": "assistant", "content": "Here is your playlist."},
              "finish_reason": "stop"
            }
          ],
          "usage": {
            "prompt_tokens": 120,
            "completion_tokens": 45,
            "prompt_tokens_details": {"cached_tokens": 80}
          }
        }
    """.trimIndent()

    @Test
    fun completeParsesContentUsageAndCachedTokens() = runTest {
        val (client, engine) = client { respondJson(successBody()) }

        val completion = client.complete(endpoint, messages)

        assertEquals("Here is your playlist.", completion.content)
        assertEquals("stop", completion.finishReason)
        assertEquals(120, completion.usage?.promptTokens)
        assertEquals(45, completion.usage?.completionTokens)
        assertEquals(80, completion.usage?.cachedPromptTokens)
        assertTrue(engine.requestHistory.isNotEmpty())
    }

    @Test
    fun completePostsToBaseUrlChatCompletionsAndSendsExpectedBody() = runTest {
        var url = ""
        var authorization: String? = null
        var accept: String? = null
        var body = ""
        val (client, _) = client { request ->
            url = request.url.toString()
            authorization = request.headers[HttpHeaders.Authorization]
            accept = request.headers[HttpHeaders.Accept]
            body = request.bodyText()
            respondJson(successBody())
        }

        client.complete(endpoint, messages, temperature = 0.7)

        assertEquals("https://llm.example.test/v1/chat/completions", url)
        assertEquals("Bearer test-key", authorization)
        assertEquals("application/json", accept)
        assertTrue(body.contains(""""model":"test-model""""))
        assertTrue(body.contains(""""temperature":0.7"""))
        assertTrue(body.contains(""""role":"system""""))
        assertTrue(body.contains(""""role":"user""""))
        assertFalse(body.contains("max_tokens"))
        assertFalse(body.contains("stream"))
        assertFalse(body.contains("response_format"))
    }

    @Test
    fun completeTrimsTrailingSlashOnBaseUrl() = runTest {
        var url = ""
        val (client, _) = client { request ->
            url = request.url.toString()
            respondJson(successBody())
        }

        client.complete(endpoint.copy(baseUrl = "https://llm.example.test/v1/"), messages)

        assertEquals("https://llm.example.test/v1/chat/completions", url)
    }

    @Test
    fun completeIncludesMaxTokensAndJsonResponseFormatWhenRequested() = runTest {
        var body = ""
        val (client, _) = client { request ->
            body = request.bodyText()
            respondJson(successBody())
        }

        client.complete(endpoint, messages, maxTokens = 500, jsonObjectResponse = true)

        assertTrue(body.contains(""""max_tokens":500"""))
        assertTrue(body.contains(""""response_format":{"type":"json_object"}"""))
    }

    @Test
    fun completeMapsUnauthorizedAndRateLimited() = runTest {
        val (unauthorized, _) = client {
            respondJson("""{"error":{"message":"bad key"}}""", HttpStatusCode.Unauthorized)
        }
        val unauthorizedError = assertFailsWith<LlmException> {
            unauthorized.complete(endpoint, messages)
        }
        assertEquals(LlmErrorKind.Unauthorized, unauthorizedError.kind)
        assertEquals(401, unauthorizedError.httpStatus)
        assertEquals("bad key", unauthorizedError.message)

        val (rateLimited, _) = client {
            respondJson("""{"error":{"message":"slow down"}}""", HttpStatusCode.TooManyRequests)
        }
        val rateLimitedError = assertFailsWith<LlmException> {
            rateLimited.complete(endpoint, messages)
        }
        assertEquals(LlmErrorKind.RateLimited, rateLimitedError.kind)
        assertEquals(429, rateLimitedError.httpStatus)
    }

    @Test
    fun completeMapsServerErrorWithOpenAiErrorBody() = runTest {
        val (client, _) = client {
            respondJson(
                """{"error":{"message":"model overloaded"}}""",
                HttpStatusCode.InternalServerError,
            )
        }

        val error = assertFailsWith<LlmException> { client.complete(endpoint, messages) }

        assertEquals(LlmErrorKind.Http, error.kind)
        assertEquals(500, error.httpStatus)
        assertEquals("model overloaded", error.message)
    }

    @Test
    fun completeFallsBackToRawBodySnippetOnUnparseableError() = runTest {
        val (client, _) = client {
            respond("gateway exploded", HttpStatusCode.BadGateway)
        }

        val error = assertFailsWith<LlmException> { client.complete(endpoint, messages) }

        assertEquals(LlmErrorKind.Http, error.kind)
        assertEquals(502, error.httpStatus)
        assertEquals("gateway exploded", error.message)
    }

    @Test
    fun completeRejectsEmptyChoicesAsInvalidResponse() = runTest {
        val (client, _) = client { respondJson("""{"choices":[]}""") }

        val error = assertFailsWith<LlmException> { client.complete(endpoint, messages) }

        assertEquals(LlmErrorKind.InvalidResponse, error.kind)
    }

    @Test
    fun completeFlagsLengthTruncatedEmptyContentAsInvalidResponse() = runTest {
        // Mirrors a reasoning model that spends its whole token budget on hidden reasoning:
        // HTTP 200, finish_reason=length, empty content.
        val (client, _) = client {
            respondJson(
                """{"choices":[{"message":{"role":"assistant","content":""},"finish_reason":"length"}]}""",
            )
        }

        val error = assertFailsWith<LlmException> { client.complete(endpoint, messages) }

        assertEquals(LlmErrorKind.InvalidResponse, error.kind)
        assertTrue(error.message!!.contains("finish_reason=length"))
    }

    @Test
    fun completeThrowsNotConfiguredWithoutSendingRequest() = runTest {
        val (client, engine) = client { respondJson(successBody()) }

        val error = assertFailsWith<LlmException> {
            client.complete(endpoint.copy(apiKey = "  "), messages)
        }

        assertEquals(LlmErrorKind.NotConfigured, error.kind)
        assertTrue(engine.requestHistory.isEmpty())
    }

    @Test
    fun streamEmitsDeltasAndCompletedWithUsage() = runTest {
        val sse = listOf(
            """data: {"choices":[{"delta":{"content":"Song "}}]}""",
            """data: {"choices":[{"delta":{"content":"one"}}]}""",
            """data: {"choices":[{"delta":{"content":", song two"},"finish_reason":null}]}""",
            """data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":4}}}""",
            "data: [DONE]",
            "",
        ).joinToString("\n")
        var accept: String? = null
        var body = ""
        val (client, _) = client { request ->
            accept = request.headers[HttpHeaders.Accept]
            body = request.bodyText()
            respondSse(sse)
        }

        val events = client.stream(endpoint, messages).toList()

        val deltas = events.filterIsInstance<LlmStreamEvent.Delta>()
        val completed = events.last() as LlmStreamEvent.Completed
        assertEquals(listOf("Song ", "one", ", song two"), deltas.map { it.text })
        assertEquals("Song one, song two", completed.completion.content)
        assertEquals(10, completed.completion.usage?.promptTokens)
        assertEquals(5, completed.completion.usage?.completionTokens)
        assertEquals(4, completed.completion.usage?.cachedPromptTokens)
        assertEquals("text/event-stream", accept)
        assertTrue(body.contains(""""stream":true"""))
        assertTrue(body.contains(""""stream_options":{"include_usage":true}"""))
    }

    @Test
    fun streamHandlesPlainJsonResponse() = runTest {
        val (client, _) = client { request ->
            respond(
                content = successBody(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }

        val events = client.stream(endpoint, messages).toList()

        assertEquals(2, events.size)
        assertEquals("Here is your playlist.", (events[0] as LlmStreamEvent.Delta).text)
        val completed = events[1] as LlmStreamEvent.Completed
        assertEquals("Here is your playlist.", completed.completion.content)
        assertEquals(45, completed.completion.usage?.completionTokens)
    }

    @Test
    fun streamMapsUnauthorized() = runTest {
        val (client, _) = client {
            respondJson("""{"error":{"message":"nope"}}""", HttpStatusCode.Forbidden)
        }

        val error = assertFailsWith<LlmException> { client.stream(endpoint, messages).toList() }

        assertEquals(LlmErrorKind.Unauthorized, error.kind)
        assertEquals(403, error.httpStatus)
    }

    @Test
    fun streamEmitsDeltaBeforeResponseCompletes() = runTest {
        val firstDeltaCollected = CompletableDeferred<Unit>()
        var writerResumedAfterFirstDelta = false
        val channel = ByteChannel(autoFlush = true)
        val writer = launch {
            channel.writeStringUtf8("data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n")
            firstDeltaCollected.await()
            writerResumedAfterFirstDelta = true
            channel.writeStringUtf8("data: {\"choices\":[{\"delta\":{\"content\":\" second\"}}]}\n")
            channel.writeStringUtf8("data: [DONE]\n")
            channel.flushAndClose()
        }
        val engine = MockEngine { request ->
            respond(
                content = channel,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        val client = LlmChatClient(
            HttpClient(engine) { install(HttpTimeout) },
        )

        val events = mutableListOf<LlmStreamEvent>()
        client.stream(endpoint, messages).collect { event ->
            events.add(event)
            if (event is LlmStreamEvent.Delta && !firstDeltaCollected.isCompleted) {
                firstDeltaCollected.complete(Unit)
            }
        }

        writer.join()
        assertTrue(writerResumedAfterFirstDelta, "writer must be able to continue after the first Delta was collected")
        assertEquals(
            listOf(
                LlmStreamEvent.Delta("first"),
                LlmStreamEvent.Delta(" second"),
            ),
            events.filterIsInstance<LlmStreamEvent.Delta>(),
        )
        assertEquals(
            "first second",
            (events.last() as LlmStreamEvent.Completed).completion.content,
        )
    }

    private suspend fun MockRequestHandleScope.respondJson(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpResponseData = respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )

    private suspend fun MockRequestHandleScope.respondSse(body: String): HttpResponseData = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
    )

    private fun HttpRequestData.bodyText(): String =
        when (val content = body) {
            is OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
            is OutgoingContent.NoContent -> ""
            else -> content.toString()
        }
}
