package com.phoebe.app.ai

import com.phoebe.app.ai.llm.LlmChatClient
import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.ai.llm.LlmErrorKind
import com.phoebe.app.ai.llm.LlmException
import com.phoebe.app.ai.llm.LlmMessage
import com.phoebe.app.ai.llm.LlmRole
import com.phoebe.app.data.AppSettingsRepository
import com.phoebe.app.domain.AiPlaylistMode
import com.phoebe.app.domain.AiPlaylistSettings
import com.phoebe.app.platform.SecureCredentialKey
import com.phoebe.app.platform.SecureCredentialStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Persists the non-secret AI Playlists settings through [AppSettingsRepository] (JSON column on the
 * app-settings row) and keeps the API key in [SecureCredentialStore]; the key itself never touches
 * the settings database.
 */
@SingleIn(AppScope::class)
@Inject
class AiPlaylistConfigRepository(
    private val appSettingsRepository: AppSettingsRepository,
    private val secureCredentialStore: SecureCredentialStore,
    private val llmChatClient: LlmChatClient,
) {
    /** Non-secret settings only; never carries the API key itself. */
    val settings: Flow<AiPlaylistSettings> =
        appSettingsRepository.settings.map { it.aiPlaylists }.distinctUntilChanged()

    fun currentSettings(): AiPlaylistSettings = appSettingsRepository.settings.value.aiPlaylists

    suspend fun setEnabled(enabled: Boolean) {
        appSettingsRepository.updateAiPlaylistSettings { it.copy(enabled = enabled) }
    }

    suspend fun setBaseUrl(url: String) {
        appSettingsRepository.updateAiPlaylistSettings { it.copy(baseUrl = url) }
    }

    suspend fun setModel(model: String) {
        appSettingsRepository.updateAiPlaylistSettings { it.copy(model = model) }
    }

    suspend fun setMode(mode: AiPlaylistMode) {
        appSettingsRepository.updateAiPlaylistSettings { it.copy(mode = mode) }
    }

    suspend fun setTargetTrackCount(count: Int) {
        appSettingsRepository.updateAiPlaylistSettings { it.copy(targetTrackCount = count) }
    }

    /** Stores the key in secure storage and sets `apiKeyConfigured = true`. Blank key = [clearApiKey]. Returns false if secure storage is unavailable (availability.canWrite == false). */
    suspend fun saveApiKey(apiKey: String): Boolean {
        val normalized = apiKey.trim()
        if (normalized.isEmpty()) {
            clearApiKey()
            return secureCredentialStore.availability.canWrite
        }
        if (!secureCredentialStore.availability.canWrite) {
            appSettingsRepository.updateAiPlaylistSettings { it.copy(apiKeyConfigured = false) }
            return false
        }
        secureCredentialStore.write(SecureCredentialKey.AiPlaylistApiKey, normalized)
        appSettingsRepository.updateAiPlaylistSettings { it.copy(apiKeyConfigured = true) }
        return true
    }

    /** Removes the stored key and flips `apiKeyConfigured` back to false. */
    suspend fun clearApiKey() {
        secureCredentialStore.delete(SecureCredentialKey.AiPlaylistApiKey)
        appSettingsRepository.updateAiPlaylistSettings { it.copy(apiKeyConfigured = false) }
    }

    /** The stored key, or null when none / blank. */
    private suspend fun storedApiKey(): String? =
        secureCredentialStore.read(SecureCredentialKey.AiPlaylistApiKey)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** True when an API key is actually stored in secure storage (not just flagged in settings). */
    suspend fun hasStoredApiKey(): Boolean = storedApiKey() != null

    /** Null unless enabled, baseUrl, model and a stored key are all present. */
    suspend fun endpoint(): LlmEndpoint? {
        val current = currentSettings()
        if (!current.enabled || current.baseUrl.isBlank() || current.model.isBlank()) return null
        if (!current.apiKeyConfigured || !hasStoredApiKey()) return null
        val apiKey = storedApiKey() ?: return null
        return LlmEndpoint(baseUrl = current.baseUrl, apiKey = apiKey, model = current.model)
    }

    /**
     * Sends one tiny chat request and returns the model's reply (trimmed, max 80 chars) on success.
     * On failure the message is mapped from the [LlmException] kind for display in the UI.
     */
    suspend fun testConnection(): Result<String> {
        val target = endpoint()
            ?: return Result.failure(LlmException(LlmErrorKind.NotConfigured, NotConfiguredMessage))
        return try {
            val completion = llmChatClient.complete(
                endpoint = target,
                messages = listOf(LlmMessage(LlmRole.User, ConnectionTestPrompt)),
                temperature = 0.0,
                maxTokens = 8,
                timeoutMs = ConnectionTestTimeoutMs,
            )
            Result.success(completion.content.trim().take(MaxReplyChars))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: LlmException) {
            Result.failure(LlmException(error.kind, describe(error), cause = error.cause))
        } catch (error: Exception) {
            Result.failure(LlmException(LlmErrorKind.Network, "Connection failed: ${error.message}"))
        }
    }

    private fun describe(error: LlmException): String = when (error.kind) {
        LlmErrorKind.NotConfigured -> NotConfiguredMessage
        LlmErrorKind.Unauthorized -> "API key rejected"
        LlmErrorKind.RateLimited -> "Rate limited by the LLM endpoint"
        LlmErrorKind.Timeout -> "Connection timed out"
        LlmErrorKind.Http -> "HTTP ${error.httpStatus ?: "?"}: ${error.message}"
        LlmErrorKind.Network -> "Could not reach the endpoint: ${error.message}"
        LlmErrorKind.InvalidResponse -> "Unexpected response from the endpoint"
    }

    private companion object {
        const val ConnectionTestPrompt = "Reply with the single word OK."
        const val ConnectionTestTimeoutMs = 30_000L
        const val MaxReplyChars = 80
        const val NotConfiguredMessage = "Configure URL, model and API key first"
    }
}
