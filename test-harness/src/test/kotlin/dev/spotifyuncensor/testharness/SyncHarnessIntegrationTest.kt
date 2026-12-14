package dev.spotifyuncensor.testharness

import dev.spotifyuncensor.overlay.manifest.ManifestParser
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.model.OverlayState
import dev.spotifyuncensor.overlay.model.PassThroughReason
import dev.spotifyuncensor.overlay.model.ResolveAction
import dev.spotifyuncensor.overlay.player.CacheStatusProvider
import dev.spotifyuncensor.overlay.resolver.TrackResolver
import dev.spotifyuncensor.overlay.sync.SyncController
import dev.spotifyuncensor.testharness.bridge.DemoCatalog
import dev.spotifyuncensor.testharness.bridge.MockSpotifyControlBridge
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Path

@OptIn(ExperimentalCoroutinesApi::class)
class SyncHarnessIntegrationTest {

    @TempDir
    lateinit var tempDir: Path

    private data class HarnessFixture(
        val bridge: MockSpotifyControlBridge,
        val player: VirtualOverlayAudioPlayer,
        val repository: ManifestRepository,
        val resolver: TrackResolver,
        val controller: SyncController,
        var cachedKeys: MutableSet<String>,
    )

    private fun TestScope.createFixture(): HarnessFixture {
        val tracks = DemoCatalog.defaultTracks()
        val clock = { testScheduler.currentTime }
        val bridge = MockSpotifyControlBridge(
            tracks = tracks,
            clockMs = clock,
            bounceDelayMs = 300L,
        )
        val player = VirtualOverlayAudioPlayer(
            durationByTrackId = tracks.associate { it.id to it.originalDurationMs },
            clockMs = clock,
            timerScope = backgroundScope,
        )
        val repository = ManifestRepository(
            cacheDir = tempDir.toFile(),
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
            parser = ManifestParser(),
            eventListener = bridge,
        )
        DemoCatalog.loadIntoRepository(
            repository = repository,
            jsonText = DemoCatalog.defaultManifestJson(),
            eventListener = bridge,
        )
        val cachedKeys = mutableSetOf<String>()
        val cacheStatusProvider = CacheStatusProvider { key -> cachedKeys.contains(key) }
        val resolver = TrackResolver(
            manifestRepository = repository,
            bridge = bridge,
            cacheStatusProvider = cacheStatusProvider,
        )
        val controller = SyncController(
            bridge = bridge,
            player = player,
            trackResolver = resolver,
            manifestRepository = repository,
            networkStatusProvider = bridge,
            scope = this,
            eventListener = bridge,
            clockMs = clock,
        )
        bridge.setSnapshotListener { snapshot ->
            controller.onBridgeEvent(snapshot)
        }
        return HarnessFixture(
            bridge = bridge,
            player = player,
            repository = repository,
            resolver = resolver,
            controller = controller,
            cachedKeys = cachedKeys,
        )
    }

    @Test
    fun `demo manifest json loads via ManifestRepository disk cache and exposes all catalog scenarios`() {
        val cacheDir = File(tempDir.toFile(), "disk_cache").apply { mkdirs() }
        File(cacheDir, "overlay_manifest.cache").writeText(DemoCatalog.defaultManifestJson(), Charsets.UTF_8)

        val repository = ManifestRepository(
            cacheDir = cacheDir,
            manifestUrl = "https://example.invalid/manifest.json",
            httpClient = OkHttpClient(),
            parser = ManifestParser(),
        )

        val index = repository.currentIndex
        assertEquals(5, index.tracks.size)
        assertEquals(2, index.mirrors.size)
        assertEquals(DemoCatalog.TRACK_L0_VALID_EXPLICIT, index.findMapping(DemoCatalog.TRACK_L0_VALID, null)?.explicitId)
        assertEquals(1250L, index.findMapping(DemoCatalog.TRACK_L1_OFFSET, null)?.offsetMs)
        assertEquals(null, index.findMapping(DemoCatalog.TRACK_UNMAPPED, null))
    }

    @Test
    fun `L0 valid track redirects natively to explicit twin without muting or starting overlay`() = runTest {
        val f = createFixture()

        f.bridge.selectTrack(DemoCatalog.TRACK_L0_VALID, play = true)
        runCurrent()

        assertEquals(listOf("spotify:track:${DemoCatalog.TRACK_L0_VALID_EXPLICIT}"), f.bridge.playTrackUriHistory)
        assertEquals(DemoCatalog.TRACK_L0_VALID_EXPLICIT, f.bridge.getCurrentSnapshot()?.trackId)
        assertEquals(OverlayState.PassThrough, f.controller.currentState)
        assertFalse(f.bridge.isNativeMuted)
        assertTrue(f.player.prepareCalls.isEmpty())
    }

