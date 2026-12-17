package com.phoebe.app.ai.eval

import com.phoebe.app.ai.engine.AiPlaylistEngine
import com.phoebe.app.ai.engine.LibraryCandidateRetriever
import com.phoebe.app.ai.llm.LlmChatClient
import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.ai.plex.PlexAiLibrarySource
import com.phoebe.app.data.PlexClient
import com.phoebe.app.domain.MusicLibrary
import com.phoebe.app.domain.PlexServer
import com.phoebe.app.domain.PlexSession
import com.phoebe.app.platform.createPlatformHttpClient

/**
 * Shared fixtures for env-driven integration tests against the REAL Plex server and the
 * REAL LLM endpoint (PHOEBE_TEST_* variables). Returns null (caller prints SKIPPED) when the
 * credentials are absent, so CI without the env file stays green.
 */
object RealServerFixtures {

    class Fixtures(
        val plexClient: PlexClient,
        val server: PlexServer,
        val library: MusicLibrary,
        val token: String,
        val session: PlexSession,
        val source: PlexAiLibrarySource,
        val llm: LlmChatClient,
        val endpoint: LlmEndpoint,
        val engine: AiPlaylistEngine,
    ) {
        val retriever: LibraryCandidateRetriever = LibraryCandidateRetriever(source)
    }

    /** Builds the full fixture set, or null when any required env var is missing. */
    fun fromEnv(): Fixtures? {
        val plexUrl = System.getenv("PHOEBE_TEST_PLEX_URL")?.trim().orEmpty()
        val plexToken = System.getenv("PHOEBE_TEST_PLEX_TOKEN")?.trim().orEmpty()
        val plexSection = System.getenv("PHOEBE_TEST_PLEX_SECTION")?.trim().orEmpty()
        val plexMachineId = System.getenv("PHOEBE_TEST_PLEX_MACHINE_ID")?.trim().orEmpty()
        val llmUrl = System.getenv("PHOEBE_TEST_LLM_URL")?.trim().orEmpty()
        val llmKey = System.getenv("PHOEBE_TEST_LLM_KEY")?.trim().orEmpty()
        val llmModel = System.getenv("PHOEBE_TEST_LLM_MODEL")?.trim().orEmpty()
        if (plexUrl.isBlank() || plexToken.isBlank() || plexSection.isBlank() ||
            llmUrl.isBlank() || llmKey.isBlank() || llmModel.isBlank()
        ) {
            println("SKIPPED: PHOEBE_TEST_PLEX_* / PHOEBE_TEST_LLM_* env vars not set")
            return null
        }
        val server = PlexServer(
            id = plexMachineId.ifBlank { "phoebe-test-server" },
            name = "phoebe-test",
            uri = plexUrl,
            owned = true,
            connectionUris = listOf(plexUrl),
            accessToken = plexToken,
        )
        val library = MusicLibrary(key = plexSection, title = "phoebe-test-library")
        val session = PlexSession(
            token = plexToken,
            selectedServer = server,
            selectedLibrary = library,
        )
        val plexClient = PlexClient.withoutResolver(createPlatformHttpClient())
        val source = PlexAiLibrarySource(plexClient, sessionProvider = { session })
        val llm = LlmChatClient(createPlatformHttpClient())
        val endpoint = LlmEndpoint(baseUrl = llmUrl, apiKey = llmKey, model = llmModel)
        val retriever = LibraryCandidateRetriever(source)
        val engine = AiPlaylistEngine(llm, source, retriever)
        return Fixtures(
            plexClient = plexClient,
            server = server,
            library = library,
            token = plexToken,
            session = session,
            source = source,
            llm = llm,
            endpoint = endpoint,
            engine = engine,
        )
    }
}
