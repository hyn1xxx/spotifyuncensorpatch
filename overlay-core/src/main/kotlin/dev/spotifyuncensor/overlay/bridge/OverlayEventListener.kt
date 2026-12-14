package dev.spotifyuncensor.overlay.bridge

import dev.spotifyuncensor.overlay.model.ManifestIndex
import dev.spotifyuncensor.overlay.model.OverlayState
import dev.spotifyuncensor.overlay.model.ResolveAction

/**
 * Optional observer callbacks for host integration, diagnostics, and UI status reporting.
 */
interface OverlayEventListener {
    fun onStateChanged(state: OverlayState) {}

    fun onActionResolved(spotifyId: String, action: ResolveAction) {}

    fun onError(spotifyId: String?, error: Throwable) {}

    fun onManifestUpdated(index: ManifestIndex) {}
}
