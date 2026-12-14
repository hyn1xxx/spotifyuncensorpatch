package dev.spotifyuncensor.testharness

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import dev.spotifyuncensor.overlay.manifest.ManifestParser
import dev.spotifyuncensor.overlay.manifest.ManifestRepository
import dev.spotifyuncensor.overlay.model.OverlayState
import dev.spotifyuncensor.overlay.model.ResolveAction
import dev.spotifyuncensor.overlay.player.OverlayCacheManager
import dev.spotifyuncensor.overlay.player.StreamOverlayPlayer
import dev.spotifyuncensor.overlay.resolver.TrackResolver
import dev.spotifyuncensor.overlay.sync.SyncController
import dev.spotifyuncensor.testharness.audio.LocalDemoAudioServer
import dev.spotifyuncensor.testharness.bridge.BridgeTelemetrySnapshot
import dev.spotifyuncensor.testharness.bridge.DemoCatalog
import dev.spotifyuncensor.testharness.bridge.MockSpotifyControlBridge
import dev.spotifyuncensor.testharness.bridge.TelemetryLogEntry
import dev.spotifyuncensor.testharness.databinding.ActivityMainBinding
import dev.spotifyuncensor.testharness.service.LiveSpotifySessionSnapshot
import dev.spotifyuncensor.testharness.service.SpotifyMediaSessionListenerService
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var bridge: MockSpotifyControlBridge
    private lateinit var audioServer: LocalDemoAudioServer
    private lateinit var manifestRepository: ManifestRepository
    private lateinit var trackResolver: TrackResolver
    private lateinit var overlayPlayer: StreamOverlayPlayer
    private lateinit var syncController: SyncController

    private var isUserSeeking: Boolean = false
    private var isUpdatingUi: Boolean = false
    private var lastSelectedTrackId: String? = null
    private val timeFormatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        val tracks = DemoCatalog.defaultTracks()
        val rawManifestJson = DemoCatalog.readAssetManifestJson(this)

        bridge = MockSpotifyControlBridge(tracks = tracks)
        audioServer = LocalDemoAudioServer(
            tracks = tracks,
            rawManifestJson = rawManifestJson,
            isNetworkAvailable = bridge::isNetworkAvailable,
        )
        audioServer.start()

        val okHttpClient = StreamOverlayPlayer.createOkHttpClient()
        val cacheManager = OverlayCacheManager(applicationContext)
        overlayPlayer = StreamOverlayPlayer(
            context = applicationContext,
            cache = cacheManager.getCache(),
            okHttpClient = okHttpClient,
        )

        val manifestCacheDir = File(filesDir, "harness_manifest")
        manifestRepository = ManifestRepository(
            cacheDir = manifestCacheDir,
            manifestUrl = audioServer.manifestUrl,
            httpClient = okHttpClient,
            parser = ManifestParser(),
            eventListener = bridge,
        )

        // Load asset manifest synchronously first, then exercise HTTP conditional refresh.
        DemoCatalog.loadFromAssets(
            context = this,
            repository = manifestRepository,
            mirrorsOverride = listOf(audioServer.baseUrl),
            eventListener = bridge,
        )

        trackResolver = TrackResolver(
            manifestRepository = manifestRepository,
            bridge = bridge,
            cacheStatusProvider = cacheManager,
        )

        syncController = SyncController(
            bridge = bridge,
            player = overlayPlayer,
            trackResolver = trackResolver,
            manifestRepository = manifestRepository,
            networkStatusProvider = bridge,
            scope = lifecycleScope,
            eventListener = bridge,
        )

        bridge.setSnapshotListener { snapshot ->
            syncController.onBridgeEvent(snapshot)
        }

        setupControls()
        startTelemetryLoops()

        lifecycleScope.launch {
            manifestRepository.refresh(force = true)
            bridge.startTimer(lifecycleScope)
            syncController.start()
        }
    }

    override fun onResume() {
        super.onResume()
        renderLiveSpotifySession(SpotifyMediaSessionListenerService.latestSession.value)
    }

    override fun onDestroy() {
        bridge.stopTimer()
        syncController.stop()
        overlayPlayer.release()
        audioServer.stop()
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        val selectable = bridge.selectableTracks
        val trackLabels = selectable.map { it.title }
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, trackLabels)
        binding.trackSelectorDropdown.setAdapter(adapter)
        selectable.firstOrNull()?.let { first ->
            lastSelectedTrackId = first.id
            binding.trackSelectorDropdown.setText(first.title, false)
        }
        binding.trackSelectorDropdown.setOnItemClickListener { _, _, position, _ ->
            val track = selectable.getOrNull(position) ?: return@setOnItemClickListener
            lastSelectedTrackId = track.id
            bridge.selectTrack(track.id, play = true)
        }

        binding.btnPlayPause.setOnClickListener {
            bridge.togglePlayPause()
        }

        binding.btnNext.setOnClickListener {
            bridge.skipToNext()
        }

        binding.btnJumpNearEnd.setOnClickListener {
            bridge.jumpNearEnd(MockSpotifyControlBridge.NEAR_END_OFFSET_MS)
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val snapshot = bridge.getTelemetrySnapshot()
                    binding.seekBarLabel.text = formatSeekLabel(progress.toLong(), snapshot.spotifyDurationMs)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                val targetMs = seekBar?.progress?.toLong() ?: 0L
                bridge.seekTo(targetMs)
            }
        })

        binding.switchConnect.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) {
                bridge.setLocalDevice(!isChecked)
            }
        }

        binding.switchDropNetwork.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) {
                bridge.setNetworkAvailable(!isChecked)
            }
        }

        binding.switchSimulateL0Fail.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) {
                bridge.setSimulateL0Fail(isChecked)
                if (!isChecked) {
                    trackResolver.clearFailedExplicits()
                }
            }
        }

        binding.btnSimulateStreamError.setOnClickListener {
            val state = syncController.currentState
            val activeTrackId = when (state) {
                is OverlayState.Active -> state.mapping.id
                is OverlayState.PlayingTail -> state.mapping.id
                OverlayState.PassThrough -> null
            }
            if (activeTrackId != null) {
                lifecycleScope.launch {
                    syncController.handlePlayerError(
                        activeTrackId,
                        IOException("Simulated stream error from Test Harness"),
                    )
                }
            } else {
                bridge.appendCustomLog(
                    "INFO",
                    "Simulate Stream Error ignored: FSM is PassThrough (start an L1 track first)",
                )
                Toast.makeText(
                    this,
                    "Start an L1 track first to inject an active stream error",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

        binding.btnNotificationAccess.setOnClickListener {
            startActivity(SpotifyMediaSessionListenerService.createNotificationListenerSettingsIntent())
        }

        binding.btnClearLog.setOnClickListener {
            bridge.clearLogs()
        }

        // Allow inner log ScrollView to scroll freely inside outer NestedScrollView.
        binding.logScrollView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                view.parent.requestDisallowInterceptTouchEvent(true)
            }
            false
        }
    }

    private fun startTelemetryLoops() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    bridge.logEntries.collect { entries ->
                        renderLogEntries(entries)
                    }
                }
                launch {
                    SpotifyMediaSessionListenerService.latestSession.collect { live ->
                        renderLiveSpotifySession(live)
                    }
                }
                launch {
                    while (isActive) {
                        val telemetry = bridge.getTelemetrySnapshot()
                        val exoPosMs = overlayPlayer.getCurrentPositionMs()
                        renderTelemetry(telemetry, exoPosMs)
                        renderLiveSpotifySession(SpotifyMediaSessionListenerService.latestSession.value)
                        delay(UI_REFRESH_INTERVAL_MS)
                    }
                }
            }
        }
    }

    private fun renderTelemetry(telemetry: BridgeTelemetrySnapshot, exoPosMs: Long) {
        isUpdatingUi = true
        try {
            val track = telemetry.track
            if (track.isCatalogSelectable && track.id != lastSelectedTrackId) {
                lastSelectedTrackId = track.id
                binding.trackSelectorDropdown.setText(track.title, false)
            }

            binding.trackMetadataText.text = buildString {
                append("id=${track.id} | isrc=${track.isrc ?: "-"} | explicit=${track.explicitId ?: "-"}\n")
                append("spotifyDur=${track.spotifyDurationMs}ms | origDur=${track.originalDurationMs}ms | offset=${track.offsetMs}ms")
            }

            binding.btnPlayPause.text = if (telemetry.isPlaying) {
                getString(R.string.btn_pause)
            } else {
                getString(R.string.btn_play)
            }

            val maxDuration = telemetry.spotifyDurationMs.toInt().coerceAtLeast(1)
            if (binding.seekBar.max != maxDuration) {
                binding.seekBar.max = maxDuration
            }
            if (!isUserSeeking) {
                binding.seekBar.progress = telemetry.spotifyPositionMs.toInt().coerceIn(0, maxDuration)
                binding.seekBarLabel.text = formatSeekLabel(telemetry.spotifyPositionMs, telemetry.spotifyDurationMs)
            }

            binding.switchConnect.isChecked = !telemetry.isLocalDevice
            binding.switchDropNetwork.isChecked = !telemetry.isNetworkAvailable
            binding.switchSimulateL0Fail.isChecked = telemetry.simulateL0Fail
        } finally {
            isUpdatingUi = false
        }

        val (fsmText, fsmColorRes) = when (val state = telemetry.overlayState) {
            OverlayState.PassThrough -> "FSM: PassThrough" to R.color.state_passthrough
            is OverlayState.Active -> "FSM: Active (${state.mapping.id})" to R.color.state_active
            is OverlayState.PlayingTail -> "FSM: PlayingTail (${state.mapping.id})" to R.color.state_playing_tail
        }
        binding.telemetryFsmState.text = fsmText
        binding.telemetryFsmState.setTextColor(ContextCompat.getColor(this, fsmColorRes))

        val actionSummary = when (val action = telemetry.lastResolvedAction) {
            null -> "Action: —"
            is ResolveAction.RedirectNative -> "Action: RedirectNative(${action.explicitId})"
            is ResolveAction.StreamOverlay ->
                "Action: StreamOverlay(offset=${action.offsetMs}ms, origDur=${action.originalDurationMs}ms)"
            is ResolveAction.PassThrough -> "Action: PassThrough(${action.reason})"
        }
        binding.telemetryResolveAction.text = actionSummary

        val muteLabel = if (telemetry.isNativeMuted) "MUTED" else "UNMUTED"
        binding.telemetryMuteState.text =
            "Native Audio: $muteLabel | lastFadeMs: ${telemetry.lastFadeMs}ms | pauseNative=${telemetry.pauseNativeCount} | skipNext=${telemetry.skipToNextCount}"

        val offsetMs = when (val state = telemetry.overlayState) {
            is OverlayState.Active -> state.mapping.offsetMs
            is OverlayState.PlayingTail -> state.mapping.offsetMs
            OverlayState.PassThrough -> telemetry.track.offsetMs
        }
        val driftText = when (telemetry.overlayState) {
            is OverlayState.Active -> {
                val expectedExoPos = (telemetry.spotifyPositionMs + offsetMs).coerceAtLeast(0L)
                val driftMs = expectedExoPos - exoPosMs
                "${if (driftMs >= 0) "+" else ""}${driftMs}ms"
            }
            is OverlayState.PlayingTail -> "tail"
            OverlayState.PassThrough -> "—"
        }
        binding.telemetrySyncPositions.text =
            "Spotify: ${telemetry.spotifyPositionMs}ms | Exo: ${exoPosMs}ms | Drift: $driftText | Offset: ${offsetMs}ms"

        val deviceStatus = if (telemetry.isLocalDevice) "Local Device" else "Spotify Connect (Remote)"
        val networkStatus = if (telemetry.isNetworkAvailable) "Online" else "Offline"
        val l0FailStatus = if (telemetry.simulateL0Fail) "FAIL_SIM" else "Normal"
        binding.telemetryDeviceNetwork.text =
            "Device: $deviceStatus | Network: $networkStatus | L0: $l0FailStatus"
    }

    private fun renderLiveSpotifySession(live: LiveSpotifySessionSnapshot?) {
        val hasAccess = SpotifyMediaSessionListenerService.hasNotificationAccess(this)
        val connected = SpotifyMediaSessionListenerService.listenerConnected.value
        binding.btnNotificationAccess.visibility = if (hasAccess) View.GONE else View.VISIBLE
        if (!hasAccess) {
            binding.liveSpotifySessionText.text =
                "Notification Listener permission not granted (optional for live com.spotify.music observation)."
            return
        }
        if (live == null) {
            binding.liveSpotifySessionText.text =
                "Listener connected=$connected | Waiting for active com.spotify.music MediaSession..."
            return
        }
        binding.liveSpotifySessionText.text = buildString {
            append("${live.title ?: "<untitled>"} — ${live.artist ?: "-"}\n")
            append("state=${live.playbackStateLabel()} | buffering=${live.isBuffering} | estPos=${live.estimatedPositionMs()} / ${live.durationMs}ms")
        }
    }

    private fun renderLogEntries(entries: List<TelemetryLogEntry>) {
        if (entries.isEmpty()) {
            binding.fsmLogText.text = "(No events yet)"
            return
        }
        val formatted = buildString {
            for (entry in entries) {
                val timeStr = timeFormatter.format(Date(entry.timestampMs))
                append(timeStr)
                append(" [")
                append(entry.category)
                append("] ")
                append(entry.message)
                append('\n')
            }
        }
        binding.fsmLogText.text = formatted
        binding.logScrollView.post {
            binding.logScrollView.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun formatSeekLabel(positionMs: Long, durationMs: Long): String =
        "${formatClock(positionMs)} / ${formatClock(durationMs)} (${positionMs} / ${durationMs} ms)"

    private fun formatClock(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    companion object {
        private const val UI_REFRESH_INTERVAL_MS = 100L
    }
}
