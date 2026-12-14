package dev.spotifyuncensor.integrations

import android.content.Context
import dev.spotifyuncensor.overlay.model.PlayerSnapshot
import dev.spotifyuncensor.overlay.model.ResolveAction
import dev.spotifyuncensor.overlay.model.SnapshotEventType
import dev.spotifyuncensor.overlay.model.TrackContext
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Static smali-invoked entry points bridging Spotify bytecode hooks into [OverlayRuntime] and
 * Spotify 9.2.8.2987's Esperanto IPC layer (`NativeTransport` & `NativeCoroutineTransport`).
 *
 * Every public `@JvmStatic` entry point catches [Throwable] so overlay runtime errors can never
 * destabilize or crash the host Spotify process.
 */
object SpotifyPatchHooks {

    private const val SPOTIFY_TRACK_URI_PREFIX = "spotify:track:"
    private const val TIMESTAMP_CLOCK_TOLERANCE_MS = 2_000L
    private const val MAX_PACKET_AGE_MS = 1_500L
    private const val DUPLICATE_STATE_WINDOW_MS = 250L
    private const val COSMOS_ESPERANTO_PREFIX = "sp://esperanto/"
    private const val RX_OBSERVABLE_EMITTER_CLASS = "io.reactivex.rxjava3.core.ObservableEmitter"
    private const val RX_CONSUMER_CLASS = "io.reactivex.rxjava3.functions.Consumer"
    private const val ESPERANTO_SINGLE_CALLBACK_CLASS = "com.spotify.esperanto.esperantoimpl.SingleCallback"
    private const val ESPERANTO_STREAM_CALLBACK_CLASS = "com.spotify.esperanto.esperantoimpl.StreamCallback"
    private const val COSMOS_CALLBACK_ROUTER_CLASS = "com.spotify.esperanto.esperantocosmos.EsperantoCallbackRouter"
    private const val COSMOS_RESOLVE_CALLBACK_CLASS = "com.spotify.cosmos.cosmos.ResolveCallback"
    private const val COSMOS_REQUEST_CLASS = "com.spotify.cosmos.cosmos.Request"
    private const val COSMOS_HTTP_OK = 200

    private enum class InterceptedStream {
        NONE,
        PLAYER_STATE,
        CONNECT_STATE,
    }

    private data class LivePlaybackState(
        val trackId: String?,
        val isrc: String?,
        val nextTrackId: String?,
        val nextIsrc: String?,
        val title: String? = null,
        val artists: List<String> = emptyList(),
        val nextTitle: String? = null,
        val nextArtists: List<String> = emptyList(),
        val isExplicit: Boolean? = null,
        val basePositionMs: Long,
        val basePositionAtReceiptMs: Long = basePositionMs,
        val durationMs: Long,
        val stateTimestampMs: Long,
        val receivedAtMs: Long,
        val receivedMonotonicMs: Long = receivedAtMs,
        val isPlaying: Boolean,
        val isPaused: Boolean,
        val isBuffering: Boolean,
        val isLocalDevice: Boolean,
    ) {
        val effectiveIsPlaying: Boolean
            get() = isPlaying && !isPaused
    }

    private data class StatePacketSignature(
        val trackUri: String?,
        val isrc: String?,
        val nextTrackUri: String?,
        val nextIsrc: String?,
        val title: String?,
        val artists: List<String>,
        val nextTitle: String?,
        val nextArtists: List<String>,
        val positionAsOfTimestampMs: Long,
        val timestampMs: Long,
        val durationMs: Long,
        val isPlaying: Boolean,
        val isPaused: Boolean,
        val isBuffering: Boolean,
        val isLocalDevice: Boolean,
        val receivedAtMs: Long,
    )

    private val snapshotDiffLock = Any()
    private val liveStateLock = Any()
    private val internalDispatchGuard = ThreadLocal<Boolean>()

    private var lastSnapshotForDiff: PlayerSnapshot? = null
    private var lastLiveSnapshotForDiff: LivePlaybackState? = null
    private var liveState: LivePlaybackState? = null
    private var lastPacketSignature: StatePacketSignature? = null
    private var currentIsLocalDevice: Boolean = true

    @Volatile
    private var customClockMs: (() -> Long)? = null

    internal var clockMs: () -> Long
        get() = customClockMs ?: { System.currentTimeMillis() }
        set(value) {
            customClockMs = value
        }

    private fun monotonicNowMs(): Long =
        customClockMs?.invoke() ?: (System.nanoTime() / 1_000_000L)

    @Volatile
    private var lastPlayOrigin: EsperantoProtoCodec.PlayOriginData? = null

    @Volatile
    private var nativeTransportRef: WeakReference<Any>? = null

    @Volatile
    private var nativeCoroutineTransportRef: WeakReference<Any>? = null

    @Volatile
    private var cosmosTransportRef: WeakReference<Any>? = null

    @Volatile
    private var cosmosCoroutineTransportRef: WeakReference<Any>? = null

    private val serviceTransports = ConcurrentHashMap<String, WeakReference<Any>>()
    private val loggedServiceTransports = ConcurrentHashMap.newKeySet<String>()
    private val loggedCosmosStreams = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var boundGainControllerRef: WeakReference<Any>? = null

    @Volatile
    private var boundGainMethodName: String? = null

    /**
     * Hook 1 (`AppInitFingerprint`): invoked from `Lp/uqg1;->onCreate()V` after
     * `StrictMode.setThreadPolicy(...)`.
     */
    @JvmStatic
    fun onApplicationCreate(context: Context?) {
        try {
            if (context == null) return
            OverlayRuntime.logInfo("Hook onApplicationCreate triggered")
            OverlayRuntime.init(context)
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("onApplicationCreate failed: ${t.message}", t)
            // Never allow overlay initialization failures to crash Spotify startup.
        }
    }

    /**
     * Hooks 2, 3, 6, 7 & 8: invoked at entry of `NativeTransport.callSingle`,
     * `NativeCoroutineTransport.callSingle`, `CosmosTransport.call`,
     * `CosmosCoroutineTransport.callSingle`, and `CosmosCoroutineTransport.callStream`.
     */
    @JvmStatic
    fun onEsperantoCallSingle(
        transport: Any?,
        service: String?,
        method: String?,
        payload: ByteArray?,
    ): ByteArray? {
        return try {
            recordTransport(transport, service = service, methodHint = method, isCoroutineHint = false)
            if (internalDispatchGuard.get() == true) {
                return payload
            }
            if (payload == null) {
                return null
            }

            if (service == EsperantoProtoCodec.SERVICE_PLAYBACK &&
                method == EsperantoProtoCodec.METHOD_DUCK
            ) {
                val bridge = OverlayRuntime.getBridgeOrNull()
                if (bridge?.isNativeMuted == true) {
                    val duck = EsperantoProtoCodec.decodeDuckRequest(payload)
                    if (duck.action == EsperantoProtoCodec.DUCK_ACTION_STOP ||
                        duck.volume > 0.0 ||
                        duck.fadeDurationMs > 0
                    ) {
                        OverlayRuntime.logInfo(
                            "Suppressed host PlaybackService.Duck(action=${duck.action}, vol=${duck.volume}) while muted",
                        )
                        return EsperantoProtoCodec.encodeDuckRequest(
                            action = EsperantoProtoCodec.DUCK_ACTION_START,
                            volume = 0.0,
                            fadeDurationMs = 0,
                        )
                    }
                }
                return payload
            }

            if (service == EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER &&
                (method == EsperantoProtoCodec.METHOD_PLAY || method == EsperantoProtoCodec.METHOD_PREPARE_PLAY)
            ) {
                val isPreparePlayOnly = method == EsperantoProtoCodec.METHOD_PREPARE_PLAY
                val result = EsperantoProtoCodec.rewritePlayRequestIfL0(
                    bytes = payload,
                    isPreparePlayOnly = isPreparePlayOnly,
                ) { uri ->
                    val redirected = interceptPlayUri(uri)
                    if (redirected != null && redirected != uri) redirected else null
                }
                if (result.playOrigin != null && result.playOrigin.featureIdentifier.isNotEmpty()) {
                    lastPlayOrigin = result.playOrigin
                }
                if (result.rewritten) {
                    OverlayRuntime.logInfo("L0 Play rewrite applied on $service.$method")
                    return result.bytes
                }
                val targetUri = EsperantoProtoCodec.extractTargetPlayTrackUri(
                    bytes = payload,
                    isPreparePlayOnly = isPreparePlayOnly,
                )
                val targetTrackId = extractTrackId(targetUri)
                if (targetTrackId != null) {
                    val isLocal = synchronized(liveStateLock) { currentIsLocalDevice }
                    val preMuted = OverlayRuntime.getSyncControllerOrNull()
                        ?.preMuteIfL1Track(targetTrackId, isLocal) == true
                    if (preMuted) {
                        OverlayRuntime.logInfo(
                            "Pre-muted L1 target track=$targetTrackId on $service.$method",
                        )
                    }
                }
            }

            payload
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("onEsperantoCallSingle($service.$method) failed: ${t.message}", t)
            payload
        }
    }

