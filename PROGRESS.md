# phoebe-ai PROGRESS

Fork of j-roskopf/Phoebe. Goal: rename to phoebe-ai and add a Plex-native "AI Playlists" feature
(natural-language prompt -> LLM planner via an OpenAI-compatible endpoint -> Plex sonic similarity
`/library/metadata/{ratingKey}/nearest` -> playlist saved to Plex through the existing PlaylistService).

No secrets, tokens or personal server URLs in this file or anywhere in the repo.

## Current phase

Original Definition of DONE completed (2dd8fbc1). Follow-up feature requests 2026-12-17 (T10) done and verified (809c9247..6e0c972f), plus T11 (d13f301e): Curate with Unique artists fills the requested track count. Create AI Playlist row on the Playlists page, Unique artists checkbox (persisted), artist spread in all modes (prompt rule + deterministic greedy reorder), "Create AI playlist based on this song" in track menus and the player.

## Definition of DONE (checklist)

- [x] Rename (root project + display names; ids unchanged)
- [x] Feature: three modes, settings (URL, key, model, mode, toggle, target count), API key in SecureCredentialStore
- [x] Unit tests green (LLM client, tolerant JSON, engine modes, retriever, controller, config repository, smoke config, catalog identity)
- [x] Desktop JVM build + tests green
- [x] Android assemble green (+ testAndroidHostTest, Android goldens)
- [x] iOS simulator build + launch + smoke test (curate) against real Plex + LLM with screenshots; KMP iOS tests green
- [x] Integration tests against real Plex (search, nearest, vocabulary, create+delete playlist) and the LLM via env vars
- [x] Model quality evaluation done, table + recommended default model
- [x] One commit per task on feature/ai-playlists, pushed to origin
- [x] PROGRESS.md final (decisions, limitations, open points)
- [x] Final Dutch report

## Exact next step

Install HEAD on Benjamin's iPhone (approved) and the iOS simulator.

## Repo map (relevant parts)

- Root `settings.gradle.kts`: `rootProject.name = "phoebe-ai"`, explicit `include(...)` per module (new: `:data:aiplaylists`, `:feature:aiplaylists`).
- Convention plugins in `build-logic/convention`: `phoebe.data` (KMP lib + serialization + Metro DI, depends on `:domain`), `phoebe.feature`, `phoebe.ui`.
- Domain: `domain/.../Models.kt` (catalog Track ids are provider-prefixed, e.g. `plex:<ratingKey>`; `Track.toCatalogIdentity`), `domain/.../AiPlaylistModels.kt` (mode, settings, API key storage types).
- AI module `data/aiplaylists` (package `com.phoebe.app.ai`): `llm/` (LlmChatClient, models), `json/TolerantJson`, `engine/` (AiPlaylistEngine, LibraryCandidateRetriever, AiPrompts, contracts), `plex/PlexAiLibrarySource`, `AiPlaylistConfigRepository`. Real-server tests and the model evaluation in `src/desktopTest/.../eval/`.
- Plex HTTP: `data/providers/plex/.../PlexClient.kt` section "T3: SONIC SIMILARITY" (nearest, library tracks, search, tag vocabulary, tracks/artists by tag, deletePlaylist).
- UI: `feature/aiplaylists` (contract + AiPlaylistsScreen), `composeApp/.../ai/AiPlaylistsController.kt`, `composeApp/.../ui/AiPlaylistsRoute.kt`, settings section in `feature/settings`.
- Smoke: `composeApp/.../ai/AiSmokeConfig.kt`, `AiSmokeDriver.kt`, platform actuals in ios/desktop/android/wasm `.../ai/`.
- Settings persistence: `AppSettingsRow.aiPlaylistSettings` JSON column (migration `48.sqm`); API key in `SecureCredentialKey.AiPlaylistApiKey`.

## Architecture decisions

