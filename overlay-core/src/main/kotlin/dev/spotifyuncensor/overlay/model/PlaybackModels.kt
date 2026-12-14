package dev.spotifyuncensor.overlay.model

/**
 * Origin of a [PlayerSnapshot] delivered to [dev.spotifyuncensor.overlay.sync.SyncController].
 */
enum class SnapshotEventType {
    POLL,
    SEEK,
    PLAY_PAUSE,
    USER_PAUSE,
    TRACK_CHANGE,
    DEVICE_CHANGE,
}

/**
 * Point-in-time snapshot of Spotify playback state observed through [dev.spotifyuncensor.overlay.bridge.SpotifyControlBridge].
 */
data class PlayerSnapshot(
    val trackId: String?,
    val isrc: String? = null,
    val nextTrackId: String? = null,
    val nextIsrc: String? = null,
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val isLocalDevice: Boolean = true,
    val eventType: SnapshotEventType = SnapshotEventType.POLL,
    val title: String? = null,
    val artists: List<String> = emptyList(),
    val nextTitle: String? = null,
    val nextArtists: List<String> = emptyList(),
    val isExplicit: Boolean? = null,
    val isBuffering: Boolean = false,
)

/**
 * Minimal track context passed into [dev.spotifyuncensor.overlay.resolver.TrackResolver].
 */
data class TrackContext(
    val spotifyId: String,
    val isrc: String? = null,
    val isLocalDevice: Boolean = true,
    val isNetworkAvailable: Boolean = true,
    val title: String? = null,
    val artists: List<String> = emptyList(),
    val durationMs: Long = 0L,
)

/**
 * Reason why uncensor overlay did not activate for a track.
 */
enum class PassThroughReason {
    EMPTY_TRACK_ID,
    NOT_IN_MANIFEST,
    ALREADY_EXPLICIT,
    NON_LOCAL_DEVICE,
    NO_CANDIDATE_URLS,
    OFFLINE_UNCACHED,
}

/**
 * Resolution output from L0 -> L1 -> PassThrough cascade.
 */
sealed interface ResolveAction {
    data class RedirectNative(val explicitId: String) : ResolveAction

    data class StreamOverlay(
        val spotifyId: String,
        val candidateUrls: List<String>,
        val cacheKey: String,
        val offsetMs: Long,
        val originalDurationMs: Long,
    ) : ResolveAction

    data class PassThrough(val reason: PassThroughReason) : ResolveAction
}

/**
 * High-level state of the overlay synchronization state machine.
 */
sealed interface OverlayState {
    data object PassThrough : OverlayState
    data class Active(val mapping: TrackMapping) : OverlayState
    data class PlayingTail(val mapping: TrackMapping) : OverlayState
}
