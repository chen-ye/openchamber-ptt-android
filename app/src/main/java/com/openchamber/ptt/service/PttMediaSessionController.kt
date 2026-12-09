package com.openchamber.ptt.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media.session.MediaButtonReceiver
import com.openchamber.ptt.R
import com.openchamber.ptt.diagnostics.AudioDebugCategory
import com.openchamber.ptt.diagnostics.AudioDebugOutcome
import com.openchamber.ptt.diagnostics.AudioDebugRegistry

/**
 * Owns `OpenChamberPttMediaSession` ([MediaSessionCompat]), normalizes headset and AVRCP
 * transport commands into [RawMediaInput] events, publishes [PlaybackStateCompat] transitions
 * (switching dynamically between PTT button-capture metadata-free mode and full `MediaStyle`
 * transport controls with progress scrubbing, `-15s`/`+15s`, and response skipping), and
 * re-asserts active ownership after Telecom HFP capture disconnects.
 */
internal class PttMediaSessionController(
    context: Context,
    private val currentState: () -> PttState,
    private val currentGroupingMode: () -> TapGroupingMode,
    private val isAvrcpTrackControlsEnabled: () -> Boolean,
    private val isMediaPlayerModeActive: () -> Boolean = { false },
    private val isStandalonePlaybackActive: () -> Boolean = { false },
    private val onRawInput: (RawMediaInput, TapGroupingMode) -> Unit,
    private val onMediaPlay: () -> Unit = {},
    private val onMediaPause: () -> Unit = {},
    private val onMediaStop: () -> Unit = {},
    private val onMediaSeekTo: (Long) -> Unit = {},
    private val onMediaSeekRelative: (Long) -> Unit = {},
    private val onMediaSkipPrevious: () -> Unit = {},
    private val onMediaSkipNext: () -> Unit = {},
) {
    private data class MetadataKey(
        val title: String,
        val subtitle: String,
        val durationMs: Long,
    )

    internal enum class MediaTransportAction {
        PLAY,
        PAUSE,
        STOP,
        SKIP_NEXT,
        SKIP_PREVIOUS,
        RAW_PTT,
        IGNORE_AVRCP_DISABLED,
    }

    private var session: MediaSessionCompat? = null
    private var lastMetadataKey: MetadataKey? = null

    @Volatile
    var lastPlaybackState: Int = PlaybackStateCompat.STATE_NONE
        private set

    val mediaSession: MediaSessionCompat
        get() = checkNotNull(session) { "MediaSessionCompat has been released" }

    val sessionToken: MediaSessionCompat.Token
        get() = mediaSession.sessionToken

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
            setSessionActivity(
                PendingIntent.getActivity(
                    context,
                    10,
                    Intent(context, com.openchamber.ptt.MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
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
        mediaTitle: String? = null,
        mediaSubtitle: String? = null,
        mediaPositionMs: Long = 0L,
        mediaDurationMs: Long = 0L,
        isMediaBuffering: Boolean = false,
        isMediaSeekable: Boolean = false,
    ) {
        val activeSession = session ?: return
        val shouldBeActive = pttState != PttState.DISARMED
        if (activeSession.isActive != shouldBeActive) {
            activeSession.isActive = shouldBeActive
        }

        val mediaPlayerActive = isMediaPlayerModeActive() &&
            (pttState == PttState.SPEAKING_TTS || pttState == PttState.PAUSED_TTS)

        if (mediaPlayerActive) {
            val resolvedTitle = mediaTitle?.trim()?.takeIf { it.isNotEmpty() } ?: "OpenChamber PTT"
            val resolvedSubtitle = mediaSubtitle?.trim()?.takeIf { it.isNotEmpty() } ?: "Assistant reply"
            val resolvedDuration = mediaDurationMs.coerceAtLeast(1L)
            val metaKey = MetadataKey(
                title = resolvedTitle,
                subtitle = resolvedSubtitle,
                durationMs = resolvedDuration,
            )
            if (metaKey != lastMetadataKey) {
                lastMetadataKey = metaKey
                activeSession.setMetadata(
                    MediaMetadataCompat.Builder()
                        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, resolvedTitle)
                        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, resolvedSubtitle)
                        .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, resolvedDuration)
                        .build(),
                )
            }

            val playbackStateCode = if (pttState == PttState.PAUSED_TTS) {
                PlaybackStateCompat.STATE_PAUSED
            } else if (isMediaBuffering) {
                PlaybackStateCompat.STATE_BUFFERING
            } else {
                PlaybackStateCompat.STATE_PLAYING
            }
            lastPlaybackState = playbackStateCode
            val speed = if (playbackStateCode == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0.0f
            val allowSeek = isMediaSeekable && !isMediaBuffering
            val builder = PlaybackStateCompat.Builder()
                .setActions(mediaPlayerActionsFor(seekable = allowSeek))
                .setState(playbackStateCode, mediaPositionMs.coerceIn(0L, resolvedDuration), speed)
            if (allowSeek) {
                builder
                    .addCustomAction(
                        PlaybackStateCompat.CustomAction.Builder(
                            ACTION_REWIND_15S,
                            "-15s",
                            R.drawable.ic_replay_15,
                        ).build(),
                    )
                    .addCustomAction(
                        PlaybackStateCompat.CustomAction.Builder(
                            ACTION_FORWARD_15S,
                            "+15s",
                            R.drawable.ic_forward_15,
                        ).build(),
                    )
            }
            activeSession.setPlaybackState(builder.build())
            return
        }

        if (lastMetadataKey != null) {
            lastMetadataKey = null
            activeSession.setMetadata(null)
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
        lastMetadataKey = null
        lastPlaybackState = PlaybackStateCompat.STATE_NONE
    }

    private fun currentCallerPackage(): String? =
        runCatching { session?.currentControllerInfo?.packageName }.getOrNull()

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
                val rawInput = rawInputForKeyCode(keyEvent.keyCode)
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

                val route = resolveKeyEventAction(
                    keyCode = keyEvent.keyCode,
                    rawInput = rawInput,
                    pttState = pttState,
                    mediaPlayerMode = isMediaPlayerModeActive(),
                    standalonePlayback = isStandalonePlaybackActive(),
                    avrcpTrackControlsEnabled = isAvrcpTrackControlsEnabled(),
                    isBluetoothCaller = isBluetoothCallerPackage(currentCallerPackage()),
                )

                when (route) {
                    MediaTransportAction.IGNORE_AVRCP_DISABLED -> {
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
                    MediaTransportAction.PLAY -> {
                        AudioDebugRegistry.shared.record(
                            category = AudioDebugCategory.MEDIA_BUTTON,
                            event = "onMediaButtonEvent($keyCodeName)",
                            outcome = AudioDebugOutcome.ACCEPTED,
                            pttState = pttState.name,
                            details = mapOf("keyCode" to keyCodeName, "mediaAction" to "play"),
                        )
                        onMediaPlay()
                        return true
                    }
                    MediaTransportAction.PAUSE -> {
                        AudioDebugRegistry.shared.record(
                            category = AudioDebugCategory.MEDIA_BUTTON,
                            event = "onMediaButtonEvent($keyCodeName)",
                            outcome = AudioDebugOutcome.ACCEPTED,
                            pttState = pttState.name,
                            details = mapOf("keyCode" to keyCodeName, "mediaAction" to "pause"),
                        )
                        onMediaPause()
                        return true
                    }
                    MediaTransportAction.STOP -> {
                        AudioDebugRegistry.shared.record(
                            category = AudioDebugCategory.MEDIA_BUTTON,
                            event = "onMediaButtonEvent($keyCodeName)",
                            outcome = AudioDebugOutcome.ACCEPTED,
                            pttState = pttState.name,
                            details = mapOf("keyCode" to keyCodeName, "mediaAction" to "stop"),
                        )
                        onMediaStop()
                        return true
                    }
                    MediaTransportAction.SKIP_NEXT -> {
                        AudioDebugRegistry.shared.record(
                            category = AudioDebugCategory.MEDIA_BUTTON,
                            event = "onMediaButtonEvent($keyCodeName)",
                            outcome = AudioDebugOutcome.ACCEPTED,
                            pttState = pttState.name,
                            details = mapOf("keyCode" to keyCodeName, "mediaAction" to "skip_next"),
                        )
                        onMediaSkipNext()
                        return true
                    }
                    MediaTransportAction.SKIP_PREVIOUS -> {
                        AudioDebugRegistry.shared.record(
                            category = AudioDebugCategory.MEDIA_BUTTON,
                            event = "onMediaButtonEvent($keyCodeName)",
                            outcome = AudioDebugOutcome.ACCEPTED,
                            pttState = pttState.name,
                            details = mapOf("keyCode" to keyCodeName, "mediaAction" to "skip_previous"),
                        )
                        onMediaSkipPrevious()
                        return true
                    }
                    MediaTransportAction.RAW_PTT -> {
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
                }
            }

            override fun onPlay() {
                val pttState = currentState()
                if (pttState == PttState.DISARMED) return
                val action = resolveCallbackAction(
                    callbackAction = MediaTransportAction.PLAY,
                    pttState = pttState,
                    mediaPlayerMode = isMediaPlayerModeActive(),
                    standalonePlayback = isStandalonePlaybackActive(),
                    avrcpTrackControlsEnabled = isAvrcpTrackControlsEnabled(),
                    isBluetoothCaller = isBluetoothCallerPackage(currentCallerPackage()),
                )
                if (action == MediaTransportAction.PLAY) {
                    onMediaPlay()
                    return
                }
                dispatchTransportCommand("MediaSession.onPlay", RawMediaInput.PRIMARY_TAP)
            }

            override fun onPause() {
                val pttState = currentState()
                if (pttState == PttState.DISARMED) return
                val action = resolveCallbackAction(
                    callbackAction = MediaTransportAction.PAUSE,
                    pttState = pttState,
                    mediaPlayerMode = isMediaPlayerModeActive(),
                    standalonePlayback = isStandalonePlaybackActive(),
                    avrcpTrackControlsEnabled = isAvrcpTrackControlsEnabled(),
                    isBluetoothCaller = isBluetoothCallerPackage(currentCallerPackage()),
                )
                if (action == MediaTransportAction.PAUSE) {
                    onMediaPause()
                    return
                }
                dispatchTransportCommand("MediaSession.onPause", RawMediaInput.PRIMARY_TAP)
            }

            override fun onSkipToNext() {
                val pttState = currentState()
                if (pttState == PttState.DISARMED) return
                val action = resolveCallbackAction(
                    callbackAction = MediaTransportAction.SKIP_NEXT,
                    pttState = pttState,
                    mediaPlayerMode = isMediaPlayerModeActive(),
                    standalonePlayback = isStandalonePlaybackActive(),
                    avrcpTrackControlsEnabled = isAvrcpTrackControlsEnabled(),
                    isBluetoothCaller = isBluetoothCallerPackage(currentCallerPackage()),
                )
                if (action == MediaTransportAction.SKIP_NEXT) {
                    onMediaSkipNext()
                    return
                }
                dispatchTransportCommand("MediaSession.onSkipToNext", RawMediaInput.NEXT, requireAvrcp = true)
            }

            override fun onSkipToPrevious() {
                val pttState = currentState()
                if (pttState == PttState.DISARMED) return
                val action = resolveCallbackAction(
                    callbackAction = MediaTransportAction.SKIP_PREVIOUS,
                    pttState = pttState,
                    mediaPlayerMode = isMediaPlayerModeActive(),
                    standalonePlayback = isStandalonePlaybackActive(),
                    avrcpTrackControlsEnabled = isAvrcpTrackControlsEnabled(),
                    isBluetoothCaller = isBluetoothCallerPackage(currentCallerPackage()),
                )
                if (action == MediaTransportAction.SKIP_PREVIOUS) {
                    onMediaSkipPrevious()
                    return
                }
                dispatchTransportCommand("MediaSession.onSkipToPrevious", RawMediaInput.PREVIOUS, requireAvrcp = true)
            }

            override fun onStop() {
                val pttState = currentState()
                if (pttState == PttState.DISARMED) return
                if (isMediaPlayerModeActive() &&
                    (pttState == PttState.SPEAKING_TTS || pttState == PttState.PAUSED_TTS)
                ) {
                    onMediaStop()
                    return
                }
                dispatchTransportCommand("MediaSession.onStop", RawMediaInput.STOP)
            }

            override fun onSeekTo(pos: Long) {
                val pttState = currentState()
                if (isMediaPlayerModeActive() &&
                    (pttState == PttState.SPEAKING_TTS || pttState == PttState.PAUSED_TTS)
                ) {
                    onMediaSeekTo(pos)
                }
            }

            override fun onCustomAction(action: String?, extras: Bundle?) {
                val pttState = currentState()
                if (!isMediaPlayerModeActive() ||
                    (pttState != PttState.SPEAKING_TTS && pttState != PttState.PAUSED_TTS)
                ) {
                    return
                }
                when (action) {
                    ACTION_REWIND_15S -> onMediaSeekRelative(-SEEK_STEP_MS)
                    ACTION_FORWARD_15S -> onMediaSeekRelative(SEEK_STEP_MS)
                }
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
        const val ACTION_REWIND_15S = "com.openchamber.ptt.media.REWIND_15S"
        const val ACTION_FORWARD_15S = "com.openchamber.ptt.media.FORWARD_15S"
        const val SEEK_STEP_MS = 15_000L

        private const val MEDIA_SESSION_ACTIONS =
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_STOP or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS

        private const val MEDIA_PLAYER_BASE_ACTIONS =
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_STOP or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS

        private const val MEDIA_PLAYER_SEEKABLE_ACTIONS =
            MEDIA_PLAYER_BASE_ACTIONS or PlaybackStateCompat.ACTION_SEEK_TO

        internal fun mediaPlayerActionsFor(seekable: Boolean): Long =
            if (seekable) MEDIA_PLAYER_SEEKABLE_ACTIONS else MEDIA_PLAYER_BASE_ACTIONS

        internal fun isBluetoothCallerPackage(packageName: String?): Boolean =
            packageName == "com.android.bluetooth" || packageName == "com.google.android.bluetooth"

        internal fun rawInputForKeyCode(keyCode: Int): RawMediaInput? = when (keyCode) {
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

        internal fun resolveKeyEventAction(
            keyCode: Int,
            rawInput: RawMediaInput,
            pttState: PttState,
            mediaPlayerMode: Boolean,
            standalonePlayback: Boolean,
            avrcpTrackControlsEnabled: Boolean,
            isBluetoothCaller: Boolean,
        ): MediaTransportAction {
            if ((rawInput == RawMediaInput.NEXT || rawInput == RawMediaInput.PREVIOUS) &&
                !avrcpTrackControlsEnabled
            ) {
                return MediaTransportAction.IGNORE_AVRCP_DISABLED
            }
            val inMediaPlayback = mediaPlayerMode &&
                (pttState == PttState.SPEAKING_TTS || pttState == PttState.PAUSED_TTS)
            if (!inMediaPlayback) {
                return MediaTransportAction.RAW_PTT
            }
            if (rawInput == RawMediaInput.NEXT) return MediaTransportAction.SKIP_NEXT
            if (rawInput == RawMediaInput.PREVIOUS) return MediaTransportAction.SKIP_PREVIOUS
            if (rawInput == RawMediaInput.STOP) return MediaTransportAction.STOP

            val allowExplicitPlayPause = !isBluetoothCaller || standalonePlayback
            if (allowExplicitPlayPause) {
                if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY && pttState == PttState.PAUSED_TTS) {
                    return MediaTransportAction.PLAY
                }
                if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE && pttState == PttState.SPEAKING_TTS) {
                    return MediaTransportAction.PAUSE
                }
            }
            return MediaTransportAction.RAW_PTT
        }

        internal fun resolveCallbackAction(
            callbackAction: MediaTransportAction,
            pttState: PttState,
            mediaPlayerMode: Boolean,
            standalonePlayback: Boolean,
            avrcpTrackControlsEnabled: Boolean,
            isBluetoothCaller: Boolean,
        ): MediaTransportAction {
            val inMediaPlayback = mediaPlayerMode &&
                (pttState == PttState.SPEAKING_TTS || pttState == PttState.PAUSED_TTS)
            if (!inMediaPlayback) {
                return MediaTransportAction.RAW_PTT
            }
            return when (callbackAction) {
                MediaTransportAction.PLAY -> {
                    if (pttState == PttState.PAUSED_TTS && (!isBluetoothCaller || standalonePlayback)) {
                        MediaTransportAction.PLAY
                    } else {
                        MediaTransportAction.RAW_PTT
                    }
                }
                MediaTransportAction.PAUSE -> {
                    if (pttState == PttState.SPEAKING_TTS && (!isBluetoothCaller || standalonePlayback)) {
                        MediaTransportAction.PAUSE
                    } else {
                        MediaTransportAction.RAW_PTT
                    }
                }
                MediaTransportAction.SKIP_NEXT -> {
                    if (!isBluetoothCaller || avrcpTrackControlsEnabled) {
                        MediaTransportAction.SKIP_NEXT
                    } else {
                        MediaTransportAction.IGNORE_AVRCP_DISABLED
                    }
                }
                MediaTransportAction.SKIP_PREVIOUS -> {
                    if (!isBluetoothCaller || avrcpTrackControlsEnabled) {
                        MediaTransportAction.SKIP_PREVIOUS
                    } else {
                        MediaTransportAction.IGNORE_AVRCP_DISABLED
                    }
                }
                MediaTransportAction.STOP -> MediaTransportAction.STOP
                else -> MediaTransportAction.RAW_PTT
            }
        }

        @Suppress("DEPRECATION")
        private fun keyActionName(action: Int): String = when (action) {
            KeyEvent.ACTION_DOWN -> "ACTION_DOWN"
            KeyEvent.ACTION_UP -> "ACTION_UP"
            KeyEvent.ACTION_MULTIPLE -> "ACTION_MULTIPLE"
            else -> action.toString()
        }
    }
}