- D1: All work (incl. rename) on branch `feature/ai-playlists`; main is never pushed; upstream never pushed.
- D2: Rename scope: `rootProject.name` -> `phoebe-ai`; OS-level display names (Android label, iOS CFBundleDisplayName, web `<title>`) -> "Phoebe AI". NOT changed: Kotlin packages `com.phoebe.app`, applicationId, bundle ids, desktop packageName identifiers, in-app logo/branding text (would break screenshot goldens).
- D2b: Root rename changed Compose generated resource packages (group derives from rootProject.name); root build anchors subproject `group` to the historical `phoebe` base. Desktop window title (`appDisplayName()` in core/platform) and desktop `packageName` stay "Phoebe" (installer identity and in-app branding/goldens). Open point.
- D3: New KMP module `:data:aiplaylists` for LLM client, tolerant JSON, engine (deep/curate/fast) and the Plex library source adapter; new `:feature:aiplaylists` for the UI contract and screen.
- D4: Non-secret AI settings as JSON column `aiPlaylistSettings` (migration 48); API key in the platform secure credential store. Default: feature disabled, empty URL/model, mode Curate, 40 tracks.
- D5: Engine works on `Track` objects from `PlexClient.toTrack` with bare ratingKey ids (needed for prompts, `/nearest` and validation). The app catalog uses provider-prefixed ids (`plex:<ratingKey>`), so AI tracks are mapped to catalog identity at the app boundary (save/play). The first version assumed no mapping was needed; the desktop smoke against the real server proved that wrong (save was rejected), fixed in 835acd5e.
- D6: The LLM may only reference ids it received; the client validates, dedupes by id and title+artist, caps tracks per artist and fails gracefully when fewer than 5 valid tracks remain.
- D7: Curate retrieval is deterministic: seeds from titles/artists in the prompt, `/nearest` (limit 50, maxDistance 0.40, measured on the real library: the PMS default 0.25 is too strict), mood/genre synonym table with real tag names, genre expansion via artist-level tags, era parsing; capped at 300 candidates, per-artist cap 8.
- D8: Deep mode only for libraries up to 10,000 tracks; the library block is a stable system-message prefix ordered by numeric ratingKey (prompt caching). Cost about 136k prompt tokens for a 7,233-track library.
- D9: Tempo/BPM filtering out of scope (Plex API has no BPM). Prompts with BPM are approximated from genre/mood/feel and the rationale says so (verified for all evaluated models).
- D10: Integration tests read `PHOEBE_TEST_PLEX_URL`, `PHOEBE_TEST_PLEX_TOKEN`, `PHOEBE_TEST_PLEX_SECTION`, `PHOEBE_TEST_PLEX_MACHINE_ID`, `PHOEBE_TEST_LLM_URL`, `PHOEBE_TEST_LLM_KEY`, `PHOEBE_TEST_LLM_MODEL` from env (kept in an untracked file outside the repo) and skip when absent. Run with `--no-daemon` (a running daemon does not see new env vars).
- D11: Orchestrator shell cannot write `~/.gradle` (sandbox), so all Gradle runs happen in implementer/tester agents; logs in `build-logs/` (untracked).
- D12: Golden screenshots: desktop Roborazzi goldens drift on this MacBook even on the unmodified baseline (text antialiasing only, same 10 of 12 tests), so they are not a local gate and were NOT re-recorded (CI verifies on macos-26). Android-host goldens are the local gate and stay green: AI entry points (Home mixes, desktop sidebar row) are only shown when the feature is enabled.
- D13: API key storage: platform secure store only, never plaintext. If the secure write fails, the key is kept in memory for the current session only and Settings says so.
- D14: iOS Keychain: the shared `IosSecureCredentialStore` bridged a Kotlin Map of raw CF pointers into SecItem calls, which iOS rejects with errSecParam (-50), so no iOS credential (ListenBrainz, Last.fm, remote control, AI key) could be stored. Rewritten to build CFDictionaries with CoreFoundation (09ebd8dc); verified on the iOS 27 simulator: `keyStorage=secure`. Unsigned Gradle test hosts get -25291 (no entitlement), the iOS test skips the round trip only for that status.
- D15: Model evaluation result: default recommendation `vllm/nvidia/GLM-5.3-Flash-NVFP4` (fastest, 0 hallucinated ids, 7/7 runs). The app itself ships with an empty model field (generic defaults); the recommendation is documentation.
- D17: Artist identity for caps/spread = primary artist (Track.artist split on ';', first part, trimmed, lowercased); not split on ',' or '&' (band names). Spread is a deterministic greedy reorder that keeps the LLM order where possible; the Unique artists checkbox only controls the hard max-1-per-artist filter.
- D16: End-to-end smoke hook: launch argument `--phoebe-ai-smoke=<json>` (iOS) or env `PHOEBE_AI_SMOKE_CONFIG` (desktop) drives the real UI (sign-in by token, settings, generate, save, delete test playlist) and prints `PHOEBE_AI_SMOKE_*` markers; no effect without a config file.

