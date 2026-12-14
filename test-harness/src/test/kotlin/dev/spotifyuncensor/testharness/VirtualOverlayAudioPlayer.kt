package dev.spotifyuncensor.testharness

import dev.spotifyuncensor.overlay.player.OverlayAudioPlayer
import dev.spotifyuncensor.overlay.player.OverlayPlayerListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Deterministic [OverlayAudioPlayer] test double driven by a virtual clock and coroutine
 * end-of-track timer so `SyncController` can be integration-tested without Android `Looper`.
 */
class VirtualOverlayAudioPlayer(
    private val durationByTrackId: Map<String, Long> = emptyMap(),
    private val clockMs: () -> Long,
    private val timerScope: CoroutineScope? = null,
) : OverlayAudioPlayer {

    data class PrepareCall(
        val spotifyId: String,
        val candidateUrls: List<String>,
        val cacheKey: String,
        val startPositionMs: Long,
        val playWhenReady: Boolean,
    )

    private var listener: OverlayPlayerListener? = null
    private var activeTrackId: String? = null
    private var isPlaying: Boolean = false
    private var basePositionMs: Long = 0L
    private var playAnchorClockMs: Long = 0L
    private var activeDurationMs: Long = Long.MAX_VALUE
    private var endedSignaled: Boolean = false
    private var endTimerJob: Job? = null

    val prepareCalls = mutableListOf<PrepareCall>()
    val seekHistory = mutableListOf<Long>()
    val speedHistory = mutableListOf<Float>()
    val prefetchedKeys = mutableListOf<String>()
    var currentPlaybackSpeed: Float = 1.0f
        private set
    var playCount: Int = 0
        private set
    var pauseCount: Int = 0
        private set
    var stopCount: Int = 0
        private set
    var releaseCount: Int = 0
        private set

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
        endTimerJob?.cancel()
        endTimerJob = null
        prepareCalls.add(
            PrepareCall(
                spotifyId = spotifyId,
                candidateUrls = candidateUrls,
                cacheKey = cacheKey,
                startPositionMs = startPositionMs,
                playWhenReady = playWhenReady,
            ),
        )
        activeTrackId = spotifyId
        activeDurationMs = durationByTrackId[spotifyId] ?: Long.MAX_VALUE
        basePositionMs = startPositionMs.coerceAtLeast(0L)
        playAnchorClockMs = clockMs()
        isPlaying = playWhenReady
        endedSignaled = false
        listener?.onPlaybackReady(spotifyId)
        checkNaturalEndOrSchedule()
    }

    override fun play() {
        materializePosition()
        playCount++
        isPlaying = true
        playAnchorClockMs = clockMs()
        checkNaturalEndOrSchedule()
    }

    override fun pause() {
        materializePosition()
        pauseCount++
        isPlaying = false
        endTimerJob?.cancel()
        endTimerJob = null
    }

    override fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        seekHistory.add(clamped)
        basePositionMs = clamped
        playAnchorClockMs = clockMs()
        endedSignaled = false
        checkNaturalEndOrSchedule()
    }

    override fun setPlaybackSpeed(speed: Float) {
        materializePosition()
        currentPlaybackSpeed = speed
        speedHistory.add(speed)
    }

    override fun stop() {
        stopCount++
        endTimerJob?.cancel()
        endTimerJob = null
        isPlaying = false
        currentPlaybackSpeed = 1.0f
        activeTrackId = null
        basePositionMs = 0L
        endedSignaled = false
    }

    override fun release() {
        releaseCount++
        stop()
    }

    override fun prefetchNext(candidateUrls: List<String>, cacheKey: String) {
        prefetchedKeys.add(cacheKey)
    }

    override fun cancelPrefetch() = Unit

    override suspend fun getCurrentPositionMs(): Long = currentPositionSnapshotMs()

    fun currentPositionSnapshotMs(): Long {
        if (activeTrackId == null) return 0L
        val pos = if (isPlaying) {
            basePositionMs + (clockMs() - playAnchorClockMs).coerceAtLeast(0L)
        } else {
            basePositionMs
        }
        return pos.coerceIn(0L, activeDurationMs)
    }

    fun injectDrift(deltaMs: Long) {
        materializePosition()
        basePositionMs = (basePositionMs + deltaMs).coerceAtLeast(0L)
        playAnchorClockMs = clockMs()
        checkNaturalEndOrSchedule()
    }

    fun simulateError(error: Throwable) {
        val id = activeTrackId ?: return
        endTimerJob?.cancel()
        endTimerJob = null
        isPlaying = false
        listener?.onPlayerError(id, error)
    }

    private fun materializePosition() {
        if (isPlaying) {
            basePositionMs += (clockMs() - playAnchorClockMs).coerceAtLeast(0L)
            playAnchorClockMs = clockMs()
        }
    }

    private fun checkNaturalEndOrSchedule() {
        endTimerJob?.cancel()
        endTimerJob = null
        val id = activeTrackId ?: return
        if (!isPlaying || endedSignaled || activeDurationMs == Long.MAX_VALUE) return

        val remaining = activeDurationMs - currentPositionSnapshotMs()
        if (remaining <= 0L) {
            isPlaying = false
            endedSignaled = true
            listener?.onPlaybackEnded(id)
        } else if (timerScope != null) {
            endTimerJob = timerScope.launch {
                delay(remaining)
                checkNaturalEndOrSchedule()
            }
        }
    }
}
