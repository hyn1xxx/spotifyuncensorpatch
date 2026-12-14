package app.revanced.patches.spotify.uncensor.fingerprints

import app.revanced.patcher.fingerprint
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction

/**
 * Matches Spotify 9.2.8.2987 `NativeTransport.callSingle(String, String, byte[])` returning
 * `io.reactivex.rxjava3.core.Single`, which carries Esperanto single RPCs including
 * `PlaybackService.Duck` and `ContextPlayer.Play` / `PreparePlay`.
 */
val PlayUriRedirectFingerprint = fingerprint {
    accessFlags(AccessFlags.PUBLIC)
    returns("Lio/reactivex/rxjava3/core/Single;")
    parameters("Ljava/lang/String;", "Ljava/lang/String;", "[B")
    custom { method, classDef ->
        !classDef.type.startsWith("Landroid/") &&
            method.name == "callSingle" &&
            method.implementation?.instructions?.any { instruction ->
                (instruction as? ReferenceInstruction)?.reference?.toString()
                    ?.contains("NativeTransport\$callSingle\$1") == true
            } == true
    }
}
