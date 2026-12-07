package com.openchamber.ptt.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media.session.MediaButtonReceiver
import com.openchamber.ptt.diagnostics.AudioDebugCategory
import com.openchamber.ptt.diagnostics.AudioDebugOutcome
import com.openchamber.ptt.diagnostics.AudioDebugRegistry

/**
 * Owns `OpenChamberPttMediaSession` ([MediaSessionCompat]), normalizes headset and AVRCP
 * transport commands into [RawMediaInput] events, publishes [PlaybackStateCompat] transitions so
 * Android 14+ preserves media-button ownership while screen-locked, and re-asserts active
 * ownership after Telecom HFP capture disconnects.
 */
internal class PttMediaSessionController(
    context: Context,
    private val currentState: () -> PttState,
    private val currentGroupingMode: () -> TapGroupingMode,
    private val isAvrcpTrackControlsEnabled: () -> Boolean,
    private val onRawInput: (RawMediaInput, TapGroupingMode) -> Unit,
) {
    private var session: MediaSessionCompat? = null

    @Volatile
    var lastPlaybackState: Int = PlaybackStateCompat.STATE_NONE
        private set

    val mediaSession: MediaSessionCompat
        get() = checkNotNull(session) { "MediaSessionCompat has been released" }

    val isActive: Boolean
        get() = session?.isActive == true

    init {
        val mbrComponent = ComponentName(context, MediaButtonReceiver::class.java)
        val mbrIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
            component = mbrComponent
        }
        val mbrPendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            mbrIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSessionCompat(context, MEDIA_SESSION_TAG, mbrComponent, mbrPendingIntent).apply {
            setPlaybackToLocal(AudioManager.STREAM_MUSIC)
            setCallback(createCallback())
        }
    }

    fun handleMediaButtonIntent(intent: Intent) {
        session?.let { MediaButtonReceiver.handleIntent(it, intent) }
    }

    fun updatePlaybackState(
        pttState: PttState,
        isScreenOff: Boolean,
        draftVolumeEnabled: Boolean,
    ) {
        val activeSession = session ?: return
        val shouldBeActive = pttState != PttState.DISARMED
        if (activeSession.isActive != shouldBeActive) {
            activeSession.isActive = shouldBeActive
        }
        val playbackStateCode = PttForegroundService.resolveMediaSessionPlaybackState(
            pttState = pttState,
            isScreenOff = isScreenOff,
            draftVolumeEnabled = draftVolumeEnabled,
        )
        lastPlaybackState = playbackStateCode
        val stateObj = PlaybackStateCompat.Builder()
            .setActions(MEDIA_SESSION_ACTIONS)
            .setState(playbackStateCode, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1.0f)
            .build()
        activeSession.setPlaybackState(stateObj)
    }

    fun reassertActive(): Boolean {
        val activeSession = session ?: return false
        activeSession.isActive = true
        return activeSession.isActive
    }

    fun release() {
        session?.let { activeSession ->
            activeSession.isActive = false
            activeSession.release()
        }
        session = null
        lastPlaybackState = PlaybackStateCompat.STATE_NONE
    }

    private fun createCallback(): MediaSessionCompat.Callback =
        object : MediaSessionCompat.Callback() {
            override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                val pttState = currentState()
                if (pttState == PttState.DISARMED) {
                    AudioDebugRegistry.shared.record(
                        category = AudioDebugCategory.MEDIA_BUTTON,
                        event = "onMediaButtonEvent",
                        outcome = AudioDebugOutcome.IGNORED,
                        pttState = PttState.DISARMED.name,
                        details = mapOf("reason" to "disarmed"),
                    )
                    return false
                }
                val keyEvent = IntentCompat.getParcelableExtra(
                    mediaButtonEvent,
                    Intent.EXTRA_KEY_EVENT,
                    KeyEvent::class.java,
                )
                if (keyEvent == null) {
                    AudioDebugRegistry.shared.record(
                        category = AudioDebugCategory.MEDIA_BUTTON,
                        event = "onMediaButtonEvent",
                        outcome = AudioDebugOutcome.IGNORED,
                        pttState = pttState.name,
                        details = mapOf(
                            "reason" to "missing_key_event",
                            "action" to (mediaButtonEvent.action ?: "null"),
                        ),
                    )
                    return super.onMediaButtonEvent(mediaButtonEvent)
                }
                val keyCodeName = KeyEvent.keyCodeToString(keyEvent.keyCode)
                val actionName = keyActionName(keyEvent.action)
                val rawInput = when (keyEvent.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                    KeyEvent.KEYCODE_HEADSETHOOK,
                    KeyEvent.KEYCODE_MEDIA_PLAY,
                    KeyEvent.KEYCODE_MEDIA_PAUSE,
                    -> RawMediaInput.PRIMARY_TAP
                    KeyEvent.KEYCODE_MEDIA_NEXT -> RawMediaInput.NEXT
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> RawMediaInput.PREVIOUS
                    KeyEvent.KEYCODE_MEDIA_STOP -> RawMediaInput.STOP
                    else -> null
                }
                if (rawInput == null) {
                    AudioDebugRegistry.shared.record(
                        category = AudioDebugCategory.MEDIA_BUTTON,
                        event = "onMediaButtonEvent($keyCodeName)",
                        outcome = AudioDebugOutcome.IGNORED,
                        pttState = pttState.name,
                        details = mapOf(
                            "reason" to "unhandled_keycode",
                            "keyCode" to keyCodeName,
                            "action" to actionName,
                            "repeatCount" to keyEvent.repeatCount,
                            "source" to (keyEvent.device?.name ?: "unknown"),
                        ),
                    )
                    return super.onMediaButtonEvent(mediaButtonEvent)
                }
                if (keyEvent.action != KeyEvent.ACTION_DOWN || keyEvent.repeatCount != 0) {
                    val ignoreReason = if (keyEvent.action != KeyEvent.ACTION_DOWN) {
                        "non_down_action"
                    } else {
                        "repeat_event"
                    }
                    AudioDebugRegistry.shared.record(
                        category = AudioDebugCategory.MEDIA_BUTTON,
                        event = "onMediaButtonEvent($keyCodeName)",
                        outcome = AudioDebugOutcome.IGNORED,
                        pttState = pttState.name,
                        details = mapOf(
                            "reason" to ignoreReason,
                            "keyCode" to keyCodeName,
                            "action" to actionName,
                            "repeatCount" to keyEvent.repeatCount,
                            "rawInput" to rawInput.name,
                        ),
                    )
                    return true
                }
                if ((rawInput == RawMediaInput.NEXT || rawInput == RawMediaInput.PREVIOUS) &&
                    !isAvrcpTrackControlsEnabled()
                ) {
                    AudioDebugRegistry.shared.record(
                        category = AudioDebugCategory.MEDIA_BUTTON,
                        event = "onMediaButtonEvent($keyCodeName)",
                        outcome = AudioDebugOutcome.IGNORED,
                        pttState = pttState.name,
                        details = mapOf(
                            "reason" to "avrcp_track_controls_disabled",
                            "keyCode" to keyCodeName,
                            "rawInput" to rawInput.name,
                        ),
                    )
                    return true
                }
                val mode = currentGroupingMode()
                AudioDebugRegistry.shared.record(
                    category = AudioDebugCategory.MEDIA_BUTTON,
                    event = "onMediaButtonEvent($keyCodeName)",
                    outcome = AudioDebugOutcome.ACCEPTED,
                    pttState = pttState.name,
                    details = mapOf(
                        "keyCode" to keyCodeName,
                        "action" to actionName,
                        "rawInput" to rawInput.name,
                        "groupingMode" to mode.name,
                        "source" to (keyEvent.device?.name ?: "unknown"),
                    ),
                )
                onRawInput(rawInput, mode)
                return true
            }

            override fun onPlay() {
                dispatchTransportCommand("MediaSession.onPlay", RawMediaInput.PRIMARY_TAP)
            }

            override fun onPause() {
                dispatchTransportCommand("MediaSession.onPause", RawMediaInput.PRIMARY_TAP)
            }

            override fun onSkipToNext() {
                dispatchTransportCommand("MediaSession.onSkipToNext", RawMediaInput.NEXT, requireAvrcp = true)
            }

            override fun onSkipToPrevious() {
                dispatchTransportCommand("MediaSession.onSkipToPrevious", RawMediaInput.PREVIOUS, requireAvrcp = true)
            }

            override fun onStop() {
                dispatchTransportCommand("MediaSession.onStop", RawMediaInput.STOP)
            }

            private fun dispatchTransportCommand(
                eventName: String,
                rawInput: RawMediaInput,
                requireAvrcp: Boolean = false,
            ) {
                val pttState = currentState()
                if (pttState == PttState.DISARMED) return
                if (requireAvrcp && !isAvrcpTrackControlsEnabled()) {
                    AudioDebugRegistry.shared.record(
                        category = AudioDebugCategory.MEDIA_BUTTON,
                        event = eventName,
                        outcome = AudioDebugOutcome.IGNORED,
                        pttState = pttState.name,
                        details = mapOf(
                            "reason" to "avrcp_track_controls_disabled",
                            "rawInput" to rawInput.name,
                        ),
                    )
                    return
                }
                val mode = currentGroupingMode()
                AudioDebugRegistry.shared.record(
                    category = AudioDebugCategory.MEDIA_BUTTON,
                    event = eventName,
                    outcome = AudioDebugOutcome.ACCEPTED,
                    pttState = pttState.name,
                    details = mapOf(
                        "rawInput" to rawInput.name,
                        "groupingMode" to mode.name,
                    ),
                )
                onRawInput(rawInput, mode)
            }
        }

    companion object {
        private const val MEDIA_SESSION_TAG = "OpenChamberPttMediaSession"

        private const val MEDIA_SESSION_ACTIONS =
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_STOP or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
    }
}
