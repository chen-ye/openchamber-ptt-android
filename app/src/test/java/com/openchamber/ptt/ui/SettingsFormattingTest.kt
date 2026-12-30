package com.openchamber.ptt.ui

import com.openchamber.ptt.audio.CuePackWarmState
import com.openchamber.ptt.network.BridgeReadiness
import com.openchamber.ptt.session.SessionKind
import com.openchamber.ptt.session.SessionSummary
import com.openchamber.ptt.tts.TtsCacheStats
import com.openchamber.ptt.tts.TtsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsFormattingTest {
    @Test
    fun `formatCueWarmStatus covers warming, cached, and idle states`() {
        assertEquals(
            "Warming vocal cues: 5/18…",
            formatCueWarmStatus(
                CuePackWarmState(
                    isWarming = true,
                    warmedCount = 5,
                    totalCount = 18,
                    engine = TtsEngine.GEMINI_BRIDGE,
                    voiceId = "Zephyr",
                ),
            ),
        )
        assertEquals(
            "Vocal cues cached: 18/18 (Gemini · Zephyr)",
            formatCueWarmStatus(
                CuePackWarmState(
                    isWarming = false,
                    warmedCount = 18,
                    totalCount = 18,
                    engine = TtsEngine.GEMINI_BRIDGE,
                    voiceId = "Zephyr",
                ),
            ),
        )
        assertEquals(
            "Vocal cues warm automatically when armed",
            formatCueWarmStatus(
                CuePackWarmState(
                    isWarming = false,
                    warmedCount = 0,
                    totalCount = 18,
                    engine = TtsEngine.GEMINI_BRIDGE,
                    voiceId = "Zephyr",
                ),
            ),
        )
    }

    @Test
    fun `formatTtsCacheStats covers empty, singular, and plural stats`() {
        assertEquals(
            "Empty · summaries and synthesized audio are cached for instant offline re-reads",
            formatTtsCacheStats(TtsCacheStats(0, 0L, 0, 0L)),
        )
        assertEquals(
            "1.5 MB · 1 summary · 1 audio clip",
            formatTtsCacheStats(
                TtsCacheStats(
                    textEntries = 1,
                    textBytes = 1024L,
                    audioEntries = 1,
                    audioBytes = (1.5 * 1024 * 1024).toLong() - 1024L,
                ),
            ),
        )
        assertEquals(
            "12.3 MB · 4 summaries · 22 audio clips",
            formatTtsCacheStats(
                TtsCacheStats(
                    textEntries = 4,
                    textBytes = 4_096L,
                    audioEntries = 22,
                    audioBytes = (12.3 * 1024 * 1024).toLong() - 4_096L,
                ),
            ),
        )
    }

    @Test
    fun `formatGeminiEngineRowSubtitle uses plain-language readiness without port jargon`() {
        val ready = formatGeminiEngineRowSubtitle("Kore", BridgeReadiness.Ready("gemini-tts"), isConnected = true)
        assertEquals("Default: Kore · Ready · Cloud neural voices", ready)
        assertFalse(ready.contains("4005"))

        assertEquals(
            "Default: Kore · Checking…",
            formatGeminiEngineRowSubtitle("Kore", BridgeReadiness.Checking, isConnected = true),
        )
        assertEquals(
            "Default: Kore · Not installed on server",
            formatGeminiEngineRowSubtitle("Kore", BridgeReadiness.NotInstalled, isConnected = true),
        )
        assertEquals(
            "Default: Kore · Disabled on server",
            formatGeminiEngineRowSubtitle("Kore", BridgeReadiness.Disabled(), isConnected = true),
        )
        assertEquals(
            "Default: Kore · Needs setup on server",
            formatGeminiEngineRowSubtitle("Kore", BridgeReadiness.Unconfigured("missing targetUrl"), isConnected = true),
        )
        assertEquals(
            "Default: Kore · Cloud neural voices",
            formatGeminiEngineRowSubtitle("Kore", BridgeReadiness.NotInstalled, isConnected = false),
        )
    }

    @Test
    fun `decisions and tts bridge notices stay quiet when healthy and surface issues clearly`() {
        assertNull(formatTtsBridgeSettingsNotice(BridgeReadiness.Ready()))
        assertNull(formatTtsBridgeSettingsNotice(BridgeReadiness.Checking))
        assertNotNull(formatTtsBridgeSettingsNotice(BridgeReadiness.Unconfigured("missing targetUrl")))
        val ttsErrorNotice = formatTtsBridgeSettingsNotice(BridgeReadiness.Error("timeout"))
        assertNotNull(ttsErrorNotice)
        assertTrue(ttsErrorNotice!!.contains("fall back", ignoreCase = true))
        assertEquals(SettingsNoticeTone.ERROR, ttsBridgeNoticeTone(BridgeReadiness.ServiceFailed()))
        assertEquals(SettingsNoticeTone.WARNING, ttsBridgeNoticeTone(BridgeReadiness.Unconfigured()))

        assertEquals("Quick-turn routing: Ready · gemini-decision-2", formatDecisionsBridgeStatusLine(BridgeReadiness.Ready("gemini-decision-2")))
        assertEquals("Quick-turn routing: Ready", formatDecisionsBridgeStatusLine(BridgeReadiness.Ready()))
        assertEquals("Checking quick-turn routing…", formatDecisionsBridgeStatusLine(BridgeReadiness.Checking))
        assertNull(formatDecisionsBridgeStatusLine(BridgeReadiness.NotInstalled))

        assertNull(formatDecisionsBridgeNotice(BridgeReadiness.Ready("gemini-decision-2")))
        val routingMissingNotice = formatDecisionsBridgeNotice(BridgeReadiness.NotInstalled)
        assertNotNull(routingMissingNotice)
        assertTrue(routingMissingNotice!!.startsWith("Quick-turn routing"))
        assertFalse(routingMissingNotice.contains("Decision Bridge"))
        val routingErrorNotice = formatDecisionsBridgeNotice(BridgeReadiness.Error("timeout"))
        assertNotNull(routingErrorNotice)
        assertTrue(routingErrorNotice!!.contains("quick-turn routing", ignoreCase = true))
        assertTrue(routingErrorNotice.contains("straight to your session", ignoreCase = true))
        assertEquals(SettingsNoticeTone.INFO, decisionsBridgeNoticeTone(BridgeReadiness.NotInstalled, directAnswerEnabled = false))
        assertEquals(SettingsNoticeTone.WARNING, decisionsBridgeNoticeTone(BridgeReadiness.NotInstalled, directAnswerEnabled = true))
        assertEquals(SettingsNoticeTone.ERROR, decisionsBridgeNoticeTone(BridgeReadiness.ServiceFailed(), directAnswerEnabled = false))
    }

    @Test
    fun `voice picker bridge notice covers actionable failure states only`() {
        assertNull(formatVoicePickerBridgeNotice(BridgeReadiness.Unknown))
        assertNull(formatVoicePickerBridgeNotice(BridgeReadiness.Checking))
        assertNull(formatVoicePickerBridgeNotice(BridgeReadiness.Ready()))
        assertNotNull(formatVoicePickerBridgeNotice(BridgeReadiness.NotInstalled))
        assertNotNull(formatVoicePickerBridgeNotice(BridgeReadiness.Disabled()))
        assertNotNull(formatVoicePickerBridgeNotice(BridgeReadiness.Unconfigured()))
        assertNotNull(formatVoicePickerBridgeNotice(BridgeReadiness.ServiceFailed()))
    }

    @Test
    fun `session picker Hub reach badge and state description format semantic states`() {
        assertNull(formatHubReachIssue(null))
        assertNull(formatHubReachIssue("direct"))
        assertNull(formatHubReachIssue("online"))
        assertEquals(HubReachIssue("Unreachable", isError = true), formatHubReachIssue("unreachable"))
        assertEquals(HubReachIssue("Refused", isError = true), formatHubReachIssue("refused"))
        assertEquals(HubReachIssue("Needs update", isError = false), formatHubReachIssue("needs_update"))

        assertNull(formatSessionRowStateDescription(selected = false, isUnread = false, isUnreadWithError = false, reachIssueLabel = null))
        assertEquals(
            "Selected, unread, failed, unreachable",
            formatSessionRowStateDescription(selected = true, isUnread = true, isUnreadWithError = true, reachIssueLabel = "Unreachable"),
        )
        assertEquals(
            "Not selected, needs update",
            formatSessionRowStateDescription(selected = false, isUnread = false, isUnreadWithError = false, reachIssueLabel = "Needs update"),
        )
        assertEquals(
            "Not selected, archived",
            formatSessionRowStateDescription(
                selected = false,
                isUnread = false,
                isUnreadWithError = false,
                reachIssueLabel = null,
                statusLabel = "Archived",
            ),
        )
    }

    @Test
    fun `session picker child kinds, root status labels, and nested count descriptions format accurately`() {
        val sub = SessionSummary(id = "ses_12345678", title = "Sub", directory = "/repo", kind = SessionKind.SUBAGENT)
        val squad = SessionSummary(id = "ses_abcdef12", title = "Squad", directory = "/repo", kind = SessionKind.SQUAD_WORKER)
        val doneSquad = squad.copy(id = "ses_done1234", isCompletedSquad = true)
        val ownWork = SessionSummary(id = "ses_own12345", title = "Own", directory = "/repo", kind = SessionKind.OWN_WORK)
        val workflow = SessionSummary(id = "ses_wf123456", title = "WF", directory = "/repo", kind = SessionKind.WORKFLOW_AGENT)
        val archivedChild = sub.copy(id = "ses_arch1234", isArchived = true)

        assertEquals("Subagent · 12345678", formatSessionChildSubtitle(sub))
        assertEquals("Squad · abcdef12", formatSessionChildSubtitle(squad))
        assertEquals("Completed squad · done1234", formatSessionChildSubtitle(doneSquad))
        assertEquals("Child · own12345", formatSessionChildSubtitle(ownWork))
        assertEquals("Workflow · wf123456", formatSessionChildSubtitle(workflow))
        assertEquals("Archived · arch1234", formatSessionChildSubtitle(archivedChild))

        assertEquals("1 subagent", formatNestedChildrenDescription(listOf(sub)))
        assertEquals("2 subagents", formatNestedChildrenDescription(listOf(sub, sub)))
        assertEquals("1 squad worker", formatNestedChildrenDescription(listOf(squad)))
        assertEquals("2 squad workers", formatNestedChildrenDescription(listOf(squad, doneSquad)))
        assertEquals("1 child session", formatNestedChildrenDescription(listOf(ownWork)))
        assertEquals("2 child sessions", formatNestedChildrenDescription(listOf(ownWork, ownWork)))
        assertEquals("1 workflow agent", formatNestedChildrenDescription(listOf(workflow)))
        assertEquals("3 nested", formatNestedChildrenDescription(listOf(squad, ownWork, sub)))

        assertNull(formatSessionRootStatusLabel(SessionSummary(id = "r1", title = "Normal", directory = "/repo")))
        assertEquals("Failed", formatSessionRootStatusLabel(SessionSummary(id = "r2", title = "Fail", directory = "/repo", isUnread = true, isUnreadWithError = true)))
        assertEquals("Archived", formatSessionRootStatusLabel(SessionSummary(id = "r3", title = "Arch", directory = "/repo", isArchived = true)))
        assertEquals("Squad run", formatSessionRootStatusLabel(SessionSummary(id = "r4", title = "Run", directory = "/repo", kind = SessionKind.SQUAD_WORKER, isSessionlessRun = true)))
        assertEquals("Workflow run", formatSessionRootStatusLabel(SessionSummary(id = "r5", title = "Run", directory = "/repo", kind = SessionKind.WORKFLOW_AGENT, isSessionlessRun = true)))
        assertEquals("Completed squad", formatSessionRootStatusLabel(SessionSummary(id = "r6", title = "Done", directory = "/repo", kind = SessionKind.SQUAD_WORKER, isCompletedSquad = true)))
    }
}
