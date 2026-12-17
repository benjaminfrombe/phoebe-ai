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

    override suspend fun retrieve(prompt: String, log: (String) -> Unit): CandidateSet {
        val tracks = source.allTracks()
        val vocab = source.vocabulary()
        log("Library: ${tracks.size} tracks, ${vocab.genres.size} genres, ${vocab.moods.size} moods, ${vocab.styles.size} styles")

        val normPrompt = normalize(prompt)
        val era = parseEra(normPrompt)
        if (era != null) log("Era: ${era.min}-${era.max}")

        // 2. Seed detection.
        val seeds = LinkedHashMap<String, Track>()
        val requestedArtists = mutableSetOf<String>()

        // a. Title matches.
        tracks.asSequence()
            .map { it to normalize(it.title) }
            .filter { (_, t) -> t.isNotEmpty() && (t.wordCount() >= 2 || t.length >= 6) }
            .filter { (_, t) -> containsPhrase(normPrompt, t) }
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
            val scored = source.nearest(seed.id, 40, 0.30)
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

        // 4. Tag matching.
        val tagHits = LinkedHashMap<String, Int>() // trackId -> number of matched tags
        val matchedTags = collectTags(normPrompt, vocab)
        for ((kind, value) in matchedTags) {
            val byTag = source.tracksByTag(kind, value, 150)
            log("Tag ${kind.name}: $value -> ${byTag.size} tracks")
            for (track in byTag) tagHits[track.id] = (tagHits[track.id] ?: 0) + 1
        }
        val tracksById = tracks.associateBy { it.id }
        val multiTag = tagHits.filterValues { it >= 2 }.keys.mapNotNull(tracksById::get).sortedBy { it.id }
        val singleTag = tagHits.filterValues { it == 1 }.keys.mapNotNull(tracksById::get).sortedBy { it.id }

        // 6. Ranking.
        val candidates = LinkedHashMap<String, Track>()
        val artistCounts = mutableMapOf<String, Int>()
        var seedCount = 0
        var sonicCount = 0
        var tagCount = 0
        var fallbackCount = 0

        fun add(track: Track, exemptFromCap: Boolean): Boolean {
            if (candidates.size >= maxCandidates) return false
            if (track.id in candidates) return false
            val artist = normalize(track.artist)
            if (!exemptFromCap) {
                val count = artistCounts[artist] ?: 0
                if (count >= PER_ARTIST_CAP) return false
                artistCounts[artist] = count + 1
            }
            candidates[track.id] = track
            return true
        }

        for (seed in seeds.values) if (add(seed, exemptFromCap = true)) seedCount++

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

        if (candidates.size < 30) {
            val query = normPrompt.split(' ').filter { it !in STOP_WORDS }.joinToString(" ").trim()
            if (query.isNotEmpty()) {
                for (track in source.searchTracks(query, 50)) add(track, exemptFromCap = false)
            }
            val pool = if (era == null) tracks else tracks.filter { it.year == null || it.year in era.min..era.max }
            for (track in seededShuffle(pool, fnv1a(normPrompt))) add(track, exemptFromCap = false)
        }

        // Any sample/artist additions after the tagged groups count as fallback.
        fallbackCount = candidates.size - seedCount - sonicCount - tagCount

        log("Candidates: ${candidates.size} (seeds $seedCount, sonic $sonicCount, tag $tagCount, fallback $fallbackCount)")

        return CandidateSet(
            candidates = candidates.values.toList(),
            seeds = seeds.values.toList(),
            distances = distances,
        )
    }

    private fun addSeed(track: Track, seeds: LinkedHashMap<String, Track>) {
        if (seeds.size >= maxSeeds) return
        if (track.id !in seeds) seeds[track.id] = track
    }

    private fun collectTags(normPrompt: String, vocab: AiVocabulary): List<Pair<AiTagKind, String>> {
        val tags = linkedMapOf<String, Pair<AiTagKind, String>>()
        fun offer(kind: AiTagKind, value: String) {
            if (tags.size >= 6) return
            val key = "${kind.name}:" + value.lowercase()
            if (key !in tags) tags[key] = kind to value
        }
        fun vocabEntry(name: String): Pair<AiTagKind, String>? {
            vocab.genres.firstOrNull { it.equals(name, ignoreCase = true) }?.let { return AiTagKind.Genre to it }
            vocab.moods.firstOrNull { it.equals(name, ignoreCase = true) }?.let { return AiTagKind.Mood to it }
            vocab.styles.firstOrNull { it.equals(name, ignoreCase = true) }?.let { return AiTagKind.Style to it }
            return null
        }

        val allValues = vocab.genres.map { AiTagKind.Genre to it } +
            vocab.moods.map { AiTagKind.Mood to it } +
            vocab.styles.map { AiTagKind.Style to it }
        for ((kind, value) in allValues) {
            val norm = normalize(value)
            if (norm.isNotEmpty() && containsPhrase(normPrompt, norm)) offer(kind, value)
        }
        for ((word, targets) in SYNONYMS) {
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
        internal const val PER_ARTIST_CAP = 8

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

        private val SYNONYMS: List<Pair<String, List<String>>> = listOf(
            "hip hop" to listOf("Hip-Hop", "Rap"),
            "hiphop" to listOf("Hip-Hop", "Rap"),
            "rap" to listOf("Hip-Hop", "Rap"),
            "jazz" to listOf("Jazz"),
            "ambient" to listOf("Ambient", "Chill", "Calm"),
            "focus" to listOf("Ambient", "Chill", "Calm"),
            "concentration" to listOf("Ambient", "Chill", "Calm"),
            "study" to listOf("Ambient", "Chill", "Calm"),
            "workout" to listOf("Energetic", "Aggressive", "Rousing"),
            "gym" to listOf("Energetic", "Aggressive", "Rousing"),
            "energetic" to listOf("Energetic", "Aggressive", "Rousing"),
            "running" to listOf("Energetic", "Aggressive", "Rousing"),
            "dinner" to listOf("Relaxed", "Mellow", "Calm", "Laid-Back/Mellow"),
            "relaxed" to listOf("Relaxed", "Mellow", "Calm", "Laid-Back/Mellow"),
            "rustig" to listOf("Relaxed", "Mellow", "Calm", "Laid-Back/Mellow"),
            "rustige" to listOf("Relaxed", "Mellow", "Calm", "Laid-Back/Mellow"),
            "mellow" to listOf("Relaxed", "Mellow", "Calm", "Laid-Back/Mellow"),
            "slow" to listOf("Relaxed", "Mellow", "Calm", "Laid-Back/Mellow"),
            "chill" to listOf("Relaxed", "Mellow", "Calm", "Laid-Back/Mellow"),
            "party" to listOf("Party/Celebratory", "Dance"),
            "feest" to listOf("Party/Celebratory", "Dance"),
            "dance" to listOf("Party/Celebratory", "Dance"),
            "groove" to listOf("Soul", "Funk", "R&B", "Sensual"),
            "soul" to listOf("Soul", "Funk", "R&B", "Sensual"),
            "funk" to listOf("Soul", "Funk", "R&B", "Sensual"),
            "sad" to listOf("Melancholy", "Sad"),
            "melancholic" to listOf("Melancholy", "Sad"),
            "rock" to listOf("Rock"),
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
