package com.openchamber.ptt.audio

import android.os.SystemClock
import com.openchamber.ptt.tts.TtsPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates earcon/vocal-cue draining and Bluetooth A2DP cold-sink wakeup pre-roll across
 * [EarconPlayer], [CuePlayer], and [TtsPlayer].
 *
 * Tracks both time-bounded cue estimates (for short `MODE_STATIC` earcons) and explicit
 * [CompletableDeferred] completion tokens (for on-device TTS cues whose wall-clock duration
 * includes cold `TextToSpeech` initialization), enforces a [DEFAULT_POST_CUE_GAP_MS] drain gap
 * before speech starts, and keeps SCO (`useCommunicationUsage == true`) cues from falsely warming
 * the A2DP media sink.
 */
class AudioOutputCoordinator(
    private val clockElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val lock = Any()
    private var activeCueEndElapsedMs: Long = 0L
    private var activeCueUseCommunication: Boolean = false
    private var activeCueCompletion: CompletableDeferred<Unit>? = null
    private var lastSinkActiveElapsedMs: Long = 0L
    private var hasSinkBeenActive: Boolean = false

    fun onCueStarted(durationMs: Int, useCommunicationUsage: Boolean = false) {
        onCueStarted(durationMs.toLong(), useCommunicationUsage, completionSignal = null)
    }

    fun onCueStarted(
        durationMs: Long,
        useCommunicationUsage: Boolean = false,
        completionSignal: CompletableDeferred<Unit>? = null,
    ) {
        val now = clockElapsedMs()
        val endMs = now + durationMs.coerceAtLeast(0L)
        synchronized(lock) {
            activeCueEndElapsedMs = maxOf(activeCueEndElapsedMs, endMs)
            activeCueUseCommunication = useCommunicationUsage
            if (completionSignal != null) {
                activeCueCompletion = completionSignal
            } else if (activeCueCompletion?.isCompleted == true) {
                activeCueCompletion = null
            }
            if (!useCommunicationUsage) {
                hasSinkBeenActive = true
                lastSinkActiveElapsedMs = maxOf(lastSinkActiveElapsedMs, endMs)
            }
        }
    }

    fun onCueStopped(
        useCommunicationUsage: Boolean = false,
        completionSignal: CompletableDeferred<Unit>? = null,
    ) {
        val now = clockElapsedMs()
        var completionToRelease: CompletableDeferred<Unit>? = null
        synchronized(lock) {
            if (completionSignal != null) {
                completionToRelease = completionSignal
                if (activeCueCompletion === completionSignal) {
                    val wasCommunicationCue = activeCueUseCommunication
                    activeCueCompletion = null
                    activeCueEndElapsedMs = 0L
                    activeCueUseCommunication = false
                    if (!useCommunicationUsage && !wasCommunicationCue) {
                        hasSinkBeenActive = true
                        lastSinkActiveElapsedMs = now
                    }
                }
            } else if (activeCueEndElapsedMs > 0L || activeCueCompletion != null) {
                val wasCommunicationCue = activeCueUseCommunication
                completionToRelease = activeCueCompletion
                activeCueCompletion = null
                activeCueEndElapsedMs = 0L
                activeCueUseCommunication = false
                if (!useCommunicationUsage && !wasCommunicationCue) {
                    hasSinkBeenActive = true
                    lastSinkActiveElapsedMs = now
                }
            }
        }
        completionToRelease?.complete(Unit)
    }

    fun invalidateSinkWarmth() {
        synchronized(lock) {
            hasSinkBeenActive = false
            lastSinkActiveElapsedMs = 0L
        }
    }

    fun onSpeechPlaybackStarted() {
        val now = clockElapsedMs()
        synchronized(lock) {
            hasSinkBeenActive = true
            lastSinkActiveElapsedMs = maxOf(lastSinkActiveElapsedMs, now)
        }
    }

    fun onSpeechPlaybackFinished() {
        val now = clockElapsedMs()
        synchronized(lock) {
            hasSinkBeenActive = true
            lastSinkActiveElapsedMs = maxOf(lastSinkActiveElapsedMs, now)
        }
    }

    suspend fun awaitCueDrainAndResolvePrerollMs(
        useCommunicationUsage: Boolean,
        postCueGapMs: Long = DEFAULT_POST_CUE_GAP_MS,
    ): Int {
        val safeGapMs = postCueGapMs.coerceAtLeast(0L)
        while (true) {
            val now = clockElapsedMs()
            var completion: CompletableDeferred<Unit>? = null
            var remainingCueMs = 0L
            var wasCommCue = false
            synchronized(lock) {
                completion = activeCueCompletion
                remainingCueMs = (activeCueEndElapsedMs - now).coerceAtLeast(0L)
                wasCommCue = activeCueUseCommunication
            }
            val pendingCompletion = completion
            if (pendingCompletion != null) {
                val waitBoundMs = maxOf(remainingCueMs, MAX_ON_DEVICE_CUE_WAIT_MS)
                withTimeoutOrNull(waitBoundMs) {
                    pendingCompletion.await()
                }
                if (safeGapMs > 0L) {
                    delay(safeGapMs)
                }
                val afterWait = clockElapsedMs()
                synchronized(lock) {
                    if (activeCueCompletion === pendingCompletion) {
                        activeCueCompletion = null
                        activeCueEndElapsedMs = 0L
                        activeCueUseCommunication = false
                    }
                    if (!wasCommCue && !useCommunicationUsage) {
                        hasSinkBeenActive = true
                        lastSinkActiveElapsedMs = maxOf(lastSinkActiveElapsedMs, afterWait)
                    }
                }
                continue
            }
            if (remainingCueMs <= 0L) {
                break
            }
            delay(remainingCueMs + safeGapMs)
            val afterWait = clockElapsedMs()
            synchronized(lock) {
                val wasCommAfter = activeCueUseCommunication
                if (activeCueEndElapsedMs <= afterWait) {
                    activeCueEndElapsedMs = 0L
                    activeCueUseCommunication = false
                }
                if (!wasCommAfter && !useCommunicationUsage) {
                    hasSinkBeenActive = true
                    lastSinkActiveElapsedMs = maxOf(lastSinkActiveElapsedMs, afterWait)
                }
            }
        }

        if (useCommunicationUsage) {
            return 0
        }

        val now = clockElapsedMs()
        val isCold = synchronized(lock) {
            !hasSinkBeenActive || (now - lastSinkActiveElapsedMs) > COLD_SINK_IDLE_THRESHOLD_MS
        }
        return if (isCold) DEFAULT_PREROLL_MS else 0
    }

    fun stopAll(
        earconPlayer: EarconPlayer? = null,
        ttsPlayer: TtsPlayer? = null,
        cuePlayer: CuePlayer? = null,
    ) {
        cuePlayer?.stop()
        earconPlayer?.stop()
        ttsPlayer?.stop()
        onCueStopped()
    }

    companion object {
        const val DEFAULT_POST_CUE_GAP_MS = 70L
        const val MAX_ON_DEVICE_CUE_WAIT_MS = 6_000L
        const val COLD_SINK_IDLE_THRESHOLD_MS = 2_500L
        const val DEFAULT_PREROLL_MS = 160
    }
}
