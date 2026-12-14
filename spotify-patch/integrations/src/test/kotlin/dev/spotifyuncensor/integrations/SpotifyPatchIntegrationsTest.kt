package dev.spotifyuncensor.integrations

import android.content.Context
import com.spotify.cosmos.cosmos.Lifetime
import com.spotify.cosmos.cosmos.Request
import com.spotify.cosmos.cosmos.ResolveCallback
import com.spotify.cosmos.cosmos.Response
import com.spotify.esperanto.esperantocosmos.EsperantoCallbackRouter
import com.spotify.esperanto.esperantoimpl.SingleCallback
import com.spotify.esperanto.esperantoimpl.StreamCallback
import dev.spotifyuncensor.overlay.bridge.NetworkStatusProvider
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.model.ManifestIndex
import dev.spotifyuncensor.overlay.model.OverlayManifest
import dev.spotifyuncensor.overlay.model.PlayerSnapshot
import dev.spotifyuncensor.overlay.model.SnapshotEventType
import dev.spotifyuncensor.overlay.model.TrackMapping
import dev.spotifyuncensor.overlay.player.CacheStatusProvider
import dev.spotifyuncensor.overlay.player.OverlayAudioPlayer
import dev.spotifyuncensor.overlay.resolver.TrackResolver
import dev.spotifyuncensor.overlay.sync.SyncController
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.reactivex.rxjava3.core.ObservableEmitter
import io.reactivex.rxjava3.functions.Consumer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class SpotifyPatchIntegrationsTest {

    @TempDir
    lateinit var tempDir: File

    @AfterEach
    fun tearDown() {
        SpotifyPatchHooks.resetForTesting()
        OverlayRuntime.resetForTesting()
    }

    @Test
    fun `OverlayRuntime DEFAULT_MANIFEST_URL points to hyn1xxx spotifyuncensorpatch manifest`() {
        assertEquals(
            "https://raw.githubusercontent.com/hyn1xxx/spotifyuncensorpatch/manifest/manifest.json.gz",
            OverlayRuntime.DEFAULT_MANIFEST_URL,
        )
    }

    @Test
    fun `SpotifyPatchBridge performs instant 0_0f mute and smooth 180ms fade-in ramp`() = runTest {
        val bridge = SpotifyPatchBridge(
            fadeScope = TestScope(StandardTestDispatcher(testScheduler)),
            fadeStepDelayMs = 20L,
        )
        val recordedGains = CopyOnWriteArrayList<Float>()
        bridge.registerNativeGainDelegate { gain ->
            recordedGains.add(gain)
        }
        assertEquals(listOf(1.0f), recordedGains)

        recordedGains.clear()
        bridge.setNativeMuted(true, 0L)
        assertTrue(bridge.isNativeMuted)
        assertFalse(bridge.isFadingIn)
        assertEquals(0.0f, bridge.currentNativeGain)
        assertEquals(listOf(0.0f), recordedGains)

        recordedGains.clear()
        bridge.setNativeMuted(false, 180L)
        assertFalse(bridge.isNativeMuted)
        assertEquals(180L, bridge.lastFadeMs)

        advanceTimeBy(65L)
        runCurrent()
        assertTrue(recordedGains.isNotEmpty())
        assertTrue(recordedGains.all { it in 0.0f..1.0f })
        assertTrue(recordedGains.last() < 1.0f)

        advanceUntilIdle()
        assertFalse(bridge.isFadingIn)
        assertEquals(1.0f, bridge.currentNativeGain)
        assertEquals(1.0f, recordedGains.last())
        assertTrue(recordedGains.size >= 5)
        for (i in 1 until recordedGains.size) {
            assertTrue(recordedGains[i] >= recordedGains[i - 1], "Fade gains must be monotonic: $recordedGains")
        }
    }

    @Test
    fun `SpotifyPatchBridge cancels active fade-in immediately when re-muted`() = runTest {
        val bridge = SpotifyPatchBridge(
            fadeScope = TestScope(StandardTestDispatcher(testScheduler)),
            fadeStepDelayMs = 20L,
        )
        val recordedGains = CopyOnWriteArrayList<Float>()
        bridge.registerNativeGainDelegate { gain -> recordedGains.add(gain) }

        bridge.setNativeMuted(true, 0L)
        bridge.setNativeMuted(false, 180L)
        advanceTimeBy(45L)
        runCurrent()

        recordedGains.clear()
        bridge.setNativeMuted(true, 0L)
        advanceUntilIdle()

        assertTrue(bridge.isNativeMuted)
        assertFalse(bridge.isFadingIn)
        assertEquals(0.0f, bridge.currentNativeGain)
        assertEquals(listOf(0.0f), recordedGains)
    }

    @Test
    fun `SpotifyPatchBridge rapid unmute-mute-unmute keeps fade generation isolated without premature 1_0f jump`() = runTest {
        val bridge = SpotifyPatchBridge(
            fadeScope = TestScope(StandardTestDispatcher(testScheduler)),
            fadeStepDelayMs = 20L,
        )
        val recordedGains = CopyOnWriteArrayList<Float>()
        bridge.registerNativeGainDelegate { gain -> recordedGains.add(gain) }

        bridge.setNativeMuted(true, 0L)
        bridge.setNativeMuted(false, 180L)
        runCurrent()
        recordedGains.clear()

        bridge.setNativeMuted(true, 0L)
        bridge.setNativeMuted(false, 180L)
        runCurrent()

        assertFalse(bridge.isNativeMuted)
        assertTrue(bridge.isFadingIn)
        assertTrue(bridge.currentNativeGain < 1.0f, "Expected gradual Fade #2 start, got ${bridge.currentNativeGain}")

        advanceUntilIdle()
        assertFalse(bridge.isFadingIn)
        assertEquals(1.0f, bridge.currentNativeGain)
        assertEquals(1.0f, recordedGains.last())
    }

    @Test
    fun `SpotifyPatchHooks suppresses Spotify Duck(STOP) while muted and dispatches internal Duck Pause SkipNext Play via Rx Consumer`() = runTest {
        val bridge = SpotifyPatchBridge(fadeScope = this)
        val resolver = mockk<TrackResolver>(relaxed = true)
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = resolver,
            syncController = null,
            scope = this,
        )
        SpotifyPatchHooks.attachRuntimeBridge(bridge)

        val dispatchedCalls = CopyOnWriteArrayList<Triple<String, String, ByteArray>>()

        class FakeSingle(
            private val transport: Any,
            private val service: String,
            private val method: String,
            private val payload: ByteArray,
        ) {
            fun subscribe(onSuccess: Consumer, @Suppress("UNUSED_PARAMETER") onError: Consumer): Any {
                // Re-enter onEsperantoCallSingle to prove ThreadLocal internalDispatchGuard protects internal calls.
                val filtered = SpotifyPatchHooks.onEsperantoCallSingle(transport, service, method, payload)!!
                dispatchedCalls.add(Triple(service, method, filtered))
                onSuccess.accept(ByteArray(0))
                return "disposable"
            }
        }

        class FakeNativeTransport {
            fun callSingle(service: String, method: String, payload: ByteArray): Any {
                val filtered = SpotifyPatchHooks.onEsperantoCallSingle(this, service, method, payload)!!
                return FakeSingle(this, service, method, filtered)
            }
        }

        val transport = FakeNativeTransport()
        // Seed transport capture via a harmless callSingle
        SpotifyPatchHooks.onEsperantoCallSingle(transport, "spotify.other", "Ping", ByteArray(0))

        // Mute via bridge -> dispatches PlaybackService.Duck(START, 0.0, 0)
        bridge.setNativeMuted(true, 0L)
        assertEquals(1, dispatchedCalls.size)
        assertEquals(EsperantoProtoCodec.SERVICE_PLAYBACK, dispatchedCalls[0].first)
        assertEquals(EsperantoProtoCodec.METHOD_DUCK, dispatchedCalls[0].second)
        val muteDuck = EsperantoProtoCodec.decodeDuckRequest(dispatchedCalls[0].third)
        assertEquals(EsperantoProtoCodec.DUCK_ACTION_START, muteDuck.action)
        assertEquals(0.0, muteDuck.volume)
        assertEquals(0, muteDuck.fadeDurationMs)

        // Spotify's own Duck(STOP, 1.0, 1000) while muted MUST be suppressed to Duck(START, 0.0, 0)
        val hostStopBytes = EsperantoProtoCodec.encodeDuckRequest(
            action = EsperantoProtoCodec.DUCK_ACTION_STOP,
            volume = 1.0,
            fadeDurationMs = 1000,
        )
        val interceptedStop = SpotifyPatchHooks.onEsperantoCallSingle(
            transport,
            EsperantoProtoCodec.SERVICE_PLAYBACK,
            EsperantoProtoCodec.METHOD_DUCK,
            hostStopBytes,
        )!!
        val suppressed = EsperantoProtoCodec.decodeDuckRequest(interceptedStop)
        assertEquals(EsperantoProtoCodec.DUCK_ACTION_START, suppressed.action)
        assertEquals(0.0, suppressed.volume)
        assertEquals(0, suppressed.fadeDurationMs)

        // Unmute via bridge -> internalDispatchGuard allows Duck(STOP, 1.0, 180) through untouched
        dispatchedCalls.clear()
        bridge.setNativeMuted(false, 180L)
        advanceUntilIdle()
        assertEquals(1, dispatchedCalls.size)
        val unmuteDuck = EsperantoProtoCodec.decodeDuckRequest(dispatchedCalls[0].third)
        assertEquals(EsperantoProtoCodec.DUCK_ACTION_STOP, unmuteDuck.action)
        assertEquals(1.0, unmuteDuck.volume)
        assertEquals(180, unmuteDuck.fadeDurationMs)

        // Host Duck(STOP) passes through untouched once unmuted
        val passThroughStop = SpotifyPatchHooks.onEsperantoCallSingle(
            transport,
            EsperantoProtoCodec.SERVICE_PLAYBACK,
            EsperantoProtoCodec.METHOD_DUCK,
            hostStopBytes,
        )
        assertSame(hostStopBytes, passThroughStop)

        // Pause, SkipNext, and Play commands
        dispatchedCalls.clear()
        bridge.pauseNative()
        bridge.skipToNext()
        bridge.playTrackUri("spotify:track:explicitTrack99")

        assertEquals(3, dispatchedCalls.size)
        assertEquals(EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER, dispatchedCalls[0].first)
        assertEquals(EsperantoProtoCodec.METHOD_PAUSE, dispatchedCalls[0].second)
        assertArrayEquals(ByteArray(0), dispatchedCalls[0].third)

        assertEquals(EsperantoProtoCodec.METHOD_SKIP_NEXT, dispatchedCalls[1].second)
        assertArrayEquals(ByteArray(0), dispatchedCalls[1].third)

        assertEquals(EsperantoProtoCodec.METHOD_PLAY, dispatchedCalls[2].second)
        val playInspection = EsperantoProtoCodec.rewritePlayRequestIfL0(dispatchedCalls[2].third) { uri ->
            if (uri == "spotify:track:explicitTrack99") "spotify:track:verified" else null
        }
        assertTrue(playInspection.rewritten)
    }

    @Test
    fun `SpotifyPatchHooks falls back to NativeCoroutineTransport SingleCallback for single dispatch`() = runTest {
        val bridge = SpotifyPatchBridge(fadeScope = this)
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = mockk(relaxed = true),
            syncController = null,
            scope = this,
        )
        SpotifyPatchHooks.attachRuntimeBridge(bridge)

        val coroDispatched = CopyOnWriteArrayList<Triple<String, String, ByteArray>>()
        class FakeNativeCoroutineTransport {
            @Suppress("unused")
            private fun startNativeSingle(
                service: String,
                method: String,
                payload: ByteArray,
                callback: SingleCallback,
            ) {
                coroDispatched.add(Triple(service, method, payload))
                callback.setCancellable(Any())
                callback.resume(ByteArray(0))
            }
        }

        val coroTransport = FakeNativeCoroutineTransport()
        SpotifyPatchHooks.onEsperantoCallSingle(coroTransport, "spotify.other", "Ping", ByteArray(0))

        bridge.pauseNative()
        bridge.skipToNext()
        assertEquals(2, coroDispatched.size)
        assertEquals(EsperantoProtoCodec.METHOD_PAUSE, coroDispatched[0].second)
        assertEquals(EsperantoProtoCodec.METHOD_SKIP_NEXT, coroDispatched[1].second)
    }

    @Test
    fun `SpotifyPatchHooks intercepts L0 Play and PreparePlay protobufs in onEsperantoCallSingle`() = runTest {
        val repo = ManifestRepository(
            cacheDir = File(tempDir, "manifest_play_l0"),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
        )
        repo.updateIndex(
            ManifestIndex.fromManifest(
                OverlayManifest(
                    version = 1,
                    mirrors = listOf("https://mirror0.example/"),
                    tracks = listOf(
                        TrackMapping(
                            id = "cleanUri1",
                            explicitId = "explicitUri1",
                            mirrorIndices = listOf(0),
                            file = "tracks/123",
                        ),
                    ),
                ),
            ),
        )
        val bridge = SpotifyPatchBridge(fadeScope = this)
        bridge.registerExplicitAvailabilityDelegate { it == "explicitUri1" }
        val resolver = TrackResolver(repo, bridge) { false }
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = resolver,
            syncController = null,
            manifestRepository = repo,
            scope = this,
        )

        val playReq = EsperantoProtoCodec.encodePlayTrackRequest(
            trackUri = "spotify:track:cleanUri1",
            playOrigin = EsperantoProtoCodec.PlayOriginData("home_page", "9.2.8.2987"),
        )
        val rewrittenPlay = SpotifyPatchHooks.onEsperantoCallSingle(
            transport = null,
            service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            method = EsperantoProtoCodec.METHOD_PLAY,
            payload = playReq,
        )!!
        val seenUris = mutableListOf<String>()
        EsperantoProtoCodec.rewritePlayRequestIfL0(rewrittenPlay) { uri ->
            seenUris.add(uri)
            null
        }
        assertTrue(seenUris.isNotEmpty())
        assertTrue(seenUris.all { it == "spotify:track:explicitUri1" })

        val prepReq = EsperantoProtoCodec.parseFields(playReq).first { it.fieldNumber == 1 }.sliceBytes(playReq)
        val rewrittenPrep = SpotifyPatchHooks.onEsperantoCallSingle(
            transport = null,
            service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            method = EsperantoProtoCodec.METHOD_PREPARE_PLAY,
            payload = prepReq,
        )!!
        val seenPrepUris = mutableListOf<String>()
        EsperantoProtoCodec.rewritePlayRequestIfL0(rewrittenPrep, isPreparePlayOnly = true) { uri ->
            seenPrepUris.add(uri)
            null
        }
        assertTrue(seenPrepUris.isNotEmpty())
        assertTrue(seenPrepUris.all { it == "spotify:track:explicitUri1" })
    }

    @Test
    fun `startWrappedRxStream and startWrappedCoroutineStream proxy GetState and Connect State with live position extrapolation`() = runTest {
        val repo = ManifestRepository(
            cacheDir = File(tempDir, "manifest_streams"),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
        )
        val bridge = SpotifyPatchBridge(fadeScope = this)
        val controller = SyncController(
            bridge = bridge,
            player = mockk<OverlayAudioPlayer>(relaxed = true),
            trackResolver = TrackResolver(repo, bridge) { false },
            manifestRepository = repo,
            networkStatusProvider = NetworkStatusProvider { true },
            scope = this,
        )
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = TrackResolver(repo, bridge) { false },
            syncController = controller,
            manifestRepository = repo,
            scope = this,
        )

        var fakeClockMs = 1_734_176_000_000L
        SpotifyPatchHooks.clockMs = { fakeClockMs }

        val forwardedRxBytes = mutableListOf<ByteArray>()
        val rawEmitter = object : ObservableEmitter {
            override fun onNext(value: Any) {
                if (value is ByteArray) forwardedRxBytes.add(value)
            }
            override fun onError(error: Throwable) = Unit
            override fun onComplete() = Unit
        }
        var capturedRxEmitter: ObservableEmitter? = null
        class FakeRxTransport {
            @Suppress("unused")
            private fun handleStreamSubscription(
                emitter: ObservableEmitter,
                service: String,
                method: String,
                payload: ByteArray,
            ) {
                capturedRxEmitter = emitter
            }
        }

        val rxTransport = FakeRxTransport()
        SpotifyPatchHooks.startWrappedRxStream(
            transport = rxTransport,
            emitter = rawEmitter,
            service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            method = EsperantoProtoCodec.METHOD_GET_STATE,
            payload = ByteArray(0),
        )
        assertNotNull(capturedRxEmitter)

        val playingStateBytes = buildContextPlayerStateBytes(
            timestampMs = fakeClockMs - 100L,
            trackUri = "spotify:track:trackLive1",
            isrc = "USLIVE0001",
            nextTrackUri = "spotify:track:trackNext2",
            positionMs = 10_000L,
            durationMs = 15_000L,
            isPlaying = true,
            isPaused = false,
            isBuffering = false,
        )
        capturedRxEmitter!!.onNext(playingStateBytes)
        advanceUntilIdle()
        assertEquals(1, forwardedRxBytes.size)

        // Timestamp was 100ms earlier -> live position is 10_100ms
        val snap1 = bridge.getCurrentSnapshot()!!
        assertEquals("trackLive1", snap1.trackId)
        assertEquals("USLIVE0001", snap1.isrc)
        assertEquals("trackNext2", snap1.nextTrackId)
        assertTrue(snap1.isPlaying)
        assertEquals(10_100L, snap1.positionMs)
        assertTrue(snap1.isLocalDevice)

        // Advance clock by 2500ms -> extrapolates to 12_600ms
        fakeClockMs += 2_500L
        assertEquals(12_600L, bridge.getCurrentSnapshot()!!.positionMs)

        // Advance past duration -> clamps at 15_000ms
        fakeClockMs += 5_000L
        assertEquals(15_000L, bridge.getCurrentSnapshot()!!.positionMs)

        // Buffering stops extrapolation
        val bufferingStateBytes = buildContextPlayerStateBytes(
            timestampMs = fakeClockMs,
            trackUri = "spotify:track:trackLive1",
            isrc = "USLIVE0001",
            nextTrackUri = "spotify:track:trackNext2",
            positionMs = 12_000L,
            durationMs = 15_000L,
            isPlaying = true,
            isPaused = false,
            isBuffering = true,
        )
        capturedRxEmitter!!.onNext(bufferingStateBytes)
        advanceUntilIdle()
        fakeClockMs += 2_000L
        assertEquals(12_000L, bridge.getCurrentSnapshot()!!.positionMs)

        // Coroutine ConnectService.State stream wraps StreamCallback & preserves setCancellable/cancel
        val forwardedCoroBytes = mutableListOf<ByteArray>()
        var cancelledCount = 0
        var receivedCancellable: Any? = null
        val rawCallback = object : StreamCallback {
            override fun send(data: ByteArray?) {
                if (data != null) forwardedCoroBytes.add(data)
            }
            override fun cancel() {
                cancelledCount++
            }
            override fun setCancellable(cancellable: Any?) {
                receivedCancellable = cancellable
            }
        }
        var capturedCoroCallback: StreamCallback? = null
        class FakeCoroTransport {
            @Suppress("unused")
            private fun startNativeStream(
                service: String,
                method: String,
                payload: ByteArray,
                callback: StreamCallback,
            ) {
                capturedCoroCallback = callback
            }
        }

        val coroTransport = FakeCoroTransport()
        SpotifyPatchHooks.startWrappedCoroutineStream(
            transport = coroTransport,
            service = EsperantoProtoCodec.SERVICE_CONNECT,
            method = EsperantoProtoCodec.METHOD_STATE,
            payload = ByteArray(0),
            callback = rawCallback,
        )
        assertNotNull(capturedCoroCallback)
        val fakeCancellable = Any()
        capturedCoroCallback!!.setCancellable(fakeCancellable)
        assertSame(fakeCancellable, receivedCancellable)

        val remoteConnectBytes = buildConnectStateBytes(
            shouldUseLocalPlayback = false,
            isActive = true,
            isActiveOnSameDevice = false,
        )
        capturedCoroCallback!!.send(remoteConnectBytes)
        advanceUntilIdle()

        assertEquals(1, forwardedCoroBytes.size)
        assertFalse(bridge.getCurrentSnapshot()!!.isLocalDevice)

        capturedCoroCallback!!.cancel()
        assertEquals(1, cancelledCount)
    }

    @Test
    fun `SpotifyPatchHooks concurrent onPlayerStateChanged serializes snapshot diff cleanly`() {
        val bridge = SpotifyPatchBridge()
        val emittedEvents = CopyOnWriteArrayList<PlayerSnapshot>()
        val controller = mockk<SyncController>(relaxed = true)
        every { controller.onBridgeEvent(any()) } answers {
            emittedEvents.add(firstArg())
            mockk(relaxed = true)
        }
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = mockk(relaxed = true),
            syncController = controller,
        )

        SpotifyPatchHooks.onPlayerStateChanged(
            trackUriOrId = "spotify:track:trackA",
            isrc = null,
            nextTrackUriOrId = null,
            nextIsrc = null,
            isPlaying = true,
            positionMs = 1000L,
            durationMs = 180000L,
            isLocalDevice = true,
        )
        emittedEvents.clear()

        val threads = (0 until 8).map { idx ->
            Thread {
                SpotifyPatchHooks.onPlayerStateChanged(
                    trackUriOrId = "spotify:track:trackB",
                    isrc = null,
                    nextTrackUriOrId = null,
                    nextIsrc = null,
                    isPlaying = true,
                    positionMs = 100L + idx * 10L,
                    durationMs = 180000L,
                    isLocalDevice = true,
                )
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(2000L) }

        assertEquals(8, emittedEvents.size)
        val trackChangeCount = emittedEvents.count { it.eventType == SnapshotEventType.TRACK_CHANGE }
        assertEquals(1, trackChangeCount, "Expected exactly 1 TRACK_CHANGE, saw $emittedEvents")
    }

    @Test
    fun `SpotifyPatchHooks intercepts L0 play URI when explicit twin is available and respects failed explicits`() = runTest {
        val repo = ManifestRepository(
            cacheDir = File(tempDir, "manifest_l0"),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
        )
        repo.updateIndex(
            ManifestIndex.fromManifest(
                OverlayManifest(
                    version = 1,
                    mirrors = listOf("https://mirror0.example/"),
                    tracks = listOf(
                        TrackMapping(
                            id = "cleanTrack1",
                            explicitId = "explicitTrack1",
                            mirrorIndices = listOf(0),
                            file = "tracks/123",
                        ),
                    ),
                ),
            ),
        )

        val bridge = SpotifyPatchBridge(fadeScope = this)
        var explicitAvailable = true
        bridge.registerExplicitAvailabilityDelegate { explicitId ->
            explicitAvailable && explicitId == "explicitTrack1"
        }

        val resolver = TrackResolver(
            manifestRepository = repo,
            bridge = bridge,
            cacheStatusProvider = CacheStatusProvider { false },
        )
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = resolver,
            syncController = null,
            manifestRepository = repo,
            scope = this,
        )

        assertEquals(
            "spotify:track:explicitTrack1",
            SpotifyPatchHooks.interceptPlayUri("spotify:track:cleanTrack1"),
        )
        assertEquals(
            "spotify:episode:ep99",
            SpotifyPatchHooks.interceptPlayUri("spotify:episode:ep99"),
        )

        resolver.markExplicitFailed("explicitTrack1")
        assertEquals(
            "spotify:track:cleanTrack1",
            SpotifyPatchHooks.interceptPlayUri("spotify:track:cleanTrack1"),
        )

        resolver.clearFailedExplicits()
        explicitAvailable = false
        assertEquals(
            "spotify:track:cleanTrack1",
            SpotifyPatchHooks.interceptPlayUri("spotify:track:cleanTrack1"),
        )
    }

    @Test
    fun `SpotifyPatchHooks binds Oboe gain controller without recursion and clamps host gain while muted`() = runTest {
        val bridge = SpotifyPatchBridge(fadeScope = this)
        val resolver = mockk<TrackResolver>(relaxed = true)
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = resolver,
            syncController = null,
            scope = this,
        )

        class FakeOboeController {
            val appliedGains = mutableListOf<Float>()
            var invokeCount = 0

            fun x9Gain(value: Float) {
                invokeCount++
                SpotifyPatchHooks.bindNativeGainController(this, "x9Gain")
                val filtered = SpotifyPatchHooks.filterNativeGain(value)
                appliedGains.add(filtered)
            }
        }

        val controller = FakeOboeController()
        controller.x9Gain(0.9f)
        assertEquals(1, controller.invokeCount)
        assertEquals(listOf(0.9f), controller.appliedGains)

        bridge.setNativeMuted(true, 0L)
        assertEquals(0.0f, controller.appliedGains.last())
        assertEquals(0.0f, SpotifyPatchHooks.filterNativeGain(0.85f))

        controller.x9Gain(1.0f)
        assertEquals(0.0f, controller.appliedGains.last())

        bridge.setNativeMuted(false, 0L)
        assertEquals(1.0f, controller.appliedGains.last())
        assertEquals(0.75f, SpotifyPatchHooks.filterNativeGain(0.75f))
    }

    @Test
    fun `SpotifyPatchHooks forwards PlayerState snapshots to bridge and SyncController with inferred events`() = runTest {
        val repo = ManifestRepository(
            cacheDir = File(tempDir, "manifest_state"),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
        )
        val bridge = SpotifyPatchBridge(fadeScope = this)
        val player = mockk<OverlayAudioPlayer>(relaxed = true)
        val resolver = TrackResolver(repo, bridge) { false }
        val syncController = SyncController(
            bridge = bridge,
            player = player,
            trackResolver = resolver,
            manifestRepository = repo,
            networkStatusProvider = NetworkStatusProvider { true },
            scope = this,
        )
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = resolver,
            syncController = syncController,
            manifestRepository = repo,
            scope = this,
        )

        SpotifyPatchHooks.onPlayerStateChanged(
            trackUriOrId = "spotify:track:trackA?si=xyz",
            isrc = "USABC1234567",
            nextTrackUriOrId = "spotify:track:trackB",
            nextIsrc = null,
            isPlaying = true,
            positionMs = 1500L,
            durationMs = 180000L,
            isLocalDevice = true,
        )
        advanceUntilIdle()

        val first = bridge.getCurrentSnapshot()
        assertNotNull(first)
        assertEquals("trackA", first!!.trackId)
        assertEquals("USABC1234567", first.isrc)
        assertEquals("trackB", first.nextTrackId)
        assertEquals(1500L, first.positionMs)
        assertEquals(180000L, first.durationMs)
        assertTrue(first.isPlaying)
        assertTrue(first.isLocalDevice)
        assertEquals(SnapshotEventType.POLL, first.eventType)

        SpotifyPatchHooks.onPlayerStateChanged(
            trackUriOrId = "spotify:track:trackA",
            isrc = "USABC1234567",
            nextTrackUriOrId = "spotify:track:trackB",
            nextIsrc = null,
            isPlaying = true,
            positionMs = 1900L,
            durationMs = 180000L,
            isLocalDevice = false,
        )
        assertEquals(SnapshotEventType.DEVICE_CHANGE, bridge.getCurrentSnapshot()!!.eventType)

        SpotifyPatchHooks.onPlayerStateChanged(
            trackUriOrId = "spotify:track:trackB",
            isrc = null,
            nextTrackUriOrId = null,
            nextIsrc = null,
            isPlaying = true,
            positionMs = 100L,
            durationMs = 200000L,
            isLocalDevice = false,
        )
        assertEquals(SnapshotEventType.TRACK_CHANGE, bridge.getCurrentSnapshot()!!.eventType)

        SpotifyPatchHooks.onPlayerStateChanged(
            trackUriOrId = "spotify:track:trackB",
            isrc = null,
            nextTrackUriOrId = null,
            nextIsrc = null,
            isPlaying = true,
            positionMs = 45000L,
            durationMs = 200000L,
            isLocalDevice = false,
        )
        assertEquals(SnapshotEventType.SEEK, bridge.getCurrentSnapshot()!!.eventType)

        assertNull(SpotifyPatchHooks.extractTrackId("spotify:episode:123"))
        assertNull(SpotifyPatchHooks.extractTrackId("spotify:ad:456"))
    }

    @Test
    fun `SpotifyPatchHooks catches all Throwables so overlay failures never crash Spotify`() {
        val brokenContext = mockk<Context>()
        every { brokenContext.applicationContext } throws IllegalStateException("boom")
        assertDoesNotThrow {
            SpotifyPatchHooks.onApplicationCreate(brokenContext)
            SpotifyPatchHooks.onApplicationCreate(null)
        }

        val brokenResolver = mockk<TrackResolver>()
        every { brokenResolver.resolve(any()) } throws RuntimeException("resolver boom")
        val brokenController = mockk<SyncController>(relaxed = true)
        every { brokenController.onBridgeEvent(any()) } throws RuntimeException("sync boom")

        val bridge = SpotifyPatchBridge()
        bridge.registerNativeGainDelegate { throw IllegalStateException("gain delegate boom") }

        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = brokenResolver,
            syncController = brokenController,
        )

        assertDoesNotThrow {
            val uri = SpotifyPatchHooks.interceptPlayUri("spotify:track:abc")
            assertEquals("spotify:track:abc", uri)

            val corruptProto = byteArrayOf(0x0F, 0x7F)
            assertSame(
                corruptProto,
                SpotifyPatchHooks.onEsperantoCallSingle(
                    Any(),
                    EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
                    EsperantoProtoCodec.METHOD_PLAY,
                    corruptProto,
                ),
            )
            SpotifyPatchHooks.startWrappedRxStream(Any(), Any(), "svc", "m", corruptProto)
            SpotifyPatchHooks.startWrappedCoroutineStream(Any(), "svc", "m", corruptProto, Any())

            val filteredGain = SpotifyPatchHooks.filterNativeGain(0.6f)
            assertEquals(0.6f, filteredGain)

            SpotifyPatchHooks.bindNativeGainController(Any(), "missingMethod")
            SpotifyPatchHooks.onPlayerStateChanged(
                trackUriOrId = "spotify:track:abc",
                isrc = null,
                nextTrackUriOrId = null,
                nextIsrc = null,
                isPlaying = true,
                positionMs = 0L,
                durationMs = 1000L,
                isLocalDevice = true,
            )
            bridge.setNativeMuted(true, 0L)
        }
        verify(atLeast = 1) { brokenResolver.resolve(any()) }
        verify(atLeast = 1) { brokenController.onBridgeEvent(any()) }
    }

    @Test
    fun `SpotifyPatchHooks routes PlaybackService Duck to NativeCoroutineTransport and ContextPlayer to NativeTransport`() = runTest {
        val bridge = SpotifyPatchBridge(fadeScope = this)
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = mockk(relaxed = true),
            syncController = null,
            scope = this,
        )
        SpotifyPatchHooks.attachRuntimeBridge(bridge)

        val rxCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val coroCalls = CopyOnWriteArrayList<Pair<String, String>>()

        class FakeRxSingle(private val service: String, private val method: String) {
            fun subscribe(onSuccess: Consumer, @Suppress("UNUSED_PARAMETER") onError: Consumer): Any {
                rxCalls.add(service to method)
                onSuccess.accept(ByteArray(0))
                return "disp"
            }
        }

        class FakeNativeTransport {
            @Suppress("unused")
            fun callSingle(service: String, method: String, @Suppress("UNUSED_PARAMETER") payload: ByteArray): Any {
                return FakeRxSingle(service, method)
            }
        }

        class FakeNativeCoroutineTransport {
            @Suppress("unused")
            private fun startNativeSingle(
                service: String,
                method: String,
                @Suppress("UNUSED_PARAMETER") payload: ByteArray,
                callback: SingleCallback,
            ) {
                coroCalls.add(service to method)
                callback.resume(ByteArray(0))
            }
        }

        val rxTransport = FakeNativeTransport()
        val coroTransport = FakeNativeCoroutineTransport()
        // Record both transports on unrelated services first so preference logic is tested cleanly
        SpotifyPatchHooks.onEsperantoCallSingle(rxTransport, "spotify.other", "Ping", ByteArray(0))
        SpotifyPatchHooks.onEsperantoCallSingle(coroTransport, "spotify.other2", "Ping", ByteArray(0))

        bridge.setNativeMuted(true, 0L)
        bridge.pauseNative()

        assertEquals(listOf(EsperantoProtoCodec.SERVICE_PLAYBACK to EsperantoProtoCodec.METHOD_DUCK), coroCalls)
        assertEquals(listOf(EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER to EsperantoProtoCodec.METHOD_PAUSE), rxCalls)

        // Now verify service-recorded transport takes top priority even for a generic service name
        val serviceSpecificCoro = FakeNativeCoroutineTransport()
        SpotifyPatchHooks.onEsperantoCallSingle(
            serviceSpecificCoro,
            EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            EsperantoProtoCodec.METHOD_PAUSE,
            ByteArray(0),
        )
        rxCalls.clear()
        coroCalls.clear()
        bridge.skipToNext()
        assertEquals(listOf(EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER to EsperantoProtoCodec.METHOD_SKIP_NEXT), coroCalls)
        assertTrue(rxCalls.isEmpty())
    }

    @Test
    fun `OverlayRuntime maybeRetryEmptyManifestRefresh throttles retries until cooldown expires and stops once loaded`() = runTest {
        val repo = ManifestRepository(
            cacheDir = File(tempDir, "retry_manifest"),
            manifestUrl = "http://127.0.0.1:1/unreachable.json",
            httpClient = OkHttpClient(),
        )
        val bridge = SpotifyPatchBridge(fadeScope = this)
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = mockk(relaxed = true),
            syncController = null,
            manifestRepository = repo,
            scope = this,
        )

        assertTrue(OverlayRuntime.maybeRetryEmptyManifestRefresh(nowMs = 10_000L))
        assertFalse(OverlayRuntime.maybeRetryEmptyManifestRefresh(nowMs = 20_000L))
        assertTrue(OverlayRuntime.maybeRetryEmptyManifestRefresh(nowMs = 45_000L))

        val loadedIndex = ManifestIndex.fromManifest(
            OverlayManifest(
                version = 1,
                mirrors = listOf("https://example.invalid/"),
                tracks = listOf(
                    TrackMapping(
                        id = "trk1",
                        isrc = null,
                        explicitId = "trk2",
                        mirrorIndices = listOf(0),
                        file = "tracks/1",
                        offsetMs = 0L,
                        durationMs = 180_000L,
                    ),
                ),
            ),
        )
        repo.updateIndex(loadedIndex)
        assertFalse(OverlayRuntime.maybeRetryEmptyManifestRefresh(nowMs = 100_000L))
    }

    @Test
    fun `ContextPlayer GetState activates L1 on ym metadata fallback even after unhydrated skeleton packet`() = runTest {
        val repo = ManifestRepository(
            cacheDir = File(tempDir, "manifest_ym_e2e"),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
        )
        repo.updateIndex(
            ManifestIndex.fromManifest(
                OverlayManifest(
                    version = 1,
                    mirrors = listOf("https://mirror0.example/"),
                    tracks = listOf(
                        TrackMapping(
                            id = "ym:777",
                            isrc = null,
                            explicitId = null,
                            mirrorIndices = listOf(0),
                            file = "tracks/777",
                            offsetMs = 0L,
                            durationMs = 180_000L,
                            needsOffsetReview = true,
                            title = "С*кси Трек",
                            artists = listOf("Артист Один", "Гость"),
                        ),
                    ),
                ),
            ),
        )

        val bridge = SpotifyPatchBridge(fadeScope = this)
        val player = mockk<OverlayAudioPlayer>(relaxed = true)
        val resolver = TrackResolver(repo, bridge) { false }
        val syncController = SyncController(
            bridge = bridge,
            player = player,
            trackResolver = resolver,
            manifestRepository = repo,
            networkStatusProvider = NetworkStatusProvider { true },
            scope = this,
        )
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = resolver,
            syncController = syncController,
            manifestRepository = repo,
            scope = this,
        )
        SpotifyPatchHooks.attachRuntimeBridge(bridge)

        val duckDispatched = CopyOnWriteArrayList<EsperantoProtoCodec.DuckRequestData>()
        class FakeCoroDuckTransport {
            @Suppress("unused")
            private fun startNativeSingle(
                service: String,
                method: String,
                payload: ByteArray,
                callback: SingleCallback,
            ) {
                if (service == EsperantoProtoCodec.SERVICE_PLAYBACK && method == EsperantoProtoCodec.METHOD_DUCK) {
                    duckDispatched.add(EsperantoProtoCodec.decodeDuckRequest(payload))
                }
                callback.resume(ByteArray(0))
            }
        }
        SpotifyPatchHooks.onEsperantoCallSingle(
            FakeCoroDuckTransport(),
            "spotify.other",
            "Ping",
            ByteArray(0),
        )

        var fakeClockMs = 2_000_000_000L
        SpotifyPatchHooks.clockMs = { fakeClockMs }

        // Packet 1: skeleton state without title/artists/isrc -> stays PassThrough.
        val skeletonPacket = buildContextPlayerStateBytes(
            timestampMs = fakeClockMs,
            trackUri = "spotify:track:censoredLive777",
            isrc = null,
            nextTrackUri = null,
            positionMs = 1_000L,
            durationMs = 180_000L,
            isPlaying = true,
            isPaused = false,
            isBuffering = false,
        )
        SpotifyPatchHooks.onContextPlayerStateBytes(skeletonPacket)
        advanceUntilIdle()
        verify(exactly = 0) { player.prepareAndPlay(any(), any(), any(), any(), any()) }
        assertTrue(duckDispatched.isEmpty())

        // Packet 2: hydrated packet 50ms later with title/artists/is_explicit="true" (no ISRC!).
        fakeClockMs += 50L
        val hydratedPacket = buildContextPlayerStateBytes(
            timestampMs = fakeClockMs,
            trackUri = "spotify:track:censoredLive777",
            isrc = null,
            nextTrackUri = null,
            positionMs = 1_000L,
            durationMs = 180_000L,
            isPlaying = true,
            isPaused = false,
            isBuffering = false,
            metadata = mapOf(
                "title" to "Секси Трек",
                "artist_name" to "Артист Один",
                "artist_name:1" to "Гость",
                "is_explicit" to "true",
            ),
        )
        SpotifyPatchHooks.onContextPlayerStateBytes(hydratedPacket)
        advanceUntilIdle()

        val snap = bridge.getCurrentSnapshot()!!
        assertEquals("Секси Трек", snap.title)
        assertEquals(listOf("Артист Один", "Гость"), snap.artists)
        assertEquals(true, snap.isExplicit)
        assertEquals(1, duckDispatched.size)
        assertEquals(EsperantoProtoCodec.DUCK_ACTION_START, duckDispatched[0].action)
        assertEquals(0.0, duckDispatched[0].volume)
        verify(exactly = 1) {
            player.prepareAndPlay(
                spotifyId = "censoredLive777",
                candidateUrls = listOf("https://mirror0.example/tracks/777"),
                cacheKey = "uncensor:ym:777:tracks/777",
                startPositionMs = 1_000L,
                playWhenReady = true,
            )
        }
    }

    @Test
    fun `CosmosTransport onCosmosResponse and CosmosCoroutineTransport streams activate L1 and dispatch RPCs`() = runTest {
        val repo = ManifestRepository(
            cacheDir = File(tempDir, "manifest_cosmos"),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
        )
        repo.updateIndex(
            ManifestIndex.fromManifest(
                OverlayManifest(
                    version = 1,
                    mirrors = listOf("https://mirror0.example/"),
                    tracks = listOf(
                        TrackMapping(
                            id = "ym:125980128",
                            mirrorIndices = listOf(0),
                            file = "tracks/125980128",
                            offsetMs = 0L,
                            durationMs = 140_000L,
                            needsOffsetReview = true,
                            title = "больно (prod. by cl6udly)",
                            artists = listOf("fleurnothappy"),
                        ),
                    ),
                ),
            ),
        )

        val bridge = SpotifyPatchBridge(fadeScope = this)
        val player = mockk<OverlayAudioPlayer>(relaxed = true)
        val resolver = TrackResolver(repo, bridge) { false }
        val syncController = SyncController(
            bridge = bridge,
            player = player,
            trackResolver = resolver,
            manifestRepository = repo,
            networkStatusProvider = NetworkStatusProvider { true },
            scope = this,
        )
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = resolver,
            syncController = syncController,
            manifestRepository = repo,
            scope = this,
        )
        SpotifyPatchHooks.attachRuntimeBridge(bridge)

        val cosmosRxDispatches = CopyOnWriteArrayList<Triple<String, String, ByteArray>>()
        class FakeRxSingle(
            private val service: String,
            private val method: String,
            private val payload: ByteArray,
        ) {
            fun subscribe(onSuccess: Consumer, @Suppress("UNUSED_PARAMETER") onError: Consumer): Any {
                cosmosRxDispatches.add(Triple(service, method, payload))
                onSuccess.accept(ByteArray(0))
                return "disp"
            }
        }

        class FakeCosmosTransport {
            @Suppress("unused")
            fun callSingle(service: String, method: String, payload: ByteArray): Any {
                val filtered = SpotifyPatchHooks.onEsperantoCallSingle(this, service, method, payload)!!
                return FakeRxSingle(service, method, filtered)
            }

            @Suppress("unused")
            private fun call(service: String, method: String, payload: ByteArray, @Suppress("UNUSED_PARAMETER") action: String): Any {
                SpotifyPatchHooks.onEsperantoCallSingle(this, service, method, payload)
                return Any()
            }
        }

        class FakeCosmosMapFunc(@Suppress("unused") private val `$uri`: String)

        val cosmosRxTransport = FakeCosmosTransport()
        // Record CosmosTransport observing ContextPlayer.GetState subscription & PlaybackService.Duck
        SpotifyPatchHooks.onEsperantoCallSingle(
            cosmosRxTransport,
            EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            EsperantoProtoCodec.METHOD_GET_STATE,
            ByteArray(0),
        )
        SpotifyPatchHooks.onEsperantoCallSingle(
            cosmosRxTransport,
            EsperantoProtoCodec.SERVICE_PLAYBACK,
            EsperantoProtoCodec.METHOD_DUCK,
            ByteArray(0),
        )

        var fakeClockMs = 3_000_000_000L
        SpotifyPatchHooks.clockMs = { fakeClockMs }

        val stateBytes = buildContextPlayerStateBytes(
            timestampMs = fakeClockMs,
            trackUri = "spotify:track:liveCosmosFleur1",
            isrc = null,
            nextTrackUri = null,
            positionMs = 500L,
            durationMs = 140_000L,
            isPlaying = true,
            isPaused = false,
            isBuffering = false,
            metadata = mapOf(
                "title" to "больно",
                "artist_name" to "fleurnothappy",
                "is_explicit" to "true",
            ),
        )

        // Non-200 status and unrelated service URIs must be ignored
        SpotifyPatchHooks.onCosmosResponse(
            FakeCosmosMapFunc("sp://esperanto/spotify.other/Ping"),
            Response(200, "sp://esperanto/spotify.other/Ping", stateBytes),
        )
        SpotifyPatchHooks.onCosmosResponse(
            FakeCosmosMapFunc("sp://esperanto/${EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER}/${EsperantoProtoCodec.METHOD_GET_STATE}"),
            Response(500, "", stateBytes),
        )
        advanceUntilIdle()
        verify(exactly = 0) { player.prepareAndPlay(any(), any(), any(), any(), any()) }

        // Valid 200 ContextPlayer.GetState response triggers L1 overlay + Cosmos Rx Duck(START, 0.0, 0)
        SpotifyPatchHooks.onCosmosResponse(
            FakeCosmosMapFunc("sp://esperanto/${EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER}/${EsperantoProtoCodec.METHOD_GET_STATE}"),
            Response(200, "", stateBytes),
        )
        advanceUntilIdle()

        assertEquals(1, cosmosRxDispatches.count {
            it.first == EsperantoProtoCodec.SERVICE_PLAYBACK && it.second == EsperantoProtoCodec.METHOD_DUCK
        })
        verify(exactly = 1) {
            player.prepareAndPlay(
                spotifyId = "liveCosmosFleur1",
                candidateUrls = listOf("https://mirror0.example/tracks/125980128"),
                cacheKey = "uncensor:ym:125980128:tracks/125980128",
                startPositionMs = 500L,
                playWhenReady = true,
            )
        }

        // Now test CosmosCoroutineTransport stream callback interception & RPC dispatch via EsperantoCallbackRouter
        val resolvedRequests = CopyOnWriteArrayList<Request>()
        var released = false
        val fakeRouter = object : EsperantoCallbackRouter {
            var lastStreamCallback: ResolveCallback? = null
            override fun resolve(request: Request, callback: ResolveCallback): Lifetime {
                resolvedRequests.add(request)
                if (request.action == "SUB") {
                    lastStreamCallback = callback
                } else {
                    callback.onResolved(Response(200, request.uri, ByteArray(0)))
                }
                return object : Lifetime {
                    override fun release() {
                        released = true
                    }
                }
            }
        }

        class FakeCosmosCoroutineTransport(private val router: EsperantoCallbackRouter) {
            @Suppress("unused")
            private fun createRequest(service: String, method: String, payload: ByteArray, action: String): Request =
                Request(action, "sp://esperanto/$service/$method", payload)
        }

        val deliveredConnect = mutableListOf<Response>()
        val lifetime = SpotifyPatchHooks.startWrappedCosmosCoroutineStream(
            router = fakeRouter,
            request = Request("SUB", "sp://esperanto/${EsperantoProtoCodec.SERVICE_CONNECT}/${EsperantoProtoCodec.METHOD_STATE}", ByteArray(0)),
            callback = object : ResolveCallback {
                override fun onResolved(response: Response) {
                    deliveredConnect.add(response)
                }
                override fun onError(error: Throwable) = Unit
            },
        ) as Lifetime
        assertNotNull(fakeRouter.lastStreamCallback)

        val remoteConnect = buildConnectStateBytes(
            shouldUseLocalPlayback = false,
            isActive = true,
            isActiveOnSameDevice = false,
        )
        fakeRouter.lastStreamCallback!!.onResolved(Response(200, "", remoteConnect))
        advanceUntilIdle()

        assertEquals(1, deliveredConnect.size)
        assertFalse(bridge.getCurrentSnapshot()!!.isLocalDevice)
        lifetime.release()
        assertTrue(released)

        val coroCosmosTransport = FakeCosmosCoroutineTransport(fakeRouter)
        SpotifyPatchHooks.resetForTesting()
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = resolver,
            syncController = syncController,
            manifestRepository = repo,
            scope = this,
        )
        SpotifyPatchHooks.attachRuntimeBridge(bridge)
        SpotifyPatchHooks.onEsperantoCallSingle(
            coroCosmosTransport,
            EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            "Subscribe",
            ByteArray(0),
        )
        bridge.pauseNative()
        assertTrue(
            resolvedRequests.any {
                it.action == "POST" &&
                    it.uri == "sp://esperanto/${EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER}/${EsperantoProtoCodec.METHOD_PAUSE}"
            },
        )
    }

    @Test
    fun `ContextPlayer Play and PreparePlay pre-mute ID-matched L1 target without false-muting multi-track playlists`() = runTest {
        val repo = ManifestRepository(
            cacheDir = File(tempDir, "manifest_premute"),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
        )
        repo.updateIndex(
            ManifestIndex.fromManifest(
                OverlayManifest(
                    version = 1,
                    mirrors = listOf("https://mirror0.example/"),
                    tracks = listOf(
                        TrackMapping(
                            id = "censoredL1",
                            explicitId = null,
                            mirrorIndices = listOf(0),
                            file = "tracks/censored1",
                        ),
                    ),
                ),
            ),
        )
        val bridge = SpotifyPatchBridge(fadeScope = this)
        val resolver = TrackResolver(repo, bridge) { false }
        val syncController = SyncController(
            bridge = bridge,
            player = mockk(relaxed = true),
            trackResolver = resolver,
            manifestRepository = repo,
            networkStatusProvider = NetworkStatusProvider { true },
            scope = this,
        )
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = resolver,
            syncController = syncController,
            manifestRepository = repo,
            scope = this,
        )
        SpotifyPatchHooks.attachRuntimeBridge(bridge)

        val duckDispatched = CopyOnWriteArrayList<EsperantoProtoCodec.DuckRequestData>()
        class FakeRxSingle(private val service: String, private val method: String, private val payload: ByteArray) {
            fun subscribe(onSuccess: Consumer, @Suppress("UNUSED_PARAMETER") onError: Consumer): Any {
                if (service == EsperantoProtoCodec.SERVICE_PLAYBACK && method == EsperantoProtoCodec.METHOD_DUCK) {
                    duckDispatched.add(EsperantoProtoCodec.decodeDuckRequest(payload))
                }
                onSuccess.accept(ByteArray(0))
                return "disp"
            }
        }
        class FakeTransport {
            @Suppress("unused")
            fun callSingle(service: String, method: String, payload: ByteArray): Any =
                FakeRxSingle(service, method, payload)
        }
        SpotifyPatchHooks.onEsperantoCallSingle(FakeTransport(), "spotify.other", "Ping", ByteArray(0))

        // Build multi-track playlist PreparePlayRequest containing both censoredL1 and unmappedTrack99, skipping to unmappedTrack99
        fun buildPlaylistPlayReq(skipToUri: String?, pageUris: List<String>, contextUri: String): ByteArray {
            val pageBytes = ByteArrayOutputStream().apply {
                for (u in pageUris) {
                    val trk = ByteArrayOutputStream().apply { writeBytesField(this, 1, u.toByteArray(StandardCharsets.UTF_8)) }.toByteArray()
                    writeBytesField(this, 1, trk)
                }
            }.toByteArray()
            val ctxBytes = ByteArrayOutputStream().apply {
                writeBytesField(this, 1, pageBytes)
                writeBytesField(this, 3, contextUri.toByteArray(StandardCharsets.UTF_8))
            }.toByteArray()
            val prepBytes = ByteArrayOutputStream().apply {
                writeBytesField(this, 1, ctxBytes)
                if (skipToUri != null) {
                    val skipTo = ByteArrayOutputStream().apply { writeBytesField(this, 4, skipToUri.toByteArray(StandardCharsets.UTF_8)) }.toByteArray()
                    val opts = ByteArrayOutputStream().apply { writeBytesField(this, 3, skipTo) }.toByteArray()
                    writeBytesField(this, 2, opts)
                }
            }.toByteArray()
            return ByteArrayOutputStream().apply { writeBytesField(this, 1, prepBytes) }.toByteArray()
        }

        // Case 1: SkipTo unmappedTrack99 in a playlist that also includes censoredL1 -> must NOT pre-mute
        val unmappedPlaylistReq = buildPlaylistPlayReq(
            skipToUri = "spotify:track:unmappedTrack99",
            pageUris = listOf("spotify:track:censoredL1", "spotify:track:unmappedTrack99"),
            contextUri = "spotify:playlist:mix1",
        )
        SpotifyPatchHooks.onEsperantoCallSingle(
            transport = null,
            service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            method = EsperantoProtoCodec.METHOD_PLAY,
            payload = unmappedPlaylistReq,
        )
        assertTrue(duckDispatched.isEmpty())
        assertFalse(bridge.isNativeMuted)

        // Case 2: Multi-track playlist without SkipTo -> must NOT blindly pre-mute on track #0
        val noSkipPlaylistReq = buildPlaylistPlayReq(
            skipToUri = null,
            pageUris = listOf("spotify:track:censoredL1", "spotify:track:unmappedTrack99"),
            contextUri = "spotify:playlist:mix1",
        )
        assertNull(EsperantoProtoCodec.extractTargetPlayTrackUri(noSkipPlaylistReq))
        SpotifyPatchHooks.onEsperantoCallSingle(
            transport = null,
            service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            method = EsperantoProtoCodec.METHOD_PLAY,
            payload = noSkipPlaylistReq,
        )
        assertTrue(duckDispatched.isEmpty())

        // Case 3: Play targeting censoredL1 -> pre-mutes immediately via Duck(START, 0.0, 0)
        val targetedPlayReq = buildPlaylistPlayReq(
            skipToUri = "spotify:track:censoredL1",
            pageUris = listOf("spotify:track:censoredL1", "spotify:track:unmappedTrack99"),
            contextUri = "spotify:playlist:mix1",
        )
        SpotifyPatchHooks.onEsperantoCallSingle(
            transport = null,
            service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            method = EsperantoProtoCodec.METHOD_PLAY,
            payload = targetedPlayReq,
        )
        assertEquals(1, duckDispatched.size)
        assertEquals(EsperantoProtoCodec.DUCK_ACTION_START, duckDispatched[0].action)
        assertEquals(0.0, duckDispatched[0].volume)
        assertTrue(bridge.isNativeMuted)

        // Reset mute and verify single-track PreparePlay (isPreparePlayOnly = true) pre-mutes too
        syncController.stopAndWait()
        duckDispatched.clear()
        val singlePrepareBytes = EsperantoProtoCodec.parseFields(
            EsperantoProtoCodec.encodePlayTrackRequest("spotify:track:censoredL1"),
        ).first { it.fieldNumber == 1 }.sliceBytes(
            EsperantoProtoCodec.encodePlayTrackRequest("spotify:track:censoredL1"),
        )
        SpotifyPatchHooks.onEsperantoCallSingle(
            transport = null,
            service = EsperantoProtoCodec.SERVICE_CONTEXT_PLAYER,
            method = EsperantoProtoCodec.METHOD_PREPARE_PLAY,
            payload = singlePrepareBytes,
        )
        assertEquals(1, duckDispatched.size)
        assertTrue(bridge.isNativeMuted)
    }

    @Test
    fun `ContextPlayer GetState propagates isBuffering and ignores wall-clock skew above 2000ms`() = runTest {
        val repo = ManifestRepository(
            cacheDir = File(tempDir, "manifest_clock_skew"),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
        )
        val bridge = SpotifyPatchBridge(fadeScope = this)
        val syncController = SyncController(
            bridge = bridge,
            player = mockk(relaxed = true),
            trackResolver = TrackResolver(repo, bridge) { false },
            manifestRepository = repo,
            networkStatusProvider = NetworkStatusProvider { true },
            scope = this,
        )
        OverlayRuntime.initForTesting(
            bridge = bridge,
            trackResolver = TrackResolver(repo, bridge) { false },
            syncController = syncController,
            manifestRepository = repo,
            scope = this,
        )

        var fakeClockMs = 4_000_000_000L
        SpotifyPatchHooks.clockMs = { fakeClockMs }

        // Packet 1: 10s wall-clock skew + isBuffering = true -> propagated cleanly, no false +10s jump
        SpotifyPatchHooks.onContextPlayerStateBytes(
            buildContextPlayerStateBytes(
                timestampMs = fakeClockMs - 10_000L,
                trackUri = "spotify:track:skewTrack1",
                isrc = null,
                nextTrackUri = null,
                positionMs = 5_000L,
                durationMs = 180_000L,
                isPlaying = true,
                isPaused = false,
                isBuffering = true,
            ),
        )
        advanceUntilIdle()
        val snap1 = bridge.getCurrentSnapshot()!!
        assertTrue(snap1.isBuffering)
        assertEquals(5_000L, snap1.positionMs)

        // Packet 2: buffering clears, 10s timestamp skew still ignored at receipt, monotonic elapsed advances cleanly
        fakeClockMs += 500L
        SpotifyPatchHooks.onContextPlayerStateBytes(
            buildContextPlayerStateBytes(
                timestampMs = fakeClockMs - 10_000L,
                trackUri = "spotify:track:skewTrack1",
                isrc = null,
                nextTrackUri = null,
                positionMs = 5_000L,
                durationMs = 180_000L,
                isPlaying = true,
                isPaused = false,
                isBuffering = false,
            ),
        )
        advanceUntilIdle()
        val snap2 = bridge.getCurrentSnapshot()!!
        assertFalse(snap2.isBuffering)
        assertEquals(5_000L, snap2.positionMs)

        fakeClockMs += 1_500L
        assertEquals(6_500L, bridge.getCurrentSnapshot()!!.positionMs)
    }

    private fun buildContextPlayerStateBytes(
        timestampMs: Long,
        trackUri: String,
        isrc: String?,
        nextTrackUri: String?,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isPaused: Boolean,
        isBuffering: Boolean,
        metadata: Map<String, String> = emptyMap(),
    ): ByteArray {
        val currentTrack = encodeProvidedTrack(trackUri, isrc, metadata)
        val out = ByteArrayOutputStream()
        writeVarintField(out, 1, timestampMs)
        writeBytesField(out, 7, currentTrack)
        writeBytesField(out, 11, encodeOptionalInt64(positionMs))
        writeBytesField(out, 12, encodeOptionalInt64(durationMs))
        writeVarintField(out, 13, if (isPlaying) 1L else 0L)
        writeVarintField(out, 14, if (isPaused) 1L else 0L)
        writeVarintField(out, 15, if (isBuffering) 1L else 0L)
        if (nextTrackUri != null) {
            writeBytesField(out, 21, encodeProvidedTrack(nextTrackUri, null))
        }
        return out.toByteArray()
    }

    private fun encodeProvidedTrack(
        uri: String,
        isrc: String?,
        metadata: Map<String, String> = emptyMap(),
    ): ByteArray {
        val ctxTrack = ByteArrayOutputStream().apply {
            writeBytesField(this, 1, uri.toByteArray(StandardCharsets.UTF_8))
            if (isrc != null) {
                val entry = ByteArrayOutputStream().apply {
                    writeBytesField(this, 1, "isrc".toByteArray(StandardCharsets.UTF_8))
                    writeBytesField(this, 2, isrc.toByteArray(StandardCharsets.UTF_8))
                }.toByteArray()
                writeBytesField(this, 3, entry)
            }
            for ((k, v) in metadata) {
                val entry = ByteArrayOutputStream().apply {
                    writeBytesField(this, 1, k.toByteArray(StandardCharsets.UTF_8))
                    writeBytesField(this, 2, v.toByteArray(StandardCharsets.UTF_8))
                }.toByteArray()
                writeBytesField(this, 3, entry)
            }
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            writeBytesField(this, 1, ctxTrack)
        }.toByteArray()
    }

    private fun encodeOptionalInt64(value: Long): ByteArray =
        ByteArrayOutputStream().apply { writeVarintField(this, 1, value) }.toByteArray()

    private fun buildConnectStateBytes(
        shouldUseLocalPlayback: Boolean,
        isActive: Boolean,
        isActiveOnSameDevice: Boolean,
    ): ByteArray = ByteArrayOutputStream().apply {
        writeVarintField(this, 4, if (shouldUseLocalPlayback) 1L else 0L)
        writeVarintField(this, 6, if (isActive) 1L else 0L)
        writeVarintField(this, 7, if (isActiveOnSameDevice) 1L else 0L)
    }.toByteArray()

    private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
        writeVarint(out, ((fieldNumber shl 3) or 0).toLong())
        writeVarint(out, value)
    }

    private fun writeBytesField(out: ByteArrayOutputStream, fieldNumber: Int, bytes: ByteArray) {
        writeVarint(out, ((fieldNumber shl 3) or 2).toLong())
        writeVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write((v.toInt() and 0x7F) or 0x80)
            v = v ushr 7
        }
    }
}
