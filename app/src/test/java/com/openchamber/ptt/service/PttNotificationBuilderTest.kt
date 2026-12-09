package com.openchamber.ptt.service

import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import com.openchamber.ptt.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PttNotificationBuilderTest {
    @Test
    fun `statusTextResForState maps every PttState to expected string resource`() {
        val mapped = PttState.entries.associateWith { PttNotificationBuilder.statusTextResForState(it) }
        assertEquals(R.string.ptt_status_disarmed, mapped[PttState.DISARMED])
        assertEquals(R.string.ptt_status_armed_idle, mapped[PttState.ARMED_IDLE])
        assertEquals(R.string.ptt_status_recording, mapped[PttState.RECORDING])
        assertEquals(R.string.ptt_status_transcribing, mapped[PttState.TRANSCRIBING_SEND])
        assertEquals(R.string.ptt_status_organizing_draft, mapped[PttState.TRANSCRIBING_STAGE])
        assertEquals(R.string.ptt_status_send_grace, mapped[PttState.SEND_GRACE])
        assertEquals(R.string.ptt_status_staged_draft, mapped[PttState.STAGED_DRAFT])
        assertEquals(R.string.ptt_status_staged_draft_speaking, mapped[PttState.STAGED_DRAFT_SPEAKING])
        assertEquals(R.string.ptt_status_waiting_agent, mapped[PttState.WAITING_AGENT])
        assertEquals(R.string.ptt_status_speaking_tts, mapped[PttState.SPEAKING_TTS])
        assertEquals(R.string.ptt_status_paused_tts, mapped[PttState.PAUSED_TTS])
        assertEquals(R.string.ptt_status_permission_blocked, mapped[PttState.PERMISSION_BLOCKED])
        assertEquals(R.string.ptt_status_error, mapped[PttState.ERROR])
        assertEquals(PttState.entries.size, mapped.values.toSet().size)
    }

    @Test
    fun `actionsForState builds actionable buttons across all 12 states and omits dead Talk actions`() {
        val disarmedActions = PttNotificationBuilder.actionsForState(PttState.DISARMED, isStandalonePlayback = false)
        assertEquals(listOf(PttForegroundService.ACTION_ARM), disarmedActions.map { it.action })
        assertEquals(listOf(PttNotificationBuilder.REQUEST_CODE_ARM), disarmedActions.map { it.requestCode })

        val armedIdleActions = PttNotificationBuilder.actionsForState(PttState.ARMED_IDLE, isStandalonePlayback = false)
        assertEquals(R.string.ptt_action_talk, armedIdleActions.first().labelRes)
        assertEquals(
            listOf(
                PttForegroundService.ACTION_TOGGLE_PTT,
                PttForegroundService.ACTION_DISARM,
            ),
            armedIdleActions.map { it.action },
        )

        val recordingActions = PttNotificationBuilder.actionsForState(PttState.RECORDING, isStandalonePlayback = false)
        assertEquals(
            listOf(
                PttForegroundService.ACTION_TOGGLE_PTT,
                PttForegroundService.ACTION_STAGE_CAPTURE,
                PttForegroundService.ACTION_DISCARD_CAPTURE,
            ),
            recordingActions.map { it.action },
        )

        for (busyState in listOf(
            PttState.TRANSCRIBING_SEND,
            PttState.TRANSCRIBING_STAGE,
            PttState.WAITING_AGENT,
        )) {
            val actions = PttNotificationBuilder.actionsForState(busyState, isStandalonePlayback = false)
            assertEquals(
                "Expected only ACTION_DISARM in $busyState",
                listOf(PttForegroundService.ACTION_DISARM),
                actions.map { it.action },
            )
            assertFalse(
                "Dead Talk action must not appear in $busyState",
                actions.any { it.action == PttForegroundService.ACTION_TOGGLE_PTT },
            )
        }

        val graceActions = PttNotificationBuilder.actionsForState(PttState.SEND_GRACE, isStandalonePlayback = false)
        assertEquals(
            listOf(
                PttForegroundService.ACTION_PULL_BACK_DRAFT,
                PttForegroundService.ACTION_DISCARD_CAPTURE,
            ),
            graceActions.map { it.action },
        )

        val stagedQuiet = PttNotificationBuilder.actionsForState(PttState.STAGED_DRAFT, isStandalonePlayback = false)
        assertEquals(R.string.ptt_action_append, stagedQuiet.first().labelRes)
        assertEquals(
            listOf(
                PttForegroundService.ACTION_TOGGLE_PTT,
                PttForegroundService.ACTION_COMMIT_DRAFT,
                PttForegroundService.ACTION_DISCARD_CAPTURE,
            ),
            stagedQuiet.map { it.action },
        )

        val stagedSpeaking = PttNotificationBuilder.actionsForState(PttState.STAGED_DRAFT_SPEAKING, isStandalonePlayback = false)
        assertEquals("Stop", stagedSpeaking.first().labelText)
        assertEquals(
            listOf(
                PttForegroundService.ACTION_TOGGLE_PTT,
                PttForegroundService.ACTION_COMMIT_DRAFT,
                PttForegroundService.ACTION_DISCARD_CAPTURE,
            ),
            stagedSpeaking.map { it.action },
        )

        val speakingNormal = PttNotificationBuilder.actionsForState(PttState.SPEAKING_TTS, isStandalonePlayback = false)
        assertEquals("Stop", speakingNormal.first().labelText)
        assertEquals(
            listOf(
                PttForegroundService.ACTION_TOGGLE_PTT,
                PttForegroundService.ACTION_DISARM,
            ),
            speakingNormal.map { it.action },
        )

        val speakingStandalone = PttNotificationBuilder.actionsForState(PttState.SPEAKING_TTS, isStandalonePlayback = true)
        assertEquals("Stop", speakingStandalone.first().labelText)
        assertEquals(listOf(PttForegroundService.ACTION_TOGGLE_PTT), speakingStandalone.map { it.action })
        assertFalse(speakingStandalone.any { it.action == PttForegroundService.ACTION_DISARM })

        val pausedNormal = PttNotificationBuilder.actionsForState(PttState.PAUSED_TTS, isStandalonePlayback = false)
        assertEquals(
            listOf(
                PttForegroundService.ACTION_RESUME_PLAYBACK,
                PttForegroundService.ACTION_STOP_PLAYBACK,
                PttForegroundService.ACTION_DISARM,
            ),
            pausedNormal.map { it.action },
        )

        val pausedStandalone = PttNotificationBuilder.actionsForState(PttState.PAUSED_TTS, isStandalonePlayback = true)
        assertEquals(
            listOf(
                PttForegroundService.ACTION_RESUME_PLAYBACK,
                PttForegroundService.ACTION_STOP_PLAYBACK,
            ),
            pausedStandalone.map { it.action },
        )
        assertFalse(pausedStandalone.any { it.action == PttForegroundService.ACTION_DISARM })

        for (recoverableState in listOf(PttState.PERMISSION_BLOCKED, PttState.ERROR)) {
            val actions = PttNotificationBuilder.actionsForState(recoverableState, isStandalonePlayback = false)
            assertEquals(
                "Expected Arm and Disarm recovery actions in $recoverableState",
                listOf(
                    PttForegroundService.ACTION_ARM,
                    PttForegroundService.ACTION_DISARM,
                ),
                actions.map { it.action },
            )
            assertFalse(
                "Dead Talk action must not appear in $recoverableState",
                actions.any { it.action == PttForegroundService.ACTION_TOGGLE_PTT },
            )
        }
    }

    @Test
    fun `every notification action across all 13 PttStates produces a real PttStateMachine transition`() {
        assertEquals(13, PttState.entries.size)

        val cases: List<Pair<PttState, Boolean>> = PttState.entries.map { it to false } +
            listOf(
                PttState.SPEAKING_TTS to true,
                PttState.PAUSED_TTS to true,
            )

        for ((state, isStandalonePlayback) in cases) {
            val actions = PttNotificationBuilder.actionsForState(state, isStandalonePlayback = isStandalonePlayback)
            assertTrue("Expected at least one action in $state (standalone=$isStandalonePlayback)", actions.isNotEmpty())
            assertTrue("Android notification supports at most 3 actions in $state", actions.size <= 3)
            assertEquals(
                "Duplicate action intents in $state",
                actions.size,
                actions.map { it.action }.toSet().size,
            )
            assertEquals(
                "Duplicate PendingIntent requestCodes in $state",
                actions.size,
                actions.map { it.requestCode }.toSet().size,
            )

            for (spec in actions) {
                assertTrue(
                    "Action ${spec.action} in $state must have a non-blank label or string resource",
                    spec.labelRes != null || !spec.labelText.isNullOrBlank(),
                )
                val sm = createStateMachineIn(state, isStandalonePlayback)
                assertEquals(state, sm.currentState)
                assertEquals(isStandalonePlayback, sm.isStandalonePlayback)

                val transition = sm.dispatch(notificationActionToEvent(spec.action))
                assertTrue(
                    "Dead notification button ${spec.action} did not transition $state (standalone=$isStandalonePlayback)",
                    transition.changed,
                )
                if ((state == PttState.SPEAKING_TTS || state == PttState.PAUSED_TTS) &&
                    isStandalonePlayback &&
                    spec.action != PttForegroundService.ACTION_RESUME_PLAYBACK
                ) {
                    assertEquals(PttState.DISARMED, transition.current)
                    assertTrue(transition.effects.contains(PttEffect.StopStandaloneForeground))
                }
            }
        }
    }

    @Test
    fun `recordingMirrorSpec enforces Garmin Connect mirroring invariants and avoids ID collisions`() {
        val spec = PttNotificationBuilder.recordingMirrorSpec()
        assertEquals(PttNotificationBuilder.RECORDING_MIRROR_CHANNEL_ID, spec.channelId)
        assertEquals("openchamber_ptt_recording_mirror_v1", spec.channelId)
        assertNotEquals(PttNotificationBuilder.NOTIFICATION_CHANNEL_ID, spec.channelId)
        assertNotEquals(PttNotificationBuilder.ALERT_NOTIFICATION_CHANNEL_ID, spec.channelId)

        assertEquals(PttNotificationBuilder.RECORDING_MIRROR_NOTIFICATION_ID, spec.notificationId)
        assertEquals(1004, spec.notificationId)
        assertNotEquals(PttNotificationBuilder.NOTIFICATION_ID, spec.notificationId)
        assertNotEquals(PttNotificationBuilder.ALERT_NOTIFICATION_ID, spec.notificationId)

        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, spec.channelImportance)
        assertFalse(spec.ongoing)
        assertFalse(spec.localOnly)
        assertEquals(NotificationCompat.VISIBILITY_PUBLIC, spec.visibility)
        assertEquals(PttNotificationBuilder.RECORDING_MIRROR_GROUP, spec.groupKey)
        assertEquals("openchamber_ptt_recording_mirror", spec.groupKey)
        assertTrue(spec.soundNull)
        assertFalse(spec.vibrationEnabled)
        assertEquals(R.drawable.ic_stop, spec.actionIconRes)
        assertEquals(R.string.ptt_action_stop_recording, spec.actionTitleRes)
        assertEquals(RecordingNotificationActionReceiver.ACTION_STOP_RECORDING_MIRROR, spec.actionIntentAction)
        assertEquals(PttNotificationBuilder.REQUEST_CODE_STOP_RECORDING_MIRROR, spec.requestCode)
        assertEquals(2008, spec.requestCode)

        val serviceRequestCodes = setOf(
            PttNotificationBuilder.REQUEST_CODE_ARM,
            PttNotificationBuilder.REQUEST_CODE_DISARM,
            PttNotificationBuilder.REQUEST_CODE_TOGGLE,
            PttNotificationBuilder.REQUEST_CODE_STAGE,
            PttNotificationBuilder.REQUEST_CODE_DISCARD,
            PttNotificationBuilder.REQUEST_CODE_COMMIT_DRAFT,
            PttNotificationBuilder.REQUEST_CODE_PULL_BACK,
        )
        assertFalse(spec.requestCode in serviceRequestCodes)
    }

    private fun createStateMachineIn(
        state: PttState,
        isStandalonePlayback: Boolean,
    ): PttStateMachine {
        val sm = PttStateMachine()
        when (state) {
            PttState.DISARMED -> Unit
            PttState.ARMED_IDLE -> sm.dispatch(PttEvent.Arm())
            PttState.RECORDING -> {
                sm.dispatch(PttEvent.Arm())
                sm.dispatch(PttEvent.SingleTap)
            }
            PttState.TRANSCRIBING_SEND -> {
                sm.dispatch(PttEvent.Arm())
                sm.dispatch(PttEvent.SingleTap)
                sm.dispatch(PttEvent.SingleTap)
            }
            PttState.TRANSCRIBING_STAGE -> {
                sm.dispatch(PttEvent.Arm())
                sm.dispatch(PttEvent.SingleTap)
                sm.dispatch(PttEvent.DoubleTap)
            }
            PttState.SEND_GRACE -> {
                sm.dispatch(PttEvent.Arm())
                sm.dispatch(PttEvent.SingleTap)
                sm.dispatch(PttEvent.SingleTap)
                sm.dispatch(PttEvent.TranscriptReady("run tests"))
            }
            PttState.STAGED_DRAFT -> sm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
            PttState.STAGED_DRAFT_SPEAKING -> {
                sm.dispatch(PttEvent.Arm())
                sm.dispatch(PttEvent.SingleTap)
                sm.dispatch(PttEvent.DoubleTap)
                sm.dispatch(PttEvent.TranscriptReady("organized draft"))
                sm.dispatch(PttEvent.DraftPreviewReady)
            }
            PttState.WAITING_AGENT -> {
                sm.dispatch(PttEvent.Arm())
                sm.dispatch(PttEvent.SingleTap)
                sm.dispatch(PttEvent.SendCaptureImmediately)
                sm.dispatch(PttEvent.TranscriptReady("run build"))
            }
            PttState.SPEAKING_TTS -> {
                if (isStandalonePlayback) {
                    sm.dispatch(PttEvent.PlayLastReply)
                } else {
                    sm.dispatch(PttEvent.Arm())
                    sm.dispatch(PttEvent.PlayLastReply)
                }
            }
            PttState.PAUSED_TTS -> {
                if (isStandalonePlayback) {
                    sm.dispatch(PttEvent.PlayLastReply)
                } else {
                    sm.dispatch(PttEvent.Arm())
                    sm.dispatch(PttEvent.PlayLastReply)
                }
                sm.dispatch(PttEvent.PausePlayback(byTransientFocusLoss = false))
            }
            PttState.PERMISSION_BLOCKED -> {
                sm.dispatch(PttEvent.Arm())
                sm.dispatch(PttEvent.PermissionAsked("bash"))
            }
            PttState.ERROR -> {
                sm.dispatch(PttEvent.Arm())
                sm.dispatch(PttEvent.Error("network failed"))
            }
        }
        return sm
    }

    private fun notificationActionToEvent(action: String): PttEvent = when (action) {
        PttForegroundService.ACTION_ARM -> PttEvent.Arm()
        PttForegroundService.ACTION_DISARM -> PttEvent.Disarm
        PttForegroundService.ACTION_TOGGLE_PTT -> PttEvent.SingleTap
        PttForegroundService.ACTION_STAGE_CAPTURE -> PttEvent.StageCapture
        PttForegroundService.ACTION_DISCARD_CAPTURE -> PttEvent.DiscardCapture
        PttForegroundService.ACTION_COMMIT_DRAFT -> PttEvent.CommitDraft
        PttForegroundService.ACTION_PULL_BACK_DRAFT -> PttEvent.PullBackToDraft
        PttForegroundService.ACTION_RESUME_PLAYBACK -> PttEvent.ResumePlayback
        PttForegroundService.ACTION_STOP_PLAYBACK -> PttEvent.StopPlayback
        else -> error("Unmapped notification action: $action")
    }
}