    @Test
    fun `L0 broken track bounces back marks explicit failed and falls back to L1 with loop guard`() = runTest {
        val f = createFixture()
        f.controller.start()

        f.bridge.selectTrack(DemoCatalog.TRACK_L0_BROKEN, play = true)
        runCurrent()

        // Briefly switched to explicit twin, still PassThrough awaiting bounce/stability.
        assertEquals(listOf("spotify:track:${DemoCatalog.TRACK_L0_BROKEN_EXPLICIT}"), f.bridge.playTrackUriHistory)
        assertEquals(OverlayState.PassThrough, f.controller.currentState)

        // Advance past bounceDelayMs + poll interval -> bridge bounces back -> L1 activates.
        advanceTimeBy(SyncController.POLL_INTERVAL_MS)
        runCurrent()

        assertTrue(f.resolver.isExplicitFailed(DemoCatalog.TRACK_L0_BROKEN_EXPLICIT))
        assertTrue(f.controller.currentState is OverlayState.Active)
        assertEquals(DemoCatalog.TRACK_L0_BROKEN, (f.controller.currentState as OverlayState.Active).mapping.id)
        assertTrue(f.bridge.isNativeMuted)
        assertEquals(0L, f.bridge.lastFadeMs)
        assertEquals(1, f.player.prepareCalls.size)

        // Subsequent polls must NOT re-attempt L0 redirect (loop guard).
        advanceTimeBy(SyncController.POLL_INTERVAL_MS * 3)
        runCurrent()
        assertEquals(1, f.bridge.playTrackUriHistory.size)

        f.controller.stopAndWait()
    }

    @Test
    fun `Simulate L0 Fail forces L1 fallback on L0 valid track and recovers when disabled`() = runTest {
        val f = createFixture()

        f.bridge.setSimulateL0Fail(true)
        f.bridge.selectTrack(DemoCatalog.TRACK_L0_VALID, play = true)
        runCurrent()

        assertTrue(f.bridge.playTrackUriHistory.isEmpty())
        assertTrue(f.controller.currentState is OverlayState.Active)
        assertTrue(f.bridge.isNativeMuted)

        // Re-enable L0 availability and switch away & back to re-test L0 redirect.
        f.bridge.setSimulateL0Fail(false)
        f.bridge.selectTrack(DemoCatalog.TRACK_UNMAPPED, play = true)
        runCurrent()
        assertEquals(OverlayState.PassThrough, f.controller.currentState)
        assertFalse(f.bridge.isNativeMuted)
        assertEquals(180L, f.bridge.lastFadeMs)

        f.bridge.selectTrack(DemoCatalog.TRACK_L0_VALID, play = true)
        runCurrent()
        assertEquals(listOf("spotify:track:${DemoCatalog.TRACK_L0_VALID_EXPLICIT}"), f.bridge.playTrackUriHistory)
        assertEquals(OverlayState.PassThrough, f.controller.currentState)
    }

    @Test
    fun `switching to Connect stops active overlay unmutes with 180ms fade and passes through remote tracks`() = runTest {
        val f = createFixture()

        f.bridge.selectTrack(DemoCatalog.TRACK_L1_LONG, play = true)
        runCurrent()
        assertTrue(f.controller.currentState is OverlayState.Active)
        assertTrue(f.bridge.isNativeMuted)

        // Switch to Spotify Connect while playing L1 track.
        f.bridge.setLocalDevice(false)
        runCurrent()

        assertEquals(OverlayState.PassThrough, f.controller.currentState)
        assertFalse(f.bridge.isNativeMuted)
        assertEquals(180L, f.bridge.lastFadeMs)
        assertTrue(f.player.stopCount >= 1)

        // Switching tracks while on Connect stays PassThrough(NON_LOCAL_DEVICE).
        f.bridge.selectTrack(DemoCatalog.TRACK_L1_OFFSET, play = true)
        runCurrent()
        assertEquals(OverlayState.PassThrough, f.controller.currentState)
        assertFalse(f.bridge.isNativeMuted)
        assertEquals(
            ResolveAction.PassThrough(PassThroughReason.NON_LOCAL_DEVICE),
            f.bridge.lastResolvedAction,
        )
    }

