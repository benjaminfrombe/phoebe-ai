package com.phoebe.app.ai

import app.cash.sqldelight.db.SqlDriver
import com.phoebe.app.ai.llm.LlmChatClient
import com.phoebe.app.ai.llm.LlmErrorKind
import com.phoebe.app.ai.llm.LlmException
import com.phoebe.app.data.AppSettingsRepository
import com.phoebe.app.data.db.phoebeDatabaseFromDriver
import com.phoebe.app.domain.AiApiKeySaveResult
import com.phoebe.app.domain.AiApiKeyStorage
import com.phoebe.app.domain.AiPlaylistMode
import com.phoebe.app.domain.AiPlaylistSettings
import com.phoebe.app.domain.ListenBrainzCredentialStorageStatus
import com.phoebe.app.platform.SecureCredentialAvailability
import com.phoebe.app.platform.SecureCredentialKey
import com.phoebe.app.platform.SecureCredentialStore
import com.phoebe.app.testing.newInMemoryPhoebeDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AiPlaylistConfigRepositoryTest {

    private val openDrivers = mutableListOf<SqlDriver>()

    @AfterTest
    fun closeDrivers() {
        openDrivers.forEach { it.close() }
        openDrivers.clear()
    }

    /** Small in-memory [SecureCredentialStore] fake for this test only. */
    private class InMemorySecureCredentialStore(
        override val availability: SecureCredentialAvailability = SecureCredentialAvailability(
            status = ListenBrainzCredentialStorageStatus.PersistentSecure,
            description = "In-memory test store",
        ),
        /** When set, write() throws with this message (simulating a Keychain failure). */
        private val writeError: String? = null,
    ) : SecureCredentialStore {
        val values = mutableMapOf<SecureCredentialKey, String>()

        override suspend fun read(key: SecureCredentialKey): String? = values[key]

        override suspend fun write(key: SecureCredentialKey, value: String) {
            if (writeError != null) throw IllegalStateException(writeError)
            values[key] = value
        }

        override suspend fun delete(key: SecureCredentialKey) {
            values.remove(key)
        }
    }

    private fun mockClient(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): LlmChatClient = LlmChatClient(
        HttpClient(MockEngine(handler)) { install(HttpTimeout) },
    )

    private fun jsonRespond(body: String): suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData =
        { respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json")) }

    /** Builds a fresh repository; [AppSettingsRepository] starts at AppSettings.Default until
     * restore() is called, mirroring app startup. */
    private fun fixture(
        store: InMemorySecureCredentialStore = InMemorySecureCredentialStore(),
        client: LlmChatClient = mockClient(jsonRespond("""{"choices":[]}""")),
    ): Triple<AiPlaylistConfigRepository, AppSettingsRepository, SqlDriver> {
        val (db, d) = newInMemoryPhoebeDatabase()
        openDrivers += d
        val settingsRepository = AppSettingsRepository(db)
        return Triple(
            AiPlaylistConfigRepository(settingsRepository, store, client),
            settingsRepository,
            d,
        )
    }

    @Test
    fun saveApiKeyStoresKeyInSecureStoreAndTogglesFlag() = runTest {
        val store = InMemorySecureCredentialStore()
        val (repo, _) = fixture(client = mockClient(jsonRespond("""{"choices":[]}""")), store = store)

        assertFalse(repo.currentSettings().apiKeyConfigured)
        assertEquals(AiApiKeySaveResult.Stored, repo.saveApiKey("  sk-test-123  "))
        assertEquals(AiApiKeyStorage.Secure, repo.apiKeyStorage.first())
        assertTrue(repo.currentSettings().apiKeyConfigured)
        assertEquals("sk-test-123", store.values[SecureCredentialKey.AiPlaylistApiKey])

        repo.clearApiKey()
        assertEquals(AiApiKeyStorage.None, repo.apiKeyStorage.first())
        assertFalse(repo.currentSettings().apiKeyConfigured)
        assertFalse(store.values.containsKey(SecureCredentialKey.AiPlaylistApiKey))
    }

    @Test
    fun saveApiKeyWithBlankKeyClearsExistingKey() = runTest {
        val store = InMemorySecureCredentialStore()
        val (repo, _) = fixture(store = store)
        assertEquals(AiApiKeySaveResult.Stored, repo.saveApiKey("old-key"))

        val result = repo.saveApiKey("   ")

        assertEquals(AiApiKeySaveResult.Rejected, result)
        assertEquals(AiApiKeyStorage.None, repo.apiKeyStorage.first())
        assertFalse(repo.currentSettings().apiKeyConfigured)
        assertFalse(store.values.containsKey(SecureCredentialKey.AiPlaylistApiKey))
    }

    @Test
    fun failedSecureWriteKeepsKeyInMemoryForSession() = runTest {
        val store = InMemorySecureCredentialStore(
            writeError = "Unable to store aiPlaylistApiKey in the iOS Keychain (OSStatus -34018).",
        )
        val (repo, _) = fixture(store = store)
        repo.setEnabled(true)
        repo.setBaseUrl("https://llm.example.test/v1")
        repo.setModel("test-model")

        val result = repo.saveApiKey("sk-session-key")

        assertEquals(AiApiKeySaveResult.SessionOnly("Unable to store aiPlaylistApiKey in the iOS Keychain (OSStatus -34018)."), result)
        val storage = repo.apiKeyStorage.first()
        assertTrue(storage is AiApiKeyStorage.SessionOnly)
        assertTrue(storage.reason.contains("OSStatus -34018"))
        assertTrue(repo.currentSettings().apiKeyConfigured)
        assertFalse(store.values.containsKey(SecureCredentialKey.AiPlaylistApiKey))
        val endpoint = repo.endpoint()
        assertNotNull(endpoint)
        assertEquals("sk-session-key", endpoint.apiKey)
    }

    @Test
    fun clearApiKeyClearsSessionKeyToo() = runTest {
        val store = InMemorySecureCredentialStore(writeError = "Keychain write failed")
        val (repo, _) = fixture(store = store)
        repo.setEnabled(true)
        repo.setBaseUrl("https://llm.example.test/v1")
        repo.setModel("test-model")
        assertEquals(AiApiKeySaveResult.SessionOnly("Keychain write failed"), repo.saveApiKey("sk-session-key"))
        assertNotNull(repo.endpoint())

        repo.clearApiKey()

        assertEquals(AiApiKeyStorage.None, repo.apiKeyStorage.first())
        assertNull(repo.endpoint())
        assertFalse(repo.hasStoredApiKey())
    }

    @Test
    fun unavailableStoreKeepsKeyInMemoryForSession() = runTest {
        val store = InMemorySecureCredentialStore(
            availability = SecureCredentialAvailability(
                status = ListenBrainzCredentialStorageStatus.Unavailable,
                description = "Unavailable",
            ),
        )
        val (repo, _) = fixture(store = store)
        repo.setEnabled(true)
        repo.setBaseUrl("https://llm.example.test/v1")
        repo.setModel("test-model")

        val result = repo.saveApiKey("sk-test")

        assertTrue(result is AiApiKeySaveResult.SessionOnly)
        assertEquals(AiApiKeyStorage.SessionOnly("Secure storage is unavailable on this device"), repo.apiKeyStorage.first())
        assertTrue(repo.currentSettings().apiKeyConfigured)
        assertFalse(store.values.containsKey(SecureCredentialKey.AiPlaylistApiKey))
        assertEquals("sk-test", repo.endpoint()?.apiKey)
    }

    @Test
    fun endpointIsNullUntilFullyConfigured() = runTest {
        val (repo, _) = fixture()

        assertNull(repo.endpoint(), "empty settings must not produce an endpoint")

        repo.setEnabled(true)
        assertNull(repo.endpoint(), "enabled alone is not enough")

        repo.setBaseUrl("https://llm.example.test/v1")
        assertNull(repo.endpoint(), "missing model is not enough")

        repo.setModel("test-model")
        assertNull(repo.endpoint(), "missing key is not enough")

        repo.saveApiKey("sk-test")
        val endpoint = repo.endpoint()
        assertNotNull(endpoint)
        assertEquals("https://llm.example.test/v1", endpoint.baseUrl)
        assertEquals("sk-test", endpoint.apiKey)
        assertEquals("test-model", endpoint.model)
    }

    @Test
    fun baseUrlNormalizationStripsWhitespaceAndTrailingSlashes() = runTest {
        val (repo, _) = fixture()

        repo.setEnabled(true)
        repo.setBaseUrl("  https://llm.example.test/v1///  ")
        repo.setModel("test-model")
        repo.saveApiKey("sk-test")

        val endpoint = repo.endpoint()
        assertNotNull(endpoint)
        assertEquals("https://llm.example.test/v1", endpoint.baseUrl)
    }

    @Test
    fun targetTrackCountIsNormalizedOnSave() = runTest {
        val (repo, _) = fixture()

        repo.setTargetTrackCount(999)
        assertEquals(AiPlaylistSettings.MaxTargetTrackCount, repo.currentSettings().targetTrackCount)

        repo.setTargetTrackCount(1)
        assertEquals(AiPlaylistSettings.MinTargetTrackCount, repo.currentSettings().targetTrackCount)
    }

    @Test
    fun settersPersistThroughSettingsRepository() = runTest {
        val (repo, settingsRepository, _) = fixture()

        repo.setEnabled(true)
        repo.setBaseUrl("https://llm.example.test/v1")
        repo.setModel("test-model")
        repo.setMode(AiPlaylistMode.Deep)
        repo.setTargetTrackCount(55)

        val ai = settingsRepository.settings.value.aiPlaylists
        assertTrue(ai.enabled)
        assertEquals("https://llm.example.test/v1", ai.baseUrl)
        assertEquals("test-model", ai.model)
        assertEquals(AiPlaylistMode.Deep, ai.mode)
        assertEquals(55, ai.targetTrackCount)
    }

    @Test
    fun uniqueArtistsPersistsThroughSettingsRepository() = runTest {
        val (repo, settingsRepository, _) = fixture()

        repo.setUniqueArtists(true)
        assertTrue(repo.currentSettings().uniqueArtists)
        assertTrue(settingsRepository.settings.value.aiPlaylists.uniqueArtists)

        repo.setUniqueArtists(false)
        assertFalse(repo.currentSettings().uniqueArtists)
        assertFalse(settingsRepository.settings.value.aiPlaylists.uniqueArtists)
    }

    @Test
    fun settingsFlowEmitsAiPlaylistSettings() = runTest {
        val (repo, _) = fixture()

        repo.setEnabled(true)
        repo.setBaseUrl("https://llm.example.test/v1")

        val emitted = repo.settings.first()
        assertTrue(emitted.enabled)
        assertEquals("https://llm.example.test/v1", emitted.baseUrl)
    }

    @Test
    fun apiKeyConfiguredSurvivesDatabaseRoundTrip() = runTest {
        val (repo, _) = fixture()
        repo.saveApiKey("sk-test")
        repo.setEnabled(true)
        repo.setBaseUrl("https://llm.example.test/v1")
        repo.setModel("test-model")
        val database = openDrivers.single().let { phoebeDatabaseFromDriver(it) }

        val reopened = AppSettingsRepository(database)
        reopened.restore()

        val ai = reopened.settings.value.aiPlaylists
        assertTrue(ai.apiKeyConfigured)
        assertTrue(ai.enabled)
        assertEquals("https://llm.example.test/v1", ai.baseUrl)
        assertEquals("test-model", ai.model)
        assertEquals(AiPlaylistMode.Curate, ai.mode)
        assertEquals(AiPlaylistSettings.DefaultTargetTrackCount, ai.targetTrackCount)
    }

    @Test
    fun testConnectionReturnsTrimmedReplyAndCapsLength() = runTest {
        val longReply = "y".repeat(120)
        var requestBody = ""
        val client = mockClient { request ->
            requestBody = when (val content = request.body) {
                is io.ktor.http.content.OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
                else -> content.toString()
            }
            respond(
                """{"choices":[{"message":{"content":"  $longReply  "}}]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val (repo, _) = fixture(client = client)
        repo.setEnabled(true)
        repo.setBaseUrl("https://llm.example.test/v1")
        repo.setModel("test-model")
        repo.saveApiKey("sk-test")

        val result = repo.testConnection()

        assertTrue(result.isSuccess)
        assertEquals(longReply.take(80), result.getOrNull())
        assertTrue(requestBody.contains("Reply with the single word OK."))
    }

    @Test
    fun testConnectionMapsUnauthorizedToApiKeyRejected() = runTest {
        val client = mockClient {
            respond(
                """{"error":{"message":"invalid key"}}""",
                status = HttpStatusCode.Unauthorized,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val (repo, _) = fixture(client = client)
        repo.setEnabled(true)
        repo.setBaseUrl("https://llm.example.test/v1")
        repo.setModel("test-model")
        repo.saveApiKey("bad-key")

        val result = repo.testConnection()

        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as LlmException
        assertEquals(LlmErrorKind.Unauthorized, error.kind)
        assertEquals("API key rejected", error.message)
    }

    @Test
    fun testConnectionSurfacesTruncatedReasoningResponseInsteadOfGenericError() = runTest {
        var requestBody = ""
        val client = mockClient { request ->
            requestBody = when (val content = request.body) {
                is io.ktor.http.content.OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
                else -> content.toString()
            }
            respond(
                """{"choices":[{"message":{"content":""},"finish_reason":"length"}]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val (repo, _) = fixture(client = client)
        repo.setEnabled(true)
        repo.setBaseUrl("https://llm.example.test/v1")
        repo.setModel("test-model")
        repo.saveApiKey("sk-test")

        val result = repo.testConnection()

        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as LlmException
        assertEquals(LlmErrorKind.InvalidResponse, error.kind)
        assertTrue(error.message!!.contains("finish_reason=length"), "detail must reach the UI: ${error.message}")
        // The test budget must leave room for reasoning models to think before answering.
        assertTrue(requestBody.contains(""""max_tokens":256"""), "request must carry the raised budget: $requestBody")
    }

    @Test
    fun testConnectionFailsWithNotConfiguredWhenNothingIsSet() = runTest {
        val (repo, _) = fixture()

        val result = repo.testConnection()

        assertTrue(result.isFailure)
        assertEquals(LlmErrorKind.NotConfigured, (result.exceptionOrNull() as LlmException).kind)
    }
}
