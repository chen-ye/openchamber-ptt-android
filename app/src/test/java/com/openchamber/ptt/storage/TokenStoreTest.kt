package com.openchamber.ptt.storage

import android.content.SharedPreferences
import com.openchamber.ptt.audio.TelecomHangupAction
import com.openchamber.ptt.service.BluetoothCaptureMode
import com.openchamber.ptt.service.ControlPreset
import com.openchamber.ptt.service.ControlSchemeConfig
import com.openchamber.ptt.service.HeadsetTapMode
import com.openchamber.ptt.service.VolumeKeyDraftMode
import com.openchamber.ptt.service.VolumeKeyRecordingMode
import com.openchamber.ptt.tts.AudioCueMode
import com.openchamber.ptt.tts.SpokenDetailLevel
import com.openchamber.ptt.tts.SttEngine
import com.openchamber.ptt.tts.TtsEngine
import com.openchamber.ptt.tts.TtsEngineOption
import com.openchamber.ptt.tts.TtsInputMode
import com.openchamber.ptt.tts.TtsPlaybackMode
import com.openchamber.ptt.tts.VoicePipelineDefaults
import com.openchamber.ptt.tts.VoiceRole
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TokenStoreTest {
    @Test
    fun `empty store returns no servers and null active server`() {
        val store = TokenStore(InMemorySharedPreferences())
        assertTrue(store.getServers().isEmpty())
        assertTrue(store.serversFlow.value.isEmpty())
        assertNull(store.getActiveServer())
        assertNull(store.activeServerIdFlow.value)
        assertEquals(ControlSchemeConfig(), store.controlSchemeFlow.value)
        assertNull(store.getServerUrl())
        assertNull(store.getToken())
        assertNull(store.getPinnedSession())
    }

    @Test
    fun `getTokenForUrl and getDirectoryForUrl distinguish subpath servers on same origin`() {
        val store = TokenStore(InMemorySharedPreferences())
        val srvA = store.upsertServer("https://proxy.example.com/team-a", label = "Team A", token = "tok_a")
        val srvB = store.upsertServer("https://proxy.example.com/team-b", label = "Team B", token = "tok_b")
        store.updatePinnedSession(srvA.id, PinnedSession("s1", "/dir/a", "A"))
        store.updatePinnedSession(srvB.id, PinnedSession("s2", "/dir/b", "B"))

        assertEquals("tok_a", store.getTokenForUrl("https://proxy.example.com/team-a/api/session".toHttpUrl()))
        assertEquals("/dir/a", store.getDirectoryForUrl("https://proxy.example.com/team-a/api/session".toHttpUrl()))

        assertEquals("tok_b", store.getTokenForUrl("https://proxy.example.com/team-b/api/dictation/ws".toHttpUrl()))
        assertEquals("/dir/b", store.getDirectoryForUrl("https://proxy.example.com/team-b/api/dictation/ws".toHttpUrl()))

        assertNull(store.getTokenForUrl("https://proxy.example.com/team-c/api/session".toHttpUrl()))
        assertNull(store.getDirectoryForUrl("https://proxy.example.com/team-c/api/session".toHttpUrl()))
    }

    @Test
    fun `multi-server upsert, switching, 401 isolation, and removal preserve other servers`() {
        val store = TokenStore(InMemorySharedPreferences())
        val wks = store.upsertServer(
            serverUrl = "http://100.64.0.10:14096",
            label = "Workstation",
            token = "tok_wks",
            makeActive = true,
        )
        val home = store.upsertServer(
            serverUrl = "https://server-b.example.ts.net:14096",
            label = "Homelab",
            token = "tok_home",
            makeActive = true,
        )

        assertEquals(2, store.getServers().size)
        assertEquals(2, store.serversFlow.value.size)
        assertEquals(home.id, store.getActiveServer()?.id)
        assertEquals(home.id, store.activeServerIdFlow.value)
        assertEquals("tok_wks", store.getTokenForUrl("http://100.64.0.10:14096/api/session".toHttpUrl()))
        assertEquals("tok_home", store.getTokenForUrl("https://server-b.example.ts.net:14096/api/dictation/ws".toHttpUrl()))

        // Clearing auth on Homelab leaves Workstation signed in
        store.clearAuth(home.id)
        assertNull(store.getServer(home.id)?.token)
        assertEquals("tok_wks", store.getServer(wks.id)?.token)

        // Switching back to Workstation restores active state & pinned session
        val pinned = PinnedSession("ses_w1", "/proj", "Build fix")
        store.updatePinnedSession(wks.id, pinned)
        store.setActiveServer(wks.id)
        assertEquals(wks.id, store.getActiveServer()?.id)
        assertEquals(wks.id, store.activeServerIdFlow.value)
        assertEquals(pinned, store.getPinnedSession())

        // Removing Workstation falls back to Homelab
        store.removeServer(wks.id)
        assertEquals(1, store.getServers().size)
        assertEquals(home.id, store.getActiveServer()?.id)
        assertEquals(home.id, store.activeServerIdFlow.value)
    }

    @Test
    fun `per-server voice override isolates STT and TTS config from global defaults`() {
        val store = TokenStore(InMemorySharedPreferences())
        val srvA = store.upsertServer("http://srv-a:14096", label = "Server A", token = "tok_a")
        val srvB = store.upsertServer("http://srv-b:14096", label = "Server B", token = "tok_b", makeActive = false)

        // Global defaults apply to both initially
        store.saveTtsVoice("Sulafat", customServerId = null)
        store.saveSttEngine(SttEngine.OPENCHAMBER_PARAKEET, customServerId = null)
        assertEquals("Sulafat", store.getEffectiveTtsVoice(srvA.id))
        assertEquals("Sulafat", store.getEffectiveTtsVoice(srvB.id))

        // Customize Server B only via canonical agentRoleOverride
        val customPipeline = listOf(
            TtsEngineOption(TtsEngine.MLKIT_GENAI, enabled = true),
            TtsEngineOption(TtsEngine.ANDROID_SYSTEM, enabled = true),
            TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = false),
        )
        store.setServerVoiceOverride(
            srvB.id,
            ServerVoiceOverride(
                ttsPipeline = customPipeline,
                sttEngine = SttEngine.MLKIT_GENAI_ADVANCED,
                sttFallbackToParakeet = false,
                agentRoleOverride = ServerRoleCloudOverride(
                    geminiVoice = "Puck",
                    openAiVoice = "onyx",
                ),
            ),
        )

        assertEquals("Sulafat", store.getEffectiveTtsVoice(srvA.id))
        assertEquals(SttEngine.OPENCHAMBER_PARAKEET, store.getEffectiveSttEngine(srvA.id))
        assertTrue(store.getEffectiveSttFallbackToParakeet(srvA.id))

        assertEquals("Puck", store.getEffectiveTtsVoice(srvB.id))
        assertEquals("onyx", store.getEffectiveOpenAiTtsVoice(srvB.id))
        assertEquals(SttEngine.MLKIT_GENAI_ADVANCED, store.getEffectiveSttEngine(srvB.id))
        assertFalse(store.getEffectiveSttFallbackToParakeet(srvB.id))
        assertEquals(TtsEngine.MLKIT_GENAI, store.getEffectiveTtsPipeline(srvB.id).first().engine)

        assertEquals(TtsInputMode.SUMMARIZED, store.getEffectiveTtsInputMode(srvA.id))
        assertEquals(TtsInputMode.SUMMARIZED, store.getEffectiveTtsInputMode(srvB.id))

        store.saveTtsInputMode(TtsInputMode.SANITIZED, customServerId = srvB.id)
        assertEquals(TtsInputMode.SUMMARIZED, store.getEffectiveTtsInputMode(srvA.id))
        assertEquals(TtsInputMode.SANITIZED, store.getEffectiveTtsInputMode(srvB.id))

        assertEquals(SpokenDetailLevel.BALANCED, store.getEffectiveSpokenDetailLevel(srvA.id))
        store.saveSpokenDetailLevel(SpokenDetailLevel.DETAILED, customServerId = srvB.id)
        assertEquals(SpokenDetailLevel.BALANCED, store.getEffectiveSpokenDetailLevel(srvA.id))
        assertEquals(SpokenDetailLevel.DETAILED, store.getEffectiveSpokenDetailLevel(srvB.id))

        assertFalse(store.getQuickTurnDirectAnswer())
        assertFalse(store.getEffectiveQuickTurnDirectAnswer(srvA.id))
        assertFalse(store.getEffectiveQuickTurnDirectAnswer(srvB.id))
        store.saveQuickTurnDirectAnswer(true, customServerId = srvB.id)
        assertFalse(store.getEffectiveQuickTurnDirectAnswer(srvA.id))
        assertTrue(store.getEffectiveQuickTurnDirectAnswer(srvB.id))
        store.saveQuickTurnDirectAnswer(true, customServerId = null)
        assertTrue(store.getEffectiveQuickTurnDirectAnswer(srvA.id))
        store.saveQuickTurnDirectAnswer(false, customServerId = srvB.id)
        assertFalse(store.getEffectiveQuickTurnDirectAnswer(srvB.id))
        assertTrue(store.getEffectiveQuickTurnDirectAnswer(srvA.id))

        // Resetting Server B restores global defaults
        store.setServerVoiceOverride(srvB.id, null)
        assertNotNull(store.getServer(srvB.id))
        assertEquals("Sulafat", store.getEffectiveTtsVoice(srvB.id))
        assertEquals(SttEngine.OPENCHAMBER_PARAKEET, store.getEffectiveSttEngine(srvB.id))
        assertEquals(TtsInputMode.SUMMARIZED, store.getEffectiveTtsInputMode(srvB.id))
        assertEquals(SpokenDetailLevel.BALANCED, store.getEffectiveSpokenDetailLevel(srvB.id))
        assertTrue(store.getEffectiveQuickTurnDirectAnswer(srvB.id))
    }

    @Test
    fun `staged drafts persist per session key and clear independently`() {
        val store = TokenStore(InMemorySharedPreferences())
        val keyA = TokenStore.sessionKeyFor("srv1", PinnedSession("ses1", "/repo/a", "Repo A"))
        val keyB = TokenStore.sessionKeyFor("srv1", PinnedSession("ses2", "/repo/b", "Repo B"))

        store.saveStagedDraft(
            StagedDraft(
                sessionKey = keyA,
                rawBursts = listOf("first burst", "second burst"),
                organizedText = "Combined organized prompt.",
                previousOrganizedText = "First draft.",
                updatedAtMs = 12345L,
            ),
        )
        store.saveStagedDraft(
            StagedDraft(
                sessionKey = keyB,
                rawBursts = listOf("other"),
                organizedText = "Other session draft.",
                updatedAtMs = 12346L,
            ),
        )

        val restoredA = store.getStagedDraft(keyA)
        assertNotNull(restoredA)
        assertEquals("Combined organized prompt.", restoredA?.organizedText)
        assertEquals(2, restoredA?.rawBursts?.size)

        store.clearStagedDraft(keyA)
        assertNull(store.getStagedDraft(keyA))
        assertEquals("Other session draft.", store.getStagedDraft(keyB)?.organizedText)
    }

    @Test
    fun `changes flow increments on server, voice, and draft mutations`() {
        val store = TokenStore(InMemorySharedPreferences())
        val initial = store.changes.value
        val srv = store.upsertServer("http://127.0.0.1:4096", token = "tok")
        assertTrue(store.changes.value > initial)

        val afterUpsert = store.changes.value
        store.saveSpokenDetailLevel(SpokenDetailLevel.DETAILED, customServerId = srv.id)
        assertTrue(store.changes.value > afterUpsert)

        val afterVoice = store.changes.value
        store.saveStagedDraft(
            StagedDraft(
                sessionKey = TokenStore.sessionKeyFor(srv.id, PinnedSession("s1", "/tmp", "Demo")),
                rawBursts = listOf("hi"),
                organizedText = "hi",
            ),
        )
        assertTrue(store.changes.value > afterVoice)
    }

    @Test
    fun `state flows update immediately on mutations and persist across cold reload`() {
        val sharedPrefs = InMemorySharedPreferences()
        val store = TokenStore(sharedPrefs)

        val before = store.changes.value
        val srv = store.upsertServer("http://127.0.0.1:4096", token = "tok_shared")
        assertTrue(store.changes.value > before)
        assertEquals(listOf(srv), store.serversFlow.value)
        assertEquals(srv.id, store.activeServerIdFlow.value)

        val afterUpsert = store.changes.value
        store.saveSpokenDetailLevel(SpokenDetailLevel.ESSENTIALS, customServerId = srv.id)
        assertTrue(store.changes.value > afterUpsert)
        assertEquals(SpokenDetailLevel.ESSENTIALS, store.getEffectiveSpokenDetailLevel(srv.id))

        val reloaded = TokenStore(sharedPrefs)
        assertEquals(srv.id, reloaded.activeServerIdFlow.value)
        assertEquals(1, reloaded.serversFlow.value.size)
        assertEquals(SpokenDetailLevel.ESSENTIALS, reloaded.getEffectiveSpokenDetailLevel(srv.id))
    }

    @Test
    fun `migrateStagedDraft moves draft across keys and preserves newer destination draft`() {
        val store = TokenStore(InMemorySharedPreferences())
        val oldKey = TokenStore.sessionKeyFor("srv1", PinnedSession("child_1", "", "Child"))
        val newKey = TokenStore.sessionKeyFor("srv1", PinnedSession("child_1", "/repo/main", "Child"))

        store.saveStagedDraft(
            StagedDraft(
                sessionKey = oldKey,
                rawBursts = listOf("first draft"),
                organizedText = "First draft.",
                updatedAtMs = 100L,
            ),
        )
        assertTrue(store.migrateStagedDraft(oldKey, newKey))
        assertNull(store.getStagedDraft(oldKey))
        val moved = store.getStagedDraft(newKey)
        assertEquals(newKey, moved?.sessionKey)
        assertEquals("First draft.", moved?.organizedText)

        // When destination already holds a newer draft, migration removes oldKey without clobbering newer draft
        store.saveStagedDraft(
            StagedDraft(
                sessionKey = newKey,
                rawBursts = listOf("newer"),
                organizedText = "Newer destination.",
                updatedAtMs = 300L,
            ),
        )
        store.saveStagedDraft(
            StagedDraft(
                sessionKey = oldKey,
                rawBursts = listOf("stale"),
                organizedText = "Stale source.",
                updatedAtMs = 200L,
            ),
        )
        assertTrue(store.migrateStagedDraft(oldKey, newKey))
        assertNull(store.getStagedDraft(oldKey))
        assertEquals("Newer destination.", store.getStagedDraft(newKey)?.organizedText)
    }

    @Test
    fun `reply cursors normalize keys and IDs, persist across reload, and clear independently`() {
        val sharedPrefs = InMemorySharedPreferences()
        val store = TokenStore(sharedPrefs)
        val keyA = TokenStore.sessionKeyFor("srv1", PinnedSession("ses1", "/repo/a", "Repo A"))
        val keyB = TokenStore.sessionKeyFor("srv1", PinnedSession("ses2", "/repo/b", "Repo B"))

        val beforeChange = store.changes.value
        store.saveReplyCursor("   ", SessionReplyCursor(lastHeardMessageId = "msg_ignored", updatedAtMs = 10L))
        assertEquals(beforeChange, store.changes.value)
        assertNull(store.getReplyCursor("   "))

        store.saveReplyCursor(
            "  $keyA  ",
            SessionReplyCursor(
                lastHeardMessageId = "  msg_1  ",
                lastHeardCreatedAtMs = 1000L,
                armedBaselineMessageId = "   ",
                armedBaselineCreatedAtMs = 900L,
                updatedAtMs = 1500L,
            ),
        )
        assertTrue(store.changes.value > beforeChange)

        val restoredA = TokenStore(sharedPrefs).getReplyCursor(" $keyA ")
        assertNotNull(restoredA)
        assertEquals("msg_1", restoredA?.lastHeardMessageId)
        assertEquals(1000L, restoredA?.lastHeardCreatedAtMs)
        assertNull(restoredA?.armedBaselineMessageId)
        assertEquals(900L, restoredA?.armedBaselineCreatedAtMs)
        assertEquals(1500L, restoredA?.updatedAtMs)

        store.saveReplyCursor(
            keyB,
            SessionReplyCursor(
                lastHeardMessageId = "msg_2",
                lastHeardCreatedAtMs = 2000L,
                armedBaselineMessageId = "base_2",
                armedBaselineCreatedAtMs = 1800L,
                updatedAtMs = 2500L,
            ),
        )

        val afterSaveB = store.changes.value
        store.clearReplyCursor(keyA)
        assertTrue(store.changes.value > afterSaveB)
        val reloadedAfterClear = TokenStore(sharedPrefs)
        assertNull(reloadedAfterClear.getReplyCursor(keyA))
        assertEquals("msg_2", reloadedAfterClear.getReplyCursor(keyB)?.lastHeardMessageId)

        // Clearing an absent key does not emit change
        val afterClearA = store.changes.value
        store.clearReplyCursor(keyA)
        assertEquals(afterClearA, store.changes.value)
    }

    @Test
    fun `migrateReplyCursor moves cursor across keys and preserves newer destination cursor`() {
        val sharedPrefs = InMemorySharedPreferences()
        val store = TokenStore(sharedPrefs)
        val oldKey = TokenStore.sessionKeyFor("srv1", PinnedSession("child_1", "", "Child"))
        val newKey = TokenStore.sessionKeyFor("srv1", PinnedSession("child_1", "/repo/main", "Child"))

        assertFalse(store.migrateReplyCursor(oldKey, newKey))
        assertFalse(store.migrateReplyCursor(oldKey, oldKey))
        assertFalse(store.migrateReplyCursor("  ", newKey))

        store.saveReplyCursor(
            oldKey,
            SessionReplyCursor(
                lastHeardMessageId = "msg_old",
                lastHeardCreatedAtMs = 100L,
                armedBaselineMessageId = "base_old",
                armedBaselineCreatedAtMs = 50L,
                updatedAtMs = 150L,
            ),
        )
        assertTrue(store.migrateReplyCursor(" $oldKey ", " $newKey "))
        val reloaded1 = TokenStore(sharedPrefs)
        assertNull(reloaded1.getReplyCursor(oldKey))
        assertEquals("msg_old", reloaded1.getReplyCursor(newKey)?.lastHeardMessageId)

        // Older source replaces nothing when destination cursor is newer
        store.saveReplyCursor(
            newKey,
            SessionReplyCursor(
                lastHeardMessageId = "msg_newer",
                lastHeardCreatedAtMs = 300L,
                updatedAtMs = 350L,
            ),
        )
        store.saveReplyCursor(
            oldKey,
            SessionReplyCursor(
                lastHeardMessageId = "msg_stale",
                lastHeardCreatedAtMs = 200L,
                updatedAtMs = 250L,
            ),
        )
        assertTrue(store.migrateReplyCursor(oldKey, newKey))
        val reloaded2 = TokenStore(sharedPrefs)
        assertNull(reloaded2.getReplyCursor(oldKey))
        assertEquals("msg_newer", reloaded2.getReplyCursor(newKey)?.lastHeardMessageId)

        // Newer source overwrites older destination cursor
        store.saveReplyCursor(
            oldKey,
            SessionReplyCursor(
                lastHeardMessageId = "msg_newest",
                lastHeardCreatedAtMs = 400L,
                updatedAtMs = 450L,
            ),
        )
        assertTrue(store.migrateReplyCursor(oldKey, newKey))
        val reloaded3 = TokenStore(sharedPrefs)
        assertNull(reloaded3.getReplyCursor(oldKey))
        assertEquals("msg_newest", reloaded3.getReplyCursor(newKey)?.lastHeardMessageId)
    }

    @Test
    fun `saveReplyCursor caps stored cursors at 200 by evicting oldest updatedAtMs entries`() {
        val sharedPrefs = InMemorySharedPreferences()
        val store = TokenStore(sharedPrefs)

        for (i in 1..205) {
            store.saveReplyCursor(
                "srv1|ses_$i|/repo",
                SessionReplyCursor(
                    lastHeardMessageId = "msg_$i",
                    lastHeardCreatedAtMs = i.toLong() * 10L,
                    updatedAtMs = i.toLong() * 100L,
                ),
            )
        }

        val reloaded = TokenStore(sharedPrefs)
        for (i in 1..5) {
            assertNull("Expected oldest entry $i to be evicted", reloaded.getReplyCursor("srv1|ses_$i|/repo"))
        }
        for (i in 6..205) {
            assertEquals("msg_$i", reloaded.getReplyCursor("srv1|ses_$i|/repo")?.lastHeardMessageId)
        }

        // Updating an existing entry at capacity keeps all 200 entries
        store.saveReplyCursor(
            "srv1|ses_6|/repo",
            SessionReplyCursor(
                lastHeardMessageId = "msg_6_updated",
                lastHeardCreatedAtMs = 60L,
                updatedAtMs = 99999L,
            ),
        )
        val reloadedAfterUpdate = TokenStore(sharedPrefs)
        assertEquals("msg_6_updated", reloadedAfterUpdate.getReplyCursor("srv1|ses_6|/repo")?.lastHeardMessageId)
        assertEquals("msg_7", reloadedAfterUpdate.getReplyCursor("srv1|ses_7|/repo")?.lastHeardMessageId)
    }

    @Test
    fun `device-scoped hardware and wearable settings default, persist across reload, and notify changes`() {
        val sharedPrefs = InMemorySharedPreferences()
        val store = TokenStore(sharedPrefs)

        assertFalse(store.getUseBluetoothMic())
        assertEquals(BluetoothCaptureMode.CLASSIC_SCO, store.getBluetoothCaptureMode())
        assertEquals(TelecomHangupAction.QUICK_SEND, store.getTelecomHangupAction())
        assertEquals(HeadsetTapMode.MULTI_TAP, store.getHeadsetTapMode())
        assertTrue(store.getAvrcpTrackControlsEnabled())
        assertEquals(VolumeKeyRecordingMode.OFF, store.getVolumeKeyRecordingMode())
        assertEquals(VolumeKeyDraftMode.OFF, store.getVolumeKeyDraftMode())
        assertTrue(store.getMirrorRecordingNotification())

        val v0 = store.changes.value
        store.setVolumeKeyRecordingMode(VolumeKeyRecordingMode.ANY_SEND)
        assertTrue(store.changes.value > v0)
        assertEquals(VolumeKeyRecordingMode.ANY_SEND, store.getVolumeKeyRecordingMode())
        assertEquals(VolumeKeyRecordingMode.ANY_SEND, store.controlSchemeFlow.value.volumeKeyRecordingMode)

        val v1 = store.changes.value
        store.setBluetoothCaptureMode(BluetoothCaptureMode.TELECOM_HFP)
        assertTrue(store.changes.value > v1)
        assertEquals(BluetoothCaptureMode.TELECOM_HFP, store.getBluetoothCaptureMode())

        val v1b = store.changes.value
        store.setTelecomHangupAction(TelecomHangupAction.STAGE_DRAFT)
        assertTrue(store.changes.value > v1b)
        assertEquals(TelecomHangupAction.STAGE_DRAFT, store.getTelecomHangupAction())
        store.setTelecomHangupAction(TelecomHangupAction.SEND_IMMEDIATELY)
        assertEquals(TelecomHangupAction.SEND_IMMEDIATELY, store.getTelecomHangupAction())
        assertEquals(TelecomHangupAction.QUICK_SEND, TelecomHangupAction.fromStorageValue("unknown_value"))

        val v2 = store.changes.value
        store.setMirrorRecordingNotification(false)
        assertTrue(store.changes.value > v2)
        assertFalse(store.getMirrorRecordingNotification())

        store.setUseBluetoothMic(true)
        assertTrue(store.getUseBluetoothMic())
        assertTrue(store.controlSchemeFlow.value.useBluetoothMic)

        store.applyControlPreset(ControlPreset.SHOKZ_SINGLE_TAP)
        val cfg = store.getControlSchemeConfig()
        assertEquals(cfg, store.controlSchemeFlow.value)
        assertEquals(ControlPreset.SHOKZ_SINGLE_TAP, cfg.resolvedPreset)
        assertTrue(cfg.useBluetoothMic)
        assertFalse(cfg.mirrorRecordingNotification)
        assertEquals(BluetoothCaptureMode.TELECOM_HFP, cfg.bluetoothCaptureMode)
        assertEquals(TelecomHangupAction.QUICK_SEND, cfg.telecomHangupAction)
        assertEquals(HeadsetTapMode.SINGLE_ONLY, cfg.headsetTapMode)
        assertFalse(cfg.avrcpTrackControlsEnabled)
        assertEquals(VolumeKeyRecordingMode.SPLIT_SEND_STAGE, cfg.volumeKeyRecordingMode)
        assertEquals(VolumeKeyDraftMode.SEND_AND_DISCARD, cfg.volumeKeyDraftMode)

        // Ensure no legacy boolean shim keys are written
        assertFalse(sharedPrefs.contains("pin_bluetooth_sco"))
        assertFalse(sharedPrefs.contains("volume_key_stop_recording"))
        assertFalse(sharedPrefs.contains("telecom_call_for_recording"))

        // Verify persistence across cold reload
        val reloaded = TokenStore(sharedPrefs)
        assertEquals(cfg, reloaded.getControlSchemeConfig())
        assertEquals(cfg, reloaded.controlSchemeFlow.value)
    }

    @Test
    fun `role voice profiles resolve global vs ServerVoiceOverride while keeping ML Kit and System voices strictly global`() {
        val store = TokenStore(InMemorySharedPreferences())
        val srvA = store.upsertServer("http://srv-a:14096", label = "Server A", token = "tok_a")
        val srvB = store.upsertServer("http://srv-b:14096", label = "Server B", token = "tok_b", makeActive = false)

        // Global single-source-of-truth for AGENT + global extras for OPERATOR & CUE
        store.saveRoleGeminiVoice(VoiceRole.AGENT, "Sulafat")
        store.saveRoleOpenAiVoice(VoiceRole.AGENT, "onyx")
        store.saveRolePreferredEngine(VoiceRole.AGENT, TtsEngine.GEMINI_BRIDGE)
        store.saveRoleKokoroSpeakerId(VoiceRole.AGENT, 2)

        store.saveRolePreferredEngine(VoiceRole.OPERATOR, TtsEngine.OPENAI_CLOUD)
        store.saveRoleGeminiVoice(VoiceRole.OPERATOR, "Charon")
        store.saveRoleOpenAiVoice(VoiceRole.OPERATOR, "sage")
        store.saveRoleKokoroSpeakerId(VoiceRole.OPERATOR, 4)

        store.saveRolePreferredEngine(VoiceRole.CUE, TtsEngine.LOCAL_KOKORO)
        store.saveRoleGeminiVoice(VoiceRole.CUE, "Fenrir")
        store.saveRoleOpenAiVoice(VoiceRole.CUE, "ash")
        store.saveRoleKokoroSpeakerId(VoiceRole.CUE, 7)

        // Device-scoped on-device voices for all 3 roles
        store.setRoleMlKitVoice(VoiceRole.AGENT, "star02")
        store.setRoleMlKitVoice(VoiceRole.OPERATOR, "star04")
        store.setRoleMlKitVoice(VoiceRole.CUE, "star05")
        store.setRoleSystemVoice(VoiceRole.AGENT, "sys-a")
        store.setRoleSystemVoice(VoiceRole.OPERATOR, "sys-b")
        store.setRoleSystemVoice(VoiceRole.CUE, "sys-c")

        assertEquals("Sulafat", store.getTtsVoice())
        assertEquals("onyx", store.getOpenAiTtsVoice())
        assertEquals("star02", store.getMlKitTtsVoice())
        assertEquals("sys-a", store.getSystemTtsVoice())

        val effA = store.getEffectiveRoleVoiceProfiles(srvA.id)
        assertEquals("Sulafat", effA.agent.geminiVoice)
        assertEquals("onyx", effA.agent.openAiVoice)
        assertEquals(TtsEngine.GEMINI_BRIDGE, effA.agent.preferredEngine)
        assertEquals(2, effA.agent.kokoroSpeakerId)
        assertEquals("star02", effA.agent.mlKitVoice)
        assertEquals("sys-a", effA.agent.systemVoice)

        assertEquals(TtsEngine.OPENAI_CLOUD, effA.operator.preferredEngine)
        assertEquals("Charon", effA.operator.geminiVoice)
        assertEquals("sage", effA.operator.openAiVoice)
        assertEquals(4, effA.operator.kokoroSpeakerId)
        assertEquals("star04", effA.operator.mlKitVoice)
        assertEquals("sys-b", effA.operator.systemVoice)

        assertEquals(TtsEngine.LOCAL_KOKORO, effA.cue.preferredEngine)
        assertEquals("Fenrir", effA.cue.geminiVoice)
        assertEquals("ash", effA.cue.openAiVoice)
        assertEquals(7, effA.cue.kokoroSpeakerId)
        assertEquals("star05", effA.cue.mlKitVoice)
        assertEquals("sys-c", effA.cue.systemVoice)

        // Enable Server B cloud override for all 3 roles
        store.setServerVoiceOverride(
            srvB.id,
            ServerVoiceOverride(
                agentRoleOverride = ServerRoleCloudOverride(
                    preferredEngine = TtsEngine.GEMINI_BRIDGE,
                    geminiVoice = "Sulafat",
                    openAiVoice = "onyx",
                    kokoroSpeakerId = 2,
                ),
                operatorRoleOverride = ServerRoleCloudOverride(
                    preferredEngine = TtsEngine.OPENAI_CLOUD,
                    geminiVoice = "Charon",
                    openAiVoice = "sage",
                    kokoroSpeakerId = 4,
                ),
                cueRoleOverride = ServerRoleCloudOverride(
                    preferredEngine = TtsEngine.LOCAL_KOKORO,
                    geminiVoice = "Fenrir",
                    openAiVoice = "ash",
                    kokoroSpeakerId = 7,
                ),
            ),
        )

        // Mutate Server B cloud roles independently of Server A
        store.saveRolePreferredEngine(VoiceRole.AGENT, TtsEngine.OPENAI_CLOUD, customServerId = srvB.id)
        store.saveRoleGeminiVoice(VoiceRole.AGENT, "Zephyr", customServerId = srvB.id)
        store.saveRoleOpenAiVoice(VoiceRole.AGENT, "nova", customServerId = srvB.id)
        store.saveRoleKokoroSpeakerId(VoiceRole.AGENT, 9, customServerId = srvB.id)

        store.saveRolePreferredEngine(VoiceRole.OPERATOR, TtsEngine.GEMINI_BRIDGE, customServerId = srvB.id)
        store.saveRoleGeminiVoice(VoiceRole.OPERATOR, null, customServerId = srvB.id)
        store.saveRoleOpenAiVoice(VoiceRole.OPERATOR, "coral", customServerId = srvB.id)

        store.saveRolePreferredEngine(VoiceRole.CUE, TtsEngine.GEMINI_BRIDGE, customServerId = srvB.id)
        store.saveRoleGeminiVoice(VoiceRole.CUE, "Leda", customServerId = srvB.id)
        store.saveRoleKokoroSpeakerId(VoiceRole.CUE, 11, customServerId = srvB.id)

        // Server A remains untouched
        val effAAfter = store.getEffectiveRoleVoiceProfiles(srvA.id)
        assertEquals("Sulafat", effAAfter.agent.geminiVoice)
        assertEquals("Charon", effAAfter.operator.geminiVoice)
        assertEquals("Fenrir", effAAfter.cue.geminiVoice)

        // Server B reflects per-server cloud overrides + keeps global ML Kit & System voices
        val effB = store.getEffectiveRoleVoiceProfiles(srvB.id)
        assertEquals("Zephyr", store.getEffectiveTtsVoice(srvB.id))
        assertEquals("nova", store.getEffectiveOpenAiTtsVoice(srvB.id))
        assertEquals(TtsEngine.OPENAI_CLOUD, effB.agent.preferredEngine)
        assertEquals("Zephyr", effB.agent.geminiVoice)
        assertEquals("nova", effB.agent.openAiVoice)
        assertEquals(9, effB.agent.kokoroSpeakerId)
        assertEquals("star02", effB.agent.mlKitVoice)
        assertEquals("sys-a", effB.agent.systemVoice)

        assertEquals(TtsEngine.GEMINI_BRIDGE, effB.operator.preferredEngine)
        assertNull(effB.operator.geminiVoice)
        assertEquals("coral", effB.operator.openAiVoice)
        assertEquals(4, effB.operator.kokoroSpeakerId)
        assertEquals("star04", effB.operator.mlKitVoice)
        assertEquals("sys-b", effB.operator.systemVoice)

        assertEquals(TtsEngine.GEMINI_BRIDGE, effB.cue.preferredEngine)
        assertEquals("Leda", effB.cue.geminiVoice)
        assertEquals("ash", effB.cue.openAiVoice)
        assertEquals(11, effB.cue.kokoroSpeakerId)
        assertEquals("star05", effB.cue.mlKitVoice)
        assertEquals("sys-c", effB.cue.systemVoice)

        // Updating global ML Kit & System voices reflects on Server B even with ServerVoiceOverride active
        store.setRoleMlKitVoice(VoiceRole.OPERATOR, "star08")
        store.setRoleSystemVoice(VoiceRole.CUE, "sys-z")
        val effBGlobalDevice = store.getEffectiveRoleVoiceProfiles(srvB.id)
        assertEquals("star08", effBGlobalDevice.operator.mlKitVoice)
        assertEquals("sys-z", effBGlobalDevice.cue.systemVoice)
    }

    @Test
    fun `clearing per-server AGENT override resets to Kore and alloy instead of inheriting global agent`() {
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs)
        val srvA = store.upsertServer("http://srv-a:14096", label = "Server A", token = "tok_a")
        val srvB = store.upsertServer("http://srv-b:14096", label = "Server B", token = "tok_b", makeActive = false)

        // Configure distinct non-default global AGENT voices
        store.saveRoleGeminiVoice(VoiceRole.AGENT, "Sulafat")
        store.saveRoleOpenAiVoice(VoiceRole.AGENT, "onyx")
        store.saveRolePreferredEngine(VoiceRole.AGENT, TtsEngine.GEMINI_BRIDGE)
        store.saveRoleKokoroSpeakerId(VoiceRole.AGENT, 3)

        // Enable Server B override with custom AGENT cloud voices
        store.setServerVoiceOverride(
            srvB.id,
            ServerVoiceOverride(
                agentRoleOverride = ServerRoleCloudOverride(
                    preferredEngine = TtsEngine.OPENAI_CLOUD,
                    geminiVoice = "Zephyr",
                    openAiVoice = "nova",
                    kokoroSpeakerId = 7,
                ),
            ),
        )

        // Clearing Server B AGENT Gemini & OpenAI voices resets to Kore / alloy (not global Sulafat / onyx)
        store.saveRoleGeminiVoice(VoiceRole.AGENT, null, customServerId = srvB.id)
        store.saveRoleOpenAiVoice(VoiceRole.AGENT, null, customServerId = srvB.id)

        val effB = store.getEffectiveRoleVoiceProfiles(srvB.id)
        assertEquals(TokenStore.DEFAULT_TTS_VOICE, effB.agent.geminiVoice)
        assertEquals(VoicePipelineDefaults.DEFAULT_OPENAI_VOICE, effB.agent.openAiVoice)
        assertEquals(TokenStore.DEFAULT_TTS_VOICE, store.getEffectiveTtsVoice(srvB.id))
        assertEquals(VoicePipelineDefaults.DEFAULT_OPENAI_VOICE, store.getEffectiveOpenAiTtsVoice(srvB.id))
        assertEquals(TtsEngine.OPENAI_CLOUD, effB.agent.preferredEngine)
        assertEquals(7, effB.agent.kokoroSpeakerId)

        // Server A continues inheriting global Sulafat / onyx
        val effA = store.getEffectiveRoleVoiceProfiles(srvA.id)
        assertEquals("Sulafat", effA.agent.geminiVoice)
        assertEquals("onyx", effA.agent.openAiVoice)
        assertEquals("Sulafat", store.getEffectiveTtsVoice(srvA.id))
        assertEquals("onyx", store.getEffectiveOpenAiTtsVoice(srvA.id))

        // Cold reload preserves the cleared per-server AGENT reset
        val reloaded = TokenStore(prefs)
        assertEquals(TokenStore.DEFAULT_TTS_VOICE, reloaded.getEffectiveRoleVoiceProfiles(srvB.id).agent.geminiVoice)
        assertEquals(VoicePipelineDefaults.DEFAULT_OPENAI_VOICE, reloaded.getEffectiveRoleVoiceProfiles(srvB.id).agent.openAiVoice)
        assertEquals(TokenStore.DEFAULT_TTS_VOICE, reloaded.getEffectiveTtsVoice(srvB.id))
        assertEquals(VoicePipelineDefaults.DEFAULT_OPENAI_VOICE, reloaded.getEffectiveOpenAiTtsVoice(srvB.id))

        // Disabling Server B override restores global inheritance
        store.setServerVoiceOverride(srvB.id, null)
        assertEquals("Sulafat", store.getEffectiveRoleVoiceProfiles(srvB.id).agent.geminiVoice)
        assertEquals("onyx", store.getEffectiveRoleVoiceProfiles(srvB.id).agent.openAiVoice)
    }

    @Test
    fun `audioCueMode defaults to HYBRID and resolves global vs ServerVoiceOverride`() {
        val store = TokenStore(InMemorySharedPreferences())
        val srvA = store.upsertServer("http://srv-a:14096", label = "A", token = "tok_a")
        val srvB = store.upsertServer("http://srv-b:14096", label = "B", token = "tok_b", makeActive = false)

        assertEquals(AudioCueMode.HYBRID, store.getAudioCueMode())
        assertEquals(AudioCueMode.HYBRID, store.getEffectiveAudioCueMode(srvA.id))

        store.saveAudioCueMode(AudioCueMode.VOCAL)
        assertEquals(AudioCueMode.VOCAL, store.getAudioCueMode())
        assertEquals(AudioCueMode.VOCAL, store.getEffectiveAudioCueMode(srvA.id))
        assertEquals(AudioCueMode.VOCAL, store.getEffectiveAudioCueMode(srvB.id))

        store.saveAudioCueMode(AudioCueMode.TONES, customServerId = srvB.id)
        assertEquals(AudioCueMode.VOCAL, store.getEffectiveAudioCueMode(srvA.id))
        assertEquals(AudioCueMode.TONES, store.getEffectiveAudioCueMode(srvB.id))
    }

    @Test
    fun `ttsPlaybackMode defaults to MEDIA_PLAYER and resolves global vs ServerVoiceOverride across reloads`() {
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs)
        val srvA = store.upsertServer("http://srv-a:14096", label = "A", token = "tok_a")
        val srvB = store.upsertServer("http://srv-b:14096", label = "B", token = "tok_b", makeActive = false)

        assertEquals(TtsPlaybackMode.MEDIA_PLAYER, store.getTtsPlaybackMode())
        assertEquals(TtsPlaybackMode.MEDIA_PLAYER, store.getEffectiveTtsPlaybackMode(srvA.id))

        store.saveTtsPlaybackMode(TtsPlaybackMode.DUCK_MUSIC)
        assertEquals(TtsPlaybackMode.DUCK_MUSIC, store.getTtsPlaybackMode())
        assertEquals(TtsPlaybackMode.DUCK_MUSIC, store.getEffectiveTtsPlaybackMode(srvA.id))
        assertEquals(TtsPlaybackMode.DUCK_MUSIC, store.getEffectiveTtsPlaybackMode(srvB.id))

        store.saveTtsPlaybackMode(TtsPlaybackMode.MEDIA_PLAYER, customServerId = srvB.id)
        assertEquals(TtsPlaybackMode.DUCK_MUSIC, store.getEffectiveTtsPlaybackMode(srvA.id))
        assertEquals(TtsPlaybackMode.MEDIA_PLAYER, store.getEffectiveTtsPlaybackMode(srvB.id))

        val reloaded = TokenStore(prefs)
        assertEquals(TtsPlaybackMode.DUCK_MUSIC, reloaded.getEffectiveTtsPlaybackMode(srvA.id))
        assertEquals(TtsPlaybackMode.MEDIA_PLAYER, reloaded.getEffectiveTtsPlaybackMode(srvB.id))
    }

    @Test
    fun `reads serve from in-memory snapshot without re-reading SharedPreferences after init`() {
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs)
        val srv = store.upsertServer("https://host.example.com/app", label = "Host", token = "tok_1")
        val session = PinnedSession("ses_1", "/repo", "Main")
        store.updatePinnedSession(srv.id, session)
        val sessionKey = TokenStore.sessionKeyFor(srv.id, session)
        store.saveStagedDraft(StagedDraft(sessionKey = sessionKey, rawBursts = listOf("hello"), organizedText = "Hello"))
        store.saveReplyCursor(sessionKey, SessionReplyCursor(lastHeardMessageId = "m1", updatedAtMs = 10L))
        store.setUseBluetoothMic(true)
        store.getOrCreateInstallId()

        prefs.resetReadCount()

        repeat(10) {
            assertEquals(1, store.getServers().size)
            assertEquals(srv.id, store.getActiveServer()?.id)
            assertEquals(srv.id, store.getServer(srv.id)?.id)
            assertEquals("tok_1", store.getTokenForUrl("https://host.example.com/app/api/session".toHttpUrl()))
            assertEquals("/repo", store.getDirectoryForUrl("https://host.example.com/app/api/session".toHttpUrl()))
            assertTrue(store.getControlSchemeConfig().useBluetoothMic)
            assertEquals(TokenStore.DEFAULT_TTS_VOICE, store.getEffectiveTtsVoice(srv.id))
            assertEquals(VoicePipelineDefaults.DEFAULT_OPENAI_VOICE, store.getEffectiveOpenAiTtsVoice(srv.id))
            assertEquals(TokenStore.DEFAULT_TTS_VOICE, store.getEffectiveRoleVoiceProfiles(srv.id).agent.geminiVoice)
            assertEquals(TtsInputMode.SUMMARIZED, store.getEffectiveTtsInputMode(srv.id))
            assertEquals(SpokenDetailLevel.BALANCED, store.getEffectiveSpokenDetailLevel(srv.id))
            assertEquals(SttEngine.OPENCHAMBER_PARAKEET, store.getEffectiveSttEngine(srv.id))
            assertEquals(AudioCueMode.HYBRID, store.getEffectiveAudioCueMode(srv.id))
            assertEquals("Hello", store.getStagedDraft(sessionKey)?.organizedText)
            assertEquals("m1", store.getReplyCursor(sessionKey)?.lastHeardMessageId)
            assertTrue(store.getOrCreateInstallId().isNotBlank())
        }

        assertEquals("Expected zero SharedPreferences reads after init", 0, prefs.readCount)
    }

    @Test
    fun `concurrent multi-threaded mutations preserve every server, auth, pinned session, voice override, and reply cursor update`() {
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs)
        val count = 20

        val authServers = (0 until count).map { i ->
            store.upsertServer("http://auth-$i.example:14096", label = "Auth $i", token = "tok_auth_$i", makeActive = false)
        }
        val pinServers = (0 until count).map { i ->
            store.upsertServer("http://pin-$i.example:14096", label = "Pin $i", token = "tok_pin_$i", makeActive = false)
        }
        val voiceServers = (0 until count).map { i ->
            store.upsertServer("http://voice-$i.example:14096", label = "Voice $i", token = "tok_voice_$i", makeActive = false)
        }
        val migratePairs = (0 until count).map { i ->
            val oldKey = "srv|mig_$i|"
            val newKey = "srv|mig_$i|/repo/$i"
            store.saveReplyCursor(
                oldKey,
                SessionReplyCursor(lastHeardMessageId = "mig_msg_$i", updatedAtMs = (i + 1).toLong()),
            )
            oldKey to newKey
        }

        val startGate = CountDownLatch(1)
        val errors = ConcurrentLinkedQueue<Throwable>()

        fun worker(name: String, block: () -> Unit): Thread = Thread({
            try {
                startGate.await(5, TimeUnit.SECONDS)
                block()
            } catch (t: Throwable) {
                errors.add(t)
            }
        }, name)

        val threads = listOf(
            worker("upsert") {
                for (i in 0 until count) {
                    store.upsertServer(
                        serverUrl = "http://new-$i.example:14096",
                        label = "New $i",
                        token = "tok_new_$i",
                        makeActive = false,
                    )
                }
            },
            worker("clearAuth") {
                for (srv in authServers) {
                    store.clearAuth(srv.id)
                }
            },
            worker("updatePinned") {
                pinServers.forEachIndexed { i, srv ->
                    store.updatePinnedSession(srv.id, PinnedSession("ses_$i", "/dir/$i", "Title $i"))
                }
            },
            worker("voiceOverride") {
                voiceServers.forEachIndexed { i, srv ->
                    store.setServerVoiceOverride(
                        srv.id,
                        ServerVoiceOverride(
                            spokenDetailLevel = SpokenDetailLevel.DETAILED,
                            agentRoleOverride = ServerRoleCloudOverride(
                                geminiVoice = "Voice_$i",
                                openAiVoice = "nova",
                            ),
                        ),
                    )
                }
            },
            worker("saveCursor") {
                for (i in 0 until count) {
                    store.saveReplyCursor(
                        "srv|saved_$i|/repo",
                        SessionReplyCursor(lastHeardMessageId = "saved_msg_$i", updatedAtMs = 1_000L + i),
                    )
                }
            },
            worker("migrateCursor") {
                for ((oldKey, newKey) in migratePairs) {
                    assertTrue(store.migrateReplyCursor(oldKey, newKey))
                }
            },
        )

        threads.forEach { it.start() }
        startGate.countDown()
        threads.forEach { thread ->
            thread.join(10_000L)
            assertFalse("Worker ${thread.name} timed out", thread.isAlive)
        }

        assertTrue("Unexpected worker errors: $errors", errors.isEmpty())

        val reloaded = TokenStore(prefs)
        val expectedServerCount = count * 4
        assertEquals(expectedServerCount, store.getServers().size)
        assertEquals(store.getServers(), store.serversFlow.value)
        assertEquals(store.getActiveServer()?.id, store.activeServerIdFlow.value)
        assertEquals(expectedServerCount, reloaded.getServers().size)
        assertTrue(store.changes.value > 0L)

        for (i in 0 until count) {
            assertEquals("tok_new_$i", reloaded.getTokenForUrl("http://new-$i.example:14096/api/session".toHttpUrl()))
        }
        for (srv in authServers) {
            assertNull("Expected clearAuth preserved for ${srv.id}", reloaded.getServer(srv.id)?.token)
        }
        pinServers.forEachIndexed { i, srv ->
            assertEquals(PinnedSession("ses_$i", "/dir/$i", "Title $i"), reloaded.getServer(srv.id)?.lastPinnedSession)
        }
        voiceServers.forEachIndexed { i, srv ->
            assertEquals(SpokenDetailLevel.DETAILED, reloaded.getEffectiveSpokenDetailLevel(srv.id))
            assertEquals("Voice_$i", reloaded.getEffectiveTtsVoice(srv.id))
            assertEquals("nova", reloaded.getEffectiveOpenAiTtsVoice(srv.id))
        }
        for (i in 0 until count) {
            assertEquals("saved_msg_$i", reloaded.getReplyCursor("srv|saved_$i|/repo")?.lastHeardMessageId)
        }
        migratePairs.forEachIndexed { i, (oldKey, newKey) ->
            assertNull(reloaded.getReplyCursor(oldKey))
            assertEquals("mig_msg_$i", reloaded.getReplyCursor(newKey)?.lastHeardMessageId)
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        private val reads = AtomicInteger(0)

        val readCount: Int
            get() = reads.get()

        fun resetReadCount() {
            reads.set(0)
        }

        override fun getAll(): MutableMap<String, *> = synchronized(map) { LinkedHashMap(map) }
        override fun getString(key: String?, defValue: String?): String? = synchronized(map) {
            reads.incrementAndGet()
            (map[key] as? String) ?: defValue
        }
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = synchronized(map) {
            reads.incrementAndGet()
            (map[key] as? MutableSet<String>) ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = synchronized(map) {
            reads.incrementAndGet()
            (map[key] as? Int) ?: defValue
        }
        override fun getLong(key: String?, defValue: Long): Long = synchronized(map) {
            reads.incrementAndGet()
            (map[key] as? Long) ?: defValue
        }
        override fun getFloat(key: String?, defValue: Float): Float = synchronized(map) {
            reads.incrementAndGet()
            (map[key] as? Float) ?: defValue
        }
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = synchronized(map) {
            reads.incrementAndGet()
            (map[key] as? Boolean) ?: defValue
        }
        override fun contains(key: String?): Boolean = synchronized(map) { map.containsKey(key) }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = REMOVE_SENTINEL
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                synchronized(map) {
                    if (clearAll) map.clear()
                    for ((k, v) in pending) {
                        if (v === REMOVE_SENTINEL || v == null) {
                            map.remove(k)
                        } else {
                            map[k] = v
                        }
                    }
                }
            }
        }

        private object REMOVE_SENTINEL
    }
}
