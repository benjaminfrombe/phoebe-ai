package com.phoebe.app.ai.eval

import com.phoebe.app.ai.engine.LibraryCandidateRetriever
import com.phoebe.app.ai.engine.RetrievalOptions
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** One-off diagnostic (supervisor): why does Sade land in "smooth 70's music" playlists? */
class SmoothSeventiesDiagnostic {

    @Test
    fun diagnose() {
        if (System.getenv("PHOEBE_EVAL_VARIETY") != "1") {
            println("SKIPPED: PHOEBE_EVAL_VARIETY is not 1")
            return
        }
        val fixtures = RealServerFixtures.fromEnv() ?: return
        runBlocking {
            val tracks = fixtures.source.allTracks()
            val sade = tracks.filter { it.artist.contains("Sade", ignoreCase = true) }
            println("DIAG Sade tracks in library: ${sade.size}")
            sade.forEach { println("DIAG sade: id=${it.id} year=${it.year} mood=${it.mood} genre=${it.genre} style=${it.style} title=${it.title}") }

            val vocab = fixtures.source.vocabulary()
            println("DIAG vocab moods: ${vocab.moods}")
            println("DIAG vocab genres containing smooth-ish: ${vocab.genres.filter { it.contains("ooth", true) || it.contains("mooth", true) }}")

            val logs = mutableListOf<String>()
            val set = fixtures.retriever.retrieve(
                "smooth 70's music",
                RetrievalOptions(targetCount = 40),
            ) { logs.add(it) }
            logs.forEach { println("DIAG log: $it") }
            val sadeInPool = set.candidates.filter { it.artist.contains("Sade", ignoreCase = true) }
            println("DIAG Sade in candidate pool: ${sadeInPool.size} -> ${sadeInPool.map { "${it.id}(y=${it.year})" }}")
            println("DIAG pool size: ${set.candidates.size}")
            val seventies = set.candidates.count { it.year != null && it.year in 1970..1979 }
            val noYear = set.candidates.count { it.year == null }
            println("DIAG pool era split: 1970s=${seventies} otherYear=${set.candidates.size - seventies - noYear} noYear=${noYear}")
        }
    }
}
