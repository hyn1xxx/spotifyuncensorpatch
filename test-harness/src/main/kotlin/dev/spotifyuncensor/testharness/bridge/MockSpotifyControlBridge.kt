package dev.spotifyuncensor.testharness.bridge

import android.content.Context
import dev.spotifyuncensor.overlay.bridge.NetworkStatusProvider
import dev.spotifyuncensor.overlay.bridge.OverlayEventListener
import dev.spotifyuncensor.overlay.bridge.SpotifyControlBridge
import dev.spotifyuncensor.overlay.manifest.ManifestParser
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.model.ManifestIndex
import dev.spotifyuncensor.overlay.model.OverlayState
import dev.spotifyuncensor.overlay.model.PlayerSnapshot
import dev.spotifyuncensor.overlay.model.ResolveAction
import dev.spotifyuncensor.overlay.model.SnapshotEventType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

enum class TrackScenario {
    L0_VALID,
    L0_BROKEN,
    L1_LONG_ORIGINAL,
    L1_SHORT_ORIGINAL,
    L1_NON_ZERO_OFFSET,
    UNMAPPED_PASS_THROUGH,
    EXPLICIT_TWIN,
}

data class MockTrack(
    val id: String,
    val title: String,
    val artist: String,
    val isrc: String?,
    val spotifyDurationMs: Long,
    val originalDurationMs: Long,
    val offsetMs: Long = 0L,
    val explicitId: String? = null,
    val file: String? = null,
    val scenario: TrackScenario,
    val isCatalogSelectable: Boolean = true,
)

data class MuteCallRecord(
    val muted: Boolean,
    val fadeMs: Long,
    val timestampMs: Long,
)

data class TelemetryLogEntry(
    val id: Long,
    val timestampMs: Long,
    val category: String,
    val message: String,
)

data class BridgeTelemetrySnapshot(
    val track: MockTrack,
    val isPlaying: Boolean,
    val spotifyPositionMs: Long,
    val spotifyDurationMs: Long,
    val isLocalDevice: Boolean,
    val isNetworkAvailable: Boolean,
    val simulateL0Fail: Boolean,
    val isNativeMuted: Boolean,
    val lastFadeMs: Long,
    val overlayState: OverlayState,
    val lastResolvedAction: ResolveAction?,
    val pauseNativeCount: Int,
    val skipToNextCount: Int,
    val playTrackUriHistory: List<String>,
)

/**
 * Sample catalog covering L0 valid, L0 broken/bounce-back, L1 long original (PlayingTail),
 * L1 short original (early skip), L1 non-zero offsetMs, and unmapped PassThrough tracks,
 * plus helpers for loading `demo_manifest.json` into [ManifestRepository].
 */
object DemoCatalog {
    const val TRACK_L0_VALID = "track_l0_valid"
    const val TRACK_L0_VALID_EXPLICIT = "track_l0_valid_explicit"
    const val TRACK_L0_BROKEN = "track_l0_broken"
    const val TRACK_L0_BROKEN_EXPLICIT = "track_l0_broken_explicit"
    const val TRACK_L1_LONG = "track_l1_long"
    const val TRACK_L1_SHORT = "track_l1_short"
    const val TRACK_L1_OFFSET = "track_l1_offset"
    const val TRACK_UNMAPPED = "track_unmapped"

    val DEFAULT_MIRRORS: List<String> = listOf(
        "https://raw.githubusercontent.com/spotify-uncensor/demo-audio/main/",
        "https://cdn.jsdelivr.net/gh/spotify-uncensor/demo-audio@main/",
    )

