package com.phoebe.app.ai

import com.phoebe.app.ai.llm.LlmChatClient
import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.ai.llm.LlmErrorKind
import com.phoebe.app.ai.llm.LlmException
import com.phoebe.app.ai.llm.LlmMessage
import com.phoebe.app.ai.llm.LlmRole
import com.phoebe.app.data.AppSettingsRepository
import com.phoebe.app.domain.AiApiKeySaveResult
import com.phoebe.app.domain.AiApiKeyStorage
import com.phoebe.app.domain.AiPlaylistMode
import com.phoebe.app.domain.AiPlaylistSettings
import com.phoebe.app.platform.SecureCredentialKey
import com.phoebe.app.platform.SecureCredentialStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.concurrent.Volatile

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

    private val mutableApiKeyStorage = MutableStateFlow<AiApiKeyStorage>(AiApiKeyStorage.None)

    /** Where the API key currently lives: nowhere, secure storage, or session memory only. */
    val apiKeyStorage: StateFlow<AiApiKeyStorage> = mutableApiKeyStorage.asStateFlow()

    /** Key held in memory when the secure store write fails; never persisted, lost on restart. */
    @Volatile
    private var sessionApiKey: String? = null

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

    suspend fun setUniqueArtists(enabled: Boolean) {
        appSettingsRepository.updateAiPlaylistSettings { it.copy(uniqueArtists = enabled) }
    }

    /** Track ids used by recent AI playlists (for cross-generation variety). */
    fun recentTrackIds(): List<String> = currentSettings().recentTrackIds

    /** Appends the ids of a freshly generated playlist to the rolling recent list (cap 400). */
    suspend fun recordGeneratedTracks(trackIds: List<String>) {
        if (trackIds.isEmpty()) return
        appSettingsRepository.updateAiPlaylistSettings { settings ->
            settings.copy(recentTrackIds = (settings.recentTrackIds + trackIds).distinct().takeLast(400))
        }
    }

    /**
     * Stores the key in secure storage and sets `apiKeyConfigured = true`. When the secure store
     * write fails (or storage is unavailable) the key is kept in memory for the current app
     * session only and [AiApiKeySaveResult.SessionOnly] is returned; the key is never written
     * anywhere else. Blank key = [clearApiKey], returning [AiApiKeySaveResult.Rejected].
     */
    suspend fun saveApiKey(apiKey: String): AiApiKeySaveResult {
        val normalized = apiKey.trim()
        if (normalized.isEmpty()) {
            clearApiKey()
            return AiApiKeySaveResult.Rejected
        }
        val failureReason: String? = if (!secureCredentialStore.availability.canWrite) {
            "Secure storage is unavailable on this device"
        } else {
            try {
                secureCredentialStore.write(SecureCredentialKey.AiPlaylistApiKey, normalized)
                null
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                error.message ?: "Secure storage write failed"
            }
        }
        if (failureReason != null) {
            sessionApiKey = normalized
            mutableApiKeyStorage.value = AiApiKeyStorage.SessionOnly(failureReason)
            appSettingsRepository.updateAiPlaylistSettings { it.copy(apiKeyConfigured = true) }
            return AiApiKeySaveResult.SessionOnly(failureReason)
        }
        sessionApiKey = null
        mutableApiKeyStorage.value = AiApiKeyStorage.Secure
        appSettingsRepository.updateAiPlaylistSettings { it.copy(apiKeyConfigured = true) }
        return AiApiKeySaveResult.Stored
    }

    /** Removes the stored and session key and flips `apiKeyConfigured` back to false. */
    suspend fun clearApiKey() {
        sessionApiKey = null
        mutableApiKeyStorage.value = AiApiKeyStorage.None
        secureCredentialStore.delete(SecureCredentialKey.AiPlaylistApiKey)
        appSettingsRepository.updateAiPlaylistSettings { it.copy(apiKeyConfigured = false) }
    }

    /** The stored key, or null when none / blank. */
    private suspend fun storedApiKey(): String? =
        secureCredentialStore.read(SecureCredentialKey.AiPlaylistApiKey)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** The key that endpoint() should use: the session key when present, else the stored key. */
    private suspend fun effectiveApiKey(): String? = sessionApiKey ?: storedApiKey()

    /** True when an API key is available (stored in secure storage or held for this session). */
    suspend fun hasStoredApiKey(): Boolean = effectiveApiKey() != null

    /** Null unless enabled, baseUrl, model and an available key are all present. */
    suspend fun endpoint(): LlmEndpoint? {
        val current = currentSettings()
        if (!current.enabled || current.baseUrl.isBlank() || current.model.isBlank()) return null
        if (!current.apiKeyConfigured) return null
        val apiKey = effectiveApiKey() ?: return null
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
                // Reasoning models spend tokens on hidden reasoning before answering; a tiny
                // budget (the old 8) makes them return empty content with finish_reason=length.
                maxTokens = ConnectionTestMaxTokens,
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
        // Surface the client's detail (e.g. truncated-by-reasoning) instead of a generic string.
        LlmErrorKind.InvalidResponse -> error.message ?: "Unexpected response from the endpoint"
    }

    private companion object {
        const val ConnectionTestPrompt = "Reply with the single word OK."
        const val ConnectionTestMaxTokens = 256
        const val ConnectionTestTimeoutMs = 30_000L
        const val MaxReplyChars = 80
        const val NotConfiguredMessage = "Configure URL, model and API key first"
    }
}
