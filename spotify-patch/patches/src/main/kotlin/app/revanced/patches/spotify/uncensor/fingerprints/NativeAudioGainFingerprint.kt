package app.revanced.patches.spotify.uncensor.fingerprints

import app.revanced.patcher.fingerprint
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction

/**
 * Matches Spotify 9.2.8.2987 `NativeCoroutineTransport.callSingle(String, String, byte[], Continuation)`
 * carrying coroutine Esperanto single RPCs (explicitly rejecting legacy `AudioManager`/`AudioTrack`).
 */
val NativeAudioGainFingerprint = fingerprint {
    accessFlags(AccessFlags.PUBLIC)
    returns("Ljava/lang/Object;")
    parameters("Ljava/lang/String;", "Ljava/lang/String;", "[B", "L")
    strings("call scheduled after invalidation: ")
    custom { method, classDef ->
        val instructions = method.implementation?.instructions?.toList().orEmpty()
        val touchesLegacyAndroidAudio = instructions.any { instruction ->
            val ref = (instruction as? ReferenceInstruction)?.reference?.toString().orEmpty()
            ref.contains("Landroid/media/AudioManager;") ||
                ref.contains("Landroid/media/AudioTrack;")
        }
        val startsNativeSingle = instructions.any { instruction ->
            (instruction as? ReferenceInstruction)?.reference?.toString()
                ?.contains("access\$startNativeSingle") == true
        }

        !touchesLegacyAndroidAudio &&
            !classDef.type.startsWith("Landroid/") &&
            method.name == "callSingle" &&
            startsNativeSingle
    }
}
