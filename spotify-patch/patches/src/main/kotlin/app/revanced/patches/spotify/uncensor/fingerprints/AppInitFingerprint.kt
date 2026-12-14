package app.revanced.patches.spotify.uncensor.fingerprints

import app.revanced.patcher.fingerprint
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode

/**
 * Matches Spotify 9.2.8.2987's `Application.onCreate()` lifecycle entry point (`Lp/uqg1;->onCreate()V`,
 * superclass of `Lcom/spotify/music/SpotifyApplication;`) to initialize `OverlayRuntime.init(context)`
 * immediately after `StrictMode.setThreadPolicy(...)` following `invoke-super`.
 */
val AppInitFingerprint = fingerprint {
    accessFlags(AccessFlags.PUBLIC)
    returns("V")
    parameters()
    strings(
        "content_providers_on_create",
        "application_on_create",
    )
    opcodes(Opcode.INVOKE_SUPER)
    custom { method, classDef ->
        method.name == "onCreate" &&
            method.implementation != null &&
            !classDef.type.startsWith("Landroid/") &&
            !classDef.type.startsWith("Landroidx/")
    }
}