    /**
     * Hook 4 (`PlayerStateStreamFingerprint`): replaces `NativeTransport.access$handleStreamSubscription`
     * inside `NativeTransport$callStream$1.subscribe(ObservableEmitter)`, wrapping `emitter` with a
     * reflection proxy for `ContextPlayer.GetState` and `ConnectService.State`.
     */
    @JvmStatic
    fun startWrappedRxStream(
        transport: Any?,
        emitter: Any?,
        service: String?,
        method: String?,
        payload: ByteArray?,
    ) {
        try {
            recordTransport(transport, service = service, methodHint = method, isCoroutineHint = false)
            if (transport == null) return

            val streamKind = classifyInterceptedStream(service, method)
            if (streamKind != InterceptedStream.NONE) {
                OverlayRuntime.logInfo("Subscribed Rx Esperanto stream: $service.$method")
            }
            val targetEmitter = if (streamKind != InterceptedStream.NONE && emitter != null) {
                wrapObservableEmitter(emitter, streamKind) ?: emitter
            } else {
                emitter
            }

            invokeRxStreamStart(
                transport = transport,
                emitter = targetEmitter,
                service = service,
                method = method,
                payload = payload,
            )
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("startWrappedRxStream($service.$method) failed: ${t.message}", t)
            try {
                if (transport != null) {
                    invokeRxStreamStart(transport, emitter, service, method, payload)
                }
            } catch (_: Throwable) {
                // Swallow to preserve host stability.
            }
        }
    }

    /**
     * Hook 5 (`ConnectAndCoroutineStreamFingerprint`): replaces `NativeCoroutineTransport.access$startNativeStream`
     * inside `NativeCoroutineTransport$callStream$1.invokeSuspend`, wrapping `callback` with a
     * reflection proxy for `ContextPlayer.GetState` and `ConnectService.State` while leaving the
     * caller's concrete `$callback$1` register untouched for ART verification.
     */
    @JvmStatic
    fun startWrappedCoroutineStream(
        transport: Any?,
        service: String?,
        method: String?,
        payload: ByteArray?,
        callback: Any?,
    ) {
        try {
            recordTransport(transport, service = service, methodHint = method, isCoroutineHint = true)
            if (transport == null) return

            val streamKind = classifyInterceptedStream(service, method)
            if (streamKind != InterceptedStream.NONE) {
                OverlayRuntime.logInfo("Subscribed Coroutine Esperanto stream: $service.$method")
            }
            val targetCallback = if (streamKind != InterceptedStream.NONE && callback != null) {
                wrapStreamCallback(callback, streamKind) ?: callback
            } else {
                callback
            }

            invokeCoroutineStreamStart(
                transport = transport,
                service = service,
                method = method,
                payload = payload,
                callback = targetCallback,
            )
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("startWrappedCoroutineStream($service.$method) failed: ${t.message}", t)
            try {
                if (transport != null) {
                    invokeCoroutineStreamStart(transport, service, method, payload, callback)
                }
            } catch (_: Throwable) {
                // Swallow to preserve host stability.
            }
        }
    }

    /**
     * Hook 9 (`CosmosRxResponseFingerprint`): invoked at entry of
     * `CosmosTransport$call$mapFunc$1.invoke(Response)` to observe Rx Cosmos Esperanto responses
     * (`ContextPlayer.GetState`, `ConnectService.State`).
     */
    @JvmStatic
    fun onCosmosResponse(holder: Any?, response: Any?) {
        try {
            if (response == null) return
            val uri = readStringField(holder, "\$uri")
                ?: invokeNoArgString(response, "getUri")
                ?: return
            val (service, method) = parseCosmosEsperantoUri(uri) ?: return
            val streamKind = classifyInterceptedStream(service, method)
            if (streamKind == InterceptedStream.NONE) return

            val status = invokeNoArgInt(response, "getStatus") ?: return
            if (status != COSMOS_HTTP_OK) return

            val body = invokeNoArgBytes(response, "getBody") ?: return
            if (loggedCosmosStreams.add("$service.$method")) {
                OverlayRuntime.logInfo("Observed Cosmos Rx stream emission: $service.$method (bytes=${body.size})")
            }
            handleInterceptedStreamBytes(streamKind, body)
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("onCosmosResponse failed: ${t.message}", t)
        }
    }

