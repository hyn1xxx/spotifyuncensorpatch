package dev.spotifyuncensor.overlay.resolver

import dev.spotifyuncensor.overlay.bridge.SpotifyControlBridge
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.model.PassThroughReason
import dev.spotifyuncensor.overlay.model.ResolveAction
import dev.spotifyuncensor.overlay.model.TrackContext
import dev.spotifyuncensor.overlay.model.TrackMapping
import dev.spotifyuncensor.overlay.player.CacheStatusProvider
import java.util.concurrent.ConcurrentHashMap

/**
 * Combined resolution result carrying the selected [ResolveAction] along with the
 * snapshot-consistent [TrackMapping] used to produce it.
 */
data class TrackResolution(
    val action: ResolveAction,
    val mapping: TrackMapping?,
)

/**
 * Implements the strict resolution cascade: L0 (`RedirectNative`) -> L1 (`StreamOverlay`) -> `PassThrough`.
 */
class TrackResolver(
    private val manifestRepository: ManifestRepository,
    private val explicitAvailabilityChecker: (String) -> Boolean,
    private val cacheStatusProvider: CacheStatusProvider,
) {
    constructor(
        manifestRepository: ManifestRepository,
        bridge: SpotifyControlBridge,
        cacheStatusProvider: CacheStatusProvider,
    ) : this(
        manifestRepository = manifestRepository,
        explicitAvailabilityChecker = bridge::isExplicitTrackAvailable,
        cacheStatusProvider = cacheStatusProvider,
    )

    private val failedExplicitIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun markExplicitFailed(explicitId: String) {
        val normalized = explicitId.trim()
        if (normalized.isNotEmpty()) {
            failedExplicitIds.add(normalized)
        }
    }

    fun clearFailedExplicits() {
        failedExplicitIds.clear()
    }

    fun isExplicitFailed(explicitId: String): Boolean =
        failedExplicitIds.contains(explicitId.trim())

    fun resolve(context: TrackContext): ResolveAction =
        resolveWithMapping(context).action

    fun resolveWithMapping(context: TrackContext): TrackResolution {
        if (context.spotifyId.isBlank()) {
            return TrackResolution(
                action = ResolveAction.PassThrough(PassThroughReason.EMPTY_TRACK_ID),
                mapping = null,
            )
        }

        val index = manifestRepository.currentIndex
        val mapping = index.findMapping(
            spotifyId = context.spotifyId,
            isrc = context.isrc,
            title = context.title,
            artists = context.artists,
            durationMs = context.durationMs,
        )
            ?: return TrackResolution(
                action = ResolveAction.PassThrough(PassThroughReason.NOT_IN_MANIFEST),
                mapping = null,
            )

        // If clean and explicit twins share an ISRC, never overlay Spotify's official explicit track.
        if (mapping.isExplicitTwin(context.spotifyId)) {
            return TrackResolution(
                action = ResolveAction.PassThrough(PassThroughReason.ALREADY_EXPLICIT),
                mapping = mapping,
            )
        }

        // L0: Native explicit redirect works on both local device and Spotify Connect.
        val explicitId = mapping.explicitId?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitId != null &&
            explicitId != context.spotifyId &&
            !failedExplicitIds.contains(explicitId) &&
            explicitAvailabilityChecker(explicitId)
        ) {
            return TrackResolution(
                action = ResolveAction.RedirectNative(explicitId),
                mapping = mapping,
            )
        }

        // L1: Audio overlay requires local device playback.
        if (!context.isLocalDevice) {
            return TrackResolution(
                action = ResolveAction.PassThrough(PassThroughReason.NON_LOCAL_DEVICE),
                mapping = mapping,
            )
        }

        val candidateUrls = index.resolveUrls(mapping)
        if (candidateUrls.isEmpty()) {
            return TrackResolution(
                action = ResolveAction.PassThrough(PassThroughReason.NO_CANDIDATE_URLS),
                mapping = mapping,
            )
        }

        val cacheKey = mapping.cacheKey()
        if (!context.isNetworkAvailable && !cacheStatusProvider.isCachedLocally(cacheKey)) {
            return TrackResolution(
                action = ResolveAction.PassThrough(PassThroughReason.OFFLINE_UNCACHED),
                mapping = mapping,
            )
        }

        return TrackResolution(
            action = ResolveAction.StreamOverlay(
                spotifyId = context.spotifyId,
                candidateUrls = candidateUrls,
                cacheKey = cacheKey,
                offsetMs = mapping.offsetMs,
                originalDurationMs = mapping.durationMs,
            ),
            mapping = mapping,
        )
    }
}
