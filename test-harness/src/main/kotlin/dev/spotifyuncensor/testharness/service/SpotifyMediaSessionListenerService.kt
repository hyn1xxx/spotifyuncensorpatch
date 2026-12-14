package dev.spotifyuncensor.testharness.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LiveSpotifySessionSnapshot(
    val packageName: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val mediaId: String?,
    val durationMs: Long,
    val playbackState: Int,
    val positionMs: Long,
    val lastPositionUpdateTimeMs: Long,
    val playbackSpeed: Float,
    val isBuffering: Boolean,
) {
    fun estimatedPositionMs(nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime()): Long {
        if (playbackState != PlaybackState.STATE_PLAYING || lastPositionUpdateTimeMs <= 0L) {
            return positionMs.coerceAtLeast(0L)
        }
        val delta = (nowElapsedRealtimeMs - lastPositionUpdateTimeMs).coerceAtLeast(0L)
        val estimated = positionMs + (delta * playbackSpeed).toLong()
        return if (durationMs > 0L) estimated.coerceIn(0L, durationMs) else estimated.coerceAtLeast(0L)
    }

    fun playbackStateLabel(): String = when (playbackState) {
        PlaybackState.STATE_PLAYING -> "PLAYING"
        PlaybackState.STATE_PAUSED -> "PAUSED"
        PlaybackState.STATE_BUFFERING -> "BUFFERING"
        PlaybackState.STATE_STOPPED -> "STOPPED"
        PlaybackState.STATE_CONNECTING -> "CONNECTING"
        PlaybackState.STATE_SKIPPING_TO_NEXT -> "SKIPPING_NEXT"
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> "SKIPPING_PREV"
        PlaybackState.STATE_ERROR -> "ERROR"
        else -> "STATE($playbackState)"
    }
}

/**
 * Optional [NotificationListenerService] observing active `com.spotify.music` [MediaController]
 * metadata and playback state on a live device for timing and buffering verification.
 */
class SpotifyMediaSessionListenerService : NotificationListenerService() {

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeSpotifyController: MediaController? = null

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            publishFromController(activeSpotifyController)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            publishFromController(activeSpotifyController)
        }

        override fun onSessionDestroyed() {
            unbindSpotifyController()
            _latestSession.value = null
        }
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            bindSpotifyController(controllers)
        }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _listenerConnected.value = true
        val manager = getSystemService(MediaSessionManager::class.java)
        mediaSessionManager = manager
        val component = ComponentName(this, SpotifyMediaSessionListenerService::class.java)
        try {
            manager?.addOnActiveSessionsChangedListener(sessionsChangedListener, component)
            bindSpotifyController(manager?.getActiveSessions(component))
        } catch (_: SecurityException) {
            _latestSession.value = null
        }
    }

    override fun onListenerDisconnected() {
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        } catch (_: Throwable) {
        }
        unbindSpotifyController()
        mediaSessionManager = null
        _listenerConnected.value = false
        _latestSession.value = null
        super.onListenerDisconnected()
    }

    private fun bindSpotifyController(controllers: List<MediaController>?) {
        val spotifyController = controllers?.firstOrNull { it.packageName == SPOTIFY_PACKAGE_NAME }
        if (spotifyController?.sessionToken == activeSpotifyController?.sessionToken &&
            spotifyController != null
        ) {
            publishFromController(spotifyController)
            return
        }
        unbindSpotifyController()
        activeSpotifyController = spotifyController
        spotifyController?.registerCallback(controllerCallback)
        publishFromController(spotifyController)
    }

    private fun unbindSpotifyController() {
        activeSpotifyController?.let { controller ->
            try {
                controller.unregisterCallback(controllerCallback)
            } catch (_: Throwable) {
            }
        }
        activeSpotifyController = null
    }

    private fun publishFromController(controller: MediaController?) {
        if (controller == null) {
            _latestSession.value = null
            return
        }
        val state = controller.playbackState
        val metadata = controller.metadata
        val playbackCode = state?.state ?: PlaybackState.STATE_NONE
        _latestSession.value = LiveSpotifySessionSnapshot(
            packageName = controller.packageName,
            title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE),
            artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST),
            album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM),
            mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
            durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
            playbackState = playbackCode,
            positionMs = state?.position ?: 0L,
            lastPositionUpdateTimeMs = state?.lastPositionUpdateTime ?: 0L,
            playbackSpeed = state?.playbackSpeed ?: 1.0f,
            isBuffering = playbackCode == PlaybackState.STATE_BUFFERING,
        )
    }

    companion object {
        const val SPOTIFY_PACKAGE_NAME = "com.spotify.music"

        private val _listenerConnected = MutableStateFlow(false)
        val listenerConnected: StateFlow<Boolean> = _listenerConnected.asStateFlow()

        private val _latestSession = MutableStateFlow<LiveSpotifySessionSnapshot?>(null)
        val latestSession: StateFlow<LiveSpotifySessionSnapshot?> = _latestSession.asStateFlow()

        fun hasNotificationAccess(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            val componentName = ComponentName(context, SpotifyMediaSessionListenerService::class.java)
                .flattenToString()
            return enabled.split(':').any { it.equals(componentName, ignoreCase = true) }
        }

        fun createNotificationListenerSettingsIntent(): Intent =
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
