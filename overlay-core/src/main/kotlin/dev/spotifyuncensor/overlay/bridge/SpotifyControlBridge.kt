package dev.spotifyuncensor.overlay.bridge

import dev.spotifyuncensor.overlay.model.PlayerSnapshot

/**
 * Abstraction over Spotify runtime hooks so [dev.spotifyuncensor.overlay] has zero direct dependency
 * on obfuscated Spotify classes or ReVanced bytecode patches.
 */
interface SpotifyControlBridge {
    fun getCurrentSnapshot(): PlayerSnapshot?

    fun setNativeMuted(muted: Boolean, fadeMs: Long = 0L)

    fun pauseNative()

    fun skipToNext()

    fun playTrackUri(uri: String)

    fun isExplicitTrackAvailable(explicitId: String): Boolean
}
