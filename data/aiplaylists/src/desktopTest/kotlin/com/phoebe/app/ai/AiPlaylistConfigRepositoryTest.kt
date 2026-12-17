package com.phoebe.app.ai

import app.cash.sqldelight.db.SqlDriver
import com.phoebe.app.ai.llm.LlmChatClient
import com.phoebe.app.ai.llm.LlmErrorKind
import com.phoebe.app.ai.llm.LlmException
import com.phoebe.app.data.AppSettingsRepository
import com.phoebe.app.data.db.phoebeDatabaseFromDriver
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
    ) : SecureCredentialStore {
        val values = mutableMapOf<SecureCredentialKey, String>()

        override suspend fun read(key: SecureCredentialKey): String? = values[key]

        override suspend fun write(key: SecureCredentialKey, value: String) {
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
        assertTrue(repo.saveApiKey("  sk-test-123  "))
        assertTrue(repo.currentSettings().apiKeyConfigured)
        assertEquals("sk-test-123", store.values[SecureCredentialKey.AiPlaylistApiKey])

        repo.clearApiKey()
        assertFalse(repo.currentSettings().apiKeyConfigured)
        assertFalse(store.values.containsKey(SecureCredentialKey.AiPlaylistApiKey))
    }

    @Test
    fun saveApiKeyWithBlankKeyClearsExistingKey() = runTest {
        val store = InMemorySecureCredentialStore()
        val (repo, _) = fixture(store = store)
        repo.saveApiKey("old-key")

        repo.saveApiKey("   ")

        assertFalse(repo.currentSettings().apiKeyConfigured)
        assertFalse(store.values.containsKey(SecureCredentialKey.AiPlaylistApiKey))
    }

    @Test
    fun unavailableStoreRejectsWriteAndKeepsFlagFalse() = runTest {
        val store = InMemorySecureCredentialStore(
            availability = SecureCredentialAvailability(
                status = ListenBrainzCredentialStorageStatus.Unavailable,
                description = "Unavailable",
            ),
        )
        val (repo, _) = fixture(store = store)

        assertFalse(repo.saveApiKey("sk-test"))
        assertFalse(repo.currentSettings().apiKeyConfigured)
        assertFalse(store.values.containsKey(SecureCredentialKey.AiPlaylistApiKey))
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
    fun testConnectionFailsWithNotConfiguredWhenNothingIsSet() = runTest {
        val (repo, _) = fixture()

        val result = repo.testConnection()

        assertTrue(result.isFailure)
        assertEquals(LlmErrorKind.NotConfigured, (result.exceptionOrNull() as LlmException).kind)
    }
}