## Tasks

| ID | Task | Owner | Status |
|---|---|---|---|
| TB | Baseline at 5ca31b21: desktopTest 1144/0/26 skipped, assembleDebug green, iosSimulatorArm64Test 633/0 (playback cinterop needed projectM) | GLM tester | done |
| TB2 | projectM built for ios-sim (git-ignored output; ninja standalone in ~/.local/bin because Workbrew blocks brew) | GLM tester | done |
| T1 | Rename to phoebe-ai (root project, display names) | Qwen4 impl | done (653110cf) |
| T2a | `:data:aiplaylists`, LLM client (complete + live SSE), tolerant JSON | GLM impl | done (355af710) |
| T3 | PlexClient: nearest, library tracks, search, tag vocabulary, tracks-by-tag, delete playlist | Qwen4 impl | done (7b45b672) |
| T4a | Settings persistence, migration 48, API key in secure store, AiPlaylistConfigRepository | Qwen4 impl | done (4698f017) |
| T2b | AiPlaylistEngine: deep / curate / fast, validation, progress flow | GLM impl | done (ee1e9316) |
| T2d | PlexAiLibrarySource with caching | Qwen4 + GLM | done (6c57caba) |
| T4b | Settings UI section + test connection | GLM impl | done (28a7ea46) |
| T2c | LibraryCandidateRetriever (deterministic curate candidates) | GLM impl | done (a7b255ba) |
| T6a | Real-server integration tests (Plex + LLM), retrieval probe | GLM tester | done (3312deac, 159455b9) |
| T6b + T8h | Engine end-to-end against real server (3 modes) + model evaluation harness | tester | done (451407c2) |
| T2e | Retrieval tuning from real measurements | GLM impl | done (93e26b49) |
| TG | Golden baseline check (desktop drift environmental, Android trustworthy) | tester | done |
| T5a + T5b | AI Playlists screen, navigation, controller, DI | GLM impl | done (558eca8a) |
| T8 | Full model evaluation: 4 models x 6 prompts curate + 1 deep each, playlists saved as "AI eval - ..." | tester | done (report build-logs/ai-eval-20261217-1153.md, untracked) |
| T5d | Entry points only when enabled | Qwen4 impl | done (27959877) |
| T5c | End-to-end smoke hook iOS + desktop | GLM impl | done (5d0ddaf8) |
| T9a | README AI Playlists section, eval model ids | Qwen4 impl | done (abf0a1e4) |
| T7-early | Regression run at 558eca8a: found composeApp iOS test link failure and always-visible sidebar row | tester | done |
| T7-ios-1 | iOS smoke: Keychain write failed (OSStatus -50) | GLM tester | done, led to T5e/T5i |
| T7-desktop-1 | Desktop smoke: save rejected (bare ids) | tester | done, led to T5g |
| T5f | projectM search path for composeApp iOS test executables | GLM impl | done (7afa4fde) |
| T5g | Catalog identity for AI tracks at save/play; smoke OK only when all steps pass; single active sidebar row | GLM impl | done (835acd5e, 2a5d9ff9) |
| T5e | Session-only API key fallback, OSStatus in Keychain errors | GLM impl | done (835acd5e) |
| T7-final | Full gate at 835acd5e incl. real-server tests | tester | done, all green (see Test evidence) |
| T7-smoke-2 | iOS + desktop smoke at 835acd5e | GLM tester | passed; found iOS title under status bar |
| T5h | Mobile insets on the AI screen | GLM impl | done (938400e9) |
| T5i | iOS Keychain CoreFoundation queries + iOS regression test | GLM impl | done (09ebd8dc) |
| T7-ios-final | iOS smoke at 09ebd8dc | GLM tester | passed, keyStorage=secure |
| T7-final-2 | Full gate at final code HEAD 09ebd8dc | tester | done, all green (see Test evidence) |
| T9 | PROGRESS final, push, Dutch report | orchestrator | done |
| T10a | Engine: `AiPlaylistRequest.uniqueArtists` (max 1 per primary artist in all modes), greedy artist spread post-processing (all modes), spread rule in all prompts (deep: stable prefix) | GLM impl | done (809c9247) |
| T10b | `AiPlaylistSettings.uniqueArtists` (persisted), "Unique artists" checkbox under the prompt, controller wiring, smoke config field + artist metrics in GENERATED marker | GLM impl | done (adac6044) |
| T10c | "Create AI Playlist" row between Create Playlist and Create Smart Playlist on the Playlists page, gated on the feature flag (mobile Playlists page; desktop keeps the sidebar entry) | Qwen4 impl | done (1dd6efc8) |
| T10d | "Create AI playlist based on this song" in every track overflow menu (gated), opens AI Playlists with a pre-filled prompt "more songs like '<title>' by <artist>" (`LocalAiPlaylistSeedActions` + `AiPlaylistsController.startFromSeed`, resets to Idle, does not auto-generate); TrackActionMenu + search menu | GLM impl | done (c3b1508a) |
| T10f | Smoke hook: `seedFromTrack` step through the real menu seed path; desktop run task honors `PHOEBE_STORAGE_ROOT` so a smoke instance can run beside a normal one | GLM tester | done (6e0c972f) |
| T11 | Curate + Unique artists: retriever caps 2 per artist and widens the pool (tag-artist expansion, up to 12 extra nearest calls, keyword search, seeded shuffle last) to 2x target distinct artists; engine backfills a short unique selection from unused candidates; prompt asks for exactly N tracks by N artists | GLM impl | done (d13f301e) |
| T12 | Fix: Unique artists checkbox did nothing (AiPlaylistsRoute did not wire onUniqueArtistsChange, all platforms) and its label touched the box (spacing 2 -> 10 dp); deployed to the iPhone without a test run at Benjamin's request | orchestrator | done |
| T10e | Player view: subtle AI icon button for the current track, same pre-fill flow (gated, hidden for radio); desktop next to Like, mobile full-player utility row | GLM impl | done (750c17fb) |

