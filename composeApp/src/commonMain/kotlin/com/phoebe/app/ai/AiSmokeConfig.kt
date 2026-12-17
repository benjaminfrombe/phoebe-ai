package com.phoebe.app.ai

import com.phoebe.app.domain.AiPlaylistMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Configuration for the end-to-end AI Playlists smoke run (T5c).
 *
 * The JSON file lives OUTSIDE the repo and is passed at launch time (iOS launch argument,
 * desktop env var / system property), so no credential ever ends up in code, docs or fixtures.
 * All fields are strings; optional ones fall back to the defaults below.
 */
@Serializable
data class AiSmokeConfig(
    val plexToken: String = "",
    val plexServerMachineId: String = "",
    val plexSectionId: String = "",
    val llmBaseUrl: String = "",
    val llmApiKey: String = "",
    val llmModel: String = "",
    val prompt: String = "",
    /** Deep | Curate | Fast. */
    val mode: String = "Curate",
    /** "true" / "false"; when true the generated playlist is saved to Plex and deleted again. */
    val saveToPlex: String = "true",
    /** "true" / "false"; when true the playlist uses at most one track per artist. */
    val uniqueArtists: String = "false",
    /** "true" / "false"; when true the driver seeds from a real track and uses that prompt. */
    val seedFromTrack: String = "false",
) {
    val aiMode: AiPlaylistMode
        get() = AiPlaylistMode.entries.firstOrNull { it.name.equals(mode.trim(), ignoreCase = true) }
            ?: AiPlaylistMode.Curate

    val shouldSaveToPlex: Boolean
        get() = saveToPlex.trim().equals("true", ignoreCase = true)

    val wantsUniqueArtists: Boolean
        get() = uniqueArtists.trim().equals("true", ignoreCase = true)

    val wantsSeedFromTrack: Boolean
        get() = seedFromTrack.trim().equals("true", ignoreCase = true)

    /** Null when the required fields are present; a short reason otherwise. */
    fun missingRequiredField(): String? = when {
        plexToken.isBlank() -> "plexToken"
        plexServerMachineId.isBlank() -> "plexServerMachineId"
        plexSectionId.isBlank() -> "plexSectionId"
        llmBaseUrl.isBlank() -> "llmBaseUrl"
        llmApiKey.isBlank() -> "llmApiKey"
        llmModel.isBlank() -> "llmModel"
        prompt.isBlank() -> "prompt"
        else -> null
    }
}

private val smokeJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

/** Parses the smoke config; null when the text is empty, invalid JSON or missing required fields. */
fun parseAiSmokeConfig(text: String?): AiSmokeConfig? {
    val trimmed = text?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val config = runCatching { smokeJson.decodeFromString<AiSmokeConfig>(trimmed) }.getOrNull() ?: return null
    if (config.missingRequiredField() != null) return null
    return config
}

/**
 * Platform hook: returns the smoke config file contents, or null when no smoke run was requested.
 * Must not read anything from disk unless the platform trigger (launch argument / env var /
 * system property) is present, so an unconfigured app start stays free of smoke work.
 */
expect fun aiSmokeConfigText(): String?

/** Prints one smoke marker line and flushes, so `simctl launch --console-pty` sees it immediately. */
expect fun aiSmokeEmit(line: String)

/** Collapses whitespace so marker lines stay single-line even when titles contain newlines. */
internal fun singleLineSmokeValue(value: String): String =
    value.replace(Regex("\\s+"), "_").ifBlank { "none" }
