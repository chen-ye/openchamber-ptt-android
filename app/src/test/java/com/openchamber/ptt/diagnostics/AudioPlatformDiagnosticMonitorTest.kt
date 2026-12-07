package com.openchamber.ptt.diagnostics

import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AudioPlatformDiagnosticMonitorTest {
    @Test
    fun `resolveEffectiveBtHeadsetState returns null when profileState is null`() {
        val result = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = null,
            currentLabel = "SCO Connected (OpenRun Pro (..12:34))",
            lastDeviceLabel = "OpenRun Pro (..12:34)",
            lastScoState = BluetoothHeadset.STATE_AUDIO_CONNECTED,
        )

        assertNull(result)
    }

    @Test
    fun `resolveEffectiveBtHeadsetState preserves Connected device label on STATE_CONNECTED refresh`() {
        val withTrackedDevice = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "CONNECTED",
            lastDeviceLabel = "OpenRun Pro (..12:34)",
            lastScoState = null,
        )
        assertEquals("Connected (OpenRun Pro (..12:34))", withTrackedDevice)

        val statelessFromCurrent = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "Connected (OpenRun Pro (..12:34))",
            lastDeviceLabel = null,
            lastScoState = null,
        )
        assertEquals("Connected (OpenRun Pro (..12:34))", statelessFromCurrent)
    }

    @Test
    fun `resolveEffectiveBtHeadsetState preserves SCO Connected across tracked and stateless refreshes`() {
        val tracked = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "Connected (OpenRun Pro (..12:34))",
            lastDeviceLabel = "OpenRun Pro (..12:34)",
            lastScoState = BluetoothHeadset.STATE_AUDIO_CONNECTED,
        )
        assertEquals("SCO Connected (OpenRun Pro (..12:34))", tracked)

        val stateless = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "SCO Connected (OpenRun Pro (..12:34))",
            lastDeviceLabel = null,
            lastScoState = null,
        )
        assertEquals("SCO Connected (OpenRun Pro (..12:34))", stateless)

        val bareSco = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "Unknown",
            lastDeviceLabel = null,
            lastScoState = BluetoothHeadset.STATE_AUDIO_CONNECTED,
        )
        assertEquals("SCO Connected", bareSco)

        val enrichedBareSco = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "SCO Connected",
            lastDeviceLabel = "Pixel Buds (..AB:CD)",
            lastScoState = null,
        )
        assertEquals("SCO Connected (Pixel Buds (..AB:CD))", enrichedBareSco)
    }

    @Test
    fun `resolveEffectiveBtHeadsetState preserves SCO Connecting across tracked and stateless refreshes`() {
        val tracked = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "CONNECTED",
            lastDeviceLabel = "OpenRun Pro (..12:34)",
            lastScoState = BluetoothHeadset.STATE_AUDIO_CONNECTING,
        )
        assertEquals("SCO Connecting (OpenRun Pro (..12:34))", tracked)

        val stateless = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "SCO Connecting (OpenRun Pro (..12:34))",
            lastDeviceLabel = null,
            lastScoState = null,
        )
        assertEquals("SCO Connecting (OpenRun Pro (..12:34))", stateless)

        val bareScoConnecting = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "Unknown",
            lastDeviceLabel = null,
            lastScoState = BluetoothHeadset.STATE_AUDIO_CONNECTING,
        )
        assertEquals("SCO Connecting", bareScoConnecting)
    }

    @Test
    fun `resolveEffectiveBtHeadsetState transitions from SCO back to Connected when SCO disconnects`() {
        val withTrackedDevice = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "SCO Connected (OpenRun Pro (..12:34))",
            lastDeviceLabel = "OpenRun Pro (..12:34)",
            lastScoState = BluetoothHeadset.STATE_AUDIO_DISCONNECTED,
        )
        assertEquals("Connected (OpenRun Pro (..12:34))", withTrackedDevice)

        val extractedFromCurrent = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "SCO Connected (OpenRun Pro (..12:34))",
            lastDeviceLabel = null,
            lastScoState = BluetoothHeadset.STATE_AUDIO_DISCONNECTED,
        )
        assertEquals("Connected (OpenRun Pro (..12:34))", extractedFromCurrent)

        val noDeviceKnown = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "SCO Connected",
            lastDeviceLabel = null,
            lastScoState = BluetoothHeadset.STATE_AUDIO_DISCONNECTED,
        )
        assertEquals("CONNECTED", noDeviceKnown)
    }

    @Test
    fun `resolveEffectiveBtHeadsetState replaces stale SCO label when a different device connects`() {
        val switchedDevice = AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
            profileState = BluetoothProfile.STATE_CONNECTED,
            currentLabel = "SCO Connected (Old Headset (..11:22))",
            lastDeviceLabel = "New Headset (..33:44)",
            lastScoState = null,
        )
        assertEquals("Connected (New Headset (..33:44))", switchedDevice)
    }

    @Test
    fun `resolveEffectiveBtHeadsetState falls back to bare CONNECTED when no device or SCO detail is known`() {
        assertEquals(
            "CONNECTED",
            AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
                profileState = BluetoothProfile.STATE_CONNECTED,
                currentLabel = "Unknown",
                lastDeviceLabel = null,
                lastScoState = null,
            ),
        )
        assertEquals(
            "CONNECTED",
            AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
                profileState = BluetoothProfile.STATE_CONNECTED,
                currentLabel = "DISCONNECTED",
                lastDeviceLabel = "   ",
                lastScoState = null,
            ),
        )
        assertEquals(
            "CONNECTED",
            AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
                profileState = BluetoothProfile.STATE_CONNECTED,
                currentLabel = "Permission needed",
                lastDeviceLabel = null,
                lastScoState = null,
            ),
        )
    }

    @Test
    fun `resolveEffectiveBtHeadsetState returns DISCONNECTED and transitional states regardless of cached SCO state`() {
        assertEquals(
            "DISCONNECTED",
            AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
                profileState = BluetoothProfile.STATE_DISCONNECTED,
                currentLabel = "SCO Connected (OpenRun Pro (..12:34))",
                lastDeviceLabel = "OpenRun Pro (..12:34)",
                lastScoState = BluetoothHeadset.STATE_AUDIO_CONNECTED,
            ),
        )
        assertEquals(
            "CONNECTING",
            AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
                profileState = BluetoothProfile.STATE_CONNECTING,
                currentLabel = "DISCONNECTED",
                lastDeviceLabel = null,
                lastScoState = null,
            ),
        )
        assertEquals(
            "DISCONNECTING",
            AudioPlatformDiagnosticMonitor.resolveEffectiveBtHeadsetState(
                profileState = BluetoothProfile.STATE_DISCONNECTING,
                currentLabel = "Connected (OpenRun Pro (..12:34))",
                lastDeviceLabel = "OpenRun Pro (..12:34)",
                lastScoState = null,
            ),
        )
    }

    @Test
    fun `recordForegroundKeyEventData records expected foreground key schema`() {
        val buffer = AudioDebugBuffer(maxEntries = 10)
        buffer.updateLiveStatus { it.copy(pttState = "ARMED_IDLE") }

        val withDevice = AudioPlatformDiagnosticMonitor.recordForegroundKeyEventData(
            keyCodeName = "KEYCODE_VOLUME_UP",
            actionLabel = "DOWN",
            repeatCount = 2,
            deviceName = "  Shokz OpenRun Pro  ",
            buffer = buffer,
        )
        assertEquals(AudioDebugCategory.FOREGROUND_KEY, withDevice.category)
        assertEquals("KEYCODE_VOLUME_UP", withDevice.event)
        assertEquals(AudioDebugOutcome.ACCEPTED, withDevice.outcome)
        assertEquals("ARMED_IDLE", withDevice.pttState)
        assertEquals(
            mapOf(
                "action" to "DOWN",
                "repeatCount" to "2",
                "device" to "Shokz OpenRun Pro",
            ),
            withDevice.details,
        )

        val withoutDevice = AudioPlatformDiagnosticMonitor.recordForegroundKeyEventData(
            keyCodeName = "KEYCODE_HEADSETHOOK",
            actionLabel = "UP",
            repeatCount = 0,
            deviceName = "   ",
            buffer = buffer,
        )
        assertEquals(AudioDebugCategory.FOREGROUND_KEY, withoutDevice.category)
        assertEquals("KEYCODE_HEADSETHOOK", withoutDevice.event)
        assertEquals(AudioDebugOutcome.ACCEPTED, withoutDevice.outcome)
        assertEquals(mapOf("action" to "UP", "repeatCount" to "0"), withoutDevice.details)
        assertFalse(withoutDevice.details.containsKey("device"))
        assertEquals(2, buffer.entries.value.size)
    }
}
