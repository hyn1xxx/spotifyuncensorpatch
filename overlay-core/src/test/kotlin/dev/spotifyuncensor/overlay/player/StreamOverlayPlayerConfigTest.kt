package dev.spotifyuncensor.overlay.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.DefaultContentMetadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class StreamOverlayPlayerConfigTest {

    private class FakeLooperExecutor : LooperExecutor {
        data class DelayedTask(val runnable: Runnable, val delayMs: Long)

        val delayedTasks = mutableListOf<DelayedTask>()
        var postedCount = 0

        override fun isCurrentThread(): Boolean = false

        override fun post(action: Runnable): Boolean {
            postedCount++
            action.run()
            return true
        }

        override fun postDelayed(action: Runnable, delayMs: Long): Boolean {
            delayedTasks.add(DelayedTask(action, delayMs))
            return true
        }

        override fun removeCallbacks(action: Runnable) {
            delayedTasks.removeAll { it.runnable === action }
        }

        fun fireNextDelayed() {
            val next = delayedTasks.removeAt(0)
            next.runnable.run()
        }
    }

    @BeforeEach
    fun setUp() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers {
            val url = firstArg<String>()
            mockk<Uri>(relaxed = true) {
                every { this@mockk.toString() } returns url
            }
        }
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Uri::class)
    }

    @Test
    fun `OkHttpClient enforces timeout and retry hygiene`() {
        val client = StreamOverlayPlayer.createOkHttpClient()
        assertEquals(2200, client.connectTimeoutMillis)
        assertEquals(5000, client.readTimeoutMillis)
        assertFalse(client.retryOnConnectionFailure)
    }

    @Test
    fun `AudioAttributes LoadControl Extractors and CacheManager constants match spec`() {
        val attrs = StreamOverlayPlayer.createAudioAttributes()
        assertEquals(C.USAGE_MEDIA, attrs.usage)
        assertEquals(C.AUDIO_CONTENT_TYPE_MUSIC, attrs.contentType)
        assertEquals(4000L, StreamOverlayPlayer.DEFAULT_BUFFERING_TIMEOUT_MS)
        assertEquals(400, StreamOverlayPlayer.LOAD_BUFFER_FOR_PLAYBACK_MS)
        assertEquals(1_000, StreamOverlayPlayer.LOAD_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
        assertEquals(15_000, StreamOverlayPlayer.LOAD_MIN_BUFFER_MS)
        assertEquals(50_000, StreamOverlayPlayer.LOAD_MAX_BUFFER_MS)
        assertNotNull(StreamOverlayPlayer.createLoadControl())
        assertNotNull(StreamOverlayPlayer.createExtractorsFactory())
        assertEquals(100L * 1024L * 1024L, OverlayCacheManager.MAX_CACHE_BYTES)
        assertEquals("overlay_stream_cache", OverlayCacheManager.CACHE_DIR_NAME)
        assertEquals(384L * 1024L, StreamOverlayPlayer.PREFETCH_BYTES)
    }

    @Test
    fun `isCacheEntryComplete validates positive length and full span coverage`() {
        val cache = mockk<Cache>()
        val emptyMeta = mockk<ContentMetadata>()
        val validMeta = mockk<ContentMetadata>()
        every { emptyMeta.get(ContentMetadata.KEY_CONTENT_LENGTH, C.LENGTH_UNSET.toLong()) } returns C.LENGTH_UNSET.toLong()
        every { validMeta.get(ContentMetadata.KEY_CONTENT_LENGTH, C.LENGTH_UNSET.toLong()) } returns 500_000L

        every { cache.getContentMetadata("missing") } returns emptyMeta
        assertFalse(OverlayCacheManager.isCacheEntryComplete(cache, ""))
        assertFalse(OverlayCacheManager.isCacheEntryComplete(cache, "missing"))

        every { cache.getContentMetadata("partial") } returns validMeta
        every { cache.isCached("partial", 0L, 500_000L) } returns false
        assertFalse(OverlayCacheManager.isCacheEntryComplete(cache, "partial"))

        every { cache.getContentMetadata("complete") } returns validMeta
        every { cache.isCached("complete", 0L, 500_000L) } returns true
        assertTrue(OverlayCacheManager.isCacheEntryComplete(cache, "complete"))
    }

    @Test
    fun `player configures handleAudioFocus false fails over across mirrors and stops cleanly`() = runTest {
        val cache = mockk<Cache>(relaxed = true)
        val okHttp = StreamOverlayPlayer.createOkHttpClient()
        val cacheDsFactory = StreamOverlayPlayer.createCacheDataSourceFactory(cache, okHttp)
        val looperExecutor = FakeLooperExecutor()
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        val mediaSourceFactory = mockk<ProgressiveMediaSource.Factory>()
        val capturedMediaItems = mutableListOf<MediaItem>()
        every { mediaSourceFactory.createMediaSource(capture(capturedMediaItems)) } returns mockk<ProgressiveMediaSource>(relaxed = true)

        val playerListenerSlot = slot<Player.Listener>()
        every { exoPlayer.addListener(capture(playerListenerSlot)) } returns Unit
        every { exoPlayer.currentPosition } returns 4200L
        every { exoPlayer.playbackState } returns Player.STATE_BUFFERING

        val errors = mutableListOf<Throwable>()
        val player = StreamOverlayPlayer(
            cache = cache,
            okHttpClient = okHttp,
            cacheDataSourceFactory = cacheDsFactory,
            looperExecutor = looperExecutor,
            playerFactory = { exoPlayer },
            mediaSourceFactory = mediaSourceFactory,
            prefetchWriterFactory = { _, _ ->
                object : CacheWriterHandle {
                    override fun cache() = Unit
                    override fun cancel() = Unit
                }
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            bufferingTimeoutMs = 5000L,
        )
        player.setListener(
            object : OverlayPlayerListener {
                override fun onPlayerError(spotifyId: String, error: Throwable) {
                    errors.add(error)
                }
            },
        )

        val urls = listOf(
            "https://mirror0.example/tracks/105355119",
            "https://mirror1.example/tracks/105355119",
        )
        player.prepareAndPlay(
            spotifyId = "sp_1",
            candidateUrls = urls,
            cacheKey = "uncensor:sp_1:tracks/105355119",
            startPositionMs = 1500L,
            playWhenReady = true,
        )

        verify(exactly = 1) { exoPlayer.setAudioAttributes(any<AudioAttributes>(), false) }
        assertEquals(1, capturedMediaItems.size)
        assertEquals("uncensor:sp_1:tracks/105355119", capturedMediaItems[0].localConfiguration?.customCacheKey)
        assertTrue(looperExecutor.postedCount >= 1)

        // Buffering watchdog triggers failover to mirror1.
        looperExecutor.fireNextDelayed()
        assertEquals(2, capturedMediaItems.size)
        verify(atLeast = 1) { exoPlayer.setMediaSource(any<MediaSource>(), 4200L) }

        // Mirror1 errors -> all mirrors exhausted -> stop + clearMediaItems + onPlayerError.
        playerListenerSlot.captured.onPlayerError(mockk<PlaybackException>(relaxed = true))
        assertEquals(1, errors.size)
        verify(atLeast = 2) { exoPlayer.stop() }
        verify(atLeast = 2) { exoPlayer.clearMediaItems() }

        // release() cancels scope/player and calls stop + clearMediaItems + release.
        player.release()
        verify(exactly = 1) { exoPlayer.release() }
    }

    @Test
    fun `prefetchNext fetches 384KB and cancels previous Job and CacheWriter on new prefetch`() = runBlocking {
        val cache = mockk<Cache>(relaxed = true)
        every { cache.getContentMetadata(any()) } returns DefaultContentMetadata.EMPTY
        every { cache.getCachedBytes(any(), any(), any()) } returns 0L
        val okHttp = StreamOverlayPlayer.createOkHttpClient()
        val cacheDsFactory = mockk<CacheDataSource.Factory>(relaxed = true)
        every { cacheDsFactory.createDataSourceForDownloading() } returns mockk(relaxed = true)

        val writer1Started = CountDownLatch(1)
        val writer1Hold = CountDownLatch(1)
        val writer1Cancelled = CompletableDeferred<Boolean>()
        val writer2Length = CompletableDeferred<Long>()
        var invocation = 0

        val player = StreamOverlayPlayer(
            cache = cache,
            okHttpClient = okHttp,
            cacheDataSourceFactory = cacheDsFactory,
            looperExecutor = FakeLooperExecutor(),
            playerFactory = { mockk(relaxed = true) },
            mediaSourceFactory = mockk(relaxed = true),
            prefetchWriterFactory = { _, dataSpec ->
                invocation++
                if (invocation == 1) {
                    object : CacheWriterHandle {
                        override fun cache() {
                            writer1Started.countDown()
                            writer1Hold.await(5, TimeUnit.SECONDS)
                        }

                        override fun cancel() {
                            writer1Cancelled.complete(true)
                            writer1Hold.countDown()
                        }
                    }
                } else {
                    object : CacheWriterHandle {
                        override fun cache() {
                            writer2Length.complete(dataSpec.length)
                        }

                        override fun cancel() = Unit
                    }
                }
            },
            ioDispatcher = Dispatchers.IO,
        )

        player.prefetchNext(listOf("https://mirror0.example/tracks/1"), "uncensor:1:tracks/1")
        assertTrue(writer1Started.await(2, TimeUnit.SECONDS))

        // Starting a second prefetch cancels previous Job AND calls CacheWriter.cancel().
        player.prefetchNext(listOf("https://mirror0.example/tracks/2"), "uncensor:2:tracks/2")

        withTimeout(2_000L) {
            assertTrue(writer1Cancelled.await())
            assertEquals(384L * 1024L, writer2Length.await())
        }
        player.release()
    }

    @Test
    fun `rapid concurrent prefetchNext calls never throw UninitializedPropertyAccessException or leak active jobs`() = runBlocking {
        val cache = mockk<Cache>(relaxed = true)
        every { cache.getContentMetadata(any()) } returns DefaultContentMetadata.EMPTY
        every { cache.getCachedBytes(any(), any(), any()) } returns 0L
        val okHttp = StreamOverlayPlayer.createOkHttpClient()
        val cacheDsFactory = mockk<CacheDataSource.Factory>(relaxed = true)
        every { cacheDsFactory.createDataSourceForDownloading() } returns mockk(relaxed = true)

        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            uncaught.add(throwable)
        }

        val completedCount = AtomicInteger(0)
        val finalPrefetchDone = CountDownLatch(1)
        val player = StreamOverlayPlayer(
            cache = cache,
            okHttpClient = okHttp,
            cacheDataSourceFactory = cacheDsFactory,
            looperExecutor = FakeLooperExecutor(),
            playerFactory = { mockk(relaxed = true) },
            mediaSourceFactory = mockk(relaxed = true),
            prefetchWriterFactory = { _, dataSpec ->
                object : CacheWriterHandle {
                    @Volatile
                    private var cancelled = false

                    override fun cache() {
                        if (dataSpec.key == "uncensor:final:tracks/final" && !cancelled) {
                            completedCount.incrementAndGet()
                            finalPrefetchDone.countDown()
                        }
                    }

                    override fun cancel() {
                        cancelled = true
                    }
                }
            },
            ioDispatcher = Dispatchers.IO,
        )

        val callers = Executors.newFixedThreadPool(4)
        try {
            val startGate = CountDownLatch(1)
            val callerDone = CountDownLatch(4)
            repeat(4) { worker ->
                callers.submit {
                    try {
                        startGate.await()
                        repeat(25) { step ->
                            player.prefetchNext(
                                listOf("https://mirror0.example/tracks/${worker}_$step"),
                                "uncensor:${worker}_$step:tracks/${worker}_$step",
                            )
                        }
                    } finally {
                        callerDone.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(callerDone.await(5, TimeUnit.SECONDS))

            player.prefetchNext(listOf("https://mirror0.example/tracks/final"), "uncensor:final:tracks/final")
            assertTrue(finalPrefetchDone.await(3, TimeUnit.SECONDS))
            assertTrue(completedCount.get() >= 1)
            assertTrue(uncaught.isEmpty(), "Unexpected uncaught exceptions: $uncaught")
        } finally {
            callers.shutdownNow()
            player.release()
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test
    fun `mirror health remembers working origin demotes failed origin and silences on stop`() = runTest {
        val cache = mockk<Cache>(relaxed = true)
        val okHttp = StreamOverlayPlayer.createOkHttpClient()
        val cacheDsFactory = StreamOverlayPlayer.createCacheDataSourceFactory(cache, okHttp)
        val looperExecutor = FakeLooperExecutor()
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        val mediaSourceFactory = mockk<ProgressiveMediaSource.Factory>()
        val capturedMediaItems = mutableListOf<MediaItem>()
        every { mediaSourceFactory.createMediaSource(capture(capturedMediaItems)) } returns mockk<ProgressiveMediaSource>(relaxed = true)

        val playerListenerSlot = slot<Player.Listener>()
        every { exoPlayer.addListener(capture(playerListenerSlot)) } returns Unit
        every { exoPlayer.playbackState } returns Player.STATE_BUFFERING

        var nowMs = 100_000L
        val player = StreamOverlayPlayer(
            cache = cache,
            okHttpClient = okHttp,
            cacheDataSourceFactory = cacheDsFactory,
            looperExecutor = looperExecutor,
            playerFactory = { exoPlayer },
            mediaSourceFactory = mediaSourceFactory,
            prefetchWriterFactory = { _, _ ->
                object : CacheWriterHandle {
                    override fun cache() = Unit
                    override fun cancel() = Unit
                }
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            bufferingTimeoutMs = 4000L,
            clockMs = { nowMs },
        )

        val urls = listOf(
            "https://mirror0.example/tracks/1",
            "https://mirror1.example/tracks/1",
        )
        player.prepareAndPlay("sp_1", urls, "uncensor:sp_1:tracks/1", 0L, playWhenReady = true)
        assertEquals("https://mirror0.example/tracks/1", capturedMediaItems[0].localConfiguration?.uri.toString())

        // Timeout mirror0 -> failover to mirror1 -> mirror1 becomes ready.
        looperExecutor.fireNextDelayed()
        assertEquals("https://mirror1.example/tracks/1", capturedMediaItems[1].localConfiguration?.uri.toString())
        playerListenerSlot.captured.onPlaybackStateChanged(Player.STATE_READY)

        // Speed clamping & forwarding + volume zero on stop.
        player.setPlaybackSpeed(1.03f)
        verify(atLeast = 1) { exoPlayer.setPlaybackSpeed(1.03f) }
        player.setPlaybackSpeed(2.0f)
        verify(atLeast = 1) { exoPlayer.setPlaybackSpeed(1.10f) }
        player.stop()
        verify(atLeast = 1) { exoPlayer.volume = 0f }

        // Next session within cooldown ranks healthy mirror1 ahead of failed mirror0.
        nowMs += 1_000L
        player.prepareAndPlay(
            "sp_2",
            listOf(
                "https://mirror0.example/tracks/2",
                "https://mirror1.example/tracks/2",
            ),
            "uncensor:sp_2:tracks/2",
            0L,
            playWhenReady = true,
        )
        assertEquals("https://mirror1.example/tracks/2", capturedMediaItems[2].localConfiguration?.uri.toString())

        player.release()
    }
}
