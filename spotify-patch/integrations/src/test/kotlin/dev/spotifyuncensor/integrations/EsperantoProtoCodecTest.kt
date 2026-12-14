package dev.spotifyuncensor.integrations

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class EsperantoProtoCodecTest {

    @Test
    fun `encodeDuckRequest and decodeDuckRequest round-trip mute and fade-in unmute`() {
        val muteBytes = EsperantoProtoCodec.encodeDuckRequest(
            action = EsperantoProtoCodec.DUCK_ACTION_START,
            volume = 0.0,
            fadeDurationMs = 0,
        )
        val decodedMute = EsperantoProtoCodec.decodeDuckRequest(muteBytes)
        assertEquals(EsperantoProtoCodec.DUCK_ACTION_START, decodedMute.action)
        assertEquals(0.0, decodedMute.volume)
        assertEquals(0, decodedMute.fadeDurationMs)

        val unmuteBytes = EsperantoProtoCodec.encodeDuckRequest(
            action = EsperantoProtoCodec.DUCK_ACTION_STOP,
            volume = 1.0,
            fadeDurationMs = 180,
        )
        val decodedUnmute = EsperantoProtoCodec.decodeDuckRequest(unmuteBytes)
        assertEquals(EsperantoProtoCodec.DUCK_ACTION_STOP, decodedUnmute.action)
        assertEquals(1.0, decodedUnmute.volume)
        assertEquals(180, decodedUnmute.fadeDurationMs)

        // Proto3 STOP request omitting volume defaults to 0.0 while preserving action=STOP and fadeDurationMs
        val spotifyStopWithoutVolume = protoMsg {
            varint(2, 1L)
            varint(4, 1000L)
        }
        val decodedStop = EsperantoProtoCodec.decodeDuckRequest(spotifyStopWithoutVolume)
        assertEquals(EsperantoProtoCodec.DUCK_ACTION_STOP, decodedStop.action)
        assertEquals(0.0, decodedStop.volume)
        assertEquals(1000, decodedStop.fadeDurationMs)
    }

    @Test
    fun `decodeContextPlayerState parses ProvidedTrack-wrapped and direct ContextTrack schemas`() {
        val currentContextTrack = protoMsg {
            str(1, "spotify:track:cleanTrack001")
            str(2, "uid-1")
            bytes(3, protoMsg {
                str(1, "title")
                str(2, "Some Song")
            })
            bytes(3, protoMsg {
                str(1, "artist_name")
                str(2, "Main Artist")
            })
            bytes(3, protoMsg {
                str(1, "artist_name:1")
                str(2, "Featured Artist")
            })
            bytes(3, protoMsg {
                str(1, "artist_name:2")
                str(2, "Main Artist")
            })
            bytes(3, protoMsg {
                str(1, "is_explicit")
                str(2, "true")
            })
            bytes(3, protoMsg {
                str(1, "isrc")
                str(2, "USRC12345678")
            })
        }
        val providedCurrentTrack = protoMsg {
            bytes(1, currentContextTrack)
            str(4, "context")
        }
        val nextContextTrack = protoMsg {
            str(1, "spotify:track:nextTrack002")
            bytes(3, protoMsg {
                str(1, "title")
                str(2, "Next Song")
            })
            bytes(3, protoMsg {
                str(1, "album_artist_name")
                str(2, "Queue Artist")
            })
            bytes(3, protoMsg {
                str(1, "ISRC")
                str(2, "GBNEXT000099")
            })
        }
        val providedNextTrack = protoMsg {
            bytes(1, nextContextTrack)
            str(4, "queue")
        }

        val stateBytes = protoMsg {
            varint(1, 1_734_176_000_123L)
            str(2, "spotify:playlist:abc")
            bytes(7, providedCurrentTrack)
            bytes(11, protoMsg { varint(1, 42_500L) })
            bytes(12, protoMsg { varint(1, 215_000L) })
            varint(13, 1L)
            varint(14, 0L)
            varint(15, 0L)
            bytes(21, providedNextTrack)
            // Unknown fields must be skipped cleanly
            fixed32(99, 0x12345678)
            fixed64(100, 0x1122334455667788L)
        }

        val decoded = EsperantoProtoCodec.decodeContextPlayerState(stateBytes)
        assertEquals(1_734_176_000_123L, decoded.timestampMs)
        assertEquals("spotify:playlist:abc", decoded.contextUri)
        assertEquals("spotify:track:cleanTrack001", decoded.trackUri)
        assertEquals("USRC12345678", decoded.isrc)
        assertEquals("Some Song", decoded.title)
        assertEquals(listOf("Main Artist", "Featured Artist"), decoded.artists)
        assertEquals(true, decoded.isExplicit)
        assertEquals(42_500L, decoded.positionAsOfTimestampMs)
        assertEquals(215_000L, decoded.durationMs)
        assertTrue(decoded.isPlaying)
        assertFalse(decoded.isPaused)
        assertFalse(decoded.isBuffering)
        assertEquals("spotify:track:nextTrack002", decoded.nextTrackUri)
        assertEquals("GBNEXT000099", decoded.nextIsrc)
        assertEquals("Next Song", decoded.nextTitle)
        assertEquals(listOf("Queue Artist"), decoded.nextArtists)

        // Direct ContextTrack (unwrapped) also decodes accurately
        val directTrackState = protoMsg {
            varint(1, 9000L)
            bytes(7, currentContextTrack)
            bytes(11, protoMsg { varint(1, 1200L) })
            bytes(12, protoMsg { varint(1, 180000L) })
            varint(13, 1L)
            varint(14, 1L)
            varint(15, 1L)
            bytes(21, nextContextTrack)
        }
        val directDecoded = EsperantoProtoCodec.decodeContextPlayerState(directTrackState)
        assertEquals("spotify:track:cleanTrack001", directDecoded.trackUri)
        assertEquals("USRC12345678", directDecoded.isrc)
        assertEquals("Some Song", directDecoded.title)
        assertEquals(listOf("Main Artist", "Featured Artist"), directDecoded.artists)
        assertEquals(true, directDecoded.isExplicit)
        assertEquals("spotify:track:nextTrack002", directDecoded.nextTrackUri)
        assertEquals("GBNEXT000099", directDecoded.nextIsrc)
        assertEquals("Next Song", directDecoded.nextTitle)
        assertEquals(listOf("Queue Artist"), directDecoded.nextArtists)
        assertTrue(directDecoded.isPlaying)
        assertTrue(directDecoded.isPaused)
        assertTrue(directDecoded.isBuffering)
    }

    @Test
    fun `decodeConnectState decodes local playback and active flags`() {
        val localBytes = protoMsg {
            varint(4, 1L)
            varint(6, 1L)
            varint(7, 1L)
        }
        val local = EsperantoProtoCodec.decodeConnectState(localBytes)
        assertTrue(local.shouldUseLocalPlayback)
        assertTrue(local.isActive)
        assertTrue(local.isActiveOnSameDevice)

        val remoteConnectBytes = protoMsg {
            varint(4, 0L)
            varint(6, 1L)
            varint(7, 0L)
        }
        val remote = EsperantoProtoCodec.decodeConnectState(remoteConnectBytes)
        assertFalse(remote.shouldUseLocalPlayback)
        assertTrue(remote.isActive)
        assertFalse(remote.isActiveOnSameDevice)
    }

    @Test
    fun `rewritePlayRequestIfL0 losslessly rewrites nested URIs with multi-byte length recalculation`() {
        val longExplicitId = "EXPLICIT_" + "X".repeat(160) // Forces >127 byte nested length varint shifts
        val longExplicitUri = "spotify:track:$longExplicitId"

        val unknownPlayTail = byteArrayOf(0x01, 0x02, 0x03, 0x7F)
        val originalPlayRequest = protoMsg {
            bytes(1, protoMsg { // prepare_play_request
                bytes(1, protoMsg { // context
                    bytes(1, protoMsg { // page
                        bytes(1, protoMsg { // context track
                            str(1, "spotify:track:clean123")
                            str(2, "track-uid-preserve")
                        })
                        str(3, "spotify:page:keep-me")
                    })
                    str(3, "spotify:track:clean123")
                    str(4, "context://spotify:track:clean123?si=keep")
                    varint(5, 1L) // is_loading preserved
                })
                bytes(2, protoMsg { // options
                    bytes(3, protoMsg { // skip_to
                        str(3, "skip-uid-preserve")
                        str(4, "spotify:track:clean123")
                    })
                    varint(5, 1L) // initially_paused preserved
                })
                bytes(3, protoMsg { // play_origin
                    str(1, "album_page")
                    str(2, "9.2.8.2987")
                })
                str(4, "logical-id-preserve")
            })
            bytes(4, unknownPlayTail)
            str(7, "replaced-playback-id")
        }

        val res = EsperantoProtoCodec.rewritePlayRequestIfL0(originalPlayRequest) { uri ->
            if (uri == "spotify:track:clean123") longExplicitUri else uri
        }

        assertTrue(res.rewritten)
        assertEquals("album_page", res.playOrigin?.featureIdentifier)
        assertEquals("9.2.8.2987", res.playOrigin?.featureVersion)

        // Verify valid protobuf wire structure & preserved outer/inner unknown fields
        val outerFields = EsperantoProtoCodec.parseFields(res.bytes)
        assertArrayEquals(unknownPlayTail, outerFields.first { it.fieldNumber == 4 }.sliceBytes(res.bytes))
        assertEquals("replaced-playback-id", outerFields.first { it.fieldNumber == 7 }.sliceString(res.bytes))

        val prepBytes = outerFields.first { it.fieldNumber == 1 }.sliceBytes(res.bytes)
        val prepFields = EsperantoProtoCodec.parseFields(prepBytes)
        assertEquals("logical-id-preserve", prepFields.first { it.fieldNumber == 4 }.sliceString(prepBytes))

        val ctxBytes = prepFields.first { it.fieldNumber == 1 }.sliceBytes(prepBytes)
        val ctxFields = EsperantoProtoCodec.parseFields(ctxBytes)
        assertEquals(longExplicitUri, ctxFields.first { it.fieldNumber == 3 }.sliceString(ctxBytes))
        assertEquals("context://$longExplicitUri?si=keep", ctxFields.first { it.fieldNumber == 4 }.sliceString(ctxBytes))
        assertEquals(1L, ctxFields.first { it.fieldNumber == 5 }.varintValue)

        val pageBytes = ctxFields.first { it.fieldNumber == 1 }.sliceBytes(ctxBytes)
        val pageFields = EsperantoProtoCodec.parseFields(pageBytes)
        assertEquals("spotify:page:keep-me", pageFields.first { it.fieldNumber == 3 }.sliceString(pageBytes))

        val trackBytes = pageFields.first { it.fieldNumber == 1 }.sliceBytes(pageBytes)
        val trackFields = EsperantoProtoCodec.parseFields(trackBytes)
        assertEquals(longExplicitUri, trackFields.first { it.fieldNumber == 1 }.sliceString(trackBytes))
        assertEquals("track-uid-preserve", trackFields.first { it.fieldNumber == 2 }.sliceString(trackBytes))

        val optsBytes = prepFields.first { it.fieldNumber == 2 }.sliceBytes(prepBytes)
        val optsFields = EsperantoProtoCodec.parseFields(optsBytes)
        assertEquals(1L, optsFields.first { it.fieldNumber == 5 }.varintValue)

        val skipToBytes = optsFields.first { it.fieldNumber == 3 }.sliceBytes(optsBytes)
        val skipToFields = EsperantoProtoCodec.parseFields(skipToBytes)
        assertEquals("skip-uid-preserve", skipToFields.first { it.fieldNumber == 3 }.sliceString(skipToBytes))
        assertEquals(longExplicitUri, skipToFields.first { it.fieldNumber == 4 }.sliceString(skipToBytes))

        // No-op rewrite preserves exact array reference & preserves playlist context URIs
        val playlistPlay = protoMsg {
            bytes(1, protoMsg {
                bytes(1, protoMsg {
                    str(3, "spotify:playlist:37i9dQZF1DX")
                })
            })
        }
        val noOpRes = EsperantoProtoCodec.rewritePlayRequestIfL0(playlistPlay) { null }
        assertFalse(noOpRes.rewritten)
        assertSame(playlistPlay, noOpRes.bytes)
        assertNull(noOpRes.playOrigin)
    }

    @Test
    fun `encodePlayTrackRequest produces valid PreparePlayRequest wrapped in PlayRequest`() {
        val encoded = EsperantoProtoCodec.encodePlayTrackRequest(
            trackUri = "spotify:track:explicit999",
            playOrigin = EsperantoProtoCodec.PlayOriginData("search", "9.2.8.2987"),
        )
        val parsedBack = EsperantoProtoCodec.rewritePlayRequestIfL0(encoded) { uri ->
            assertEquals("spotify:track:explicit999", uri)
            "spotify:track:rewritten999"
        }
        assertTrue(parsedBack.rewritten)
        assertEquals("search", parsedBack.playOrigin?.featureIdentifier)
        assertEquals("9.2.8.2987", parsedBack.playOrigin?.featureVersion)
    }

    private class ProtoBuilder {
        private val out = ByteArrayOutputStream()

        fun varint(fieldNumber: Int, value: Long) {
            writeVarint(((fieldNumber shl 3) or 0).toLong())
            writeVarint(value)
        }

        fun fixed32(fieldNumber: Int, value: Int) {
            writeVarint(((fieldNumber shl 3) or 5).toLong())
            for (i in 0 until 4) out.write((value ushr (i * 8)) and 0xFF)
        }

        fun fixed64(fieldNumber: Int, value: Long) {
            writeVarint(((fieldNumber shl 3) or 1).toLong())
            for (i in 0 until 8) out.write(((value ushr (i * 8)) and 0xFFL).toInt())
        }

        fun bytes(fieldNumber: Int, payload: ByteArray) {
            writeVarint(((fieldNumber shl 3) or 2).toLong())
            writeVarint(payload.size.toLong())
            out.write(payload)
        }

        fun str(fieldNumber: Int, value: String) {
            bytes(fieldNumber, value.toByteArray(StandardCharsets.UTF_8))
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeVarint(value: Long) {
            var v = value
            while (true) {
                if ((v and 0x7FL.inv()) == 0L) {
                    out.write(v.toInt())
                    return
                }
                out.write((v.toInt() and 0x7F) or 0x80)
                v = v ushr 7
            }
        }
    }

    private fun protoMsg(block: ProtoBuilder.() -> Unit): ByteArray =
        ProtoBuilder().apply(block).toByteArray()
}
