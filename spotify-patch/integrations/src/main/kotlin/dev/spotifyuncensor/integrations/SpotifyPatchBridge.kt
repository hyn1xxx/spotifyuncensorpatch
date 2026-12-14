package dev.spotifyuncensor.integrations

import dev.spotifyuncensor.overlay.bridge.SpotifyControlBridge
import dev.spotifyuncensor.overlay.model.PlayerSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridges `overlay-core`'s [SpotifyControlBridge] contract to Spotify runtime delegates.
 *
 * Uses Spotify's `PlaybackService.Duck` Esperanto RPC (instant `0.0` mute via `Duck(START)`,
 * smooth `180 ms` fade-in unmute via `Duck(STOP)`) and internal gain callbacks rather than
 * `AudioManager.STREAM_MUSIC` or Java `AudioTrack` so the overlay ExoPlayer continues playing
 * undisturbed.
 */
class SpotifyPatchBridge(
    private val fadeScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val fadeStepDelayMs: Long = FADE_STEP_DELAY_MS,
) : SpotifyControlBridge {

    fun interface NativeGainDelegate {
        fun setGain(gain: Float)
    }

    fun interface NativeDuckDelegate {
        fun setDuck(muted: Boolean, fadeMs: Long)
    }

    private val snapshotRef = AtomicReference<PlayerSnapshot?>(null)
    private val fadeLock = Any()

    @Volatile
    private var snapshotSupplier: (() -> PlayerSnapshot?)? = null

    @Volatile
    private var nativeGainDelegate: NativeGainDelegate? = null

    @Volatile
    private var nativeDuckDelegate: NativeDuckDelegate? = null

    @Volatile
    private var pauseDelegate: (() -> Unit)? = null

    @Volatile
    private var skipNextDelegate: (() -> Unit)? = null

    @Volatile
    private var playUriDelegate: ((String) -> Unit)? = null

    @Volatile
    private var explicitAvailabilityDelegate: ((String) -> Boolean)? = null

    @Volatile
    var isNativeMuted: Boolean = false
        private set

    @Volatile
    var isFadingIn: Boolean = false
        private set

    @Volatile
    var currentNativeGain: Float = FULL_GAIN
        private set

    @Volatile
    var lastFadeMs: Long = 0L
        private set

    private var fadeJob: Job? = null
    private var fadeGeneration: Long = 0L

    fun updateSnapshot(snapshot: PlayerSnapshot?) {
        snapshotRef.set(snapshot)
    }

    fun registerSnapshotSupplier(supplier: (() -> PlayerSnapshot?)?) {
        snapshotSupplier = supplier
    }

    fun registerNativeGainDelegate(delegate: NativeGainDelegate?) {
        registerNativeGainDelegate(delegate, applyCurrentGain = true)
    }

    fun registerNativeGainDelegate(
        delegate: NativeGainDelegate?,
        applyCurrentGain: Boolean,
    ) {
        nativeGainDelegate = delegate
        if (applyCurrentGain && delegate != null) {
            try {
                delegate.setGain(currentNativeGain)
            } catch (_: Throwable) {
                // Never allow host delegate failures to destabilize bridge registration.
            }
        }
    }

    fun registerNativeDuckDelegate(delegate: NativeDuckDelegate?) {
        nativeDuckDelegate = delegate
    }

    fun registerPauseDelegate(delegate: (() -> Unit)?) {
        pauseDelegate = delegate
    }

    fun registerSkipNextDelegate(delegate: (() -> Unit)?) {
        skipNextDelegate = delegate
    }

    fun registerPlayUriDelegate(delegate: ((String) -> Unit)?) {
        playUriDelegate = delegate
    }

    fun registerExplicitAvailabilityDelegate(delegate: ((String) -> Boolean)?) {
        explicitAvailabilityDelegate = delegate
    }

    override fun getCurrentSnapshot(): PlayerSnapshot? {
        return try {
            snapshotSupplier?.invoke() ?: snapshotRef.get()
        } catch (_: Throwable) {
            snapshotRef.get()
        }
    }

    override fun setNativeMuted(muted: Boolean, fadeMs: Long) {
        val targetFadeMs = fadeMs.coerceAtLeast(0L)
        if (muted) {
            synchronized(fadeLock) {
                fadeGeneration++
                fadeJob?.cancel()
                fadeJob = null
                isFadingIn = false
                isNativeMuted = true
                lastFadeMs = targetFadeMs
                applyGainInternal(MUTED_GAIN)
                applyDuckInternal(muted = true, fadeMs = targetFadeMs)
            }
            return
        }

        synchronized(fadeLock) {
            val myGeneration = ++fadeGeneration
            fadeJob?.cancel()
            fadeJob = null
            isNativeMuted = false
            lastFadeMs = targetFadeMs
            applyDuckInternal(muted = false, fadeMs = targetFadeMs)

            if (targetFadeMs == 0L || !fadeScope.isActive) {
                isFadingIn = false
                applyGainInternal(FULL_GAIN)
                return
            }

            val startGain = currentNativeGain.coerceIn(MUTED_GAIN, FULL_GAIN)
            if (startGain >= FULL_GAIN) {
                isFadingIn = false
                applyGainInternal(FULL_GAIN)
                return
            }

            val stepCount = (targetFadeMs / fadeStepDelayMs.coerceAtLeast(1L))
                .toInt()
                .coerceIn(MIN_FADE_STEPS, MAX_FADE_STEPS)
            val stepDelay = (targetFadeMs / stepCount).coerceAtLeast(1L)
            isFadingIn = true

            fadeJob = fadeScope.launch {
                try {
                    for (step in 1..stepCount) {
                        val shouldContinue = synchronized(fadeLock) {
                            if (!isActive || isNativeMuted || fadeGeneration != myGeneration) {
                                false
                            } else {
                                val fraction = step.toFloat() / stepCount.toFloat()
                                val nextGain = startGain + (FULL_GAIN - startGain) * fraction
                                applyGainInternal(nextGain.coerceIn(MUTED_GAIN, FULL_GAIN))
                                true
                            }
                        }
                        if (!shouldContinue) return@launch
                        if (step < stepCount) {
                            delay(stepDelay)
                        }
                    }
                    synchronized(fadeLock) {
                        if (fadeGeneration == myGeneration && !isNativeMuted) {
                            applyGainInternal(FULL_GAIN)
                        }
                    }
                } finally {
                    synchronized(fadeLock) {
                        if (fadeGeneration == myGeneration) {
                            isFadingIn = false
                            if (!isNativeMuted && currentNativeGain < FULL_GAIN) {
                                applyGainInternal(FULL_GAIN)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun pauseNative() {
        try {
            pauseDelegate?.invoke()
        } catch (_: Throwable) {
            // Swallow host/Esperanto errors to preserve stability.
        }
    }

    override fun skipToNext() {
        try {
            skipNextDelegate?.invoke()
        } catch (_: Throwable) {
            // Swallow host/Esperanto errors to preserve stability.
        }
    }

    override fun playTrackUri(uri: String) {
        try {
            playUriDelegate?.invoke(uri)
        } catch (_: Throwable) {
            // Swallow host/Esperanto errors to preserve stability.
        }
    }

    override fun isExplicitTrackAvailable(explicitId: String): Boolean {
        val normalized = explicitId.trim()
        if (normalized.isEmpty()) return false
        return try {
            explicitAvailabilityDelegate?.invoke(normalized) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun applyGainInternal(gain: Float) {
        val clamped = gain.coerceIn(MUTED_GAIN, FULL_GAIN)
        currentNativeGain = clamped
        try {
            nativeGainDelegate?.setGain(clamped)
        } catch (_: Throwable) {
            // Protect fade/mute callers if host Oboe controller throws or is torn down.
        }
    }

    private fun applyDuckInternal(muted: Boolean, fadeMs: Long) {
        try {
            nativeDuckDelegate?.setDuck(muted, fadeMs)
        } catch (_: Throwable) {
            // Protect callers if Esperanto Duck RPC throws or transport is invalidated.
        }
    }

    companion object {
        const val MUTED_GAIN: Float = 0.0f
        const val FULL_GAIN: Float = 1.0f
        const val DEFAULT_UNMUTE_FADE_MS: Long = 180L
        internal const val FADE_STEP_DELAY_MS: Long = 20L
        private const val MIN_FADE_STEPS: Int = 5
        private const val MAX_FADE_STEPS: Int = 20
    }
}
