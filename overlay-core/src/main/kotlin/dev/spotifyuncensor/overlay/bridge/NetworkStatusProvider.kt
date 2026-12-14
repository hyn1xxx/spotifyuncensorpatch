package dev.spotifyuncensor.overlay.bridge

/**
 * Reports whether active internet connectivity is currently available for streaming/prefetching.
 */
fun interface NetworkStatusProvider {
    fun isNetworkAvailable(): Boolean
}
