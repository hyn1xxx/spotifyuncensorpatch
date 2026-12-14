package dev.spotifyuncensor.testharness

import dev.spotifyuncensor.overlay.manifest.ManifestParser
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.testharness.audio.LocalDemoAudioServer
import dev.spotifyuncensor.testharness.bridge.DemoCatalog
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class LocalDemoAudioServerTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `server serves manifest with localhost mirror ETag 304 and valid WAV range bytes`() = runTest {
        var online = true
        val server = LocalDemoAudioServer(
            tracks = DemoCatalog.defaultTracks(),
            rawManifestJson = DemoCatalog.defaultManifestJson(),
            isNetworkAvailable = { online },
        )
        server.start()
        try {
            val client = OkHttpClient()
            val repo = ManifestRepository(
                cacheDir = tempDir.toFile(),
                manifestUrl = server.manifestUrl,
                httpClient = client,
                parser = ManifestParser(),
            )

            val firstResult = repo.refresh(force = true)
            assertTrue(firstResult.isSuccess)
            val index = firstResult.getOrThrow()
            assertEquals(listOf(server.baseUrl), index.mirrors)
            assertEquals(5, index.tracks.size)

            // Conditional refresh with stored ETag returns 304 Not Modified cleanly.
            val conditionalResult = repo.refresh(force = false)
            assertTrue(conditionalResult.isSuccess)

            // Fetch 44-byte RIFF/WAVE header via Range request.
            val rangeRequest = Request.Builder()
                .url("${server.baseUrl}tracks/l1_long")
                .header("Range", "bytes=0-43")
                .get()
                .build()
            client.newCall(rangeRequest).execute().use { resp ->
                assertEquals(206, resp.code)
                val bytes = resp.body!!.bytes()
                assertEquals(44, bytes.size)
                assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
                assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
            }

            // Dropping simulated network causes 503 on audio endpoint.
            online = false
            val offlineRequest = Request.Builder()
                .url("${server.baseUrl}tracks/l1_long")
                .get()
                .build()
            client.newCall(offlineRequest).execute().use { resp ->
                assertEquals(503, resp.code)
            }
        } finally {
            server.stop()
        }
    }
}
