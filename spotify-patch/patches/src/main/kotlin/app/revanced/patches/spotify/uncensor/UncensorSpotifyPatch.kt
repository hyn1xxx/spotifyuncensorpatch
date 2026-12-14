package app.revanced.patches.spotify.uncensor

import app.revanced.patcher.extensions.InstructionExtensions.addInstructions
import app.revanced.patcher.extensions.InstructionExtensions.getInstructions
import app.revanced.patcher.extensions.InstructionExtensions.replaceInstruction
import app.revanced.patcher.patch.PatchExecutionException
import app.revanced.patcher.patch.bytecodePatch
import app.revanced.patcher.util.proxy.mutableTypes.MutableMethod
import app.revanced.patches.spotify.uncensor.fingerprints.AppInitFingerprint
import app.revanced.patches.spotify.uncensor.fingerprints.ConnectAndCoroutineStreamFingerprint
import app.revanced.patches.spotify.uncensor.fingerprints.CosmosCoroutineSingleFingerprint
import app.revanced.patches.spotify.uncensor.fingerprints.CosmosCoroutineStreamFingerprint
import app.revanced.patches.spotify.uncensor.fingerprints.CosmosCoroutineStreamResolveFingerprint
import app.revanced.patches.spotify.uncensor.fingerprints.CosmosRxCallFingerprint
import app.revanced.patches.spotify.uncensor.fingerprints.CosmosRxResponseFingerprint
import app.revanced.patches.spotify.uncensor.fingerprints.NativeAudioGainFingerprint
import app.revanced.patches.spotify.uncensor.fingerprints.PlayUriRedirectFingerprint
import app.revanced.patches.spotify.uncensor.fingerprints.PlayerStateStreamFingerprint
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction

/**
 * ReVanced v21 bytecode patch wiring Spotify 9.2.8.2987's `Application.onCreate` lifecycle and
 * Esperanto IPC transports (`NativeTransport`, `NativeCoroutineTransport`, `CosmosTransport`,
 * and `CosmosCoroutineTransport`) to `dev.spotifyuncensor.integrations.SpotifyPatchHooks`.
 *
 * Keeps injected method references in `classes.dex` strictly to 5 (`onEsperantoCallSingle`,
 * `startWrappedRxStream`, `startWrappedCoroutineStream`, `onCosmosResponse`,
 * `startWrappedCosmosCoroutineStream`) to stay well within the 65,535 method
 * reference budget (`65,510/65,535` in stock `classes.dex`).
 */
