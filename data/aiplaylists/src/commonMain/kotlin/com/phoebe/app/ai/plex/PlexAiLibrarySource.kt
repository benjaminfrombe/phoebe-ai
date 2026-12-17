package com.phoebe.app.ai.plex

import com.phoebe.app.ai.engine.AiLibrarySource
import com.phoebe.app.ai.engine.AiScoredTrack
import com.phoebe.app.ai.engine.AiTagKind
import com.phoebe.app.ai.engine.AiVocabulary
import com.phoebe.app.data.PlexClient
import com.phoebe.app.data.PlexTagKind
import com.phoebe.app.data.PlexTagValue
import com.phoebe.app.domain.MusicLibrary
import com.phoebe.app.domain.PlexServer
import com.phoebe.app.domain.PlexSession
import com.phoebe.app.domain.Track
import com.phoebe.app.domain.isPlex
import com.phoebe.app.domain.serverAuthToken
import com.phoebe.app.platform.PhoebeLog
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Thrown when AI playlists cannot run because the current session is not a usable Plex setup. */
class AiLibraryUnavailableException(message: String) : Exception(message)

/**
 * [AiLibrarySource] backed by a Plex Media Server: full library listing, tag vocabularies,
 * tag-filtered track listings, sonically similar tracks and free-text search.
 *
 * The full-track listing and the tag vocabulary are each cached for [CacheTtlMillis] per server
 * and library; concurrent callers share one in-flight load per cache entry via a mutex.
 */