    /**
     * Hook 10 (`CosmosCoroutineStreamResolveFingerprint`): replaces
     * `EsperantoCallbackRouter.resolve(Request, ResolveCallback)` inside
     * `CosmosCoroutineTransport$callStream$1.invokeSuspend` to inspect `ContextPlayer.GetState`
     * and `ConnectService.State` emissions on coroutine Cosmos streams.
     */
    @JvmStatic
    fun startWrappedCosmosCoroutineStream(
        router: Any?,
        request: Any?,
        callback: Any?,
    ): Any? {
        return try {
            if (router == null) return null
            val uri = invokeNoArgString(request, "getUri")
            val parsed = parseCosmosEsperantoUri(uri)
            val streamKind = if (parsed != null) {
                classifyInterceptedStream(parsed.first, parsed.second)
            } else {
                InterceptedStream.NONE
            }
            val targetCallback = if (streamKind != InterceptedStream.NONE && callback != null) {
                if (parsed != null && loggedCosmosStreams.add("coro:${parsed.first}.${parsed.second}")) {
                    OverlayRuntime.logInfo("Subscribed Cosmos Coroutine stream: ${parsed.first}.${parsed.second}")
                }
                wrapCosmosResolveCallback(callback, streamKind) ?: callback
            } else {
                callback
            }
            invokeCosmosRouterResolve(router, request, targetCallback)
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("startWrappedCosmosCoroutineStream failed: ${t.message}", t)
            try {
                if (router != null) {
                    invokeCosmosRouterResolve(router, request, callback)
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    internal fun attachRuntimeBridge(bridge: SpotifyPatchBridge) {
        bridge.registerNativeDuckDelegate { muted, fadeMs ->
            dispatchDuck(muted = muted, fadeMs = fadeMs)
        }
        bridge.registerPauseDelegate {
            dispatchEsperantoSingle(
                service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
                method = EsperantoProtoCodec.METHOD_PAUSE,
                payload = ByteArray(0),
            )
        }
        bridge.registerSkipNextDelegate {
            dispatchEsperantoSingle(
                service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
                method = EsperantoProtoCodec.METHOD_SKIP_NEXT,
                payload = ByteArray(0),
            )
        }
        bridge.registerPlayUriDelegate { uri ->
            dispatchPlayUri(uri)
        }
        // Manifest entries for the target market (EG) pre-validate regional explicit twins,
        // and SyncController's pendingL0Redirect bounce-back guard catches any unavailable IDs.
        bridge.registerExplicitAvailabilityDelegate { explicitId ->
            explicitId.isNotBlank()
        }
        bridge.registerSnapshotSupplier {
            buildCurrentLiveSnapshotOrNull()
        }
    }

    internal fun onContextPlayerStateBytes(bytes: ByteArray) {
        try {
            val parsed = EsperantoProtoCodec.decodeContextPlayerState(bytes)
            val now = clockMs()
            val monoNow = monotonicNowMs()
            val trackId = extractTrackId(parsed.trackUri)
            val nextTrackId = extractTrackId(parsed.nextTrackUri)
            val clampedPos = parsed.positionAsOfTimestampMs.coerceAtLeast(0L)
            val clampedDur = parsed.durationMs.coerceAtLeast(0L)
            val effectiveIsPlaying = parsed.isPlaying && !parsed.isPaused
            val packetAgeMs = if (effectiveIsPlaying &&
                !parsed.isBuffering &&
                parsed.timestampMs > 0L &&
                abs(now - parsed.timestampMs) < TIMESTAMP_CLOCK_TOLERANCE_MS
            ) {
                (now - parsed.timestampMs).coerceIn(0L, MAX_PACKET_AGE_MS)
            } else {
                0L
            }
            val rawBaseAtReceipt = if (effectiveIsPlaying && !parsed.isBuffering) {
                clampedPos + packetAgeMs
            } else {
                clampedPos
            }
            val baseAtReceipt = if (clampedDur > 0L) {
                rawBaseAtReceipt.coerceAtMost(clampedDur)
            } else {
                rawBaseAtReceipt
            }

            val updatedLiveState = synchronized(liveStateLock) {
                val isLocal = currentIsLocalDevice
                val sig = StatePacketSignature(
                    trackUri = parsed.trackUri,
                    isrc = parsed.isrc,
                    nextTrackUri = parsed.nextTrackUri,
                    nextIsrc = parsed.nextIsrc,
                    title = parsed.title,
                    artists = parsed.artists,
                    nextTitle = parsed.nextTitle,
                    nextArtists = parsed.nextArtists,
                    positionAsOfTimestampMs = clampedPos,
                    timestampMs = parsed.timestampMs,
                    durationMs = clampedDur,
                    isPlaying = parsed.isPlaying,
                    isPaused = parsed.isPaused,
                    isBuffering = parsed.isBuffering,
                    isLocalDevice = isLocal,
                    receivedAtMs = now,
                )
                val prevSig = lastPacketSignature
                if (prevSig != null &&
                    sig.copy(receivedAtMs = 0L) == prevSig.copy(receivedAtMs = 0L) &&
                    abs(now - prevSig.receivedAtMs) <= DUPLICATE_STATE_WINDOW_MS
                ) {
                    return
                }
                lastPacketSignature = sig

                val state = LivePlaybackState(
                    trackId = trackId,
                    isrc = parsed.isrc,
                    nextTrackId = nextTrackId,
                    nextIsrc = parsed.nextIsrc,
                    title = parsed.title,
                    artists = parsed.artists,
                    nextTitle = parsed.nextTitle,
                    nextArtists = parsed.nextArtists,
                    isExplicit = parsed.isExplicit,
                    basePositionMs = clampedPos,
                    basePositionAtReceiptMs = baseAtReceipt,
                    durationMs = clampedDur,
                    stateTimestampMs = parsed.timestampMs,
                    receivedAtMs = now,
                    receivedMonotonicMs = monoNow,
                    isPlaying = parsed.isPlaying,
                    isPaused = parsed.isPaused,
                    isBuffering = parsed.isBuffering,
                    isLocalDevice = isLocal,
                )
                liveState = state
                state
            }

            val bridge = OverlayRuntime.getBridgeOrNull()
            bridge?.registerSnapshotSupplier { buildCurrentLiveSnapshotOrNull() }

            val livePos = computeExtrapolatedPositionMs(updatedLiveState, monoNow)
            var metadataHydrated = false
            val snapshot = synchronized(snapshotDiffLock) {
                val previous = lastSnapshotForDiff
                val prevLive = lastLiveSnapshotForDiff
                val eventType = resolveLiveEventType(
                    previous = previous,
                    prevLive = prevLive,
                    current = updatedLiveState,
                    currentPos = livePos,
                    nowMs = monoNow,
                )
                val created = PlayerSnapshot(
                    trackId = updatedLiveState.trackId,
                    isrc = updatedLiveState.isrc,
                    nextTrackId = updatedLiveState.nextTrackId,
                    nextIsrc = updatedLiveState.nextIsrc,
                    isPlaying = updatedLiveState.effectiveIsPlaying,
                    positionMs = livePos,
                    durationMs = updatedLiveState.durationMs,
                    isLocalDevice = updatedLiveState.isLocalDevice,
                    eventType = eventType,
                    title = updatedLiveState.title,
                    artists = updatedLiveState.artists,
                    nextTitle = updatedLiveState.nextTitle,
                    nextArtists = updatedLiveState.nextArtists,
                    isExplicit = updatedLiveState.isExplicit,
                    isBuffering = updatedLiveState.isBuffering,
                )
                metadataHydrated = previous?.trackId == created.trackId &&
                    previous?.title.isNullOrBlank() &&
                    !created.title.isNullOrBlank()
                lastSnapshotForDiff = created
                lastLiveSnapshotForDiff = updatedLiveState
                bridge?.updateSnapshot(created)
                created
            }

            if (snapshot.eventType == SnapshotEventType.TRACK_CHANGE ||
                snapshot.eventType == SnapshotEventType.PLAY_PAUSE ||
                snapshot.eventType == SnapshotEventType.DEVICE_CHANGE ||
                metadataHydrated
            ) {
                OverlayRuntime.logInfo(
                    "PlayerState[${snapshot.eventType}]: track=${snapshot.trackId}, title=${snapshot.title}, " +
                        "artists=${snapshot.artists}, isrc=${snapshot.isrc}, explicit=${snapshot.isExplicit}, " +
                        "playing=${snapshot.isPlaying}, pos=${snapshot.positionMs}/${snapshot.durationMs}, local=${snapshot.isLocalDevice}",
                )
            }
            if (!snapshot.trackId.isNullOrEmpty()) {
                OverlayRuntime.maybeRetryEmptyManifestRefresh(now)
            }

            OverlayRuntime.getSyncControllerOrNull()?.onBridgeEvent(snapshot)
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("onContextPlayerStateBytes failed: ${t.message}", t)
            // Swallow to preserve host stability.
        }
    }

    internal fun onConnectStateBytes(bytes: ByteArray) {
        try {
            val parsed = EsperantoProtoCodec.decodeConnectState(bytes)
            val isLocal = parsed.shouldUseLocalPlayback || !parsed.isActive || parsed.isActiveOnSameDevice
            val now = clockMs()
            val monoNow = monotonicNowMs()

            val updatedLiveState = synchronized(liveStateLock) {
                val changed = currentIsLocalDevice != isLocal
                currentIsLocalDevice = isLocal
                val existing = liveState
                if (!changed || existing == null) {
                    return
                }
                val currentPos = computeExtrapolatedPositionMs(existing, monoNow)
                val updated = existing.copy(
                    basePositionMs = currentPos,
                    basePositionAtReceiptMs = currentPos,
                    stateTimestampMs = now,
                    receivedAtMs = now,
                    receivedMonotonicMs = monoNow,
                    isLocalDevice = isLocal,
                )
                liveState = updated
                updated
            }

            val bridge = OverlayRuntime.getBridgeOrNull()
            val snapshot = synchronized(snapshotDiffLock) {
                val currentPos = computeExtrapolatedPositionMs(updatedLiveState, monoNow)
                val created = PlayerSnapshot(
                    trackId = updatedLiveState.trackId,
                    isrc = updatedLiveState.isrc,
                    nextTrackId = updatedLiveState.nextTrackId,
                    nextIsrc = updatedLiveState.nextIsrc,
                    isPlaying = updatedLiveState.effectiveIsPlaying,
                    positionMs = currentPos,
                    durationMs = updatedLiveState.durationMs,
                    isLocalDevice = isLocal,
                    eventType = SnapshotEventType.DEVICE_CHANGE,
                    title = updatedLiveState.title,
                    artists = updatedLiveState.artists,
                    nextTitle = updatedLiveState.nextTitle,
                    nextArtists = updatedLiveState.nextArtists,
                    isExplicit = updatedLiveState.isExplicit,
                    isBuffering = updatedLiveState.isBuffering,
                )
                lastSnapshotForDiff = created
                lastLiveSnapshotForDiff = updatedLiveState
                bridge?.updateSnapshot(created)
                created
            }

            OverlayRuntime.logInfo(
                "ConnectState changed: isLocalDevice=$isLocal (shouldUseLocal=${parsed.shouldUseLocalPlayback}, active=${parsed.isActive}, sameDevice=${parsed.isActiveOnSameDevice})",
            )
            OverlayRuntime.getSyncControllerOrNull()?.onBridgeEvent(snapshot)
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("onConnectStateBytes failed: ${t.message}", t)
            // Swallow to preserve host stability.
        }
    }

    /**
     * Direct state injection entry point retained for JVM unit tests and backward compatibility.
     */
    @JvmStatic
    @JvmOverloads
    fun onPlayerStateChanged(
        trackUriOrId: String?,
        isrc: String?,
        nextTrackUriOrId: String?,
        nextIsrc: String?,
        isPlaying: Boolean,
        positionMs: Long,
        durationMs: Long,
        isLocalDevice: Boolean,
        eventTypeCode: Int = EVENT_AUTO,
    ) {
        try {
            val trackId = extractTrackId(trackUriOrId)
            val nextTrackId = extractTrackId(nextTrackUriOrId)
            val normalizedIsrc = isrc?.trim()?.takeIf { it.isNotEmpty() }
            val normalizedNextIsrc = nextIsrc?.trim()?.takeIf { it.isNotEmpty() }
            val clampedPos = positionMs.coerceAtLeast(0L)
            val clampedDur = durationMs.coerceAtLeast(0L)

            synchronized(liveStateLock) {
                liveState = null
                currentIsLocalDevice = isLocalDevice
            }

            val snapshot = synchronized(snapshotDiffLock) {
                val previous = lastSnapshotForDiff
                val eventType = resolveEventType(
                    eventTypeCode = eventTypeCode,
                    previous = previous,
                    trackId = trackId,
                    isPlaying = isPlaying,
                    positionMs = clampedPos,
                    isLocalDevice = isLocalDevice,
                )

                val created = PlayerSnapshot(
                    trackId = trackId,
                    isrc = normalizedIsrc,
                    nextTrackId = nextTrackId,
                    nextIsrc = normalizedNextIsrc,
                    isPlaying = isPlaying,
                    positionMs = clampedPos,
                    durationMs = clampedDur,
                    isLocalDevice = isLocalDevice,
                    eventType = eventType,
                )
                lastSnapshotForDiff = created
                lastLiveSnapshotForDiff = null
                OverlayRuntime.getBridgeOrNull()?.updateSnapshot(created)
                created
            }

            OverlayRuntime.getSyncControllerOrNull()?.onBridgeEvent(snapshot)
        } catch (_: Throwable) {
            // Swallow to preserve host stability.
        }
    }

    /**
     * Resolves a `spotify:track:<id>` URI via `TrackResolver` for L0 explicit-twin redirection.
     */
    @JvmStatic
    fun interceptPlayUri(uri: String?): String? {
        return try {
            if (uri.isNullOrBlank()) return uri
            val trimmed = uri.trim()
            if (!trimmed.startsWith(SPOTIFY_TRACK_URI_PREFIX, ignoreCase = true)) {
                return uri
            }
            val trackId = extractTrackId(trimmed) ?: return uri
            val resolver = OverlayRuntime.getTrackResolverOrNull() ?: return uri
            val bridge = OverlayRuntime.getBridgeOrNull()
            val isLocal = bridge?.getCurrentSnapshot()?.isLocalDevice ?: true

            val action = resolver.resolve(
                TrackContext(
                    spotifyId = trackId,
                    isrc = null,
                    isLocalDevice = isLocal,
                    isNetworkAvailable = true,
                ),
            )
            when (action) {
                is ResolveAction.RedirectNative -> "$SPOTIFY_TRACK_URI_PREFIX${action.explicitId}"
                else -> uri
            }
        } catch (_: Throwable) {
            uri
        }
    }

    /**
     * Clamps Spotify gain float updates (`0.0f..1.0f`) while overlay playback holds native mute.
     * Retained for JVM unit tests and float gain delegation.
     */
    @JvmStatic
    fun filterNativeGain(requestedGain: Float): Float {
        return try {
            val bridge = OverlayRuntime.getBridgeOrNull() ?: return requestedGain
            when {
                bridge.isNativeMuted -> SpotifyPatchBridge.MUTED_GAIN
                bridge.isFadingIn -> bridge.currentNativeGain
                else -> requestedGain
            }
        } catch (_: Throwable) {
            requestedGain
        }
    }

    /**
     * Binds a float gain controller via reflection. Retained for JVM unit tests and fallback paths.
     */
    @JvmStatic
    @JvmOverloads
    fun bindNativeGainController(
        controller: Any?,
        methodName: String = "setGain",
    ) {
        try {
            val bridge = OverlayRuntime.getBridgeOrNull() ?: return
            if (controller == null) {
                boundGainControllerRef = null
                boundGainMethodName = null
                bridge.registerNativeGainDelegate(null, applyCurrentGain = false)
                return
            }
            if (boundGainControllerRef?.get() === controller && boundGainMethodName == methodName) {
                return
            }
            val targetMethod = findFloatSetter(controller.javaClass, methodName) ?: return
            boundGainControllerRef = WeakReference(controller)
            boundGainMethodName = methodName
            bridge.registerNativeGainDelegate(
                delegate = { gain ->
                    try {
                        targetMethod.invoke(controller, gain)
                    } catch (_: Throwable) {
                        // Protect caller threads if native controller lifecycle changes.
                    }
                },
                applyCurrentGain = false,
            )
        } catch (_: Throwable) {
            // Swallow to preserve host stability.
        }
    }

    @JvmStatic
    fun registerNativeGainCallback(delegate: SpotifyPatchBridge.NativeGainDelegate?) {
        try {
            OverlayRuntime.getBridgeOrNull()?.registerNativeGainDelegate(delegate)
        } catch (_: Throwable) {
            // Swallow.
        }
    }

    @JvmStatic
    fun registerControlDelegates(
        pauseAction: Runnable?,
        skipNextAction: Runnable?,
        playUriAction: ((String) -> Unit)?,
        availabilityChecker: ((String) -> Boolean)?,
    ) {
        try {
            val bridge = OverlayRuntime.getBridgeOrNull() ?: return
            bridge.registerPauseDelegate(pauseAction?.let { runnable -> { runnable.run() } })
            bridge.registerSkipNextDelegate(skipNextAction?.let { runnable -> { runnable.run() } })
            bridge.registerPlayUriDelegate(playUriAction)
            bridge.registerExplicitAvailabilityDelegate(availabilityChecker)
        } catch (_: Throwable) {
            // Swallow.
        }
    }

    internal fun resetForTesting() {
        synchronized(snapshotDiffLock) {
            lastSnapshotForDiff = null
            lastLiveSnapshotForDiff = null
        }
        synchronized(liveStateLock) {
            liveState = null
            lastPacketSignature = null
            currentIsLocalDevice = true
        }
        customClockMs = null
        lastPlayOrigin = null
        nativeTransportRef = null
        nativeCoroutineTransportRef = null
        cosmosTransportRef = null
        cosmosCoroutineTransportRef = null
        serviceTransports.clear()
        loggedServiceTransports.clear()
        loggedCosmosStreams.clear()
        boundGainControllerRef = null
        boundGainMethodName = null
        internalDispatchGuard.remove()
    }

    internal fun extractTrackId(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val withoutQuery = trimmed.substringBefore('?')
        return when {
            withoutQuery.startsWith(SPOTIFY_TRACK_URI_PREFIX, ignoreCase = true) ->
                withoutQuery.substring(SPOTIFY_TRACK_URI_PREFIX.length)
                    .trim()
                    .takeIf { it.isNotEmpty() }
            withoutQuery.contains(':') -> null
            else -> withoutQuery
        }
    }

    private fun buildCurrentLiveSnapshotOrNull(): PlayerSnapshot? {
        val state = synchronized(liveStateLock) { liveState } ?: return null
        val pos = computeExtrapolatedPositionMs(state, monotonicNowMs())
        return PlayerSnapshot(
            trackId = state.trackId,
            isrc = state.isrc,
            nextTrackId = state.nextTrackId,
            nextIsrc = state.nextIsrc,
            isPlaying = state.effectiveIsPlaying,
            positionMs = pos,
            durationMs = state.durationMs,
            isLocalDevice = state.isLocalDevice,
            eventType = SnapshotEventType.POLL,
            title = state.title,
            artists = state.artists,
            nextTitle = state.nextTitle,
            nextArtists = state.nextArtists,
            isExplicit = state.isExplicit,
            isBuffering = state.isBuffering,
        )
    }

    private fun computeExtrapolatedPositionMs(
        state: LivePlaybackState,
        monotonicNowMs: Long,
    ): Long {
        val base = state.basePositionMs.coerceAtLeast(0L)
        if (!state.effectiveIsPlaying || state.isBuffering) {
            return if (state.durationMs > 0L) base.coerceAtMost(state.durationMs) else base
        }
        val elapsed = (monotonicNowMs - state.receivedMonotonicMs).coerceAtLeast(0L)
        val raw = (state.basePositionAtReceiptMs + elapsed).coerceAtLeast(0L)
        return if (state.durationMs > 0L) raw.coerceAtMost(state.durationMs) else raw
    }

    private fun resolveLiveEventType(
        previous: PlayerSnapshot?,
        prevLive: LivePlaybackState?,
        current: LivePlaybackState,
        currentPos: Long,
        nowMs: Long,
    ): SnapshotEventType {
        if (previous != null) {
            if (previous.isLocalDevice != current.isLocalDevice) {
                return SnapshotEventType.DEVICE_CHANGE
            }
            if (previous.trackId != current.trackId) {
                return SnapshotEventType.TRACK_CHANGE
            }
            if (previous.isPlaying != current.effectiveIsPlaying) {
                return SnapshotEventType.PLAY_PAUSE
            }
            val expectedPos = if (prevLive != null) {
                computeExtrapolatedPositionMs(prevLive, nowMs)
            } else {
                previous.positionMs
            }
            if (abs(currentPos - expectedPos) > SEEK_JUMP_INFER_THRESHOLD_MS) {
                return SnapshotEventType.SEEK
            }
        }
        return SnapshotEventType.POLL
    }

    private fun classifyInterceptedStream(service: String?, method: String?): InterceptedStream =
        when {
            service == EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER &&
                method == EsperantoProtoCodec.METHOD_GET_STATE -> InterceptedStream.PLAYER_STATE
            service == EsperantoProtoCodec.SERVICE_CONNECT &&
                method == EsperantoProtoCodec.METHOD_STATE -> InterceptedStream.CONNECT_STATE
            else -> InterceptedStream.NONE
        }

    private fun handleInterceptedStreamBytes(streamKind: InterceptedStream, bytes: ByteArray) {
        when (streamKind) {
            InterceptedStream.PLAYER_STATE -> onContextPlayerStateBytes(bytes)
            InterceptedStream.CONNECT_STATE -> onConnectStateBytes(bytes)
            InterceptedStream.NONE -> Unit
        }
    }

    private fun isCoroutineTransport(transport: Any): Boolean {
        val simpleName = transport.javaClass.simpleName
        return simpleName.contains("NativeCoroutineTransport") ||
            hasMethodNamed(transport.javaClass, "startNativeSingle") ||
            hasMethodNamed(transport.javaClass, "startNativeStream") ||
            hasMethodNamed(transport.javaClass, "access\$startNativeSingle") ||
            hasMethodNamed(transport.javaClass, "access\$startNativeStream")
    }

    private fun isCosmosCoroutineTransport(transport: Any): Boolean {
        val simpleName = transport.javaClass.simpleName
        return simpleName.contains("CosmosCoroutineTransport") ||
            hasMethodNamed(transport.javaClass, "createRequest") ||
            hasMethodNamed(transport.javaClass, "access\$createRequest")
    }

    private fun recordTransport(
        transport: Any?,
        service: String? = null,
        methodHint: String? = null,
        isCoroutineHint: Boolean,
    ) {
        if (transport == null) return
        val simpleName = transport.javaClass.simpleName
        if (!service.isNullOrBlank()) {
            serviceTransports[service] = WeakReference(transport)
            if ((service == EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER ||
                    service == EsperantoProtoCodec.SERVICE_PLAYBACK ||
                    service == EsperantoProtoCodec.SERVICE_CONNECT) &&
                loggedServiceTransports.add("$service:$simpleName")
            ) {
                OverlayRuntime.logInfo("Observed Esperanto transport for $service: $simpleName (method=$methodHint)")
            }
        }
        when {
            simpleName.contains("CosmosCoroutineTransport") -> {
                cosmosCoroutineTransportRef = WeakReference(transport)
            }
            simpleName.contains("CosmosTransport") -> {
                cosmosTransportRef = WeakReference(transport)
            }
            simpleName.contains("NativeCoroutineTransport") -> {
                nativeCoroutineTransportRef = WeakReference(transport)
            }
            simpleName.contains("NativeTransport") -> {
                nativeTransportRef = WeakReference(transport)
            }
            isCosmosCoroutineTransport(transport) -> {
                cosmosCoroutineTransportRef = WeakReference(transport)
            }
            isCoroutineHint || isCoroutineTransport(transport) -> {
                nativeCoroutineTransportRef = WeakReference(transport)
            }
            else -> {
                nativeTransportRef = WeakReference(transport)
            }
        }
    }

    private fun dispatchDuck(muted: Boolean, fadeMs: Long) {
        val action = if (muted) {
            EsperantoProtoCodec.DUCK_ACTION_START
        } else {
            EsperantoProtoCodec.DUCK_ACTION_STOP
        }
        val volume = if (muted) 0.0 else 1.0
        val fadeDurationMs = if (muted) 0 else fadeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val payload = EsperantoProtoCodec.encodeDuckRequest(
            action = action,
            volume = volume,
            fadeDurationMs = fadeDurationMs,
        )
        val transportName = dispatchEsperantoSingleWithName(
            service = EsperantoProtoCodec.SERVICE_PLAYBACK,
            method = EsperantoProtoCodec.METHOD_DUCK,
            payload = payload,
        )
        OverlayRuntime.logInfo(
            "dispatchDuck(muted=$muted, fadeMs=$fadeDurationMs) -> dispatched=${transportName != null} (transport=$transportName)",
        )
    }

    private fun dispatchPlayUri(uri: String) {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return
        val payload = EsperantoProtoCodec.encodePlayTrackRequest(
            trackUri = trimmed,
            playOrigin = lastPlayOrigin ?: EsperantoProtoCodec.PlayOriginData(
                featureIdentifier = "spotify-uncensor",
                featureVersion = "1.0",
            ),
        )
        val transportName = dispatchEsperantoSingleWithName(
            service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            method = EsperantoProtoCodec.METHOD_PLAY,
            payload = payload,
        )
        OverlayRuntime.logInfo(
            "dispatchPlayUri($trimmed) -> dispatched=${transportName != null} (transport=$transportName)",
        )
    }

    internal fun dispatchEsperantoSingle(
        service: String,
        method: String,
        payload: ByteArray,
    ): Boolean = dispatchEsperantoSingleWithName(service, method, payload) != null

    private fun dispatchEsperantoSingleWithName(
        service: String,
        method: String,
        payload: ByteArray,
    ): String? {
        val fallbackOrder = if (service == EsperantoProtoCodec.SERVICE_PLAYBACK) {
            listOf(cosmosTransportRef, cosmosCoroutineTransportRef, nativeCoroutineTransportRef, nativeTransportRef)
        } else {
            listOf(cosmosTransportRef, nativeTransportRef, cosmosCoroutineTransportRef, nativeCoroutineTransportRef)
        }

        val candidates = ArrayList<Any>(fallbackOrder.size + 1)
        serviceTransports[service]?.get()?.let { candidates.add(it) }
        for (ref in fallbackOrder) {
            val candidate = ref?.get() ?: continue
            if (candidates.none { it === candidate }) {
                candidates.add(candidate)
            }
        }

        for (candidate in candidates) {
            if (isTransportInvalidated(candidate)) continue
            if (dispatchOnTransport(candidate, service, method, payload)) {
                return candidate.javaClass.simpleName
            }
        }
        OverlayRuntime.logWarn("No live Esperanto transport available for $service.$method")
        return null
    }

    private fun dispatchOnTransport(
        transport: Any,
        service: String,
        method: String,
        payload: ByteArray,
    ): Boolean {
        return when {
            isCosmosCoroutineTransport(transport) -> dispatchViaCosmosCoroutineTransport(transport, service, method, payload)
            isCoroutineTransport(transport) -> dispatchViaCoroutineTransport(transport, service, method, payload)
            else -> dispatchViaRxTransport(transport, service, method, payload)
        }
    }

    private fun dispatchViaRxTransport(
        transport: Any,
        service: String,
        method: String,
        payload: ByteArray,
    ): Boolean {
        return try {
            val clazz = transport.javaClass
            val callSingleMethod = findMethod(
                clazz,
                "callSingle",
                String::class.java,
                String::class.java,
                ByteArray::class.java,
            ) ?: return false

            internalDispatchGuard.set(true)
            val single = try {
                callSingleMethod.invoke(transport, service, method, payload) ?: return false
            } finally {
                internalDispatchGuard.remove()
            }

            val loader = single.javaClass.classLoader ?: transport.javaClass.classLoader
            val consumerClass = tryLoadClass(loader, RX_CONSUMER_CLASS) ?: return false
            val subscribeMethod = findMethod(
                single.javaClass,
                "subscribe",
                consumerClass,
                consumerClass,
            ) ?: return false

            val onSuccess = createNoOpConsumerProxy(loader, consumerClass)
            val onError = createErrorLoggingConsumerProxy(loader, consumerClass, service, method)
            internalDispatchGuard.set(true)
            try {
                subscribeMethod.invoke(single, onSuccess, onError)
            } finally {
                internalDispatchGuard.remove()
            }
            true
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("dispatchViaRxTransport($service.$method) failed: ${t.message}", t)
            false
        }
    }

    private fun dispatchViaCoroutineTransport(
        transport: Any,
        service: String,
        method: String,
        payload: ByteArray,
    ): Boolean {
        return try {
            val clazz = transport.javaClass
            val loader = clazz.classLoader
            val singleCallbackClass = tryLoadClass(loader, ESPERANTO_SINGLE_CALLBACK_CLASS)
                ?: return false
            val callbackProxy = createSingleCallbackProxy(loader, singleCallbackClass)

            val startNative = findMethod(
                clazz,
                "startNativeSingle",
                String::class.java,
                String::class.java,
                ByteArray::class.java,
                singleCallbackClass,
            )
            val accessStart = if (startNative == null) {
                findMethod(
                    clazz,
                    "access\$startNativeSingle",
                    clazz,
                    String::class.java,
                    String::class.java,
                    ByteArray::class.java,
                    singleCallbackClass,
                )
            } else {
                null
            }

            internalDispatchGuard.set(true)
            try {
                when {
                    startNative != null -> {
                        startNative.invoke(transport, service, method, payload, callbackProxy)
                        true
                    }
                    accessStart != null -> {
                        accessStart.invoke(null, transport, service, method, payload, callbackProxy)
                        true
                    }
                    else -> false
                }
            } finally {
                internalDispatchGuard.remove()
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun dispatchViaCosmosCoroutineTransport(
        transport: Any,
        service: String,
        method: String,
        payload: ByteArray,
    ): Boolean {
        return try {
            val clazz = transport.javaClass
            val loader = clazz.classLoader
            val router = readDeclaredField(transport, "router")
                ?: findMethod(clazz, "access\$getRouter\$p", clazz)?.invoke(null, transport)
                ?: return false

            val createMethod = findMethod(
                clazz,
                "createRequest",
                String::class.java,
                String::class.java,
                ByteArray::class.java,
                String::class.java,
            )
            val request = if (createMethod != null) {
                createMethod.invoke(transport, service, method, payload, "POST")
            } else {
                findMethod(
                    clazz,
                    "access\$createRequest",
                    clazz,
                    String::class.java,
                    String::class.java,
                    ByteArray::class.java,
                    String::class.java,
                )?.invoke(null, transport, service, method, payload, "POST")
            } ?: return false

            val resolveCallbackClass = tryLoadClass(loader, COSMOS_RESOLVE_CALLBACK_CLASS)
                ?: return false
            val callbackProxy = createCosmosResolveCallbackProxy(loader, resolveCallbackClass, service, method)

            internalDispatchGuard.set(true)
            val result = try {
                invokeCosmosRouterResolve(router, request, callbackProxy)
            } finally {
                internalDispatchGuard.remove()
            }
            result != null
        } catch (t: Throwable) {
            OverlayRuntime.logWarn("dispatchViaCosmosCoroutineTransport($service.$method) failed: ${t.message}", t)
            false
        }
    }

    private fun invokeCosmosRouterResolve(
        router: Any,
        request: Any?,
        callback: Any?,
    ): Any? {
        val loader = router.javaClass.classLoader
            ?: request?.javaClass?.classLoader
            ?: callback?.javaClass?.classLoader
        val requestClass = tryLoadClass(loader, COSMOS_REQUEST_CLASS)
        val callbackClass = tryLoadClass(loader, COSMOS_RESOLVE_CALLBACK_CLASS)
        val routerInterface = tryLoadClass(loader, COSMOS_CALLBACK_ROUTER_CLASS)

        val resolveMethod = if (requestClass != null && callbackClass != null) {
            routerInterface?.let { findMethod(it, "resolve", requestClass, callbackClass) }
                ?: findMethod(router.javaClass, "resolve", requestClass, callbackClass)
        } else {
            null
        } ?: findCompatibleInstanceMethod(router.javaClass, "resolve", 2)
            ?: return null

        return resolveMethod.invoke(router, request, callback)
    }

    private fun wrapCosmosResolveCallback(callback: Any, streamKind: InterceptedStream): Any? {
        val loader = callback.javaClass.classLoader ?: return null
        val resolveCallbackInterface = tryLoadClass(loader, COSMOS_RESOLVE_CALLBACK_CLASS)
            ?: callback.javaClass.interfaces.firstOrNull { it.name.endsWith("ResolveCallback") }
            ?: return null

        val handler = InvocationHandler { proxy, calledMethod, args ->
            when (calledMethod.name) {
                "toString" -> if (calledMethod.parameterCount == 0) return@InvocationHandler "WrappedResolveCallback($callback)"
                "hashCode" -> if (calledMethod.parameterCount == 0) return@InvocationHandler System.identityHashCode(proxy)
                "equals" -> if (calledMethod.parameterCount == 1) return@InvocationHandler proxy === args?.getOrNull(0)
                "onResolved" -> {
                    val response = args?.firstOrNull()
                    if (response != null && invokeNoArgInt(response, "getStatus") == COSMOS_HTTP_OK) {
                        val body = invokeNoArgBytes(response, "getBody")
                        if (body != null) {
                            try {
                                handleInterceptedStreamBytes(streamKind, body)
                            } catch (_: Throwable) {
                                // Never let hook parsing break Cosmos stream delivery.
                            }
                        }
                    }
                }
            }
            invokeUnwrapped(calledMethod, callback, args)
        }
        return Proxy.newProxyInstance(loader, arrayOf(resolveCallbackInterface), handler)
    }

    private fun createCosmosResolveCallbackProxy(
        loader: ClassLoader?,
        resolveCallbackInterface: Class<*>,
        service: String,
        method: String,
    ): Any {
        val handler = InvocationHandler { proxy, calledMethod, args ->
            when (calledMethod.name) {
                "toString" -> if (calledMethod.parameterCount == 0) "SpotifyPatchResolveCallback($service.$method)" else null
                "hashCode" -> if (calledMethod.parameterCount == 0) System.identityHashCode(proxy) else 0
                "equals" -> if (calledMethod.parameterCount == 1) proxy === args?.getOrNull(0) else false
                "onResolved" -> {
                    val response = args?.firstOrNull()
                    val status = invokeNoArgInt(response, "getStatus")
                    if (status != null && status != COSMOS_HTTP_OK) {
                        OverlayRuntime.logWarn("Cosmos Coroutine $service.$method status=$status")
                    }
                    Unit
                }
                "onError" -> {
                    val err = args?.firstOrNull()
                    if (err is Throwable) {
                        OverlayRuntime.logWarn("Cosmos Coroutine $service.$method error: ${err.message}", err)
                    } else if (err != null) {
                        OverlayRuntime.logWarn("Cosmos Coroutine $service.$method error: $err")
                    }
                    Unit
                }
                else -> Unit
            }
        }
        return Proxy.newProxyInstance(loader ?: resolveCallbackInterface.classLoader, arrayOf(resolveCallbackInterface), handler)
    }

    internal fun parseCosmosEsperantoUri(uri: String?): Pair<String, String>? {
        val raw = uri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!raw.startsWith(COSMOS_ESPERANTO_PREFIX, ignoreCase = true)) return null
        val remainder = raw.substring(COSMOS_ESPERANTO_PREFIX.length).substringBefore('?')
        val slashIdx = remainder.indexOf('/')
        if (slashIdx <= 0 || slashIdx >= remainder.length - 1) return null
        return remainder.substring(0, slashIdx) to remainder.substring(slashIdx + 1)
    }

    private fun readStringField(target: Any?, fieldName: String): String? =
        (readDeclaredField(target, fieldName) as? String)?.takeIf { it.isNotBlank() }

    private fun readDeclaredField(target: Any?, fieldName: String): Any? {
        if (target == null) return null
        return try {
            var current: Class<*>? = target.javaClass
            while (current != null) {
                try {
                    val field = current.getDeclaredField(fieldName)
                    field.isAccessible = true
                    return field.get(target)
                } catch (_: NoSuchFieldException) {
                    current = current.superclass
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeNoArgString(target: Any?, methodName: String): String? =
        (invokeNoArgMethod(target, methodName) as? String)?.takeIf { it.isNotBlank() }

    private fun invokeNoArgInt(target: Any?, methodName: String): Int? =
        invokeNoArgMethod(target, methodName) as? Int

    private fun invokeNoArgBytes(target: Any?, methodName: String): ByteArray? =
        invokeNoArgMethod(target, methodName) as? ByteArray

    private fun invokeNoArgMethod(target: Any?, methodName: String): Any? {
        if (target == null) return null
        return try {
            findMethod(target.javaClass, methodName)?.invoke(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeRxStreamStart(
        transport: Any,
        emitter: Any?,
        service: String?,
        method: String?,
        payload: ByteArray?,
    ) {
        val clazz = transport.javaClass
        val loader = emitter?.javaClass?.classLoader ?: clazz.classLoader
        val emitterClass = tryLoadClass(loader, RX_OBSERVABLE_EMITTER_CLASS)
        val instanceMethod = if (emitterClass != null) {
            findMethod(
                clazz,
                "handleStreamSubscription",
                emitterClass,
                String::class.java,
                String::class.java,
                ByteArray::class.java,
            )
        } else {
            null
        } ?: findCompatibleInstanceMethod(clazz, "handleStreamSubscription", 4)

        if (instanceMethod != null) {
            instanceMethod.invoke(transport, emitter, service, method, payload)
            return
        }

        val staticMethod = if (emitterClass != null) {
            findMethod(
                clazz,
                "access\$handleStreamSubscription",
                clazz,
                emitterClass,
                String::class.java,
                String::class.java,
                ByteArray::class.java,
            )
        } else {
            null
        } ?: findCompatibleStaticMethod(clazz, "access\$handleStreamSubscription", 5)

        staticMethod?.invoke(null, transport, emitter, service, method, payload)
    }

    private fun invokeCoroutineStreamStart(
        transport: Any,
        service: String?,
        method: String?,
        payload: ByteArray?,
        callback: Any?,
    ) {
        val clazz = transport.javaClass
        val loader = callback?.javaClass?.classLoader ?: clazz.classLoader
        val callbackClass = tryLoadClass(loader, ESPERANTO_STREAM_CALLBACK_CLASS)
        val instanceMethod = if (callbackClass != null) {
            findMethod(
                clazz,
                "startNativeStream",
                String::class.java,
                String::class.java,
                ByteArray::class.java,
                callbackClass,
            )
        } else {
            null
        } ?: findCompatibleInstanceMethod(clazz, "startNativeStream", 4)

        if (instanceMethod != null) {
            instanceMethod.invoke(transport, service, method, payload, callback)
            return
        }

        val staticMethod = if (callbackClass != null) {
            findMethod(
                clazz,
                "access\$startNativeStream",
                clazz,
                String::class.java,
                String::class.java,
                ByteArray::class.java,
                callbackClass,
            )
        } else {
            null
        } ?: findCompatibleStaticMethod(clazz, "access\$startNativeStream", 5)

        staticMethod?.invoke(null, transport, service, method, payload, callback)
    }

    private fun wrapObservableEmitter(emitter: Any, streamKind: InterceptedStream): Any? {
        val loader = emitter.javaClass.classLoader ?: return null
        val emitterInterface = tryLoadClass(loader, RX_OBSERVABLE_EMITTER_CLASS)
            ?: emitter.javaClass.interfaces.firstOrNull { it.name.endsWith("ObservableEmitter") }
            ?: return null

        val handler = InvocationHandler { proxy, calledMethod, args ->
            when (calledMethod.name) {
                "toString" -> if (calledMethod.parameterCount == 0) return@InvocationHandler "WrappedObservableEmitter($emitter)"
                "hashCode" -> if (calledMethod.parameterCount == 0) return@InvocationHandler System.identityHashCode(proxy)
                "equals" -> if (calledMethod.parameterCount == 1) return@InvocationHandler proxy === args?.getOrNull(0)
                "onNext" -> {
                    val item = args?.firstOrNull()
                    if (item is ByteArray) {
                        try {
                            handleInterceptedStreamBytes(streamKind, item)
                        } catch (_: Throwable) {
                            // Never let hook parsing break Rx emission.
                        }
                    }
                }
            }
            invokeUnwrapped(calledMethod, emitter, args)
        }
        return Proxy.newProxyInstance(loader, arrayOf(emitterInterface), handler)
    }

    private fun wrapStreamCallback(callback: Any, streamKind: InterceptedStream): Any? {
        val loader = callback.javaClass.classLoader ?: return null
        val streamCallbackInterface = tryLoadClass(loader, ESPERANTO_STREAM_CALLBACK_CLASS)
            ?: callback.javaClass.interfaces.firstOrNull { it.name.endsWith("StreamCallback") }
            ?: return null

        val handler = InvocationHandler { proxy, calledMethod, args ->
            when (calledMethod.name) {
                "toString" -> if (calledMethod.parameterCount == 0) return@InvocationHandler "WrappedStreamCallback($callback)"
                "hashCode" -> if (calledMethod.parameterCount == 0) return@InvocationHandler System.identityHashCode(proxy)
                "equals" -> if (calledMethod.parameterCount == 1) return@InvocationHandler proxy === args?.getOrNull(0)
                "send" -> {
                    val data = args?.firstOrNull()
                    if (data is ByteArray) {
                        try {
                            handleInterceptedStreamBytes(streamKind, data)
                        } catch (_: Throwable) {
                            // Never let hook parsing break coroutine flow emission.
                        }
                    }
                }
            }
            invokeUnwrapped(calledMethod, callback, args)
        }
        return Proxy.newProxyInstance(loader, arrayOf(streamCallbackInterface), handler)
    }

    private fun createSingleCallbackProxy(
        loader: ClassLoader?,
        singleCallbackInterface: Class<*>,
    ): Any {
        val handler = InvocationHandler { proxy, calledMethod, args ->
            when (calledMethod.name) {
                "toString" -> if (calledMethod.parameterCount == 0) "SpotifyPatchSingleCallback" else null
                "hashCode" -> if (calledMethod.parameterCount == 0) System.identityHashCode(proxy) else 0
                "equals" -> if (calledMethod.parameterCount == 1) proxy === args?.getOrNull(0) else false
                else -> Unit
            }
        }
        return Proxy.newProxyInstance(loader ?: singleCallbackInterface.classLoader, arrayOf(singleCallbackInterface), handler)
    }

    private fun createNoOpConsumerProxy(
        loader: ClassLoader?,
        consumerInterface: Class<*>,
    ): Any {
        val handler = InvocationHandler { proxy, calledMethod, args ->
            when (calledMethod.name) {
                "toString" -> if (calledMethod.parameterCount == 0) "SpotifyPatchNoOpConsumer" else null
                "hashCode" -> if (calledMethod.parameterCount == 0) System.identityHashCode(proxy) else 0
                "equals" -> if (calledMethod.parameterCount == 1) proxy === args?.getOrNull(0) else false
                else -> Unit
            }
        }
        return Proxy.newProxyInstance(loader ?: consumerInterface.classLoader, arrayOf(consumerInterface), handler)
    }

    private fun createErrorLoggingConsumerProxy(
        loader: ClassLoader?,
        consumerInterface: Class<*>,
        service: String,
        method: String,
    ): Any {
        val handler = InvocationHandler { proxy, calledMethod, args ->
            when (calledMethod.name) {
                "toString" -> if (calledMethod.parameterCount == 0) "SpotifyPatchErrorConsumer($service.$method)" else null
                "hashCode" -> if (calledMethod.parameterCount == 0) System.identityHashCode(proxy) else 0
                "equals" -> if (calledMethod.parameterCount == 1) proxy === args?.getOrNull(0) else false
                "accept" -> {
                    val err = args?.firstOrNull()
                    if (err is Throwable) {
                        OverlayRuntime.logWarn("Rx Esperanto $service.$method error: ${err.message}", err)
                    } else if (err != null) {
                        OverlayRuntime.logWarn("Rx Esperanto $service.$method error: $err")
                    }
                    Unit
                }
                else -> Unit
            }
        }
        return Proxy.newProxyInstance(loader ?: consumerInterface.classLoader, arrayOf(consumerInterface), handler)
    }

    private fun invokeUnwrapped(method: Method, target: Any, args: Array<Any?>?): Any? {
        return try {
            @Suppress("DEPRECATION")
            if (!method.isAccessible) {
                method.isAccessible = true
            }
            if (args == null) method.invoke(target) else method.invoke(target, *args)
        } catch (ite: InvocationTargetException) {
            throw ite.targetException ?: ite
        }
    }

    private fun isTransportInvalidated(transport: Any): Boolean {
        return try {
            val clazz = transport.javaClass
            val field = runCatching { clazz.getDeclaredField("isInvalidated") }.getOrNull()
                ?: runCatching { clazz.getDeclaredField("invalidated") }.getOrNull()
                ?: return false
            field.isAccessible = true
            field.getBoolean(transport)
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryLoadClass(loader: ClassLoader?, name: String): Class<*>? {
        return try {
            if (loader != null) Class.forName(name, false, loader) else Class.forName(name)
        } catch (_: Throwable) {
            try {
                Class.forName(name)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun hasMethodNamed(clazz: Class<*>, name: String): Boolean =
        clazz.declaredMethods.any { it.name == name } || clazz.methods.any { it.name == name }

    private fun findMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        return try {
            clazz.getMethod(name, *paramTypes).apply { isAccessible = true }
        } catch (_: NoSuchMethodException) {
            try {
                clazz.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun findCompatibleInstanceMethod(clazz: Class<*>, name: String, paramCount: Int): Method? =
        clazz.declaredMethods.firstOrNull { it.name == name && it.parameterCount == paramCount }
            ?.apply { isAccessible = true }

    private fun findCompatibleStaticMethod(clazz: Class<*>, name: String, paramCount: Int): Method? =
        clazz.declaredMethods.firstOrNull {
            it.name == name &&
                it.parameterCount == paramCount &&
                java.lang.reflect.Modifier.isStatic(it.modifiers)
        }?.apply { isAccessible = true }

    private fun resolveEventType(
        eventTypeCode: Int,
        previous: PlayerSnapshot?,
        trackId: String?,
        isPlaying: Boolean,
        positionMs: Long,
        isLocalDevice: Boolean,
    ): SnapshotEventType {
        when (eventTypeCode) {
            EVENT_SEEK -> return SnapshotEventType.SEEK
            EVENT_PLAY_PAUSE -> return SnapshotEventType.PLAY_PAUSE
            EVENT_USER_PAUSE -> return SnapshotEventType.USER_PAUSE
            EVENT_TRACK_CHANGE -> return SnapshotEventType.TRACK_CHANGE
            EVENT_DEVICE_CHANGE -> return SnapshotEventType.DEVICE_CHANGE
            EVENT_POLL -> return SnapshotEventType.POLL
        }

        if (previous != null) {
            if (previous.isLocalDevice != isLocalDevice) {
                return SnapshotEventType.DEVICE_CHANGE
            }
            if (previous.trackId != trackId) {
                return SnapshotEventType.TRACK_CHANGE
            }
            if (previous.isPlaying != isPlaying) {
                return SnapshotEventType.PLAY_PAUSE
            }
            if (abs(positionMs - previous.positionMs) > SEEK_JUMP_INFER_THRESHOLD_MS) {
                return SnapshotEventType.SEEK
            }
        }
        return SnapshotEventType.POLL
    }

    private fun findFloatSetter(clazz: Class<*>, methodName: String): Method? {
        return try {
            clazz.getMethod(methodName, java.lang.Float.TYPE)
        } catch (_: NoSuchMethodException) {
            try {
                clazz.getDeclaredMethod(methodName, java.lang.Float.TYPE).apply {
                    isAccessible = true
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    const val EVENT_AUTO: Int = 0
    const val EVENT_POLL: Int = 1
    const val EVENT_SEEK: Int = 2
    const val EVENT_PLAY_PAUSE: Int = 3
    const val EVENT_USER_PAUSE: Int = 4
    const val EVENT_TRACK_CHANGE: Int = 5
    const val EVENT_DEVICE_CHANGE: Int = 6
    private const val SEEK_JUMP_INFER_THRESHOLD_MS: Long = 1200L
}
