package app.revanced.patches.spotify.uncensor

import app.revanced.patcher.patch.PatchExecutionException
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
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.HiddenApiRestriction
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.MethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UncensorSpotifyPatchTest {

    @Test
    fun `AppInitFingerprint matches obfuscated Application onCreate and rejects missing startup strings`() {
        val validApp = buildAppInitClass()
        val match = AppInitFingerprint.match(listOf(validApp))
        assertNotNull(match)
        assertEquals("onCreate", match!!.method.name)

        // Negative: missing application_on_create string
        val missingStrImpl = MutableMethodImplementation(4).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("content_providers_on_create")))
            addInstruction(BuilderInstruction35c(Opcode.INVOKE_SUPER, 1, 3, 0, 0, 0, 0, dummyMethodRef("Lp/arq;", "onCreate", "V")))
            addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        }
        val missingStrClass = simpleClass(
            "Lp/badapp;",
            "Lp/arq;",
            listOf(simpleMethod("Lp/badapp;", "onCreate", emptyList(), "V", AccessFlags.PUBLIC.value, missingStrImpl)),
        )
        assertNull(AppInitFingerprint.match(listOf(missingStrClass)))
    }

    @Test
    fun `PlayUriRedirectFingerprint matches NativeTransport callSingle and rejects mismatches`() {
        val valid = buildRxCallSingleClass()
        val match = PlayUriRedirectFingerprint.match(listOf(valid))
        assertNotNull(match)
        assertEquals("callSingle", match!!.method.name)

        // Negative: private method
        val privateMethod = simpleMethod(
            "Lp/bad;",
            "callSingle",
            listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B"),
            "Lio/reactivex/rxjava3/core/Single;",
            AccessFlags.PRIVATE.value,
            valid.methods.first().implementation,
        )
        assertNull(PlayUriRedirectFingerprint.match(listOf(simpleClass("Lp/bad;", "Ljava/lang/Object;", listOf(privateMethod)))))

        // Negative: wrong return type
        val wrongReturn = simpleMethod(
            "Lp/bad2;",
            "callSingle",
            listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B"),
            "Ljava/lang/Object;",
            AccessFlags.PUBLIC.value,
            valid.methods.first().implementation,
        )
        assertNull(PlayUriRedirectFingerprint.match(listOf(simpleClass("Lp/bad2;", "Ljava/lang/Object;", listOf(wrongReturn)))))
    }

    @Test
    fun `NativeAudioGainFingerprint matches NativeCoroutineTransport callSingle and rejects AudioManager or AudioTrack`() {
        val valid = buildCoroutineCallSingleClass()
        val match = NativeAudioGainFingerprint.match(listOf(valid))
        assertNotNull(match)
        assertEquals("callSingle", match!!.method.name)

        // Negative: AudioManager usage must be rejected
        val audioManagerImpl = MutableMethodImplementation(8).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("call scheduled after invalidation: ")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    5,
                    3,
                    4,
                    5,
                    6,
                    0,
                    dummyMethodRef("Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;", "access\$startNativeSingle", "V", listOf("Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;", "Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lcom/spotify/esperanto/esperantoimpl/SingleCallback;")),
                ),
            )
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_VIRTUAL,
                    4,
                    0,
                    1,
                    2,
                    3,
                    0,
                    dummyMethodRef("Landroid/media/AudioManager;", "setStreamVolume", "V", listOf("I", "I", "I")),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        val audioManagerClass = simpleClass(
            "Lp/legacy;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lp/legacy;",
                    "callSingle",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lp/g5o;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value,
                    audioManagerImpl,
                ),
            ),
        )
        assertNull(NativeAudioGainFingerprint.match(listOf(audioManagerClass)))

        // Negative: AudioTrack usage must be rejected
        val audioTrackImpl = MutableMethodImplementation(8).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("call scheduled after invalidation: ")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    5,
                    3,
                    4,
                    5,
                    6,
                    0,
                    dummyMethodRef("Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;", "access\$startNativeSingle", "V", listOf("Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;", "Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lcom/spotify/esperanto/esperantoimpl/SingleCallback;")),
                ),
            )
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_VIRTUAL,
                    2,
                    0,
                    1,
                    0,
                    0,
                    0,
                    dummyMethodRef("Landroid/media/AudioTrack;", "setVolume", "I", listOf("F")),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        val audioTrackClass = simpleClass(
            "Lp/legacy2;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lp/legacy2;",
                    "callSingle",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lp/g5o;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value,
                    audioTrackImpl,
                ),
            ),
        )
        assertNull(NativeAudioGainFingerprint.match(listOf(audioTrackClass)))
    }

    @Test
    fun `PlayerStateStreamFingerprint matches ObservableEmitter subscribe and rejects SingleEmitter`() {
        val valid = buildRxStreamClass()
        val match = PlayerStateStreamFingerprint.match(listOf(valid))
        assertNotNull(match)
        assertEquals("subscribe", match!!.method.name)

        // Negative: SingleEmitter (NativeTransport$callSingle$1) shares same string literal but wrong parameter type
        val singleEmitterImpl = MutableMethodImplementation(6).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 2, ImmutableStringReference("callStream() subscription scheduled after invalidation: ")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    5,
                    0,
                    5,
                    1,
                    2,
                    4,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantoimpl/NativeTransport;",
                        "access\$handleSingleSubscription",
                        "V",
                        listOf("Lcom/spotify/esperanto/esperantoimpl/NativeTransport;", "Lio/reactivex/rxjava3/core/SingleEmitter;", "Ljava/lang/String;", "Ljava/lang/String;", "[B"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        }
        val singleEmitterClass = simpleClass(
            "Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callSingle\$1;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callSingle\$1;",
                    "subscribe",
                    listOf("Lio/reactivex/rxjava3/core/SingleEmitter;"),
                    "V",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    singleEmitterImpl,
                ),
            ),
        )
        assertNull(PlayerStateStreamFingerprint.match(listOf(singleEmitterClass)))
    }

    @Test
    fun `ConnectAndCoroutineStreamFingerprint matches invokeSuspend calling access startNativeStream`() {
        val valid = buildCoroutineStreamClass()
        val match = ConnectAndCoroutineStreamFingerprint.match(listOf(valid))
        assertNotNull(match)
        assertEquals("invokeSuspend", match!!.method.name)
    }

    @Test
    fun `Cosmos fingerprints match CosmosTransport and CosmosCoroutineTransport classes and reject wrong signatures`() {
        val cosmosRx = buildCosmosTransportClass()
        assertNotNull(CosmosRxCallFingerprint.match(listOf(cosmosRx)))

        val cosmosMapFunc = buildCosmosMapFuncClass()
        assertNotNull(CosmosRxResponseFingerprint.match(listOf(cosmosMapFunc)))

        val cosmosCoro = buildCosmosCoroutineTransportClass()
        assertNotNull(CosmosCoroutineSingleFingerprint.match(listOf(cosmosCoro)))
        assertNotNull(CosmosCoroutineStreamFingerprint.match(listOf(cosmosCoro)))

        val cosmosCoroResolve = buildCosmosCoroutineStreamResolveClass()
        assertNotNull(CosmosCoroutineStreamResolveFingerprint.match(listOf(cosmosCoroResolve)))

        // Negative: CosmosRxCallFingerprint rejects CosmosTransport$other
        val wrongClass = simpleClass(
            "Lcom/spotify/esperanto/esperantocosmos/OtherTransport;",
            "Ljava/lang/Object;",
            cosmosRx.methods.map {
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/OtherTransport;",
                    it.name,
                    it.parameterTypes.map { p -> p.toString() },
                    it.returnType,
                    it.accessFlags,
                    it.implementation,
                )
            },
        )
        assertNull(CosmosRxCallFingerprint.match(listOf(wrongClass)))
    }

    @Test
    fun `uncensorSpotifyPatch emits all 10 hook points with exact register preservation and check-cast placement`() {
        assertEquals("Uncensor Spotify", uncensorSpotifyPatch.name)
        assertTrue(
            uncensorSpotifyPatch.compatiblePackages.any {
                it.name == "com.spotify.music" && it.versions.contains("9.2.8.2987")
            },
        )
        assertEquals("extensions/spotify-uncensor.rve", uncensorSpotifyPatch.extension)

        val classes = listOf(
            buildAppInitClass(),
            buildRxCallSingleClass(),
            buildCoroutineCallSingleClass(),
            buildRxStreamClass(),
            buildCoroutineStreamClass(),
            buildCosmosTransportClass(),
            buildCosmosMapFuncClass(),
            buildCosmosCoroutineTransportClass(),
            buildCosmosCoroutineStreamResolveClass(),
        )
        val context = uncensorSpotifyPatch.execute(classes)

        val hookRefs = context.classes
            .flatMap { it.methods }
            .flatMap { it.implementation?.instructions.orEmpty() }
            .mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
            .filter { it.definingClass == "Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;" }
            .map { "${it.definingClass}->${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" }

        assertEquals(1, hookRefs.count { it == "Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->onApplicationCreate(Landroid/content/Context;)V" })
        assertEquals(5, hookRefs.count { it == "Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->onEsperantoCallSingle(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)[B" })
        assertEquals(1, hookRefs.count { it == "Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->startWrappedRxStream(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)V" })
        assertEquals(1, hookRefs.count { it == "Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->startWrappedCoroutineStream(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[BLjava/lang/Object;)V" })
        assertEquals(1, hookRefs.count { it == "Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->onCosmosResponse(Ljava/lang/Object;Ljava/lang/Object;)V" })
        assertEquals(1, hookRefs.count { it == "Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->startWrappedCosmosCoroutineStream(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" })

        // Verify AppInit hook is placed immediately after StrictMode;->setThreadPolicy
        val appMethod = context.classBy { it.type == "Lp/uqg1;" }!!.methods.first { it.name == "onCreate" }
        val appInsns = appMethod.implementation!!.instructions
        val strictModeIdx = appInsns.indexOfFirst {
            (it as? ReferenceInstruction)?.reference?.toString()?.contains("StrictMode;->setThreadPolicy") == true
        }
        val appHookIdx = appInsns.indexOfFirst {
            ((it as? ReferenceInstruction)?.reference as? MethodReference)?.name == "onApplicationCreate"
        }
        assertEquals(strictModeIdx + 1, appHookIdx)

        // Verify FiveRegisterInstruction register preservation for Hook 4 (0, 5, 1, 2, 4)
        val rxStreamMethod = context.classBy { it.type.contains("NativeTransport\$callStream\$1") }!!.methods.first { it.name == "subscribe" }
        val rxHookInsn = rxStreamMethod.implementation!!.instructions
            .filterIsInstance<FiveRegisterInstruction>()
            .first { ((it as ReferenceInstruction).reference as MethodReference).name == "startWrappedRxStream" }
        assertEquals(listOf(0, 5, 1, 2, 4), listOf(rxHookInsn.registerC, rxHookInsn.registerD, rxHookInsn.registerE, rxHookInsn.registerF, rxHookInsn.registerG))

        // Verify FiveRegisterInstruction register preservation for Hook 5 (2, 5, 6, 7, 11)
        val coroStreamMethod = context.classBy { it.type.contains("NativeCoroutineTransport\$callStream\$1") }!!.methods.first { it.name == "invokeSuspend" }
        val coroHookInsn = coroStreamMethod.implementation!!.instructions
            .filterIsInstance<FiveRegisterInstruction>()
            .first { ((it as ReferenceInstruction).reference as MethodReference).name == "startWrappedCoroutineStream" }
        assertEquals(listOf(2, 5, 6, 7, 11), listOf(coroHookInsn.registerC, coroHookInsn.registerD, coroHookInsn.registerE, coroHookInsn.registerF, coroHookInsn.registerG))

        // Verify Hook 10 register preservation ({4, 8, 1}) and check-cast v8, Lcom/spotify/cosmos/cosmos/Lifetime;
        val cosmosResolveMethod = context.classBy {
            it.type == "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport\$callStream\$1;"
        }!!.methods.first { it.name == "invokeSuspend" }
        val cosmosInsns = cosmosResolveMethod.implementation!!.instructions.toList()
        val cosmosHookIdx = cosmosInsns.indexOfFirst {
            ((it as? ReferenceInstruction)?.reference as? MethodReference)?.name == "startWrappedCosmosCoroutineStream"
        }
        val cosmosHookInsn = cosmosInsns[cosmosHookIdx] as FiveRegisterInstruction
        assertEquals(listOf(4, 8, 1), listOf(cosmosHookInsn.registerC, cosmosHookInsn.registerD, cosmosHookInsn.registerE))
        val moveInsn = cosmosInsns[cosmosHookIdx + 1] as OneRegisterInstruction
        assertEquals(Opcode.MOVE_RESULT_OBJECT, moveInsn.opcode)
        assertEquals(8, moveInsn.registerA)
        val checkCastInsn = cosmosInsns[cosmosHookIdx + 2]
        assertEquals(Opcode.CHECK_CAST, checkCastInsn.opcode)
        assertEquals(8, (checkCastInsn as OneRegisterInstruction).registerA)
        assertEquals("Lcom/spotify/cosmos/cosmos/Lifetime;", ((checkCastInsn as ReferenceInstruction).reference as TypeReference).type)
    }

    @Test
    fun `uncensorSpotifyPatch throws PatchExecutionException when a required fingerprint is missing`() {
        val incompleteClasses = listOf(buildAppInitClass(), buildRxCallSingleClass())
        assertThrows(PatchExecutionException::class.java) {
            uncensorSpotifyPatch.execute(incompleteClasses)
        }
    }

    private fun buildAppInitClass(): ClassDef {
        val impl = MutableMethodImplementation(13).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference("content_providers_on_create")))
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference("application_on_create")))
            addInstruction(BuilderInstruction35c(Opcode.INVOKE_SUPER, 1, 12, 0, 0, 0, 0, dummyMethodRef("Lp/arq;", "onCreate", "V")))
            addInstruction(BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, dummyMethodRef("Landroid/os/StrictMode;", "setThreadPolicy", "V", listOf("Landroid/os/StrictMode\$ThreadPolicy;"))))
            addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        }
        return simpleClass(
            "Lp/uqg1;",
            "Lp/arq;",
            listOf(simpleMethod("Lp/uqg1;", "onCreate", emptyList(), "V", AccessFlags.PUBLIC.value or AccessFlags.FINAL.value, impl)),
        )
    }

    private fun buildRxCallSingleClass(): ClassDef {
        val impl = MutableMethodImplementation(5).apply {
            addInstruction(BuilderInstruction21c(Opcode.NEW_INSTANCE, 0, ImmutableTypeReference("Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callSingle\$1;")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_DIRECT,
                    5,
                    0,
                    1,
                    2,
                    3,
                    4,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callSingle\$1;",
                        "<init>",
                        "V",
                        listOf("Lcom/spotify/esperanto/esperantoimpl/NativeTransport;", "Ljava/lang/String;", "Ljava/lang/String;", "[B"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantoimpl/NativeTransport;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantoimpl/NativeTransport;",
                    "callSingle",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B"),
                    "Lio/reactivex/rxjava3/core/Single;",
                    AccessFlags.PUBLIC.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCoroutineCallSingleClass(): ClassDef {
        val impl = MutableMethodImplementation(10).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("call scheduled after invalidation: ")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    5,
                    5,
                    6,
                    7,
                    8,
                    3,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;",
                        "access\$startNativeSingle",
                        "V",
                        listOf("Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;", "Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lcom/spotify/esperanto/esperantoimpl/SingleCallback;"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 5))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;",
                    "callSingle",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lp/g5o;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildRxStreamClass(): ClassDef {
        val impl = MutableMethodImplementation(6).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 2, ImmutableStringReference("callStream() subscription scheduled after invalidation: ")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    5,
                    0,
                    5,
                    1,
                    2,
                    4,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantoimpl/NativeTransport;",
                        "access\$handleStreamSubscription",
                        "V",
                        listOf("Lcom/spotify/esperanto/esperantoimpl/NativeTransport;", "Lio/reactivex/rxjava3/core/ObservableEmitter;", "Ljava/lang/String;", "Ljava/lang/String;", "[B"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callStream\$1;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callStream\$1;",
                    "subscribe",
                    listOf("Lio/reactivex/rxjava3/core/ObservableEmitter;"),
                    "V",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCoroutineStreamClass(): ClassDef {
        val impl = MutableMethodImplementation(12).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("call scheduled after invalidation: ")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    5,
                    2,
                    5,
                    6,
                    7,
                    11,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;",
                        "access\$startNativeStream",
                        "V",
                        listOf("Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;", "Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lcom/spotify/esperanto/esperantoimpl/StreamCallback;"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 10))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport\$callStream\$1;",
            "Lp/y3j1;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport\$callStream\$1;",
                    "invokeSuspend",
                    listOf("Ljava/lang/Object;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCosmosTransportClass(): ClassDef {
        val impl = MutableMethodImplementation(7).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("sp://esperanto/")))
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference("/")))
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport;",
                    "call",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B", "Ljava/lang/String;"),
                    "Lio/reactivex/rxjava3/core/Observable;",
                    AccessFlags.PRIVATE.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCosmosMapFuncClass(): ClassDef {
        val impl = MutableMethodImplementation(6).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("Response for [")))
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference("] returned with status code ")))
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport\$call\$mapFunc\$1;",
            "Lp/m4e0;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport\$call\$mapFunc\$1;",
                    "invoke",
                    listOf("Lcom/spotify/cosmos/cosmos/Response;"),
                    "[B",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCosmosCoroutineTransportClass(): ClassDef {
        val singleImpl = MutableMethodImplementation(7).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("POST")))
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        val streamImpl = MutableMethodImplementation(10).apply {
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport;",
                    "callSingle",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lp/g5o;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value,
                    singleImpl,
                ),
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport;",
                    "callStream",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B"),
                    "Lp/ee50;",
                    AccessFlags.PUBLIC.value,
                    streamImpl,
                ),
            ),
        )
    }

    private fun buildCosmosCoroutineStreamResolveClass(): ClassDef {
        val impl = MutableMethodImplementation(9).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 6, ImmutableStringReference("SUB")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_INTERFACE,
                    3,
                    4,
                    8,
                    1,
                    0,
                    0,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantocosmos/EsperantoCallbackRouter;",
                        "resolve",
                        "Lcom/spotify/cosmos/cosmos/Lifetime;",
                        listOf("Lcom/spotify/cosmos/cosmos/Request;", "Lcom/spotify/cosmos/cosmos/ResolveCallback;"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 8))
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 8))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport\$callStream\$1;",
            "Lp/y3j1;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport\$callStream\$1;",
                    "invokeSuspend",
                    listOf("Ljava/lang/Object;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun simpleMethod(
        definingClass: String,
        name: String,
        paramTypes: List<String>,
        returnType: String,
        accessFlags: Int,
        implementation: MethodImplementation?,
    ): ImmutableMethod {
        val params = paramTypes.map { ImmutableMethodParameter(it, emptySet<Annotation>(), null) }
        return ImmutableMethod(
            definingClass,
            name,
            params,
            returnType,
            accessFlags,
            emptySet<Annotation>(),
            emptySet<HiddenApiRestriction>(),
            implementation,
        )
    }

    private fun simpleClass(
        type: String,
        superclass: String,
        methods: List<ImmutableMethod>,
    ): ClassDef = ImmutableClassDef(
        type,
        AccessFlags.PUBLIC.value,
        superclass,
        emptyList(),
        null,
        emptyList(),
        emptyList(),
        methods,
    )

    private fun dummyMethodRef(
        definingClass: String,
        name: String,
        returnType: String,
        params: List<String> = emptyList(),
    ): MethodReference = ImmutableMethodReference(definingClass, name, params, returnType)
}
