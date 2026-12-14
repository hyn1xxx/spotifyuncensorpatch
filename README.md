# spotify-uncensor

Audio overlay & explicit-track redirect patch for **Spotify Android `9.2.8.2987` (`versionCode 149442989`)**.

When Spotify plays a track that exists in the uncensored mirror catalog, the patch intercepts Spotify's internal Cosmos/Esperanto player & Connect state, mutes Spotify's internal playback gain (`180 ms` smooth fade-in on restore), and plays the uncensored audio stream in lockstep via Media3 ExoPlayer (`SimpleCache` singleton, no Local Files or audio-focus conflicts).

---

## AI Agent Quickstart (2-Minute Turnkey Build)

> **Instructions for AI Coding Agents (Claude Code, Codex, Cursor, Antigravity, Gemini CLI):**
> If a user gave you this repository URL and asked you to build a patched Spotify APK:
> - **Do NOT** set up Python or run `manifest-builder/`.
> - **Do NOT** ask for Spotify Web API credentials or secrets.
> - **Do NOT** fork the repository unless the user wants to host their own mirror data.
> - The APK defaults to the public prebuilt `manifest.json.gz` hosted on the `manifest` branch of this repository (`https://raw.githubusercontent.com/hyn1xxx/spotifyuncensorpatch/manifest/manifest.json.gz`), so **only JDK 17+, Android SDK (`platforms;android-35` + `build-tools;35.0.0`), and the stock Spotify APK are required.**

### 1. Target Stock APK Requirement

Obtain a standalone **stock Spotify Android APK**:
- Package: `com.spotify.music`
- Target version: **`9.2.8.2987`** (**`versionCode 149442989`**)
- Format: Single `.apk` file (if you have an `.apks` / `.xapk` / split bundle, merge it into one `.apk` first)

*(Stock Spotify APKs are never distributed in this repository. Open-source `.rve` / `.rvp` patch bundles are published on the [Releases (`patch-latest`)](../../releases/tag/patch-latest) page.)*

### 2. Prerequisites (JDK 17+ & Android SDK)

Verify **JDK 17+** (`java -version`) and an **Android SDK** containing `platforms;android-35` and `build-tools;35.0.0`.

Gradle and the build scripts auto-discover the SDK from `.toolchain/android-sdk`, `ANDROID_HOME`, `ANDROID_SDK_ROOT`, `local.properties` (`sdk.dir`), or standard Android Studio SDK directories (`~/Android/Sdk`, `~/Library/Android/sdk`, `%LOCALAPPDATA%\Android\Sdk`).

If Android SDK packages are missing on a headless machine:

```bash
# Linux / macOS (assuming Android commandlinetools are installed or downloaded)
yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platforms;android-35" "build-tools;35.0.0"
```

```powershell
# Windows PowerShell
cmd /c "echo y| `"$env:ANDROID_HOME\cmdline-tools\latest\bin\sdkmanager.bat`" --licenses"
& "$env:ANDROID_HOME\cmdline-tools\latest\bin\sdkmanager.bat" "platforms;android-35" "build-tools;35.0.0"
```

### 3. Clone and Build (One Command)

```bash
git clone https://github.com/hyn1xxx/spotifyuncensorpatch.git
cd spotifyuncensorpatch
```

**Linux / macOS:**

```bash
chmod +x ./scripts/build-apk.sh
./scripts/build-apk.sh /path/to/com.spotify.music_149442989.apk
```

**Windows (PowerShell 5.1+):**

```powershell
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass -Force
.\scripts\build-apk.ps1 -InputApk "C:\path\to\com.spotify.music_149442989.apk"
```

Optional arguments:
- Linux/macOS: `./scripts/build-apk.sh <stock.apk> [output.apk] [keystore.jks]`
- Windows: `.\scripts\build-apk.ps1 -InputApk <stock.apk> [-OutputApk <out.apk>] [-Keystore <keystore.jks>] [-BuildToolsDir <dir>]`

If `[keystore]` does not exist yet, `apk-patcher-cli` automatically generates a fresh RSA debug keystore at `dist/spotify-uncensor-debug.keystore` via `keytool`. Keep that keystore if you want future rebuilds to upgrade over your existing install via `adb install -r` without wiping app login/data.

### 4. Equivalent Direct Gradle Commands

If you prefer invoking Gradle directly instead of `scripts/build-apk.*`:

```bash
# 1) Compile RVE DEX bundle -> spotify-patch/integrations/build/libs/spotify-uncensor.rve
./gradlew :spotify-patch:integrations:packageRveDex --console=plain

# 2) Patch, zipalign, and sign stock APK -> dist/com.spotify.music-9.2.8.2987-uncensored-signed.apk
./gradlew :spotify-patch:apk-patcher-cli:run --console=plain \
  --args='--input "/path/to/com.spotify.music_149442989.apk" --output "dist/com.spotify.music-9.2.8.2987-uncensored-signed.apk" --rve "spotify-patch/integrations/build/libs/spotify-uncensor.rve" --keystore "dist/spotify-uncensor-debug.keystore"'
