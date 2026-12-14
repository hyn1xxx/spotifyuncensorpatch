package dev.spotifyuncensor.overlay.manifest

import dev.spotifyuncensor.overlay.bridge.OverlayEventListener
import dev.spotifyuncensor.overlay.model.ManifestIndex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

class ManifestRepositoryTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private val parser = ManifestParser()

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `parser supports modern mirror_indices and null fields cleanly`() {
        val json = """
            {
              "version": 2,
              "generated_at": "2026-12-14T00:00:00Z",
              "mirrors": [
                "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/main/",
                "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_01@main"
              ],
              "tracks": [
                {
                  "id": "track_1",
                  "isrc": "ruab12345678",
                  "explicit_id": null,
                  "mirror_indices": [0, 1],
                  "file": "tracks/105355119",
                  "offset_ms": 140,
                  "duration_ms": 194200,
                  "needs_offset_review": false,
                  "title": "Огонь",
                  "artists": ["Артист Один", "Гость"]
                }
              ]
            }
        """.trimIndent()

        val manifest = parser.parse(json)
        assertEquals(2, manifest.version)
        assertEquals("2026-12-14T00:00:00Z", manifest.generatedAt)
        assertEquals(1, manifest.tracks.size)

        val track = manifest.tracks[0]
        assertEquals("track_1", track.id)
        assertEquals("ruab12345678", track.isrc)
        assertNull(track.explicitId)
        assertEquals(listOf(0, 1), track.mirrorIndices)
        assertEquals("tracks/105355119", track.file)
        assertEquals(140L, track.offsetMs)
        assertEquals(194200L, track.durationMs)
        assertFalse(track.needsOffsetReview)
        assertEquals("Огонь", track.title)
        assertEquals(listOf("Артист Один", "Гость"), track.artists)

        val index = ManifestIndex.fromManifest(manifest)
        assertEquals(track, index.findMapping("track_1", null))
        assertEquals(track, index.findMapping("relinked_track_99", "RUAB12345678"))
        assertEquals(
            track,
            index.findMapping(
                spotifyId = "unmapped_id",
                isrc = null,
                title = "Огонь (feat. Гость)",
                artists = listOf("Артист Один"),
                durationMs = 194200L,
            ),
        )
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/main/tracks/105355119",
                "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_01@main/tracks/105355119",
            ),
            index.resolveUrls(track),
        )
    }

    @Test
    fun `parser supports legacy mirror_idx field`() {
        val json = """
            {
              "version": 1,
              "mirrors": ["https://mirror.example/base/"],
              "tracks": [
                {
                  "id": "legacy_track",
                  "mirror_idx": 0,
                  "file": "tracks/999",
                  "offset_ms": -250,
                  "duration_ms": 200000,
                  "needs_offset_review": true
                }
              ]
            }
        """.trimIndent()

        val manifest = parser.parse(json)
        val track = manifest.tracks.single()
        assertEquals(listOf(0), track.mirrorIndices)
        assertEquals(-250L, track.offsetMs)
        assertTrue(track.needsOffsetReview)
    }

    @Test
    fun `parser transparently decompresses gzipped bytes by magic header`() {
        val json = """
            {
              "version": 1,
              "mirrors": ["https://cdn.example/"],
              "tracks": [
                {
                  "id": "gzip_track",
                  "isrc": "USRC17607839",
                  "explicit_id": "exp_123",
                  "mirror_indices": [0],
                  "file": "tracks/42",
                  "offset_ms": 0,
                  "duration_ms": 180000
                }
              ]
            }
        """.trimIndent()

        val gzipped = gzip(json.toByteArray(Charsets.UTF_8))
        val manifest = parser.parse(gzipped)
        assertEquals("gzip_track", manifest.tracks.single().id)
        assertEquals("exp_123", manifest.tracks.single().explicitId)
    }

    @Test
    fun `parser throws JSONException on invalid payloads`() {
        assertThrows<JSONException> { parser.parse(byteArrayOf()) }
        assertThrows<JSONException> { parser.parse("   ") }
        assertThrows<JSONException> { parser.parse("""{"version":1}""") }
        assertThrows<JSONException> { parser.parse("""{"version":1,"tracks":[{"file":"x"}]}""") }
    }

    @Test
    fun `repository fetches manifest stores etag handles 304 and preserves last valid index on errors`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cacheDir = tempDir.toFile()
        var callbackCount = 0
        val listener = object : OverlayEventListener {
            override fun onManifestUpdated(index: ManifestIndex) {
                callbackCount++
            }
        }
        val repo = ManifestRepository(
            cacheDir = cacheDir,
            manifestUrl = server.url("/manifest.json").toString(),
            httpClient = client,
            parser = parser,
            ioDispatcher = dispatcher,
            eventListener = listener,
        )

        val validBody = """
            {
              "version": 1,
              "mirrors": ["https://m0.example/"],
              "tracks": [
                {
                  "id": "sp_1",
                  "isrc": "AbCd1234",
                  "mirror_indices": [0],
                  "file": "tracks/111",
                  "offset_ms": 50,
                  "duration_ms": 150000
                }
              ]
            }
        """.trimIndent()

        // 1. Initial fetch -> 200 OK + ETag
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", "\"etag-v1\"")
                .setBody(validBody),
        )

        val firstResult = repo.refresh()
        assertTrue(firstResult.isSuccess)
        assertEquals(1, callbackCount)
        assertNotNull(repo.findMapping("sp_1", null))
        assertNotNull(repo.findMapping("unknown", "abcd1234"))
        assertEquals(1, repo.indexFlow.value.tracks.size)
        assertEquals("\"etag-v1\"", File(cacheDir, "overlay_manifest.cache.etag").readText())

        val req1 = server.takeRequest()
        assertNull(req1.getHeader("If-None-Match"))

        // 2. Second fetch -> sends If-None-Match, receives 304 Not Modified
        server.enqueue(MockResponse().setResponseCode(304))
        val secondResult = repo.refresh()
        assertTrue(secondResult.isSuccess)
        assertEquals(1, callbackCount)
        assertEquals("sp_1", repo.currentIndex.tracks.single().id)

        val req2 = server.takeRequest()
        assertEquals("\"etag-v1\"", req2.getHeader("If-None-Match"))

        // 3. Server error (500) -> fails but preserves last valid index and etag
        server.enqueue(MockResponse().setResponseCode(500).setBody("server down"))
        val errorResult = repo.refresh()
        assertTrue(errorResult.isFailure)
        assertEquals("sp_1", repo.currentIndex.tracks.single().id)
        assertEquals("\"etag-v1\"", File(cacheDir, "overlay_manifest.cache.etag").readText())
        server.takeRequest()

        // 4. Corrupt JSON (200 OK) -> fails parse and preserves last valid index
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", "\"etag-bad\"")
                .setBody("{broken json"),
        )
        val corruptResult = repo.refresh()
        assertTrue(corruptResult.isFailure)
        assertEquals("sp_1", repo.currentIndex.tracks.single().id)
        assertEquals("\"etag-v1\"", File(cacheDir, "overlay_manifest.cache.etag").readText())
        server.takeRequest()

        // 5. Fresh repository instance loads persisted disk cache immediately & uses ETag
        val coldRestartRepo = ManifestRepository(
            cacheDir = cacheDir,
            manifestUrl = server.url("/manifest.json").toString(),
            httpClient = client,
            parser = parser,
            ioDispatcher = dispatcher,
        )
        assertNotNull(coldRestartRepo.findMapping("sp_1", null))

        server.enqueue(MockResponse().setResponseCode(304))
        val coldRefresh = coldRestartRepo.refresh()
        assertTrue(coldRefresh.isSuccess)
        val req5 = server.takeRequest()
        assertEquals("\"etag-v1\"", req5.getHeader("If-None-Match"))
    }

    @Test
    fun `repository supports gzipped remote manifest response`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val json = """
            {
              "version": 3,
              "mirrors": ["https://cdn.example/"],
              "tracks": [
                {"id": "gz_1", "mirror_indices": [0], "file": "tracks/77", "duration_ms": 120000}
              ]
            }
        """.trimIndent()
        val gzBytes = gzip(json.toByteArray(Charsets.UTF_8))

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", "\"gz-1\"")
                .setBody(Buffer().write(gzBytes)),
        )

        val repo = ManifestRepository(
            cacheDir = tempDir.toFile(),
            manifestUrl = server.url("/manifest.json.gz").toString(),
            httpClient = client,
            parser = parser,
            ioDispatcher = dispatcher,
        )

        val res = repo.refresh()
        assertTrue(res.isSuccess)
        assertEquals(3, repo.currentIndex.version)
        assertEquals("tracks/77", repo.findMapping("gz_1", null)?.file)
    }

    private fun gzip(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }
}
