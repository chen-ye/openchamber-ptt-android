package com.openchamber.ptt.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.openchamber.ptt.audio.TelecomHangupAction
import com.openchamber.ptt.network.OpenChamberHttp
import com.openchamber.ptt.service.BluetoothCaptureMode
import com.openchamber.ptt.service.ControlPreset
import com.openchamber.ptt.service.ControlSchemeConfig
import com.openchamber.ptt.service.HeadsetTapMode
import com.openchamber.ptt.service.VolumeKeyDraftMode
import com.openchamber.ptt.service.VolumeKeyRecordingMode
import com.openchamber.ptt.tts.AudioCueMode
import com.openchamber.ptt.tts.RoleVoiceAssignment
import com.openchamber.ptt.tts.RoleVoiceProfileMap
import com.openchamber.ptt.tts.SpokenDetailLevel
import com.openchamber.ptt.tts.SttEngine
import com.openchamber.ptt.tts.TtsEngine
import com.openchamber.ptt.tts.TtsEngineOption
import com.openchamber.ptt.tts.TtsInputMode
import com.openchamber.ptt.tts.TtsPlaybackMode
import com.openchamber.ptt.tts.VoicePipelineDefaults
import com.openchamber.ptt.tts.VoiceRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

@Serializable
data class PinnedSession(
    val sessionId: String,
    val directory: String,
    val title: String,
)

