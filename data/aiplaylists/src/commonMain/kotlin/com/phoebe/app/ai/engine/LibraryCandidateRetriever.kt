package com.phoebe.app.ai.engine

import com.phoebe.app.domain.Track

/**
 * Deterministic candidate retriever for curate mode: gathers 30-300 plausible
 * candidates from the library without any LLM call. Same prompt + same library
 * snapshot always yields the same output.
 */
class LibraryCandidateRetriever(
    private val source: AiLibrarySource,
    private val maxCandidates: Int = 300,
    private val maxSeeds: Int = 5,
) : CandidateRetriever {

    override suspend fun retrieve(
        prompt: String,
        options: RetrievalOptions,
        log: (String) -> Unit,
    ): CandidateSet {
        val unique = options.uniqueArtists
        val goal = if (unique) 2 * options.targetCount else Int.MAX_VALUE
        val tracks = source.allTracks()
        val vocab = source.vocabulary()
        log("Library: ${tracks.size} tracks, ${vocab.genres.size} genres, ${vocab.moods.size} moods, ${vocab.styles.size} styles")

        val normPrompt = normalize(prompt)
        val era = parseEra(normPrompt)
        if (era != null) log("Era: ${era.min}-${era.max}")

        // Variety seed: per-generation when provided, prompt-derived otherwise (tests).
        val varietySeed = if (options.seed != 0) options.seed else fnv1a(normPrompt)
        val recent = options.recentTrackIds

        // Tag matching runs BEFORE seed detection: a prompt word already consumed as a
        // genre/mood/style descriptor ("smooth 70's music" -> Smooth mood, 1970s era) must
        // not ALSO become a song-title seed (the D'Angelo song "Smooth" hijacked the slot).
        val matchedTags = collectTags(normPrompt, vocab)
        val matchedTagWords = matchedTags.map { (_, value) -> normalize(value) }.toSet() +
            matchedTags.flatMap { (_, value) -> normalize(value).split(' ') }

        // 2. Seed detection.
        val seeds = LinkedHashMap<String, Track>() // songKey -> representative track (lowest id)
        val requestedArtists = mutableSetOf<String>()

        // a. Title matches. Single-word titles only seed when the word is NOT already
        //    consumed as a tag descriptor (common adjectives like "smooth" would otherwise
        //    seed whatever song happens to carry that title).
        tracks.asSequence()
            .map { it to normalize(it.title) }
            .filter { (_, t) -> t.isNotEmpty() && (t.wordCount() >= 2 || t.length >= 6) }
            .filter { (_, t) -> containsPhrase(normPrompt, t) }
            .filter { (_, t) -> t.wordCount() >= 2 || t !in matchedTagWords }
            .sortedWith(
                compareByDescending<Pair<Track, String>> { (track, _) -> containsPhrase(normPrompt, normalize(track.artist)) }
                    .thenByDescending { (_, t) -> t.length }
                    .thenBy { (track, _) -> track.id },
            )
            .forEach { (track, _) -> addSeed(track, seeds) }

        // b. Artist matches.
        val artistsByName = linkedMapOf<String, MutableList<Track>>()
        for (track in tracks) {
            val name = normalize(track.artist)
            if (name.length >= 4) artistsByName.getOrPut(name) { mutableListOf() }.add(track)
        }
        for ((name, artistTracks) in artistsByName) {
            if (containsPhrase(normPrompt, name)) {
                requestedArtists.add(name)
                artistTracks.sortedBy { it.id }.take(2).forEach { addSeed(it, seeds) }
            }
        }

        // c. Cue phrase fallback.
        val phrase = extractCuePhrase(normPrompt)
        if (phrase != null) {
            val covered = seeds.values.any {
                containsPhrase(phrase, normalize(it.title)) || containsPhrase(phrase, normalize(it.artist))
            }
            if (!covered) {
                source.searchTracks(phrase, 5).firstOrNull()?.let { addSeed(it, seeds) }
            }
        }

        seeds.values.forEach { log("Seed: ${it.title} - ${it.artist}") }

        // 3. Sonic expansion.
        val distances = mutableMapOf<String, Double>()
        val nearestTracks = mutableListOf<Track>()
        for (seed in seeds.values) {
            val scored = source.nearest(seed.id, 50, 0.40)
            var kept = 0
            for (s in scored) {
                val d = s.distance ?: continue
                val existing = distances[s.track.id]
                if (existing == null || d < existing) distances[s.track.id] = d
                if (s.track.id !in seeds && nearestTracks.none { it.id == s.track.id }) {
                    nearestTracks.add(s.track)
                    kept++
                }
            }
            log("Nearest for ${seed.title}: $kept tracks")
        }

        // 4. Tag matching (tags were collected before seed detection; see above).
        val tagHits = LinkedHashMap<String, Int>() // trackId -> number of matched tags
        for ((kind, value) in matchedTags) {
            val byTag = source.tracksByTag(kind, value, 150)
            log("Tag ${kind.name}: $value -> ${byTag.size} tracks")
            for (track in byTag) tagHits[track.id] = (tagHits[track.id] ?: 0) + 1
        }
        val tracksById = tracks.associateBy { it.id }
        // Shuffle within tag tiers with the variety seed: same relevance, different order
        // per generation, so the LLM does not see the exact same list every run.
        val multiTag = seededShuffle(tagHits.filterValues { it >= 2 }.keys.mapNotNull(tracksById::get).sortedBy { it.id }, varietySeed)
        val singleTag = seededShuffle(tagHits.filterValues { it == 1 }.keys.mapNotNull(tracksById::get).sortedBy { it.id }, varietySeed)

        // 6. Ranking.
        val candidates = LinkedHashMap<String, Track>()
        val artistCounts = mutableMapOf<String, Int>()
        val seenSongs = mutableSetOf<String>()
        var seedCount = 0
        var sonicCount = 0
        var tagCount = 0
        var fallbackCount = 0

        fun distinctArtists(): Int = candidates.values.mapTo(mutableSetOf()) { artistKey(it) }.size

        val perArtistCap = if (unique) UNIQUE_PER_ARTIST_CAP else PER_ARTIST_CAP

        fun add(track: Track, exemptFromCap: Boolean, allowRecent: Boolean = false): Boolean {
            if (candidates.size >= maxCandidates) return false
            if (track.id in candidates) return false
            // Variety: recently-used tracks stay out of the pool unless explicitly re-admitted
            // (small-pool fallback); seeds are always admitted (explicit user intent).
            if (!allowRecent && !exemptFromCap && track.id in recent) return false
            // Same song in another recording/album: keep the first (closest/highest ranked).
            if (!seenSongs.add(songKey(track))) return false
            val artist = artistKey(track)
            if (!exemptFromCap && !(unique && artist.isEmpty())) {
                val count = artistCounts[artist] ?: 0
                if (count >= perArtistCap) return false
                artistCounts[artist] = count + 1
            }
            candidates[track.id] = track
            return true
        }

        for (seed in seeds.values) if (add(seed, exemptFromCap = true, allowRecent = true)) seedCount++

        val nearestEra = applyEra(nearestTracks, era)
            .sortedWith(compareBy({ distances[it.id] ?: Double.MAX_VALUE }, { it.id }))
        for (track in nearestEra) if (add(track, exemptFromCap = false)) sonicCount++

        for (track in applyEra(multiTag, era)) if (add(track, exemptFromCap = false)) tagCount++
        for (track in applyEra(singleTag, era)) if (add(track, exemptFromCap = false)) tagCount++

        if (candidates.size < 60 && requestedArtists.isNotEmpty()) {
            for (track in tracks.sortedBy { it.id }) {
                if (normalize(track.artist) in requestedArtists) add(track, exemptFromCap = false)
            }
        }

        // Keyword search on the prompt words: cheap, relevance-ordered widening.
        if (candidates.size < 30) {
            val query = normPrompt.split(' ').filter { it !in STOP_WORDS }.joinToString(" ").trim()
            if (query.isNotEmpty()) {
                for (track in source.searchTracks(query, 50)) add(track, exemptFromCap = false)
            }
        }

        // Unique artists: widen the pool in order of relevance until the distinct-artist
        // goal (2 x target) is met or the sources are exhausted.
        if (unique && distinctArtists() < goal) {
            // a. Tracks of artists that share a matched genre/mood/style tag: the tag hits
            //    concentrate on few artists, but every artist with one matching track is a
            //    plausible candidate source.
            val taggedArtistKeys = tagHits.keys
                .mapNotNull(tracksById::get)
                .mapTo(mutableSetOf()) { artistKey(it) }
            if (taggedArtistKeys.isNotEmpty()) {
                val before = candidates.size
                val pool = seededShuffle(tracks.filter { artistKey(it) in taggedArtistKeys }.sortedBy { it.id }, varietySeed)
                for (track in applyEra(pool, era)) add(track, exemptFromCap = false)
                log("Unique artists: tag-artist expansion +${candidates.size - before} tracks")
            }
        }
        if (unique && distinctArtists() < goal) {
            // b. Extra sonic expansion from the best-ranked candidates whose artist is not
            //    yet a seed: bounded number of extra nearest calls.
            val seedArtistKeys = seeds.values.mapTo(mutableSetOf()) { artistKey(it) }
            val expansionSeeds = candidates.values
                .filter { artistKey(it) !in seedArtistKeys }
                .take(MAX_EXTRA_SONIC_SEEDS)
            var extraCalls = 0
            for (expansionSeed in expansionSeeds) {
                if (distinctArtists() >= goal) break
                val scored = source.nearest(expansionSeed.id, 50, 0.40)
                extraCalls++
                val found = mutableListOf<Pair<Track, Double>>()
                for (s in scored) {
                    val d = s.distance ?: continue
                    if (s.track.id in candidates || s.track.id in seeds) continue
                    val existing = distances[s.track.id]
                    if (existing == null || d < existing) distances[s.track.id] = d
                    found.add(s.track to d)
                }
                val before = candidates.size
                for ((track, _) in found.sortedWith(compareBy({ it.second }, { it.first.id }))) {
                    add(track, exemptFromCap = false)
                }
                log("Unique artists: extra nearest for ${expansionSeed.title}: +${candidates.size - before} tracks")
            }
            if (extraCalls > 0) log("Unique artists: $extraCalls extra sonic expansion calls")
        }
        if (unique && distinctArtists() < goal) {
            // c. Keyword search on the prompt words (also when the pool is already large).
            val query = normPrompt.split(' ').filter { it !in STOP_WORDS }.joinToString(" ").trim()
            if (query.isNotEmpty()) {
                val before = candidates.size
                for (track in source.searchTracks(query, 100)) add(track, exemptFromCap = false)
                log("Unique artists: keyword search +${candidates.size - before} tracks")
            }
        }

        // Last resort: seeded shuffle over the (era-filtered) library. For non-unique
        // requests this is the original fallback; for unique requests it only runs when
        // the distinct-artist goal is still unmet after the relevance-ordered sources.
        // Recently-used tracks are skipped here (add() filters them).
        if (candidates.size < 30 || (unique && distinctArtists() < goal)) {
            val pool = if (era == null) tracks else tracks.filter { it.year == null || it.year in era.min..era.max }
            for (track in seededShuffle(pool, varietySeed)) add(track, exemptFromCap = false)
        }

        // Variety: when the fresh pool is still thin (small library or narrow prompt),
        // re-admit recently-used tracks at the very end so the playlist can still be filled.
        val varietyFloor = maxOf(2 * options.targetCount, 60)
        if (recent.isNotEmpty() && candidates.size < varietyFloor) {
            val pool = if (era == null) tracks else tracks.filter { it.year == null || it.year in era.min..era.max }
            val shuffled = seededShuffle(pool, varietySeed)
            val before = candidates.size
            for (track in shuffled) if (track.id !in recent) add(track, exemptFromCap = false)
            var reAdmitted = 0
            for (track in shuffled) if (track.id in recent && add(track, exemptFromCap = false, allowRecent = true)) reAdmitted++
            log("Variety: fresh pool $before < $varietyFloor; re-admitted $reAdmitted recently-used tracks at the end")
        }

        // Any sample/artist additions after the tagged groups count as fallback.
        fallbackCount = candidates.size - seedCount - sonicCount - tagCount

        log("Candidates: ${candidates.size} (seeds $seedCount, sonic $sonicCount, tag $tagCount, fallback $fallbackCount)")
        if (unique) log("Unique artists: ${distinctArtists()} distinct artists in candidates (goal $goal)")

        return CandidateSet(
            candidates = candidates.values.toList(),
            seeds = seeds.values.toList(),
            distances = distances,
        )
    }

    /**
     * Seeds are deduped by normalized title + artist: the same song in several recordings
     * (different ids) yields one seed, represented by the track with the lowest id.
     */
    private fun addSeed(track: Track, seeds: LinkedHashMap<String, Track>) {
        val key = songKey(track)
        val existing = seeds[key]
        if (existing != null) {
            if (lowerIdFirst(track, existing)) seeds[key] = track
            return
        }
        if (seeds.size >= maxSeeds) return
        seeds[key] = track
    }

    /** True when [candidate] has a lower id than [current] (numeric when both are numeric). */
    private fun lowerIdFirst(candidate: Track, current: Track): Boolean {
        val candidateNum = candidate.id.toLongOrNull()
        val currentNum = current.id.toLongOrNull()
        return when {
            candidateNum != null && currentNum != null -> candidateNum < currentNum
            candidateNum != null -> true
            currentNum != null -> false
            else -> candidate.id < current.id
        }
    }

    private fun songKey(track: Track): String = normalize(track.title) + " - " + normalize(track.artist)

    private fun collectTags(normPrompt: String, vocab: AiVocabulary): List<Pair<AiTagKind, String>> {
        val tags = linkedMapOf<String, Pair<AiTagKind, String>>()
        fun offer(kind: AiTagKind, value: String) {
            if (tags.size >= TAG_CAP) return
            if (kind == AiTagKind.Mood && tags.values.count { it.first == AiTagKind.Mood } >= MAX_MOOD_TAGS) return
            val key = "${kind.name}:" + value.lowercase()
            if (key !in tags) tags[key] = kind to value
        }
        fun vocabEntry(name: String): Pair<AiTagKind, String>? {
            for ((kind, values) in listOf(
                AiTagKind.Genre to vocab.genres,
                AiTagKind.Mood to vocab.moods,
                AiTagKind.Style to vocab.styles,
            )) {
                for (value in values) {
                    if (value.equals(name, ignoreCase = true)) return kind to value
                    // Vocabulary names may be slash compounds ("Calm/Peaceful"); a candidate
                    // matches when any slash-separated part equals it.
                    if (value.split('/').any { it.trim().equals(name, ignoreCase = true) }) return kind to value
                }
            }
            return null
        }

        val allValues = vocab.genres.map { AiTagKind.Genre to it } +
            vocab.moods.map { AiTagKind.Mood to it } +
            vocab.styles.map { AiTagKind.Style to it }
        for ((kind, value) in allValues) {
            val norm = normalize(value)
            if (norm.isNotEmpty() && containsPhrase(normPrompt, norm)) offer(kind, value)
        }
        for ((word, targets) in INTENT_TAGS) {
            if (!containsPhrase(normPrompt, word)) continue
            for (target in targets) {
                val entry = vocabEntry(target) ?: continue
                offer(entry.first, entry.second)
            }
        }
        return tags.values.toList()
    }

    private fun extractCuePhrase(normPrompt: String): String? {
        for (cue in CUES) {
            val padded = " $normPrompt "
            val idx = padded.indexOf(" $cue ")
            if (idx < 0) continue
            var rest = padded.substring(idx + cue.length + 2).trim()
            for (delimiter in DELIMITERS) {
                val d = rest.indexOf(delimiter)
                if (d >= 0) rest = rest.substring(0, d)
            }
            rest = rest.trim()
            if (rest.isNotEmpty()) return rest
        }
        return null
    }

    private fun applyEra(tracks: List<Track>, era: EraRange?): List<Track> {
        if (era == null) return tracks
        val known = tracks.filter { it.year != null && it.year in era.min..era.max }
        if (known.isNotEmpty()) return known
        return tracks.filter { it.year == null }
    }

    private fun String.wordCount(): Int = if (isEmpty()) 0 else split(' ').size

    internal data class EraRange(val min: Int, val max: Int)

    internal companion object {
        internal const val PER_ARTIST_CAP = 4

        /** Per-artist cap during ranking when uniqueArtists is on: keep slots for many artists. */
        internal const val UNIQUE_PER_ARTIST_CAP = 2

        /** Bounded number of extra sonic expansion calls in unique-artist widening. */
        internal const val MAX_EXTRA_SONIC_SEEDS = 12
        internal const val TAG_CAP = 8
        internal const val MAX_MOOD_TAGS = 4

        private val CUES = listOf(
            "in the style of", "in de stijl van", "similar to",
            "a la", "zoals", "like", "als",
        )
        private val DELIMITERS = listOf(", ", ". ", " but ", " maar ", ",", ".", " but", " maar")

        private val STOP_WORDS = setOf(
            "a", "an", "the", "and", "or", "of", "in", "on", "for", "with", "to", "at",
            "like", "some", "songs", "song", "music", "muziek", "nummers", "liedjes",
            "zoals", "maar", "een", "de", "het", "van", "met", "voor", "en", "but",
            "tempo", "bpm", "please", "make", "maak", "playlist", "afspeellijst",
            "that", "die", "wat", "me", "mij", "my",
        )

        /** Intent trigger words mapped to candidate tag names, filtered against the vocabulary at match time. */
        private val RELAXED = listOf(
            "Relaxed", "Calm/Peaceful", "Gentle", "Mellow", "Laid-Back/Mellow", "Soothing",
            "Dreamy", "Delicate", "Warm", "Smooth", "Elegant", "Sophisticated", "Intimate",
        )
        private val ENERGETIC = listOf(
            "Energetic", "Exciting", "Exuberant", "Explosive", "Fiery", "Fierce", "Rousing",
            "Driving", "Intense", "Powerful", "Aggressive", "Bouncy",
        )
        private val PARTY = listOf(
            "Celebratory", "Party/Celebratory", "Fun", "Happy", "Cheerful", "Gleeful",
            "Hedonistic", "Exuberant", "Bouncy", "Sexy",
        )
        private val FOCUS = listOf(
            "Cerebral", "Atmospheric", "Calm/Peaceful", "Hypnotic", "Meditative", "Reflective",
            "Ethereal", "Spacey", "Circular", "Detached",
        )
        private val SAD = listOf(
            "Gloomy", "Bleak", "Bittersweet", "Brooding", "Melancholy", "Sad", "Wistful",
            "Yearning", "Somber", "Sentimental",
        )
        private val ROMANTIC = listOf(
            "Romantic", "Sensual", "Sexy", "Passionate", "Tender", "Warm", "Smooth", "Intimate", "Sweet",
        )

        private val INTENT_TAGS: List<Pair<String, List<String>>> = listOf(
            "relaxed" to RELAXED,
            "chill" to RELAXED,
            "calm" to RELAXED,
            "mellow" to RELAXED,
            "rustig" to RELAXED,
            "rustige" to RELAXED,
            "slow" to RELAXED,
            "dinner" to RELAXED,
            "evening" to RELAXED,
            "energetic" to ENERGETIC,
            "workout" to ENERGETIC,
            "gym" to ENERGETIC,
            "running" to ENERGETIC,
            "sport" to ENERGETIC,
            "power" to ENERGETIC,
            "party" to PARTY,
            "feest" to PARTY,
            "dance" to PARTY,
            "club" to PARTY,
            "focus" to FOCUS,
            "concentration" to FOCUS,
            "study" to FOCUS,
            "work" to FOCUS,
            "ambient" to FOCUS,
            "sad" to SAD,
            "melancholic" to SAD,
            "verdrietig" to SAD,
            "heartbreak" to SAD,
            "romantic" to ROMANTIC,
            "love" to ROMANTIC,
            "romantisch" to ROMANTIC,
            "groove" to ROMANTIC,
            "sensual" to ROMANTIC,
            "soul" to ROMANTIC,
            "hip hop" to listOf("Rap", "Hip-Hop"),
            "hiphop" to listOf("Rap", "Hip-Hop"),
            "rap" to listOf("Rap", "Hip-Hop"),
            "r&b" to listOf("R&B", "Soul", "Funk"),
            "rnb" to listOf("R&B", "Soul", "Funk"),
            "funk" to listOf("R&B", "Soul", "Funk"),
            "jazz" to listOf("Jazz"),
            "blues" to listOf("Blues"),
            "electronic" to listOf("Electronic"),
            "edm" to listOf("Electronic"),
            "techno" to listOf("Electronic"),
            "house" to listOf("Electronic"),
            "rock" to listOf("Pop/Rock", "Rock", "Pop"),
            "pop" to listOf("Pop/Rock", "Rock", "Pop"),
            "latin" to listOf("latin", "Latin"),
            "country" to listOf("Country"),
            "classical" to listOf("Classical"),
            "reggae" to listOf("Reggae"),
        )

        private val DIACRITICS: Map<Char, Char> = buildMap {
            fun putAll(from: Char, chars: String) = chars.forEach { put(it, from) }
            putAll('a', "àáâäãåāăą")
            putAll('e', "èéêëēĕėęě")
            putAll('i', "ìíîïĩīĭįı")
            putAll('o', "òóôöõøōŏő")
            putAll('u', "ùúûüũūŭůűų")
            putAll('y', "ýÿ")
            putAll('n', "ñńņň")
            putAll('c', "çćĉč")
            putAll('s', "śŝšş")
            putAll('z', "źżž")
            putAll('d', "đď")
            putAll('t', "ţť")
            putAll('l', "ĺļľł")
            putAll('r', "ŕŗř")
            put('æ', 'a')
            put('œ', 'o')
            put('ß', 's')
            put('ø', 'o')
            put('đ', 'd')
        }

        /** Lowercase, strip common Latin diacritics, punctuation to spaces, collapse whitespace. */
        internal fun normalize(text: String): String {
            val sb = StringBuilder(text.length)
            for (c in text) {
                val lower = c.lowercaseChar()
                val mapped = DIACRITICS[lower] ?: lower
                when {
                    mapped == '\'' || mapped == '’' -> {}
                    mapped.isLetterOrDigit() -> sb.append(mapped)
                    else -> sb.append(' ')
                }
            }
            return sb.toString().split(' ').filter { it.isNotEmpty() }.joinToString(" ")
        }

        /** Whole-phrase match on space-padded strings. */
        internal fun containsPhrase(haystack: String, needle: String): Boolean {
            if (needle.isEmpty()) return false
            return haystack.contains(needle) && (" $haystack ").contains(" $needle ")
        }

        /** Parses decades, years and year ranges out of an already normalized prompt. */
        internal fun parseEra(normPrompt: String): EraRange? {
            Regex("(\\d{4})\\s*(?:-|to|tot|\\s)\\s*(\\d{4})").find(normPrompt)?.let { m ->
                val a = m.groupValues[1].toInt()
                val b = m.groupValues[2].toInt()
                return EraRange(minOf(a, b), maxOf(a, b))
            }
            Regex("\\b(1[4-9]\\d0|20\\d0)s\\b").find(normPrompt)?.let { m ->
                val start = m.groupValues[1].toInt()
                return EraRange(start, start + 9)
            }
            Regex("\\b(\\d{2})s\\b").find(normPrompt)?.let { m ->
                val d = m.groupValues[1].toInt()
                val start = if (d >= 30) 1900 + d else 2000 + d
                return EraRange(start, start + 9)
            }
            Regex("\\bjaren\\s+(\\d{2})\\b").find(normPrompt)?.let { m ->
                val d = m.groupValues[1].toInt()
                val start = if (d >= 30) 1900 + d else 2000 + d
                return EraRange(start, start + 9)
            }
            for ((word, start) in WORD_DECADES) {
                if (containsPhrase(normPrompt, word)) return EraRange(start, start + 9)
            }
            Regex("\\b(1[4-9]\\d{2}|20\\d{2})\\b").find(normPrompt)?.let { m ->
                val y = m.groupValues[1].toInt()
                return EraRange(y, y)
            }
            return null
        }

        private val WORD_DECADES = mapOf(
            "sixties" to 1960, "zeventig" to 1970, "seventies" to 1970,
            "eighties" to 1980, "tachtig" to 1980,
            "nineties" to 1990, "negentig" to 1990,
        )

        /** FNV-1a over the UTF-16 chars; stable across platforms. */
        internal fun fnv1a(text: String): Int {
            var hash = 2166136261u
            for (c in text) {
                hash = (hash xor c.code.toUInt()) * 16777619u
            }
            return hash.toInt()
        }

        /** Deterministic Fisher-Yates shuffle driven by a 32-bit LCG. */
        internal fun <T> seededShuffle(items: List<T>, seed: Int): List<T> {
            if (items.size < 2) return items
            val list = items.toMutableList()
            var state = seed.toLong() and 0xFFFFFFFFL
            for (i in list.size - 1 downTo 1) {
                state = (state * 6364136223846793005L + 1442695040888963407L) and 0xFFFFFFFFL
                val j = ((state ushr 8) % (i + 1L)).toInt()
                if (j != i) {
                    val tmp = list[i]
                    list[i] = list[j]
                    list[j] = tmp
                }
            }
            return list
        }
    }
}
