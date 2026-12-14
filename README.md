# spotify-uncensor

Audio overlay & native explicit-track redirect system for restoring uncensored Spotify tracks on Android without Spotify Local Files or audio focus conflicts.

## Repository Layout

- **`docs/ADR.md`** — [Phase 0 Architecture Decision Records](docs/ADR.md) (L0 -> L1 -> Pass-Through cascade, 100 MB `SimpleCache` singleton, internal gain mute + 180 ms fade-in, `SpotifyControlBridge` isolation, manifest/offset contracts, DEX hygiene).
- **`manifest-builder/`** — Python pipeline & CLI parsing `FkCensorData`, resolving Spotify IDs/ISRCs/explicit twins, computing audio `offset_ms` via pure-NumPy FFT cross-correlation, and emitting `manifest.json` + `.gz` + `.sha256`.
- **`overlay-core/`** — Standalone Kotlin Android library (`dev.spotifyuncensor.overlay`) implementing manifest sync, L0/L1/Pass-Through resolution, `SimpleCache`-backed Media3 ExoPlayer overlay playback, and the serialized `SyncController` FSM.
- **`test-harness/`** — Standalone Android diagnostic app exercising `overlay-core` against a simulated `SpotifyControlBridge`.
- **`spotify-patch/`** — ReVanced-style patches, API stub, and Shadow-relocated integrations bridging `overlay-core` to Spotify internals.
- **`.toolchain/`** — Portable repo-local JDK 17, Android SDK (API 35), and Gradle 8.11.1 (gitignored).

## Portable Toolchain Setup (Windows PowerShell 5.1)

Dot-source the repo-local environment script in each PowerShell session before running Gradle or Android SDK tools:

```powershell
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass -Force
. .\.toolchain\env.ps1
.\gradlew.bat --version
```

`env.ps1` configures `JAVA_HOME`, `ANDROID_HOME`, `ANDROID_SDK_ROOT`, and prepends JDK 17 + `platform-tools` to `PATH` (setting `ExecutionPolicy` at `Process` scope avoids `PSSecurityException` on default Windows PowerShell 5.1 setups without modifying machine/user policy).

## Common Commands

> Note: `settings.gradle.kts` dynamically includes each Gradle module only when its `build.gradle.kts` is present.

```powershell
# Load portable JDK 17 + Android SDK
. .\.toolchain\env.ps1

# Run overlay-core unit tests (JUnit 5)
.\gradlew.bat :overlay-core:testDebugUnitTest --info

# Run manifest-builder unit tests
cd manifest-builder
.\.venv\Scripts\python.exe -m pytest -v
```

## Architecture Summary

See [docs/ADR.md](docs/ADR.md) for the complete technical specification, including:
- `exo_pos_ms = spotify_pos_ms + offset_ms` synchronization contract
- `mirror_indices` array + backward-compatible `mirror_idx` manifest schema
- Shared `SimpleCache` key (`"uncensor:${mapping.id}:${mapping.file}"`)
- Oboe/AAudio-compatible internal gain muting and guaranteed `180ms` unmute fade-in
