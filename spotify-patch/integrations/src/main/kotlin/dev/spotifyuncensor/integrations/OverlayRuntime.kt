package dev.spotifyuncensor.integrations

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import dev.spotifyuncensor.overlay.bridge.NetworkStatusProvider
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.player.OverlayCacheManager
import dev.spotifyuncensor.overlay.player.StreamOverlayPlayer
import dev.spotifyuncensor.overlay.resolver.TrackResolver
import dev.spotifyuncensor.overlay.sync.SyncController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import java.io.File

/**
 * Process-wide singleton managing the lifecycle of `overlay-core` components inside the
 * patched Spotify application process.
 */
object OverlayRuntime {
    const val DEFAULT_MANIFEST_URL: String =
        "https://raw.githubusercontent.com/hyn1xxx/spotifyuncensorpatch/manifest/manifest.json.gz"

    private const val MANIFEST_CACHE_DIR_NAME = "overlay_manifest"

    @Volatile
    private var initialized: Boolean = false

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
        val repository = ManifestRepository(
            cacheDir = manifestCacheDir,
            manifestUrl = manifestUrl,
            httpClient = client,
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
        )

        runtimeScope = scope
        httpClient = client
        manifestRepository = repository
        bridge = controlBridge
        trackResolver = resolver
        overlayPlayer = player
        syncController = controller
        initialized = true

        repository.refreshInBackground(scope)
        controller.start()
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
