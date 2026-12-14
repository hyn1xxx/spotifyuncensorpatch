package app.revanced.patches.spotify.uncensor.fingerprints

import app.revanced.patcher.fingerprint
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction

/**
 * Matches Spotify 9.2.8.2987 `NativeTransport$callStream$1.subscribe(ObservableEmitter)` to wrap
 * RxJava Esperanto state streams (`ContextPlayer.GetState`, `ConnectService.State`) preserving the
 * exact 5 registers of `access$handleStreamSubscription`.
 */
val PlayerStateStreamFingerprint = fingerprint {
    accessFlags(AccessFlags.PUBLIC)
    returns("V")
    parameters("Lio/reactivex/rxjava3/core/ObservableEmitter;")
    strings("callStream() subscription scheduled after invalidation: ")
    custom { method, classDef ->
        !classDef.type.startsWith("Landroid/") &&
            method.name == "subscribe" &&
            method.implementation?.instructions?.any { instruction ->
                instruction is FiveRegisterInstruction &&
                    (instruction as? ReferenceInstruction)?.reference?.toString()
                        ?.contains("access\$handleStreamSubscription") == true
            } == true
    }
}

/**
 * Matches Spotify 9.2.8.2987 `NativeCoroutineTransport$callStream$1.invokeSuspend(Object)` to wrap
 * coroutine Esperanto state streams (`ContextPlayer.GetState`, `ConnectService.State`) preserving
 * the exact 5 registers of `access$startNativeStream` so ART verification of the concrete callback
 * register remains intact.
 */
val ConnectAndCoroutineStreamFingerprint = fingerprint {
    accessFlags(AccessFlags.PUBLIC)
    returns("Ljava/lang/Object;")
    parameters("Ljava/lang/Object;")
    strings("call scheduled after invalidation: ")
    custom { method, classDef ->
        !classDef.type.startsWith("Landroid/") &&
            method.name == "invokeSuspend" &&
            method.implementation?.instructions?.any { instruction ->
                instruction is FiveRegisterInstruction &&
                    (instruction as? ReferenceInstruction)?.reference?.toString()
                        ?.contains("access\$startNativeStream") == true
            } == true
    }
}
