package dev.spotifyuncensor.overlay.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

/**
 * Checks whether an uncensored track stream has a complete cached entry on disk.
 */
fun interface CacheStatusProvider {
    fun isCachedLocally(cacheKey: String): Boolean
}

/**
 * Strict process-wide singleton manager for Media3 [SimpleCache] used by both
 * [StreamOverlayPlayer] playback and background `CacheWriter` prefetching.
 */
@OptIn(UnstableApi::class)
class OverlayCacheManager(context: Context) : CacheStatusProvider {

    private val appContext: Context = context.applicationContext

    fun getCache(): SimpleCache = getOrCreateCache(appContext)

    override fun isCachedLocally(cacheKey: String): Boolean =
        isCacheEntryComplete(getCache(), cacheKey)

    companion object {
        const val CACHE_DIR_NAME = "overlay_stream_cache"
        const val MAX_CACHE_BYTES: Long = 100L * 1024L * 1024L

        @Volatile
        private var cacheInstance: SimpleCache? = null

        @Synchronized
        fun getOrCreateCache(context: Context): SimpleCache {
            cacheInstance?.let { return it }
            val appContext = context.applicationContext
            val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
            val databaseProvider = StandaloneDatabaseProvider(appContext)
            val evictor = LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES)
            return SimpleCache(cacheDir, evictor, databaseProvider).also {
                cacheInstance = it
            }
        }

        /**
         * Verifies that the cache entry has a known positive total length and full byte-span
         * coverage from offset 0 through the entire content length.
         */
        internal fun isCacheEntryComplete(cache: Cache, cacheKey: String): Boolean {
            if (cacheKey.isBlank()) return false
            val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))
            if (contentLength <= 0L) return false
            return cache.isCached(cacheKey, 0L, contentLength)
        }
    }
}