    @Test
    fun `offline drop prevents uncached L1 mute while allowing cached L1 playback`() = runTest {
        val f = createFixture()

        f.bridge.setNetworkAvailable(false)
        f.bridge.selectTrack(DemoCatalog.TRACK_L1_LONG, play = true)
        runCurrent()

        assertEquals(OverlayState.PassThrough, f.controller.currentState)
        assertFalse(f.bridge.isNativeMuted)
        assertEquals(
            ResolveAction.PassThrough(PassThroughReason.OFFLINE_UNCACHED),
            f.bridge.lastResolvedAction,
        )

        // Mark track_l1_offset as completely cached locally -> activates even while offline.
        val offsetMapping = f.repository.findMapping(DemoCatalog.TRACK_L1_OFFSET, null)!!
        f.cachedKeys.add(offsetMapping.cacheKey())
        f.bridge.selectTrack(DemoCatalog.TRACK_L1_OFFSET, play = true)
        runCurrent()

        assertEquals(OverlayState.Active(offsetMapping), f.controller.currentState)
        assertTrue(f.bridge.isNativeMuted)
    }

    @Test
    fun `L1 long original enters PlayingTail pauses native ignores echo and skips on tail end`() = runTest {
        val f = createFixture()
        f.controller.start()

        f.bridge.selectTrack(DemoCatalog.TRACK_L1_LONG, play = true)
        runCurrent()
        assertTrue(f.controller.currentState is OverlayState.Active)

        // Jump near end (180_000 - 2000 = 178_000 ms).
        f.bridge.jumpNearEnd()
        runCurrent()
        assertEquals(178_000L, f.player.currentPositionSnapshotMs())

        // Advance 1800ms -> Spotify hits 179_800ms (>= 179_500ms) -> PlayingTail + pauseNative().
        advanceTimeBy(1_800L)
        runCurrent()

        assertTrue(f.controller.currentState is OverlayState.PlayingTail)
        assertEquals(1, f.bridge.pauseNativeCount)
        assertFalse(f.bridge.getCurrentSnapshot()!!.isPlaying)
        assertTrue(f.bridge.isNativeMuted)

        // Further POLL ticks keep PlayingTail while tail plays out.
        advanceTimeBy(SyncController.POLL_INTERVAL_MS * 2)
        runCurrent()
        assertTrue(f.controller.currentState is OverlayState.PlayingTail)
        assertTrue(f.bridge.isNativeMuted)

        // Advance remaining tail so VirtualOverlayAudioPlayer reaches 185_000ms -> onPlaybackEnded -> skipToNext().
        advanceTimeBy(6_000L)
        runCurrent()

        assertEquals(1, f.bridge.skipToNextCount)
        assertEquals(
            listOf(true to 0L, false to 180L, true to 0L),
            f.bridge.muteHistory.map { it.muted to it.fadeMs },
        )
        // skipToNext advanced to Track 4 (TRACK_L1_SHORT) and activated it.
        assertEquals(DemoCatalog.TRACK_L1_SHORT, f.bridge.getCurrentSnapshot()?.trackId)

        f.controller.stopAndWait()
    }

    @Test
    fun `user pause and manual seek cleanly abort PlayingTail and unmute native with 180ms fade`() = runTest {
        // Subcase 1: USER_PAUSE aborts PlayingTail
        val f1 = createFixture()
        f1.bridge.selectTrack(DemoCatalog.TRACK_L1_LONG, play = true, positionMs = 179_600L)
        runCurrent()
        assertTrue(f1.controller.currentState is OverlayState.Active)
        f1.controller.pollOnce()
        runCurrent()
        assertTrue(f1.controller.currentState is OverlayState.PlayingTail)

        f1.bridge.userPause()
        runCurrent()
        assertEquals(OverlayState.PassThrough, f1.controller.currentState)
        assertFalse(f1.bridge.isNativeMuted)
        assertEquals(180L, f1.bridge.lastFadeMs)

        // Subcase 2: SEEK aborts PlayingTail
        val f2 = createFixture()
        f2.bridge.selectTrack(DemoCatalog.TRACK_L1_LONG, play = true, positionMs = 179_600L)
        runCurrent()
        assertTrue(f2.controller.currentState is OverlayState.Active)
        f2.controller.pollOnce()
        runCurrent()
        assertTrue(f2.controller.currentState is OverlayState.PlayingTail)

        f2.bridge.seekTo(90_000L)
        runCurrent()
        assertEquals(OverlayState.PassThrough, f2.controller.currentState)
        assertFalse(f2.bridge.isNativeMuted)
        assertEquals(180L, f2.bridge.lastFadeMs)
    }

