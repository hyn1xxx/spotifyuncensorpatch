package dev.spotifyuncensor.overlay.manifest

import dev.spotifyuncensor.overlay.bridge.OverlayEventListener
import dev.spotifyuncensor.overlay.model.ManifestIndex
import dev.spotifyuncensor.overlay.model.TrackMapping
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages fetching, ETag conditional validation (`304 Not Modified`), atomic disk caching,
 * and thread-safe in-memory lookup of [ManifestIndex].
 */
class ManifestRepository(
    private val cacheDir: File,
    private val manifestUrl: String,
    private val httpClient: OkHttpClient,
    private val parser: ManifestParser = ManifestParser(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val eventListener: OverlayEventListener? = null,
    cacheFileName: String = DEFAULT_CACHE_FILE_NAME,
) {
    private val cacheFile = File(cacheDir, cacheFileName)
    private val etagFile = File(cacheDir, "$cacheFileName.etag")

    private val indexRef = AtomicReference(ManifestIndex.EMPTY)
    private val hasLoadedValidManifest = AtomicBoolean(false)
    private val _indexFlow = MutableStateFlow(ManifestIndex.EMPTY)
    private val refreshMutex = Mutex()

    val indexFlow: StateFlow<ManifestIndex> = _indexFlow.asStateFlow()
    val currentIndex: ManifestIndex
        get() = indexRef.get()

    init {
        loadFromCache()
    }

    /**
     * Attempts to load any previously persisted manifest cache file into memory.
     * Returns `true` if a valid cached index was loaded.
     */
    fun loadFromCache(): Boolean {
        if (!cacheFile.exists() || !cacheFile.isFile) {
            return false
        }
        return try {
            val bytes = cacheFile.readBytes()
            val manifest = parser.parse(bytes)
            val index = ManifestIndex.fromManifest(manifest)
            applyIndex(index)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Performs an HTTP conditional fetch against [manifestUrl] using stored ETag when available.
     * Preserves the last valid [ManifestIndex] on `304 Not Modified`, network errors, or parse errors.
     */
    suspend fun refresh(force: Boolean = false): Result<ManifestIndex> = refreshMutex.withLock {
        withContext(ioDispatcher) {
            try {
                val requestBuilder = Request.Builder()
                    .url(manifestUrl)
                    .get()

                val cachedEtag = if (!force && hasLoadedValidManifest.get()) readEtag() else null
                if (cachedEtag != null) {
                    requestBuilder.header("If-None-Match", cachedEtag)
                }

                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.code == HTTP_NOT_MODIFIED) {
                        val responseEtag = response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                        if (responseEtag != null) {
                            writeAtomically(etagFile, responseEtag.toByteArray(Charsets.UTF_8))
                        }
                        return@withContext Result.success(indexRef.get())
                    }

                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            IOException("Manifest fetch failed with HTTP ${response.code}"),
                        )
                    }

                    val bodyBytes = response.body?.bytes()
                    if (bodyBytes == null || bodyBytes.isEmpty()) {
                        return@withContext Result.failure(
                            IOException("Manifest response body was empty"),
                        )
                    }

                    val manifest = parser.parse(bodyBytes)
                    val newIndex = ManifestIndex.fromManifest(manifest)

                    writeAtomically(cacheFile, bodyBytes)
                    val newEtag = response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                    if (newEtag != null) {
                        writeAtomically(etagFile, newEtag.toByteArray(Charsets.UTF_8))
                    } else if (etagFile.exists()) {
                        etagFile.delete()
                    }

                    applyIndex(newIndex)
                    eventListener?.onManifestUpdated(newIndex)
                    Result.success(newIndex)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Result.failure(t)
            }
        }
    }

    fun refreshInBackground(scope: CoroutineScope, force: Boolean = false): Job =
        scope.launch(ioDispatcher) {
            refresh(force)
        }

    @JvmOverloads
    fun findMapping(
        spotifyId: String,
        isrc: String?,
        title: String? = null,
        artists: List<String> = emptyList(),
        durationMs: Long = 0L,
    ): TrackMapping? =
        indexRef.get().findMapping(
            spotifyId = spotifyId,
            isrc = isrc,
            title = title,
            artists = artists,
            durationMs = durationMs,
        )

    fun resolveUrls(mapping: TrackMapping): List<String> =
        indexRef.get().resolveUrls(mapping)

    fun updateIndex(index: ManifestIndex) {
        applyIndex(index)
    }

    private fun applyIndex(index: ManifestIndex) {
        indexRef.set(index)
        _indexFlow.value = index
        hasLoadedValidManifest.set(true)
    }

    private fun readEtag(): String? {
        if (!etagFile.exists() || !etagFile.isFile) return null
        return try {
            etagFile.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeAtomically(target: File, content: ByteArray) {
        val parent = target.parentFile ?: cacheDir
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Failed to create cache directory: ${parent.absolutePath}")
        }
        val tmpFile = File.createTempFile("${target.name}.", ".tmp", parent)
        try {
            tmpFile.writeBytes(content)
            try {
                Files.move(
                    tmpFile.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
    }

    companion object {
        private const val DEFAULT_CACHE_FILE_NAME = "overlay_manifest.cache"
        private const val HTTP_NOT_MODIFIED = 304
    }
}
