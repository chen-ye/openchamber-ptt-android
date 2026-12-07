package com.openchamber.ptt.service

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import com.openchamber.ptt.diagnostics.AudioDebugOutcome

internal fun parseDiagnosticOutcome(outcome: String): AudioDebugOutcome = when (outcome.uppercase()) {
    "ACCEPTED" -> AudioDebugOutcome.ACCEPTED
    "IGNORED" -> AudioDebugOutcome.IGNORED
    "DROPPED" -> AudioDebugOutcome.DROPPED
    "ERROR" -> AudioDebugOutcome.ERROR
    else -> AudioDebugOutcome.STATE_CHANGE
}

internal fun keyActionName(action: Int): String = when (action) {
    KeyEvent.ACTION_DOWN -> "ACTION_DOWN"
    KeyEvent.ACTION_UP -> "ACTION_UP"
    else -> "ACTION_$action"
}

internal fun focusChangeName(focusChange: Int): String = when (focusChange) {
    AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
    AudioManager.AUDIOFOCUS_LOSS -> "LOSS"
    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "LOSS_TRANSIENT_CAN_DUCK"
    else -> focusChange.toString()
}

internal fun playbackStateName(state: Int): String = when (state) {
    PlaybackStateCompat.STATE_PLAYING -> "STATE_PLAYING"
    PlaybackStateCompat.STATE_PAUSED -> "STATE_PAUSED"
    PlaybackStateCompat.STATE_STOPPED -> "STATE_STOPPED"
    PlaybackStateCompat.STATE_NONE -> "NONE"
    else -> "STATE($state)"
}

internal fun audioSourceLabel(source: Int): String = when (source) {
    MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
    MediaRecorder.AudioSource.MIC -> "MIC"
    MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
    MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
    MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
    else -> "SOURCE($source)"
}

internal fun audioDeviceTypeLabel(type: Int): String = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
    AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
    AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
    AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
    else -> "DEV($type)"
}
