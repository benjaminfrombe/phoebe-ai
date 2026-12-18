package com.phoebe.app.ai.engine

import com.phoebe.app.domain.Track
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryCandidateRetrieverTest {

    // ---------------------------------------------------------------- fake source

    private class FakeSource(
        private val tracks: List<Track>,
        private val vocab: AiVocabulary,
        private val nearestMap: Map<String, List<Pair<String, Double>>> = emptyMap(),
        private val searchResults: Map<String, List<Track>> = emptyMap(),
        private val tagResults: Map<Pair<AiTagKind, String>, List<Track>> = emptyMap(),
    ) : AiLibrarySource {
        override suspend fun allTracks(): List<Track> = tracks
        override suspend fun vocabulary(): AiVocabulary = vocab

        override suspend fun searchTracks(query: String, limit: Int): List<Track> {
            val q = LibraryCandidateRetriever.normalize(query)
            for ((key, value) in searchResults) {
                if (q.contains(LibraryCandidateRetriever.normalize(key))) return value.take(limit)
            }
            return tracks
                .filter {
                    LibraryCandidateRetriever.normalize(it.title).contains(q) ||
                        LibraryCandidateRetriever.normalize(it.artist).contains(q)
                }
                .take(limit)
        }

        override suspend fun nearest(trackId: String, limit: Int, maxDistance: Double): List<AiScoredTrack> =
            (nearestMap[trackId] ?: emptyList())
                .filter { it.second <= maxDistance }
                .take(limit)
                .map { (id, d) -> AiScoredTrack(tracks.first { it.id == id }, d) }

        override suspend fun tracksByTag(kind: AiTagKind, value: String, limit: Int): List<Track> {
            tagResults[kind to value]?.let { return it.take(limit) }
            return tracks
                .filter {
                    when (kind) {
                        AiTagKind.Genre -> it.genre?.equals(value, ignoreCase = true) == true
                        AiTagKind.Mood -> it.mood?.equals(value, ignoreCase = true) == true
                        AiTagKind.Style -> it.style?.equals(value, ignoreCase = true) == true
                    }
                }
                .take(limit)
        }
    }

    // ---------------------------------------------------------------- fixtures

    private fun track(
        id: String,
        title: String,
        artist: String,
        year: Int? = null,
        genre: String? = null,
        mood: String? = null,
        style: String? = null,
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        album = "Album $id",
        durationMs = 200_000L,
        streamUrl = "stream://$id",
        downloadUrl = "download://$id",
        year = year,
        genre = genre,
        mood = mood,
        style = style,
    )

    private val library = listOf(
        track("sh1", "Sexual Healing", "Marvin Gaye", 1982, genre = "Soul", mood = "Sensual"),
        track("sh2", "Let's Get It On", "Marvin Gaye", 1973, genre = "Soul"),
        track("sh3", "Ain't No Mountain High Enough", "Marvin Gaye", 1967, genre = "Soul"),
        track("dp1", "One More Time", "Daft Punk", 2000, genre = "Dance", style = "Filter House"),
        track("dp2", "Around the World", "Daft Punk", 1997, genre = "Dance"),
        track("dp3", "Get Lucky", "Daft Punk", 2013, genre = "Dance", mood = "Party/Celebratory"),
        track("dp4", "Harder Better Faster Stronger", "Daft Punk", 2001, genre = "Dance"),
        track("home1", "Home", "Edward Sharpe", 2009, genre = "Folk"),
        track("home2", "Home", "Daughter", 2013, genre = "Indie"),
        track("st1", "Alors On Danse", "Stromae", 2010, genre = "Dance"),
        track("st2", "Papaoutai", "Stromae", 2013, genre = "Dance"),
        track("nir1", "Smells Like Teen Spirit", "Nirvana", 1991, genre = "Rock", mood = "Aggressive"),
        track("sou1", "Black Hole Sun", "Soundgarden", 1994, genre = "Rock"),
        track("oas1", "Wonderwall", "Oasis", 1995, genre = "Rock"),
        track("gre1", "Boulevard of Broken Dreams", "Green Day", 2004, genre = "Rock"),
        track("unk1", "Rock of Ages Unknown Year", "Unknown Rockers", null, genre = "Rock"),
        track("n1", "Groove Me", "Tower of Power", 1983, genre = "Funk"),
        track("n2", "Superstition", "Stevie Wonder", 1972, genre = "Funk"),
        track("n3", "Lovely Day", "Bill Withers", 1977, genre = "Soul"),
        track("hh1", "Nuthin' But a G Thang", "Dr. Dre", 1992, genre = "Hip-Hop"),
        track("hh2", "Juicy", "The Notorious B.I.G.", 1994, genre = "Hip-Hop"),
        track("hh3", "Gin and Juice", "Snoop Dogg", 1993, genre = "Hip-Hop"),
        track("hh4", "California Love", "2Pac", 1995, genre = "Hip-Hop"),
        track("amb1", "An Ending (Ascent)", "Brian Eno", 1983, genre = "Ambient", mood = "Calm"),
        track("amb2", "Avril 14th", "Aphex Twin", 2001, genre = "Ambient", mood = "Calm"),
        track("jaz1", "Take Five", "Dave Brubeck", 1959, genre = "Jazz", mood = "Relaxed"),
        track("jaz2", "So What", "Miles Davis", 1959, genre = "Jazz"),
        track("par1", "Celebration", "Kool and The Gang", 1980, genre = "Funk", mood = "Party/Celebratory"),
        track("par2", "September", "Earth Wind and Fire", 1978, genre = "Funk", mood = "Party/Celebratory"),
        track("mel1", "Nobody Gets Me", "Sad Singer", 2019, genre = "Pop", mood = "Melancholy"),
        track("c01", "Crowd Song 01", "The Crowd", 1990, genre = "Rock"),
        track("c02", "Crowd Song 02", "The Crowd", 1991, genre = "Rock"),
        track("c03", "Crowd Song 03", "The Crowd", 1992, genre = "Rock"),
        track("c04", "Crowd Song 04", "The Crowd", 1993, genre = "Rock"),
        track("c05", "Crowd Song 05", "The Crowd", 1994, genre = "Rock"),
        track("c06", "Crowd Song 06", "The Crowd", 1995, genre = "Rock"),
        track("c07", "Crowd Song 07", "The Crowd", 1996, genre = "Rock"),
        track("c08", "Crowd Song 08", "The Crowd", 1997, genre = "Rock"),
        track("c09", "Crowd Song 09", "The Crowd", 1998, genre = "Rock"),
        track("c10", "Crowd Song 10", "The Crowd", 1999, genre = "Rock"),
        track("c11", "Crowd Song 11", "The Crowd", 2000, genre = "Rock"),
        track("c12", "Crowd Song 12", "The Crowd", 2001, genre = "Rock"),
        track("o1", "Other Rock One", "Other Band", 1992, genre = "Rock"),
        track("o2", "Other Rock Two", "Another Band", 1996, genre = "Rock"),
        track("o3", "Other Rock Three", "Third Band", 2005, genre = "Rock"),
    )

    private val nearestForSexualHealing = mapOf(
        "sh1" to listOf("n1" to 0.10, "n2" to 0.20, "n3" to 0.05),
    )

    private val broadVocab = AiVocabulary(
        genres = listOf("Rock", "Soul", "Funk", "Jazz", "Hip-Hop", "Ambient", "Dance"),
        moods = listOf("Relaxed", "Calm", "Energetic", "Party/Celebratory", "Melancholy", "Sensual"),
        styles = listOf("Filter House"),
    )

    private fun retriever(source: AiLibrarySource, maxCandidates: Int = 300) =
        LibraryCandidateRetriever(source, maxCandidates = maxCandidates)

    private suspend fun run(
        prompt: String,
        source: AiLibrarySource,
        maxCandidates: Int = 300,
        options: RetrievalOptions = RetrievalOptions(),
    ): Pair<CandidateSet, MutableList<String>> {
        val logs = mutableListOf<String>()
        val set = retriever(source, maxCandidates).retrieve(prompt, options) { logs.add(it) }
        return set to logs
    }

    // ---------------------------------------------------------------- tests

    @Test
    fun slowGroovePromptFindsTitleSeedThenNearestByDistance() = runTest {
        val (set, logs) = run("slow groove songs like Sexual Healing, tempo 80-100 BPM", FakeSource(library, broadVocab, nearestForSexualHealing))

        assertEquals("sh1", set.seeds.firstOrNull()?.id)
        assertEquals("sh1", set.candidates.first().id)
        // Nearest results follow the seed, ordered by distance ascending.
        val ids = set.candidates.map { it.id }
        assertTrue(ids.indexOf("n3") < ids.indexOf("n1"))
        assertTrue(ids.indexOf("n1") < ids.indexOf("n2"))
        assertEquals(0.05, set.distances["n3"])
        assertEquals(0.10, set.distances["n1"])
        // Mood tags from the intent table are used when present in the vocabulary.
        assertTrue(logs.any { it.startsWith("Tag Mood: Relaxed") || it.startsWith("Tag Mood: Sensual") })
        // BPM text did not break anything (no accidental era filter).
        assertTrue(logs.none { it.startsWith("Era:") })
    }

    @Test
    fun artistMatchMakesArtistTracksSeeds() = runTest {
        val (set, _) = run("something like Daft Punk but calmer", FakeSource(library, broadVocab, nearestForSexualHealing))

        assertTrue(set.seeds.isNotEmpty())
        assertTrue(set.seeds.all { it.artist == "Daft Punk" })
        assertEquals(2, set.seeds.size) // up to 2 tracks per requested artist
        assertTrue(set.candidates.any { it.id == "dp1" })
    }

    @Test
    fun cuePhraseFallsBackToSearchWhenTitleNotInLibrary() = runTest {
        val blinding = track("bl1", "Blinding Lights", "The Weeknd", 2019, genre = "Dance")
        val source = FakeSource(
            library,
            broadVocab,
            nearestForSexualHealing,
            searchResults = mapOf("blinding" to listOf(blinding)),
        )
        val (set, _) = run("songs like Blinding Lights", source)

        assertEquals("bl1", set.seeds.firstOrNull()?.id)
        assertTrue(set.candidates.any { it.id == "bl1" })
    }

    @Test
    fun shortTitlesAreNotMatchedFromPrompt() = runTest {
        val (set, _) = run("songs for home", FakeSource(library, broadVocab))

        assertTrue(set.seeds.isEmpty())
    }

    @Test
    fun eraParserHandlesDecadesYearsAndRanges() {
        fun era(prompt: String) = LibraryCandidateRetriever.parseEra(LibraryCandidateRetriever.normalize(prompt))
        assertEquals(LibraryCandidateRetriever.EraRange(1990, 1999), era("90s hip hop party"))
        assertEquals(LibraryCandidateRetriever.EraRange(1980, 1989), era("jaren 80"))
        assertEquals(LibraryCandidateRetriever.EraRange(1970, 1985), era("rock 1970-1985"))
        assertEquals(LibraryCandidateRetriever.EraRange(1994, 1994), era("hits from 1994"))
        assertEquals(LibraryCandidateRetriever.EraRange(1980, 1989), era("'80s classics"))
        assertEquals(LibraryCandidateRetriever.EraRange(1990, 1999), era("90's party"))
        assertEquals(LibraryCandidateRetriever.EraRange(1980, 1989), era("eighties rock"))
    }

    @Test
    fun eraFilterKeepsSeedsAndFiltersOtherKnownYears() = runTest {
        val (set, _) = run("90s rock songs like Sexual Healing", FakeSource(library, broadVocab, nearestForSexualHealing))

        // Seed is never era-filtered (1982 falls outside 1990-1999).
        assertTrue(set.seeds.any { it.id == "sh1" })
        assertTrue(set.candidates.any { it.id == "sh1" })
        // Known-year track outside the era is dropped.
        assertFalse(set.candidates.any { it.id == "gre1" })
        // Known-year tracks inside the era are kept.
        assertTrue(set.candidates.any { it.id == "nir1" })
    }

    @Test
    fun samePromptReturnsIdenticalCandidateIds() = runTest {
        val source = FakeSource(library, broadVocab, nearestForSexualHealing)
        val first = retriever(source).retrieve("90s hip hop party") { }
        val second = retriever(source).retrieve("90s hip hop party") { }

        assertEquals(first.candidates.map { it.id }, second.candidates.map { it.id })
    }

    @Test
    fun fallbackReturnsSampleWithinMaxCandidates() = runTest {
        val (set, _) = run("zzqjxkw completely unmatched prompt", FakeSource(library, broadVocab), maxCandidates = 10)

        assertTrue(set.candidates.isNotEmpty())
        assertTrue(set.candidates.size <= 10)
    }

    @Test
    fun perArtistCapLimitsArtistToEightCandidates() = runTest {
        val (set, _) = run("rock", FakeSource(library, broadVocab))

        val crowdCount = set.candidates.count { it.artist == "The Crowd" }
        assertTrue(crowdCount <= LibraryCandidateRetriever.PER_ARTIST_CAP, "crowd count was $crowdCount")
        assertTrue(set.candidates.any { it.artist != "The Crowd" })
    }

    @Test
    fun dutchPromptWithDiacriticsMatchesArtistAndSynonym() = runTest {
        val (set, logs) = run("rustige muziek à la Stromae", FakeSource(library, broadVocab))

        assertTrue(set.seeds.isNotEmpty())
        assertTrue(set.seeds.all { it.artist == "Stromae" })
        assertTrue(logs.any { it.startsWith("Tag Mood: Relaxed") })
    }

    @Test
    fun calmSynonymMatchesSlashSeparatedVocabularyName() = runTest {
        val vocab = AiVocabulary(
            genres = listOf("Ambient"),
            moods = listOf("Calm/Peaceful", "Gentle", "Relaxed"),
        )
        val calmTracks = listOf(
            track("calm1", "Peaceful One", "Calm Artist", 2001, genre = "Ambient", mood = "Calm/Peaceful"),
            track("calm2", "Peaceful Two", "Other Artist", 2002, genre = "Ambient", mood = "Calm/Peaceful"),
        )
        val source = FakeSource(
            library + calmTracks,
            vocab,
            tagResults = mapOf((AiTagKind.Mood to "Calm/Peaceful") to calmTracks),
        )

        val (set, logs) = run("calm music for the evening", source)

        assertTrue(logs.any { it.startsWith("Tag Mood: Calm/Peaceful") }, "logs were $logs")
        assertTrue(set.candidates.any { it.id == "calm1" })
        assertTrue(set.candidates.any { it.id == "calm2" })
    }

    @Test
    fun artistExpandedGenreTagsFeedCandidates() = runTest {
        val vocab = AiVocabulary(genres = listOf("Jazz"))
        val jazzTracks = listOf(
            track("jz1", "Waltz for Debby", "Bill Evans", 1961),
            track("jz2", "Goodbye Pork Pie Hat", "Charles Mingus", 1959),
        )
        val source = FakeSource(
            library + jazzTracks,
            vocab,
            tagResults = mapOf((AiTagKind.Genre to "Jazz") to jazzTracks),
        )

        val (set, logs) = run("jazz for a rainy afternoon", source)

        assertTrue(logs.any { it.startsWith("Tag Genre: Jazz") })
        assertTrue(set.candidates.any { it.id == "jz1" })
        assertTrue(set.candidates.any { it.id == "jz2" })
    }

    @Test
    fun duplicateTitleAndArtistKeepsOnlyFirstOccurrence() = runTest {
        val dup1 = track("dup1", "Same Song", "Same Artist", 1990, genre = "Rock")
        val dup2 = track("dup2", "Same Song", "Same Artist", 2001, genre = "Rock")
        val source = FakeSource(library + listOf(dup1, dup2), broadVocab)

        val (set, _) = run("rock songs", source)

        assertTrue(set.candidates.any { it.id == "dup1" })
        assertFalse(set.candidates.any { it.id == "dup2" }, "same title+artist must be deduped")
    }

    @Test
    fun duplicateSeedRecordingsKeepLowestIdAndLogOnce() = runTest {
        val recordings = listOf(
            track("s3", "Sexual Healing", "Marvin Gaye", 1982),
            track("s1", "Sexual Healing", "Marvin Gaye", 1982),
            track("s2", "Sexual Healing", "Marvin Gaye", 1982),
        )
        val (set, logs) = run("slow groove songs like Sexual Healing", FakeSource(library + recordings, broadVocab))

        val healingSeeds = set.seeds.filter { it.title == "Sexual Healing" && it.artist == "Marvin Gaye" }
        assertEquals(1, healingSeeds.size, "same song in several recordings must yield one seed")
        assertEquals("s1", healingSeeds.single().id)
        assertEquals(1, logs.count { it.startsWith("Seed: Sexual Healing - Marvin Gaye") })
    }

    @Test
    fun logsContainLibraryAndCandidateSummary() = runTest {
        val (_, logs) = run("slow groove songs like Sexual Healing", FakeSource(library, broadVocab, nearestForSexualHealing))

        assertTrue(logs.first().startsWith("Library: 45 tracks"))
        assertTrue(logs.last().startsWith("Candidates: "))
        assertTrue(logs.any { it.startsWith("Seed: Sexual Healing - Marvin Gaye") })
        assertTrue(logs.any { it.startsWith("Nearest for Sexual Healing: 3 tracks") })
    }

    // ---------------------------------------------------------------- unique artists

    /** 30 artists x 3 tracks; only the first 3 artists carry the Rock genre tag. */
    private val wideLibrary: List<Track> = (1..30).flatMap { artist ->
        (1..3).map { index ->
            track(
                id = "w${artist}_$index",
                title = "Wide Song ${artist}_$index",
                artist = "Wide Artist $artist",
                year = 2000 + index,
                genre = if (artist <= 3) "Rock" else null,
            )
        }
    }
    private val wideVocab = AiVocabulary(genres = listOf("Rock"))

    private fun distinctArtistsIn(set: CandidateSet): Int =
        set.candidates.mapTo(mutableSetOf()) { LibraryCandidateRetriever.normalize(it.artist) }.size

    @Test
    fun uniqueArtistsWidensPoolToTwiceTargetDistinctArtists() = runTest {
        val (set, logs) = run(
            "rock songs",
            FakeSource(wideLibrary, wideVocab),
            options = RetrievalOptions(targetCount = 10, uniqueArtists = true),
        )

        // Goal is 2 x 10 = 20 distinct artists; the library has 30, so at least 20 must be reached.
        val distinct = distinctArtistsIn(set)
        assertTrue(distinct >= 20, "distinct artists in candidates was $distinct")
        assertTrue(logs.any { it.startsWith("Unique artists: ") && it.contains("distinct artists in candidates (goal 20)") }, "logs were $logs")
    }

    @Test
    fun uniqueArtistsCandidatesAreDeterministic() = runTest {
        val source = FakeSource(wideLibrary, wideVocab)
        val first = retriever(source).retrieve("rock songs", RetrievalOptions(targetCount = 10, uniqueArtists = true)) { }
        val second = retriever(source).retrieve("rock songs", RetrievalOptions(targetCount = 10, uniqueArtists = true)) { }

        assertEquals(first.candidates.map { it.id }, second.candidates.map { it.id })
    }

    @Test
    fun uniqueArtistsRankingCapIsTwoPerArtist() = runTest {
        val (set, _) = run(
            "rock songs",
            FakeSource(wideLibrary, wideVocab),
            options = RetrievalOptions(targetCount = 10, uniqueArtists = true),
        )

        val maxPerArtist = set.candidates
            .groupBy { LibraryCandidateRetriever.normalize(it.artist) }
            .maxOf { it.value.size }
        assertTrue(maxPerArtist <= LibraryCandidateRetriever.UNIQUE_PER_ARTIST_CAP, "max per artist was $maxPerArtist")
    }

    @Test
    fun nonUniqueRunKeepsOriginalBehaviorAndSkipsUniqueWidening() = runTest {
        val (set, logs) = run("rock songs", FakeSource(wideLibrary, wideVocab))

        assertTrue(logs.none { it.startsWith("Unique artists:") }, "logs were $logs")
        val maxPerArtist = set.candidates
            .groupBy { LibraryCandidateRetriever.normalize(it.artist) }
            .maxOf { it.value.size }
        assertTrue(maxPerArtist <= LibraryCandidateRetriever.PER_ARTIST_CAP, "max per artist was $maxPerArtist")
        assertTrue(set.candidates.isNotEmpty())
    }

    // ---------------------------------------------------------------- variety (seed + recent demotion)

    @Test
    fun differentSeedsProduceDifferentCandidateOrderForSamePrompt() = runTest {
        val source = FakeSource(library, broadVocab, nearestForSexualHealing)
        val first = retriever(source).retrieve(
            "dance party",
            RetrievalOptions(seed = 1),
        ) { }
        val second = retriever(source).retrieve(
            "dance party",
            RetrievalOptions(seed = 2),
        ) { }

        // Same relevance sources, different ordering: the first candidates differ per seed.
        // (The pools may differ slightly at the edges: the per-artist cap keeps a
        // seed-dependent subset when one artist has more tracks than the cap allows.)
        val firstIds = first.candidates.map { it.id }
        val secondIds = second.candidates.map { it.id }
        assertEquals(firstIds.size, secondIds.size)
        assertTrue(firstIds.take(5) != secondIds.take(5), "ordering did not vary with the seed: seed1=${firstIds.take(8)} seed2=${secondIds.take(8)}")
    }

    @Test
    fun seedZeroKeepsPromptDerivedDeterministicOrder() = runTest {
        val source = FakeSource(library, broadVocab, nearestForSexualHealing)
        val first = retriever(source).retrieve("dance party", RetrievalOptions(seed = 0)) { }
        val second = retriever(source).retrieve("dance party", RetrievalOptions(seed = 0)) { }

        assertEquals(first.candidates.map { it.id }, second.candidates.map { it.id })
    }

    @Test
    fun recentlyUsedTracksAreDemotedToTheEndOfTheCandidateList() = runTest {
        val (baseline, _) = run("dance party", FakeSource(library, broadVocab, nearestForSexualHealing))
        val recent = baseline.candidates.take(3).map { it.id }.toSet()

        val (demoted, logs) = run(
            "dance party",
            FakeSource(library, broadVocab, nearestForSexualHealing),
            options = RetrievalOptions(recentTrackIds = recent),
        )

        val ids = demoted.candidates.map { it.id }
        assertTrue(
            logs.any { it.startsWith("Variety: fresh pool") && it.contains("re-admitted 3 recently-used tracks") },
            "logs were $logs",
        )
        // The recently-used tracks must all sit behind every fresh candidate.
        val lastFreshIndex = ids.indexOfLast { it !in recent }
        val firstRecentIndex = ids.indexOfFirst { it in recent }
        assertTrue(firstRecentIndex == -1 || firstRecentIndex > lastFreshIndex, "ids were $ids")
        // And the recent tracks are still present (demoted, not dropped).
        assertTrue(ids.any { it in recent }, "recent tracks were dropped instead of demoted")
    }
}
