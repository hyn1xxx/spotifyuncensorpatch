package app.revanced.patches.spotify.uncensor.fingerprints

import app.revanced.patcher.fingerprint
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction

/**
 * Matches `CosmosTransport.call(service, method, payload, action)` in Spotify 9.2.8.2987 where
 * RxJava Esperanto single and stream requests build `sp://esperanto/<service>/<method>`.
 */
val CosmosRxCallFingerprint = fingerprint {
    accessFlags(AccessFlags.PRIVATE, AccessFlags.FINAL)
    returns("Lio/reactivex/rxjava3/core/Observable;")
    parameters("Ljava/lang/String;", "Ljava/lang/String;", "[B", "Ljava/lang/String;")
    strings("sp://esperanto/", "/")
    custom { method, classDef ->
        classDef.type == "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport;" &&
            method.name == "call"
    }
}

/**
 * Matches `CosmosTransport$call$mapFunc$1.invoke(Response)` in Spotify 9.2.8.2987 so all
 * Cosmos Rx stream emissions (including `ContextPlayer.GetState`) can be inspected cleanly.
 */
val CosmosRxResponseFingerprint = fingerprint {
    accessFlags(AccessFlags.PUBLIC, AccessFlags.FINAL)
    returns("[B")
    parameters("Lcom/spotify/cosmos/cosmos/Response;")
    strings("Response for [", "] returned with status code ")
    custom { method, classDef ->
        classDef.type == "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport\$call\$mapFunc\$1;" &&
            method.name == "invoke"
    }
}

/**
 * Matches `CosmosCoroutineTransport.callSingle(service, method, payload, continuation)` in
 * Spotify 9.2.8.2987.
 */
val CosmosCoroutineSingleFingerprint = fingerprint {
    accessFlags(AccessFlags.PUBLIC)
    returns("Ljava/lang/Object;")
    strings("POST")
    custom { method, classDef ->
        classDef.type == "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport;" &&
            method.name == "callSingle" &&
            method.parameterTypes.size == 4 &&
            method.parameterTypes[0].toString() == "Ljava/lang/String;" &&
            method.parameterTypes[1].toString() == "Ljava/lang/String;" &&
            method.parameterTypes[2].toString() == "[B"
    }
}

/**
 * Matches `CosmosCoroutineTransport.callStream(service, method, payload)` in Spotify 9.2.8.2987.
 */
val CosmosCoroutineStreamFingerprint = fingerprint {
    accessFlags(AccessFlags.PUBLIC)
    parameters("Ljava/lang/String;", "Ljava/lang/String;", "[B")
    custom { method, classDef ->
        classDef.type == "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport;" &&
            method.name == "callStream"
    }
}

/**
 * Matches `CosmosCoroutineTransport$callStream$1.invokeSuspend(Object)` where
 * `EsperantoCallbackRouter.resolve(Request, ResolveCallback)` subscribes to Cosmos coroutine
 * streams (`ContextPlayer.GetState`, `ConnectService.State`).
 */
val CosmosCoroutineStreamResolveFingerprint = fingerprint {
    accessFlags(AccessFlags.PUBLIC, AccessFlags.FINAL)
    returns("Ljava/lang/Object;")
    parameters("Ljava/lang/Object;")
    strings("SUB")
    custom { method, classDef ->
        classDef.type == "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport\$callStream\$1;" &&
            method.name == "invokeSuspend" &&
            method.implementation?.instructions?.any { instruction ->
                instruction is FiveRegisterInstruction &&
                    instruction.registerCount == 3 &&
                    (instruction as? ReferenceInstruction)?.reference?.toString()
                        ?.contains("EsperantoCallbackRouter;->resolve(") == true
            } == true
    }
}
