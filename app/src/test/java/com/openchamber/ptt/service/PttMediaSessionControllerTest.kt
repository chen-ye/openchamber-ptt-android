package com.openchamber.ptt.service

import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PttMediaSessionControllerTest {
    @Test
    fun `armed Bluetooth headset Play and PlayPause route to RAW_PTT in PAUSED_TTS instead of resuming playback`() {
        for (keyCode in listOf(
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK,
        )) {
            val keyRoute = PttMediaSessionController.resolveKeyEventAction(
                keyCode = keyCode,
                rawInput = RawMediaInput.PRIMARY_TAP,
                pttState = PttState.PAUSED_TTS,
                mediaPlayerMode = true,
                standalonePlayback = false,
                avrcpTrackControlsEnabled = true,
                isBluetoothCaller = true,
            )
            assertEquals("Expected RAW_PTT for BT $keyCode during armed PAUSED_TTS", PttMediaSessionController.MediaTransportAction.RAW_PTT, keyRoute)
        }

        val btOnPlay = PttMediaSessionController.resolveCallbackAction(
            callbackAction = PttMediaSessionController.MediaTransportAction.PLAY,
            pttState = PttState.PAUSED_TTS,
            mediaPlayerMode = true,
            standalonePlayback = false,
            avrcpTrackControlsEnabled = true,
            isBluetoothCaller = true,
        )
        assertEquals(PttMediaSessionController.MediaTransportAction.RAW_PTT, btOnPlay)

        val btOnPauseSpeaking = PttMediaSessionController.resolveCallbackAction(
            callbackAction = PttMediaSessionController.MediaTransportAction.PAUSE,
            pttState = PttState.SPEAKING_TTS,
            mediaPlayerMode = true,
            standalonePlayback = false,
            avrcpTrackControlsEnabled = true,
            isBluetoothCaller = true,
        )
        assertEquals(PttMediaSessionController.MediaTransportAction.RAW_PTT, btOnPauseSpeaking)
    }

    @Test
    fun `SystemUI and standalone playback map Play and Pause directly to media transport`() {
        // SystemUI MediaStyle card while armed in PAUSED_TTS -> direct PLAY
        assertEquals(
            PttMediaSessionController.MediaTransportAction.PLAY,
            PttMediaSessionController.resolveCallbackAction(
                callbackAction = PttMediaSessionController.MediaTransportAction.PLAY,
                pttState = PttState.PAUSED_TTS,
                mediaPlayerMode = true,
                standalonePlayback = false,
                avrcpTrackControlsEnabled = false,
                isBluetoothCaller = false,
            ),
        )
        // SystemUI MediaStyle card while armed in SPEAKING_TTS -> direct PAUSE
        assertEquals(
            PttMediaSessionController.MediaTransportAction.PAUSE,
            PttMediaSessionController.resolveCallbackAction(
                callbackAction = PttMediaSessionController.MediaTransportAction.PAUSE,
                pttState = PttState.SPEAKING_TTS,
                mediaPlayerMode = true,
                standalonePlayback = false,
                avrcpTrackControlsEnabled = false,
                isBluetoothCaller = false,
            ),
        )
        // Standalone Bluetooth KEYCODE_MEDIA_PLAY in PAUSED_TTS -> direct PLAY
        assertEquals(
            PttMediaSessionController.MediaTransportAction.PLAY,
            PttMediaSessionController.resolveKeyEventAction(
                keyCode = KeyEvent.KEYCODE_MEDIA_PLAY,
                rawInput = RawMediaInput.PRIMARY_TAP,
                pttState = PttState.PAUSED_TTS,
                mediaPlayerMode = true,
                standalonePlayback = true,
                avrcpTrackControlsEnabled = false,
                isBluetoothCaller = true,
            ),
        )
        // SystemUI skip buttons work even when headset AVRCP shortcuts are disabled
        assertEquals(
            PttMediaSessionController.MediaTransportAction.SKIP_NEXT,
            PttMediaSessionController.resolveCallbackAction(
                callbackAction = PttMediaSessionController.MediaTransportAction.SKIP_NEXT,
                pttState = PttState.PAUSED_TTS,
                mediaPlayerMode = true,
                standalonePlayback = false,
                avrcpTrackControlsEnabled = false,
                isBluetoothCaller = false,
            ),
        )
        // Bluetooth AVRCP Next/Prev remain gated by avrcpTrackControlsEnabled
        assertEquals(
            PttMediaSessionController.MediaTransportAction.IGNORE_AVRCP_DISABLED,
            PttMediaSessionController.resolveKeyEventAction(
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                rawInput = RawMediaInput.NEXT,
                pttState = PttState.SPEAKING_TTS,
                mediaPlayerMode = true,
                standalonePlayback = false,
                avrcpTrackControlsEnabled = false,
                isBluetoothCaller = true,
            ),
        )
    }

    @Test
    fun `mediaPlayerActionsFor exposes ACTION_SEEK_TO strictly when seekable`() {
        val seekable = PttMediaSessionController.mediaPlayerActionsFor(seekable = true)
        val nonSeekable = PttMediaSessionController.mediaPlayerActionsFor(seekable = false)

        assertTrue((seekable and PlaybackStateCompat.ACTION_SEEK_TO) != 0L)
        assertFalse((nonSeekable and PlaybackStateCompat.ACTION_SEEK_TO) != 0L)
        assertTrue((nonSeekable and PlaybackStateCompat.ACTION_PLAY_PAUSE) != 0L)
    }
}
