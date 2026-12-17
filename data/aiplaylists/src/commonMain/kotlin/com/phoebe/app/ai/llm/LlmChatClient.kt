package com.phoebe.app.ai.llm

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException

@SingleIn(AppScope::class)
@Inject
class LlmChatClient(private val httpClient: HttpClient) {

    suspend fun complete(
        endpoint: LlmEndpoint,
        messages: List<LlmMessage>,
        temperature: Double = 0.3,
        maxTokens: Int? = null,
        jsonObjectResponse: Boolean = false,
        timeoutMs: Long = DefaultTimeoutMs,
    ): LlmCompletion {
        val request = buildRequest(endpoint, messages, temperature, maxTokens, stream = false, jsonObjectResponse)
        return try {
            val response = httpClient.post(requestUrl(endpoint)) {
                applyHeaders(endpoint, accept = ContentType.Application.Json)
                timeout {
                    requestTimeoutMillis = timeoutMs
                    socketTimeoutMillis = timeoutMs
                }
                setBody(LlmJson.encodeToString(ChatCompletionRequestDto.serializer(), request))
            }
            if (!response.status.isSuccess()) {
                throw httpError(response.status, response.bodyAsText())
            }
            val body = response.bodyAsText()
            parseCompletion(body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            throw e
        } catch (e: HttpRequestTimeoutException) {
            throw timeoutException(e)
        } catch (e: SocketTimeoutException) {
            throw timeoutException(e)
        } catch (e: SerializationException) {
            throw LlmException(LlmErrorKind.InvalidResponse, "Could not parse LLM response: ${e.message}", cause = e)
        } catch (e: Exception) {
            throw LlmException(LlmErrorKind.Network, "LLM request failed: ${e.message}", cause = e)
        }
    }

    fun stream(
        endpoint: LlmEndpoint,
        messages: List<LlmMessage>,
        temperature: Double = 0.3,
        maxTokens: Int? = null,
        timeoutMs: Long = DefaultTimeoutMs,
    ): Flow<LlmStreamEvent> = flow {
        val request = buildRequest(endpoint, messages, temperature, maxTokens, stream = true, jsonObjectResponse = false)
        var content = StringBuilder()
        var usage: LlmUsage? = null
        var finishReason: String? = null
        try {
            httpClient.preparePost(requestUrl(endpoint)) {
                applyHeaders(endpoint, accept = ContentType.Text.EventStream)
                timeout {
                    requestTimeoutMillis = timeoutMs
                    socketTimeoutMillis = timeoutMs
                }
                setBody(LlmJson.encodeToString(ChatCompletionRequestDto.serializer(), request))
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    throw httpError(response.status, response.bodyAsText())
                }
                val contentType = response.contentType()?.withoutParameters()?.toString()
                if (contentType == ContentType.Application.Json.toString()) {
                    val completion = parseCompletion(response.bodyAsText())
                    emit(LlmStreamEvent.Delta(completion.content))
                    emit(LlmStreamEvent.Completed(completion))
                } else {
                    val channel = response.bodyAsChannel()
                    while (!channel.isClosedForRead) {
                        val line = channel.readUTF8Line() ?: break
                        handleSseLine(line)?.let { chunk ->
                            chunk.deltaContent?.let { delta ->
                                if (delta.isNotEmpty()) {
                                    content.append(delta)
                                    emit(LlmStreamEvent.Delta(delta))
                                }
                            }
                            chunk.finishReason?.let { if (it.isNotBlank()) finishReason = it }
                            chunk.usage?.let { usage = it }
                        }
                    }
                    val text = content.toString()
                    if (text.isBlank()) {
                        throw LlmException(LlmErrorKind.InvalidResponse, "LLM stream contained no content")
                    }
                    emit(LlmStreamEvent.Completed(LlmCompletion(content = text, usage = usage, finishReason = finishReason)))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            throw e
        } catch (e: HttpRequestTimeoutException) {
            throw timeoutException(e)
        } catch (e: SocketTimeoutException) {
            throw timeoutException(e)
        } catch (e: SerializationException) {
            throw LlmException(LlmErrorKind.InvalidResponse, "Could not parse LLM stream: ${e.message}", cause = e)
        } catch (e: Exception) {
            throw LlmException(LlmErrorKind.Network, "LLM stream failed: ${e.message}", cause = e)
        }
    }

    private fun requestUrl(endpoint: LlmEndpoint): String = "${endpoint.baseUrl.trimEnd('/')}/chat/completions"

    private fun HttpRequestBuilder.applyHeaders(endpoint: LlmEndpoint, accept: ContentType) {
        header(HttpHeaders.Authorization, "Bearer ${endpoint.apiKey}")
        header(HttpHeaders.Accept, accept.toString())
        contentType(ContentType.Application.Json)
    }

    private fun buildRequest(
        endpoint: LlmEndpoint,
        messages: List<LlmMessage>,
        temperature: Double,
        maxTokens: Int?,
        stream: Boolean,
        jsonObjectResponse: Boolean,
    ): ChatCompletionRequestDto {
        if (endpoint.baseUrl.isBlank() || endpoint.apiKey.isBlank() || endpoint.model.isBlank()) {
            throw LlmException(LlmErrorKind.NotConfigured, "LLM endpoint is not configured (baseUrl, apiKey and model are required)")
        }
        return ChatCompletionRequestDto(
            model = endpoint.model,
            messages = messages.map { ChatMessageDto(role = it.role.wireName(), content = it.content) },
            temperature = temperature,
            maxTokens = maxTokens,
            stream = stream,
            responseFormat = if (jsonObjectResponse) ResponseFormatDto(type = "json_object") else null,
            streamOptions = if (stream) StreamOptionsDto(includeUsage = true) else null,
        )
    }

    private fun handleSseLine(line: String): SseChunk? {
        if (!line.startsWith("data:")) return null
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty()) return null
        if (payload == "[DONE]") return null
        val chunk = LlmJson.decodeFromString(ChatCompletionResponseDto.serializer(), payload)
        val choice = chunk.choices.firstOrNull()
        return SseChunk(
            deltaContent = choice?.delta?.content ?: choice?.message?.content,
            finishReason = choice?.finishReason,
            usage = chunk.usage?.toLlmUsage(),
        )
    }

    private fun parseCompletion(body: String): LlmCompletion {
        val response = LlmJson.decodeFromString(ChatCompletionResponseDto.serializer(), body)
        val choice = response.choices.firstOrNull()
            ?: throw LlmException(LlmErrorKind.InvalidResponse, "LLM response contained no choices")
        val content = choice.message?.content.orEmpty()
        if (content.isBlank()) {
            // A blank content with finish_reason=length means the model burned its whole token
            // budget (typically on hidden reasoning) before producing an answer.
            val detail = when (choice.finishReason) {
                "length" -> "Model stopped before answering (finish_reason=length): the token budget was exhausted, likely by hidden reasoning"
                null -> "LLM response contained no message content"
                else -> "LLM response contained no message content (finish_reason=${choice.finishReason})"
            }
            throw LlmException(LlmErrorKind.InvalidResponse, detail)
        }
        return LlmCompletion(
            content = content,
            usage = response.usage?.toLlmUsage(),
            finishReason = choice.finishReason,
        )
    }

    private fun httpError(status: HttpStatusCode, body: String): LlmException {
        val kind = when (status.value) {
            401, 403 -> LlmErrorKind.Unauthorized
            429 -> LlmErrorKind.RateLimited
            else -> LlmErrorKind.Http
        }
        val message = extractErrorMessage(body)
        return LlmException(kind, message.ifBlank { "LLM request failed with HTTP ${status.value}" }, httpStatus = status.value)
    }

    private fun extractErrorMessage(body: String): String {
        val parsed = runCatching {
            LlmJson.decodeFromString(ErrorResponseDto.serializer(), body)
        }.getOrNull()
        val message = parsed?.error?.message?.takeIf { it.isNotBlank() }
        return message ?: body.take(200)
    }

    private fun timeoutException(cause: Throwable): LlmException =
        LlmException(LlmErrorKind.Timeout, "LLM request timed out", cause = cause)

    private data class SseChunk(
        val deltaContent: String?,
        val finishReason: String?,
        val usage: LlmUsage?,
    )

    companion object {
        const val DefaultTimeoutMs = 180_000L
    }
}
