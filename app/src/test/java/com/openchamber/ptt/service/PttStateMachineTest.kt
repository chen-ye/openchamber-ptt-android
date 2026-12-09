package com.openchamber.ptt.service

import com.openchamber.ptt.audio.CueEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PttStateMachineTest {
    @Test
    fun `arm and disarm transitions update state and emit expected earcons and lock release`() {
        val sm = PttStateMachine()
        assertEquals(PttState.DISARMED, sm.currentState)

        // SingleTap is ignored while disarmed
        val ignoredTap = sm.dispatch(PttEvent.SingleTap)
        assertFalse(ignoredTap.changed)
        assertEquals(PttState.DISARMED, sm.currentState)

        // Arm from DISARMED -> ARMED_IDLE
        val armResult = sm.dispatch(PttEvent.Arm())
        assertTrue(armResult.changed)
        assertEquals(PttState.ARMED_IDLE, armResult.current)
        assertEquals(listOf(PttEffect.PlayCue(CueEvent.ARMED)), armResult.effects)

        // Repeated Arm is a no-op
        val reArmResult = sm.dispatch(PttEvent.Arm())
        assertFalse(reArmResult.changed)
        assertTrue(reArmResult.effects.isEmpty())

        // Disarm from ARMED_IDLE -> DISARMED
        val disarmResult = sm.dispatch(PttEvent.Disarm)
        assertTrue(disarmResult.changed)
        assertEquals(PttState.DISARMED, disarmResult.current)
        assertEquals(
            listOf(
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.DISARMED),
            ),
            disarmResult.effects,
        )
    }

    @Test
    fun `arm with persisted draft restores STAGED_DRAFT with ARMED_WITH_DRAFT and disarm preserves it`() {
        val sm = PttStateMachine()
        val armed = sm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        assertEquals(PttState.STAGED_DRAFT, armed.current)
        assertEquals(listOf(PttEffect.PlayCue(CueEvent.ARMED_WITH_DRAFT)), armed.effects)

        val disarmed = sm.dispatch(PttEvent.Disarm)
        assertEquals(PttState.DISARMED, disarmed.current)
        assertFalse(disarmed.effects.contains(PttEffect.ClearDraft))
    }

    @Test
    fun `quick turn goes through RECORDING, TRANSCRIBING_SEND, SEND_GRACE, WAITING_AGENT, and SPEAKING_TTS`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())

        // 1st tap: ARMED_IDLE -> RECORDING
        val startRec = sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.RECORDING, startRec.current)
        assertEquals(
            listOf(
                PttEffect.AcquireCaptureAudio,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.REC_START),
                PttEffect.StartRecording,
            ),
            startRec.effects,
        )

        // 2nd single tap: RECORDING -> TRANSCRIBING_SEND (releases capture audio immediately and emits QUICK_STOP_ACK)
        val stopRec = sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.TRANSCRIBING_SEND, stopRec.current)
        assertEquals(
            listOf(
                PttEffect.StopRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.PlayCue(CueEvent.QUICK_STOP_ACK),
            ),
            stopRec.effects,
        )

        // TranscriptReady -> SEND_GRACE (2.5s window)
        val transcript = sm.dispatch(PttEvent.TranscriptReady("run unit tests"))
        assertEquals(PttState.SEND_GRACE, transcript.current)
        assertEquals(
            listOf(
                PttEffect.PlayCue(CueEvent.SEND_GRACE),
                PttEffect.StartSendGraceTimer,
            ),
            transcript.effects,
        )

        // GraceTimerExpired -> WAITING_AGENT
        val committed = sm.dispatch(PttEvent.GraceTimerExpired)
        assertEquals(PttState.WAITING_AGENT, committed.current)
        assertEquals(
            listOf(
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.PROMPT_SENT),
                PttEffect.DispatchPrompt(fromStagedDraft = false),
            ),
            committed.effects,
        )

        // AgentCompleted -> SPEAKING_TTS with AcquirePlaybackFocus, WakeLock, and TURN_COMPLETE cue
        val completed = sm.dispatch(PttEvent.AgentCompleted(hasTts = true))
        assertEquals(PttState.SPEAKING_TTS, completed.current)
        assertEquals(
            listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.TURN_COMPLETE),
            ),
            completed.effects,
        )

        // TtsFinished -> ARMED_IDLE
        val finished = sm.dispatch(PttEvent.TtsFinished)
        assertEquals(PttState.ARMED_IDLE, finished.current)
        assertEquals(
            listOf(
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
            ),
            finished.effects,
        )
    }

    @Test
    fun `re-tap or undo during SEND_GRACE pulls turn into quiet STAGED_DRAFT`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.TranscriptReady("refactor cache"))
        assertEquals(PttState.SEND_GRACE, sm.currentState)

        val undo = sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.STAGED_DRAFT, undo.current)
        assertEquals(
            listOf(
                PttEffect.CancelSendGraceTimer,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.UNDO_TO_DRAFT),
            ),
            undo.effects,
        )
    }

    @Test
    fun `double tap while recording stages, organizes, speaks preview, and supports append and commit`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.RECORDING, sm.currentState)

        // DoubleTap stops, releases capture audio immediately, and stages
        val stage = sm.dispatch(PttEvent.DoubleTap)
        assertEquals(PttState.TRANSCRIBING_STAGE, stage.current)
        assertEquals(
            listOf(
                PttEffect.StopRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.PlayCue(CueEvent.STAGE_ORGANIZING),
            ),
            stage.effects,
        )

        // TranscriptReady triggers OrganizeAndSpeakDraft
        val ready = sm.dispatch(PttEvent.TranscriptReady("add sqlite cache and keep tests"))
        assertEquals(PttState.TRANSCRIBING_STAGE, ready.current)
        assertEquals(listOf(PttEffect.OrganizeAndSpeakDraft("add sqlite cache and keep tests")), ready.effects)

        // DraftPreviewReady moves to STAGED_DRAFT_SPEAKING
        val preview = sm.dispatch(PttEvent.DraftPreviewReady)
        assertEquals(PttState.STAGED_DRAFT_SPEAKING, preview.current)
        assertEquals(
            listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
            ),
            preview.effects,
        )

        // SingleTap interrupts preview into quiet STAGED_DRAFT
        val interruptPreview = sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.STAGED_DRAFT, interruptPreview.current)
        assertEquals(
            listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
            ),
            interruptPreview.effects,
        )

        // SingleTap in quiet STAGED_DRAFT starts appending a new burst
        val append = sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.RECORDING, append.current)

        // Discarding the appended burst preserves the prior draft by returning to STAGED_DRAFT
        val discardBurst = sm.dispatch(PttEvent.TripleTap)
        assertEquals(PttState.STAGED_DRAFT, discardBurst.current)
        assertFalse(discardBurst.effects.contains(PttEffect.ClearDraft))
        assertTrue(discardBurst.effects.contains(PttEffect.DiscardRecording))
        assertTrue(discardBurst.effects.contains(PttEffect.ReleaseCaptureAudio))

        // DoubleTap in STAGED_DRAFT commits & sends
        val commit = sm.dispatch(PttEvent.DoubleTap)
        assertEquals(PttState.WAITING_AGENT, commit.current)
        assertTrue(commit.effects.contains(PttEffect.DispatchPrompt(fromStagedDraft = true)))
        assertTrue(commit.effects.contains(PttEffect.PlayCue(CueEvent.PROMPT_SENT)))
    }

    @Test
    fun `double tap during STAGED_DRAFT_SPEAKING commits immediately`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.DoubleTap)
        sm.dispatch(PttEvent.TranscriptReady("organized prompt"))
        sm.dispatch(PttEvent.DraftPreviewReady)
        assertEquals(PttState.STAGED_DRAFT_SPEAKING, sm.currentState)

        val commitEarly = sm.dispatch(PttEvent.DoubleTap)
        assertEquals(PttState.WAITING_AGENT, commitEarly.current)
        assertEquals(
            listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.PROMPT_SENT),
                PttEffect.DispatchPrompt(fromStagedDraft = true),
            ),
            commitEarly.effects,
        )
    }

    @Test
    fun `blank transcript returns from TRANSCRIBING to ARMED_IDLE or STAGED_DRAFT with EMPTY_SPEECH cue`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.TRANSCRIBING_SEND, sm.currentState)

        val blank = sm.dispatch(PttEvent.TranscriptReady("   "))
        assertEquals(PttState.ARMED_IDLE, blank.current)
        assertEquals(
            listOf(
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.EMPTY_SPEECH),
            ),
            blank.effects,
        )

        // Blank transcript while appending to existing draft preserves STAGED_DRAFT
        sm.dispatch(PttEvent.SyncDraftPresence(hasPersistedDraft = true))
        assertEquals(PttState.STAGED_DRAFT, sm.currentState)
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.DoubleTap)
        val blankAppend = sm.dispatch(PttEvent.TranscriptReady(""))
        assertEquals(PttState.STAGED_DRAFT, blankAppend.current)
        assertEquals(
            listOf(
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.EMPTY_SPEECH),
            ),
            blankAppend.effects,
        )
    }

    @Test
    fun `single tap during SPEAKING_TTS triggers barge-in to ARMED_IDLE`() {
        val sm = PttStateMachine(initialState = PttState.SPEAKING_TTS)

        val bargeIn = sm.dispatch(PttEvent.SingleTap)
        assertTrue(bargeIn.changed)
        assertEquals(PttState.ARMED_IDLE, bargeIn.current)
        assertEquals(
            listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
            ),
            bargeIn.effects,
        )

        val staleTts = sm.dispatch(PttEvent.TtsFinished)
        assertFalse(staleTts.changed)
        assertEquals(PttState.ARMED_IDLE, staleTts.current)

        val nextRecord = sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.RECORDING, nextRecord.current)
    }

    @Test
    fun `PERMISSION_BLOCKED pauses turn and recovers via AgentCompleted, Arm, or Disarm`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.TranscriptReady("edit config"))
        sm.dispatch(PttEvent.GraceTimerExpired)
        assertEquals(PttState.WAITING_AGENT, sm.currentState)

        val blocked = sm.dispatch(PttEvent.PermissionAsked("Allow bash execution?"))
        assertEquals(PttState.PERMISSION_BLOCKED, blocked.current)
        assertEquals("Allow bash execution?", sm.permissionPrompt.value)
        assertEquals(
            listOf(
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.PERMISSION_NEEDED),
            ),
            blocked.effects,
        )

        val ignoredTap = sm.dispatch(PttEvent.SingleTap)
        assertFalse(ignoredTap.changed)
        assertEquals(PttState.PERMISSION_BLOCKED, sm.currentState)

        val resumed = sm.dispatch(PttEvent.AgentCompleted(hasTts = true))
        assertEquals(PttState.SPEAKING_TTS, resumed.current)
        assertNull(sm.permissionPrompt.value)

        sm.dispatch(PttEvent.PermissionAsked("Allow write?"))
        assertEquals(PttState.PERMISSION_BLOCKED, sm.currentState)
        val reArmed = sm.dispatch(PttEvent.Arm())
        assertEquals(PttState.ARMED_IDLE, reArmed.current)
        assertNull(sm.permissionPrompt.value)
        assertEquals(listOf(PttEffect.PlayCue(CueEvent.ARMED)), reArmed.effects)

        sm.dispatch(PttEvent.PermissionAsked("Allow network?"))
        assertEquals(PttState.PERMISSION_BLOCKED, sm.currentState)
        val silentComplete = sm.dispatch(PttEvent.AgentCompleted(hasTts = false))
        assertEquals(PttState.ARMED_IDLE, silentComplete.current)
        assertTrue(silentComplete.effects.contains(PttEffect.PlayCue(CueEvent.TURN_COMPLETE_NO_TTS)))
        assertNull(sm.permissionPrompt.value)

        sm.dispatch(PttEvent.PermissionAsked("Allow delete?"))
        val disarmed = sm.dispatch(PttEvent.Disarm)
        assertEquals(PttState.DISARMED, disarmed.current)
        assertNull(sm.permissionPrompt.value)
    }

    @Test
    fun `error transitions emit AUTH_EXPIRED for 401 and ERROR otherwise`() {
        val sm = PttStateMachine()

        val disarmedError = sm.dispatch(PttEvent.Error("ignored"))
        assertEquals(PttState.DISARMED, disarmedError.current)

        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.RECORDING, sm.currentState)

        val recError = sm.dispatch(PttEvent.Error("AudioRecord failed"))
        assertEquals(PttState.ERROR, recError.current)
        assertEquals("AudioRecord failed", sm.lastError.value)
        assertTrue(recError.effects.contains(PttEffect.PlayCue(CueEvent.ERROR)))

        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.SingleTap)
        val authErr = sm.dispatch(PttEvent.Error("Unauthorized", isAuthExpired = true))
        assertEquals(PttState.ERROR, authErr.current)
        assertTrue(authErr.effects.contains(PttEffect.PlayCue(CueEvent.AUTH_EXPIRED)))
    }

    @Test
    fun `agent interrupted emits TURN_INTERRUPTED cue and returns to ARMED_IDLE`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.TranscriptReady("run build"))
        sm.dispatch(PttEvent.GraceTimerExpired)
        assertEquals(PttState.WAITING_AGENT, sm.currentState)

        val interrupted = sm.dispatch(PttEvent.AgentInterrupted)
        assertEquals(PttState.ARMED_IDLE, interrupted.current)
        assertEquals(
            listOf(
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.TURN_INTERRUPTED),
            ),
            interrupted.effects,
        )
    }

    @Test
    fun `PlayLastReply and idle DoubleTap read latest reply and return to prior state`() {
        val sm = PttStateMachine()
        val fromDisarmed = sm.dispatch(PttEvent.PlayLastReply)
        assertEquals(PttState.SPEAKING_TTS, fromDisarmed.current)
        assertTrue(fromDisarmed.isStandalonePlayback)
        assertTrue(sm.isStandalonePlayback)

        val finishedStandalone = sm.dispatch(PttEvent.TtsFinished)
        assertEquals(PttState.DISARMED, finishedStandalone.current)
        assertFalse(finishedStandalone.isStandalonePlayback)
        assertFalse(sm.isStandalonePlayback)
        assertEquals(
            listOf(
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.StopStandaloneForeground,
            ),
            finishedStandalone.effects,
        )

        sm.dispatch(PttEvent.Arm())
        val viaDoubleTap = sm.dispatch(PttEvent.DoubleTap)
        assertEquals(PttState.SPEAKING_TTS, viaDoubleTap.current)
        assertFalse(viaDoubleTap.isStandalonePlayback)
        assertFalse(sm.isStandalonePlayback)
        assertEquals(
            listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.ReadLastReply,
            ),
            viaDoubleTap.effects,
        )
        val stoppedArmed = sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.ARMED_IDLE, stoppedArmed.current)
        assertFalse(stoppedArmed.effects.contains(PttEffect.StopStandaloneForeground))
    }

    @Test
    fun `single tap stop during append burst routes to TRANSCRIBING_STAGE with STAGE_APPENDING cue`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        assertEquals(PttState.STAGED_DRAFT, sm.currentState)

        sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.RECORDING, sm.currentState)

        val stopAppend = sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.TRANSCRIBING_STAGE, stopAppend.current)
        assertEquals(
            listOf(
                PttEffect.StopRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.PlayCue(CueEvent.STAGE_APPENDING),
            ),
            stopAppend.effects,
        )

        val staged = sm.dispatch(PttEvent.TranscriptReady("and add regression tests"))
        assertEquals(
            listOf(PttEffect.OrganizeAndSpeakDraft("and add regression tests")),
            staged.effects,
        )
        assertEquals(PttState.STAGED_DRAFT_SPEAKING, sm.dispatch(PttEvent.DraftPreviewReady).current)

        val clearedWhileSpeaking = sm.dispatch(PttEvent.SyncDraftPresence(hasPersistedDraft = false))
        assertEquals(PttState.ARMED_IDLE, clearedWhileSpeaking.current)
        assertTrue(clearedWhileSpeaking.effects.contains(PttEffect.StopTts))
        assertTrue(clearedWhileSpeaking.effects.contains(PttEffect.ReleasePlaybackFocus))
    }

    @Test
    fun `silent AgentCompleted and AgentInterrupted preserve STAGED_DRAFT when a draft exists`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.TranscriptReady("quick question"))
        assertEquals(PttState.SEND_GRACE, sm.currentState)
        sm.dispatch(PttEvent.SyncDraftPresence(hasPersistedDraft = true))
        sm.dispatch(PttEvent.GraceTimerExpired)
        assertEquals(PttState.WAITING_AGENT, sm.currentState)

        sm.dispatch(PttEvent.PermissionAsked("Allow read?"))
        assertEquals(PttState.PERMISSION_BLOCKED, sm.currentState)

        val silentDone = sm.dispatch(PttEvent.AgentCompleted(hasTts = false))
        assertEquals(PttState.STAGED_DRAFT, silentDone.current)
        assertTrue(silentDone.effects.contains(PttEffect.PlayCue(CueEvent.TURN_COMPLETE_NO_TTS)))

        sm.dispatch(PttEvent.SingleTap) // Append -> RECORDING
        sm.dispatch(PttEvent.TripleTap) // Discard append -> STAGED_DRAFT
        assertEquals(PttState.STAGED_DRAFT, sm.currentState)

        val playInDraft = sm.dispatch(PttEvent.PlayLastReply)
        assertEquals(PttState.SPEAKING_TTS, playInDraft.current)
        assertEquals(
            listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.ReadLastReply,
            ),
            playInDraft.effects,
        )
        assertEquals(PttState.STAGED_DRAFT, sm.dispatch(PttEvent.TtsFinished).current)

        // AgentInterrupted with active draft returns to STAGED_DRAFT
        sm.dispatch(PttEvent.CommitDraft)
        sm.dispatch(PttEvent.SyncDraftPresence(hasPersistedDraft = true))
        assertEquals(PttState.STAGED_DRAFT, sm.dispatch(PttEvent.AgentInterrupted).current)
    }

    @Test
    fun `PlayQueuedReply speaks only from ARMED_IDLE or STAGED_DRAFT and is ignored in all other states`() {
        val expectedEffects = listOf(
            PttEffect.AcquirePlaybackFocus,
            PttEffect.AcquireWakeAndWifiLocks,
            PttEffect.PlayCue(CueEvent.TURN_COMPLETE),
            PttEffect.SpeakPendingReplies,
        )

        // From ARMED_IDLE -> SPEAKING_TTS, returns to ARMED_IDLE on TtsFinished
        val armedSm = PttStateMachine()
        armedSm.dispatch(PttEvent.Arm())
        val fromArmed = armedSm.dispatch(PttEvent.PlayQueuedReply)
        assertTrue(fromArmed.changed)
        assertEquals(PttState.SPEAKING_TTS, fromArmed.current)
        assertEquals(expectedEffects, fromArmed.effects)
        assertEquals(PttState.ARMED_IDLE, armedSm.dispatch(PttEvent.TtsFinished).current)

        // From STAGED_DRAFT -> SPEAKING_TTS, returns to STAGED_DRAFT on TtsFinished
        val draftSm = PttStateMachine()
        draftSm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        assertEquals(PttState.STAGED_DRAFT, draftSm.currentState)
        val fromDraft = draftSm.dispatch(PttEvent.PlayQueuedReply)
        assertTrue(fromDraft.changed)
        assertEquals(PttState.SPEAKING_TTS, fromDraft.current)
        assertEquals(expectedEffects, fromDraft.effects)
        assertEquals(PttState.STAGED_DRAFT, draftSm.dispatch(PttEvent.TtsFinished).current)

        // Strictly ignored (no transition, empty effects) in every other state
        val ignoredStates = listOf(
            PttState.DISARMED,
            PttState.RECORDING,
            PttState.TRANSCRIBING_SEND,
            PttState.TRANSCRIBING_STAGE,
            PttState.SEND_GRACE,
            PttState.STAGED_DRAFT_SPEAKING,
            PttState.WAITING_AGENT,
            PttState.SPEAKING_TTS,
            PttState.PAUSED_TTS,
            PttState.PERMISSION_BLOCKED,
            PttState.ERROR,
        )
        assertEquals(PttState.entries.size - 2, ignoredStates.size)
        for (state in ignoredStates) {
            val sm = PttStateMachine(initialState = state)
            val result = sm.dispatch(PttEvent.PlayQueuedReply)
            assertFalse("Expected no state change in $state", result.changed)
            assertEquals(state, result.current)
            assertTrue("Expected empty effects in $state", result.effects.isEmpty())
        }
    }

    @Test
    fun `standalone PlayLastReply error returns to DISARMED instead of stranding in ERROR`() {
        val sm = PttStateMachine()
        val entered = sm.dispatch(PttEvent.PlayLastReply)
        assertEquals(PttState.SPEAKING_TTS, entered.current)
        assertTrue(entered.isStandalonePlayback)
        assertTrue(sm.isStandalonePlayback)

        val err = sm.dispatch(PttEvent.Error("TTS failed"))
        assertTrue(err.changed)
        assertEquals(PttState.DISARMED, err.current)
        assertFalse(err.isStandalonePlayback)
        assertFalse(sm.isStandalonePlayback)
        assertEquals("TTS failed", sm.lastError.value)
        assertEquals(
            listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.ERROR),
                PttEffect.StopStandaloneForeground,
            ),
            err.effects,
        )

        // Armed SPEAKING_TTS error still transitions to ERROR for recovery without StopStandaloneForeground
        sm.dispatch(PttEvent.Arm())
        val armedPlay = sm.dispatch(PttEvent.PlayLastReply)
        assertFalse(armedPlay.isStandalonePlayback)
        val armedErr = sm.dispatch(PttEvent.Error("Unauthorized", isAuthExpired = true))
        assertEquals(PttState.ERROR, armedErr.current)
        assertFalse(armedErr.isStandalonePlayback)
        assertTrue(armedErr.effects.contains(PttEffect.ReleasePlaybackFocus))
        assertTrue(armedErr.effects.contains(PttEffect.PlayCue(CueEvent.AUTH_EXPIRED)))
        assertFalse(armedErr.effects.contains(PttEffect.StopStandaloneForeground))
    }

    @Test
    fun `StageCapture from RECORDING emits STAGE_ORGANIZING or STAGE_APPENDING based on draft presence`() {
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.RECORDING, sm.currentState)

        val stageNew = sm.dispatch(PttEvent.StageCapture)
        assertEquals(PttState.TRANSCRIBING_STAGE, stageNew.current)
        assertEquals(
            listOf(
                PttEffect.StopRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.PlayCue(CueEvent.STAGE_ORGANIZING),
            ),
            stageNew.effects,
        )

        val smDraft = PttStateMachine()
        smDraft.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        smDraft.dispatch(PttEvent.SingleTap)
        val stageAppend = smDraft.dispatch(PttEvent.StageCapture)
        assertEquals(PttState.TRANSCRIBING_STAGE, stageAppend.current)
        assertEquals(
            listOf(
                PttEffect.StopRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.PlayCue(CueEvent.STAGE_APPENDING),
            ),
            stageAppend.effects,
        )
    }

    @Test
    fun `capture audio effects strictly bracket RECORDING across all exit events`() {
        val recordingExits: List<Pair<PttEvent, PttState>> = listOf(
            PttEvent.SingleTap to PttState.TRANSCRIBING_SEND,
            PttEvent.SendCaptureImmediately to PttState.TRANSCRIBING_SEND,
            PttEvent.DoubleTap to PttState.TRANSCRIBING_STAGE,
            PttEvent.StageCapture to PttState.TRANSCRIBING_STAGE,
            PttEvent.TripleTap to PttState.ARMED_IDLE,
            PttEvent.DiscardCapture to PttState.ARMED_IDLE,
            PttEvent.Disarm to PttState.DISARMED,
            PttEvent.PermissionAsked("Allow?") to PttState.PERMISSION_BLOCKED,
            PttEvent.Error("mic failed") to PttState.ERROR,
        )

        for ((exitEvent, expectedState) in recordingExits) {
            val sm = PttStateMachine()
            sm.dispatch(PttEvent.Arm())
            val enter = sm.dispatch(PttEvent.SingleTap)
            assertEquals(PttState.RECORDING, enter.current)
            assertTrue(enter.effects.contains(PttEffect.AcquireCaptureAudio))
            assertFalse(enter.effects.contains(PttEffect.AcquirePlaybackFocus))

            val exit = sm.dispatch(exitEvent)
            assertEquals("Expected $expectedState for $exitEvent", expectedState, exit.current)
            assertTrue(
                "Expected ReleaseCaptureAudio on $exitEvent from RECORDING",
                exit.effects.contains(PttEffect.ReleaseCaptureAudio),
            )
            assertFalse(
                "Did not expect ReleasePlaybackFocus on $exitEvent from RECORDING",
                exit.effects.contains(PttEffect.ReleasePlaybackFocus),
            )
        }
    }

    @Test
    fun `playback focus effects strictly bracket SPEAKING_TTS and STAGED_DRAFT_SPEAKING`() {
        val nonSpeakingDisarmStates = listOf(
            PttState.ARMED_IDLE,
            PttState.TRANSCRIBING_SEND,
            PttState.TRANSCRIBING_STAGE,
            PttState.SEND_GRACE,
            PttState.STAGED_DRAFT,
            PttState.WAITING_AGENT,
            PttState.PERMISSION_BLOCKED,
            PttState.ERROR,
        )
        for (state in nonSpeakingDisarmStates) {
            val disarm = PttStateMachine(initialState = state).dispatch(PttEvent.Disarm)
            assertFalse("Unexpected ReleaseCaptureAudio when disarming $state", disarm.effects.contains(PttEffect.ReleaseCaptureAudio))
            assertFalse("Unexpected ReleasePlaybackFocus when disarming $state", disarm.effects.contains(PttEffect.ReleasePlaybackFocus))
        }

        // SPEAKING_TTS exits
        val speakingExits = listOf(
            PttEvent.SingleTap,
            PttEvent.TtsFinished,
            PttEvent.PlaybackInterruptedByTransport,
            PttEvent.PermissionAsked("Allow?"),
            PttEvent.Disarm,
            PttEvent.Error("tts failed"),
        )
        for (exitEvent in speakingExits) {
            val sm = PttStateMachine(initialState = PttState.SPEAKING_TTS)
            val exit = sm.dispatch(exitEvent)
            assertTrue("Expected ReleasePlaybackFocus on $exitEvent from SPEAKING_TTS", exit.effects.contains(PttEffect.ReleasePlaybackFocus))
            assertFalse("Did not expect ReleaseCaptureAudio on $exitEvent from SPEAKING_TTS", exit.effects.contains(PttEffect.ReleaseCaptureAudio))
        }

        // STAGED_DRAFT_SPEAKING exits
        val draftSpeakingExits = listOf(
            PttEvent.SingleTap,
            PttEvent.DoubleTap,
            PttEvent.CommitDraft,
            PttEvent.TripleTap,
            PttEvent.DiscardCapture,
            PttEvent.SyncDraftPresence(hasPersistedDraft = false),
            PttEvent.TtsFinished,
            PttEvent.PlaybackInterruptedByTransport,
            PttEvent.PermissionAsked("Allow?"),
            PttEvent.Disarm,
            PttEvent.Error("tts failed"),
        )
        for (exitEvent in draftSpeakingExits) {
            val sm = PttStateMachine()
            sm.dispatch(PttEvent.Arm())
            sm.dispatch(PttEvent.SingleTap)
            sm.dispatch(PttEvent.DoubleTap)
            sm.dispatch(PttEvent.TranscriptReady("draft"))
            val preview = sm.dispatch(PttEvent.DraftPreviewReady)
            assertEquals(PttState.STAGED_DRAFT_SPEAKING, preview.current)
            assertTrue(preview.effects.contains(PttEffect.AcquirePlaybackFocus))

            val exit = sm.dispatch(exitEvent)
            assertTrue("Expected ReleasePlaybackFocus on $exitEvent from STAGED_DRAFT_SPEAKING", exit.effects.contains(PttEffect.ReleasePlaybackFocus))
            assertFalse("Did not expect ReleaseCaptureAudio on $exitEvent from STAGED_DRAFT_SPEAKING", exit.effects.contains(PttEffect.ReleaseCaptureAudio))
        }
    }

    @Test
    fun `PlaybackInterruptedByTransport stops TTS cleanly and is no-op outside speaking states`() {
        // Armed SPEAKING_TTS -> ARMED_IDLE
        val armedSm = PttStateMachine()
        armedSm.dispatch(PttEvent.Arm())
        armedSm.dispatch(PttEvent.DoubleTap)
        assertEquals(PttState.SPEAKING_TTS, armedSm.currentState)
        val interruptedArmed = armedSm.dispatch(PttEvent.PlaybackInterruptedByTransport)
        assertTrue(interruptedArmed.changed)
        assertEquals(PttState.ARMED_IDLE, interruptedArmed.current)
        assertEquals(
            listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
            ),
            interruptedArmed.effects,
        )

        // Standalone PlayLastReply from DISARMED -> returns to DISARMED, emits StopStandaloneForeground, and resets standalonePlaybackActive
        val standaloneSm = PttStateMachine()
        val standalonePlay = standaloneSm.dispatch(PttEvent.PlayLastReply)
        assertEquals(PttState.SPEAKING_TTS, standalonePlay.current)
        assertTrue(standalonePlay.isStandalonePlayback)
        assertTrue(standaloneSm.isStandalonePlayback)
        val interruptedStandalone = standaloneSm.dispatch(PttEvent.PlaybackInterruptedByTransport)
        assertTrue(interruptedStandalone.changed)
        assertEquals(PttState.DISARMED, interruptedStandalone.current)
        assertFalse(interruptedStandalone.isStandalonePlayback)
        assertFalse(standaloneSm.isStandalonePlayback)
        assertEquals(
            listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.StopStandaloneForeground,
            ),
            interruptedStandalone.effects,
        )
        // Subsequent armed DoubleTap + TtsFinished should return to ARMED_IDLE, not DISARMED
        standaloneSm.dispatch(PttEvent.Arm())
        standaloneSm.dispatch(PttEvent.DoubleTap)
        val armedFinished = standaloneSm.dispatch(PttEvent.TtsFinished)
        assertEquals(PttState.ARMED_IDLE, armedFinished.current)
        assertFalse(armedFinished.effects.contains(PttEffect.StopStandaloneForeground))

        // STAGED_DRAFT_SPEAKING -> STAGED_DRAFT
        val draftSm = PttStateMachine()
        draftSm.dispatch(PttEvent.Arm())
        draftSm.dispatch(PttEvent.SingleTap)
        draftSm.dispatch(PttEvent.DoubleTap)
        draftSm.dispatch(PttEvent.TranscriptReady("draft"))
        draftSm.dispatch(PttEvent.DraftPreviewReady)
        assertEquals(PttState.STAGED_DRAFT_SPEAKING, draftSm.currentState)
        val interruptedDraft = draftSm.dispatch(PttEvent.PlaybackInterruptedByTransport)
        assertTrue(interruptedDraft.changed)
        assertEquals(PttState.STAGED_DRAFT, interruptedDraft.current)
        assertEquals(
            listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
            ),
            interruptedDraft.effects,
        )

        // No-op in all non-speaking/non-paused-TTS states
        val nonSpeakingStates = PttState.entries.filter {
            it != PttState.SPEAKING_TTS && it != PttState.PAUSED_TTS && it != PttState.STAGED_DRAFT_SPEAKING
        }
        for (state in nonSpeakingStates) {
            val sm = PttStateMachine(initialState = state)
            val result = sm.dispatch(PttEvent.PlaybackInterruptedByTransport)
            assertFalse("Expected no state change in $state", result.changed)
            assertEquals(state, result.current)
            assertTrue("Expected empty effects in $state", result.effects.isEmpty())
        }
    }

    @Test
    fun `SendCaptureImmediately skips SEND_GRACE when no draft exists, appends when draft exists, and resets mode after exit`() {
        // 1. Fresh recording -> SendCaptureImmediately -> TranscriptReady dispatches straight to WAITING_AGENT
        val sm = PttStateMachine()
        sm.dispatch(PttEvent.Arm())
        sm.dispatch(PttEvent.SingleTap)
        val stopImmediate = sm.dispatch(PttEvent.SendCaptureImmediately)
        assertEquals(PttState.TRANSCRIBING_SEND, stopImmediate.current)
        assertEquals(
            listOf(
                PttEffect.StopRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.PlayCue(CueEvent.QUICK_STOP_ACK),
            ),
            stopImmediate.effects,
        )

        val ready = sm.dispatch(PttEvent.TranscriptReady("Ship the fix"))
        assertEquals(PttState.WAITING_AGENT, ready.current)
        assertEquals(
            listOf(
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.PROMPT_SENT),
                PttEffect.DispatchPrompt(fromStagedDraft = false),
            ),
            ready.effects,
        )

        // 2. Subsequent normal SingleTap recording still enters SEND_GRACE (quickSendMode did not leak)
        sm.dispatch(PttEvent.AgentCompleted(hasTts = false))
        assertEquals(PttState.ARMED_IDLE, sm.currentState)
        sm.dispatch(PttEvent.SingleTap)
        sm.dispatch(PttEvent.SingleTap)
        val normalReady = sm.dispatch(PttEvent.TranscriptReady("Second prompt"))
        assertEquals(PttState.SEND_GRACE, normalReady.current)
        assertTrue(normalReady.effects.contains(PttEffect.StartSendGraceTimer))

        // 3. Empty transcript after SendCaptureImmediately returns to ARMED_IDLE and resets mode
        val emptySm = PttStateMachine()
        emptySm.dispatch(PttEvent.Arm())
        emptySm.dispatch(PttEvent.SingleTap)
        emptySm.dispatch(PttEvent.SendCaptureImmediately)
        val emptyReady = emptySm.dispatch(PttEvent.TranscriptReady("   "))
        assertEquals(PttState.ARMED_IDLE, emptyReady.current)
        assertEquals(
            listOf(
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.EMPTY_SPEECH),
            ),
            emptyReady.effects,
        )
        emptySm.dispatch(PttEvent.SingleTap)
        emptySm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.SEND_GRACE, emptySm.dispatch(PttEvent.TranscriptReady("Normal")).current)

        // 4. Existing draft -> SendCaptureImmediately appends into TRANSCRIBING_STAGE instead of orphaning draft
        val draftSm = PttStateMachine()
        draftSm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        draftSm.dispatch(PttEvent.SingleTap)
        val appendStop = draftSm.dispatch(PttEvent.SendCaptureImmediately)
        assertEquals(PttState.TRANSCRIBING_STAGE, appendStop.current)
        assertEquals(
            listOf(
                PttEffect.StopRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.PlayCue(CueEvent.STAGE_APPENDING),
            ),
            appendStop.effects,
        )
    }

    @Test
    fun `standalone playback stays true across rejected Arm and emits StopStandaloneForeground on every exit`() {
        val exitEvents = listOf(
            PttEvent.SingleTap,
            PttEvent.TtsFinished,
            PttEvent.PlaybackInterruptedByTransport,
            PttEvent.Error("TTS error"),
            PttEvent.Error("Unauthorized", isAuthExpired = true),
            PttEvent.Disarm,
        )

        for (exitEvent in exitEvents) {
            val sm = PttStateMachine()
            assertFalse(sm.isStandalonePlayback)

            val enter = sm.dispatch(PttEvent.PlayLastReply)
            assertEquals(PttState.SPEAKING_TTS, enter.current)
            assertTrue("Expected isStandalonePlayback on entry for $exitEvent", enter.isStandalonePlayback)
            assertTrue(sm.isStandalonePlayback)

            // Rejected Arm() and Arm(hasPersistedDraft = true) during standalone playback must NOT clear flag or hasDraft
            val rejectedArm = sm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
            assertFalse(rejectedArm.changed)
            assertEquals(PttState.SPEAKING_TTS, rejectedArm.current)
            assertTrue(rejectedArm.effects.isEmpty())
            assertTrue("Rejected Arm must preserve isStandalonePlayback", rejectedArm.isStandalonePlayback)
            assertTrue(sm.isStandalonePlayback)
            assertFalse("Rejected Arm must not mutate hasDraft", sm.hasDraft)

            // PermissionAsked during standalone playback is ignored just like in DISARMED
            val ignoredPerm = sm.dispatch(PttEvent.PermissionAsked("bash"))
            assertFalse(ignoredPerm.changed)
            assertEquals(PttState.SPEAKING_TTS, ignoredPerm.current)
            assertTrue(ignoredPerm.effects.isEmpty())
            assertTrue(ignoredPerm.isStandalonePlayback)
            assertTrue(sm.isStandalonePlayback)

            val exit = sm.dispatch(exitEvent)
            assertEquals("Expected DISARMED on $exitEvent", PttState.DISARMED, exit.current)
            assertFalse("Expected isStandalonePlayback=false after $exitEvent", exit.isStandalonePlayback)
            assertFalse(sm.isStandalonePlayback)
            assertTrue(
                "Expected StopStandaloneForeground on $exitEvent from standalone playback",
                exit.effects.contains(PttEffect.StopStandaloneForeground),
            )
        }

        // Armed SPEAKING_TTS exits never set isStandalonePlayback or emit StopStandaloneForeground
        for (exitEvent in exitEvents) {
            val armedSm = PttStateMachine()
            armedSm.dispatch(PttEvent.Arm())
            val enter = armedSm.dispatch(PttEvent.PlayLastReply)
            assertEquals(PttState.SPEAKING_TTS, enter.current)
            assertFalse(enter.isStandalonePlayback)
            assertFalse(armedSm.isStandalonePlayback)

            val exit = armedSm.dispatch(exitEvent)
            assertFalse(exit.isStandalonePlayback)
            assertFalse(armedSm.isStandalonePlayback)
            assertFalse(
                "Did not expect StopStandaloneForeground on armed $exitEvent",
                exit.effects.contains(PttEffect.StopStandaloneForeground),
            )
        }
    }

    @Test
    fun `Error preserves hasDraft without emitting ClearDraft across draft-bearing states`() {
        // 1. Error from STAGED_DRAFT preserves hasDraft
        val stagedSm = PttStateMachine()
        stagedSm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        assertTrue(stagedSm.hasDraft)
        val stagedErr = stagedSm.dispatch(PttEvent.Error("network lost"))
        assertEquals(PttState.ERROR, stagedErr.current)
        assertTrue(stagedSm.hasDraft)
        assertFalse(stagedErr.effects.contains(PttEffect.ClearDraft))

        // Re-arming with persisted draft restores STAGED_DRAFT cleanly
        val reArmedDraft = stagedSm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        assertEquals(PttState.STAGED_DRAFT, reArmedDraft.current)
        assertTrue(stagedSm.hasDraft)

        // 2. Error while RECORDING an append burst preserves hasDraft
        stagedSm.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.RECORDING, stagedSm.currentState)
        val recErr = stagedSm.dispatch(PttEvent.Error("AudioRecord failed"))
        assertEquals(PttState.ERROR, recErr.current)
        assertTrue(stagedSm.hasDraft)
        assertFalse(recErr.effects.contains(PttEffect.ClearDraft))

        // 3. Error during STAGED_DRAFT_SPEAKING preserves hasDraft
        val previewSm = PttStateMachine()
        previewSm.dispatch(PttEvent.Arm())
        previewSm.dispatch(PttEvent.SingleTap)
        previewSm.dispatch(PttEvent.DoubleTap)
        previewSm.dispatch(PttEvent.TranscriptReady("organize this"))
        previewSm.dispatch(PttEvent.DraftPreviewReady)
        assertEquals(PttState.STAGED_DRAFT_SPEAKING, previewSm.currentState)
        assertTrue(previewSm.hasDraft)
        val previewErr = previewSm.dispatch(PttEvent.Error("TTS synthesis failed"))
        assertEquals(PttState.ERROR, previewErr.current)
        assertTrue(previewSm.hasDraft)
        assertFalse(previewErr.effects.contains(PttEffect.ClearDraft))

        // 4. Error during armed SPEAKING_TTS with persisted draft preserves hasDraft
        val speakingSm = PttStateMachine()
        speakingSm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        speakingSm.dispatch(PttEvent.PlayLastReply)
        assertEquals(PttState.SPEAKING_TTS, speakingSm.currentState)
        assertTrue(speakingSm.hasDraft)
        val speakingErr = speakingSm.dispatch(PttEvent.Error("TTS interrupted"))
        assertEquals(PttState.ERROR, speakingErr.current)
        assertTrue(speakingSm.hasDraft)
        assertFalse(speakingErr.effects.contains(PttEffect.ClearDraft))

        // 5. Rejected Arm(hasPersistedDraft = true) while already ARMED_IDLE does not corrupt hasDraft
        val armedSm = PttStateMachine()
        armedSm.dispatch(PttEvent.Arm(hasPersistedDraft = false))
        assertFalse(armedSm.hasDraft)
        val rejected = armedSm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        assertFalse(rejected.changed)
        assertFalse(armedSm.hasDraft)
    }

    @Test
    fun `PAUSED_TTS preserves standalone playback across PausePlayback and ResumePlayback and clears cleanly on StopPlayback or Arm`() {
        // 1. Standalone playback: DISARMED -> SPEAKING_TTS <-> PAUSED_TTS -> DISARMED
        val standalone = PttStateMachine()
        val start = standalone.dispatch(PttEvent.PlayLastReply)
        assertEquals(PttState.SPEAKING_TTS, start.current)
        assertTrue(start.isStandalonePlayback)

        val transientPause = standalone.dispatch(PttEvent.PausePlayback(byTransientFocusLoss = true))
        assertEquals(PttState.PAUSED_TTS, transientPause.current)
        assertTrue(transientPause.isStandalonePlayback)
        assertTrue(standalone.isStandalonePlayback)
        assertEquals(
            listOf(
                PttEffect.PauseTts(keepFocusForTransientLoss = true),
                PttEffect.ReleaseWakeAndWifiLocks,
            ),
            transientPause.effects,
        )
        assertFalse(transientPause.effects.contains(PttEffect.ReleasePlaybackFocus))
        assertFalse(transientPause.effects.contains(PttEffect.StopStandaloneForeground))

        val resumed = standalone.dispatch(PttEvent.ResumePlayback)
        assertEquals(PttState.SPEAKING_TTS, resumed.current)
        assertTrue(resumed.isStandalonePlayback)
        assertEquals(
            listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.ResumeTts,
            ),
            resumed.effects,
        )

        val manualPause = standalone.dispatch(PttEvent.PausePlayback(byTransientFocusLoss = false))
        assertEquals(PttState.PAUSED_TTS, manualPause.current)
        assertTrue(manualPause.effects.contains(PttEffect.ReleasePlaybackFocus))

        // Standalone SingleTap while paused resumes playback
        val tapResume = standalone.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.SPEAKING_TTS, tapResume.current)
        assertTrue(tapResume.isStandalonePlayback)
        assertTrue(tapResume.effects.contains(PttEffect.ResumeTts))

        // Pause again then StopPlayback exits standalone foreground cleanly
        standalone.dispatch(PttEvent.PausePlayback(byTransientFocusLoss = false))
        val stopped = standalone.dispatch(PttEvent.StopPlayback)
        assertEquals(PttState.DISARMED, stopped.current)
        assertFalse(stopped.isStandalonePlayback)
        assertTrue(stopped.effects.contains(PttEffect.ClearPausedTts))
        assertTrue(stopped.effects.contains(PttEffect.StopStandaloneForeground))

        // 2. Armed while standalone paused clears standalone playback and enters ARMED_IDLE / STAGED_DRAFT
        val standaloneArm = PttStateMachine()
        standaloneArm.dispatch(PttEvent.PlayLastReply)
        standaloneArm.dispatch(PttEvent.PausePlayback(byTransientFocusLoss = false))
        val armedFromPause = standaloneArm.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        assertEquals(PttState.STAGED_DRAFT, armedFromPause.current)
        assertFalse(armedFromPause.isStandalonePlayback)
        assertTrue(armedFromPause.effects.contains(PttEffect.ClearPausedTts))
        assertTrue(armedFromPause.effects.contains(PttEffect.ReleasePlaybackFocus))

        // 3. Armed playback: SingleTap while PAUSED_TTS starts RECORDING, DoubleTap resumes SPEAKING_TTS
        val armed = PttStateMachine()
        armed.dispatch(PttEvent.Arm(hasPersistedDraft = true))
        armed.dispatch(PttEvent.PlayLastReply)
        armed.dispatch(PttEvent.PausePlayback(byTransientFocusLoss = false))
        assertEquals(PttState.PAUSED_TTS, armed.currentState)
        assertFalse(armed.isStandalonePlayback)

        val doubleTapResume = armed.dispatch(PttEvent.DoubleTap)
        assertEquals(PttState.SPEAKING_TTS, doubleTapResume.current)
        assertTrue(doubleTapResume.effects.contains(PttEffect.ResumeTts))

        armed.dispatch(PttEvent.PausePlayback(byTransientFocusLoss = false))
        val tapRecord = armed.dispatch(PttEvent.SingleTap)
        assertEquals(PttState.RECORDING, tapRecord.current)
        assertTrue(tapRecord.effects.contains(PttEffect.ClearPausedTts))
        assertTrue(tapRecord.effects.contains(PttEffect.AcquireCaptureAudio))
        assertTrue(tapRecord.effects.contains(PttEffect.StartRecording))
    }
}
