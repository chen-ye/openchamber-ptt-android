package com.openchamber.ptt.ui

import com.openchamber.ptt.network.BridgeReadiness
import com.openchamber.ptt.tts.TtsEngine
import com.openchamber.ptt.tts.VoiceRole
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCatalogRefreshTrackerTest {
    @Test
    fun `auto fetch runs once per server even after error or empty result and explicit refresh retries`() {
        val tracker = GeminiVoiceFetchTracker()
        tracker.onServerObserved(VoiceServerKey("srv1", "http://host1", isSignedIn = true))

        assertTrue(tracker.beginFetch("srv1", hasVoices = false, force = false))
        // Single-flight blocks duplicate concurrent calls (both auto and forced)
        assertFalse(tracker.beginFetch("srv1", hasVoices = false, force = false))
        assertFalse(tracker.beginFetch("srv1", hasVoices = false, force = true))

        assertTrue(tracker.finishFetch("srv1"))
        // After failure/empty response, auto-load must NOT re-trigger for the same server
        assertFalse(tracker.beginFetch("srv1", hasVoices = false, force = false))
        // Explicit user refresh must still retry cleanly
        assertTrue(tracker.beginFetch("srv1", hasVoices = false, force = true))
        assertTrue(tracker.finishFetch("srv1"))
    }

    @Test
    fun `server switch and auth transitions reset auto attempt marker and reject stale results`() {
        val tracker = GeminiVoiceFetchTracker()
        tracker.onServerObserved(VoiceServerKey("srv1", "http://host1", isSignedIn = true))
        assertTrue(tracker.beginFetch("srv1", hasVoices = false, force = false))

        // Switching servers while srv1 is in flight cancels/supersedes srv1
        assertTrue(tracker.onServerObserved(VoiceServerKey("srv2", "http://host2", isSignedIn = true)))
        assertFalse(tracker.shouldApplyResult("srv1"))
        assertTrue(tracker.shouldApplyResult("srv2"))
        assertTrue(tracker.beginFetch("srv2", hasVoices = false, force = false))
        assertFalse(tracker.finishFetch("srv1"))
        assertTrue(tracker.finishFetch("srv2"))

        // Auth clear -> restore on same server resets auto-attempt marker
        assertFalse(tracker.onServerObserved(VoiceServerKey("srv2", "http://host2", isSignedIn = false)))
        assertFalse(tracker.onServerObserved(VoiceServerKey("srv2", "http://host2", isSignedIn = true)))
        assertTrue(tracker.beginFetch("srv2", hasVoices = false, force = false))
    }

    @Test
    fun `onCleared resets auto attempt and in-flight flags`() {
        val tracker = GeminiVoiceFetchTracker()
        tracker.onServerObserved(VoiceServerKey("srv1", "http://host1", isSignedIn = true))
        assertTrue(tracker.beginFetch("srv1", hasVoices = false, force = false))

        tracker.onCleared()
        assertTrue(tracker.beginFetch("srv1", hasVoices = false, force = false))
    }

    @Test
    fun `shouldAutoLoadGeminiVoices only permits auto-load for empty idle GEMINI_BRIDGE`() {
        assertTrue(shouldAutoLoadGeminiVoices(TtsEngine.GEMINI_BRIDGE, geminiVoicesEmpty = true, isLoadingGemini = false))
        assertFalse(shouldAutoLoadGeminiVoices(TtsEngine.GEMINI_BRIDGE, geminiVoicesEmpty = false, isLoadingGemini = false))
        assertFalse(shouldAutoLoadGeminiVoices(TtsEngine.GEMINI_BRIDGE, geminiVoicesEmpty = true, isLoadingGemini = true))
        assertFalse(shouldAutoLoadGeminiVoices(TtsEngine.ANDROID_SYSTEM, geminiVoicesEmpty = true, isLoadingGemini = false))
        assertFalse(shouldAutoLoadGeminiVoices(TtsEngine.MLKIT_GENAI, geminiVoicesEmpty = true, isLoadingGemini = false))
        assertFalse(
            shouldAutoLoadGeminiVoices(
                TtsEngine.GEMINI_BRIDGE,
                geminiVoicesEmpty = true,
                isLoadingGemini = false,
                ttsBridgeReadiness = BridgeReadiness.Unconfigured(),
            ),
        )
        assertFalse(
            shouldAutoLoadGeminiVoices(
                TtsEngine.GEMINI_BRIDGE,
                geminiVoicesEmpty = true,
                isLoadingGemini = false,
                ttsBridgeReadiness = BridgeReadiness.NotInstalled,
            ),
        )
        assertFalse(
            shouldAutoLoadGeminiVoices(
                TtsEngine.GEMINI_BRIDGE,
                geminiVoicesEmpty = true,
                isLoadingGemini = false,
                ttsBridgeReadiness = BridgeReadiness.Checking,
            ),
        )
        assertTrue(
            shouldAutoLoadGeminiVoices(
                TtsEngine.GEMINI_BRIDGE,
                geminiVoicesEmpty = true,
                isLoadingGemini = false,
                ttsBridgeReadiness = BridgeReadiness.Ready(),
            ),
        )
    }

    @Test
    fun `shouldShowGeminiAutoRow hides Auto row for Operator and Cues when bridge is unavailable and no voices are cached`() {
        assertFalse(
            shouldShowGeminiAutoRow(
                activeRole = VoiceRole.AGENT,
                bridgeNoticePresent = false,
                geminiVoicesEmpty = false,
                query = "",
                autoGeminiLabel = "Kore",
            ),
        )
        assertFalse(
            shouldShowGeminiAutoRow(
                activeRole = VoiceRole.OPERATOR,
                bridgeNoticePresent = true,
                geminiVoicesEmpty = true,
                query = "",
                autoGeminiLabel = "Puck",
            ),
        )
        assertFalse(
            shouldShowGeminiAutoRow(
                activeRole = VoiceRole.CUE,
                bridgeNoticePresent = true,
                geminiVoicesEmpty = true,
                query = "",
                autoGeminiLabel = "Zephyr",
            ),
        )
        assertTrue(
            shouldShowGeminiAutoRow(
                activeRole = VoiceRole.OPERATOR,
                bridgeNoticePresent = false,
                geminiVoicesEmpty = true,
                query = "",
                autoGeminiLabel = "Puck",
            ),
        )
        assertTrue(
            shouldShowGeminiAutoRow(
                activeRole = VoiceRole.CUE,
                bridgeNoticePresent = true,
                geminiVoicesEmpty = false,
                query = "zeph",
                autoGeminiLabel = "Zephyr",
            ),
        )
    }
}