    @Test
    fun `L1 short original ending early triggers skipToNext and unmutes native before Spotify track end`() = runTest {
        val f = createFixture()
        f.controller.start()

        f.bridge.selectTrack(DemoCatalog.TRACK_L1_SHORT, play = true, positionMs = 183_000L)
        runCurrent()
        assertTrue(f.controller.currentState is OverlayState.Active)
        assertTrue(f.bridge.isNativeMuted)

        // Advance 2500ms: overlay reaches 185_500ms >= 185_000ms while Spotify is only at 185_500 < 190_000ms.
        advanceTimeBy(2_500L)
        runCurrent()

        assertEquals(1, f.bridge.skipToNextCount)
        assertEquals(
            listOf(true to 0L, false to 180L, true to 0L),
            f.bridge.muteHistory.map { it.muted to it.fadeMs },
        )
        assertEquals(DemoCatalog.TRACK_L1_OFFSET, f.bridge.getCurrentSnapshot()?.trackId)

        f.controller.stopAndWait()
    }

    @Test
    fun `L1 non-zero offsetMs applies start offset nudges medium drift and hard-seeks large drift and manual seek`() = runTest {
        val f = createFixture()
        f.controller.start()

        f.bridge.selectTrack(DemoCatalog.TRACK_L1_OFFSET, play = true, positionMs = 2_000L)
        runCurrent()

        assertTrue(f.controller.currentState is OverlayState.Active)
        assertEquals(3_250L, f.player.prepareCalls.single().startPositionMs)

        // Inject -500ms drift -> smooth speed nudge (1.03f) without hard seek.
        f.player.injectDrift(-500L)
        advanceTimeBy(SyncController.POLL_INTERVAL_MS)
        runCurrent()
        assertTrue(f.player.seekHistory.isEmpty())
        assertEquals(SyncController.SPEED_NUDGE_FAST, f.player.currentPlaybackSpeed)

        // Inject -2500ms drift (> 1800ms) -> hard seek back to expected position & reset speed to 1.0f.
        f.player.injectDrift(-2_500L)
        advanceTimeBy(SyncController.POLL_INTERVAL_MS)
        runCurrent()

        val expectedAfterPoll = f.bridge.getCurrentSnapshot()!!.positionMs + 1_250L
        assertEquals(expectedAfterPoll, f.player.currentPositionSnapshotMs())
        assertEquals(SyncController.SPEED_NORMAL, f.player.currentPlaybackSpeed)

        // Manual seek to 50_000ms -> overlay player immediately seeks to 51_250ms.
        f.bridge.seekTo(50_000L)
        runCurrent()
        assertEquals(51_250L, f.player.seekHistory.last())

        f.controller.stopAndWait()
    }

    @Test
    fun `unmapped track stays PassThrough and stream error unmutes without retry loop`() = runTest {
        val f = createFixture()

        f.bridge.selectTrack(DemoCatalog.TRACK_UNMAPPED, play = true)
        runCurrent()
        assertEquals(OverlayState.PassThrough, f.controller.currentState)
        assertFalse(f.bridge.isNativeMuted)
        assertEquals(
            ResolveAction.PassThrough(PassThroughReason.NOT_IN_MANIFEST),
            f.bridge.lastResolvedAction,
        )

        // Activate an L1 track then simulate stream error.
        f.bridge.selectTrack(DemoCatalog.TRACK_L1_LONG, play = true)
        runCurrent()
        assertTrue(f.controller.currentState is OverlayState.Active)
        assertEquals(1, f.player.prepareCalls.size)

        f.player.simulateError(IOException("Injected stream error"))
        runCurrent()

        assertEquals(OverlayState.PassThrough, f.controller.currentState)
        assertFalse(f.bridge.isNativeMuted)
        assertEquals(180L, f.bridge.lastFadeMs)
        assertTrue(f.bridge.logEntries.value.any { it.category == "ERROR" })

        // Subsequent polls on the same failed track instance must not retry overlay.
        f.controller.pollOnce()
        assertEquals(OverlayState.PassThrough, f.controller.currentState)
        assertEquals(1, f.player.prepareCalls.size)
    }
}
