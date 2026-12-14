# Phase 0 Architecture Decision Records (ADR)

- **Status:** Accepted
- **Date:** 2026-12-14
- **Scope:** Repository-wide architecture across `manifest-builder`, `overlay-core`, `test-harness`, and `spotify-patch`.

---

## Context

`spotify-uncensor` restores uncensored audio for tracks that are muted, censored, or region-restricted in Spotify on Android, without corrupting user libraries, tripping Spotify playback loops, or breaking across Spotify updates (`9.1.88+`) and Spotify Connect sessions.

---

## ADR-001: L0 -> L1 -> Pass-Through Resolution Cascade

Track resolution follows a strict three-tier priority order inside `TrackResolver`:

1. **L0 — Native Explicit Redirect (`RedirectNative`)**
   - If a manifest entry provides `explicit_id` (`explicitId != null && explicitId != spotifyId`), `explicitId` is not in `failedExplicitIds`, and `SpotifyControlBridge.isExplicitTrackAvailable(explicitId)` returns `true`, redirect Spotify natively via `spotify:track:<explicitId>`.
   - Works on both local device playback and Spotify Connect remote devices.
   - Protected against redirect bounce-back loops via `pendingL0Redirect` tracking in `SyncController` and thread-safe `failedExplicitIds` (`ConcurrentHashMap.newKeySet()`).

2. **L1 — Stream Overlay (`StreamOverlay`)**
   - Engages only when `isLocalDevice == true` (cannot overlay audio onto remote Spotify Connect speakers) and `candidateUrls` is non-empty.
   - Performs an offline/cache gate **before** engaging mute: if `!isNetworkAvailable && !isCachedLocally(cacheKey)`, returns `PassThrough(OFFLINE_UNCACHED)` immediately so Spotify is never silenced for an unplayable stream.

3. **Pass-Through (`PassThrough`)**
   - Default/fallback state (unmapped track, Connect device without L0 explicit availability, offline uncached, or stream failure). Leaves native Spotify audio completely untouched and unmuted.

---

## ADR-002: Streaming Overlay + Process-Wide 100 MB `SimpleCache` Singleton (No Local Files)

- **No Spotify Local Files:** Injecting MP3s into Android MediaStore / Spotify Local Files is brittle, pollutes user libraries, fails to align arbitrary track durations/offsets, and triggers unpredictable re-indexing.
- **Process-Wide `SimpleCache` Singleton:** `OverlayCacheManager` enforces a strict `@Synchronized` process-wide `SimpleCache` singleton at `File(context.applicationContext.cacheDir, "overlay_stream_cache")` backed by `LeastRecentlyUsedCacheEvictor(100L * 1024 * 1024)` and `StandaloneDatabaseProvider(context.applicationContext)`. Multiple `SimpleCache` instances on one directory cause database lock failures and cache corruption.
- **Extensionless MP3 Playback & Failover:** Mirror files (`tracks/<yandex_id>`) are extensionless MP3s. `StreamOverlayPlayer` uses `ProgressiveMediaSource.Factory(cacheDataSourceFactory, DefaultExtractorsFactory())` over `OkHttpDataSource.Factory` (`connectTimeout = 2200ms`, `readTimeout = 5000ms`, `retryOnConnectionFailure(false)`), with sequential failover across `candidateUrls`, a buffering timeout watchdog, and `prefetchNext` (`CacheWriter` pre-fetching the first 384 KB on `Dispatchers.IO`, cancelling any prior prefetch `Job` and `CacheWriter.cancel()`).

---

## ADR-003: Mute Control (Spotify 9.1.88+ Oboe/AAudio Internal Gain) & `handleAudioFocus = false`

- **Internal Gain Mute (No Stream Volume Hack):** Muting Android `AudioManager.STREAM_MUSIC` would silence the overlay ExoPlayer alongside Spotify. Furthermore, Spotify `9.1.88+` uses Oboe/AAudio native C++ output sinks, bypassing Java-level `AudioTrack` volume hooks. Therefore, `SpotifyControlBridge.setNativeMuted(muted, fadeMs)` encapsulates native/internal gain muting inside `spotify-patch`, leaving system media volume untouched.
- **Guaranteed Unmute with 180 ms Fade-In:** Whenever playback stops, errors, seeks/pauses/switches tracks or switches to Spotify Connect, ExoPlayer immediately stops and clears items (`stop()`, `clearMediaItems()`) and **always** restores Spotify audio via `setNativeMuted(false, 180L)`. Spotify must never remain permanently muted.
- **`handleAudioFocus = false`:** ExoPlayer configures `setAudioAttributes(attrs, /* handleAudioFocus = */ false)`. Requesting audio focus from the overlay player would cause Spotify to interpret the focus loss as another app taking over and auto-pause itself.

