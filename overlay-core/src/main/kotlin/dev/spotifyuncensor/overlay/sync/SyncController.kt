package dev.spotifyuncensor.overlay.sync

import dev.spotifyuncensor.overlay.bridge.NetworkStatusProvider
import dev.spotifyuncensor.overlay.bridge.OverlayEventListener
import dev.spotifyuncensor.overlay.bridge.SpotifyControlBridge
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.model.OverlayState
import dev.spotifyuncensor.overlay.model.PlayerSnapshot
import dev.spotifyuncensor.overlay.model.ResolveAction
import dev.spotifyuncensor.overlay.model.SnapshotEventType
import dev.spotifyuncensor.overlay.model.TrackContext
import dev.spotifyuncensor.overlay.model.TrackMapping
import dev.spotifyuncensor.overlay.player.OverlayAudioPlayer
import dev.spotifyuncensor.overlay.player.OverlayPlayerListener
import dev.spotifyuncensor.overlay.resolver.TrackResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

/**
 * Coordinates playback synchronization between Spotify (via [SpotifyControlBridge]) and
 * [OverlayAudioPlayer] using a single [Mutex]-serialized finite-state machine.
 */
class SyncController(
    private val bridge: SpotifyControlBridge,
    private val player: OverlayAudioPlayer,
    private val trackResolver: TrackResolver,
    private val manifestRepository: ManifestRepository,
    private val networkStatusProvider: NetworkStatusProvider,
    private val scope: CoroutineScope,
    private val eventListener: OverlayEventListener? = null,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class PendingL0Redirect(
        val sourceTrackId: String,
        val explicitId: String,
        var sawExplicit: Boolean = false,
        var explicitPolls: Int = 0,
    )

    private val stateMutex = Mutex()
    private val _state = MutableStateFlow<OverlayState>(OverlayState.PassThrough)
    val state: StateFlow<OverlayState> = _state.asStateFlow()

    val currentState: OverlayState
        get() = _state.value

    private var pollJob: Job? = null

    // Protected exclusively by stateMutex (isNativeMuted also @Volatile for fallback stop()).
    private var activeTrackId: String? = null
    private var activeOffsetMs: Long = 0L
    private var activeOriginalDurationMs: Long = 0L

    @Volatile
    private var isNativeMuted: Boolean = false
    private var isOverlayPaused: Boolean = false
    private var isPlayerReady: Boolean = false
    private var isPlayerBuffering: Boolean = false
    private var currentPlaybackSpeed: Float = SPEED_NORMAL
    private var lastDriftSeekClockMs: Long = Long.MIN_VALUE
    private var lastSeekEventClockMs: Long = Long.MIN_VALUE
    private var lastSeekTargetMs: Long = Long.MIN_VALUE
    private var awaitingInternalPauseEcho: Boolean = false
    private var tailPollsAwaitingPauseEcho: Int = 0
    private var currentObservedTrackId: String? = null
    private var failedTrackInstanceId: String? = null
    private var pendingL0Redirect: PendingL0Redirect? = null
    private var lastPrefetchedCacheKey: String? = null

    private val playerListener = object : OverlayPlayerListener {
        override fun onPlaybackReady(spotifyId: String) {
            scope.launch {
                handlePlaybackReady(spotifyId)
            }
        }

        override fun onBufferingChanged(isBuffering: Boolean) {
            scope.launch {
                handleBufferingChanged(isBuffering)
            }
        }

        override fun onPlaybackEnded(spotifyId: String) {
            scope.launch {
                handlePlaybackEnded(spotifyId)
            }
        }

        override fun onPlayerError(spotifyId: String, error: Throwable) {
            scope.launch {
                handlePlayerError(spotifyId, error)
            }
        }
    }

    init {
        player.setListener(playerListener)
    }

    fun start() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                delay(pollIntervalMs)
                pollOnce()
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        player.cancelPrefetch()
        if (stateMutex.tryLock()) {
            try {
                abortOverlayToPassThroughLocked()
                pendingL0Redirect = null
            } finally {
                stateMutex.unlock()
            }
        } else if (scope.isActive) {
            scope.launch {
                stateMutex.withLock {
                    abortOverlayToPassThroughLocked()
                    pendingL0Redirect = null
                }
            }
        } else {
            player.stop()
            if (isNativeMuted) {
                isNativeMuted = false
                bridge.setNativeMuted(false, UNMUTE_FADE_MS)
            }
        }
    }

    suspend fun stopAndWait() {
        pollJob?.cancel()
        pollJob = null
        player.cancelPrefetch()
        stateMutex.withLock {
            abortOverlayToPassThroughLocked()
            pendingL0Redirect = null
        }
    }

    fun onBridgeEvent(snapshot: PlayerSnapshot): Job = scope.launch {
        handleSnapshot(snapshot)
    }

    suspend fun pollOnce() {
        stateMutex.withLock {
            val snapshot = bridge.getCurrentSnapshot() ?: return@withLock
            processSnapshotLocked(snapshot)
        }
    }

    suspend fun handleSnapshot(snapshot: PlayerSnapshot) {
        stateMutex.withLock {
            processSnapshotLocked(snapshot)
        }
    }

    suspend fun handlePlaybackEnded(spotifyId: String) {
        stateMutex.withLock {
            if (spotifyId != activeTrackId) return@withLock
            when (_state.value) {
                is OverlayState.PlayingTail -> {
                    abortOverlayToPassThroughLocked()
                    bridge.skipToNext()
                }
                is OverlayState.Active -> {
                    // Uncensored original ended before Spotify's track finished: advance cleanly.
                    abortOverlayToPassThroughLocked()
                    bridge.skipToNext()
                }
                OverlayState.PassThrough -> Unit
            }
        }
    }

    suspend fun handlePlayerError(spotifyId: String, error: Throwable) {
        stateMutex.withLock {
            if (spotifyId != activeTrackId) return@withLock
            failedTrackInstanceId = spotifyId
            abortOverlayToPassThroughLocked()
            eventListener?.onError(spotifyId, error)
        }
    }

    suspend fun handlePlaybackReady(spotifyId: String) {
        stateMutex.withLock {
            if (spotifyId != activeTrackId || _state.value !is OverlayState.Active) return@withLock
            isPlayerReady = true
            isPlayerBuffering = false
            if (isOverlayPaused) return@withLock

            val latest = bridge.getCurrentSnapshot() ?: return@withLock
            if (latest.trackId == activeTrackId && latest.isPlaying && !latest.isBuffering) {
                val expectedExoPos = (latest.positionMs + activeOffsetMs).coerceAtLeast(0L)
                val exoPos = player.getCurrentPositionMs()
                if (abs(expectedExoPos - exoPos) > READY_REALIGN_THRESHOLD_MS) {
                    lastDriftSeekClockMs = clockMs()
                    setPlaybackSpeedIfNeededLocked(SPEED_NORMAL)
                    player.seekTo(expectedExoPos)
                }
            }
        }
    }

    suspend fun handleBufferingChanged(isBuffering: Boolean) {
        stateMutex.withLock {
            if (_state.value is OverlayState.Active) {
                isPlayerBuffering = isBuffering
                if (isBuffering) {
                    setPlaybackSpeedIfNeededLocked(SPEED_NORMAL)
                }
            }
        }
    }

    fun preMuteIfL1Track(trackId: String, isLocalDevice: Boolean): Boolean {
        val normalizedId = trackId.trim()
        if (normalizedId.isEmpty() || !isLocalDevice) return false
        val action = trackResolver.resolve(
            TrackContext(
                spotifyId = normalizedId,
                isLocalDevice = true,
                isNetworkAvailable = networkStatusProvider.isNetworkAvailable(),
            ),
        )
        if (action !is ResolveAction.StreamOverlay) return false
        if (!stateMutex.tryLock()) return false
        return try {
            muteNativeIfNeededLocked()
            true
        } finally {
            stateMutex.unlock()
        }
    }

    private suspend fun processSnapshotLocked(snapshot: PlayerSnapshot) {
        evaluatePendingL0RedirectLocked(snapshot)

        when (val current = _state.value) {
            is OverlayState.PlayingTail -> handlePlayingTailLocked(snapshot)
            is OverlayState.Active -> handleActiveLocked(snapshot, current.mapping)
            OverlayState.PassThrough -> handlePassThroughLocked(snapshot)
        }
    }

    private fun evaluatePendingL0RedirectLocked(snapshot: PlayerSnapshot) {
        val pending = pendingL0Redirect ?: return
        val trackId = snapshot.trackId
        if (trackId.isNullOrBlank()) {
            pendingL0Redirect = null
            return
        }

        when {
            trackId == pending.explicitId -> {
                pending.sawExplicit = true
                pending.explicitPolls++
                if (!bridge.isExplicitTrackAvailable(pending.explicitId)) {
                    trackResolver.markExplicitFailed(pending.explicitId)
                    pendingL0Redirect = null
                } else if (pending.explicitPolls >= L0_STABLE_POLLS ||
                    snapshot.positionMs >= L0_STABLE_POSITION_MS
                ) {
                    pendingL0Redirect = null
                }
            }

            trackId == pending.sourceTrackId -> {
                if (snapshot.eventType != SnapshotEventType.USER_PAUSE) {
                    // Spotify either stayed on or bounced back to the censored track.
                    trackResolver.markExplicitFailed(pending.explicitId)
                    pendingL0Redirect = null
                }
            }

            else -> {
                pendingL0Redirect = null
            }
        }
    }

    private fun handlePlayingTailLocked(snapshot: PlayerSnapshot) {
        val trackId = snapshot.trackId
        if (trackId.isNullOrBlank() ||
            trackId != activeTrackId ||
            snapshot.eventType == SnapshotEventType.TRACK_CHANGE
        ) {
            handleTrackChangeFromOverlayLocked(snapshot)
            return
        }

        if (!snapshot.isLocalDevice || snapshot.eventType == SnapshotEventType.DEVICE_CHANGE) {
            abortOverlayToPassThroughLocked()
            return
        }

        if (snapshot.eventType == SnapshotEventType.SEEK ||
            snapshot.eventType == SnapshotEventType.USER_PAUSE
        ) {
            abortOverlayToPassThroughLocked()
            return
        }

        if (!snapshot.isPlaying) {
            if (awaitingInternalPauseEcho) {
                awaitingInternalPauseEcho = false
                tailPollsAwaitingPauseEcho = 0
                maybePrefetchNextLocked(snapshot)
                return
            }
            if (snapshot.eventType == SnapshotEventType.PLAY_PAUSE) {
                abortOverlayToPassThroughLocked()
                return
            }
            // Normal steady-state POLL while Spotify remains paused during tail playback.
            maybePrefetchNextLocked(snapshot)
            return
        }

        // snapshot.isPlaying == true while in PlayingTail
        if (awaitingInternalPauseEcho) {
            if (snapshot.eventType == SnapshotEventType.PLAY_PAUSE) {
                abortOverlayToPassThroughLocked()
                return
            }
            tailPollsAwaitingPauseEcho++
            if (tailPollsAwaitingPauseEcho > MAX_TAIL_POLLS_AWAITING_PAUSE_ECHO) {
                abortOverlayToPassThroughLocked()
            } else {
                maybePrefetchNextLocked(snapshot)
            }
            return
        }

        // Post-echo resume on Spotify while playing tail -> abort tail cleanly.
        abortOverlayToPassThroughLocked()
    }

    private suspend fun handleActiveLocked(snapshot: PlayerSnapshot, mapping: TrackMapping) {
        val trackId = snapshot.trackId
        if (trackId.isNullOrBlank() ||
            trackId != activeTrackId ||
            snapshot.eventType == SnapshotEventType.TRACK_CHANGE
        ) {
            handleTrackChangeFromOverlayLocked(snapshot)
            return
        }

        if (!snapshot.isLocalDevice) {
            abortOverlayToPassThroughLocked()
            return
        }

        if (!snapshot.isPlaying || snapshot.eventType == SnapshotEventType.USER_PAUSE) {
            if (!isOverlayPaused) {
                isOverlayPaused = true
                setPlaybackSpeedIfNeededLocked(SPEED_NORMAL)
                player.pause()
            }
            if (snapshot.eventType == SnapshotEventType.SEEK) {
                val expectedExoPos = (snapshot.positionMs + activeOffsetMs).coerceAtLeast(0L)
                seekOverlayDeduplicatedLocked(expectedExoPos)
            }
            maybePrefetchNextLocked(snapshot)
            return
        }

        if (isOverlayPaused) {
            isOverlayPaused = false
            muteNativeIfNeededLocked()
            player.play()
        }

        val expectedExoPos = (snapshot.positionMs + activeOffsetMs).coerceAtLeast(0L)
        if (snapshot.eventType == SnapshotEventType.SEEK) {
            seekOverlayDeduplicatedLocked(expectedExoPos)
        } else if (isPlayerReady && !isPlayerBuffering && !snapshot.isBuffering) {
            val exoPos = player.getCurrentPositionMs()
            val driftMs = expectedExoPos - exoPos
            val absDrift = abs(driftMs)
            val now = clockMs()
            when {
                absDrift > HARD_DRIFT_THRESHOLD_MS -> {
                    if (lastDriftSeekClockMs == Long.MIN_VALUE ||
                        (now - lastDriftSeekClockMs) >= DRIFT_SEEK_COOLDOWN_MS
                    ) {
                        setPlaybackSpeedIfNeededLocked(SPEED_NORMAL)
                        lastDriftSeekClockMs = now
                        player.seekTo(expectedExoPos)
                    } else {
                        setPlaybackSpeedIfNeededLocked(
                            if (driftMs > 0L) SPEED_NUDGE_FAST else SPEED_NUDGE_SLOW,
                        )
                    }
                }

                absDrift > SOFT_DRIFT_THRESHOLD_MS -> {
                    setPlaybackSpeedIfNeededLocked(
                        if (driftMs > 0L) SPEED_NUDGE_FAST else SPEED_NUDGE_SLOW,
                    )
                }

                absDrift <= SPEED_DEADBAND_MS -> {
                    setPlaybackSpeedIfNeededLocked(SPEED_NORMAL)
                }
            }
        } else {
            setPlaybackSpeedIfNeededLocked(SPEED_NORMAL)
        }

        if (snapshot.durationMs > 0L &&
            activeOriginalDurationMs > snapshot.durationMs + TAIL_WINDOW_MS &&
            snapshot.positionMs >= snapshot.durationMs - TAIL_WINDOW_MS
        ) {
            awaitingInternalPauseEcho = true
            tailPollsAwaitingPauseEcho = 0
            transitionStateLocked(OverlayState.PlayingTail(mapping))
            bridge.pauseNative()
            maybePrefetchNextLocked(snapshot)
            return
        }

        maybePrefetchNextLocked(snapshot)
    }

    private fun handlePassThroughLocked(snapshot: PlayerSnapshot) {
        val trackId = snapshot.trackId
        if (trackId.isNullOrBlank()) {
            currentObservedTrackId = null
            failedTrackInstanceId = null
            unmuteNativeIfNeededLocked()
            return
        }

        if (trackId != currentObservedTrackId ||
            snapshot.eventType == SnapshotEventType.TRACK_CHANGE
        ) {
            currentObservedTrackId = trackId
            failedTrackInstanceId = null
        }

        maybePrefetchNextLocked(snapshot)

        if (trackId == failedTrackInstanceId) {
            return
        }

        if (!snapshot.isPlaying) {
            return
        }

        val context = TrackContext(
            spotifyId = trackId,
            isrc = snapshot.isrc,
            isLocalDevice = snapshot.isLocalDevice,
            isNetworkAvailable = networkStatusProvider.isNetworkAvailable(),
            title = snapshot.title,
            artists = snapshot.artists,
            durationMs = snapshot.durationMs,
        )
        val resolution = trackResolver.resolveWithMapping(context)
        eventListener?.onActionResolved(trackId, resolution.action)

        when (val action = resolution.action) {
            is ResolveAction.RedirectNative -> {
                executeL0RedirectLocked(snapshot, trackId, action.explicitId)
            }

            is ResolveAction.StreamOverlay -> {
                val mapping = resolution.mapping ?: return
                activateStreamOverlayLocked(snapshot, action, mapping)
            }

            is ResolveAction.PassThrough -> {
                unmuteNativeIfNeededLocked()
            }
        }
    }

    private fun executeL0RedirectLocked(
        snapshot: PlayerSnapshot,
        sourceTrackId: String,
        explicitId: String,
    ) {
        pendingL0Redirect = PendingL0Redirect(
            sourceTrackId = sourceTrackId,
            explicitId = explicitId,
        )
        try {
            bridge.playTrackUri("spotify:track:$explicitId")
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            trackResolver.markExplicitFailed(explicitId)
            pendingL0Redirect = null
            eventListener?.onError(sourceTrackId, t)

            val fallbackContext = TrackContext(
                spotifyId = sourceTrackId,
                isrc = snapshot.isrc,
                isLocalDevice = snapshot.isLocalDevice,
                isNetworkAvailable = networkStatusProvider.isNetworkAvailable(),
                title = snapshot.title,
                artists = snapshot.artists,
                durationMs = snapshot.durationMs,
            )
            val fallback = trackResolver.resolveWithMapping(fallbackContext)
            eventListener?.onActionResolved(sourceTrackId, fallback.action)
            if (fallback.action is ResolveAction.StreamOverlay && fallback.mapping != null) {
                activateStreamOverlayLocked(snapshot, fallback.action, fallback.mapping)
            }
        }
    }

    private fun activateStreamOverlayLocked(
        snapshot: PlayerSnapshot,
        action: ResolveAction.StreamOverlay,
        mapping: TrackMapping,
    ) {
        val startPos = (snapshot.positionMs + action.offsetMs).coerceAtLeast(0L)
        activeTrackId = action.spotifyId
        activeOffsetMs = action.offsetMs
        activeOriginalDurationMs = action.originalDurationMs
        isOverlayPaused = false
        isPlayerReady = false
        isPlayerBuffering = true
        currentPlaybackSpeed = SPEED_NORMAL
        lastDriftSeekClockMs = Long.MIN_VALUE
        lastSeekEventClockMs = Long.MIN_VALUE
        lastSeekTargetMs = Long.MIN_VALUE
        awaitingInternalPauseEcho = false
        tailPollsAwaitingPauseEcho = 0

        muteNativeIfNeededLocked()
        transitionStateLocked(OverlayState.Active(mapping))
        try {
            player.prepareAndPlay(
                spotifyId = action.spotifyId,
                candidateUrls = action.candidateUrls,
                cacheKey = action.cacheKey,
                startPositionMs = startPos,
                playWhenReady = true,
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            failedTrackInstanceId = action.spotifyId
            abortOverlayToPassThroughLocked()
            eventListener?.onError(action.spotifyId, t)
        }
    }

    private fun maybePrefetchNextLocked(snapshot: PlayerSnapshot) {
        val nextId = snapshot.nextTrackId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (!snapshot.isLocalDevice || !networkStatusProvider.isNetworkAvailable()) return

        val index = manifestRepository.currentIndex
        val nextMapping = index.findMapping(
            spotifyId = nextId,
            isrc = snapshot.nextIsrc,
            title = snapshot.nextTitle,
            artists = snapshot.nextArtists,
            durationMs = 0L,
        ) ?: return
        if (nextMapping.isExplicitTwin(nextId)) {
            return
        }

        val explicitId = nextMapping.explicitId?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitId != null &&
            explicitId != nextId &&
            !trackResolver.isExplicitFailed(explicitId) &&
            bridge.isExplicitTrackAvailable(explicitId)
        ) {
            return
        }

        val urls = index.resolveUrls(nextMapping)
        if (urls.isEmpty()) return

        val cacheKey = nextMapping.cacheKey()
        if (cacheKey == lastPrefetchedCacheKey) return

        lastPrefetchedCacheKey = cacheKey
        player.prefetchNext(urls, cacheKey)
    }

    private fun handleTrackChangeFromOverlayLocked(snapshot: PlayerSnapshot) {
        val previousTrackId = activeTrackId
        val trackId = snapshot.trackId
        resetActiveOverlayPlaybackLocked()
        failedTrackInstanceId = null
        if (!trackId.isNullOrBlank() &&
            (trackId != previousTrackId || snapshot.eventType == SnapshotEventType.TRACK_CHANGE)
        ) {
            handlePassThroughLocked(snapshot)
        } else if (trackId.isNullOrBlank()) {
            currentObservedTrackId = null
        }
        if (activeTrackId == null) {
            unmuteNativeIfNeededLocked()
            if (_state.value != OverlayState.PassThrough) {
                transitionStateLocked(OverlayState.PassThrough)
            }
        }
    }

    private fun seekOverlayDeduplicatedLocked(targetPosMs: Long) {
        val now = clockMs()
        if (lastSeekEventClockMs != Long.MIN_VALUE &&
            (now - lastSeekEventClockMs) <= SEEK_DEDUP_WINDOW_MS &&
            abs(targetPosMs - lastSeekTargetMs) <= SEEK_DEDUP_TOLERANCE_MS
        ) {
            return
        }
        lastSeekEventClockMs = now
        lastSeekTargetMs = targetPosMs
        lastDriftSeekClockMs = now
        setPlaybackSpeedIfNeededLocked(SPEED_NORMAL)
        player.seekTo(targetPosMs)
    }

    private fun setPlaybackSpeedIfNeededLocked(speed: Float) {
        if (currentPlaybackSpeed != speed) {
            currentPlaybackSpeed = speed
            player.setPlaybackSpeed(speed)
        }
    }

    private fun resetActiveOverlayPlaybackLocked() {
        awaitingInternalPauseEcho = false
        tailPollsAwaitingPauseEcho = 0
        isOverlayPaused = false
        isPlayerReady = false
        isPlayerBuffering = false
        lastDriftSeekClockMs = Long.MIN_VALUE
        lastSeekEventClockMs = Long.MIN_VALUE
        lastSeekTargetMs = Long.MIN_VALUE
        activeTrackId = null
        activeOffsetMs = 0L
        activeOriginalDurationMs = 0L
        setPlaybackSpeedIfNeededLocked(SPEED_NORMAL)
        player.stop()
    }

    private fun abortOverlayToPassThroughLocked() {
        resetActiveOverlayPlaybackLocked()
        unmuteNativeIfNeededLocked()
        if (_state.value != OverlayState.PassThrough) {
            transitionStateLocked(OverlayState.PassThrough)
        }
    }

    private fun muteNativeIfNeededLocked() {
        if (!isNativeMuted) {
            isNativeMuted = true
            bridge.setNativeMuted(true, MUTE_FADE_MS)
        }
    }

    private fun unmuteNativeIfNeededLocked() {
        if (isNativeMuted) {
            isNativeMuted = false
            bridge.setNativeMuted(false, UNMUTE_FADE_MS)
        }
    }

    private fun transitionStateLocked(newState: OverlayState) {
        _state.value = newState
        eventListener?.onStateChanged(newState)
    }

    companion object {
        const val POLL_INTERVAL_MS: Long = 450L
        const val SOFT_DRIFT_THRESHOLD_MS: Long = 350L
        const val SPEED_DEADBAND_MS: Long = 120L
        const val HARD_DRIFT_THRESHOLD_MS: Long = 1800L
        const val DRIFT_THRESHOLD_MS: Long = HARD_DRIFT_THRESHOLD_MS
        const val READY_REALIGN_THRESHOLD_MS: Long = 350L
        const val DRIFT_SEEK_COOLDOWN_MS: Long = 3000L
        const val SEEK_DEDUP_WINDOW_MS: Long = 300L
        const val SEEK_DEDUP_TOLERANCE_MS: Long = 250L
        const val SPEED_NORMAL: Float = 1.0f
        const val SPEED_NUDGE_FAST: Float = 1.03f
        const val SPEED_NUDGE_SLOW: Float = 0.97f
        const val UNMUTE_FADE_MS: Long = 180L
        const val MUTE_FADE_MS: Long = 0L
        const val TAIL_WINDOW_MS: Long = 500L
        private const val L0_STABLE_POLLS = 10
        private const val L0_STABLE_POSITION_MS = 5000L
        private const val MAX_TAIL_POLLS_AWAITING_PAUSE_ECHO = 3
    }
}