    fun defaultTracks(): List<MockTrack> = listOf(
        MockTrack(
            id = TRACK_L0_VALID,
            title = "1. L0 Valid (Explicit Available)",
            artist = "Test Artist — Clean Twin",
            isrc = "USTEST000001",
            spotifyDurationMs = 180_000L,
            originalDurationMs = 180_000L,
            offsetMs = 0L,
            explicitId = TRACK_L0_VALID_EXPLICIT,
            file = "tracks/l0_valid",
            scenario = TrackScenario.L0_VALID,
        ),
        MockTrack(
            id = TRACK_L0_VALID_EXPLICIT,
            title = "1b. L0 Valid (Explicit Twin)",
            artist = "Test Artist — Official Explicit",
            isrc = "USTEST000001",
            spotifyDurationMs = 180_000L,
            originalDurationMs = 180_000L,
            scenario = TrackScenario.EXPLICIT_TWIN,
            isCatalogSelectable = false,
        ),
        MockTrack(
            id = TRACK_L0_BROKEN,
            title = "2. L0 Blocked (Bounce -> L1 Fallback)",
            artist = "Test Artist — Broken Explicit",
            isrc = "USTEST000002",
            spotifyDurationMs = 160_000L,
            originalDurationMs = 160_000L,
            offsetMs = 0L,
            explicitId = TRACK_L0_BROKEN_EXPLICIT,
            file = "tracks/l0_broken",
            scenario = TrackScenario.L0_BROKEN,
        ),
        MockTrack(
            id = TRACK_L0_BROKEN_EXPLICIT,
            title = "2b. L0 Blocked (Region-Locked Twin)",
            artist = "Test Artist — Broken Explicit",
            isrc = "USTEST000002",
            spotifyDurationMs = 160_000L,
            originalDurationMs = 160_000L,
            scenario = TrackScenario.EXPLICIT_TWIN,
            isCatalogSelectable = false,
        ),
        MockTrack(
            id = TRACK_L1_LONG,
            title = "3. L1 Long Original (+5s Tail)",
            artist = "Test Artist — Extended Uncensored",
            isrc = "USTEST000003",
            spotifyDurationMs = 180_000L,
            originalDurationMs = 185_000L,
            offsetMs = 0L,
            file = "tracks/l1_long",
            scenario = TrackScenario.L1_LONG_ORIGINAL,
        ),
        MockTrack(
            id = TRACK_L1_SHORT,
            title = "4. L1 Short Original (-5s Early Skip)",
            artist = "Test Artist — Shorter Uncensored",
            isrc = "USTEST000004",
            spotifyDurationMs = 190_000L,
            originalDurationMs = 185_000L,
            offsetMs = 0L,
            file = "tracks/l1_short",
            scenario = TrackScenario.L1_SHORT_ORIGINAL,
        ),
        MockTrack(
            id = TRACK_L1_OFFSET,
            title = "5. L1 Non-Zero Offset (+1250ms)",
            artist = "Test Artist — Shifted Intro",
            isrc = "USTEST000005",
            spotifyDurationMs = 175_000L,
            originalDurationMs = 175_000L,
            offsetMs = 1250L,
            file = "tracks/l1_offset",
            scenario = TrackScenario.L1_NON_ZERO_OFFSET,
        ),
        MockTrack(
            id = TRACK_UNMAPPED,
            title = "6. Unmapped Track (PassThrough)",
            artist = "Test Artist — Clean Only",
            isrc = "USTEST999999",
            spotifyDurationMs = 150_000L,
            originalDurationMs = 150_000L,
            scenario = TrackScenario.UNMAPPED_PASS_THROUGH,
        ),
    )

    fun defaultAvailableExplicitIds(): Set<String> =
        setOf(TRACK_L0_VALID_EXPLICIT, TRACK_L0_BROKEN_EXPLICIT)

    fun defaultBounceBackExplicitIds(): Set<String> =
        setOf(TRACK_L0_BROKEN_EXPLICIT)

    fun defaultManifestJson(mirrors: List<String> = DEFAULT_MIRRORS): String {
        val root = JSONObject()
        root.put("version", 1)
        root.put("generated_at", "2026-12-14T00:00:00Z")
        root.put("mirrors", JSONArray(mirrors))

        val tracksArray = JSONArray()
        for (track in defaultTracks()) {
            if (!track.isCatalogSelectable || track.file.isNullOrBlank()) continue
            val item = JSONObject()
            item.put("id", track.id)
            item.put("isrc", track.isrc)
            item.put("explicit_id", track.explicitId ?: JSONObject.NULL)
            item.put("mirror_indices", JSONArray(listOf(0, 1)))
            item.put("file", track.file)
            item.put("offset_ms", track.offsetMs)
            item.put("duration_ms", track.originalDurationMs)
            item.put("needs_offset_review", false)
            tracksArray.put(item)
        }
        root.put("tracks", tracksArray)
        return root.toString(2)
    }

