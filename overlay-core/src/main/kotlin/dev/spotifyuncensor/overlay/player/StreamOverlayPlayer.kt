package dev.spotifyuncensor.overlay.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface LooperExecutor {
    fun isCurrentThread(): Boolean
    fun post(action: Runnable): Boolean
    fun postDelayed(action: Runnable, delayMs: Long): Boolean
    fun removeCallbacks(action: Runnable)
}

private class AndroidHandlerExecutor(
    private val looper: Looper,
    private val handler: Handler = Handler(looper),
) : LooperExecutor {
    override fun isCurrentThread(): Boolean = Looper.myLooper() == looper
    override fun post(action: Runnable): Boolean = handler.post(action)
    override fun postDelayed(action: Runnable, delayMs: Long): Boolean = handler.postDelayed(action, delayMs)
    override fun removeCallbacks(action: Runnable) = handler.removeCallbacks(action)
}

internal interface CacheWriterHandle {
    fun cache()
    fun cancel()
}

@OptIn(UnstableApi::class)
internal fun interface PrefetchWriterFactory {
    fun create(dataSource: CacheDataSource, dataSpec: DataSpec): CacheWriterHandle
}

/**
 * Media3 ExoPlayer-backed [OverlayAudioPlayer] featuring:
 * - Strict `playerLooper` serialization via [Handler]
 * - `handleAudioFocus = false` (never steals audio focus from Spotify)
 * - Sequential mirror failover + buffering timeout watchdog
 * - Extensionless MP3 extraction via [DefaultExtractorsFactory]
 * - Shared [OverlayCacheManager] [Cache] for playback and 384 KB background prefetching
 */
