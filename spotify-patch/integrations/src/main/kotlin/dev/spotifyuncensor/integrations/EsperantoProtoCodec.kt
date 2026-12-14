package dev.spotifyuncensor.integrations

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin protobuf wire encoder/decoder for Spotify 9.2.8.2987 Esperanto messages.
 *
 * Avoids bundling `com.google.protobuf` so no classes collide with Spotify's R8-obfuscated
 * protobuf-lite runtime.
 */
object EsperantoProtoCodec {

    const val SERVICE_PLAYBACK: String = "spotify.playback_esperanto.proto.PlaybackService"
    const val METHOD_DUCK: String = "Duck"

    const val SERVICE_CONTEXT_PLAYER: String = "spotify.player.esperanto.proto.ContextPlayer"
    const val METHOD_GET_STATE: String = "GetState"
    const val METHOD_PLAY: String = "Play"
    const val METHOD_PREPARE_PLAY: String = "PreparePlay"
    const val METHOD_PAUSE: String = "Pause"
    const val METHOD_SKIP_NEXT: String = "SkipNext"

    const val SERVICE_CONNECT: String = "spotify.connect.esperanto.proto.ConnectService"
    const val METHOD_STATE: String = "State"

    const val DUCK_ACTION_START: Int = 0
    const val DUCK_ACTION_STOP: Int = 1

    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_LENGTH_DELIMITED = 2
    private const val WIRE_FIXED32 = 5

    private val TRACK_URI_REGEX = Regex("spotify:track:([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)

    data class DuckRequestData(
        val action: Int = DUCK_ACTION_START,
        val volume: Double = 0.0,
        val fadeDurationMs: Int = 0,
    )

    data class TrackInfo(
        val uri: String? = null,
        val isrc: String? = null,
        val title: String? = null,
        val artists: List<String> = emptyList(),
        val isExplicit: Boolean? = null,
    )

    data class ContextPlayerStateData(
        val timestampMs: Long = 0L,
        val contextUri: String? = null,
        val trackUri: String? = null,
        val isrc: String? = null,
        val positionAsOfTimestampMs: Long = 0L,
        val durationMs: Long = 0L,
        val isPlaying: Boolean = false,
        val isPaused: Boolean = false,
        val isBuffering: Boolean = false,
        val nextTrackUri: String? = null,
        val nextIsrc: String? = null,
        val title: String? = null,
        val artists: List<String> = emptyList(),
        val isExplicit: Boolean? = null,
        val nextTitle: String? = null,
        val nextArtists: List<String> = emptyList(),
    )

    data class ConnectStateData(
        val shouldUseLocalPlayback: Boolean = false,
        val isActive: Boolean = false,
        val isActiveOnSameDevice: Boolean = false,
    )

    data class PlayOriginData(
        val featureIdentifier: String = "",
        val featureVersion: String = "",
    )

    data class PlayRewriteResult(
        val bytes: ByteArray,
        val rewritten: Boolean,
        val playOrigin: PlayOriginData? = null,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PlayRewriteResult) return false
            return bytes.contentEquals(other.bytes) &&
                rewritten == other.rewritten &&
                playOrigin == other.playOrigin
        }

