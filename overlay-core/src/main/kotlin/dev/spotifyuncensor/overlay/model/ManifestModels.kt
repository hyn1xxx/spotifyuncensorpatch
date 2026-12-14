package dev.spotifyuncensor.overlay.model

import java.util.Locale

/**
 * Raw manifest payload parsed from the remote JSON index.
 */
data class OverlayManifest(
    val version: Int,
    val generatedAt: String? = null,
    val mirrors: List<String>,
    val tracks: List<TrackMapping>,
) {
    constructor(
        version: Int,
        mirrors: List<String>,
        tracks: List<TrackMapping>,
    ) : this(
        version = version,
        generatedAt = null,
        mirrors = mirrors,
        tracks = tracks,
    )
}

/**
 * Single mapping between a censored Spotify track and its uncensored sources.
 *
 * Sign convention: `exo_pos_ms = spotify_pos_ms + offsetMs`.
 */
data class TrackMapping(
    val id: String,
    val isrc: String? = null,
    val explicitId: String? = null,
    val mirrorIndices: List<Int> = emptyList(),
    val file: String,
    val offsetMs: Long = 0L,
    val durationMs: Long = 0L,
    val needsOffsetReview: Boolean = false,
    val title: String? = null,
    val artists: List<String> = emptyList(),
) {
    /**
     * Canonical cache key shared between playback and background prefetching.
     */
    fun cacheKey(): String = "uncensor:$id:$file"

    /**
     * Returns `true` when [spotifyId] is already the explicit twin of a different clean [id]
     * (for example, when clean and explicit twins share an ISRC).
     */
    fun isExplicitTwin(spotifyId: String): Boolean {
        val explicit = explicitId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return explicit == spotifyId && id != spotifyId
    }
}

/**
 * Indexed lookup view over [OverlayManifest] supporting Spotify track ID, ISRC, and
 * normalized `(title, artists, durationMs)` metadata fallback matching.
 */
data class ManifestIndex(
    val version: Int,
    val mirrors: List<String>,
    val tracks: List<TrackMapping>,
    val bySpotifyId: Map<String, TrackMapping>,
    val byIsrc: Map<String, TrackMapping>,
) {
    private val byNormalizedArtist: Map<String, List<TrackMapping>> by lazy {
        TrackMetadataMatcher.buildArtistIndex(tracks)
    }

    /**
     * Resolves a [TrackMapping] by primary [spotifyId], falling back to case-insensitive [isrc]
     * matching for track relinking, and finally normalized `(title, artists, durationMs)` metadata.
     */
    @JvmOverloads
    fun findMapping(
        spotifyId: String,
        isrc: String?,
        title: String? = null,
        artists: List<String> = emptyList(),
        durationMs: Long = 0L,
    ): TrackMapping? {
        if (spotifyId.isNotBlank()) {
            bySpotifyId[spotifyId]?.let { return it }
        }
        val normalizedIsrc = normalizeIsrc(isrc)
        if (normalizedIsrc != null) {
            byIsrc[normalizedIsrc]?.let { return it }
            // Support indices constructed directly with unnormalized ISRC keys.
            byIsrc.entries.firstOrNull { (key, _) ->
                key.equals(normalizedIsrc, ignoreCase = true)
            }?.value?.let { return it }
        }
        return TrackMetadataMatcher.findBestMatch(
            byNormalizedArtist = byNormalizedArtist,
            title = title,
            artists = artists,
            durationMs = durationMs,
        )
    }

    /**
     * Expands [TrackMapping.mirrorIndices] and [TrackMapping.file] into ordered candidate URLs.
     */
    fun resolveUrls(mapping: TrackMapping): List<String> {
        val rawFile = mapping.file.trim()
        if (rawFile.isEmpty()) return emptyList()
        if (rawFile.startsWith("http://", ignoreCase = true) ||
            rawFile.startsWith("https://", ignoreCase = true)
        ) {
            return listOf(rawFile)
        }
        val cleanFile = rawFile.trimStart('/')
        if (cleanFile.isEmpty()) return emptyList()
        return mapping.mirrorIndices.mapNotNull { mirrorIndex ->
            val base = mirrors.getOrNull(mirrorIndex)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val normalizedBase = if (base.endsWith('/')) base else "$base/"
            "$normalizedBase$cleanFile"
        }.distinct()
    }

    companion object {
        val EMPTY = ManifestIndex(
            version = 0,
            mirrors = emptyList(),
            tracks = emptyList(),
            bySpotifyId = emptyMap(),
            byIsrc = emptyMap(),
        )

        fun fromManifest(manifest: OverlayManifest): ManifestIndex {
            val bySpotifyId = LinkedHashMap<String, TrackMapping>(manifest.tracks.size)
            val byIsrc = LinkedHashMap<String, TrackMapping>(manifest.tracks.size)
            for (track in manifest.tracks) {
                if (track.id.isNotBlank()) {
                    bySpotifyId.putIfAbsent(track.id, track)
                }
                val normalizedIsrc = normalizeIsrc(track.isrc)
                if (normalizedIsrc != null) {
                    byIsrc.putIfAbsent(normalizedIsrc, track)
                }
            }
            return ManifestIndex(
                version = manifest.version,
                mirrors = manifest.mirrors,
                tracks = manifest.tracks,
                bySpotifyId = bySpotifyId,
                byIsrc = byIsrc,
            )
        }

        internal fun normalizeIsrc(isrc: String?): String? =
            isrc?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)
    }
}