    fun rewriteMirrors(jsonText: String, mirrors: List<String>): String {
        val root = JSONObject(jsonText)
        root.put("mirrors", JSONArray(mirrors))
        return root.toString(2)
    }

    fun loadManifestIndex(
        jsonText: String = defaultManifestJson(),
        parser: ManifestParser = ManifestParser(),
    ): ManifestIndex = ManifestIndex.fromManifest(parser.parse(jsonText))

    fun loadIntoRepository(
        repository: ManifestRepository,
        jsonText: String = defaultManifestJson(),
        parser: ManifestParser = ManifestParser(),
        eventListener: OverlayEventListener? = null,
    ): ManifestIndex {
        val index = loadManifestIndex(jsonText, parser)
        repository.updateIndex(index)
        eventListener?.onManifestUpdated(index)
        return index
    }

    fun readAssetManifestJson(
        context: Context,
        assetName: String = "demo_manifest.json",
    ): String = context.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }

    fun loadFromAssets(
        context: Context,
        repository: ManifestRepository,
        assetName: String = "demo_manifest.json",
        mirrorsOverride: List<String>? = null,
        parser: ManifestParser = ManifestParser(),
        eventListener: OverlayEventListener? = null,
    ): ManifestIndex {
        val raw = readAssetManifestJson(context, assetName)
        val effective = if (mirrorsOverride != null) rewriteMirrors(raw, mirrorsOverride) else raw
        return loadIntoRepository(repository, effective, parser, eventListener)
    }
}

/**
 * Virtual Spotify player implementing [SpotifyControlBridge], [NetworkStatusProvider], and
 * [OverlayEventListener] for interactive diagnostics in `MainActivity` and deterministic JUnit 5 tests.
 */
