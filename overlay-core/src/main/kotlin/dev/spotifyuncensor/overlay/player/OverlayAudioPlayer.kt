package dev.spotifyuncensor.overlay.player

/**
 * Callbacks emitted by [OverlayAudioPlayer] for synchronization and error recovery.
 */
interface OverlayPlayerListener {
    fun onPlaybackReady(spotifyId: String) {}

    fun onPlaybackEnded(spotifyId: String) {}

    fun onBufferingChanged(isBuffering: Boolean) {}

    fun onPlayerError(spotifyId: String, error: Throwable) {}
}

/**
 * Abstraction over the overlay audio engine so [dev.spotifyuncensor.overlay.sync.SyncController]
 * stays testable without Android `Looper` or Media3 runtime dependencies.
 */
interface OverlayAudioPlayer {
    fun setListener(listener: OverlayPlayerListener?)

    fun prepareAndPlay(
        spotifyId: String,
        candidateUrls: List<String>,
        cacheKey: String,
        startPositionMs: Long,
        playWhenReady: Boolean = true,
    )

    fun play()

    fun pause()

    fun seekTo(positionMs: Long)

    fun setPlaybackSpeed(speed: Float) {}

    fun stop()

    fun release()

    fun prefetchNext(candidateUrls: List<String>, cacheKey: String)

    fun cancelPrefetch()

    suspend fun getCurrentPositionMs(): Long
}
