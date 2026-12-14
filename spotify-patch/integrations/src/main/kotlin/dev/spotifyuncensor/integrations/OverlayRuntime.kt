package dev.spotifyuncensor.integrations

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.util.Log
import dev.spotifyuncensor.overlay.bridge.NetworkStatusProvider
import dev.spotifyuncensor.overlay.bridge.OverlayEventListener
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.model.ManifestIndex
import dev.spotifyuncensor.overlay.model.OverlayState
import dev.spotifyuncensor.overlay.model.ResolveAction
import dev.spotifyuncensor.overlay.player.OverlayCacheManager
import dev.spotifyuncensor.overlay.player.StreamOverlayPlayer
import dev.spotifyuncensor.overlay.resolver.TrackResolver
import dev.spotifyuncensor.overlay.sync.SyncController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

/**
 * Process-wide singleton managing the lifecycle of `overlay-core` components inside the
 * patched Spotify application process.
 */
object OverlayRuntime {
    const val DEFAULT_MANIFEST_URL: String =
        "https://raw.githubusercontent.com/hyn1xxx/spotifyuncensorpatch/manifest/manifest.json.gz"

    internal const val LOG_TAG: String = "SpotifyUncensor"
    internal const val EMPTY_MANIFEST_RETRY_COOLDOWN_MS: Long = 30_000L
    private const val MANIFEST_CACHE_DIR_NAME = "overlay_manifest"

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var lastManifestRefreshAttemptMs: Long = Long.MIN_VALUE

    private val refreshThrottleLock = Any()

    @Volatile
    private var runtimeScope: CoroutineScope? = null

    @Volatile
    private var httpClient: OkHttpClient? = null

    @Volatile
    private var manifestRepository: ManifestRepository? = null

    @Volatile
    private var bridge: SpotifyPatchBridge? = null

    @Volatile
    private var trackResolver: TrackResolver? = null

    @Volatile
    private var overlayPlayer: StreamOverlayPlayer? = null

    @Volatile
    private var syncController: SyncController? = null

    val isInitialized: Boolean
        get() = initialized

    @JvmStatic
    @JvmOverloads
    @Synchronized
    fun init(
        context: Context,
        manifestUrl: String = DEFAULT_MANIFEST_URL,
    ) {
        if (initialized) return

        val appContext = context.applicationContext ?: context
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = StreamOverlayPlayer.createOkHttpClient()
        val cacheManager = OverlayCacheManager(appContext)
        val manifestCacheDir = File(appContext.cacheDir, MANIFEST_CACHE_DIR_NAME)
        val eventListener = createRuntimeEventListener()
        val repository = ManifestRepository(
            cacheDir = manifestCacheDir,
            manifestUrl = manifestUrl,
            httpClient = client,
            eventListener = eventListener,
        )
        val controlBridge = SpotifyPatchBridge(fadeScope = scope)
        SpotifyPatchHooks.attachRuntimeBridge(controlBridge)
        val resolver = TrackResolver(
            manifestRepository = repository,
            bridge = controlBridge,
            cacheStatusProvider = cacheManager,
        )
        val player = StreamOverlayPlayer(
            context = appContext,
            playerLooper = Looper.getMainLooper(),
            cache = OverlayCacheManager.getOrCreateCache(appContext),
            okHttpClient = client,
        )
        val networkStatusProvider = NetworkStatusProvider {
            isNetworkAvailable(appContext)
        }
        val controller = SyncController(
            bridge = controlBridge,
            player = player,
            trackResolver = resolver,
            manifestRepository = repository,
            networkStatusProvider = networkStatusProvider,
            scope = scope,
            eventListener = eventListener,
        )

        runtimeScope = scope
        httpClient = client
        manifestRepository = repository
        bridge = controlBridge
        trackResolver = resolver
        overlayPlayer = player
        syncController = controller
        initialized = true
        synchronized(refreshThrottleLock) {
            lastManifestRefreshAttemptMs = System.currentTimeMillis()
        }

        logInfo("OverlayRuntime.init(url=$manifestUrl, cachedTracks=${repository.currentIndex.tracks.size})")
        triggerManifestRefresh(repository, scope, reason = "startup")
        controller.start()
    }