        override fun hashCode(): Int {
            var result = bytes.contentHashCode()
            result = 31 * result + rewritten.hashCode()
            result = 31 * result + (playOrigin?.hashCode() ?: 0)
            return result
        }
    }

    internal data class WireField(
        val fieldNumber: Int,
        val wireType: Int,
        val rawStart: Int,
        val rawEnd: Int,
        val varintValue: Long = 0L,
        val fixed64Value: Long = 0L,
        val fixed32Value: Int = 0,
        val bytesStart: Int = 0,
        val bytesEnd: Int = 0,
    ) {
        fun sliceBytes(source: ByteArray): ByteArray =
            if (bytesEnd <= bytesStart) ByteArray(0) else source.copyOfRange(bytesStart, bytesEnd)

        fun sliceString(source: ByteArray): String =
            if (bytesEnd <= bytesStart) "" else String(source, bytesStart, bytesEnd - bytesStart, StandardCharsets.UTF_8)

        fun writeRawTo(source: ByteArray, out: ByteArrayOutputStream) {
            out.write(source, rawStart, rawEnd - rawStart)
        }
    }

    @JvmStatic
    fun encodeDuckRequest(
        action: Int,
        volume: Double,
        fadeDurationMs: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream(24)
        writeVarintField(out, 2, action.toLong())
        writeDoubleField(out, 3, volume)
        writeVarintField(out, 4, fadeDurationMs.toLong())
        return out.toByteArray()
    }

    @JvmStatic
    fun decodeDuckRequest(bytes: ByteArray): DuckRequestData {
        if (bytes.isEmpty()) return DuckRequestData()
        val fields = parseFields(bytes)
        var action = DUCK_ACTION_START
        var volume = 0.0
        var fadeDurationMs = 0
        for (field in fields) {
            when {
                field.fieldNumber == 2 && field.wireType == WIRE_VARINT ->
                    action = field.varintValue.toInt()
                field.fieldNumber == 3 && field.wireType == WIRE_FIXED64 ->
                    volume = java.lang.Double.longBitsToDouble(field.fixed64Value)
                field.fieldNumber == 4 && field.wireType == WIRE_VARINT ->
                    fadeDurationMs = field.varintValue.toInt()
            }
        }
        return DuckRequestData(
            action = action,
            volume = volume,
            fadeDurationMs = fadeDurationMs,
        )
    }

    @JvmStatic
    fun decodeContextPlayerState(bytes: ByteArray): ContextPlayerStateData {
        if (bytes.isEmpty()) return ContextPlayerStateData()
        val fields = parseFields(bytes)
        var timestampMs = 0L
        var contextUri: String? = null
        var currentTrack = TrackInfo()
        var positionMs = 0L
        var durationMs = 0L
        var isPlaying = false
        var isPaused = false
        var isBuffering = false
        var nextTrack: TrackInfo? = null

        for (field in fields) {
            when (field.fieldNumber) {
                1 -> if (field.wireType == WIRE_VARINT) timestampMs = field.varintValue
                2 -> if (field.wireType == WIRE_LENGTH_DELIMITED) {
                    contextUri = field.sliceString(bytes).takeIf { it.isNotEmpty() }
                }
                7 -> if (field.wireType == WIRE_LENGTH_DELIMITED) {
                    currentTrack = decodeProvidedOrContextTrack(bytes, field.bytesStart, field.bytesEnd)
                }
                11 -> if (field.wireType == WIRE_LENGTH_DELIMITED) {
                    positionMs = decodeOptionalInt64(bytes, field.bytesStart, field.bytesEnd) ?: positionMs
                }
                12 -> if (field.wireType == WIRE_LENGTH_DELIMITED) {
                    durationMs = decodeOptionalInt64(bytes, field.bytesStart, field.bytesEnd) ?: durationMs
                }
                13 -> if (field.wireType == WIRE_VARINT) isPlaying = field.varintValue != 0L
                14 -> if (field.wireType == WIRE_VARINT) isPaused = field.varintValue != 0L
                15 -> if (field.wireType == WIRE_VARINT) isBuffering = field.varintValue != 0L
                21 -> if (field.wireType == WIRE_LENGTH_DELIMITED && nextTrack == null) {
                    val candidate = decodeProvidedOrContextTrack(bytes, field.bytesStart, field.bytesEnd)
                    if (!candidate.uri.isNullOrEmpty() ||
                        !candidate.isrc.isNullOrEmpty() ||
                        !candidate.title.isNullOrEmpty()
                    ) {
                        nextTrack = candidate
                    }
                }
            }
        }

        return ContextPlayerStateData(
            timestampMs = timestampMs,
            contextUri = contextUri,
            trackUri = currentTrack.uri,
            isrc = currentTrack.isrc,
            positionAsOfTimestampMs = positionMs,
            durationMs = durationMs,
            isPlaying = isPlaying,
            isPaused = isPaused,
            isBuffering = isBuffering,
            nextTrackUri = nextTrack?.uri,
            nextIsrc = nextTrack?.isrc,
            title = currentTrack.title,
            artists = currentTrack.artists,
            isExplicit = currentTrack.isExplicit,
            nextTitle = nextTrack?.title,
            nextArtists = nextTrack?.artists ?: emptyList(),
        )
    }

    @JvmStatic
    fun decodeConnectState(bytes: ByteArray): ConnectStateData {
        if (bytes.isEmpty()) return ConnectStateData()
        val fields = parseFields(bytes)
        var shouldUseLocalPlayback = false
        var isActive = false
        var isActiveOnSameDevice = false

        for (field in fields) {
            if (field.wireType != WIRE_VARINT) continue
            when (field.fieldNumber) {
                4 -> shouldUseLocalPlayback = field.varintValue != 0L
                6 -> isActive = field.varintValue != 0L
                7 -> isActiveOnSameDevice = field.varintValue != 0L
            }
        }

        return ConnectStateData(
            shouldUseLocalPlayback = shouldUseLocalPlayback,
            isActive = isActive,
            isActiveOnSameDevice = isActiveOnSameDevice,
        )
    }

    @JvmStatic
    @JvmOverloads
    fun encodePlayTrackRequest(
        trackUri: String,
        playOrigin: PlayOriginData? = null,
    ): ByteArray {
        val trackBytes = encodeMessage { out ->
            writeStringField(out, 1, trackUri)
        }
        val pageBytes = encodeMessage { out ->
            writeBytesField(out, 1, trackBytes)
        }
        val contextBytes = encodeMessage { out ->
            writeBytesField(out, 1, pageBytes)
            writeStringField(out, 3, trackUri)
            writeStringField(out, 4, trackUri)
        }
        val skipToBytes = encodeMessage { out ->
            writeStringField(out, 4, trackUri)
        }
        val optionsBytes = encodeMessage { out ->
            writeBytesField(out, 3, skipToBytes)
        }
        val origin = playOrigin?.takeIf {
            it.featureIdentifier.isNotEmpty() || it.featureVersion.isNotEmpty()
        }
        val preparePlayBytes = encodeMessage { out ->
            writeBytesField(out, 1, contextBytes)
            writeBytesField(out, 2, optionsBytes)
            if (origin != null) {
                val originBytes = encodeMessage { originOut ->
                    if (origin.featureIdentifier.isNotEmpty()) {
                        writeStringField(originOut, 1, origin.featureIdentifier)
                    }
                    if (origin.featureVersion.isNotEmpty()) {
                        writeStringField(originOut, 2, origin.featureVersion)
                    }
                }
                writeBytesField(out, 3, originBytes)
            }
        }
        return encodeMessage { out ->
            writeBytesField(out, 1, preparePlayBytes)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun rewritePlayRequestIfL0(
        bytes: ByteArray,
        isPreparePlayOnly: Boolean = false,
        uriRewriter: (String) -> String?,
    ): PlayRewriteResult {
        if (bytes.isEmpty()) {
            return PlayRewriteResult(bytes = bytes, rewritten = false, playOrigin = null)
        }
        return if (isPreparePlayOnly) {
            rewritePreparePlayRequest(bytes, 0, bytes.size, uriRewriter)
        } else {
            val fields = parseFields(bytes)
            var rewritten = false
            var capturedOrigin: PlayOriginData? = null
            val out = ByteArrayOutputStream(bytes.size)
            for (field in fields) {
                if (field.fieldNumber == 1 && field.wireType == WIRE_LENGTH_DELIMITED) {
                    val inner = rewritePreparePlayRequest(
                        bytes,
                        field.bytesStart,
                        field.bytesEnd,
                        uriRewriter,
                    )
                    if (inner.playOrigin != null) {
                        capturedOrigin = inner.playOrigin
                    }
                    if (inner.rewritten) {
                        rewritten = true
                        writeBytesField(out, 1, inner.bytes)
                    } else {
                        field.writeRawTo(bytes, out)
                    }
                } else {
                    field.writeRawTo(bytes, out)
                }
            }
            if (rewritten) {
                PlayRewriteResult(
                    bytes = out.toByteArray(),
                    rewritten = true,
                    playOrigin = capturedOrigin,
                )
            } else {
                PlayRewriteResult(
                    bytes = bytes,
                    rewritten = false,
                    playOrigin = capturedOrigin,
                )
            }
        }
    }

    /**
     * Extracts the target `spotify:track:...` URI that Spotify is explicitly about to play in a
     * `ContextPlayer.Play` or `ContextPlayer.PreparePlay` request, without blindly matching other
     * tracks inside a multi-track playlist page.
     */
    @JvmStatic
    @JvmOverloads
    fun extractTargetPlayTrackUri(
        bytes: ByteArray,
        isPreparePlayOnly: Boolean = false,
    ): String? {
        if (bytes.isEmpty()) return null
        val fields = if (isPreparePlayOnly) {
            parseFields(bytes, 0, bytes.size)
        } else {
            val prepField = parseFields(bytes)
                .lastOrNull { it.fieldNumber == 1 && it.wireType == WIRE_LENGTH_DELIMITED }
                ?: return null
            parseFields(bytes, prepField.bytesStart, prepField.bytesEnd)
        }

        // Priority 1: PreparePlayOptions (field 2) -> SkipToTrack (field 3) -> trackUri (field 4)
        val optionsField = fields.lastOrNull { it.fieldNumber == 2 && it.wireType == WIRE_LENGTH_DELIMITED }
        if (optionsField != null) {
            val optFields = parseFields(bytes, optionsField.bytesStart, optionsField.bytesEnd)
            val skipToField = optFields.lastOrNull { it.fieldNumber == 3 && it.wireType == WIRE_LENGTH_DELIMITED }
            if (skipToField != null) {
                val skipFields = parseFields(bytes, skipToField.bytesStart, skipToField.bytesEnd)
                val skipUri = skipFields
                    .lastOrNull { it.fieldNumber == 4 && it.wireType == WIRE_LENGTH_DELIMITED }
                    ?.sliceString(bytes)
                    ?.trim()
                if (skipUri != null && skipUri.startsWith("spotify:track:", ignoreCase = true)) {
                    return skipUri
                }
            }
        }

        // Priority 2: Context (field 1) -> uri (field 3)
        val contextField = fields.lastOrNull { it.fieldNumber == 1 && it.wireType == WIRE_LENGTH_DELIMITED }
            ?: return null
        val contextFields = parseFields(bytes, contextField.bytesStart, contextField.bytesEnd)
        val contextUri = contextFields
            .lastOrNull { it.fieldNumber == 3 && it.wireType == WIRE_LENGTH_DELIMITED }
            ?.sliceString(bytes)
            ?.trim()
        if (contextUri != null && contextUri.startsWith("spotify:track:", ignoreCase = true)) {
            return contextUri
        }

        // Priority 3: Single-track Context.pages[0].tracks[0].uri ONLY when total track count == 1
        var trackCount = 0
        var singleTrackUri: String? = null
        for (ctxField in contextFields) {
            if (ctxField.fieldNumber != 1 || ctxField.wireType != WIRE_LENGTH_DELIMITED) continue
            val pageFields = parseFields(bytes, ctxField.bytesStart, ctxField.bytesEnd)
            for (pageField in pageFields) {
                if (pageField.fieldNumber != 1 || pageField.wireType != WIRE_LENGTH_DELIMITED) continue
                trackCount++
                if (trackCount > 1) return null
                val trackFields = parseFields(bytes, pageField.bytesStart, pageField.bytesEnd)
                val uri = trackFields
                    .lastOrNull { it.fieldNumber == 1 && it.wireType == WIRE_LENGTH_DELIMITED }
                    ?.sliceString(bytes)
                    ?.trim()
                if (uri != null && uri.startsWith("spotify:track:", ignoreCase = true)) {
                    singleTrackUri = uri
                }
            }
        }
        return if (trackCount == 1) singleTrackUri else null
    }

    private fun rewritePreparePlayRequest(
        source: ByteArray,
        start: Int,
        end: Int,
        uriRewriter: (String) -> String?,
    ): PlayRewriteResult {
        val fields = parseFields(source, start, end)
        var rewritten = false
        var playOrigin: PlayOriginData? = null
        val out = ByteArrayOutputStream(end - start)

        for (field in fields) {
            when {
                field.fieldNumber == 1 && field.wireType == WIRE_LENGTH_DELIMITED -> {
                    val ctx = rewriteContext(source, field.bytesStart, field.bytesEnd, uriRewriter)
                    if (ctx.first) {
                        rewritten = true
                        writeBytesField(out, 1, ctx.second)
                    } else {
                        field.writeRawTo(source, out)
                    }
                }
                field.fieldNumber == 2 && field.wireType == WIRE_LENGTH_DELIMITED -> {
                    val opts = rewritePreparePlayOptions(source, field.bytesStart, field.bytesEnd, uriRewriter)
                    if (opts.first) {
                        rewritten = true
                        writeBytesField(out, 2, opts.second)
                    } else {
                        field.writeRawTo(source, out)
                    }
                }
                field.fieldNumber == 3 && field.wireType == WIRE_LENGTH_DELIMITED -> {
                    playOrigin = decodePlayOrigin(source, field.bytesStart, field.bytesEnd)
                    field.writeRawTo(source, out)
                }
                else -> field.writeRawTo(source, out)
            }
        }

        return if (rewritten) {
            PlayRewriteResult(bytes = out.toByteArray(), rewritten = true, playOrigin = playOrigin)
        } else {
            PlayRewriteResult(bytes = source.copyOfRange(start, end), rewritten = false, playOrigin = playOrigin)
        }
    }

    private fun rewriteContext(
        source: ByteArray,
        start: Int,
        end: Int,
        uriRewriter: (String) -> String?,
    ): Pair<Boolean, ByteArray> {
        val fields = parseFields(source, start, end)
        var rewritten = false
        val out = ByteArrayOutputStream(end - start)

        for (field in fields) {
            when {
                field.fieldNumber == 1 && field.wireType == WIRE_LENGTH_DELIMITED -> {
                    val page = rewriteContextPage(source, field.bytesStart, field.bytesEnd, uriRewriter)
                    if (page.first) {
                        rewritten = true
                        writeBytesField(out, 1, page.second)
                    } else {
                        field.writeRawTo(source, out)
                    }
                }
                field.fieldNumber == 3 && field.wireType == WIRE_LENGTH_DELIMITED -> {
                    val originalUri = field.sliceString(source)
                    val newUri = rewriteTrackUriString(originalUri, uriRewriter)
                    if (newUri != null && newUri != originalUri) {
                        rewritten = true
                        writeStringField(out, 3, newUri)
                    } else {
                        field.writeRawTo(source, out)
                    }
                }
                field.fieldNumber == 4 && field.wireType == WIRE_LENGTH_DELIMITED -> {
                    val originalUrl = field.sliceString(source)
                    val newUrl = rewriteEmbeddedTrackUris(originalUrl, uriRewriter)
                    if (newUrl != null && newUrl != originalUrl) {
                        rewritten = true
                        writeStringField(out, 4, newUrl)
                    } else {
                        field.writeRawTo(source, out)
                    }
                }
                else -> field.writeRawTo(source, out)
            }
        }

        return rewritten to (if (rewritten) out.toByteArray() else ByteArray(0))
    }

    private fun rewriteContextPage(
        source: ByteArray,
        start: Int,
        end: Int,
        uriRewriter: (String) -> String?,
    ): Pair<Boolean, ByteArray> {
        val fields = parseFields(source, start, end)
        var rewritten = false
        val out = ByteArrayOutputStream(end - start)

        for (field in fields) {
            if (field.fieldNumber == 1 && field.wireType == WIRE_LENGTH_DELIMITED) {
                val track = rewriteContextTrack(source, field.bytesStart, field.bytesEnd, uriRewriter)
                if (track.first) {
                    rewritten = true
                    writeBytesField(out, 1, track.second)
                } else {
                    field.writeRawTo(source, out)
                }
            } else {
                field.writeRawTo(source, out)
            }
        }

        return rewritten to (if (rewritten) out.toByteArray() else ByteArray(0))
    }

    private fun rewriteContextTrack(
        source: ByteArray,
        start: Int,
        end: Int,
        uriRewriter: (String) -> String?,
    ): Pair<Boolean, ByteArray> {
        val fields = parseFields(source, start, end)
        var rewritten = false
        val out = ByteArrayOutputStream(end - start)

        for (field in fields) {
            if (field.fieldNumber == 1 && field.wireType == WIRE_LENGTH_DELIMITED) {
                val originalUri = field.sliceString(source)
                val newUri = rewriteTrackUriString(originalUri, uriRewriter)
                if (newUri != null && newUri != originalUri) {
                    rewritten = true
                    writeStringField(out, 1, newUri)
                } else {
                    field.writeRawTo(source, out)
                }
            } else {
                field.writeRawTo(source, out)
            }
        }

        return rewritten to (if (rewritten) out.toByteArray() else ByteArray(0))
    }

    private fun rewritePreparePlayOptions(
        source: ByteArray,
        start: Int,
        end: Int,
        uriRewriter: (String) -> String?,
    ): Pair<Boolean, ByteArray> {
        val fields = parseFields(source, start, end)
        var rewritten = false
        val out = ByteArrayOutputStream(end - start)

        for (field in fields) {
            if (field.fieldNumber == 3 && field.wireType == WIRE_LENGTH_DELIMITED) {
                val skipTo = rewriteSkipToTrack(source, field.bytesStart, field.bytesEnd, uriRewriter)
                if (skipTo.first) {
                    rewritten = true
                    writeBytesField(out, 3, skipTo.second)
                } else {
                    field.writeRawTo(source, out)
                }
            } else {
                field.writeRawTo(source, out)
            }
        }

        return rewritten to (if (rewritten) out.toByteArray() else ByteArray(0))
    }

    private fun rewriteSkipToTrack(
        source: ByteArray,
        start: Int,
        end: Int,
        uriRewriter: (String) -> String?,
    ): Pair<Boolean, ByteArray> {
        val fields = parseFields(source, start, end)
        var rewritten = false
        val out = ByteArrayOutputStream(end - start)

        for (field in fields) {
            if (field.fieldNumber == 4 && field.wireType == WIRE_LENGTH_DELIMITED) {
                val originalUri = field.sliceString(source)
                val newUri = rewriteTrackUriString(originalUri, uriRewriter)
                if (newUri != null && newUri != originalUri) {
                    rewritten = true
                    writeStringField(out, 4, newUri)
                } else {
                    field.writeRawTo(source, out)
                }
            } else {
                field.writeRawTo(source, out)
            }
        }

        return rewritten to (if (rewritten) out.toByteArray() else ByteArray(0))
    }

    private fun rewriteTrackUriString(
        uri: String,
        uriRewriter: (String) -> String?,
    ): String? {
        if (!uri.startsWith("spotify:track:", ignoreCase = true)) return null
        val rewritten = uriRewriter(uri) ?: return null
        return rewritten.takeIf { it.isNotBlank() && it != uri }
    }

    private fun rewriteEmbeddedTrackUris(
        url: String,
        uriRewriter: (String) -> String?,
    ): String? {
        if (!url.contains("spotify:track:", ignoreCase = true)) return null
        var changed = false
        val replaced = TRACK_URI_REGEX.replace(url) { match ->
            val candidate = match.value
            val rewritten = uriRewriter(candidate)
            if (rewritten != null && rewritten.isNotBlank() && rewritten != candidate) {
                changed = true
                rewritten
            } else {
                candidate
            }
        }
        return if (changed) replaced else null
    }

    private fun decodePlayOrigin(source: ByteArray, start: Int, end: Int): PlayOriginData {
        val fields = parseFields(source, start, end)
        var featureId = ""
        var featureVersion = ""
        for (field in fields) {
            if (field.wireType != WIRE_LENGTH_DELIMITED) continue
            when (field.fieldNumber) {
                1 -> featureId = field.sliceString(source)
                2 -> featureVersion = field.sliceString(source)
            }
        }
        return PlayOriginData(featureIdentifier = featureId, featureVersion = featureVersion)
    }

    private fun decodeOptionalInt64(source: ByteArray, start: Int, end: Int): Long? {
        if (end <= start) return null
        val fields = parseFields(source, start, end)
        for (field in fields) {
            if (field.fieldNumber == 1 && field.wireType == WIRE_VARINT) {
                return field.varintValue
            }
        }
        return null
    }

    /**
     * Supports both `EsProvidedTrack$ProvidedTrack` (`field 1 = EsContextTrack`) used by
     * Spotify 9.2.8.2987 `ContextPlayerState`, and direct `EsContextTrack` (`field 1 = uri`,
     * `field 3 = metadata`).
     */
    private fun decodeProvidedOrContextTrack(source: ByteArray, start: Int, end: Int): TrackInfo {
        if (end <= start) return TrackInfo()
        val fields = parseFields(source, start, end)
        val field1 = fields.lastOrNull { it.fieldNumber == 1 && it.wireType == WIRE_LENGTH_DELIMITED }
        if (field1 != null && looksLikeNestedContextTrack(source, field1.bytesStart, field1.bytesEnd)) {
            return decodeContextTrack(source, field1.bytesStart, field1.bytesEnd)
        }
        return decodeContextTrackFields(source, fields)
    }

    private fun looksLikeNestedContextTrack(source: ByteArray, start: Int, end: Int): Boolean {
        if (end <= start) return false
        // Raw URI strings never start with protobuf field tags (0x0A, 0x12, 0x1A) or control chars.
        val firstByte = source[start].toInt() and 0xFF
        if (firstByte >= 0x20) return false
        return try {
            val innerFields = parseFields(source, start, end)
            innerFields.any { f ->
                f.wireType == WIRE_LENGTH_DELIMITED && (f.fieldNumber == 1 || f.fieldNumber == 2 || f.fieldNumber == 3)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun decodeContextTrack(source: ByteArray, start: Int, end: Int): TrackInfo {
        if (end <= start) return TrackInfo()
        return decodeContextTrackFields(source, parseFields(source, start, end))
    }

    private fun decodeContextTrackFields(source: ByteArray, fields: List<WireField>): TrackInfo {
        var uri: String? = null
        var isrc: String? = null
        var title: String? = null
        var albumArtist: String? = null
        var isExplicit: Boolean? = null
        val indexedArtists = java.util.TreeMap<Int, String>()

        for (field in fields) {
            if (field.wireType != WIRE_LENGTH_DELIMITED) continue
            when (field.fieldNumber) {
                1 -> uri = field.sliceString(source).takeIf { it.isNotEmpty() }
                3 -> {
                    val entry = decodeMapStringEntry(source, field.bytesStart, field.bytesEnd) ?: continue
                    val rawKey = entry.first.trim()
                    val value = entry.second.trim()
                    if (value.isEmpty()) continue
                    when {
                        rawKey.equals("isrc", ignoreCase = true) -> isrc = value
                        rawKey.equals("title", ignoreCase = true) -> title = value
                        rawKey.equals("artist_name", ignoreCase = true) -> indexedArtists[0] = value
                        rawKey.startsWith("artist_name:", ignoreCase = true) -> {
                            val idx = rawKey.substringAfter(':').toIntOrNull()
                            if (idx != null && idx >= 0) {
                                indexedArtists[idx] = value
                            }
                        }
                        rawKey.equals("album_artist_name", ignoreCase = true) -> albumArtist = value
                        rawKey.equals("is_explicit", ignoreCase = true) -> {
                            isExplicit = when {
                                value.equals("true", ignoreCase = true) || value == "1" -> true
                                value.equals("false", ignoreCase = true) || value == "0" -> false
                                else -> isExplicit
                            }
                        }
                    }
                }
            }
        }

        val artists = if (indexedArtists.isNotEmpty()) {
            indexedArtists.values.distinct()
        } else if (!albumArtist.isNullOrEmpty()) {
            listOf(albumArtist)
        } else {
            emptyList()
        }

        return TrackInfo(
            uri = uri,
            isrc = isrc,
            title = title,
            artists = artists,
            isExplicit = isExplicit,
        )
    }

    private fun decodeMapStringEntry(source: ByteArray, start: Int, end: Int): Pair<String, String>? {
        if (end <= start) return null
        val fields = parseFields(source, start, end)
        var key: String? = null
        var value: String = ""
        for (field in fields) {
            if (field.wireType != WIRE_LENGTH_DELIMITED) continue
            when (field.fieldNumber) {
                1 -> key = field.sliceString(source)
                2 -> value = field.sliceString(source)
            }
        }
        return key?.let { it to value }
    }

    internal fun parseFields(
        bytes: ByteArray,
        start: Int = 0,
        end: Int = bytes.size,
    ): List<WireField> {
        val result = ArrayList<WireField>()
        var pos = start
        while (pos < end) {
            val rawStart = pos
            val (tagLong, afterTag) = readVarint(bytes, pos, end)
            pos = afterTag
            val tag = tagLong.toInt()
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x07
            require(fieldNumber > 0) { "Invalid protobuf field number 0 at offset $rawStart" }

            when (wireType) {
                WIRE_VARINT -> {
                    val (value, nextPos) = readVarint(bytes, pos, end)
                    pos = nextPos
                    result.add(
                        WireField(
                            fieldNumber = fieldNumber,
                            wireType = wireType,
                            rawStart = rawStart,
                            rawEnd = pos,
                            varintValue = value,
                        ),
                    )
                }
                WIRE_FIXED64 -> {
                    require(pos + 8 <= end) { "Truncated fixed64 at offset $pos" }
                    var v = 0L
                    for (i in 0 until 8) {
                        v = v or ((bytes[pos + i].toLong() and 0xFFL) shl (i * 8))
                    }
                    pos += 8
                    result.add(
                        WireField(
                            fieldNumber = fieldNumber,
                            wireType = wireType,
                            rawStart = rawStart,
                            rawEnd = pos,
                            fixed64Value = v,
                        ),
                    )
                }
                WIRE_LENGTH_DELIMITED -> {
                    val (lenLong, afterLen) = readVarint(bytes, pos, end)
                    require(lenLong in 0L..(end - afterLen).toLong()) {
                        "Invalid length-delimited size $lenLong at offset $pos (remaining=${end - afterLen})"
                    }
                    val len = lenLong.toInt()
                    val dataEnd = afterLen + len
                    pos = dataEnd
                    result.add(
                        WireField(
                            fieldNumber = fieldNumber,
                            wireType = wireType,
                            rawStart = rawStart,
                            rawEnd = pos,
                            bytesStart = afterLen,
                            bytesEnd = dataEnd,
                        ),
                    )
                }
                WIRE_FIXED32 -> {
                    require(pos + 4 <= end) { "Truncated fixed32 at offset $pos" }
                    var v = 0
                    for (i in 0 until 4) {
                        v = v or ((bytes[pos + i].toInt() and 0xFF) shl (i * 8))
                    }
                    pos += 4
                    result.add(
                        WireField(
                            fieldNumber = fieldNumber,
                            wireType = wireType,
                            rawStart = rawStart,
                            rawEnd = pos,
                            fixed32Value = v,
                        ),
                    )
                }
                else -> throw IllegalArgumentException("Unsupported protobuf wireType=$wireType at offset $rawStart")
            }
        }
        return result
    }

    private fun readVarint(bytes: ByteArray, start: Int, end: Int): Pair<Long, Int> {
        var pos = start
        var result = 0L
        var shift = 0
        while (shift < 64) {
            require(pos < end) { "Truncated varint at offset $pos" }
            val b = bytes[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return result to pos
            }
            shift += 7
        }
        throw IllegalArgumentException("Malformed varint (>64 bits) at offset $start")
    }

    private inline fun encodeMessage(block: (ByteArrayOutputStream) -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        block(out)
        return out.toByteArray()
    }

    private fun writeTag(out: ByteArrayOutputStream, fieldNumber: Int, wireType: Int) {
        writeVarint(out, ((fieldNumber shl 3) or wireType).toLong() and 0xFFFFFFFFL)
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
    }

    private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
        writeTag(out, fieldNumber, WIRE_VARINT)
        writeVarint(out, value)
    }

    private fun writeDoubleField(out: ByteArrayOutputStream, fieldNumber: Int, value: Double) {
        writeTag(out, fieldNumber, WIRE_FIXED64)
        val bits = java.lang.Double.doubleToRawLongBits(value)
        for (i in 0 until 8) {
            out.write(((bits ushr (i * 8)) and 0xFFL).toInt())
        }
    }

    private fun writeBytesField(out: ByteArrayOutputStream, fieldNumber: Int, value: ByteArray) {
        writeTag(out, fieldNumber, WIRE_LENGTH_DELIMITED)
        writeVarint(out, value.size.toLong())
        out.write(value)
    }

    private fun writeStringField(out: ByteArrayOutputStream, fieldNumber: Int, value: String) {
        writeBytesField(out, fieldNumber, value.toByteArray(StandardCharsets.UTF_8))
    }
}
