package dev.spotifyuncensor.overlay.sync

import dev.spotifyuncensor.overlay.bridge.NetworkStatusProvider
import dev.spotifyuncensor.overlay.bridge.OverlayEventListener
import dev.spotifyuncensor.overlay.bridge.SpotifyControlBridge
import dev.spotifyuncensor.overlay.manifest.ManifestParser
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.model.ManifestIndex
import dev.spotifyuncensor.overlay.model.OverlayManifest
import dev.spotifyuncensor.overlay.model.OverlayState
import dev.spotifyuncensor.overlay.model.PlayerSnapshot
import dev.spotifyuncensor.overlay.model.SnapshotEventType
import dev.spotifyuncensor.overlay.model.TrackMapping
import dev.spotifyuncensor.overlay.player.CacheStatusProvider
import dev.spotifyuncensor.overlay.player.OverlayAudioPlayer
import dev.spotifyuncensor.overlay.player.OverlayPlayerListener
import dev.spotifyuncensor.overlay.resolver.TrackResolver
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@OptIn(ExperimentalCoroutinesApi::class)
class SyncControllerTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var bridge: SpotifyControlBridge
    private lateinit var player: OverlayAudioPlayer
    private lateinit var repository: ManifestRepository
    private lateinit var cacheStatusProvider: CacheStatusProvider
    private lateinit var resolver: TrackResolver
    private lateinit var networkProvider: NetworkStatusProvider
    private lateinit var listenerSlot: CapturingSlotHolder
    private var networkAvailable = true

    private class CapturingSlotHolder {
        val listener = slot<OverlayPlayerListener>()
    }

    private val l1Mapping = TrackMapping(
        id = "track_l1",
        isrc = "ISRC1",
        explicitId = null,
        mirrorIndices = listOf(0, 1),
        file = "tracks/105355119",
        offsetMs = 200L,
        durationMs = 180_000L,
    )

    private val longTailMapping = TrackMapping(
        id = "track_tail",
        isrc = "ISRCTAIL",
        explicitId = null,
        mirrorIndices = listOf(0),
        file = "tracks/200001",
        offsetMs = 0L,
        durationMs = 200_000L,
    )

    private val l0WithL1FallbackMapping = TrackMapping(
        id = "track_l0",
        isrc = "ISRC0",
        explicitId = "explicit_l0",
        mirrorIndices = listOf(0),
        file = "tracks/300001",
        offsetMs = 100L,
        durationMs = 175_000L,
    )

    private val nextQueueMapping = TrackMapping(
        id = "track_next",
        isrc = "ISRCNEXT",
        explicitId = null,
        mirrorIndices = listOf(0),
        file = "tracks/400001",
        offsetMs = 0L,
        durationMs = 190_000L,
    )

    @BeforeEach
    fun setUp() {
        bridge = mockk(relaxed = true)
        player = mockk(relaxed = true)
        listenerSlot = CapturingSlotHolder()
        every { player.setListener(capture(listenerSlot.listener)) } returns Unit
        coEvery { player.getCurrentPositionMs() } returns 0L

        repository = ManifestRepository(
            cacheDir = tempDir.toFile(),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
            parser = ManifestParser(),
        )
        repository.updateIndex(
            ManifestIndex.fromManifest(
                OverlayManifest(
                    version = 1,
                    mirrors = listOf(
                        "https://mirror0.example/",
                        "https://mirror1.example/",
                    ),
                    tracks = listOf(l1Mapping, longTailMapping, l0WithL1FallbackMapping, nextQueueMapping),
                ),
            ),
        )
        cacheStatusProvider = mockk()
        every { cacheStatusProvider.isCachedLocally(any()) } returns false
        every { bridge.isExplicitTrackAvailable(any()) } returns false
        networkAvailable = true
        networkProvider = NetworkStatusProvider { networkAvailable }
        resolver = TrackResolver(repository, bridge, cacheStatusProvider)
    }

    private fun createController(
        scope: TestScope,
        eventListener: OverlayEventListener? = null,
    ): SyncController = SyncController(
        bridge = bridge,
        player = player,
        trackResolver = resolver,
        manifestRepository = repository,
        networkStatusProvider = networkProvider,
        scope = scope,
        eventListener = eventListener,
        clockMs = { scope.testScheduler.currentTime },
    )

    @Test
    fun `offline uncached track stays PassThrough without muting native audio`() = runTest {
        val controller = createController(this)
        networkAvailable = false

        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 1000L,
                durationMs = 180_000L,
                isLocalDevice = true,
            ),
        )

        assertEquals(OverlayState.PassThrough, controller.currentState)
        verify(exactly = 0) { bridge.setNativeMuted(true, any()) }
        verify(exactly = 0) { player.prepareAndPlay(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `L1 activation mutes native audio applies offset and uses two-tier drift control`() = runTest {
        val controller = createController(this)

        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 5000L,
                durationMs = 180_000L,
                isLocalDevice = true,
            ),
        )

        assertEquals(OverlayState.Active(l1Mapping), controller.currentState)
        verify(exactly = 1) { bridge.setNativeMuted(true, 0L) }
        verify(exactly = 1) {
            player.prepareAndPlay(
                spotifyId = "track_l1",
                candidateUrls = listOf(
                    "https://mirror0.example/tracks/105355119",
                    "https://mirror1.example/tracks/105355119",
                ),
                cacheKey = "uncensor:track_l1:tracks/105355119",
                startPositionMs = 5200L,
                playWhenReady = true,
            )
        }

        // Notify controller that ExoPlayer finished buffering and is ready for drift checks.
        coEvery { player.getCurrentPositionMs() } returns 5200L
        listenerSlot.listener.captured.onPlaybackReady("track_l1")
        runCurrent()

        // Drift <= 350ms -> neither seek nor speed adjustment.
        coEvery { player.getCurrentPositionMs() } returns 6150L
        every { bridge.getCurrentSnapshot() } returns PlayerSnapshot(
            trackId = "track_l1",
            isPlaying = true,
            positionMs = 6000L, // expected exo = 6200, diff = 50 <= 350
            durationMs = 180_000L,
            isLocalDevice = true,
            eventType = SnapshotEventType.POLL,
        )
        controller.start()
        advanceTimeBy(SyncController.POLL_INTERVAL_MS)
        runCurrent()
        verify(exactly = 0) { player.seekTo(any()) }
        verify(exactly = 0) { player.setPlaybackSpeed(any()) }

        // Medium drift (350..1800ms) -> smooth playback speed nudge without hard seekTo.
        coEvery { player.getCurrentPositionMs() } returns 6500L
        every { bridge.getCurrentSnapshot() } returns PlayerSnapshot(
            trackId = "track_l1",
            isPlaying = true,
            positionMs = 7000L, // expected exo = 7200, drift = +700
            durationMs = 180_000L,
            isLocalDevice = true,
            eventType = SnapshotEventType.POLL,
        )
        advanceTimeBy(SyncController.POLL_INTERVAL_MS)
        runCurrent()
        verify(exactly = 0) { player.seekTo(any()) }
        verify(exactly = 1) { player.setPlaybackSpeed(SyncController.SPEED_NUDGE_FAST) }

        // Drift converges <= 120ms -> restores normal 1.0x speed.
        coEvery { player.getCurrentPositionMs() } returns 7620L
        every { bridge.getCurrentSnapshot() } returns PlayerSnapshot(
            trackId = "track_l1",
            isPlaying = true,
            positionMs = 7500L, // expected exo = 7700, drift = +80 <= 120
            durationMs = 180_000L,
            isLocalDevice = true,
            eventType = SnapshotEventType.POLL,
        )
        advanceTimeBy(SyncController.POLL_INTERVAL_MS)
        runCurrent()
        verify(atLeast = 1) { player.setPlaybackSpeed(SyncController.SPEED_NORMAL) }

        // Large drift (> 1800ms) -> single hard seekTo + respects cooldown on next poll.
        coEvery { player.getCurrentPositionMs() } returns 5500L
        every { bridge.getCurrentSnapshot() } returns PlayerSnapshot(
            trackId = "track_l1",
            isPlaying = true,
            positionMs = 8000L, // expected exo = 8200, drift = +2700 > 1800
            durationMs = 180_000L,
            isLocalDevice = true,
            eventType = SnapshotEventType.POLL,
        )
        advanceTimeBy(SyncController.POLL_INTERVAL_MS)
        runCurrent()
        verify(exactly = 1) { player.seekTo(8200L) }

        // Still within 3000ms cooldown -> nudges speed instead of seeking immediately again.
        coEvery { player.getCurrentPositionMs() } returns 6000L
        every { bridge.getCurrentSnapshot() } returns PlayerSnapshot(
            trackId = "track_l1",
            isPlaying = true,
            positionMs = 8500L, // expected exo = 8700
            durationMs = 180_000L,
            isLocalDevice = true,
            eventType = SnapshotEventType.POLL,
        )
        advanceTimeBy(SyncController.POLL_INTERVAL_MS)
        runCurrent()
        verify(exactly = 1) { player.seekTo(any()) }
        verify(exactly = 2) { player.setPlaybackSpeed(SyncController.SPEED_NUDGE_FAST) }

        // Pause poll loop, advance past cooldown, verify hard seek triggers again.
        controller.stopAndWait()
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 8500L,
                durationMs = 180_000L,
                isLocalDevice = true,
            ),
        )
        coEvery { player.getCurrentPositionMs() } returns 8700L
        listenerSlot.listener.captured.onPlaybackReady("track_l1")
        runCurrent()

        // Explicit SEEK event -> seeks immediately even if diff <= 350ms.
        coEvery { player.getCurrentPositionMs() } returns 10_150L
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 10_000L, // expected exo = 10200, diff = 50
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.SEEK,
            ),
        )
        verify(exactly = 1) { player.seekTo(10_200L) }

        // Subsequent large drift > 1800ms after cooldown -> seeks again.
        advanceTimeBy(SyncController.DRIFT_SEEK_COOLDOWN_MS)
        coEvery { player.getCurrentPositionMs() } returns 10_000L
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 14_000L, // expected exo = 14200, drift = +4200 > 1800
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.POLL,
            ),
        )
        verify(exactly = 1) { player.seekTo(14_200L) }

        controller.stopAndWait()
    }

    @Test
    fun `PlayingTail triggers pauseNative ignores single echo keeps tail during POLL and skips on end`() = runTest {
        val controller = createController(this)

        // Start Active on track_tail (overlay 200s, spotify 180s).
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_tail",
                isPlaying = true,
                positionMs = 100_000L,
                durationMs = 180_000L,
                isLocalDevice = true,
            ),
        )
        assertEquals(OverlayState.Active(longTailMapping), controller.currentState)

        // Spotify reaches within 500ms of its end -> transition to PlayingTail & pauseNative().
        coEvery { player.getCurrentPositionMs() } returns 179_600L
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_tail",
                isPlaying = true,
                positionMs = 179_600L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.POLL,
            ),
        )
        assertEquals(OverlayState.PlayingTail(longTailMapping), controller.currentState)
        verify(exactly = 1) { bridge.pauseNative() }

        // Single expected isPlaying=false echo is ignored cleanly.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_tail",
                isPlaying = false,
                positionMs = 179_600L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.PLAY_PAUSE,
            ),
        )
        assertEquals(OverlayState.PlayingTail(longTailMapping), controller.currentState)

        // Subsequent POLL ticks with isPlaying=false stay in PlayingTail while tail plays.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_tail",
                isPlaying = false,
                positionMs = 179_600L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.POLL,
            ),
        )
        assertEquals(OverlayState.PlayingTail(longTailMapping), controller.currentState)
        verify(exactly = 0) { bridge.setNativeMuted(false, any()) }

        // ExoPlayer ends tail -> stop, unmute(180ms), PassThrough, skipToNext().
        listenerSlot.listener.captured.onPlaybackEnded("track_tail")
        runCurrent()

        assertEquals(OverlayState.PassThrough, controller.currentState)
        verify(exactly = 1) { player.stop() }
        verify(exactly = 1) { bridge.setNativeMuted(false, 180L) }
        verify(exactly = 1) { bridge.skipToNext() }
    }

    @Test
    fun `PlayingTail aborts cleanly on USER_PAUSE SEEK TRACK_CHANGE DEVICE_CHANGE and post-echo pause`() = runTest {
        suspend fun enterPlayingTail(controller: SyncController) {
            controller.handleSnapshot(
                PlayerSnapshot(
                    trackId = "track_tail",
                    isPlaying = true,
                    positionMs = 100_000L,
                    durationMs = 180_000L,
                    isLocalDevice = true,
                ),
            )
            coEvery { player.getCurrentPositionMs() } returns 179_700L
            controller.handleSnapshot(
                PlayerSnapshot(
                    trackId = "track_tail",
                    isPlaying = true,
                    positionMs = 179_700L,
                    durationMs = 180_000L,
                    isLocalDevice = true,
                ),
            )
            assertEquals(OverlayState.PlayingTail(longTailMapping), controller.currentState)
        }

        // 1. USER_PAUSE before echo aborts PlayingTail.
        val c1 = createController(this)
        enterPlayingTail(c1)
        c1.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_tail",
                isPlaying = false,
                positionMs = 179_700L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.USER_PAUSE,
            ),
        )
        assertEquals(OverlayState.PassThrough, c1.currentState)

        // 2. Post-echo PLAY_PAUSE(isPlaying=false) aborts PlayingTail.
        val c2 = createController(this)
        enterPlayingTail(c2)
        c2.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_tail",
                isPlaying = false,
                positionMs = 179_700L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.PLAY_PAUSE,
            ),
        ) // echo consumed
        assertEquals(OverlayState.PlayingTail(longTailMapping), c2.currentState)
        c2.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_tail",
                isPlaying = false,
                positionMs = 179_700L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.PLAY_PAUSE,
            ),
        ) // post-echo pause
        assertEquals(OverlayState.PassThrough, c2.currentState)

        // 3. SEEK aborts PlayingTail.
        val c3 = createController(this)
        enterPlayingTail(c3)
        c3.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_tail",
                isPlaying = false,
                positionMs = 50_000L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.SEEK,
            ),
        )
        assertEquals(OverlayState.PassThrough, c3.currentState)

        // 4. TRACK_CHANGE aborts PlayingTail.
        val c4 = createController(this)
        enterPlayingTail(c4)
        c4.handleSnapshot(
            PlayerSnapshot(
                trackId = "unmapped_next",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )
        assertEquals(OverlayState.PassThrough, c4.currentState)

        // 5. DEVICE_CHANGE (Connect) aborts PlayingTail.
        val c5 = createController(this)
        enterPlayingTail(c5)
        c5.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_tail",
                isPlaying = false,
                positionMs = 179_700L,
                durationMs = 180_000L,
                isLocalDevice = false,
                eventType = SnapshotEventType.DEVICE_CHANGE,
            ),
        )
        assertEquals(OverlayState.PassThrough, c5.currentState)

        verify(atLeast = 5) { player.stop() }
        verify(atLeast = 5) { bridge.setNativeMuted(false, 180L) }
    }

    @Test
    fun `shorter original ending in Active stops unmutes and skips to next`() = runTest {
        val controller = createController(this)
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 1000L,
                durationMs = 200_000L,
                isLocalDevice = true,
            ),
        )
        assertEquals(OverlayState.Active(l1Mapping), controller.currentState)

        listenerSlot.listener.captured.onPlaybackEnded("track_l1")
        runCurrent()

        assertEquals(OverlayState.PassThrough, controller.currentState)
        verify(exactly = 1) { player.stop() }
        verify(exactly = 1) { bridge.setNativeMuted(false, 180L) }
        verify(exactly = 1) { bridge.skipToNext() }
    }

    @Test
    fun `stream error stops unmutes and prevents retry loop for same track instance`() = runTest {
        val errors = mutableListOf<Throwable>()
        val eventListener = object : OverlayEventListener {
            override fun onError(spotifyId: String?, error: Throwable) {
                errors.add(error)
            }
        }
        val controller = createController(this, eventListener)

        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 1000L,
                durationMs = 180_000L,
                isLocalDevice = true,
            ),
        )
        assertEquals(OverlayState.Active(l1Mapping), controller.currentState)

        listenerSlot.listener.captured.onPlayerError("track_l1", IllegalStateException("stream failed"))
        runCurrent()

        assertEquals(OverlayState.PassThrough, controller.currentState)
        assertEquals(1, errors.size)
        verify(exactly = 1) { player.stop() }
        verify(exactly = 1) { bridge.setNativeMuted(false, 180L) }

        // Subsequent POLL ticks on same track instance MUST NOT retry prepareAndPlay.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 2000L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.POLL,
            ),
        )
        assertEquals(OverlayState.PassThrough, controller.currentState)
        verify(exactly = 1) { player.prepareAndPlay(any(), any(), any(), any(), any()) }

        // Switching to another track and back creates a new instance and allows resolution again.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "unmapped_track",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 100_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )
        assertEquals(OverlayState.Active(l1Mapping), controller.currentState)
        verify(exactly = 2) { player.prepareAndPlay(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `L0 bounce-back guard marks explicit failed when staying on or returning to source track`() = runTest {
        every { bridge.isExplicitTrackAvailable("explicit_l0") } returns true
        val c1 = createController(this)

        // Scenario A: Spotify stays on source track after L0 redirect -> markExplicitFailed & fallback to L1.
        c1.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l0",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 175_000L,
                isLocalDevice = true,
            ),
        )
        verify(exactly = 1) { bridge.playTrackUri("spotify:track:explicit_l0") }
        assertEquals(OverlayState.PassThrough, c1.currentState)

        c1.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l0",
                isPlaying = true,
                positionMs = 450L,
                durationMs = 175_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.POLL,
            ),
        )
        assertTrue(resolver.isExplicitFailed("explicit_l0"))
        assertEquals(OverlayState.Active(l0WithL1FallbackMapping), c1.currentState)
        verify(exactly = 1) { bridge.playTrackUri("spotify:track:explicit_l0") }

        // Scenario B: Spotify switches to explicit_l0 then bounces back to track_l0.
        resolver.clearFailedExplicits()
        val c2 = createController(this)
        c2.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l0",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 175_000L,
                isLocalDevice = true,
            ),
        )
        c2.handleSnapshot(
            PlayerSnapshot(
                trackId = "explicit_l0",
                isPlaying = true,
                positionMs = 200L,
                durationMs = 175_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )
        c2.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l0",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 175_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )
        assertTrue(resolver.isExplicitFailed("explicit_l0"))
        assertEquals(OverlayState.Active(l0WithL1FallbackMapping), c2.currentState)
        verify(exactly = 2) { bridge.playTrackUri("spotify:track:explicit_l0") }
    }

    @Test
    fun `queue prefetchNext is deduplicated per next track cache key`() = runTest {
        val controller = createController(this)

        repeat(3) { tick ->
            controller.handleSnapshot(
                PlayerSnapshot(
                    trackId = "unmapped_current",
                    nextTrackId = "track_next",
                    isPlaying = true,
                    positionMs = tick * 450L,
                    durationMs = 180_000L,
                    isLocalDevice = true,
                    eventType = SnapshotEventType.POLL,
                ),
            )
        }

        verify(exactly = 1) {
            player.prefetchNext(
                candidateUrls = listOf("https://mirror0.example/tracks/400001"),
                cacheKey = "uncensor:track_next:tracks/400001",
            )
        }

        // Changing nextTrackId to another mapped track triggers a new prefetch.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "unmapped_current",
                nextTrackId = "track_l1",
                isPlaying = true,
                positionMs = 2000L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.POLL,
            ),
        )

        verify(exactly = 1) {
            player.prefetchNext(
                candidateUrls = listOf(
                    "https://mirror0.example/tracks/105355119",
                    "https://mirror1.example/tracks/105355119",
                ),
                cacheKey = "uncensor:track_l1:tracks/105355119",
            )
        }
    }

    @Test
    fun `switch to Connect device stops active overlay and unmutes Spotify`() = runTest {
        val controller = createController(this)
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 1000L,
                durationMs = 180_000L,
                isLocalDevice = true,
            ),
        )
        assertEquals(OverlayState.Active(l1Mapping), controller.currentState)

        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 1500L,
                durationMs = 180_000L,
                isLocalDevice = false,
                eventType = SnapshotEventType.DEVICE_CHANGE,
            ),
        )
        assertEquals(OverlayState.PassThrough, controller.currentState)
        verify(exactly = 1) { player.stop() }
        verify(exactly = 1) { bridge.setNativeMuted(false, 180L) }
    }

    @Test
    fun `pause and resume in Active keeps native muted during pause and unmutes when leaving Active`() = runTest {
        val controller = createController(this)
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 10_000L,
                durationMs = 180_000L,
                isLocalDevice = true,
            ),
        )
        assertEquals(OverlayState.Active(l1Mapping), controller.currentState)

        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = false,
                positionMs = 12_000L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.USER_PAUSE,
            ),
        )
        assertEquals(OverlayState.Active(l1Mapping), controller.currentState)
        verify(exactly = 1) { player.pause() }
        verify(exactly = 0) { bridge.setNativeMuted(false, any()) }

        coEvery { player.getCurrentPositionMs() } returns 12_200L
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 12_000L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.PLAY_PAUSE,
            ),
        )
        verify(exactly = 1) { bridge.setNativeMuted(true, 0L) }
        verify(exactly = 1) { player.play() }

        // Leaving Active -> unmutes Spotify with 180ms fade.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "unmapped_track",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )
        assertEquals(OverlayState.PassThrough, controller.currentState)
        verify(exactly = 1) { bridge.setNativeMuted(false, 180L) }
    }

    @Test
    fun `L0 playTrackUri exception immediately marks explicit failed and activates L1`() = runTest {
        every { bridge.isExplicitTrackAvailable("explicit_l0") } returns true
        every { bridge.playTrackUri("spotify:track:explicit_l0") } throws IllegalStateException("uri failed")

        val controller = createController(this)
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l0",
                isPlaying = true,
                positionMs = 500L,
                durationMs = 175_000L,
                isLocalDevice = true,
            ),
        )

        assertTrue(resolver.isExplicitFailed("explicit_l0"))
        assertEquals(OverlayState.Active(l0WithL1FallbackMapping), controller.currentState)
        verify(exactly = 1) { player.prepareAndPlay(eq("track_l0"), any(), any(), eq(600L), true) }
    }

    @Test
    fun `L0 redirect to explicit twin sharing clean ISRC stays PassThrough and skips prefetch when queued`() = runTest {
        every { bridge.isExplicitTrackAvailable("explicit_l0") } returns true

        val controller = createController(this)

        // Play clean track -> redirects natively to explicit_l0.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l0",
                isrc = "ISRC0",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 175_000L,
                isLocalDevice = true,
            ),
        )
        verify(exactly = 1) { bridge.playTrackUri("spotify:track:explicit_l0") }

        // Spotify switches to explicit_l0 carrying the same ISRC as clean track_l0,
        // and queues another explicit twin sharing track_l0's ISRC.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "explicit_l0",
                isrc = "isrc0",
                nextTrackId = "explicit_l0",
                nextIsrc = "ISRC0",
                isPlaying = true,
                positionMs = 1000L,
                durationMs = 175_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )

        assertEquals(OverlayState.PassThrough, controller.currentState)
        verify(exactly = 0) { bridge.setNativeMuted(true, any()) }
        verify(exactly = 0) { player.prepareAndPlay(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { player.prefetchNext(any(), any()) }
    }

    @Test
    fun `metadata fallback activates L1 and prefetches next track without Spotify ID or ISRC match even when isExplicit is true`() = runTest {
        val ymCurrent = TrackMapping(
            id = "ym:888001",
            mirrorIndices = listOf(0),
            file = "tracks/888001",
            offsetMs = 150L,
            durationMs = 182_000L,
            needsOffsetReview = true,
            title = "Горгород",
            artists = listOf("Oxxxymiron"),
        )
        val ymNext = TrackMapping(
            id = "ym:888002",
            mirrorIndices = listOf(1),
            file = "tracks/888002",
            offsetMs = 0L,
            durationMs = 200_000L,
            needsOffsetReview = true,
            title = "С*кси Трек",
            artists = listOf("MORGENSHTERN"),
        )
        repository.updateIndex(
            ManifestIndex.fromManifest(
                OverlayManifest(
                    version = 1,
                    mirrors = listOf(
                        "https://mirror0.example/",
                        "https://mirror1.example/",
                    ),
                    tracks = listOf(ymCurrent, ymNext),
                ),
            ),
        )

        val controller = createController(this)
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "live_spotify_id_888",
                isrc = null,
                nextTrackId = "live_spotify_next_889",
                nextIsrc = null,
                isPlaying = true,
                positionMs = 2000L,
                durationMs = 182_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
                title = "Горгород (Explicit)",
                artists = listOf("Oxxxymiron"),
                nextTitle = "Секси Трек (feat. Гость)",
                nextArtists = listOf("MORGENSHTERN"),
                isExplicit = true,
            ),
        )

        assertEquals(OverlayState.Active(ymCurrent), controller.currentState)
        verify(exactly = 1) { bridge.setNativeMuted(true, 0L) }
        verify(exactly = 1) {
            player.prepareAndPlay(
                spotifyId = "live_spotify_id_888",
                candidateUrls = listOf("https://mirror0.example/tracks/888001"),
                cacheKey = "uncensor:ym:888001:tracks/888001",
                startPositionMs = 2150L,
                playWhenReady = true,
            )
        }
        verify(exactly = 1) {
            player.prefetchNext(
                candidateUrls = listOf("https://mirror1.example/tracks/888002"),
                cacheKey = "uncensor:ym:888002:tracks/888002",
            )
        }
    }

    @Test
    fun `buffering suppresses drift seek storm and performs single catch-up seek onPlaybackReady`() = runTest {
        val controller = createController(this)
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 180_000L,
                isLocalDevice = true,
            ),
        )

        // Player still buffering (isPlayerReady == false): multiple polls with large offset must NOT seek.
        coEvery { player.getCurrentPositionMs() } returns 0L
        for (pos in listOf(1000L, 2000L, 3000L, 4000L)) {
            advanceTimeBy(SyncController.POLL_INTERVAL_MS)
            controller.handleSnapshot(
                PlayerSnapshot(
                    trackId = "track_l1",
                    isPlaying = true,
                    positionMs = pos,
                    durationMs = 180_000L,
                    isLocalDevice = true,
                    eventType = SnapshotEventType.POLL,
                ),
            )
        }
        verify(exactly = 0) { player.seekTo(any()) }

        // Playback becomes ready -> performs single catch-up seek to latest Spotify pos + offset.
        every { bridge.getCurrentSnapshot() } returns PlayerSnapshot(
            trackId = "track_l1",
            isPlaying = true,
            positionMs = 4500L,
            durationMs = 180_000L,
            isLocalDevice = true,
            eventType = SnapshotEventType.POLL,
        )
        listenerSlot.listener.captured.onPlaybackReady("track_l1")
        runCurrent()
        verify(exactly = 1) { player.seekTo(4700L) }
    }

    @Test
    fun `TRACK_CHANGE between two L1 tracks keeps native muted without unmute flicker`() = runTest {
        val controller = createController(this)
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 5000L,
                durationMs = 180_000L,
                isLocalDevice = true,
            ),
        )
        assertEquals(OverlayState.Active(l1Mapping), controller.currentState)
        verify(exactly = 1) { bridge.setNativeMuted(true, 0L) }

        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_next",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 190_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )
        assertEquals(OverlayState.Active(nextQueueMapping), controller.currentState)
        verify(exactly = 0) { bridge.setNativeMuted(false, any()) }
        verify(exactly = 1) { player.stop() }
        verify(exactly = 1) {
            player.prepareAndPlay(
                spotifyId = "track_next",
                candidateUrls = listOf("https://mirror0.example/tracks/400001"),
                cacheKey = "uncensor:track_next:tracks/400001",
                startPositionMs = 0L,
                playWhenReady = true,
            )
        }
    }

    @Test
    fun `seek bursts are deduplicated and preMuteIfL1Track unmutes cleanly on PassThrough`() = runTest {
        val controller = createController(this)

        assertTrue(controller.preMuteIfL1Track("track_l1", isLocalDevice = true))
        verify(exactly = 1) { bridge.setNativeMuted(true, 0L) }

        // Switching to an unmapped track unmutes the pre-mute cleanly.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "unmapped_track",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )
        verify(exactly = 1) { bridge.setNativeMuted(false, 180L) }

        // Activate L1 and fire two nearly identical SEEK events within SEEK_DEDUP_WINDOW_MS.
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 0L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.TRACK_CHANGE,
            ),
        )
        advanceTimeBy(100L)
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 20_000L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.SEEK,
            ),
        )
        advanceTimeBy(100L)
        controller.handleSnapshot(
            PlayerSnapshot(
                trackId = "track_l1",
                isPlaying = true,
                positionMs = 20_100L,
                durationMs = 180_000L,
                isLocalDevice = true,
                eventType = SnapshotEventType.SEEK,
            ),
        )
        verify(exactly = 1) { player.seekTo(20_200L) }
        verify(exactly = 0) { player.seekTo(20_300L) }
    }
}
