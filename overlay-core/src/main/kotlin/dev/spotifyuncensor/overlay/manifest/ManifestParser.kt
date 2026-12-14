package dev.spotifyuncensor.overlay.manifest

import dev.spotifyuncensor.overlay.model.OverlayManifest
import dev.spotifyuncensor.overlay.model.TrackMapping
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

/**
 * Parses `manifest.json` (plain UTF-8 or gzip-compressed with `0x1F 0x8B` magic bytes)
 * using built-in `org.json` so zero reflection-heavy JSON libraries are pulled into DEX.
 */
class ManifestParser {

    @Throws(JSONException::class)
    fun parse(bytes: ByteArray): OverlayManifest {
        if (bytes.isEmpty()) {
            throw JSONException("Empty manifest payload")
        }
        val jsonText = if (isGzip(bytes)) {
            GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }
        } else {
            bytes.toString(Charsets.UTF_8)
        }
        return parse(jsonText)
    }

    @Throws(JSONException::class)
    fun parse(jsonText: String): OverlayManifest {
        if (jsonText.isBlank()) {
            throw JSONException("Blank manifest JSON")
        }
        val root = JSONObject(jsonText)
        val version = if (root.has("version") && !root.isNull("version")) {
            root.getInt("version")
        } else {
            1
        }
        val generatedAt = root.optNonBlankString("generated_at")

        val mirrors = ArrayList<String>()
        if (root.has("mirrors") && !root.isNull("mirrors")) {
            val mirrorsArray = root.getJSONArray("mirrors")
            for (i in 0 until mirrorsArray.length()) {
                val mirror = mirrorsArray.optString(i, "").trim()
                mirrors.add(mirror)
            }
        }

        val tracksArray = root.getJSONArray("tracks")
        val tracks = ArrayList<TrackMapping>(tracksArray.length())
        for (i in 0 until tracksArray.length()) {
            val trackObj = tracksArray.getJSONObject(i)
            tracks.add(parseTrack(trackObj, i))
        }

        return OverlayManifest(
            version = version,
            generatedAt = generatedAt,
            mirrors = mirrors,
            tracks = tracks,
        )
    }

    private fun parseTrack(obj: JSONObject, index: Int): TrackMapping {
        val id = obj.optNonBlankString("id")
            ?: throw JSONException("Missing or blank track id at index $index")
        val isrc = obj.optNonBlankString("isrc")
        val explicitId = obj.optNonBlankString("explicit_id")
        val mirrorIndices = parseMirrorIndices(obj)
        val file = obj.optNonBlankString("file") ?: ""
        val offsetMs = obj.optLong("offset_ms", 0L)
        val durationMs = obj.optLong("duration_ms", 0L)
        val needsOffsetReview = obj.optBoolean("needs_offset_review", false)
        val title = obj.optNonBlankString("title")
        val artists = parseArtists(obj)

        return TrackMapping(
            id = id,
            isrc = isrc,
            explicitId = explicitId,
            mirrorIndices = mirrorIndices,
            file = file,
            offsetMs = offsetMs,
            durationMs = durationMs,
            needsOffsetReview = needsOffsetReview,
            title = title,
            artists = artists,
        )
    }

    private fun parseArtists(obj: JSONObject): List<String> {
        if (!obj.has("artists") || obj.isNull("artists")) return emptyList()
        val array = obj.optJSONArray("artists") ?: return emptyList()
        if (array.length() == 0) return emptyList()
        val parsed = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val artist = array.optString(i, "").trim()
            if (artist.isNotEmpty()) {
                parsed.add(artist)
            }
        }
        return parsed
    }

    private fun parseMirrorIndices(obj: JSONObject): List<Int> {
        if (obj.has("mirror_indices") && !obj.isNull("mirror_indices")) {
            val array = obj.getJSONArray("mirror_indices")
            val parsed = ArrayList<Int>(array.length())
            for (i in 0 until array.length()) {
                parsed.add(array.getInt(i))
            }
            if (parsed.isNotEmpty()) {
                return parsed
            }
        }
        if (obj.has("mirror_idx") && !obj.isNull("mirror_idx")) {
            return listOf(obj.getInt("mirror_idx"))
        }
        return emptyList()
    }

    private fun JSONObject.optNonBlankString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key, "").trim()
        return value.takeIf { it.isNotEmpty() }
    }

    companion object {
        private const val GZIP_MAGIC_0: Byte = 0x1F
        private const val GZIP_MAGIC_1: Byte = 0x8B.toByte()

        fun isGzip(bytes: ByteArray): Boolean =
            bytes.size >= 2 && bytes[0] == GZIP_MAGIC_0 && bytes[1] == GZIP_MAGIC_1
    }
}
