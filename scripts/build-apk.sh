#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

usage() {
    cat <<'EOF'
Usage: ./scripts/build-apk.sh <stock-spotify-9.2.8.2987.apk> [output.apk] [keystore.jks]

Builds spotify-uncensor.rve, injects it into the stock Spotify APK (target: 9.2.8.2987 / 149442989),
zipaligns and signs the final APK into dist/ by default.

Environment overrides:
  ANDROID_HOME / ANDROID_SDK_ROOT   Path to Android SDK (needs platforms;android-35 & build-tools;35.0.0)
  JAVA_HOME                         Path to JDK 17+
EOF
}

if [[ $# -lt 1 || "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
    usage
    [[ $# -ge 1 ]] && exit 0 || exit 1
fi

abspath_existing_file() {
    local target="$1"
    local dir base
    dir="$(cd "$(dirname "$target")" && pwd -P)"
    base="$(basename "$target")"
    printf '%s/%s\n' "$dir" "$base"
}

abspath_for_output() {
    local target="$1"
    local dir base
    mkdir -p "$(dirname "$target")"
    dir="$(cd "$(dirname "$target")" && pwd -P)"
    base="$(basename "$target")"
    printf '%s/%s\n' "$dir" "$base"
}

read_local_properties_sdk() {
    local props="$REPO_ROOT/local.properties"
    [[ -f "$props" ]] || return 1
    local raw
    raw="$(grep -E '^[[:space:]]*sdk\.dir=' "$props" | head -n 1 | sed -E 's/^[[:space:]]*sdk\.dir=//')"
    [[ -n "$raw" ]] || return 1
    raw="${raw//\\:/:}"
    raw="${raw//\\\\/\\}"
    printf '%s\n' "$raw"
}

find_sdk_dir() {
    local candidates=()
    [[ -n "${ANDROID_HOME:-}" ]] && candidates+=("$ANDROID_HOME")
    [[ -n "${ANDROID_SDK_ROOT:-}" ]] && candidates+=("$ANDROID_SDK_ROOT")
    local local_prop_sdk=""
    if local_prop_sdk="$(read_local_properties_sdk 2>/dev/null)"; then
        candidates+=("$local_prop_sdk")
    fi
    candidates+=(
        "$REPO_ROOT/.toolchain/android-sdk"
        "$HOME/Android/Sdk"
        "$HOME/Library/Android/sdk"
        "/usr/local/lib/android/sdk"
        "/opt/android-sdk"
    )
    local dir
    for dir in "${candidates[@]}"; do
        if [[ -d "$dir" ]]; then
            printf '%s\n' "$dir"
            return 0
        fi
    done
    return 1
}

find_build_tools_dir() {
    local sdk_dir="$1"
    if [[ -x "$sdk_dir/build-tools/35.0.0/d8" && -x "$sdk_dir/build-tools/35.0.0/zipalign" && -x "$sdk_dir/build-tools/35.0.0/apksigner" ]]; then
        printf '%s\n' "$sdk_dir/build-tools/35.0.0"
        return 0
    fi
    local dir
    if [[ -d "$sdk_dir/build-tools" ]]; then
        while IFS= read -r dir; do
            if [[ -x "$dir/d8" && -x "$dir/zipalign" && -x "$dir/apksigner" ]]; then
                printf '%s\n' "$dir"
                return 0
            fi
        done < <(find "$sdk_dir/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -rV 2>/dev/null || find "$sdk_dir/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -r)
    fi
    return 1
}

find_platform_jar() {
    local sdk_dir="$1"
    if [[ -f "$sdk_dir/platforms/android-35/android.jar" ]]; then
        printf '%s\n' "$sdk_dir/platforms/android-35/android.jar"
        return 0
    fi
    local dir
    if [[ -d "$sdk_dir/platforms" ]]; then
        while IFS= read -r dir; do
            if [[ -f "$dir/android.jar" ]]; then
                printf '%s\n' "$dir/android.jar"
                return 0
            fi
        done < <(find "$sdk_dir/platforms" -mindepth 1 -maxdepth 1 -type d -name 'android-*' | sort -rV 2>/dev/null || find "$sdk_dir/platforms" -mindepth 1 -maxdepth 1 -type d -name 'android-*' | sort -r)
    fi
    return 1
}

INPUT_RAW="$1"
if [[ ! -f "$INPUT_RAW" ]]; then
    echo "Error: Input APK not found: $INPUT_RAW" >&2
    exit 1
fi
INPUT_APK="$(abspath_existing_file "$INPUT_RAW")"
OUTPUT_APK="$(abspath_for_output "${2:-$REPO_ROOT/dist/com.spotify.music-9.2.8.2987-uncensored-signed.apk}")"
KEYSTORE="$(abspath_for_output "${3:-$REPO_ROOT/dist/spotify-uncensor-debug.keystore}")"

if [[ -z "${JAVA_HOME:-}" && -x "$REPO_ROOT/.toolchain/jdk-17/bin/java" ]]; then
    export JAVA_HOME="$REPO_ROOT/.toolchain/jdk-17"
    export PATH="$JAVA_HOME/bin:$PATH"
fi

if ! command -v java >/dev/null 2>&1; then
    echo "Error: JDK 17+ is required, but 'java' was not found on PATH." >&2
    exit 1
fi

JAVA_VER_LINE="$(java -version 2>&1 | head -n 1)"
JAVA_MAJOR="$(printf '%s\n' "$JAVA_VER_LINE" | sed -E 's/.*"([0-9]+).*/\1/')"
if [[ "$JAVA_MAJOR" == "1" ]]; then
    JAVA_MAJOR="$(printf '%s\n' "$JAVA_VER_LINE" | sed -E 's/.*"1\.([0-9]+).*/\1/')"
fi
if ! [[ "$JAVA_MAJOR" =~ ^[0-9]+$ ]] || (( JAVA_MAJOR < 17 )); then
    echo "Error: JDK 17+ is required (detected: $JAVA_VER_LINE)." >&2
    exit 1
fi

SDK_DIR=""
if ! SDK_DIR="$(find_sdk_dir)"; then
    cat >&2 <<'EOF'
Error: Android SDK not found.
Install Android SDK platforms;android-35 and build-tools;35.0.0, then set ANDROID_HOME:
  sdkmanager "platforms;android-35" "build-tools;35.0.0"
  export ANDROID_HOME=/path/to/android-sdk
EOF
    exit 1
fi

export ANDROID_HOME="$SDK_DIR"
export ANDROID_SDK_ROOT="$SDK_DIR"

BUILD_TOOLS_DIR=""
if ! BUILD_TOOLS_DIR="$(find_build_tools_dir "$SDK_DIR")"; then
    cat >&2 <<EOF
Error: Missing build-tools (need d8, zipalign, apksigner) under: $SDK_DIR/build-tools
Run: sdkmanager "build-tools;35.0.0"
EOF
    exit 1
fi

PLATFORM_JAR=""
if ! PLATFORM_JAR="$(find_platform_jar "$SDK_DIR")"; then
    cat >&2 <<EOF
Error: Missing Android platform android.jar under: $SDK_DIR/platforms
Run: sdkmanager "platforms;android-35"
EOF
    exit 1
fi

echo "==> Repo root     : $REPO_ROOT"
echo "==> Input APK     : $INPUT_APK"
echo "==> Output APK    : $OUTPUT_APK"
echo "==> Keystore      : $KEYSTORE"
echo "==> Android SDK   : $SDK_DIR"
echo "==> Build-tools   : $BUILD_TOOLS_DIR"
echo "==> Platform JAR  : $PLATFORM_JAR"

if [[ -x "$BUILD_TOOLS_DIR/aapt2" ]]; then
    BADGING="$("$BUILD_TOOLS_DIR/aapt2" dump badging "$INPUT_APK" 2>/dev/null | head -n 1 || true)"
    if [[ -n "$BADGING" ]]; then
        echo "==> APK badging   : $BADGING"
        if [[ "$BADGING" != *"name='com.spotify.music'"* ]]; then
            echo "Warning: APK package does not look like com.spotify.music." >&2
        fi
        if [[ "$BADGING" != *"versionCode='149442989'"* ]]; then
            echo "Warning: Patch targets Spotify 9.2.8.2987 (versionCode 149442989). Continuing anyway..." >&2
        fi
    fi
fi

cd "$REPO_ROOT"
chmod +x "$REPO_ROOT/gradlew" || true

echo "==> [1/2] Building RVE DEX bundle..."
"$REPO_ROOT/gradlew" :spotify-patch:integrations:packageRveDex --console=plain

RVE_SRC="$REPO_ROOT/spotify-patch/integrations/build/libs/spotify-uncensor.rve"
if [[ ! -f "$RVE_SRC" ]]; then
    echo "Error: Expected RVE output not found at $RVE_SRC" >&2
    exit 1
fi

RVE_DIST="$REPO_ROOT/dist/spotify-uncensor.rve"
mkdir -p "$REPO_ROOT/dist"
cp -f "$RVE_SRC" "$RVE_DIST"

echo "==> [2/2] Patching, zipaligning, and signing APK..."
PATCHER_ARGS="--input \"$INPUT_APK\" --output \"$OUTPUT_APK\" --rve \"$RVE_DIST\" --keystore \"$KEYSTORE\" --build-tools \"$BUILD_TOOLS_DIR\""
"$REPO_ROOT/gradlew" :spotify-patch:apk-patcher-cli:run --console=plain "--args=$PATCHER_ARGS"

if [[ ! -f "$OUTPUT_APK" ]]; then
    echo "Error: Patched APK was not created at $OUTPUT_APK" >&2
    exit 1
fi

APK_BYTES="$(wc -c < "$OUTPUT_APK" | tr -d '[:space:]')"
echo ""
echo "Build complete!"
echo "  Patched APK : $OUTPUT_APK ($APK_BYTES bytes)"
echo "  RVE bundle  : $RVE_DIST"
echo ""
echo "Install on device via ADB:"
echo "  adb install -r \"$OUTPUT_APK\""
echo "  (If stock Play Store Spotify is installed, uninstall it first: adb uninstall com.spotify.music)"
echo ""
echo "Verify runtime logs after launching Spotify:"
echo "  adb logcat -s SpotifyUncensor"