---

## ADR-004: `SpotifyControlBridge` Isolation Boundary

- `overlay-core` has zero dependency on `spotify-patch`, ReVanced APIs, or obfuscated Spotify classes.
- All Spotify state reads and control actions go through `SpotifyControlBridge`, `NetworkStatusProvider`, and `OverlayEventListener`.
- Every obfuscated Spotify hook assumption lives strictly inside `spotify-patch` and is annotated `TODO(verify-in-jadx)`.
- This boundary enables fast JVM unit tests (`JUnit 5`, `MockK`, `MockWebServer`, `kotlinx-coroutines-test`) and isolated on-device integration testing in `test-harness`.

---

## ADR-005: Manifest Contract, `mirror_indices`, `offset_ms` Sign Convention, and Shared `cacheKey`

- **Schema & Mirrors (`mirror_indices` + `mirror_idx`):**
  - Manifest JSON carries `version`, `generated_at`, top-level `mirrors[]` (e.g. primary `raw.githubusercontent.com` and CDN `cdn.jsdelivr.net`), and `tracks[]` entries (`id`, `isrc`, `explicit_id`, `mirror_indices`, `file`, `offset_ms`, `duration_ms`, `needs_offset_review`).
  - `ManifestParser` reads `mirror_indices: [0, 1]` as the canonical array and maintains backward compatibility with legacy scalar `mirror_idx: 0`.
  - Transport supports gzip magic bytes (`0x1F 0x8B`), HTTP `ETag` (`If-None-Match` / `304 Not Modified`), atomic cache writes, and `bySpotifyId` + case-insensitive `byIsrc` fallback for relinked tracks.
- **`offset_ms` Sign Convention:**
  - Defined strictly as:
    $$\text{exo\_pos\_ms} = \text{spotify\_pos\_ms} + \text{offset\_ms}$$
  - `manifest-builder` computes `offset_ms` via pure-NumPy RMS energy envelope extraction and FFT cross-correlation (`np.fft.rfft` / `irfft`) with parabolic peak refinement over the first 20–30 seconds.
  - `SyncController` runs a serialized FSM (`PassThrough` / `Active` / `PlayingTail`) and triggers a corrective seek when `abs((spotifyPosMs + offsetMs) - exoPosMs) > 200L`, alongside immediate reactions to `SEEK`, `PLAY_PAUSE`, `USER_PAUSE`, `TRACK_CHANGE`, and `DEVICE_CHANGE`.
  - When the uncensored stream outlasts Spotify's censored track (`originalDurationMs > durationMs + 500L`), reaching `durationMs - 500L` enters `PlayingTail`, pauses Spotify (`pauseNative()`), absorbs the single expected `awaitingInternalPauseEcho`, and unmutes + calls `skipToNext()` when the overlay finishes (while aborting cleanly on user pause/seek/track/device change).
- **Shared `cacheKey`:**
  - Deterministic cache key `"uncensor:${mapping.id}:${mapping.file}"` is shared across `TrackResolver.isCachedLocally`, `StreamOverlayPlayer` playback, and `prefetchNext`, ensuring mirror failover and prefetch share the exact same `SimpleCache` entry.

---

## ADR-006: DEX Hygiene (`org.json` + Shadow Relocation)

- Patching inside Spotify's APK shares a constrained DEX space and runtime classpath with Spotify's own bundled libraries.
- `overlay-core` restricts runtime dependencies to `media3-exoplayer`, `media3-datasource-okhttp`, `media3-database`, `okhttp`, and `kotlinx-coroutines-android`, using Android's built-in `org.json` instead of reflection-heavy JSON libraries (Gson/Moshi/Jackson/Retrofit). (`org.json:json` is included only for JVM unit tests.)
- `spotify-patch:integrations` applies Gradle Shadow (`com.gradleup.shadow`) to relocate `okhttp3`, `okio`, `kotlin`, and `kotlinx.coroutines` so injected dependencies never collide with Spotify's bundled versions at runtime.

---

## ADR-007: Portable Repo-Local Toolchain & Dynamic Module Inclusion

- Builds use a self-contained `.toolchain/` (Temurin JDK 17, Android SDK `platforms;android-35` + `build-tools;35.0.0`, Gradle 8.11.1 wrapper) wired via `.toolchain/env.ps1` and `local.properties`.
- `settings.gradle.kts` dynamically includes `:overlay-core`, `:test-harness`, `:spotify-patch:revanced-api-stub`, `:spotify-patch:patches`, and `:spotify-patch:integrations` only when `<dir>/build.gradle.kts` exists, allowing modules to be built and tested independently during parallel development.
