package com.openchamber.ptt.service

import android.content.pm.ServiceInfo
import android.os.Build
import android.support.v4.media.session.PlaybackStateCompat
import com.openchamber.ptt.audio.ScoDropEvent
import com.openchamber.ptt.audio.ScoDropSource
import com.openchamber.ptt.audio.TelecomHangupAction
import com.openchamber.ptt.audio.VolumeKeyEpisode
import com.openchamber.ptt.storage.PinnedSession
import com.openchamber.ptt.tts.VoiceRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PttForegroundServiceHelpersTest {
    @Test
    fun `audio capture constants match 16kHz mono PCM16LE 200ms chunks and 5m safety cap`() {
        assertEquals(16_000, PttForegroundService.SAMPLE_RATE_HZ)
        assertEquals(200, PttForegroundService.CHUNK_DURATION_MS)
        assertEquals(6_400, PttForegroundService.CHUNK_SIZE_BYTES)
        assertEquals(300_000L, PttForegroundService.MAX_UTTERANCE_MS)
        assertEquals(285_000L, PttForegroundService.MAX_UTTERANCE_WARNING_MS)
        assertEquals(2_500L, PttForegroundService.SEND_GRACE_MS)
        assertEquals(150L, PttForegroundService.BARGE_IN_COOLDOWN_MS)
    }

    @Test
    fun `formatPermissionAlertSpeech builds expected prompt`() {
        assertEquals(
            "Tool permission needed on screen for bash",
            PttForegroundService.formatPermissionAlertSpeech("bash"),
        )
        assertEquals(
            "Tool permission needed on screen for unknown",
            PttForegroundService.formatPermissionAlertSpeech("   "),
        )
    }

    @Test
    fun `previewSampleTextForRole returns concise role-appropriate phrases`() {
        assertEquals(
            "Build succeeded cleanly. Ready for your next prompt.",
            PttForegroundService.previewSampleTextForRole(VoiceRole.AGENT),
        )
        assertEquals(
            "Switched to Spoken mode and Balanced detail.",
            PttForegroundService.previewSampleTextForRole(VoiceRole.OPERATOR),
        )
        assertEquals(
            "Summarizing.",
            PttForegroundService.previewSampleTextForRole(VoiceRole.CUE),
        )
    }

    @Test
    fun `remainingBargeInCooldownMs enforces 150ms window after TTS stop`() {
        assertEquals(0L, PttForegroundService.remainingBargeInCooldownMs(0L, 1_000L))
        assertEquals(150L, PttForegroundService.remainingBargeInCooldownMs(1_000L, 1_000L))
        assertEquals(75L, PttForegroundService.remainingBargeInCooldownMs(1_000L, 1_075L))
        assertEquals(0L, PttForegroundService.remainingBargeInCooldownMs(1_000L, 1_150L))
        assertEquals(0L, PttForegroundService.remainingBargeInCooldownMs(1_000L, 2_000L))
    }

    @Test
    fun `formatVoicePrompt prepends short voice tag and exposes 4s permission delay`() {
        assertEquals(4_000L, PttForegroundService.PERMISSION_ALERT_DELAY_MS)
        assertEquals("[voice]", PttForegroundService.VOICE_PROMPT_PREFIX)
        assertEquals(
            "[voice]\ncheck git status",
            PttForegroundService.formatVoicePrompt("  check git status  "),
        )
        assertEquals("", PttForegroundService.formatVoicePrompt("   "))
    }

    @Test
    fun `formatSpeechSessionLabel prefers title and falls back to directory basename`() {
        assertEquals(
            "Payments refactor",
            PttForegroundService.formatSpeechSessionLabel(
                PinnedSession(
                    sessionId = "s1",
                    directory = "/home/user/payments",
                    title = "  Payments refactor  ",
                ),
            ),
        )
        assertEquals(
            "openchamber-ptt-android",
            PttForegroundService.formatSpeechSessionLabel(
                PinnedSession(
                    sessionId = "s2",
                    directory = "/home/dev/Projects/openchamber-ptt-android/",
                    title = "   ",
                ),
            ),
        )
        assertNull(
            PttForegroundService.formatSpeechSessionLabel(
                PinnedSession(sessionId = "s3", directory = "  ", title = ""),
            ),
        )
    }

    @Test
    fun `shouldCancelTurnOnIdleReturn cancels abandoned turns for both ARMED_IDLE and STAGED_DRAFT`() {
        val armToStaged = PttTransition(
            previous = PttState.PERMISSION_BLOCKED,
            current = PttState.STAGED_DRAFT,
            event = PttEvent.Arm(hasPersistedDraft = true),
            effects = emptyList(),
        )
        val bargeInToStaged = PttTransition(
            previous = PttState.SPEAKING_TTS,
            current = PttState.STAGED_DRAFT,
            event = PttEvent.SingleTap,
            effects = emptyList(),
        )
        val armToIdle = PttTransition(
            previous = PttState.PERMISSION_BLOCKED,
            current = PttState.ARMED_IDLE,
            event = PttEvent.Arm(hasPersistedDraft = false),
            effects = emptyList(),
        )
        val normalPullBack = PttTransition(
            previous = PttState.SEND_GRACE,
            current = PttState.STAGED_DRAFT,
            event = PttEvent.SingleTap,
            effects = emptyList(),
        )

        assertTrue(PttForegroundService.shouldCancelTurnOnIdleReturn(armToStaged))
        assertTrue(PttForegroundService.shouldCancelTurnOnIdleReturn(bargeInToStaged))
        assertTrue(PttForegroundService.shouldCancelTurnOnIdleReturn(armToIdle))
        assertFalse(PttForegroundService.shouldCancelTurnOnIdleReturn(normalPullBack))
    }

    @Test
    fun `shouldCheckAutoSpeakAfterIdleReturn suppresses DISARMED Arm and SingleTap barge-in but allows other idle returns`() {
        val armFromDisarmed = PttTransition(
            previous = PttState.DISARMED,
            current = PttState.ARMED_IDLE,
            event = PttEvent.Arm(hasPersistedDraft = false),
            effects = emptyList(),
        )
        val bargeInToIdle = PttTransition(
            previous = PttState.SPEAKING_TTS,
            current = PttState.ARMED_IDLE,
            event = PttEvent.SingleTap,
            effects = emptyList(),
        )
        val bargeInToDraft = PttTransition(
            previous = PttState.SPEAKING_TTS,
            current = PttState.STAGED_DRAFT,
            event = PttEvent.SingleTap,
            effects = emptyList(),
        )
        val ttsDoneToIdle = PttTransition(
            previous = PttState.SPEAKING_TTS,
            current = PttState.ARMED_IDLE,
            event = PttEvent.TtsFinished,
            effects = emptyList(),
        )
        val discardToDraft = PttTransition(
            previous = PttState.RECORDING,
            current = PttState.STAGED_DRAFT,
            event = PttEvent.DiscardCapture,
            effects = emptyList(),
        )
        val transportInterruptedToIdle = PttTransition(
            previous = PttState.SPEAKING_TTS,
            current = PttState.ARMED_IDLE,
            event = PttEvent.PlaybackInterruptedByTransport,
            effects = emptyList(),
        )
        val transportInterruptedToDraft = PttTransition(
            previous = PttState.STAGED_DRAFT_SPEAKING,
            current = PttState.STAGED_DRAFT,
            event = PttEvent.PlaybackInterruptedByTransport,
            effects = emptyList(),
        )
        val whileRecording = PttTransition(
            previous = PttState.ARMED_IDLE,
            current = PttState.RECORDING,
            event = PttEvent.SingleTap,
            effects = emptyList(),
        )

        assertFalse(PttForegroundService.shouldCheckAutoSpeakAfterIdleReturn(armFromDisarmed))
        assertFalse(PttForegroundService.shouldCheckAutoSpeakAfterIdleReturn(bargeInToIdle))
        assertFalse(PttForegroundService.shouldCheckAutoSpeakAfterIdleReturn(bargeInToDraft))
        assertFalse(PttForegroundService.shouldCheckAutoSpeakAfterIdleReturn(transportInterruptedToIdle))
        assertFalse(PttForegroundService.shouldCheckAutoSpeakAfterIdleReturn(transportInterruptedToDraft))
        assertTrue(PttForegroundService.shouldCheckAutoSpeakAfterIdleReturn(ttsDoneToIdle))
        assertTrue(PttForegroundService.shouldCheckAutoSpeakAfterIdleReturn(discardToDraft))
        assertFalse(PttForegroundService.shouldCheckAutoSpeakAfterIdleReturn(whileRecording))
    }

    @Test
    fun `resolveForegroundServiceType omits MICROPHONE in DISARMED or standalone TTS mode`() {
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            PttForegroundService.resolveForegroundServiceType(
                state = PttState.DISARMED,
                isStandalonePlayback = false,
                hasRecordAudioPermission = true,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            PttForegroundService.resolveForegroundServiceType(
                state = PttState.SPEAKING_TTS,
                isStandalonePlayback = true,
                hasRecordAudioPermission = true,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            PttForegroundService.resolveForegroundServiceType(
                state = PttState.RECORDING,
                isStandalonePlayback = false,
                hasRecordAudioPermission = true,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            PttForegroundService.resolveForegroundServiceType(
                state = PttState.ARMED_IDLE,
                isStandalonePlayback = false,
                hasRecordAudioPermission = false,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )
    }

    @Test
    fun `arm during standalone SPEAKING_TTS preserves isStandalonePlayback and MEDIA_PLAYBACK-only FGS type`() {
        val stateMachine = PttStateMachine()
        val started = stateMachine.dispatch(PttEvent.PlayLastReply)
        assertEquals(PttState.SPEAKING_TTS, started.current)
        assertTrue(started.isStandalonePlayback)
        assertTrue(stateMachine.isStandalonePlayback)

        val armAttempt = stateMachine.dispatch(PttEvent.Arm(hasPersistedDraft = false))
        assertEquals(PttState.SPEAKING_TTS, armAttempt.current)
        assertFalse(armAttempt.changed)
        assertTrue(armAttempt.isStandalonePlayback)
        assertTrue(stateMachine.isStandalonePlayback)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            PttForegroundService.resolveForegroundServiceType(
                state = stateMachine.currentState,
                isStandalonePlayback = stateMachine.isStandalonePlayback,
                hasRecordAudioPermission = true,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )

        val stopped = stateMachine.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.DISARMED, stopped.current)
        assertFalse(stopped.isStandalonePlayback)
        assertFalse(stateMachine.isStandalonePlayback)
        assertTrue(PttEffect.StopStandaloneForeground in stopped.effects)
    }

    @Test
    fun `resolveScoDropAction maps active SCO drops cleanly by state, BT availability, and interruption`() {
        val btButtonDrop = ScoDropEvent(
            source = ScoDropSource.COMMUNICATION_DEVICE,
            btScoStillAvailable = true,
            interruptedByFocusOrCall = false,
        )
        val btDisconnected = ScoDropEvent(
            source = ScoDropSource.SCO_AUDIO_BROADCAST,
            btScoStillAvailable = false,
            interruptedByFocusOrCall = false,
        )
        val focusInterrupted = ScoDropEvent(
            source = ScoDropSource.COMMUNICATION_DEVICE,
            btScoStillAvailable = true,
            interruptedByFocusOrCall = true,
        )

        assertEquals(
            PttForegroundService.ScoDropAction.TRIGGER_STOP_SEND,
            PttForegroundService.resolveScoDropAction(PttState.RECORDING, btButtonDrop),
        )
        assertEquals(
            PttForegroundService.ScoDropAction.RELEASE_ONLY,
            PttForegroundService.resolveScoDropAction(PttState.SPEAKING_TTS, btButtonDrop),
        )
        assertEquals(
            PttForegroundService.ScoDropAction.RELEASE_ONLY,
            PttForegroundService.resolveScoDropAction(PttState.STAGED_DRAFT_SPEAKING, btButtonDrop),
        )
        assertEquals(
            PttForegroundService.ScoDropAction.RELEASE_ONLY,
            PttForegroundService.resolveScoDropAction(PttState.SEND_GRACE, btButtonDrop),
        )
        assertEquals(
            PttForegroundService.ScoDropAction.RELEASE_ONLY,
            PttForegroundService.resolveScoDropAction(PttState.RECORDING, btDisconnected),
        )
        assertEquals(
            PttForegroundService.ScoDropAction.RELEASE_ONLY,
            PttForegroundService.resolveScoDropAction(PttState.RECORDING, focusInterrupted),
        )
        assertEquals(
            PttForegroundService.ScoDropAction.IGNORE,
            PttForegroundService.resolveScoDropAction(PttState.ARMED_IDLE, focusInterrupted),
        )
    }

    @Test
    fun `eventForTelecomHangupAction maps QUICK_SEND, SEND_IMMEDIATELY, and STAGE_DRAFT cleanly`() {
        assertEquals(
            PttEvent.SingleTap,
            PttForegroundService.eventForTelecomHangupAction(TelecomHangupAction.QUICK_SEND),
        )
        assertEquals(
            PttEvent.SendCaptureImmediately,
            PttForegroundService.eventForTelecomHangupAction(TelecomHangupAction.SEND_IMMEDIATELY),
        )
        assertEquals(
            PttEvent.StageCapture,
            PttForegroundService.eventForTelecomHangupAction(TelecomHangupAction.STAGE_DRAFT),
        )
    }

    @Test
    fun `volumeEpisodeForState and resolveMediaSessionPlaybackState enforce screen-off draft routing`() {
        assertEquals(VolumeKeyEpisode.RECORDING, PttForegroundService.volumeEpisodeForState(PttState.RECORDING))
        assertEquals(VolumeKeyEpisode.DRAFT, PttForegroundService.volumeEpisodeForState(PttState.STAGED_DRAFT))
        assertEquals(VolumeKeyEpisode.DRAFT, PttForegroundService.volumeEpisodeForState(PttState.STAGED_DRAFT_SPEAKING))
        assertEquals(VolumeKeyEpisode.NONE, PttForegroundService.volumeEpisodeForState(PttState.ARMED_IDLE))

        assertEquals(
            PlaybackStateCompat.STATE_PAUSED,
            PttForegroundService.resolveMediaSessionPlaybackState(
                pttState = PttState.STAGED_DRAFT,
                isScreenOff = false,
                draftVolumeEnabled = true,
            ),
        )
        assertEquals(
            PlaybackStateCompat.STATE_PAUSED,
            PttForegroundService.resolveMediaSessionPlaybackState(
                pttState = PttState.STAGED_DRAFT,
                isScreenOff = true,
                draftVolumeEnabled = false,
            ),
        )
        assertEquals(
            PlaybackStateCompat.STATE_PLAYING,
            PttForegroundService.resolveMediaSessionPlaybackState(
                pttState = PttState.STAGED_DRAFT,
                isScreenOff = true,
                draftVolumeEnabled = true,
            ),
        )
        assertEquals(
            PlaybackStateCompat.STATE_PAUSED,
            PttForegroundService.resolveMediaSessionPlaybackState(
                pttState = PttState.PAUSED_TTS,
                isScreenOff = true,
                draftVolumeEnabled = true,
            ),
        )
    }

    @Test
    fun `standalone PAUSED_TTS preserves MEDIA_PLAYBACK-only FGS type and StopPlayback suppresses auto-speak`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.PlayLastReply)
        val paused = sm.dispatch(PttEvent.PausePlayback(byTransientFocusLoss = false))
        assertEquals(PttState.PAUSED_TTS, paused.current)
        assertTrue(paused.isStandalonePlayback)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            PttForegroundService.resolveForegroundServiceType(
                state = sm.currentState,
                isStandalonePlayback = sm.isStandalonePlayback,
                hasRecordAudioPermission = true,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )

        val stopTransition = PttTransition(
            previous = PttState.PAUSED_TTS,
            current = PttState.ARMED_IDLE,
            event = PttEvent.StopPlayback,
            effects = emptyList(),
        )
        assertTrue(PttForegroundService.shouldCancelTurnOnIdleReturn(stopTransition))
        assertFalse(PttForegroundService.shouldCheckAutoSpeakAfterIdleReturn(stopTransition))
    }
}