class PlexAiLibrarySource(
    private val plexClient: PlexClient,
    private val sessionProvider: suspend () -> PlexSession?,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : AiLibrarySource {
    // ---- Public API -----------------------------------------------------------

    /** Number of tracks in the cached library listing, or null when no library is loaded yet. */
    fun cachedTrackCount(): Int? = tracksCache?.value?.size

    /** Like [allTracks] but returns only the count; loads the library listing when needed. */
    suspend fun trackCount(): Int = allTracks().size

    /** Drops the cached listing and vocabulary, forcing the next access to refetch. */
    fun invalidate() {
        tracksCache = null
        vocabularyCache = null
    }

    // ---- AiLibrarySource ----------------------------------------------------

    override suspend fun allTracks(): List<Track> {
        val ctx = resolveContext()
        return tracksMutex.withLock {
            val cached = tracksCache
            if (cached?.key == ctx.cacheKey && !cached.isExpired(now())) return cached.value
            val loaded = plexClient.fetchAllLibraryTracks(ctx.server, ctx.library, ctx.token)
            tracksCache = CacheEntry(ctx.cacheKey, loaded, now())
            PhoebeLog.d(Tag) { "loaded ${loaded.size} tracks for '${ctx.library.title}'" }
            loaded
        }
    }

    override suspend fun vocabulary(): AiVocabulary =
        cachedOrLoadVocabulary(resolveContext()).titles()

    override suspend fun searchTracks(query: String, limit: Int): List<Track> {
        val ctx = resolveContext()
        return plexClient.searchLibraryTracks(ctx.server, ctx.library, ctx.token, query, limit)
    }

    override suspend fun nearest(trackId: String, limit: Int, maxDistance: Double): List<AiScoredTrack> {
        val ctx = resolveContext()
        return plexClient.fetchNearestTracks(ctx.server, ctx.token, trackId, limit, maxDistance)
            .map { AiScoredTrack(it.track, it.distance) }
    }

    override suspend fun tracksByTag(kind: AiTagKind, value: String, limit: Int): List<Track> {
        val ctx = resolveContext()
        val entry = cachedOrLoadVocabulary(ctx).map(kind)[value.trim().lowercase()] ?: return emptyList()
        val trackLevel = plexClient.fetchTracksByTag(ctx.server, ctx.library, ctx.token, kind.plexKind(), entry.key, limit)
        if (kind == AiTagKind.Mood) return trackLevel
        return expandByArtist(ctx, kind, entry, trackLevel, limit)
    }

    /**
     * Genre and style tags on Plex live mostly at artist level, so the track-level hits are
     * unioned with all library tracks whose artist carries the tag (case-insensitive, trimmed
     * artist-name match). Track-level hits come first, then the artist-expanded tracks sorted
     * by id; duplicates are removed and the result is capped at [limit].
     */
    private suspend fun expandByArtist(
        ctx: Context,
        kind: AiTagKind,
        entry: TagEntry,
        trackLevel: List<Track>,
        limit: Int,
    ): List<Track> {
        val artists = try {
            plexClient.fetchArtistsByTag(ctx.server, ctx.library, ctx.token, kind.plexKind(), entry.key, limit)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            PhoebeLog.d(Tag) { "${kind.name.lowercase()} artist expansion failed: ${e.message}" }
            emptyList()
        }
        if (artists.isEmpty()) return trackLevel
        val names = artists.mapTo(mutableSetOf()) { it.title.trim().lowercase() }
        val seen = trackLevel.mapTo(mutableSetOf()) { it.id }
        val expanded = allTracks()
            .filter { it.artist.trim().lowercase() in names }
            .filter { seen.add(it.id) }
            .sortedBy { it.id }
        return (trackLevel + expanded).take(limit)
    }

    // ---- Session context ------------------------------------------------------

    private suspend fun resolveContext(): Context {
        val session = sessionProvider() ?: throw AiLibraryUnavailableException(SessionUnavailable)
        if (!session.isPlex()) throw AiLibraryUnavailableException(SessionUnavailable)
        val server = session.selectedServer
        val library = session.selectedLibrary
        val token = session.serverAuthToken()
        if (server == null || library == null || token.isNullOrBlank()) {
            throw AiLibraryUnavailableException(SessionUnavailable)
        }
        return Context(server, library, token)
    }

    private data class Context(val server: PlexServer, val library: MusicLibrary, val token: String) {
        val cacheKey: CacheKey get() = CacheKey(server.id, library.key)
    }

    // ---- Vocabulary -----------------------------------------------------------

    private suspend fun cachedOrLoadVocabulary(ctx: Context): Vocabulary =
        vocabularyMutex.withLock {
            val cached = vocabularyCache
            if (cached?.key == ctx.cacheKey && !cached.isExpired(now())) return cached.value
            fetchVocabularies(ctx).also { vocabularyCache = CacheEntry(ctx.cacheKey, it, now()) }
        }

    private suspend fun fetchVocabularies(ctx: Context): Vocabulary = Vocabulary(
        genres = titleToKeyMap(fetchTagValuesOrNull(ctx, PlexTagKind.Genre)),
        moods = titleToKeyMap(fetchTagValuesOrNull(ctx, PlexTagKind.Mood)),
        styles = titleToKeyMap(fetchTagValuesOrNull(ctx, PlexTagKind.Style)),
    )

    /** A failing vocabulary kind yields an empty list (logged), never an exception. */
    private suspend fun fetchTagValuesOrNull(ctx: Context, kind: PlexTagKind): List<PlexTagValue> =
        try {
            plexClient.fetchLibraryTagValues(ctx.server, ctx.library, ctx.token, kind)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            PhoebeLog.d(Tag) { "${kind.name.lowercase()} vocabulary fetch failed: ${e.message}" }
            emptyList()
        }

    /** Lower-cased title to Plex filter key; first occurrence wins. */
    private fun titleToKeyMap(values: List<PlexTagValue>): Map<String, TagEntry> {
        val map = LinkedHashMap<String, TagEntry>()
        for (value in values) {
            val title = value.title.trim()
            if (title.isEmpty()) continue
            val key = value.key.trim().ifEmpty { title }
            if (!map.containsKey(title.lowercase())) map[title.lowercase()] = TagEntry(title, key)
        }
        return map
    }

    private fun Vocabulary.map(kind: AiTagKind): Map<String, TagEntry> = when (kind) {
        AiTagKind.Genre -> genres
        AiTagKind.Mood -> moods
        AiTagKind.Style -> styles
    }

    private fun Vocabulary.titles(): AiVocabulary = AiVocabulary(
        genres = sortedTitles(genres),
        moods = sortedTitles(moods),
        styles = sortedTitles(styles),
    )

    private fun sortedTitles(map: Map<String, TagEntry>): List<String> =
        map.values.map { it.title }.sortedWith(String.CASE_INSENSITIVE_ORDER)

    private fun AiTagKind.plexKind(): PlexTagKind = when (this) {
        AiTagKind.Genre -> PlexTagKind.Genre
        AiTagKind.Mood -> PlexTagKind.Mood
        AiTagKind.Style -> PlexTagKind.Style
    }

    private class Vocabulary(
        val genres: Map<String, TagEntry>,
        val moods: Map<String, TagEntry>,
        val styles: Map<String, TagEntry>,
    )

    /** A tag as Plex reports it: display [title] and filter [key]. */
    private class TagEntry(val title: String, val key: String)

    private data class CacheKey(val serverId: String, val libraryKey: String)

    private class CacheEntry<T>(val key: CacheKey, val value: T, val loadedAt: Long) {
        fun isExpired(t: Long): Boolean = t - loadedAt >= CacheTtlMillis
    }

    private val tracksMutex = Mutex()
    private val vocabularyMutex = Mutex()

    // All cache state is guarded by the mutexes above; plain vars suffice.
    private var tracksCache: CacheEntry<List<Track>>? = null
    private var vocabularyCache: CacheEntry<Vocabulary>? = null

    companion object {
        /** Cached TTL for library listings and tag vocabularies (30 minutes). */
        const val CacheTtlMillis: Long = 30L * 60L * 1000L

        private const val Tag = "PlexAiLibrarySource"
        private const val SessionUnavailable =
            "AI playlists need a signed-in Plex server with a music library selected."
    }
}