## Test evidence

Final code HEAD 09ebd8dc (T7-final-2) and 835acd5e (T7-final):

| Gate | Result |
|---|---|
| `desktopTest --continue` | 09ebd8dc: 1304 run / 0 failed / 26 skipped (baseline 1144) |
| `testAndroidHostTest` | 09ebd8dc: 882 run / 0 failed |
| `:composeApp:verifyRoborazziAndroidHostTest` | 09ebd8dc: all goldens pass |
| `iosSimulatorArm64Test --continue` | 09ebd8dc: 815 run / 0 failed (baseline 633); IosSecureCredentialStoreTest skips the live round trip only for OSStatus -25291 (unsigned test host) |
| `:androidApp:assembleDebug` | green |
| `:composeApp:verifyRoborazziDesktop` | same 10 environmental failures as the unmodified baseline, no new ones |
| Real-server tests (835acd5e) | PlexRealServerIntegrationTest 6/6, PlexRetrievalProbeTest 4/4, LlmRealEndpointIntegrationTest 3/3, AiPlaylistEngineRealIntegrationTest (deep, curate, fast) passed; no "phoebe-ai test" playlist left |
| iOS simulator (iPhone 18 Pro, iOS 27.0) | xcodebuild green; AI smoke curate: 39 tracks in 7.6 s, saved + deleted test playlist, API key in Keychain; screenshots build-logs/screenshots/final-ios-ai-*.png |
| Desktop app | AI smoke curate: 38-39 tracks in 6.6-7.1 s, saved + deleted; window screenshots build-logs/screenshots/desktop-ai-*.png |