val uncensorSpotifyPatch = bytecodePatch(
    name = "Uncensor Spotify",
    description = "Restores uncensored tracks via L0 explicit redirect and L1 ExoPlayer stream overlay.",
) {
    compatibleWith("com.spotify.music"("9.2.8.2987"))
    extendWith("extensions/spotify-uncensor.rve")

    execute {
        // 1. Application.onCreate (classes8.dex) -> insert OverlayRuntime init right after StrictMode.setThreadPolicy
        val appOnCreate = AppInitFingerprint.method
        val superIndex = AppInitFingerprint.patternMatch.startIndex
        val appInstructions = appOnCreate.getInstructions()
        val setThreadPolicyIndex = (superIndex + 1 until appInstructions.size).firstOrNull { idx ->
            val ref = (appInstructions[idx] as? ReferenceInstruction)?.reference?.toString().orEmpty()
            ref == STRICT_MODE_SET_THREAD_POLICY || ref.contains("StrictMode;->setThreadPolicy(")
        } ?: throw PatchExecutionException(
            "Failed to locate StrictMode;->setThreadPolicy after invoke-super in ${appOnCreate.definingClass}->${appOnCreate.name}",
        )
        appOnCreate.addInstructions(
            setThreadPolicyIndex + 1,
            "invoke-static {p0}, $HOOKS_CLASS->onApplicationCreate(Landroid/content/Context;)V",
        )

        // 2. NativeTransport.callSingle (classes.dex) -> intercept Duck suppression + L0 Play/PreparePlay rewrite
        injectEsperantoSingleHook(PlayUriRedirectFingerprint.method)

        // 3. NativeCoroutineTransport.callSingle (classes.dex) -> intercept coroutine Esperanto single RPCs
        injectEsperantoSingleHook(NativeAudioGainFingerprint.method)

        // 4. NativeTransport$callStream$1.subscribe (classes.dex) -> wrap RxJava ObservableEmitter streams
        val rxStreamMethod = PlayerStateStreamFingerprint.method
        val (rxCallIndex, rxFiveReg) = findFiveRegisterCall(rxStreamMethod, "access\$handleStreamSubscription", 5)
        rxStreamMethod.replaceInstruction(
            rxCallIndex,
            "invoke-static {${formatFiveRegisters(rxFiveReg)}}, $HOOKS_CLASS->startWrappedRxStream(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)V",
        )

        // 5. NativeCoroutineTransport$callStream$1.invokeSuspend (classes.dex) -> wrap coroutine StreamCallback
        //    preserving the exact concrete callback register for ART verifier compatibility.
        val coroStreamMethod = ConnectAndCoroutineStreamFingerprint.method
        val (coroCallIndex, coroFiveReg) = findFiveRegisterCall(coroStreamMethod, "access\$startNativeStream", 5)
        coroStreamMethod.replaceInstruction(
            coroCallIndex,
            "invoke-static {${formatFiveRegisters(coroFiveReg)}}, $HOOKS_CLASS->startWrappedCoroutineStream(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[BLjava/lang/Object;)V",
        )

        // 6. CosmosTransport.call (classes.dex) -> record Cosmos Rx transport + rewrite Play / suppress Duck
        injectEsperantoSingleHook(CosmosRxCallFingerprint.method)

        // 7. CosmosCoroutineTransport.callSingle (classes.dex) -> record Cosmos coroutine transport + rewrite Play / suppress Duck
        injectEsperantoSingleHook(CosmosCoroutineSingleFingerprint.method)

        // 8. CosmosCoroutineTransport.callStream (classes.dex) -> record Cosmos coroutine stream transport
        injectEsperantoSingleHook(CosmosCoroutineStreamFingerprint.method)

        // 9. CosmosTransport$call$mapFunc$1.invoke (classes.dex) -> observe Rx Cosmos stream responses
        CosmosRxResponseFingerprint.method.addInstructions(
            0,
            "invoke-static {p0, p1}, $HOOKS_CLASS->onCosmosResponse(Ljava/lang/Object;Ljava/lang/Object;)V",
        )

        // 10. CosmosCoroutineTransport$callStream$1.invokeSuspend (classes.dex) -> wrap ResolveCallback via router.resolve
        val cosmosCoroResolveMethod = CosmosCoroutineStreamResolveFingerprint.method
        val (resolveIndex, resolveInsn) = findFiveRegisterCall(
            cosmosCoroResolveMethod,
            "EsperantoCallbackRouter;->resolve(",
            3,
        )
        val moveResultInsn = cosmosCoroResolveMethod.getInstructions().getOrNull(resolveIndex + 1) as? OneRegisterInstruction
        if (moveResultInsn == null || moveResultInsn.opcode != Opcode.MOVE_RESULT_OBJECT) {
            throw PatchExecutionException(
                "Expected move-result-object after EsperantoCallbackRouter.resolve in ${cosmosCoroResolveMethod.definingClass}->${cosmosCoroResolveMethod.name}",
            )
        }
        val lifetimeDestReg = moveResultInsn.registerA
        cosmosCoroResolveMethod.replaceInstruction(
            resolveIndex,
            "invoke-static {v${resolveInsn.registerC}, v${resolveInsn.registerD}, v${resolveInsn.registerE}}, $HOOKS_CLASS->startWrappedCosmosCoroutineStream(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
        )
        cosmosCoroResolveMethod.addInstructions(
            resolveIndex + 2,
            "check-cast v$lifetimeDestReg, Lcom/spotify/cosmos/cosmos/Lifetime;",
        )
    }
}

private fun injectEsperantoSingleHook(method: MutableMethod) {
    method.addInstructions(
        0,
        """
        invoke-static {p0, p1, p2, p3}, $HOOKS_CLASS->onEsperantoCallSingle(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)[B
        move-result-object p3
        """.trimIndent(),
    )
}

private fun findFiveRegisterCall(
    method: MutableMethod,
    targetSubstring: String,
    expectedRegisterCount: Int,
): Pair<Int, FiveRegisterInstruction> {
    val instructions = method.getInstructions()
    for ((index, instruction) in instructions.withIndex()) {
        if (instruction is FiveRegisterInstruction) {
            val ref = (instruction as? ReferenceInstruction)?.reference?.toString().orEmpty()
            if (ref.contains(targetSubstring) && instruction.registerCount == expectedRegisterCount) {
                return index to instruction
            }
        }
    }
    throw PatchExecutionException(
        "Failed to locate $expectedRegisterCount-register instruction referencing '$targetSubstring' in ${method.definingClass}->${method.name}",
    )
}

private fun formatFiveRegisters(insn: FiveRegisterInstruction): String =
    "v${insn.registerC}, v${insn.registerD}, v${insn.registerE}, v${insn.registerF}, v${insn.registerG}"

private const val HOOKS_CLASS = "Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;"
private const val STRICT_MODE_SET_THREAD_POLICY =
    "Landroid/os/StrictMode;->setThreadPolicy(Landroid/os/StrictMode\$ThreadPolicy;)V"