@OptIn(UnstableApi::class)
class StreamOverlayPlayer internal constructor(
    private val cache: Cache,
    private val okHttpClient: OkHttpClient,
    private val cacheDataSourceFactory: CacheDataSource.Factory,
    private val looperExecutor: LooperExecutor,
    private val playerFactory: () -> ExoPlayer,
    private val mediaSourceFactory: ProgressiveMediaSource.Factory,
    private val prefetchWriterFactory: PrefetchWriterFactory,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val bufferingTimeoutMs: Long = DEFAULT_BUFFERING_TIMEOUT_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : OverlayAudioPlayer {

    constructor(
        context: Context,
        playerLooper: Looper = Looper.getMainLooper(),
        cache: Cache = OverlayCacheManager.getOrCreateCache(context),
        okHttpClient: OkHttpClient = createOkHttpClient(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        bufferingTimeoutMs: Long = DEFAULT_BUFFERING_TIMEOUT_MS,
    ) : this(
        context = context,
        playerLooper = playerLooper,
        cache = cache,
        okHttpClient = okHttpClient,
        sharedCacheDataSourceFactory = createCacheDataSourceFactory(cache, okHttpClient),
        ioDispatcher = ioDispatcher,
        bufferingTimeoutMs = bufferingTimeoutMs,
    )

    private constructor(
        context: Context,
        playerLooper: Looper,
        cache: Cache,
        okHttpClient: OkHttpClient,
        sharedCacheDataSourceFactory: CacheDataSource.Factory,
        ioDispatcher: CoroutineDispatcher,
        bufferingTimeoutMs: Long,
    ) : this(
        cache = cache,
        okHttpClient = okHttpClient,
        cacheDataSourceFactory = sharedCacheDataSourceFactory,
        looperExecutor = AndroidHandlerExecutor(playerLooper),
        playerFactory = {
            createDefaultExoPlayer(
                context = context.applicationContext,
                playerLooper = playerLooper,
                cacheDataSourceFactory = sharedCacheDataSourceFactory,
            )
        },
        mediaSourceFactory = createMediaSourceFactory(sharedCacheDataSourceFactory),
        prefetchWriterFactory = defaultPrefetchWriterFactory(),
        ioDispatcher = ioDispatcher,
        bufferingTimeoutMs = bufferingTimeoutMs,
    )

    private data class PlaybackSession(
        val token: Long,
        val spotifyId: String,
        val candidateUrls: List<String>,
        val cacheKey: String,
        var currentUrlIndex: Int = 0,
        var targetPositionMs: Long = 0L,
        var playWhenReady: Boolean = true,
        var readySignaled: Boolean = false,
        var playbackSpeed: Float = 1.0f,
    )

    private data class MirrorHealth(
        val consecutiveFailures: Int = 0,
        val cooldownUntilMs: Long = 0L,
        val lastSuccessMs: Long = Long.MIN_VALUE,
    )

    private val isReleased = AtomicBoolean(false)
    private val prefetchScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val prefetchLock = Any()
    private val mirrorHealth = ConcurrentHashMap<String, MirrorHealth>()

    @Volatile
    private var listener: OverlayPlayerListener? = null
    private var prefetchJob: Job? = null
    private var activeCacheWriter: CacheWriterHandle? = null

    // Accessed strictly on playerLooper via looperExecutor.
    private var exoPlayer: ExoPlayer? = null
    private var activeSession: PlaybackSession? = null
    private var sessionCounter: Long = 0L
    private var pendingWatchdog: Runnable? = null

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val session = activeSession ?: return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    scheduleBufferingWatchdog(session)
                    listener?.onBufferingChanged(true)
                }

                Player.STATE_READY -> {
                    cancelBufferingWatchdog()
                    session.candidateUrls.getOrNull(session.currentUrlIndex)?.let(::recordMirrorSuccess)
                    listener?.onBufferingChanged(false)
                    if (!session.readySignaled) {
                        session.readySignaled = true
                        listener?.onPlaybackReady(session.spotifyId)
                    }
                }

                Player.STATE_ENDED -> {
                    cancelBufferingWatchdog()
                    listener?.onBufferingChanged(false)
                    listener?.onPlaybackEnded(session.spotifyId)
                }

                Player.STATE_IDLE -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val session = activeSession ?: return
            cancelBufferingWatchdog()
            attemptFailover(session, error)
        }
    }

    override fun setListener(listener: OverlayPlayerListener?) {
        this.listener = listener
    }

    override fun prepareAndPlay(
        spotifyId: String,
        candidateUrls: List<String>,
        cacheKey: String,
        startPositionMs: Long,
        playWhenReady: Boolean,
    ) {
        if (isReleased.get()) return
        runOnPlayerThread {
            if (isReleased.get()) return@runOnPlayerThread
            cancelBufferingWatchdog()
            sessionCounter++

            if (candidateUrls.isEmpty()) {
                stopAndClearInternal()
                listener?.onPlayerError(
                    spotifyId,
                    IllegalArgumentException("No candidate URLs provided for $spotifyId"),
                )
                return@runOnPlayerThread
            }

            val rankedUrls = rankCandidateUrls(candidateUrls)
            val session = PlaybackSession(
                token = sessionCounter,
                spotifyId = spotifyId,
                candidateUrls = rankedUrls,
                cacheKey = cacheKey,
                currentUrlIndex = 0,
                targetPositionMs = startPositionMs.coerceAtLeast(0L),
                playWhenReady = playWhenReady,
            )
            activeSession = session
            loadCurrentCandidate(session)
        }
    }

    override fun play() {
        if (isReleased.get()) return
        runOnPlayerThread {
            if (isReleased.get()) return@runOnPlayerThread
            activeSession?.playWhenReady = true
            exoPlayer?.let { player ->
                player.volume = 1.0f
                player.playWhenReady = true
            }
        }
    }

    override fun pause() {
        if (isReleased.get()) return
        runOnPlayerThread {
            if (isReleased.get()) return@runOnPlayerThread
            activeSession?.playWhenReady = false
            exoPlayer?.playWhenReady = false
        }
    }

    override fun seekTo(positionMs: Long) {
        if (isReleased.get()) return
        val clampedPos = positionMs.coerceAtLeast(0L)
        runOnPlayerThread {
            if (isReleased.get()) return@runOnPlayerThread
            activeSession?.targetPositionMs = clampedPos
            exoPlayer?.seekTo(clampedPos)
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        if (isReleased.get()) return
        val clamped = speed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
        runOnPlayerThread {
            if (isReleased.get()) return@runOnPlayerThread
            activeSession?.playbackSpeed = clamped
            exoPlayer?.setPlaybackSpeed(clamped)
        }
    }

    override fun stop() {
        runOnPlayerThread {
            stopAndClearInternal()
        }
    }

    override fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        cancelPrefetch()
        prefetchScope.cancel()
        runOnPlayerThread {
            cancelBufferingWatchdog()
            sessionCounter++
            activeSession = null
            exoPlayer?.let { player ->
                player.removeListener(playerListener)
                player.stop()
                player.clearMediaItems()
                player.release()
            }
            exoPlayer = null
        }
    }

    override fun prefetchNext(candidateUrls: List<String>, cacheKey: String) {
        cancelPrefetch()
        if (isReleased.get() || candidateUrls.isEmpty() || cacheKey.isBlank()) return
        val rankedUrls = rankCandidateUrls(candidateUrls)

        synchronized(prefetchLock) {
            if (isReleased.get()) return
            val job = prefetchScope.launch(start = CoroutineStart.LAZY) {
                val currentJob = currentCoroutineContext()[Job]!!
                prefetchSequentially(currentJob, rankedUrls, cacheKey)
            }
            prefetchJob = job
            job.start()
        }
    }

    override fun cancelPrefetch() {
        val jobToCancel: Job?
        val writerToCancel: CacheWriterHandle?
        synchronized(prefetchLock) {
            jobToCancel = prefetchJob
            prefetchJob = null
            writerToCancel = activeCacheWriter
            activeCacheWriter = null
        }
        writerToCancel?.cancel()
        jobToCancel?.cancel()
    }

    override suspend fun getCurrentPositionMs(): Long {
        if (isReleased.get()) return 0L
        if (looperExecutor.isCurrentThread()) {
            return exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
        }
        val deferred = CompletableDeferred<Long>()
        val posted = looperExecutor.post {
            val pos = if (isReleased.get()) {
                0L
            } else {
                exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
            }
            deferred.complete(pos)
        }
        if (!posted) return 0L
        return withTimeoutOrNull(POSITION_QUERY_TIMEOUT_MS) { deferred.await() } ?: 0L
    }

    private fun prefetchSequentially(
        currentJob: Job,
        candidateUrls: List<String>,
        cacheKey: String,
    ) {
        for (url in candidateUrls) {
            currentJob.ensureActive()
            if (isPrefetchedEnough(cacheKey)) {
                return
            }

            val dataSource = cacheDataSourceFactory.createDataSourceForDownloading()
            val dataSpec = DataSpec.Builder()
                .setUri(url)
                .setKey(cacheKey)
                .setPosition(0L)
                .setLength(PREFETCH_BYTES)
                .build()
            val writer = prefetchWriterFactory.create(dataSource, dataSpec)

            val registered = synchronized(prefetchLock) {
                if (!currentJob.isActive || isReleased.get() || prefetchJob !== currentJob) {
                    false
                } else {
                    activeCacheWriter = writer
                    true
                }
            }
            if (!registered) {
                writer.cancel()
                return
            }

            try {
                writer.cache()
                recordMirrorSuccess(url)
                return
            } catch (c: CancellationException) {
                writer.cancel()
                throw c
            } catch (_: Throwable) {
                recordMirrorFailure(url)
                // Fail over to next mirror candidate.
            } finally {
                synchronized(prefetchLock) {
                    if (activeCacheWriter === writer) {
                        activeCacheWriter = null
                    }
                }
            }
        }
    }

    private fun isPrefetchedEnough(cacheKey: String): Boolean {
        if (OverlayCacheManager.isCacheEntryComplete(cache, cacheKey)) return true
        return cache.getCachedBytes(cacheKey, 0L, PREFETCH_BYTES) >= PREFETCH_BYTES
    }

    private fun ensurePlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        return playerFactory().also { created ->
            created.setAudioAttributes(createAudioAttributes(), /* handleAudioFocus = */ false)
            created.addListener(playerListener)
            exoPlayer = created
        }
    }

    private fun loadCurrentCandidate(session: PlaybackSession) {
        val player = ensurePlayer()
        val url = session.candidateUrls[session.currentUrlIndex]
        val mediaItem = MediaItem.Builder()
            .setUri(url)
            .setCustomCacheKey(session.cacheKey)
            .build()
        val mediaSource = mediaSourceFactory.createMediaSource(mediaItem)

        player.stop()
        player.clearMediaItems()
        player.volume = 1.0f
        player.setPlaybackSpeed(session.playbackSpeed)
        player.setMediaSource(mediaSource, session.targetPositionMs)
        player.playWhenReady = session.playWhenReady
        player.prepare()
        scheduleBufferingWatchdog(session)
    }

    internal fun rankCandidateUrls(
        candidateUrls: List<String>,
        nowMs: Long = clockMs(),
    ): List<String> {
        if (candidateUrls.size <= 1) return candidateUrls
        data class IndexedCandidate(
            val index: Int,
            val url: String,
            val bucket: Int,
            val health: MirrorHealth?,
        )
        val scored = candidateUrls.mapIndexed { index, url ->
            val health = mirrorHealth[extractOriginKey(url)]
            val bucket = when {
                health == null -> 1
                nowMs < health.cooldownUntilMs -> 2
                health.lastSuccessMs != Long.MIN_VALUE -> 0
                else -> 1
            }
            IndexedCandidate(index, url, bucket, health)
        }
        return scored.sortedWith { a, b ->
            if (a.bucket != b.bucket) {
                a.bucket.compareTo(b.bucket)
            } else {
                when (a.bucket) {
                    0 -> {
                        val sa = a.health?.lastSuccessMs ?: Long.MIN_VALUE
                        val sb = b.health?.lastSuccessMs ?: Long.MIN_VALUE
                        if (sa != sb) sb.compareTo(sa) else a.index.compareTo(b.index)
                    }
                    2 -> {
                        val fa = a.health?.consecutiveFailures ?: 0
                        val fb = b.health?.consecutiveFailures ?: 0
                        if (fa != fb) fa.compareTo(fb) else a.index.compareTo(b.index)
                    }
                    else -> a.index.compareTo(b.index)
                }
            }
        }.map { it.url }
    }

    internal fun extractOriginKey(url: String): String {
        val trimmed = url.trim()
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx < 0) return trimmed.lowercase()
        val hostStart = schemeIdx + 3
        var hostEnd = trimmed.length
        for (i in hostStart until trimmed.length) {
            val ch = trimmed[i]
            if (ch == '/' || ch == '?' || ch == '#') {
                hostEnd = i
                break
            }
        }
        return trimmed.substring(0, hostEnd).lowercase()
    }

    private fun recordMirrorSuccess(url: String) {
        val key = extractOriginKey(url)
        val now = clockMs()
        synchronized(mirrorHealth) {
            mirrorHealth[key] = MirrorHealth(
                consecutiveFailures = 0,
                cooldownUntilMs = 0L,
                lastSuccessMs = now,
            )
        }
    }

    private fun recordMirrorFailure(url: String) {
        val key = extractOriginKey(url)
        val now = clockMs()
        synchronized(mirrorHealth) {
            val prev = mirrorHealth[key]
            val failures = (prev?.consecutiveFailures ?: 0) + 1
            val mult = minOf(failures, MAX_MIRROR_COOLDOWN_MULTIPLIER).toLong()
            mirrorHealth[key] = MirrorHealth(
                consecutiveFailures = failures,
                cooldownUntilMs = now + (MIRROR_FAILURE_COOLDOWN_MS * mult),
                lastSuccessMs = Long.MIN_VALUE,
            )
        }
    }

    private fun scheduleBufferingWatchdog(session: PlaybackSession) {
        if (bufferingTimeoutMs <= 0L) return
        cancelBufferingWatchdog()
        val token = session.token
        val urlIndex = session.currentUrlIndex
        val watchdog = Runnable {
            pendingWatchdog = null
            val current = activeSession ?: return@Runnable
            if (current.token != token || current.currentUrlIndex != urlIndex) return@Runnable
            val state = exoPlayer?.playbackState
            if (state == Player.STATE_READY || state == Player.STATE_ENDED) return@Runnable
            attemptFailover(
                current,
                IOException("Buffering timeout after ${bufferingTimeoutMs}ms for ${current.candidateUrls[urlIndex]}"),
            )
        }
        pendingWatchdog = watchdog
        looperExecutor.postDelayed(watchdog, bufferingTimeoutMs)
    }

    private fun cancelBufferingWatchdog() {
        pendingWatchdog?.let { looperExecutor.removeCallbacks(it) }
        pendingWatchdog = null
    }

    private fun attemptFailover(session: PlaybackSession, error: Throwable) {
        session.candidateUrls.getOrNull(session.currentUrlIndex)?.let(::recordMirrorFailure)
        val nextIndex = session.currentUrlIndex + 1
        if (nextIndex < session.candidateUrls.size) {
            val currentPos = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
            session.currentUrlIndex = nextIndex
            session.targetPositionMs = maxOf(session.targetPositionMs, currentPos)
            loadCurrentCandidate(session)
        } else {
            stopAndClearInternal()
            listener?.onBufferingChanged(false)
            listener?.onPlayerError(session.spotifyId, error)
        }
    }

    private fun stopAndClearInternal() {
        cancelBufferingWatchdog()
        sessionCounter++
        activeSession = null
        exoPlayer?.let { player ->
            player.volume = 0f
            player.playWhenReady = false
            player.stop()
            player.clearMediaItems()
            player.setPlaybackSpeed(1.0f)
        }
    }

    private fun runOnPlayerThread(block: () -> Unit) {
        if (looperExecutor.isCurrentThread()) {
            block()
        } else {
            looperExecutor.post(Runnable(block))
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS: Long = 2200L
        const val READ_TIMEOUT_MS: Long = 5000L
        const val RETRY_ON_CONNECTION_FAILURE: Boolean = false
        const val PREFETCH_BYTES: Long = 384L * 1024L
        const val DEFAULT_BUFFERING_TIMEOUT_MS: Long = 4000L
        const val LOAD_MIN_BUFFER_MS: Int = 15_000
        const val LOAD_MAX_BUFFER_MS: Int = 50_000
        const val LOAD_BUFFER_FOR_PLAYBACK_MS: Int = 400
        const val LOAD_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS: Int = 1_000
        const val MIRROR_FAILURE_COOLDOWN_MS: Long = 120_000L
        private const val MAX_MIRROR_COOLDOWN_MULTIPLIER: Int = 5
        private const val MIN_PLAYBACK_SPEED: Float = 0.90f
        private const val MAX_PLAYBACK_SPEED: Float = 1.10f
        private const val POSITION_QUERY_TIMEOUT_MS: Long = 500L

        fun createOkHttpClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(RETRY_ON_CONNECTION_FAILURE)
                .build()

        fun createLoadControl(): LoadControl =
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    LOAD_MIN_BUFFER_MS,
                    LOAD_MAX_BUFFER_MS,
                    LOAD_BUFFER_FOR_PLAYBACK_MS,
                    LOAD_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                )
                .build()

        fun createExtractorsFactory(): DefaultExtractorsFactory =
            DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .setConstantBitrateSeekingAlwaysEnabled(true)

        fun createAudioAttributes(): AudioAttributes =
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()

        fun createCacheDataSourceFactory(
            cache: Cache,
            okHttpClient: OkHttpClient,
        ): CacheDataSource.Factory =
            CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(OkHttpDataSource.Factory(okHttpClient))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        fun createMediaSourceFactory(
            cacheDataSourceFactory: CacheDataSource.Factory,
        ): ProgressiveMediaSource.Factory =
            ProgressiveMediaSource.Factory(cacheDataSourceFactory, createExtractorsFactory())

        private fun createDefaultExoPlayer(
            context: Context,
            playerLooper: Looper,
            cacheDataSourceFactory: CacheDataSource.Factory,
        ): ExoPlayer =
            ExoPlayer.Builder(context)
                .setLooper(playerLooper)
                .setLoadControl(createLoadControl())
                .setMediaSourceFactory(createMediaSourceFactory(cacheDataSourceFactory))
                .build()

        private fun defaultPrefetchWriterFactory(): PrefetchWriterFactory =
            PrefetchWriterFactory { dataSource, dataSpec ->
                val writer = CacheWriter(dataSource, dataSpec, null, null)
                object : CacheWriterHandle {
                    override fun cache() = writer.cache()
                    override fun cancel() = writer.cancel()
                }
            }
    }
}