T10 (HEAD 750c17fb / 6e0c972f):

| Gate | Result |
|---|---|
| Root `desktopTest` (all modules) | 1352 run / 0 failed / 26 skipped |
| Root `iosSimulatorArm64Test` | 852 run / 0 failed |
| `:composeApp:testAndroidHostTest` | 100 run / 0 failed (composeApp only; the 882 above was a multi-module count) |
| `:composeApp:verifyRoborazziAndroidHostTest` | all goldens pass, no changes (new entry points hidden by default) |
| `:androidApp:assembleDebug`, iOS compile | green |
| Real-server tests | LlmRealEndpointIntegrationTest 3/3, AiPlaylistEngineRealIntegrationTest (deep, curate, fast) passed |
| Smoke A1 Curate, unique on | 8 tracks, distinctArtists 8, maxPerArtist 1, adjacentSameArtist 0, saved + deleted |
| Smoke A2 Curate, unique off | 36 tracks, distinctArtists 10, maxPerArtist 5, adjacentSameArtist 0 |
| Smoke A3 Fast, unique on | 40 tracks, distinctArtists 40, maxPerArtist 1, adjacentSameArtist 0 |
| T11 smoke S1 Curate road trip, unique on | 40 tracks, 40 distinct artists, adjacentSameArtist 0, saved + deleted (was 8 tracks); candidates 93 distinct artists, 5 tracks backfilled |
| T11 smoke S2 Curate dinner jazz, unique on | 40 tracks, 40 distinct artists, adjacentSameArtist 0 |
| T11 smoke S3 Curate road trip, unique off | 38 tracks, 11 distinct artists, adjacentSameArtist 0 (unchanged behavior) |
| `:data:aiplaylists:desktopTest` (T11) | 136 run / 0 failed; real-server engine + LLM tests 4/4 |
| Smoke B seed from song | seed "more songs like 'I Bet You Look Good On The Dancefloor' by Arctic Monkeys" reached the AI screen (Idle), generation 25 tracks, adjacentSameArtist 0, saved + deleted; screenshots build-logs/screenshots/T10-seed-*.png |

## Model evaluation (T8, 2026-12-17, library of 7,233 tracks)

| Model | Curate success | Avg curate latency | Avg prompt/completion tokens | Hallucinated ids | Duplicates | Avg distinct artists | Deep run |
|---|---|---|---|---|---|---|---|
| vllm/nvidia/GLM-5.3-Flash-NVFP4 | 6/6 | 4.4 s | 5831 / 1111 | 0 | 0 | 22.2 | ok, 7.2 s, 136k tokens, 39 tracks |
| vllm/qwen/qwen4-35b-a3b | 6/6 | 20.8 s | 5833 / 4245 | 1 | 0 | 21.2 | ok, 60.9 s, 173k tokens, 40 tracks |
| vllm/zai/glm-5.3 | 6/6 | 13.2 s | 5001 / 1421 | 1 | 0 | 18.0 | ok, 36.5 s, 136k tokens, 39 tracks |
| vllm/qwen/qwen3.8-27b | 6/6 | 77.6 s | 5851 / 10327 | 0 | 0 | 19.0 | failed (empty stream) |

BPM prompt: all models degraded gracefully (no failure, rationale states BPM is approximated). Recommendation: GLM-5.3-Flash as default; qwen4-35b-a3b as quality option when latency does not matter.

