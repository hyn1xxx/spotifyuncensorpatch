package dev.spotifyuncensor.overlay.resolver

import dev.spotifyuncensor.overlay.bridge.SpotifyControlBridge
import dev.spotifyuncensor.overlay.manifest.ManifestParser
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.model.ManifestIndex
import dev.spotifyuncensor.overlay.model.OverlayManifest
import dev.spotifyuncensor.overlay.model.PassThroughReason
import dev.spotifyuncensor.overlay.model.ResolveAction
import dev.spotifyuncensor.overlay.model.TrackContext
import dev.spotifyuncensor.overlay.model.TrackMapping
import dev.spotifyuncensor.overlay.player.CacheStatusProvider
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TrackResolverTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var repository: ManifestRepository
    private lateinit var bridge: SpotifyControlBridge
    private lateinit var cacheStatusProvider: CacheStatusProvider
    private lateinit var resolver: TrackResolver

    private val trackL0AndL1 = TrackMapping(
        id = "clean_1",
        isrc = "RUAB00000001",
        explicitId = "explicit_1",
        mirrorIndices = listOf(0, 1),
        file = "tracks/105355119",
        offsetMs = 140L,
        durationMs = 194200L,
        needsOffsetReview = false,
    )

    private val trackL1Only = TrackMapping(
        id = "clean_2",
        isrc = "RUAB00000002",
        explicitId = null,
        mirrorIndices = listOf(0),
        file = "tracks/200000002",
        offsetMs = -120L,
        durationMs = 210000L,
        needsOffsetReview = true,
    )

    private val trackSelfExplicit = TrackMapping(
        id = "self_id",
        isrc = null,
        explicitId = "self_id",
        mirrorIndices = listOf(0),
        file = "tracks/300000003",
        offsetMs = 0L,
        durationMs = 180000L,
        needsOffsetReview = false,
    )

    private val trackNoMirrors = TrackMapping(
        id = "no_mirror",
        isrc = null,
        explicitId = null,
        mirrorIndices = listOf(99),
        file = "tracks/400000004",
        offsetMs = 0L,
        durationMs = 150000L,
        needsOffsetReview = false,
    )

    @BeforeEach
    fun setUp() {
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
                        "https://mirror0.example/FkCensorData_01/main/",
                        "https://mirror1.example/FkCensorData_01@main/",
                    ),
                    tracks = listOf(trackL0AndL1, trackL1Only, trackSelfExplicit, trackNoMirrors),
                ),
            ),
        )
        bridge = mockk(relaxed = true)
        cacheStatusProvider = mockk()
        every { cacheStatusProvider.isCachedLocally(any()) } returns false
        resolver = TrackResolver(repository, bridge, cacheStatusProvider)
    }

    @Test
    fun `empty or unknown track returns PassThrough`() {
        assertEquals(
            ResolveAction.PassThrough(PassThroughReason.EMPTY_TRACK_ID),
            resolver.resolve(TrackContext(spotifyId = "  ")),
        )
        assertEquals(
            ResolveAction.PassThrough(PassThroughReason.NOT_IN_MANIFEST),
            resolver.resolve(TrackContext(spotifyId = "unmapped_id", isrc = "MISSING")),
        )
    }

    @Test
    fun `L0 RedirectNative succeeds when explicit available including on Spotify Connect`() {
        every { bridge.isExplicitTrackAvailable("explicit_1") } returns true

        val actionLocal = resolver.resolve(
            TrackContext(spotifyId = "clean_1", isLocalDevice = true, isNetworkAvailable = true),
        )
        val actionConnect = resolver.resolve(
            TrackContext(spotifyId = "clean_1", isLocalDevice = false, isNetworkAvailable = true),
        )

        assertEquals(ResolveAction.RedirectNative("explicit_1"), actionLocal)
        assertEquals(ResolveAction.RedirectNative("explicit_1"), actionConnect)
    }

    @Test
    fun `L0 falls back to L1 when explicit unavailable or marked failed and clear restores L0`() {
        every { bridge.isExplicitTrackAvailable("explicit_1") } returns false

        val fallbackAction = resolver.resolve(
            TrackContext(spotifyId = "clean_1", isLocalDevice = true, isNetworkAvailable = true),
        )
        assertEquals(
            ResolveAction.StreamOverlay(
                spotifyId = "clean_1",
                candidateUrls = listOf(
                    "https://mirror0.example/FkCensorData_01/main/tracks/105355119",
                    "https://mirror1.example/FkCensorData_01@main/tracks/105355119",
                ),
                cacheKey = "uncensor:clean_1:tracks/105355119",
                offsetMs = 140L,
                originalDurationMs = 194200L,
            ),
            fallbackAction,
        )

        // Now explicit becomes available, but markExplicitFailed blocks L0 until cleared.
        every { bridge.isExplicitTrackAvailable("explicit_1") } returns true
        resolver.markExplicitFailed("explicit_1")
        assertTrue(resolver.isExplicitFailed("explicit_1"))
        assertTrue(
            resolver.resolve(TrackContext(spotifyId = "clean_1")) is ResolveAction.StreamOverlay,
        )

        resolver.clearFailedExplicits()
        assertFalse(resolver.isExplicitFailed("explicit_1"))
        assertEquals(
            ResolveAction.RedirectNative("explicit_1"),
            resolver.resolve(TrackContext(spotifyId = "clean_1")),
        )
    }

    @Test
    fun `L0 self-redirect guard prevents redirecting track to itself`() {
        every { bridge.isExplicitTrackAvailable("self_id") } returns true

        val action = resolver.resolve(TrackContext(spotifyId = "self_id", isLocalDevice = true))
        assertTrue(action is ResolveAction.StreamOverlay)
    }

    @Test
    fun `L1 requires local device and non-empty candidate URLs`() {
        every { bridge.isExplicitTrackAvailable(any()) } returns false

        assertEquals(
            ResolveAction.PassThrough(PassThroughReason.NON_LOCAL_DEVICE),
            resolver.resolve(TrackContext(spotifyId = "clean_2", isLocalDevice = false)),
        )
        assertEquals(
            ResolveAction.PassThrough(PassThroughReason.NO_CANDIDATE_URLS),
            resolver.resolve(TrackContext(spotifyId = "no_mirror", isLocalDevice = true)),
        )
    }

    @Test
    fun `offline check rejects uncached L1 and permits cached L1`() {
        val cacheKey = "uncensor:clean_2:tracks/200000002"
        every { cacheStatusProvider.isCachedLocally(cacheKey) } returns false

        assertEquals(
            ResolveAction.PassThrough(PassThroughReason.OFFLINE_UNCACHED),
            resolver.resolve(
                TrackContext(spotifyId = "clean_2", isLocalDevice = true, isNetworkAvailable = false),
            ),
        )

        every { cacheStatusProvider.isCachedLocally(cacheKey) } returns true
        val offlineCached = resolver.resolve(
            TrackContext(spotifyId = "clean_2", isLocalDevice = true, isNetworkAvailable = false),
        )
        assertEquals(
            ResolveAction.StreamOverlay(
                spotifyId = "clean_2",
                candidateUrls = listOf("https://mirror0.example/FkCensorData_01/main/tracks/200000002"),
                cacheKey = cacheKey,
                offsetMs = -120L,
                originalDurationMs = 210000L,
            ),
            offlineCached,
        )
    }

    @Test
    fun `relinked track matched via case-insensitive ISRC uses manifest id in cacheKey`() {
        val action = resolver.resolve(
            TrackContext(
                spotifyId = "relinked_spotify_id",
                isrc = "ruab00000002",
                isLocalDevice = true,
                isNetworkAvailable = true,
            ),
        )
        assertEquals(
            ResolveAction.StreamOverlay(
                spotifyId = "relinked_spotify_id",
                candidateUrls = listOf("https://mirror0.example/FkCensorData_01/main/tracks/200000002"),
                cacheKey = "uncensor:clean_2:tracks/200000002",
                offsetMs = -120L,
                originalDurationMs = 210000L,
            ),
            action,
        )
    }

    @Test
    fun `concurrent markExplicitFailed and resolve calls are thread safe`() {
        every { bridge.isExplicitTrackAvailable("explicit_1") } returns true
        val workers = 8
        val pool = Executors.newFixedThreadPool(workers)
        val latch = CountDownLatch(workers)
        val errors = mutableListOf<Throwable>()

        try {
            repeat(workers) { idx ->
                pool.submit {
                    try {
                        repeat(100) { iter ->
                            if ((idx + iter) % 3 == 0) {
                                resolver.markExplicitFailed("explicit_1")
                            } else if ((idx + iter) % 11 == 0) {
                                resolver.clearFailedExplicits()
                            }
                            val result = resolver.resolve(TrackContext(spotifyId = "clean_1"))
                            assertTrue(
                                result is ResolveAction.RedirectNative ||
                                    result is ResolveAction.StreamOverlay,
                            )
                        }
                    } catch (t: Throwable) {
                        synchronized(errors) { errors.add(t) }
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertTrue(errors.isEmpty(), "Unexpected concurrency errors: $errors")
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `playing explicit twin sharing clean ISRC returns PassThrough ALREADY_EXPLICIT instead of L1`() {
        every { bridge.isExplicitTrackAvailable("explicit_1") } returns true

        val action = resolver.resolve(
            TrackContext(
                spotifyId = "explicit_1",
                isrc = "ruab00000001",
                isLocalDevice = true,
                isNetworkAvailable = true,
            ),
        )

        assertEquals(ResolveAction.PassThrough(PassThroughReason.ALREADY_EXPLICIT), action)
    }

    @Test
    fun `metadata fallback resolves ym tracks with yo, credits, asterisks, and multi-artist credits`() {
        val ymTrackYo = TrackMapping(
            id = "ym:501",
            mirrorIndices = listOf(0),
            file = "tracks/501",
            durationMs = 185_000L,
            title = "Ёжик в тумане (feat. Пётр)",
            artists = listOf("MiyaGi", "Эндшпиль"),
        )
        val ymTrackStarred = TrackMapping(
            id = "ym:502",
            mirrorIndices = listOf(0),
            file = "tracks/502",
            durationMs = 190_000L,
            title = "С\\*кси Брюнетка",
            artists = listOf("Тимати"),
        )
        val ymTrackRemix = TrackMapping(
            id = "ym:503",
            mirrorIndices = listOf(0),
            file = "tracks/503",
            durationMs = 210_000L,
            title = "Ночной клуб (Remix)",
            artists = listOf("Фараон"),
        )
        val ymTrackOriginal = TrackMapping(
            id = "ym:504",
            mirrorIndices = listOf(0),
            file = "tracks/504",
            durationMs = 200_000L,
            title = "Ночной клуб",
            artists = listOf("Фараон"),
        )
        val spPreferred = TrackMapping(
            id = "sp_real_505",
            mirrorIndices = listOf(1),
            file = "tracks/505",
            durationMs = 175_000L,
            title = "Дубликат",
            artists = listOf("Oxxxymiron"),
        )
        val ymDuplicate = TrackMapping(
            id = "ym:505",
            mirrorIndices = listOf(0),
            file = "tracks/505_ym",
            durationMs = 175_000L,
            title = "Дубликат",
            artists = listOf("Oxxxymiron"),
        )

        repository.updateIndex(
            ManifestIndex.fromManifest(
                OverlayManifest(
                    version = 1,
                    mirrors = listOf(
                        "https://mirror0.example/FkCensorData_01/main/",
                        "https://mirror1.example/FkCensorData_01@main/",
                    ),
                    tracks = listOf(
                        ymTrackYo,
                        ymTrackStarred,
                        ymTrackRemix,
                        ymTrackOriginal,
                        ymDuplicate,
                        spPreferred,
                    ),
                ),
            ),
        )

        // 1. Yo -> e normalization, (feat. ...) stripped, MiyaGi & Эндшпиль single-string split
        val yoAction = resolver.resolve(
            TrackContext(
                spotifyId = "spotify_real_501",
                isrc = null,
                isLocalDevice = true,
                isNetworkAvailable = true,
                title = "Ежик в тумане - Explicit",
                artists = listOf("MiyaGi & Эндшпиль"),
                durationMs = 187_000L,
            ),
        )
        assertEquals(
            ResolveAction.StreamOverlay(
                spotifyId = "spotify_real_501",
                candidateUrls = listOf("https://mirror0.example/FkCensorData_01/main/tracks/501"),
                cacheKey = "uncensor:ym:501:tracks/501",
                offsetMs = 0L,
                originalDurationMs = 185_000L,
            ),
            yoAction,
        )

        // 2. Censored asterisk wildcard in manifest matched against uncensored Spotify title
        val starAction = resolver.resolve(
            TrackContext(
                spotifyId = "spotify_real_502",
                title = "Секси Брюнетка",
                artists = listOf("Тимати"),
                durationMs = 191_000L,
            ),
        )
        assertTrue(starAction is ResolveAction.StreamOverlay)
        assertEquals("uncensor:ym:502:tracks/502", (starAction as ResolveAction.StreamOverlay).cacheKey)

        // 3. Variant tag protection (Remix vs Original)
        val remixAction = resolver.resolve(
            TrackContext(
                spotifyId = "spotify_real_503",
                title = "Ночной клуб - Remix",
                artists = listOf("Фараон"),
                durationMs = 210_000L,
            ),
        )
        assertEquals("uncensor:ym:503:tracks/503", (remixAction as ResolveAction.StreamOverlay).cacheKey)

        val slowedMismatch = resolver.resolve(
            TrackContext(
                spotifyId = "spotify_real_504_slow",
                title = "Ночной клуб (Slowed + Reverb)",
                artists = listOf("Фараон"),
                durationMs = 200_000L,
            ),
        )
        assertEquals(ResolveAction.PassThrough(PassThroughReason.NOT_IN_MANIFEST), slowedMismatch)

        // 4. Reject wrong artist and excessive duration delta (>30s)
        val wrongArtist = resolver.resolve(
            TrackContext(
                spotifyId = "spotify_wrong_artist",
                title = "Ночной клуб",
                artists = listOf("Другой Артист"),
                durationMs = 200_000L,
            ),
        )
        assertEquals(ResolveAction.PassThrough(PassThroughReason.NOT_IN_MANIFEST), wrongArtist)

        val badDuration = resolver.resolve(
            TrackContext(
                spotifyId = "spotify_bad_dur",
                title = "Ночной клуб",
                artists = listOf("Фараон"),
                durationMs = 260_000L,
            ),
        )
        assertEquals(ResolveAction.PassThrough(PassThroughReason.NOT_IN_MANIFEST), badDuration)

        // 5. Real Spotify-ID entry outranks ym: entry when both match metadata
        val preferredAction = resolver.resolve(
            TrackContext(
                spotifyId = "spotify_unlisted_505",
                title = "Дубликат",
                artists = listOf("Oxxxymiron"),
                durationMs = 175_000L,
            ),
        )
        assertEquals("uncensor:sp_real_505:tracks/505", (preferredAction as ResolveAction.StreamOverlay).cacheKey)
    }
}
