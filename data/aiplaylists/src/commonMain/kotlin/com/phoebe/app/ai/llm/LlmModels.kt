package com.phoebe.app.ai.llm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** An OpenAI-compatible chat-completions endpoint. [baseUrl] is the part before /chat/completions. */
data class LlmEndpoint(val baseUrl: String, val apiKey: String, val model: String)

enum class LlmRole { System, User, Assistant }

data class LlmMessage(val role: LlmRole, val content: String)

data class LlmUsage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val cachedPromptTokens: Int? = null,
)

data class LlmCompletion(
    val content: String,
    val usage: LlmUsage? = null,
    val finishReason: String? = null,
)

sealed interface LlmStreamEvent {
    data class Delta(val text: String) : LlmStreamEvent
    data class Completed(val completion: LlmCompletion) : LlmStreamEvent
}

enum class LlmErrorKind { NotConfigured, Unauthorized, RateLimited, Timeout, Http, Network, InvalidResponse }

class LlmException(
    val kind: LlmErrorKind,
    message: String,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

@Serializable
internal data class ChatCompletionRequestDto(
    val model: String,
    val messages: List<ChatMessageDto>,
    val temperature: Double? = null,
    @SerialName("max_tokens") val maxTokens: Int? = null,
    val stream: Boolean = false,
    @SerialName("response_format") val responseFormat: ResponseFormatDto? = null,
    @SerialName("stream_options") val streamOptions: StreamOptionsDto? = null,
)

@Serializable
internal data class ResponseFormatDto(val type: String)

@Serializable
internal data class StreamOptionsDto(@SerialName("include_usage") val includeUsage: Boolean)

@Serializable
internal data class ChatMessageDto(val role: String, val content: String)

@Serializable
internal data class ChatCompletionResponseDto(
    val choices: List<ChatChoiceDto> = emptyList(),
    val usage: UsageDto? = null,
)

@Serializable
internal data class ChatChoiceDto(
    val message: ChatMessageContentDto? = null,
    val delta: ChatMessageContentDto? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
internal data class ChatMessageContentDto(val content: String? = null)

@Serializable
internal data class UsageDto(
    @SerialName("prompt_tokens") val promptTokens: Int? = null,
    @SerialName("completion_tokens") val completionTokens: Int? = null,
    @SerialName("prompt_tokens_details") val promptTokensDetails: PromptTokensDetailsDto? = null,
)

@Serializable
internal data class PromptTokensDetailsDto(@SerialName("cached_tokens") val cachedTokens: Int? = null)

@Serializable
internal data class ErrorResponseDto(val error: ErrorBodyDto? = null)

@Serializable
internal data class ErrorBodyDto(val message: String? = null)

internal val LlmJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    isLenient = true
}

internal fun LlmRole.wireName(): String = when (this) {
    LlmRole.System -> "system"
    LlmRole.User -> "user"
    LlmRole.Assistant -> "assistant"
}

internal fun UsageDto.toLlmUsage(): LlmUsage = LlmUsage(
    promptTokens = promptTokens,
    completionTokens = completionTokens,
    cachedPromptTokens = promptTokensDetails?.cachedTokens,
)