## Gate commands

- Desktop: `./gradlew --continue desktopTest`; goldens `:composeApp:verifyRoborazziDesktop`, `:composeApp:verifyRoborazziAndroidHostTest`.
- Android: `:androidApp:assembleDebug`; unit tests `testAndroidHostTest`.
- iOS: `iosSimulatorArm64Test` (needs `./scripts/build-projectm.sh ios-sim` once); framework `:composeApp:linkDebugFrameworkIosSimulatorArm64`; Xcode `iosApp/iosApp.xcodeproj`, scheme `iosApp`.
- Real server / eval / smoke: see README section "AI Playlists".

## Known limitations

- No tempo/BPM filtering (Plex does not expose BPM via API); approximated from genre/mood/feel.
- Sonic similarity needs Plex Pass sonic analysis on the server.
- Library tags: only about 20% of tracks carry a genre (mostly artist level), 0 styles; quality follows tag coverage.
- Deep mode token cost (about 136k prompt tokens per run on a 7k library); prompt caching depends on the endpoint.
- Curate/fast quality is bounded by what is in the library (e.g. a "90s hip hop party" on a library with little hip hop falls back to related genres; the rationale says so).
- Unique artists in Curate: when the LLM picks fewer than N distinct artists, the rest is backfilled from retrieval-ranked candidates (relevant, but not hand-picked by the LLM).
- If the secure store cannot write, the API key lasts for the session only; after a restart Settings still shows the key flag as configured until it is re-entered (generation then asks to set up the endpoint).

## Open points for Benjamin

- Bundle ids / applicationId unchanged (Android com.phoebe.app, iOS/macOS com.joetr.phoebe); desktop window title and installer name still "Phoebe" (D2b).
- Desktop Roborazzi goldens fail locally on this MacBook also on the unmodified upstream baseline (font rendering); they were not re-recorded. CI (macos-26) will tell whether the settings-screen goldens need a re-record for the new AI Playlists settings category.
- Pre-existing upstream build defect: `recordIosKotlinInputFingerprint` (composeApp/build.gradle.kts, upstream #164) declares no inputs, so Xcode can skip the Kotlin compile after source-only changes and ship a stale binary. Workaround: delete `composeApp/build/ios-kotlin-input-fingerprint`.
- The Keychain fix (D14) also repairs ListenBrainz / Last.fm / remote-control credential storage on iOS; worth upstreaming.
- Local tooling: ninja is installed standalone in ~/.local/bin (Workbrew blocks brew); projectM ios-sim build output is git-ignored.
- The 24 "AI eval - ..." playlists from the model evaluation were deleted from the Plex server on 2026-12-17 at Benjamin's request; a re-run of the evaluation recreates them.

## Log

- 2026-12-17: T12 Unique artists checkbox wiring + spacing fix (reported by Benjamin on the iPhone).
- 2026-12-17: T11 Curate + Unique artists fix (8 -> 40 tracks on the real library).
- 2026-12-17: T10 done: Create AI Playlist row, Unique artists (persisted), artist spread in all modes, seed-from-song in track menus and the player; full gates and four real-server smokes green; Benjamin's desktop app restarted on the new build.
- 2026-12-17: Final gate and iOS/desktop smoke green; Keychain errSecParam fixed; PROGRESS final.
- 2026-12-17: Smoke tests against the real server found three real bugs (bare ids rejected on save, iOS Keychain errSecParam, iOS title under status bar) and one test-build regression (projectM search path); all fixed.
- 2026-12-17: Model evaluation (4 models) done; GLM-5.3-Flash recommended.
- 2026-12-17: T2a and T3 reviewed (1 fix round each) and committed. GLM agents get cut off when they type the literal reasoning tag; briefs forbid it. opencode agents must run Gradle in the foreground.
- 2026-12-17: repo mapped, brief v2 (Plex-native, no AudioMuse) adopted, branch feature/ai-playlists created.