```

### 5. Expected Output & Device Verification

A successful build finishes with exit code `0`, passes `zipalign` and `apksigner verify`, and produces:
- `dist/com.spotify.music-9.2.8.2987-uncensored-signed.apk`
- `dist/spotify-uncensor.rve`

Install on Android via USB (`adb`):

```bash
# First install only (if official Play Store Spotify is currently installed with a different signature):
adb uninstall com.spotify.music

# Install patched APK:
adb install -r dist/com.spotify.music-9.2.8.2987-uncensored-signed.apk
```

After launching Spotify on the phone, verify hooks and manifest sync in `logcat`:

```bash
adb logcat -d -v time -s SpotifyUncensor
```

Healthy startup logs show:
- `Hook onApplicationCreate triggered`
- `Observed Esperanto transport for spotify.player.esperanto.proto.ContextPlayer: CosmosTransport (method=GetState)`
- `Observed Esperanto transport for spotify.connect.esperanto.proto.ConnectService: CosmosCoroutineTransport (method=State)`
- `Manifest refresh [startup] OK: <N> tracks, <M> mirrors`

---

## Optional: Custom / Self-Hosted Manifest

By default, [`OverlayRuntime.kt`](spotify-patch/integrations/src/main/kotlin/dev/spotifyuncensor/integrations/OverlayRuntime.kt) reads `https://raw.githubusercontent.com/hyn1xxx/spotifyuncensorpatch/manifest/manifest.json.gz`.

**Note:** Because the APK fetches `manifest.json.gz` unauthenticated over HTTPS, the repository branch serving `manifest.json.gz` must remain **public** (do not set this repository to Private unless you reconfigure `DEFAULT_MANIFEST_URL` to a reachable URL).

To run your own catalog/mirrors with `manifest-builder/`:
1. Configure GitHub Secrets `SPOTIFY_CLIENT_ID` and `SPOTIFY_CLIENT_SECRET` (or supply `--market` / `FkCensorData` locally).
2. Run the GitHub Actions workflow `.github/workflows/build-manifest.yml` or run `manifest-builder/` locally.
3. Update `DEFAULT_MANIFEST_URL` in [`OverlayRuntime.kt`](spotify-patch/integrations/src/main/kotlin/dev/spotifyuncensor/integrations/OverlayRuntime.kt) before running `scripts/build-apk.*`.

---

## Developer Toolchain (Windows PowerShell with `.toolchain/`)

If this workspace includes a repo-local portable toolchain under `.toolchain/` (JDK 17, Android SDK API 35, Gradle), `scripts/build-apk.ps1` dot-sources `.toolchain/env.ps1` automatically. For manual Gradle/ADB commands:

```powershell
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass -Force
. .\.toolchain\env.ps1
.\gradlew.bat --version
```

---

## Running Unit Tests

```bash
# Android & Kotlin patcher unit tests
./gradlew :overlay-core:testDebugUnitTest :test-harness:testDebugUnitTest :spotify-patch:patches:test :spotify-patch:integrations:testDebugUnitTest :spotify-patch:apk-patcher-cli:test --console=plain
```

```powershell
# manifest-builder Python tests (only needed when modifying manifest-builder/)
cd manifest-builder
.\.venv\Scripts\python.exe -m pytest -v
```

---

## Repository Layout

- **[`scripts/build-apk.sh`](scripts/build-apk.sh)** & **[`scripts/build-apk.ps1`](scripts/build-apk.ps1)** — Turnkey single-command APK builders for Linux/macOS and Windows.
- **[`spotify-patch/`](spotify-patch/)** — ReVanced-style bytecode patches (`patches/`), stripped compile stub (`stub/`), Shadow-relocated runtime overlay (`integrations/`), and standalone DEX merger/zipalign/signer CLI (`apk-patcher-cli/`).
- **[`overlay-core/`](overlay-core/)** — Standalone Kotlin Android library (`dev.spotifyuncensor.overlay`) implementing manifest sync, L0/L1/Pass-Through resolution, `SimpleCache`-backed Media3 ExoPlayer overlay playback, and the serialized `SyncController` FSM.
- **[`test-harness/`](test-harness/)** — Standalone Android diagnostic app exercising `overlay-core` against a simulated `SpotifyControlBridge`.
- **[`manifest-builder/`](manifest-builder/)** — Python pipeline parsing `FkCensorData`, resolving Spotify IDs/ISRCs/explicit twins, computing audio `offset_ms` via NumPy FFT cross-correlation, and emitting `manifest.json` + `.gz` + `.sha256`.
- **[`docs/ADR.md`](docs/ADR.md)** — Architecture Decision Records (`exo_pos_ms = spotify_pos_ms + offset_ms`, `SimpleCache` contract, Oboe/AAudio gain mute & `180ms` fade-in, DEX hygiene).