class MockSpotifyControlBridge(
    tracks: List<MockTrack> = DemoCatalog.defaultTracks(),
    initialAvailableExplicitIds: Set<String> = DemoCatalog.defaultAvailableExplicitIds(),
    initialBounceBackExplicitIds: Set<String> = DemoCatalog.defaultBounceBackExplicitIds(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val bounceDelayMs: Long = DEFAULT_BOUNCE_DELAY_MS,
) : SpotifyControlBridge, NetworkStatusProvider, OverlayEventListener {

    private data class PendingBounceBack(
        val sourceTrackId: String,
        val explicitId: String,
        var remainingPollsBeforeBounce: Int,
        val bounceAtClockMs: Long,
    )

    private val lock = Any()
    private val allTracksById: Map<String, MockTrack> = tracks.associateBy { it.id }
    val selectableTracks: List<MockTrack> = tracks.filter { it.isCatalogSelectable }
    private val availableExplicitIds = HashSet(initialAvailableExplicitIds)
    private val bounceBackExplicitIds = HashSet(initialBounceBackExplicitIds)

    private var currentPlaylistIndex: Int = 0
    private var currentTrack: MockTrack = selectableTracks.firstOrNull()
        ?: tracks.firstOrNull()
        ?: throw IllegalArgumentException("MockSpotifyControlBridge requires at least one track")
    private var isPlayingInternal: Boolean = false
    private var basePositionMs: Long = 0L
    private var playAnchorClockMs: Long = clockMs()
    private var isLocalDeviceInternal: Boolean = true
    private var isNetworkAvailableInternal: Boolean = true
    private var simulateL0FailInternal: Boolean = false

    private var isNativeMutedInternal: Boolean = false
    private var lastFadeMsInternal: Long = 0L
    private var pauseNativeCountInternal: Int = 0
    private var skipToNextCountInternal: Int = 0
    private var currentOverlayStateInternal: OverlayState = OverlayState.PassThrough
    private var lastResolvedActionInternal: ResolveAction? = null
    private var pendingBounceBack: PendingBounceBack? = null
    private var logSeq: Long = 0L

    private val muteHistoryInternal = CopyOnWriteArrayList<MuteCallRecord>()
    private val playTrackUriHistoryInternal = CopyOnWriteArrayList<String>()
    private val fsmStateHistoryInternal = CopyOnWriteArrayList<OverlayState>()
    private val logsInternal = ArrayList<TelemetryLogEntry>()

    @Volatile
    private var snapshotListener: ((PlayerSnapshot) -> Unit)? = null
    private var timerJob: Job? = null

    private val _telemetry = MutableStateFlow(buildTelemetryLocked(clockMs()))
    val telemetry: StateFlow<BridgeTelemetrySnapshot> = _telemetry.asStateFlow()

    private val _logEntries = MutableStateFlow<List<TelemetryLogEntry>>(emptyList())
    val logEntries: StateFlow<List<TelemetryLogEntry>> = _logEntries.asStateFlow()

    val isNativeMuted: Boolean
        get() = synchronized(lock) { isNativeMutedInternal }

    val lastFadeMs: Long
        get() = synchronized(lock) { lastFadeMsInternal }

    val isLocalDevice: Boolean
        get() = synchronized(lock) { isLocalDeviceInternal }

    val simulateL0Fail: Boolean
        get() = synchronized(lock) { simulateL0FailInternal }

    val pauseNativeCount: Int
        get() = synchronized(lock) { pauseNativeCountInternal }

    val skipToNextCount: Int
        get() = synchronized(lock) { skipToNextCountInternal }

    val muteHistory: List<MuteCallRecord>
        get() = muteHistoryInternal.toList()

    val playTrackUriHistory: List<String>
        get() = playTrackUriHistoryInternal.toList()

    val fsmStateHistory: List<OverlayState>
        get() = fsmStateHistoryInternal.toList()

    val currentOverlayState: OverlayState
        get() = synchronized(lock) { currentOverlayStateInternal }

    val lastResolvedAction: ResolveAction?
        get() = synchronized(lock) { lastResolvedActionInternal }

    fun setSnapshotListener(listener: ((PlayerSnapshot) -> Unit)?) {
        snapshotListener = listener
    }

    fun startTimer(scope: CoroutineScope, tickIntervalMs: Long = DEFAULT_TIMER_TICK_MS) {
        stopTimer()
        timerJob = scope.launch {
            while (isActive) {
                delay(tickIntervalMs)
                tick()
            }
        }
    }

    fun stopTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    /**
     * Advances playback position explicitly (useful in deterministic unit tests) and checks
     * pending bounce-backs or natural track end.
     */
    fun advanceBy(deltaMs: Long) {
        if (deltaMs <= 0L) return
        var emitSnapshot: PlayerSnapshot? = null
        synchronized(lock) {
            val now = clockMs()
            materializePositionLocked(now)
            if (isPlayingInternal) {
                basePositionMs = (basePositionMs + deltaMs).coerceAtLeast(0L)
                playAnchorClockMs = now
            }
            emitSnapshot = processPendingEventsLocked(now, emitOnTransition = true)
            refreshTelemetryLocked(now)
        }
        emitSnapshot?.let { snapshotListener?.invoke(it) }
    }

    /**
     * Evaluates elapsed playback time against pending L0 bounce-backs and natural track end.
     */
    fun tick() {
        var emitSnapshot: PlayerSnapshot? = null
        synchronized(lock) {
            val now = clockMs()
            emitSnapshot = processPendingEventsLocked(now, emitOnTransition = true)
            refreshTelemetryLocked(now)
        }
        emitSnapshot?.let { snapshotListener?.invoke(it) }
    }

    fun selectTrack(trackId: String, play: Boolean = true, positionMs: Long = 0L) {
        val emitSnapshot: PlayerSnapshot
        synchronized(lock) {
            val track = allTracksById[trackId]
                ?: throw IllegalArgumentException("Unknown trackId: $trackId")
            val now = clockMs()
            currentTrack = track
            val selectableIdx = selectableTracks.indexOfFirst { it.id == trackId }
            if (selectableIdx >= 0) {
                currentPlaylistIndex = selectableIdx
            }
            basePositionMs = positionMs.coerceIn(0L, track.spotifyDurationMs)
            playAnchorClockMs = now
            isPlayingInternal = play
            pendingBounceBack = null
            appendLogLocked(now, "PLAYER", "Selected '${track.id}' (pos=${basePositionMs}ms, play=$play)")
            emitSnapshot = buildSnapshotLocked(now, SnapshotEventType.TRACK_CHANGE)
            refreshTelemetryLocked(now)
        }
        snapshotListener?.invoke(emitSnapshot)
    }

    fun play() {
        val emitSnapshot: PlayerSnapshot
        synchronized(lock) {
            val now = clockMs()
            materializePositionLocked(now)
            isPlayingInternal = true
            playAnchorClockMs = now
            appendLogLocked(now, "PLAYER", "Play '${currentTrack.id}' at ${basePositionMs}ms")
            emitSnapshot = buildSnapshotLocked(now, SnapshotEventType.PLAY_PAUSE)
            refreshTelemetryLocked(now)
        }
        snapshotListener?.invoke(emitSnapshot)
    }

    fun userPause() {
        val emitSnapshot: PlayerSnapshot
        synchronized(lock) {
            val now = clockMs()
            materializePositionLocked(now)
            isPlayingInternal = false
            appendLogLocked(now, "PLAYER", "User pause '${currentTrack.id}' at ${basePositionMs}ms")
            emitSnapshot = buildSnapshotLocked(now, SnapshotEventType.USER_PAUSE)
            refreshTelemetryLocked(now)
        }
        snapshotListener?.invoke(emitSnapshot)
    }

    fun togglePlayPause() {
        val shouldPause = synchronized(lock) { isPlayingInternal }
        if (shouldPause) userPause() else play()
    }

    fun seekTo(positionMs: Long) {
        val emitSnapshot: PlayerSnapshot
        synchronized(lock) {
            val now = clockMs()
            basePositionMs = positionMs.coerceIn(0L, currentTrack.spotifyDurationMs)
            playAnchorClockMs = now
            appendLogLocked(now, "SEEK", "Seek '${currentTrack.id}' -> ${basePositionMs}ms")
            emitSnapshot = buildSnapshotLocked(now, SnapshotEventType.SEEK)
            refreshTelemetryLocked(now)
        }
        snapshotListener?.invoke(emitSnapshot)
    }

    fun jumpNearEnd(offsetFromEndMs: Long = NEAR_END_OFFSET_MS) {
        val targetPos = synchronized(lock) {
            (currentTrack.spotifyDurationMs - offsetFromEndMs).coerceAtLeast(0L)
        }
        seekTo(targetPos)
    }

    fun setLocalDevice(local: Boolean) {
        val emitSnapshot: PlayerSnapshot?
        synchronized(lock) {
            if (isLocalDeviceInternal == local) return
            val now = clockMs()
            materializePositionLocked(now)
            isLocalDeviceInternal = local
            appendLogLocked(
                now,
                "DEVICE",
                if (local) "Switched to Local Device" else "Switched to Spotify Connect (Remote)",
            )
            emitSnapshot = buildSnapshotLocked(now, SnapshotEventType.DEVICE_CHANGE)
            refreshTelemetryLocked(now)
        }
        emitSnapshot?.let { snapshotListener?.invoke(it) }
    }

    fun setNetworkAvailable(available: Boolean) {
        synchronized(lock) {
            if (isNetworkAvailableInternal == available) return
            val now = clockMs()
            isNetworkAvailableInternal = available
            appendLogLocked(now, "NETWORK", if (available) "Network restored (Online)" else "Network dropped (Offline)")
            refreshTelemetryLocked(now)
        }
    }

    fun setSimulateL0Fail(enabled: Boolean) {
        synchronized(lock) {
            if (simulateL0FailInternal == enabled) return
            val now = clockMs()
            simulateL0FailInternal = enabled
            appendLogLocked(now, "L0_SIM", "Simulate L0 Fail = $enabled")
            refreshTelemetryLocked(now)
        }
    }

    fun setExplicitTrackAvailable(explicitId: String, available: Boolean) {
        synchronized(lock) {
            if (available) {
                availableExplicitIds.add(explicitId)
            } else {
                availableExplicitIds.remove(explicitId)
            }
        }
    }

    fun clearLogs() {
        synchronized(lock) {
            logsInternal.clear()
            _logEntries.value = emptyList()
        }
    }

    fun appendCustomLog(category: String, message: String) {
        synchronized(lock) {
            appendLogLocked(clockMs(), category, message)
        }
    }

    fun getTelemetrySnapshot(): BridgeTelemetrySnapshot = synchronized(lock) {
        val now = clockMs()
        refreshTelemetryLocked(now)
        _telemetry.value
    }

    // region NetworkStatusProvider
    override fun isNetworkAvailable(): Boolean = synchronized(lock) { isNetworkAvailableInternal }
    // endregion

    // region SpotifyControlBridge
    override fun getCurrentSnapshot(): PlayerSnapshot? = synchronized(lock) {
        val now = clockMs()
        val transitionSnapshot = processPendingEventsLocked(now, emitOnTransition = false)
        val snapshot = transitionSnapshot ?: buildSnapshotLocked(now, SnapshotEventType.POLL)
        refreshTelemetryLocked(now)
        snapshot
    }

    override fun setNativeMuted(muted: Boolean, fadeMs: Long) {
        synchronized(lock) {
            val now = clockMs()
            isNativeMutedInternal = muted
            lastFadeMsInternal = fadeMs
            muteHistoryInternal.add(MuteCallRecord(muted = muted, fadeMs = fadeMs, timestampMs = now))
            appendLogLocked(now, "MUTE", "setNativeMuted(muted=$muted, fadeMs=${fadeMs}ms)")
            refreshTelemetryLocked(now)
        }
    }

    override fun pauseNative() {
        var emitSnapshot: PlayerSnapshot? = null
        synchronized(lock) {
            val now = clockMs()
            materializePositionLocked(now)
            pauseNativeCountInternal++
            val wasPlaying = isPlayingInternal
            isPlayingInternal = false
            appendLogLocked(now, "BRIDGE", "pauseNative() at ${basePositionMs}ms")
            if (wasPlaying) {
                emitSnapshot = buildSnapshotLocked(now, SnapshotEventType.PLAY_PAUSE)
            }
            refreshTelemetryLocked(now)
        }
        emitSnapshot?.let { snapshotListener?.invoke(it) }
    }

    override fun skipToNext() {
        val emitSnapshot: PlayerSnapshot
        synchronized(lock) {
            val now = clockMs()
            skipToNextCountInternal++
            emitSnapshot = advanceToNextTrackLocked(now, reason = "skipToNext()")
            refreshTelemetryLocked(now)
        }
        snapshotListener?.invoke(emitSnapshot)
    }

    override fun playTrackUri(uri: String) {
        val emitSnapshot: PlayerSnapshot?
        synchronized(lock) {
            val now = clockMs()
            playTrackUriHistoryInternal.add(uri)
            val targetId = uri.removePrefix("spotify:track:").trim()
            val sourceTrack = currentTrack

            val shouldBounce = bounceBackExplicitIds.contains(targetId)
            val targetTrack = allTracksById[targetId] ?: MockTrack(
                id = targetId,
                title = "Explicit ($targetId)",
                artist = sourceTrack.artist,
                isrc = sourceTrack.isrc,
                spotifyDurationMs = sourceTrack.spotifyDurationMs,
                originalDurationMs = sourceTrack.originalDurationMs,
                scenario = TrackScenario.EXPLICIT_TWIN,
                isCatalogSelectable = false,
            )

            currentTrack = targetTrack
            basePositionMs = 0L
            playAnchorClockMs = now
            isPlayingInternal = true

            if (shouldBounce) {
                pendingBounceBack = PendingBounceBack(
                    sourceTrackId = sourceTrack.id,
                    explicitId = targetId,
                    remainingPollsBeforeBounce = 1,
                    bounceAtClockMs = now + bounceDelayMs,
                )
                appendLogLocked(
                    now,
                    "L0_REDIRECT",
                    "playTrackUri($uri) -> switching temporarily (will bounce back to ${sourceTrack.id})",
                )
            } else {
                pendingBounceBack = null
                appendLogLocked(now, "L0_REDIRECT", "playTrackUri($uri) -> switched cleanly")
            }

            emitSnapshot = buildSnapshotLocked(now, SnapshotEventType.TRACK_CHANGE)
            refreshTelemetryLocked(now)
        }
        emitSnapshot?.let { snapshotListener?.invoke(it) }
    }

    override fun isExplicitTrackAvailable(explicitId: String): Boolean = synchronized(lock) {
        !simulateL0FailInternal && availableExplicitIds.contains(explicitId.trim())
    }
    // endregion

    // region OverlayEventListener
    override fun onStateChanged(state: OverlayState) {
        synchronized(lock) {
            val now = clockMs()
            val prev = currentOverlayStateInternal
            currentOverlayStateInternal = state
            fsmStateHistoryInternal.add(state)
            appendLogLocked(now, "FSM", "${formatState(prev)} -> ${formatState(state)}")
            refreshTelemetryLocked(now)
        }
    }

    override fun onActionResolved(spotifyId: String, action: ResolveAction) {
        synchronized(lock) {
            val now = clockMs()
            lastResolvedActionInternal = action
            appendLogLocked(now, "RESOLVE", "[$spotifyId] ${formatAction(action)}")
            refreshTelemetryLocked(now)
        }
    }

    override fun onError(spotifyId: String?, error: Throwable) {
        synchronized(lock) {
            val now = clockMs()
            appendLogLocked(
                now,
                "ERROR",
                "[${spotifyId ?: "-"}] ${error.javaClass.simpleName}: ${error.message ?: "unknown"}",
            )
            refreshTelemetryLocked(now)
        }
    }

    override fun onManifestUpdated(index: ManifestIndex) {
        synchronized(lock) {
            val now = clockMs()
            appendLogLocked(
                now,
                "MANIFEST",
                "Updated v${index.version}: ${index.tracks.size} tracks, ${index.mirrors.size} mirrors",
            )
            refreshTelemetryLocked(now)
        }
    }
    // endregion

    private fun processPendingEventsLocked(
        nowClockMs: Long,
        emitOnTransition: Boolean,
    ): PlayerSnapshot? {
        val pending = pendingBounceBack
        if (pending != null) {
            val shouldBounceNow = if (emitOnTransition) {
                nowClockMs >= pending.bounceAtClockMs
            } else {
                pending.remainingPollsBeforeBounce <= 0 || nowClockMs >= pending.bounceAtClockMs
            }
            if (shouldBounceNow) {
                pendingBounceBack = null
                val sourceTrack = allTracksById[pending.sourceTrackId] ?: currentTrack
                currentTrack = sourceTrack
                basePositionMs = 0L
                playAnchorClockMs = nowClockMs
                isPlayingInternal = true
                appendLogLocked(
                    nowClockMs,
                    "L0_BOUNCE",
                    "Region/playback bounce-back: ${pending.explicitId} -> ${sourceTrack.id}",
                )
                return buildSnapshotLocked(nowClockMs, SnapshotEventType.TRACK_CHANGE)
            } else if (!emitOnTransition) {
                pending.remainingPollsBeforeBounce--
                return null
            }
        }

        if (isPlayingInternal) {
            val rawPos = rawPositionLocked(nowClockMs)
            if (rawPos >= currentTrack.spotifyDurationMs + TRACK_END_GRACE_MS) {
                return advanceToNextTrackLocked(nowClockMs, reason = "natural track end")
            }
        }
        return null
    }

    private fun advanceToNextTrackLocked(nowClockMs: Long, reason: String): PlayerSnapshot {
        pendingBounceBack = null
        if (selectableTracks.isNotEmpty()) {
            currentPlaylistIndex = (currentPlaylistIndex + 1) % selectableTracks.size
            currentTrack = selectableTracks[currentPlaylistIndex]
        }
        basePositionMs = 0L
        playAnchorClockMs = nowClockMs
        isPlayingInternal = true
        appendLogLocked(nowClockMs, "NEXT", "$reason -> '${currentTrack.id}'")
        return buildSnapshotLocked(nowClockMs, SnapshotEventType.TRACK_CHANGE)
    }

    private fun nextPlaylistTrackLocked(): MockTrack? {
        if (selectableTracks.size <= 1) return null
        val nextIndex = (currentPlaylistIndex + 1) % selectableTracks.size
        return selectableTracks[nextIndex]
    }

    private fun rawPositionLocked(nowClockMs: Long): Long {
        if (!isPlayingInternal) return basePositionMs.coerceIn(0L, currentTrack.spotifyDurationMs)
        val elapsed = (nowClockMs - playAnchorClockMs).coerceAtLeast(0L)
        return basePositionMs + elapsed
    }

    private fun clampedPositionLocked(nowClockMs: Long): Long =
        rawPositionLocked(nowClockMs).coerceIn(0L, currentTrack.spotifyDurationMs)

    private fun materializePositionLocked(nowClockMs: Long) {
        basePositionMs = clampedPositionLocked(nowClockMs)
        playAnchorClockMs = nowClockMs
    }

    private fun buildSnapshotLocked(nowClockMs: Long, eventType: SnapshotEventType): PlayerSnapshot {
        val next = nextPlaylistTrackLocked()
        return PlayerSnapshot(
            trackId = currentTrack.id,
            isrc = currentTrack.isrc,
            nextTrackId = next?.id,
            nextIsrc = next?.isrc,
            isPlaying = isPlayingInternal,
            positionMs = clampedPositionLocked(nowClockMs),
            durationMs = currentTrack.spotifyDurationMs,
            isLocalDevice = isLocalDeviceInternal,
            eventType = eventType,
        )
    }

    private fun buildTelemetryLocked(nowClockMs: Long): BridgeTelemetrySnapshot =
        BridgeTelemetrySnapshot(
            track = currentTrack,
            isPlaying = isPlayingInternal,
            spotifyPositionMs = clampedPositionLocked(nowClockMs),
            spotifyDurationMs = currentTrack.spotifyDurationMs,
            isLocalDevice = isLocalDeviceInternal,
            isNetworkAvailable = isNetworkAvailableInternal,
            simulateL0Fail = simulateL0FailInternal,
            isNativeMuted = isNativeMutedInternal,
            lastFadeMs = lastFadeMsInternal,
            overlayState = currentOverlayStateInternal,
            lastResolvedAction = lastResolvedActionInternal,
            pauseNativeCount = pauseNativeCountInternal,
            skipToNextCount = skipToNextCountInternal,
            playTrackUriHistory = playTrackUriHistoryInternal.toList(),
        )

    private fun refreshTelemetryLocked(nowClockMs: Long) {
        _telemetry.value = buildTelemetryLocked(nowClockMs)
    }

    private fun appendLogLocked(timestampMs: Long, category: String, message: String) {
        logSeq++
        logsInternal.add(TelemetryLogEntry(id = logSeq, timestampMs = timestampMs, category = category, message = message))
        if (logsInternal.size > MAX_LOG_ENTRIES) {
            logsInternal.removeAt(0)
        }
        _logEntries.value = logsInternal.toList()
    }

    private fun formatState(state: OverlayState): String = when (state) {
        OverlayState.PassThrough -> "PassThrough"
        is OverlayState.Active -> "Active(${state.mapping.id})"
        is OverlayState.PlayingTail -> "PlayingTail(${state.mapping.id})"
    }

    private fun formatAction(action: ResolveAction): String = when (action) {
        is ResolveAction.RedirectNative -> "RedirectNative(${action.explicitId})"
        is ResolveAction.StreamOverlay ->
            "StreamOverlay(offset=${action.offsetMs}ms, origDur=${action.originalDurationMs}ms)"
        is ResolveAction.PassThrough -> "PassThrough(${action.reason})"
    }

    companion object {
        const val DEFAULT_TIMER_TICK_MS: Long = 100L
        const val DEFAULT_BOUNCE_DELAY_MS: Long = 350L
        const val NEAR_END_OFFSET_MS: Long = 2_000L
        private const val TRACK_END_GRACE_MS: Long = 300L
        private const val MAX_LOG_ENTRIES: Int = 250
    }
}