    internal fun maybeRetryEmptyManifestRefresh(nowMs: Long = System.currentTimeMillis()): Boolean {
        val repository = manifestRepository ?: return false
        val scope = runtimeScope ?: return false
        if (repository.currentIndex.tracks.isNotEmpty()) {
            return false
        }
        val shouldAttempt = synchronized(refreshThrottleLock) {
            val prev = lastManifestRefreshAttemptMs
            if (prev != Long.MIN_VALUE && (nowMs - prev) < EMPTY_MANIFEST_RETRY_COOLDOWN_MS) {
                false
            } else {
                lastManifestRefreshAttemptMs = nowMs
                true
            }
        }
        if (!shouldAttempt) return false

        logInfo("Manifest index is empty; retrying background refresh")
        triggerManifestRefresh(repository, scope, reason = "empty_index_retry")
        return true
    }

    private fun triggerManifestRefresh(
        repository: ManifestRepository,
        scope: CoroutineScope,
        reason: String,
    ) {
        scope.launch {
            val forceRefresh = repository.currentIndex.tracks.isEmpty()
            val result = repository.refresh(force = forceRefresh)
            result.fold(
                onSuccess = { index ->
                    logInfo(
                        "Manifest refresh [$reason] OK: ${index.tracks.size} tracks, ${index.mirrors.size} mirrors",
                    )
                },
                onFailure = { error ->
                    logWarn("Manifest refresh [$reason] failed: ${error.message ?: error.javaClass.simpleName}", error)
                },
            )
        }
    }

    private fun createRuntimeEventListener(): OverlayEventListener = object : OverlayEventListener {
        override fun onManifestUpdated(index: ManifestIndex) {
            logInfo("Manifest updated: ${index.tracks.size} tracks, ${index.mirrors.size} mirrors")
        }

        override fun onActionResolved(spotifyId: String, action: ResolveAction) {
            logInfo("Resolved $spotifyId -> $action")
        }

        override fun onStateChanged(state: OverlayState) {
            logInfo("FSM -> $state")
        }

        override fun onError(spotifyId: String?, error: Throwable) {
            logWarn("Overlay error ($spotifyId): ${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    internal fun logInfo(message: String) {
        try {
            Log.i(LOG_TAG, message)
        } catch (_: Throwable) {
            // Ignored under pure JVM unit tests where android.util.Log is unmocked.
        }
    }

    internal fun logWarn(message: String, error: Throwable? = null) {
        try {
            if (error != null) {
                Log.w(LOG_TAG, message, error)
            } else {
                Log.w(LOG_TAG, message)
            }
        } catch (_: Throwable) {
            // Ignored under pure JVM unit tests where android.util.Log is unmocked.
        }
    }

    @Synchronized
    internal fun initForTesting(
        bridge: SpotifyPatchBridge,
        trackResolver: TrackResolver,
        syncController: SyncController?,
        manifestRepository: ManifestRepository? = null,
        scope: CoroutineScope? = null,
    ) {
        this.bridge = bridge
        this.trackResolver = trackResolver
        this.syncController = syncController
        this.manifestRepository = manifestRepository
        this.runtimeScope = scope
        this.initialized = true
    }

    @Synchronized
    internal fun resetForTesting() {
        syncController?.stop()
        overlayPlayer?.release()
        runtimeScope?.cancel()
        syncController = null
        overlayPlayer = null
        trackResolver = null
        bridge = null
        manifestRepository = null
        httpClient = null
        runtimeScope = null
        synchronized(refreshThrottleLock) {
            lastManifestRefreshAttemptMs = Long.MIN_VALUE
        }
        initialized = false
    }

    fun getBridgeOrNull(): SpotifyPatchBridge? = bridge

    fun getTrackResolverOrNull(): TrackResolver? = trackResolver

    fun getSyncControllerOrNull(): SyncController? = syncController

    fun getManifestRepositoryOrNull(): ManifestRepository? = manifestRepository

    private fun isNetworkAvailable(context: Context): Boolean {
        return try {
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager ?: return true
            val activeNetwork = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork)
                ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }
}