@Serializable
data class StagedDraft(
    val sessionKey: String,
    val rawBursts: List<String> = emptyList(),
    val organizedText: String = "",
    val previousOrganizedText: String? = null,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class SessionReplyCursor(
    val lastHeardMessageId: String? = null,
    val lastHeardCreatedAtMs: Long = 0L,
    val armedBaselineMessageId: String? = null,
    val armedBaselineCreatedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class ServerRoleCloudOverride(
    val preferredEngine: TtsEngine? = null,
    val geminiVoice: String? = null,
    val openAiVoice: String? = null,
    val kokoroSpeakerId: Int? = null,
)

@Serializable
data class ServerVoiceOverride(
    val ttsPipeline: List<TtsEngineOption>? = null,
    val ttsInputMode: TtsInputMode? = null,
    val ttsPlaybackMode: TtsPlaybackMode? = null,
    val spokenDetailLevel: SpokenDetailLevel? = null,
    val sttEngine: SttEngine? = null,
    val sttFallbackToParakeet: Boolean? = null,
    val quickTurnDirectAnswer: Boolean? = null,
    val quickTranscriptCleanup: Boolean? = null,
    val audioCueMode: AudioCueMode? = null,
    val agentRoleOverride: ServerRoleCloudOverride? = null,
    val operatorRoleOverride: ServerRoleCloudOverride? = null,
    val cueRoleOverride: ServerRoleCloudOverride? = null,
)

internal fun RoleVoiceAssignment.toServerCloudOverride(): ServerRoleCloudOverride =
    ServerRoleCloudOverride(
        preferredEngine = preferredEngine,
        geminiVoice = geminiVoice?.trim()?.takeIf { it.isNotBlank() },
        openAiVoice = openAiVoice?.trim()?.takeIf { it.isNotBlank() },
        kokoroSpeakerId = kokoroSpeakerId,
    )

@Serializable
data class ServerProfile(
    val id: String,
    val label: String,
    val serverUrl: String,
    val token: String? = null,
    val lastPinnedSession: PinnedSession? = null,
    val voiceOverride: ServerVoiceOverride? = null,
) {
    val displayLabel: String
        get() = label.trim().ifEmpty { deriveServerLabel(serverUrl) }

    val isSignedIn: Boolean
        get() = !token.isNullOrBlank()

    companion object {
        fun deriveServerLabel(serverUrl: String): String {
            val normalized = OpenChamberHttp.normalizeBaseUrl(serverUrl)
            val parsed = normalized.toHttpUrlOrNull() ?: return normalized.ifBlank { "Server" }
            val host = parsed.host
            val shortHost = host.substringBefore('.').takeIf {
                it.isNotBlank() && !host.all { ch -> ch.isDigit() || ch == '.' || ch == ':' }
            } ?: host
            return shortHost
        }
    }
}

/**
 * Single-writer persistence store backed by [EncryptedSharedPreferences] with lock-free in-memory
 * snapshots. Production callers must obtain the process-wide instance via [getInstance]; unit tests
 * may construct an instance directly with an in-memory [SharedPreferences].
 */
class TokenStore(
    private val prefs: SharedPreferences,
    private val json: Json = DefaultJson,
) {
    private data class GlobalVoiceSnapshot(
        val ttsVoice: String,
        val mlKitTtsVoice: String?,
        val openAiTtsVoice: String,
        val systemTtsVoice: String?,
        val rawRoleProfiles: RoleVoiceProfileMap,
        val ttsPipeline: List<TtsEngineOption>,
        val ttsInputMode: TtsInputMode,
        val ttsPlaybackMode: TtsPlaybackMode,
        val spokenDetailLevel: SpokenDetailLevel,
        val sttEngine: SttEngine,
        val sttFallbackToParakeet: Boolean,
        val quickTurnDirectAnswer: Boolean,
        val quickTranscriptCleanup: Boolean,
        val audioCueMode: AudioCueMode,
    )

    private data class StoreSnapshot(
        val commitSeq: Long,
        val servers: List<ServerProfile>,
        val activeServerId: String?,
        val controlScheme: ControlSchemeConfig,
        val globalVoice: GlobalVoiceSnapshot,
        val stagedDrafts: Map<String, StagedDraft>,
        val replyCursors: Map<String, SessionReplyCursor>,
    )

    private val storeLock = Any()

    @Volatile
    private var snapshot: StoreSnapshot

    @Volatile
    private var cachedInstallId: String?

    private val _changes = MutableStateFlow(0L)
    val changes: StateFlow<Long> = _changes.asStateFlow()

    private val _serversFlow: MutableStateFlow<List<ServerProfile>>
    val serversFlow: StateFlow<List<ServerProfile>>

    private val _activeServerIdFlow: MutableStateFlow<String?>
    val activeServerIdFlow: StateFlow<String?>

    private val _controlSchemeFlow: MutableStateFlow<ControlSchemeConfig>
    val controlSchemeFlow: StateFlow<ControlSchemeConfig>

    init {
        val initial = loadInitialSnapshot()
        snapshot = initial
        cachedInstallId = prefs.getString(KEY_INSTALL_ID, null)?.takeIf { it.isNotBlank() }
        _serversFlow = MutableStateFlow(initial.servers)
        serversFlow = _serversFlow.asStateFlow()
        _activeServerIdFlow = MutableStateFlow(initial.activeServerId)
        activeServerIdFlow = _activeServerIdFlow.asStateFlow()
        _controlSchemeFlow = MutableStateFlow(initial.controlScheme)
        controlSchemeFlow = _controlSchemeFlow.asStateFlow()
    }

    private fun loadInitialSnapshot(): StoreSnapshot {
        val servers = prefs.getString(KEY_SERVERS, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { json.decodeFromString<List<ServerProfile>>(raw) }.getOrDefault(emptyList()) }
            ?: emptyList()
        val storedActiveId = prefs.getString(KEY_ACTIVE_SERVER_ID, null)?.takeIf { it.isNotBlank() }
        val activeServerId = storedActiveId?.takeIf { id -> servers.any { it.id == id } }
            ?: servers.firstOrNull()?.id

        val controlScheme = ControlSchemeConfig(
            useBluetoothMic = prefs.getBoolean(KEY_USE_BLUETOOTH_MIC, false),
            bluetoothCaptureMode = BluetoothCaptureMode.fromStorageValue(
                prefs.getString(KEY_BLUETOOTH_CAPTURE_MODE, null),
            ),
            telecomHangupAction = TelecomHangupAction.fromStorageValue(
                prefs.getString(KEY_TELECOM_HANGUP_ACTION, null),
            ),
            headsetTapMode = HeadsetTapMode.fromStorageValue(
                prefs.getString(KEY_HEADSET_TAP_MODE, null),
            ),
            avrcpTrackControlsEnabled = prefs.getBoolean(KEY_AVRCP_TRACK_CONTROLS_ENABLED, true),
            volumeKeyRecordingMode = VolumeKeyRecordingMode.fromStorageValue(
                prefs.getString(KEY_VOLUME_KEY_RECORDING_MODE, null),
            ),
            volumeKeyDraftMode = VolumeKeyDraftMode.fromStorageValue(
                prefs.getString(KEY_VOLUME_KEY_DRAFT_MODE, null),
            ),
            mirrorRecordingNotification = prefs.getBoolean(KEY_MIRROR_RECORDING_NOTIFICATION, true),
        )

        val rawRoleProfiles = prefs.getString(KEY_ROLE_VOICE_PROFILES, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { json.decodeFromString<RoleVoiceProfileMap>(raw) }.getOrNull() }
            ?.let(::sanitizeRawRoleProfiles)
            ?: RoleVoiceProfileMap()

        val ttsPipeline = prefs.getString(KEY_TTS_PIPELINE, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { json.decodeFromString<List<TtsEngineOption>>(raw) }.getOrNull() }
            ?.let(VoicePipelineDefaults::normalizeTtsPipeline)
            ?: VoicePipelineDefaults.defaultTtsPipeline

        val globalVoice = GlobalVoiceSnapshot(
            ttsVoice = prefs.getString(KEY_TTS_VOICE, null)?.trim()?.takeIf { it.isNotBlank() }
                ?: DEFAULT_TTS_VOICE,
            mlKitTtsVoice = prefs.getString(KEY_MLKIT_TTS_VOICE, null)?.trim()?.takeIf { it.isNotBlank() },
            openAiTtsVoice = prefs.getString(KEY_OPENAI_TTS_VOICE, null)?.trim()?.takeIf { it.isNotBlank() }
                ?: VoicePipelineDefaults.DEFAULT_OPENAI_VOICE,
            systemTtsVoice = prefs.getString(KEY_SYSTEM_TTS_VOICE, null)?.trim()?.takeIf { it.isNotBlank() },
            rawRoleProfiles = rawRoleProfiles,
            ttsPipeline = ttsPipeline,
            ttsInputMode = prefs.getString(KEY_TTS_INPUT_MODE, null)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { TtsInputMode.valueOf(raw) }.getOrDefault(TtsInputMode.SUMMARIZED) }
                ?: TtsInputMode.SUMMARIZED,
            ttsPlaybackMode = prefs.getString(KEY_TTS_PLAYBACK_MODE, null)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { TtsPlaybackMode.valueOf(raw) }.getOrDefault(TtsPlaybackMode.DEFAULT) }
                ?: TtsPlaybackMode.DEFAULT,
            spokenDetailLevel = prefs.getString(KEY_SPOKEN_DETAIL_LEVEL, null)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { SpokenDetailLevel.valueOf(raw) }.getOrDefault(SpokenDetailLevel.BALANCED) }
                ?: SpokenDetailLevel.BALANCED,
            sttEngine = prefs.getString(KEY_STT_ENGINE, null)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { SttEngine.valueOf(raw) }.getOrDefault(SttEngine.OPENCHAMBER_PARAKEET) }
                ?: SttEngine.OPENCHAMBER_PARAKEET,
            sttFallbackToParakeet = prefs.getBoolean(KEY_STT_FALLBACK_PARAKEET, true),
            quickTurnDirectAnswer = prefs.getBoolean(KEY_QUICK_TURN_DIRECT_ANSWER, false),
            quickTranscriptCleanup = prefs.getBoolean(KEY_QUICK_TRANSCRIPT_CLEANUP, false),
            audioCueMode = prefs.getString(KEY_AUDIO_CUE_MODE, null)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { AudioCueMode.valueOf(raw) }.getOrDefault(AudioCueMode.HYBRID) }
                ?: AudioCueMode.HYBRID,
        )

        val stagedDrafts = prefs.getString(KEY_STAGED_DRAFTS, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { json.decodeFromString<Map<String, StagedDraft>>(raw) }.getOrDefault(emptyMap()) }
            ?: emptyMap()

        val replyCursors = prefs.getString(KEY_REPLY_CURSORS, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { json.decodeFromString<Map<String, SessionReplyCursor>>(raw) }.getOrDefault(emptyMap()) }
            ?: emptyMap()

        return StoreSnapshot(
            commitSeq = 0L,
            servers = servers,
            activeServerId = activeServerId,
            controlScheme = controlScheme,
            globalVoice = globalVoice,
            stagedDrafts = stagedDrafts,
            replyCursors = replyCursors,
        )
    }

    private inline fun <R> mutateLocked(
        block: (current: StoreSnapshot) -> Pair<StoreSnapshot?, R>,
    ): R {
        val committed: StoreSnapshot?
        val result: R
        synchronized(storeLock) {
            val (next, ret) = block(snapshot)
            result = ret
            if (next != null) {
                val stamped = next.copy(commitSeq = snapshot.commitSeq + 1L)
                snapshot = stamped
                committed = stamped
            } else {
                committed = null
            }
        }
        if (committed != null) {
            publishLatestSnapshot()
        }
        return result
    }

    private fun publishLatestSnapshot() {
        // Publish outside storeLock so StateFlow collectors never execute under the write lock.
        // Re-check commitSeq after publishing so concurrent writers cannot regress flows to stale state.
        while (true) {
            val latest = snapshot
            _serversFlow.value = latest.servers
            _activeServerIdFlow.value = latest.activeServerId
            _controlSchemeFlow.value = latest.controlScheme
            _changes.update { cur -> maxOf(cur, latest.commitSeq) }
            if (snapshot.commitSeq == latest.commitSeq) return
        }
    }

    private inline fun <T> effectiveSetting(
        serverId: String?,
        overridePick: (ServerVoiceOverride) -> T?,
        globalPick: (GlobalVoiceSnapshot) -> T,
    ): T {
        val snap = snapshot
        val override = serverId?.let { id -> snap.servers.firstOrNull { it.id == id }?.voiceOverride }
        return override?.let(overridePick) ?: globalPick(snap.globalVoice)
    }

    private inline fun updateSetting(
        customServerId: String?,
        globalSave: () -> Unit,
        overrideUpdate: (ServerVoiceOverride) -> ServerVoiceOverride,
    ) {
        if (customServerId == null) {
            globalSave()
            return
        }
        mutateLocked { current ->
            val idx = current.servers.indexOfFirst { it.id == customServerId }
            if (idx < 0) return@mutateLocked null to Unit
            val cur = current.servers[idx].voiceOverride ?: ServerVoiceOverride()
            setServerVoiceOverrideLocked(current, idx, overrideUpdate(cur)) to Unit
        }
    }

    fun getServers(): List<ServerProfile> = snapshot.servers

    fun getActiveServer(): ServerProfile? {
        val snap = snapshot
        if (snap.servers.isEmpty()) return null
        return snap.servers.firstOrNull { it.id == snap.activeServerId } ?: snap.servers.first()
    }

    fun getServer(serverId: String): ServerProfile? =
        snapshot.servers.firstOrNull { it.id == serverId }

    fun getServerForUrl(url: HttpUrl): ServerProfile? {
        val targetOrigin = OpenChamberHttp.canonicalOrigin(url)
        val targetPath = url.encodedPath.trimEnd('/')
        return snapshot.servers
            .mapNotNull { profile ->
                val parsed = OpenChamberHttp.normalizeBaseUrl(profile.serverUrl).toHttpUrlOrNull()
                    ?: return@mapNotNull null
                if (!OpenChamberHttp.canonicalOrigin(parsed).equals(targetOrigin, ignoreCase = true)) {
                    return@mapNotNull null
                }
                val basePath = parsed.encodedPath.trimEnd('/')
                val matchesPath = basePath.isEmpty() ||
                    targetPath == basePath ||
                    targetPath.startsWith("$basePath/")
                if (!matchesPath) return@mapNotNull null
                profile to basePath.length
            }
            .maxByOrNull { it.second }
            ?.first
    }

    fun getTokenForUrl(url: HttpUrl): String? =
        getServerForUrl(url)?.token?.takeIf { it.isNotBlank() }

    fun getDirectoryForUrl(url: HttpUrl): String? =
        getServerForUrl(url)?.lastPinnedSession?.directory?.takeIf { it.isNotBlank() }

    fun upsertServer(
        serverUrl: String,
        label: String? = null,
        token: String? = null,
        makeActive: Boolean = true,
    ): ServerProfile {
        val normalizedUrl = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        val cleanToken = token?.trim()?.takeIf { it.isNotBlank() }
        val cleanLabel = label?.trim()?.takeIf { it.isNotBlank() }

        return mutateLocked { current ->
            val existingList = current.servers.toMutableList()
            val matchIndex = existingList.indexOfFirst {
                urlsMatch(it.serverUrl, normalizedUrl)
            }
            val updatedProfile = if (matchIndex >= 0) {
                val prev = existingList[matchIndex]
                prev.copy(
                    serverUrl = normalizedUrl,
                    label = cleanLabel ?: prev.label.ifBlank { ServerProfile.deriveServerLabel(normalizedUrl) },
                    token = cleanToken ?: prev.token,
                ).also { existingList[matchIndex] = it }
            } else {
                ServerProfile(
                    id = UUID.randomUUID().toString(),
                    label = cleanLabel ?: ServerProfile.deriveServerLabel(normalizedUrl),
                    serverUrl = normalizedUrl,
                    token = cleanToken,
                ).also { existingList += it }
            }

            val next = writeServersLocked(
                current = current,
                servers = existingList,
                activeId = if (makeActive) updatedProfile.id else current.activeServerId,
            )
            next to updatedProfile
        }
    }

    fun setActiveServer(serverId: String): ServerProfile? =
        mutateLocked { current ->
            val target = current.servers.firstOrNull { it.id == serverId }
                ?: return@mutateLocked null to null
            prefs.edit().putString(KEY_ACTIVE_SERVER_ID, target.id).apply()
            current.copy(activeServerId = target.id) to target
        }

    fun updateServerLabel(serverId: String, label: String): ServerProfile? =
        mutateLocked { current ->
            val servers = current.servers.toMutableList()
            val idx = servers.indexOfFirst { it.id == serverId }
            if (idx < 0) return@mutateLocked null to null
            val cur = servers[idx]
            val nextProfile = cur.copy(label = label.trim().ifBlank { ServerProfile.deriveServerLabel(cur.serverUrl) })
            servers[idx] = nextProfile
            writeServersLocked(current, servers, activeId = current.activeServerId) to nextProfile
        }

    fun updatePinnedSession(serverId: String, session: PinnedSession?) {
        mutateLocked { current ->
            val servers = current.servers.toMutableList()
            val idx = servers.indexOfFirst { it.id == serverId }
            if (idx < 0) return@mutateLocked null to Unit
            servers[idx] = servers[idx].copy(lastPinnedSession = session)
            writeServersLocked(current, servers, activeId = current.activeServerId) to Unit
        }
    }

    fun clearAuth(serverId: String) {
        mutateLocked { current ->
            val servers = current.servers.toMutableList()
            val idx = servers.indexOfFirst { it.id == serverId }
            if (idx < 0) return@mutateLocked null to Unit
            servers[idx] = servers[idx].copy(token = null)
            writeServersLocked(current, servers, activeId = current.activeServerId) to Unit
        }
    }

    fun removeServer(serverId: String) {
        mutateLocked { current ->
            val servers = current.servers.toMutableList()
            val removed = servers.removeAll { it.id == serverId }
            if (!removed) return@mutateLocked null to Unit
            val nextActiveId = if (current.activeServerId == serverId) {
                servers.firstOrNull { it.isSignedIn }?.id ?: servers.firstOrNull()?.id
            } else {
                current.activeServerId
            }
            writeServersLocked(current, servers, activeId = nextActiveId) to Unit
        }
    }

    private fun normalizeRoleCloudOverride(ov: ServerRoleCloudOverride): ServerRoleCloudOverride =
        ov.copy(
            geminiVoice = ov.geminiVoice?.trim()?.takeIf { it.isNotBlank() },
            openAiVoice = ov.openAiVoice?.trim()?.takeIf { it.isNotBlank() },
        )

    private fun setServerVoiceOverrideLocked(
        current: StoreSnapshot,
        idx: Int,
        override: ServerVoiceOverride?,
    ): StoreSnapshot {
        val normalized = override?.let { ov ->
            ov.copy(
                ttsPipeline = ov.ttsPipeline?.let { VoicePipelineDefaults.normalizeTtsPipeline(it) },
                agentRoleOverride = ov.agentRoleOverride?.let(::normalizeRoleCloudOverride),
                operatorRoleOverride = ov.operatorRoleOverride?.let(::normalizeRoleCloudOverride),
                cueRoleOverride = ov.cueRoleOverride?.let(::normalizeRoleCloudOverride),
            )
        }
        val servers = current.servers.toMutableList()
        servers[idx] = servers[idx].copy(voiceOverride = normalized)
        return writeServersLocked(current, servers, activeId = current.activeServerId)
    }

    fun setServerVoiceOverride(serverId: String, override: ServerVoiceOverride?) {
        mutateLocked { current ->
            val idx = current.servers.indexOfFirst { it.id == serverId }
            if (idx < 0) return@mutateLocked null to Unit
            setServerVoiceOverrideLocked(current, idx, override) to Unit
        }
    }

    fun getServerUrl(): String? = getActiveServer()?.serverUrl?.takeIf { it.isNotBlank() }

    fun getToken(): String? = getActiveServer()?.token?.takeIf { it.isNotBlank() }

    fun getPinnedSession(): PinnedSession? = getActiveServer()?.lastPinnedSession

    fun getTtsVoice(): String = snapshot.globalVoice.ttsVoice

    fun setTtsVoice(voice: String?) {
        val cleaned = voice?.trim()?.takeIf { it.isNotBlank() }
        mutateLocked { current ->
            prefs.edit().apply {
                if (cleaned == null) remove(KEY_TTS_VOICE) else putString(KEY_TTS_VOICE, cleaned)
            }.apply()
            current.copy(
                globalVoice = current.globalVoice.copy(ttsVoice = cleaned ?: DEFAULT_TTS_VOICE),
            ) to Unit
        }
    }

    fun getEffectiveTtsVoice(serverId: String? = getActiveServer()?.id): String =
        effectiveSetting(
            serverId = serverId,
            overridePick = { override ->
                override.agentRoleOverride?.let { agentCloud ->
                    agentCloud.geminiVoice?.takeIf(String::isNotBlank) ?: DEFAULT_TTS_VOICE
                }
            },
            globalPick = { it.ttsVoice },
        )

    fun saveTtsVoice(voice: String?, customServerId: String? = null) =
        saveRoleGeminiVoice(VoiceRole.AGENT, voice, customServerId)

    fun getMlKitTtsVoice(): String? = snapshot.globalVoice.mlKitTtsVoice

    fun setMlKitTtsVoice(voiceName: String?) {
        val cleaned = voiceName?.trim()?.takeIf { it.isNotBlank() }
        mutateLocked { current ->
            prefs.edit().apply {
                if (cleaned == null) remove(KEY_MLKIT_TTS_VOICE) else putString(KEY_MLKIT_TTS_VOICE, cleaned)
            }.apply()
            current.copy(
                globalVoice = current.globalVoice.copy(mlKitTtsVoice = cleaned),
            ) to Unit
        }
    }

    fun getOpenAiTtsVoice(): String = snapshot.globalVoice.openAiTtsVoice

    fun setOpenAiTtsVoice(voice: String?) {
        val cleaned = voice?.trim()?.takeIf { it.isNotBlank() }
        mutateLocked { current ->
            prefs.edit().apply {
                if (cleaned == null) remove(KEY_OPENAI_TTS_VOICE) else putString(KEY_OPENAI_TTS_VOICE, cleaned)
            }.apply()
            current.copy(
                globalVoice = current.globalVoice.copy(
                    openAiTtsVoice = cleaned ?: VoicePipelineDefaults.DEFAULT_OPENAI_VOICE,
                ),
            ) to Unit
        }
    }

    fun getEffectiveOpenAiTtsVoice(serverId: String? = getActiveServer()?.id): String =
        effectiveSetting(
            serverId = serverId,
            overridePick = { override ->
                override.agentRoleOverride?.let { agentCloud ->
                    agentCloud.openAiVoice?.takeIf(String::isNotBlank)
                        ?: VoicePipelineDefaults.DEFAULT_OPENAI_VOICE
                }
            },
            globalPick = { it.openAiTtsVoice },
        )

    fun saveOpenAiTtsVoice(voice: String?, customServerId: String? = null) =
        saveRoleOpenAiVoice(VoiceRole.AGENT, voice, customServerId)

    fun getSystemTtsVoice(): String? = snapshot.globalVoice.systemTtsVoice

    fun setSystemTtsVoice(voiceName: String?) {
        val cleaned = voiceName?.trim()?.takeIf { it.isNotBlank() }
        mutateLocked { current ->
            prefs.edit().apply {
                if (cleaned == null) remove(KEY_SYSTEM_TTS_VOICE) else putString(KEY_SYSTEM_TTS_VOICE, cleaned)
            }.apply()
            current.copy(
                globalVoice = current.globalVoice.copy(systemTtsVoice = cleaned),
            ) to Unit
        }
    }

    private fun normalizeAssignment(a: RoleVoiceAssignment): RoleVoiceAssignment =
        a.copy(
            geminiVoice = a.geminiVoice?.trim()?.takeIf { it.isNotBlank() },
            openAiVoice = a.openAiVoice?.trim()?.takeIf { it.isNotBlank() },
            mlKitVoice = a.mlKitVoice?.trim()?.takeIf { it.isNotBlank() },
            systemVoice = a.systemVoice?.trim()?.takeIf { it.isNotBlank() },
        )

    private fun sanitizeRawRoleProfiles(profiles: RoleVoiceProfileMap): RoleVoiceProfileMap =
        RoleVoiceProfileMap(
            agent = RoleVoiceAssignment(
                preferredEngine = profiles.agent.preferredEngine,
                kokoroSpeakerId = profiles.agent.kokoroSpeakerId,
            ),
            operator = normalizeAssignment(profiles.operator),
            cue = normalizeAssignment(profiles.cue),
        )

    private fun updateGlobalRawRoleProfiles(
        transform: (RoleVoiceProfileMap) -> RoleVoiceProfileMap,
    ) {
        mutateLocked { current ->
            val sanitized = sanitizeRawRoleProfiles(transform(current.globalVoice.rawRoleProfiles))
            prefs.edit().putString(KEY_ROLE_VOICE_PROFILES, json.encodeToString(sanitized)).apply()
            current.copy(
                globalVoice = current.globalVoice.copy(rawRoleProfiles = sanitized),
            ) to Unit
        }
    }

    private fun buildGlobalRoleVoiceProfiles(voice: GlobalVoiceSnapshot): RoleVoiceProfileMap =
        RoleVoiceProfileMap(
            agent = RoleVoiceAssignment(
                preferredEngine = voice.rawRoleProfiles.agent.preferredEngine,
                geminiVoice = voice.ttsVoice,
                openAiVoice = voice.openAiTtsVoice,
                kokoroSpeakerId = voice.rawRoleProfiles.agent.kokoroSpeakerId,
                mlKitVoice = voice.mlKitTtsVoice,
                systemVoice = voice.systemTtsVoice,
            ),
            operator = voice.rawRoleProfiles.operator,
            cue = voice.rawRoleProfiles.cue,
        )

    fun getEffectiveRoleVoiceProfiles(serverId: String? = getActiveServer()?.id): RoleVoiceProfileMap {
        val snap = snapshot
        val global = buildGlobalRoleVoiceProfiles(snap.globalVoice)
        val override = serverId?.let { id -> snap.servers.firstOrNull { it.id == id }?.voiceOverride }
            ?: return global

        val effectiveAgent = override.agentRoleOverride?.let { agentCloud ->
            global.agent.copy(
                preferredEngine = agentCloud.preferredEngine,
                geminiVoice = agentCloud.geminiVoice?.takeIf(String::isNotBlank) ?: DEFAULT_TTS_VOICE,
                openAiVoice = agentCloud.openAiVoice?.takeIf(String::isNotBlank)
                    ?: VoicePipelineDefaults.DEFAULT_OPENAI_VOICE,
                kokoroSpeakerId = agentCloud.kokoroSpeakerId,
            )
        } ?: global.agent

        val effectiveOperator = override.operatorRoleOverride?.let { opCloud ->
            global.operator.copy(
                preferredEngine = opCloud.preferredEngine,
                geminiVoice = opCloud.geminiVoice?.takeIf(String::isNotBlank),
                openAiVoice = opCloud.openAiVoice?.takeIf(String::isNotBlank),
                kokoroSpeakerId = opCloud.kokoroSpeakerId,
            )
        } ?: global.operator

        val effectiveCue = override.cueRoleOverride?.let { cueCloud ->
            global.cue.copy(
                preferredEngine = cueCloud.preferredEngine,
                geminiVoice = cueCloud.geminiVoice?.takeIf(String::isNotBlank),
                openAiVoice = cueCloud.openAiVoice?.takeIf(String::isNotBlank),
                kokoroSpeakerId = cueCloud.kokoroSpeakerId,
            )
        } ?: global.cue

        return RoleVoiceProfileMap(
            agent = effectiveAgent,
            operator = effectiveOperator,
            cue = effectiveCue,
        )
    }

    private fun updateServerRoleCloudOverride(
        customServerId: String,
        role: VoiceRole,
        transform: (ServerRoleCloudOverride) -> ServerRoleCloudOverride,
    ) {
        mutateLocked { current ->
            val idx = current.servers.indexOfFirst { it.id == customServerId }
            if (idx < 0) return@mutateLocked null to Unit
            val curOverride = current.servers[idx].voiceOverride ?: ServerVoiceOverride()
            val global = buildGlobalRoleVoiceProfiles(current.globalVoice)
            val existingRoleCloud = when (role) {
                VoiceRole.AGENT -> curOverride.agentRoleOverride ?: global.agent.toServerCloudOverride()
                VoiceRole.OPERATOR -> curOverride.operatorRoleOverride ?: global.operator.toServerCloudOverride()
                VoiceRole.CUE -> curOverride.cueRoleOverride ?: global.cue.toServerCloudOverride()
            }
            val updatedRoleCloud = normalizeRoleCloudOverride(transform(existingRoleCloud))
            val nextOverride = when (role) {
                VoiceRole.AGENT -> curOverride.copy(agentRoleOverride = updatedRoleCloud)
                VoiceRole.OPERATOR -> curOverride.copy(operatorRoleOverride = updatedRoleCloud)
                VoiceRole.CUE -> curOverride.copy(cueRoleOverride = updatedRoleCloud)
            }
            setServerVoiceOverrideLocked(current, idx, nextOverride) to Unit
        }
    }

    fun saveRolePreferredEngine(role: VoiceRole, engine: TtsEngine?, customServerId: String? = null) {
        if (customServerId != null) {
            updateServerRoleCloudOverride(customServerId, role) { it.copy(preferredEngine = engine) }
            return
        }
        updateGlobalRawRoleProfiles { raw -> raw.withRole(role, raw[role].copy(preferredEngine = engine)) }
    }

    fun saveRoleGeminiVoice(role: VoiceRole, voice: String?, customServerId: String? = null) {
        val cleaned = voice?.trim()?.takeIf { it.isNotBlank() }
        if (customServerId != null) {
            updateServerRoleCloudOverride(customServerId, role) { it.copy(geminiVoice = cleaned) }
            return
        }
        if (role == VoiceRole.AGENT) {
            setTtsVoice(cleaned)
        } else {
            updateGlobalRawRoleProfiles { raw -> raw.withRole(role, raw[role].copy(geminiVoice = cleaned)) }
        }
    }

    fun saveRoleOpenAiVoice(role: VoiceRole, voice: String?, customServerId: String? = null) {
        val cleaned = voice?.trim()?.takeIf { it.isNotBlank() }
        if (customServerId != null) {
            updateServerRoleCloudOverride(customServerId, role) { it.copy(openAiVoice = cleaned) }
            return
        }
        if (role == VoiceRole.AGENT) {
            setOpenAiTtsVoice(cleaned)
        } else {
            updateGlobalRawRoleProfiles { raw -> raw.withRole(role, raw[role].copy(openAiVoice = cleaned)) }
        }
    }

    fun saveRoleKokoroSpeakerId(role: VoiceRole, speakerId: Int?, customServerId: String? = null) {
        if (customServerId != null) {
            updateServerRoleCloudOverride(customServerId, role) { it.copy(kokoroSpeakerId = speakerId) }
            return
        }
        updateGlobalRawRoleProfiles { raw -> raw.withRole(role, raw[role].copy(kokoroSpeakerId = speakerId)) }
    }

    fun setRoleMlKitVoice(role: VoiceRole, voiceName: String?) {
        val cleaned = voiceName?.trim()?.takeIf { it.isNotBlank() }
        if (role == VoiceRole.AGENT) {
            setMlKitTtsVoice(cleaned)
        } else {
            updateGlobalRawRoleProfiles { raw -> raw.withRole(role, raw[role].copy(mlKitVoice = cleaned)) }
        }
    }

    fun setRoleSystemVoice(role: VoiceRole, voiceName: String?) {
        val cleaned = voiceName?.trim()?.takeIf { it.isNotBlank() }
        if (role == VoiceRole.AGENT) {
            setSystemTtsVoice(cleaned)
        } else {
            updateGlobalRawRoleProfiles { raw -> raw.withRole(role, raw[role].copy(systemVoice = cleaned)) }
        }
    }

    fun getTtsPipeline(): List<TtsEngineOption> = snapshot.globalVoice.ttsPipeline

    fun setTtsPipeline(options: List<TtsEngineOption>) {
        val normalized = VoicePipelineDefaults.normalizeTtsPipeline(options)
        mutateLocked { current ->
            prefs.edit().putString(KEY_TTS_PIPELINE, json.encodeToString(normalized)).apply()
            current.copy(
                globalVoice = current.globalVoice.copy(ttsPipeline = normalized),
            ) to Unit
        }
    }

    fun getEffectiveTtsPipeline(serverId: String? = getActiveServer()?.id): List<TtsEngineOption> =
        VoicePipelineDefaults.normalizeTtsPipeline(
            effectiveSetting(
                serverId = serverId,
                overridePick = { it.ttsPipeline },
                globalPick = { it.ttsPipeline },
            ),
        )

    fun saveTtsPipeline(options: List<TtsEngineOption>, customServerId: String? = null) =
        updateSetting(
            customServerId = customServerId,
            globalSave = { setTtsPipeline(options) },
            overrideUpdate = { it.copy(ttsPipeline = options) },
        )

    fun getTtsInputMode(): TtsInputMode = snapshot.globalVoice.ttsInputMode

    fun setTtsInputMode(mode: TtsInputMode) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_TTS_INPUT_MODE, mode.name).apply()
            current.copy(globalVoice = current.globalVoice.copy(ttsInputMode = mode)) to Unit
        }
    }

    fun getEffectiveTtsInputMode(serverId: String? = getActiveServer()?.id): TtsInputMode =
        effectiveSetting(
            serverId = serverId,
            overridePick = { it.ttsInputMode },
            globalPick = { it.ttsInputMode },
        )

    fun saveTtsInputMode(mode: TtsInputMode, customServerId: String? = null) =
        updateSetting(
            customServerId = customServerId,
            globalSave = { setTtsInputMode(mode) },
            overrideUpdate = { it.copy(ttsInputMode = mode) },
        )

    fun getTtsPlaybackMode(): TtsPlaybackMode = snapshot.globalVoice.ttsPlaybackMode

    fun setTtsPlaybackMode(mode: TtsPlaybackMode) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_TTS_PLAYBACK_MODE, mode.name).apply()
            current.copy(globalVoice = current.globalVoice.copy(ttsPlaybackMode = mode)) to Unit
        }
    }

    fun getEffectiveTtsPlaybackMode(serverId: String? = getActiveServer()?.id): TtsPlaybackMode =
        effectiveSetting(
            serverId = serverId,
            overridePick = { it.ttsPlaybackMode },
            globalPick = { it.ttsPlaybackMode },
        )

    fun saveTtsPlaybackMode(mode: TtsPlaybackMode, customServerId: String? = null) =
        updateSetting(
            customServerId = customServerId,
            globalSave = { setTtsPlaybackMode(mode) },
            overrideUpdate = { it.copy(ttsPlaybackMode = mode) },
        )

    fun getSpokenDetailLevel(): SpokenDetailLevel = snapshot.globalVoice.spokenDetailLevel

    fun setSpokenDetailLevel(level: SpokenDetailLevel) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_SPOKEN_DETAIL_LEVEL, level.name).apply()
            current.copy(globalVoice = current.globalVoice.copy(spokenDetailLevel = level)) to Unit
        }
    }

    fun getEffectiveSpokenDetailLevel(serverId: String? = getActiveServer()?.id): SpokenDetailLevel =
        effectiveSetting(
            serverId = serverId,
            overridePick = { it.spokenDetailLevel },
            globalPick = { it.spokenDetailLevel },
        )

    fun saveSpokenDetailLevel(level: SpokenDetailLevel, customServerId: String? = null) =
        updateSetting(
            customServerId = customServerId,
            globalSave = { setSpokenDetailLevel(level) },
            overrideUpdate = { it.copy(spokenDetailLevel = level) },
        )

    fun getSttEngine(): SttEngine = snapshot.globalVoice.sttEngine

    fun setSttEngine(engine: SttEngine) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_STT_ENGINE, engine.name).apply()
            current.copy(globalVoice = current.globalVoice.copy(sttEngine = engine)) to Unit
        }
    }

    fun getEffectiveSttEngine(serverId: String? = getActiveServer()?.id): SttEngine =
        effectiveSetting(
            serverId = serverId,
            overridePick = { it.sttEngine },
            globalPick = { it.sttEngine },
        )

    fun saveSttEngine(engine: SttEngine, customServerId: String? = null) =
        updateSetting(
            customServerId = customServerId,
            globalSave = { setSttEngine(engine) },
            overrideUpdate = { it.copy(sttEngine = engine) },
        )

    fun getSttFallbackToParakeet(): Boolean = snapshot.globalVoice.sttFallbackToParakeet

    fun setSttFallbackToParakeet(enabled: Boolean) {
        mutateLocked { current ->
            prefs.edit().putBoolean(KEY_STT_FALLBACK_PARAKEET, enabled).apply()
            current.copy(globalVoice = current.globalVoice.copy(sttFallbackToParakeet = enabled)) to Unit
        }
    }

    fun getEffectiveSttFallbackToParakeet(serverId: String? = getActiveServer()?.id): Boolean =
        effectiveSetting(
            serverId = serverId,
            overridePick = { it.sttFallbackToParakeet },
            globalPick = { it.sttFallbackToParakeet },
        )

    fun saveSttFallbackToParakeet(enabled: Boolean, customServerId: String? = null) =
        updateSetting(
            customServerId = customServerId,
            globalSave = { setSttFallbackToParakeet(enabled) },
            overrideUpdate = { it.copy(sttFallbackToParakeet = enabled) },
        )

    fun getQuickTurnDirectAnswer(): Boolean = snapshot.globalVoice.quickTurnDirectAnswer

    fun setQuickTurnDirectAnswer(enabled: Boolean) {
        mutateLocked { current ->
            prefs.edit().putBoolean(KEY_QUICK_TURN_DIRECT_ANSWER, enabled).apply()
            current.copy(globalVoice = current.globalVoice.copy(quickTurnDirectAnswer = enabled)) to Unit
        }
    }

    fun getEffectiveQuickTurnDirectAnswer(serverId: String? = getActiveServer()?.id): Boolean =
        effectiveSetting(
            serverId = serverId,
            overridePick = { it.quickTurnDirectAnswer },
            globalPick = { it.quickTurnDirectAnswer },
        )

    fun saveQuickTurnDirectAnswer(enabled: Boolean, customServerId: String? = null) =
        updateSetting(
            customServerId = customServerId,
            globalSave = { setQuickTurnDirectAnswer(enabled) },
            overrideUpdate = { it.copy(quickTurnDirectAnswer = enabled) },
        )

    fun getQuickTranscriptCleanup(): Boolean = snapshot.globalVoice.quickTranscriptCleanup

    fun setQuickTranscriptCleanup(enabled: Boolean) {
        mutateLocked { current ->
            prefs.edit().putBoolean(KEY_QUICK_TRANSCRIPT_CLEANUP, enabled).apply()
            current.copy(globalVoice = current.globalVoice.copy(quickTranscriptCleanup = enabled)) to Unit
        }
    }

    fun getEffectiveQuickTranscriptCleanup(serverId: String? = getActiveServer()?.id): Boolean =
        effectiveSetting(
            serverId = serverId,
            overridePick = { it.quickTranscriptCleanup },
            globalPick = { it.quickTranscriptCleanup },
        )

    fun saveQuickTranscriptCleanup(enabled: Boolean, customServerId: String? = null) =
        updateSetting(
            customServerId = customServerId,
            globalSave = { setQuickTranscriptCleanup(enabled) },
            overrideUpdate = { it.copy(quickTranscriptCleanup = enabled) },
        )

    fun getAudioCueMode(): AudioCueMode = snapshot.globalVoice.audioCueMode

    fun setAudioCueMode(mode: AudioCueMode) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_AUDIO_CUE_MODE, mode.name).apply()
            current.copy(globalVoice = current.globalVoice.copy(audioCueMode = mode)) to Unit
        }
    }

    fun getEffectiveAudioCueMode(serverId: String? = getActiveServer()?.id): AudioCueMode =
        effectiveSetting(
            serverId = serverId,
            overridePick = { it.audioCueMode },
            globalPick = { it.audioCueMode },
        )

    fun saveAudioCueMode(mode: AudioCueMode, customServerId: String? = null) =
        updateSetting(
            customServerId = customServerId,
            globalSave = { setAudioCueMode(mode) },
            overrideUpdate = { it.copy(audioCueMode = mode) },
        )

    fun getUseBluetoothMic(): Boolean = snapshot.controlScheme.useBluetoothMic

    fun setUseBluetoothMic(enabled: Boolean) {
        mutateLocked { current ->
            prefs.edit().putBoolean(KEY_USE_BLUETOOTH_MIC, enabled).apply()
            current.copy(controlScheme = current.controlScheme.copy(useBluetoothMic = enabled)) to Unit
        }
    }

    fun getBluetoothCaptureMode(): BluetoothCaptureMode = snapshot.controlScheme.bluetoothCaptureMode

    fun setBluetoothCaptureMode(mode: BluetoothCaptureMode) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_BLUETOOTH_CAPTURE_MODE, mode.storageValue).apply()
            current.copy(controlScheme = current.controlScheme.copy(bluetoothCaptureMode = mode)) to Unit
        }
    }

    fun getHeadsetTapMode(): HeadsetTapMode = snapshot.controlScheme.headsetTapMode

    fun setHeadsetTapMode(mode: HeadsetTapMode) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_HEADSET_TAP_MODE, mode.storageValue).apply()
            current.copy(controlScheme = current.controlScheme.copy(headsetTapMode = mode)) to Unit
        }
    }

    fun getAvrcpTrackControlsEnabled(): Boolean = snapshot.controlScheme.avrcpTrackControlsEnabled

    fun setAvrcpTrackControlsEnabled(enabled: Boolean) {
        mutateLocked { current ->
            prefs.edit().putBoolean(KEY_AVRCP_TRACK_CONTROLS_ENABLED, enabled).apply()
            current.copy(controlScheme = current.controlScheme.copy(avrcpTrackControlsEnabled = enabled)) to Unit
        }
    }

    fun getVolumeKeyRecordingMode(): VolumeKeyRecordingMode = snapshot.controlScheme.volumeKeyRecordingMode

    fun setVolumeKeyRecordingMode(mode: VolumeKeyRecordingMode) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_VOLUME_KEY_RECORDING_MODE, mode.storageValue).apply()
            current.copy(controlScheme = current.controlScheme.copy(volumeKeyRecordingMode = mode)) to Unit
        }
    }

    fun getVolumeKeyDraftMode(): VolumeKeyDraftMode = snapshot.controlScheme.volumeKeyDraftMode

    fun setVolumeKeyDraftMode(mode: VolumeKeyDraftMode) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_VOLUME_KEY_DRAFT_MODE, mode.storageValue).apply()
            current.copy(controlScheme = current.controlScheme.copy(volumeKeyDraftMode = mode)) to Unit
        }
    }

    fun getTelecomHangupAction(): TelecomHangupAction = snapshot.controlScheme.telecomHangupAction

    fun setTelecomHangupAction(action: TelecomHangupAction) {
        mutateLocked { current ->
            prefs.edit().putString(KEY_TELECOM_HANGUP_ACTION, action.storageValue).apply()
            current.copy(controlScheme = current.controlScheme.copy(telecomHangupAction = action)) to Unit
        }
    }

    fun getMirrorRecordingNotification(): Boolean = snapshot.controlScheme.mirrorRecordingNotification

    fun setMirrorRecordingNotification(enabled: Boolean) {
        mutateLocked { current ->
            prefs.edit().putBoolean(KEY_MIRROR_RECORDING_NOTIFICATION, enabled).apply()
            current.copy(controlScheme = current.controlScheme.copy(mirrorRecordingNotification = enabled)) to Unit
        }
    }

    fun getControlSchemeConfig(): ControlSchemeConfig = snapshot.controlScheme

    fun applyControlPreset(preset: ControlPreset) {
        if (preset == ControlPreset.CUSTOM) return
        mutateLocked { current ->
            val next = current.controlScheme.applyingPreset(preset)
            prefs.edit()
                .putString(KEY_BLUETOOTH_CAPTURE_MODE, next.bluetoothCaptureMode.storageValue)
                .putString(KEY_TELECOM_HANGUP_ACTION, next.telecomHangupAction.storageValue)
                .putString(KEY_HEADSET_TAP_MODE, next.headsetTapMode.storageValue)
                .putBoolean(KEY_AVRCP_TRACK_CONTROLS_ENABLED, next.avrcpTrackControlsEnabled)
                .putString(KEY_VOLUME_KEY_RECORDING_MODE, next.volumeKeyRecordingMode.storageValue)
                .putString(KEY_VOLUME_KEY_DRAFT_MODE, next.volumeKeyDraftMode.storageValue)
                .apply()
            current.copy(controlScheme = next) to Unit
        }
    }

    fun getOrCreateInstallId(): String {
        cachedInstallId?.let { return it }
        return synchronized(storeLock) {
            cachedInstallId?.let { return@synchronized it }
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_INSTALL_ID, created).apply()
            cachedInstallId = created
            created
        }
    }

    fun getAllStagedDrafts(): Map<String, StagedDraft> = snapshot.stagedDrafts

    fun getStagedDraft(sessionKey: String): StagedDraft? {
        val key = sessionKey.trim()
        if (key.isEmpty()) return null
        return snapshot.stagedDrafts[key]?.takeIf {
            it.organizedText.isNotBlank() || it.rawBursts.any { b -> b.isNotBlank() }
        }
    }

    private fun writeStagedDraftsLocked(map: Map<String, StagedDraft>) {
        if (map.isEmpty()) {
            prefs.edit().remove(KEY_STAGED_DRAFTS).apply()
        } else {
            prefs.edit().putString(KEY_STAGED_DRAFTS, json.encodeToString(map)).apply()
        }
    }

    fun saveStagedDraft(draft: StagedDraft) {
        val key = draft.sessionKey.trim()
        if (key.isEmpty()) return
        val normalized = draft.copy(
            sessionKey = key,
            rawBursts = draft.rawBursts.map { it.trim() }.filter { it.isNotEmpty() },
            organizedText = draft.organizedText.trim(),
            previousOrganizedText = draft.previousOrganizedText?.trim()?.takeIf { it.isNotEmpty() },
        )
        if (normalized.organizedText.isEmpty() && normalized.rawBursts.isEmpty()) {
            clearStagedDraft(key)
            return
        }
        mutateLocked { current ->
            val map = LinkedHashMap(current.stagedDrafts)
            map[key] = normalized
            val immutable = map.toMap()
            writeStagedDraftsLocked(immutable)
            current.copy(stagedDrafts = immutable) to Unit
        }
    }

    fun clearStagedDraft(sessionKey: String) {
        val key = sessionKey.trim()
        if (key.isEmpty()) return
        mutateLocked { current ->
            if (!current.stagedDrafts.containsKey(key)) return@mutateLocked null to Unit
            val map = LinkedHashMap(current.stagedDrafts)
            map.remove(key)
            val immutable = map.toMap()
            writeStagedDraftsLocked(immutable)
            current.copy(stagedDrafts = immutable) to Unit
        }
    }

    fun migrateStagedDraft(oldSessionKey: String, newSessionKey: String): Boolean {
        val fromKey = oldSessionKey.trim()
        val toKey = newSessionKey.trim()
        if (fromKey.isEmpty() || toKey.isEmpty() || fromKey == toKey) return false
        return mutateLocked { current ->
            val existingOld = current.stagedDrafts[fromKey] ?: return@mutateLocked null to false
            val map = LinkedHashMap(current.stagedDrafts)
            map.remove(fromKey)
            val validOld = existingOld.takeIf {
                it.organizedText.isNotBlank() || it.rawBursts.any { b -> b.isNotBlank() }
            }
            if (validOld != null) {
                val existingNew = map[toKey]?.takeIf {
                    it.organizedText.isNotBlank() || it.rawBursts.any { b -> b.isNotBlank() }
                }
                val winner = if (existingNew != null && existingNew.updatedAtMs >= validOld.updatedAtMs) {
                    existingNew
                } else {
                    validOld.copy(sessionKey = toKey)
                }
                map[toKey] = winner
            }
            val immutable = map.toMap()
            writeStagedDraftsLocked(immutable)
            current.copy(stagedDrafts = immutable) to true
        }
    }

    private fun writeReplyCursorsLocked(map: Map<String, SessionReplyCursor>) {
        if (map.isEmpty()) {
            prefs.edit().remove(KEY_REPLY_CURSORS).apply()
        } else {
            prefs.edit().putString(KEY_REPLY_CURSORS, json.encodeToString(map)).apply()
        }
    }

    fun getReplyCursor(sessionKey: String): SessionReplyCursor? {
        val key = sessionKey.trim()
        if (key.isEmpty()) return null
        return snapshot.replyCursors[key]
    }

    fun saveReplyCursor(sessionKey: String, cursor: SessionReplyCursor) {
        val key = sessionKey.trim()
        if (key.isEmpty()) return
        val normalized = cursor.copy(
            lastHeardMessageId = cursor.lastHeardMessageId?.trim()?.takeIf { it.isNotEmpty() },
            armedBaselineMessageId = cursor.armedBaselineMessageId?.trim()?.takeIf { it.isNotEmpty() },
        )
        mutateLocked { current ->
            val map = LinkedHashMap(current.replyCursors)
            map.remove(key)
            map[key] = normalized
            if (map.size > MAX_REPLY_CURSORS) {
                val keysToEvict = map.entries
                    .sortedBy { it.value.updatedAtMs }
                    .take(map.size - MAX_REPLY_CURSORS)
                    .map { it.key }
                for (evictKey in keysToEvict) {
                    map.remove(evictKey)
                }
            }
            val immutable = map.toMap()
            writeReplyCursorsLocked(immutable)
            current.copy(replyCursors = immutable) to Unit
        }
    }

    fun clearReplyCursor(sessionKey: String) {
        val key = sessionKey.trim()
        if (key.isEmpty()) return
        mutateLocked { current ->
            if (!current.replyCursors.containsKey(key)) return@mutateLocked null to Unit
            val map = LinkedHashMap(current.replyCursors)
            map.remove(key)
            val immutable = map.toMap()
            writeReplyCursorsLocked(immutable)
            current.copy(replyCursors = immutable) to Unit
        }
    }

    fun migrateReplyCursor(oldSessionKey: String, newSessionKey: String): Boolean {
        val fromKey = oldSessionKey.trim()
        val toKey = newSessionKey.trim()
        if (fromKey.isEmpty() || toKey.isEmpty() || fromKey == toKey) return false
        return mutateLocked { current ->
            val existingOld = current.replyCursors[fromKey] ?: return@mutateLocked null to false
            val map = LinkedHashMap(current.replyCursors)
            map.remove(fromKey)
            val existingNew = map[toKey]
            val winner = if (existingNew != null && existingNew.updatedAtMs >= existingOld.updatedAtMs) {
                existingNew
            } else {
                existingOld
            }
            map.remove(toKey)
            map[toKey] = winner
            val immutable = map.toMap()
            writeReplyCursorsLocked(immutable)
            current.copy(replyCursors = immutable) to true
        }
    }

    private fun writeServersLocked(
        current: StoreSnapshot,
        servers: List<ServerProfile>,
        activeId: String?,
    ): StoreSnapshot {
        val immutableServers = servers.toList()
        val resolvedActiveId = activeId?.takeIf { id -> immutableServers.any { it.id == id } }
            ?: immutableServers.firstOrNull()?.id
        prefs.edit().apply {
            putString(KEY_SERVERS, json.encodeToString(immutableServers))
            if (resolvedActiveId == null) {
                remove(KEY_ACTIVE_SERVER_ID)
            } else {
                putString(KEY_ACTIVE_SERVER_ID, resolvedActiveId)
            }
        }.apply()
        return current.copy(
            servers = immutableServers,
            activeServerId = resolvedActiveId,
        )
    }

    private fun urlsMatch(a: String, b: String): Boolean {
        val normA = OpenChamberHttp.normalizeBaseUrl(a)
        val normB = OpenChamberHttp.normalizeBaseUrl(b)
        if (normA.equals(normB, ignoreCase = true)) return true
        val parsedA = normA.toHttpUrlOrNull() ?: return false
        val parsedB = normB.toHttpUrlOrNull() ?: return false
        return OpenChamberHttp.canonicalOrigin(parsedA).equals(
            OpenChamberHttp.canonicalOrigin(parsedB),
            ignoreCase = true,
        ) && parsedA.encodedPath.trimEnd('/') == parsedB.encodedPath.trimEnd('/')
    }

    companion object {
        @Volatile
        private var instance: TokenStore? = null

        fun getInstance(context: Context): TokenStore =
            instance ?: synchronized(this) {
                instance ?: TokenStore(createEncryptedPreferences(context.applicationContext)).also {
                    instance = it
                }
            }

        private const val PREFS_FILE_NAME = "openchamber_ptt_secure_prefs"
        private const val KEY_SERVERS = "servers_v1"
        private const val KEY_ACTIVE_SERVER_ID = "active_server_id"
        private const val KEY_TTS_VOICE = "tts_voice"
        private const val KEY_MLKIT_TTS_VOICE = "mlkit_tts_voice"
        private const val KEY_OPENAI_TTS_VOICE = "openai_tts_voice"
        private const val KEY_SYSTEM_TTS_VOICE = "system_tts_voice"
        private const val KEY_TTS_PIPELINE = "tts_pipeline"
        private const val KEY_TTS_INPUT_MODE = "tts_input_mode"
        private const val KEY_TTS_PLAYBACK_MODE = "tts_playback_mode"
        private const val KEY_SPOKEN_DETAIL_LEVEL = "spoken_detail_level"
        private const val KEY_STT_ENGINE = "stt_engine"
        private const val KEY_STT_FALLBACK_PARAKEET = "stt_fallback_parakeet"
        private const val KEY_QUICK_TURN_DIRECT_ANSWER = "quick_turn_direct_answer"
        private const val KEY_QUICK_TRANSCRIPT_CLEANUP = "quick_transcript_cleanup"
        private const val KEY_AUDIO_CUE_MODE = "audio_cue_mode"
        private const val KEY_USE_BLUETOOTH_MIC = "use_bluetooth_mic"
        private const val KEY_BLUETOOTH_CAPTURE_MODE = "bluetooth_capture_mode"
        private const val KEY_HEADSET_TAP_MODE = "headset_tap_mode"
        private const val KEY_AVRCP_TRACK_CONTROLS_ENABLED = "avrcp_track_controls_enabled"
        private const val KEY_VOLUME_KEY_RECORDING_MODE = "volume_key_recording_mode"
        private const val KEY_VOLUME_KEY_DRAFT_MODE = "volume_key_draft_mode"
        private const val KEY_TELECOM_HANGUP_ACTION = "telecom_hangup_action"
        private const val KEY_MIRROR_RECORDING_NOTIFICATION = "mirror_recording_notification"
        private const val KEY_ROLE_VOICE_PROFILES = "role_voice_profiles_v1"
        const val DEFAULT_TTS_VOICE = "Kore"
        private const val KEY_INSTALL_ID = "install_id"
        private const val KEY_STAGED_DRAFTS = "staged_drafts_v1"
        private const val KEY_REPLY_CURSORS = "reply_cursors_v1"
        private const val MAX_REPLY_CURSORS = 200

        fun sessionKeyFor(serverId: String, session: PinnedSession): String =
            "$serverId|${session.sessionId}|${session.directory}"

        private val DefaultJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        private fun createEncryptedPreferences(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            return EncryptedSharedPreferences.create(
                context.applicationContext,
                PREFS_FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
    }
}
