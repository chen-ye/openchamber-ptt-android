package com.openchamber.ptt.audio

import com.openchamber.ptt.service.VolumeKeyDraftMode
import com.openchamber.ptt.service.VolumeKeyRecordingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeKeyActionControllerTest {
    private class FakeMediaSessionVolumeAdapter : MediaSessionVolumeAdapter {
        var attachCalls = 0
        var restoreCalls = 0
        var isRemoteAttached = false
        val attachedCallbacks = mutableListOf<(Int) -> Unit>()
        var onRestoreHook: (() -> Unit)? = null

        override fun attachRelativeVolumeProvider(onAdjust: (direction: Int) -> Unit) {
            attachCalls++
            isRemoteAttached = true
            attachedCallbacks += onAdjust
        }

        override fun restoreLocalStreamMusic() {
            restoreCalls++
            isRemoteAttached = false
            onRestoreHook?.invoke()
        }

        fun dispatchAdjust(direction: Int, index: Int = attachedCallbacks.lastIndex) {
            attachedCallbacks.getOrNull(index)?.invoke(direction)
        }
    }

    @Test
    fun `attaches iff recording or draft is enabled while screen off, and ignores direction zero`() {
        val adapter = FakeMediaSessionVolumeAdapter()
        val actions = mutableListOf<Pair<VolumeKeyAction, Int>>()
        val diagnostics = mutableListOf<Triple<String, String, Map<String, String>>>()
        val controller = VolumeKeyActionController(
            adapter = adapter,
            onVolumeAction = { action, dir -> actions += action to dir },
        )
        controller.onDiagnosticEvent = { event, outcome, details ->
            diagnostics += Triple(event, outcome, details)
        }

        controller.sync(
            episode = VolumeKeyEpisode.NONE,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.OFF,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        controller.sync(
            episode = VolumeKeyEpisode.NONE,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.SEND_AND_DISCARD,
        )
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.OFF,
            draftMode = VolumeKeyDraftMode.SEND_AND_DISCARD,
        )
        assertEquals(0, adapter.attachCalls)
        assertEquals(0, adapter.restoreCalls)
        assertFalse(controller.isAttached)

        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(1, adapter.attachCalls)
        assertTrue(adapter.isRemoteAttached)
        assertTrue(controller.isAttached)
        assertEquals(VolumeKeyEpisode.RECORDING, controller.activeEpisode)

        // ACTION_UP (direction == 0) is ignored without detaching or invoking callback
        adapter.dispatchAdjust(0)
        assertTrue(actions.isEmpty())
        assertTrue(adapter.isRemoteAttached)
        assertTrue(controller.isAttached)
        assertEquals(0, adapter.restoreCalls)
        assertEquals("IGNORED", diagnostics.last().second)
        assertEquals("action_up_zero", diagnostics.last().third["reason"])
    }

    @Test
    fun `first volume adjustment restores STREAM_MUSIC immediately before action callback and debounces repeats`() {
        val adapter = FakeMediaSessionVolumeAdapter()
        val timeline = mutableListOf<String>()
        val diagnostics = mutableListOf<Triple<String, String, Map<String, String>>>()
        adapter.onRestoreHook = { timeline += "restore_stream_music" }

        val controller = VolumeKeyActionController(
            adapter = adapter,
            onVolumeAction = { action, dir -> timeline += "${action.name}:$dir" },
        )
        controller.onDiagnosticEvent = { event, outcome, details ->
            diagnostics += Triple(event, outcome, details)
        }

        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(1, adapter.attachCalls)

        // Press Volume Down (-1): restores local STREAM_MUSIC BEFORE invoking onVolumeAction
        adapter.dispatchAdjust(-1)
        assertEquals(listOf("restore_stream_music", "STOP_QUICK_SEND:-1"), timeline)
        assertFalse(adapter.isRemoteAttached)
        assertFalse(controller.isAttached)
        assertEquals(1, adapter.restoreCalls)
        assertEquals("ACCEPTED", diagnostics.last().second)
        assertEquals("-1", diagnostics.last().third["direction"])

        // Repeat direction -1 (or +1) during same episode is debounced
        adapter.dispatchAdjust(-1)
        adapter.dispatchAdjust(1)
        assertEquals(listOf("restore_stream_music", "STOP_QUICK_SEND:-1"), timeline)
        assertEquals(1, adapter.restoreCalls)
        assertEquals("IGNORED", diagnostics.last().second)
        assertEquals("already_triggered", diagnostics.last().third["reason"])

        // Redundant sync while still in the same episode does not re-attach
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(1, adapter.attachCalls)
        assertFalse(controller.isAttached)

        // Exiting episode cleans up state without redundant restoreLocalStreamMusic
        controller.sync(
            episode = VolumeKeyEpisode.NONE,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(1, adapter.restoreCalls)

        // Fresh recording resets latch and re-attaches; stale provider from episode #1 is ignored
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(2, adapter.attachCalls)
        assertTrue(controller.isAttached)

        adapter.dispatchAdjust(-1, index = 0)
        assertEquals(listOf("restore_stream_music", "STOP_QUICK_SEND:-1"), timeline)
        assertEquals("IGNORED", diagnostics.last().second)
        assertEquals("not_attached", diagnostics.last().third["reason"])

        // Episode #2 provider triggers cleanly
        adapter.dispatchAdjust(1, index = 1)
        assertEquals(
            listOf(
                "restore_stream_music",
                "STOP_QUICK_SEND:-1",
                "restore_stream_music",
                "STOP_QUICK_SEND:1",
            ),
            timeline,
        )
    }

    @Test
    fun `STREAM_MUSIC is restored on episode exit, feature toggle off, and release`() {
        val adapter = FakeMediaSessionVolumeAdapter()
        val controller = VolumeKeyActionController(
            adapter = adapter,
            onVolumeAction = { _, _ -> },
        )

        // 1. Exit episode restores STREAM_MUSIC
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(1, adapter.attachCalls)
        controller.sync(
            episode = VolumeKeyEpisode.NONE,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(1, adapter.restoreCalls)
        assertFalse(adapter.isRemoteAttached)
        assertFalse(controller.isAttached)

        // 2. Toggling feature off mid-episode restores STREAM_MUSIC
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(2, adapter.attachCalls)
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.OFF,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(2, adapter.restoreCalls)
        assertFalse(adapter.isRemoteAttached)
        assertFalse(controller.isAttached)

        // Stale callback after feature toggle off is ignored as not_attached
        val diagnostics = mutableListOf<Triple<String, String, Map<String, String>>>()
        controller.onDiagnosticEvent = { event, outcome, details ->
            diagnostics += Triple(event, outcome, details)
        }
        adapter.dispatchAdjust(-1)
        assertEquals("IGNORED", diagnostics.last().second)
        assertEquals("not_attached", diagnostics.last().third["reason"])

        // Toggling feature back on mid-episode (before trigger) re-attaches
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.ANY_SEND,
            draftMode = VolumeKeyDraftMode.OFF,
        )
        assertEquals(3, adapter.attachCalls)
        assertTrue(controller.isAttached)

        // 3. release() while attached restores STREAM_MUSIC; repeated release() is a no-op
        controller.release()
        assertEquals(3, adapter.restoreCalls)
        assertFalse(adapter.isRemoteAttached)
        assertFalse(controller.isAttached)
        assertEquals(VolumeKeyEpisode.NONE, controller.activeEpisode)
        controller.release()
        assertEquals(3, adapter.restoreCalls)
    }

    @Test
    fun `screen-on never intercepts and screen toggle mid-episode preserves trigger capability`() {
        val adapter = FakeMediaSessionVolumeAdapter()
        val actions = mutableListOf<Pair<VolumeKeyAction, Int>>()
        val controller = VolumeKeyActionController(
            adapter = adapter,
            onVolumeAction = { action, dir -> actions += action to dir },
        )

        // Screen ON -> stays detached for RECORDING
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = false,
            recordingMode = VolumeKeyRecordingMode.SPLIT_SEND_STAGE,
            draftMode = VolumeKeyDraftMode.SEND_AND_DISCARD,
        )
        assertFalse(controller.isAttached)
        assertEquals(0, adapter.attachCalls)

        // Turn screen OFF -> attaches for RECORDING
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.SPLIT_SEND_STAGE,
            draftMode = VolumeKeyDraftMode.SEND_AND_DISCARD,
        )
        assertTrue(controller.isAttached)
        assertEquals(1, adapter.attachCalls)

        // Turn screen ON before triggering -> detaches cleanly
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = false,
            recordingMode = VolumeKeyRecordingMode.SPLIT_SEND_STAGE,
            draftMode = VolumeKeyDraftMode.SEND_AND_DISCARD,
        )
        assertFalse(controller.isAttached)
        assertEquals(1, adapter.restoreCalls)

        // Turn screen OFF again -> re-attaches and Volume Down triggers STOP_STAGE_DRAFT
        controller.sync(
            episode = VolumeKeyEpisode.RECORDING,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.SPLIT_SEND_STAGE,
            draftMode = VolumeKeyDraftMode.SEND_AND_DISCARD,
        )
        assertTrue(controller.isAttached)
        adapter.dispatchAdjust(-1)
        assertEquals(listOf(VolumeKeyAction.STOP_STAGE_DRAFT to -1), actions)
        assertFalse(controller.isAttached)
    }

    @Test
    fun `draft episode supports SEND_AND_DISCARD and SEND_ONLY ignores Volume Down without detaching`() {
        val adapter = FakeMediaSessionVolumeAdapter()
        val actions = mutableListOf<Pair<VolumeKeyAction, Int>>()
        val diagnostics = mutableListOf<Triple<String, String, Map<String, String>>>()
        val controller = VolumeKeyActionController(
            adapter = adapter,
            onVolumeAction = { action, dir -> actions += action to dir },
        )
        controller.onDiagnosticEvent = { event, outcome, details ->
            diagnostics += Triple(event, outcome, details)
        }

        // SEND_ONLY in DRAFT: Volume Down (-1) is ignored without detaching; Volume Up (+1) sends
        controller.sync(
            episode = VolumeKeyEpisode.DRAFT,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.OFF,
            draftMode = VolumeKeyDraftMode.SEND_ONLY,
        )
        assertTrue(controller.isAttached)

        adapter.dispatchAdjust(-1)
        assertTrue(actions.isEmpty())
        assertTrue(controller.isAttached)
        assertEquals(0, adapter.restoreCalls)
        assertEquals("IGNORED", diagnostics.last().second)
        assertEquals("unmapped_direction", diagnostics.last().third["reason"])

        adapter.dispatchAdjust(+1)
        assertEquals(listOf(VolumeKeyAction.COMMIT_DRAFT to 1), actions)
        assertFalse(controller.isAttached)
        assertEquals(1, adapter.restoreCalls)

        // Fresh DRAFT episode (after exiting to NONE) with SEND_AND_DISCARD triggers DISCARD_DRAFT on -1
        controller.sync(
            episode = VolumeKeyEpisode.NONE,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.OFF,
            draftMode = VolumeKeyDraftMode.SEND_AND_DISCARD,
        )
        controller.sync(
            episode = VolumeKeyEpisode.DRAFT,
            isScreenOff = true,
            recordingMode = VolumeKeyRecordingMode.OFF,
            draftMode = VolumeKeyDraftMode.SEND_AND_DISCARD,
        )
        assertTrue(controller.isAttached)
        adapter.dispatchAdjust(-1)
        assertEquals(
            listOf(VolumeKeyAction.COMMIT_DRAFT to 1, VolumeKeyAction.DISCARD_DRAFT to -1),
            actions,
        )
        assertFalse(controller.isAttached)
    }

    @Test
    fun `resolveAction maps every recording and draft mode direction accurately`() {
        assertNull(
            VolumeKeyActionController.resolveAction(
                episode = VolumeKeyEpisode.RECORDING,
                recordingMode = VolumeKeyRecordingMode.ANY_SEND,
                draftMode = VolumeKeyDraftMode.OFF,
                direction = 0,
            ),
        )
        assertNull(
            VolumeKeyActionController.resolveAction(
                episode = VolumeKeyEpisode.NONE,
                recordingMode = VolumeKeyRecordingMode.ANY_SEND,
                draftMode = VolumeKeyDraftMode.SEND_AND_DISCARD,
                direction = 1,
            ),
        )
        assertEquals(
            VolumeKeyAction.STOP_STAGE_DRAFT,
            VolumeKeyActionController.resolveAction(
                episode = VolumeKeyEpisode.RECORDING,
                recordingMode = VolumeKeyRecordingMode.ANY_STAGE,
                draftMode = VolumeKeyDraftMode.OFF,
                direction = 1,
            ),
        )
        assertEquals(
            VolumeKeyAction.STOP_QUICK_SEND,
            VolumeKeyActionController.resolveAction(
                episode = VolumeKeyEpisode.RECORDING,
                recordingMode = VolumeKeyRecordingMode.SPLIT_SEND_STAGE,
                draftMode = VolumeKeyDraftMode.OFF,
                direction = 1,
            ),
        )
        assertEquals(
            VolumeKeyAction.STOP_STAGE_DRAFT,
            VolumeKeyActionController.resolveAction(
                episode = VolumeKeyEpisode.RECORDING,
                recordingMode = VolumeKeyRecordingMode.SPLIT_SEND_STAGE,
                draftMode = VolumeKeyDraftMode.OFF,
                direction = -1,
            ),
        )
        assertNull(
            VolumeKeyActionController.resolveAction(
                episode = VolumeKeyEpisode.DRAFT,
                recordingMode = VolumeKeyRecordingMode.OFF,
                draftMode = VolumeKeyDraftMode.SEND_ONLY,
                direction = -1,
            ),
        )
        assertEquals(
            VolumeKeyAction.COMMIT_DRAFT,
            VolumeKeyActionController.resolveAction(
                episode = VolumeKeyEpisode.DRAFT,
                recordingMode = VolumeKeyRecordingMode.OFF,
                draftMode = VolumeKeyDraftMode.SEND_ONLY,
                direction = 1,
            ),
        )
    }
}
