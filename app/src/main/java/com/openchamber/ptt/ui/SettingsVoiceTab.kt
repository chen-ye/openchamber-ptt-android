package com.openchamber.ptt.ui

import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openchamber.ptt.R
import com.openchamber.ptt.audio.CuePackWarmState
import com.openchamber.ptt.storage.ServerProfile
import com.openchamber.ptt.tts.AudioCueMode
import com.openchamber.ptt.tts.RoleVoiceProfileMap
import com.openchamber.ptt.tts.SpokenDetailLevel
import com.openchamber.ptt.tts.SttEngine
import com.openchamber.ptt.tts.TtsCacheStats
import com.openchamber.ptt.tts.TtsEngine
import com.openchamber.ptt.tts.TtsEngineOption
import com.openchamber.ptt.tts.TtsInputMode
import com.openchamber.ptt.tts.TtsPlaybackMode
import com.openchamber.ptt.tts.VoiceRole
import com.openchamber.ptt.tts.VoiceRoleResolver
import com.openchamber.ptt.voice.MlKitAvailability
import com.openchamber.ptt.voice.MlKitStatusReport
import com.openchamber.ptt.voice.MlKitSttClient

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VoiceSettingsTab(
    servers: List<ServerProfile>,
    activeServer: ServerProfile?,
    isUsingCustomServerVoice: Boolean,
    onToggleCustomServerVoice: (Boolean) -> Unit,
    ttsPipeline: List<TtsEngineOption>,
    onUpdateTtsPipeline: (List<TtsEngineOption>) -> Unit,
    isReorderingTts: Boolean,
    onToggleReorderingTts: () -> Unit,
    ttsInputMode: TtsInputMode,
    onSelectTtsInputMode: (TtsInputMode) -> Unit,
    ttsPlaybackMode: TtsPlaybackMode,
    onSelectTtsPlaybackMode: (TtsPlaybackMode) -> Unit,
    spokenDetailLevel: SpokenDetailLevel,
    onSelectSpokenDetailLevel: (SpokenDetailLevel) -> Unit,
    audioCueMode: AudioCueMode,
    onSelectAudioCueMode: (AudioCueMode) -> Unit,
    cuePackWarmState: CuePackWarmState,
    roleVoiceProfiles: RoleVoiceProfileMap,
    availableGeminiVoiceIds: List<String>,
    availableMlKitVoiceNames: List<String>,
    systemVoiceLabels: Map<String, String>,
    availableLocalSystemVoices: List<String>,
    ttsCacheStats: TtsCacheStats,
    onClearTtsCache: () -> Unit,
    selectedGeminiVoice: String,
    selectedOpenAiVoice: String,
    selectedSystemVoiceLabel: String?,
    onOpenVoicePickerForRole: (VoiceRole) -> Unit,
    sttEngine: SttEngine,
    onSelectSttEngine: (SttEngine) -> Unit,
    sttFallbackToParakeet: Boolean,
    onToggleSttFallback: (Boolean) -> Unit,
    quickTurnDirectAnswer: Boolean,
    onToggleQuickTurnDirectAnswer: (Boolean) -> Unit,
    quickTranscriptCleanup: Boolean,
    onToggleQuickTranscriptCleanup: (Boolean) -> Unit,
    mlKitAdvancedStatus: MlKitStatusReport?,
    mlKitBasicStatus: MlKitStatusReport?,
    mlKitDownloadStatus: String?,
    isDownloadingMlKit: Boolean,
    mlKitTtsStatus: MlKitStatusReport?,
    mlKitTtsVoicesCount: Int,
    selectedMlKitTtsVoice: String?,
    onDownloadMlKitModel: (SttEngine) -> Unit,
) {
    if (servers.size > 1 && activeServer != null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSectionHeading(
                title = "Voice & Speech Scope",
                subtitle = if (isUsingCustomServerVoice) {
                    "STT, reply readback, cues, and cloud role voices apply only to ${activeServer.displayLabel}. Hardware controls stay device-global."
                } else {
                    "Using shared global voice settings across all servers. Switch to \"${activeServer.displayLabel} only\" to customize this host."
                },
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = !isUsingCustomServerVoice,
                    onClick = { onToggleCustomServerVoice(false) },
                    label = { Text("All servers") },
                    colors = tonalSelectedChipColors(),
                    border = tonalSelectedChipBorder(!isUsingCustomServerVoice),
                    modifier = Modifier.heightIn(min = 48.dp),
                )
                FilterChip(
                    selected = isUsingCustomServerVoice,
                    onClick = { onToggleCustomServerVoice(true) },
                    label = { Text("${activeServer.displayLabel} only") },
                    colors = tonalSelectedChipColors(),
                    border = tonalSelectedChipBorder(isUsingCustomServerVoice),
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(
            title = "Voice Roles",
            subtitle = "Tap a role to choose its provider and voice directly.",
        )

        SettingsGroupCard {
            VoiceRole.entries.forEachIndexed { index, role ->
                if (index > 0) {
                    SettingsGroupDivider()
                }
                val roleSummary = VoiceRoleResolver.formatRoleSummaryLabel(
                    role = role,
                    basePipeline = ttsPipeline,
                    profiles = roleVoiceProfiles,
                    availableGeminiVoices = availableGeminiVoiceIds,
                    availableMlKitVoices = availableMlKitVoiceNames,
                    availableSystemVoiceLabels = systemVoiceLabels,
                    availableLocalSystemVoices = availableLocalSystemVoices,
                )
                val routingNote = if (roleVoiceProfiles[role].preferredEngine == null) {
                    "$roleSummary · Follows TTS Order"
                } else {
                    roleSummary
                }
                SettingsChevronRow(
                    title = role.title,
                    onClick = { onOpenVoicePickerForRole(role) },
                    subtitle = routingNote,
                )
            }
        }
    }

    Column(
        modifier = Modifier.selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingsSectionHeading(title = "Dictation & Input")

        SettingsGroupCard {
            SttEngine.entries.forEachIndexed { index, engine ->
                if (index > 0) {
                    SettingsGroupDivider()
                }
                val report = when (engine) {
                    SttEngine.OPENCHAMBER_PARAKEET -> null
                    SttEngine.MLKIT_GENAI_ADVANCED -> mlKitAdvancedStatus
                    SttEngine.MLKIT_GENAI_BASIC -> mlKitBasicStatus
                }
                val statusSuffix = when (engine) {
                    SttEngine.OPENCHAMBER_PARAKEET -> "Host"
                    else -> formatMlKitBadge(report?.availability)
                }
                val selected = sttEngine == engine
                val rowBg = if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                        .compositeOver(MaterialTheme.colorScheme.surfaceContainer)
                } else {
                    MaterialTheme.colorScheme.surfaceContainer
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .background(rowBg)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onSelectSttEngine(engine) },
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = selected,
                        onClick = null,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${engine.title} ($statusSuffix)",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        )
                        Text(
                            text = report?.detail ?: engine.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (sttEngine != SttEngine.OPENCHAMBER_PARAKEET) {
                SettingsGroupDivider()
                SettingsSwitchRow(
                    title = "Fallback to Parakeet",
                    subtitle = "Replay audio to host Parakeet if ML Kit fails",
                    checked = sttFallbackToParakeet,
                    onCheckedChange = onToggleSttFallback,
                )
            }

            SettingsGroupDivider()

            SettingsSwitchRow(
                title = "Quick-mode transcript cleanup",
                subtitle = "Remove filler pauses and stutters with the small model in quick-send mode (off sends verbatim).",
                checked = quickTranscriptCleanup,
                onCheckedChange = onToggleQuickTranscriptCleanup,
            )
        }

        val selectedMlKitStatus = when (sttEngine) {
            SttEngine.MLKIT_GENAI_ADVANCED -> mlKitAdvancedStatus?.availability
            SttEngine.MLKIT_GENAI_BASIC -> mlKitBasicStatus?.availability
            SttEngine.OPENCHAMBER_PARAKEET -> null
        }
        if (selectedMlKitStatus == MlKitAvailability.DOWNLOADABLE) {
            FilledTonalButton(
                onClick = { onDownloadMlKitModel(sttEngine) },
                enabled = !isDownloadingMlKit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(if (isDownloadingMlKit) "Downloading Model…" else "Download ML Kit Model")
            }
        }
        if (!mlKitDownloadStatus.isNullOrBlank()) {
            Text(
                text = mlKitDownloadStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(title = "Reply Readback & Routing")

        SettingsGroupCard {
            SettingsChoiceGroup(
                label = "Playback & audio focus",
                options = TtsPlaybackMode.entries.map {
                    SettingsChoiceOption(it, it.title)
                },
                selectedValue = ttsPlaybackMode,
                onSelect = onSelectTtsPlaybackMode,
                helperText = ttsPlaybackMode.subtitle,
            )

            SettingsGroupDivider()

            SettingsChoiceGroup(
                label = "Spoken formatting",
                options = TtsInputMode.entries.map {
                    SettingsChoiceOption(it, it.title)
                },
                selectedValue = ttsInputMode,
                onSelect = onSelectTtsInputMode,
                helperText = ttsInputMode.subtitle,
            )

            SettingsGroupDivider()

            SettingsSwitchRow(
                title = "Local quick-turn answers",
                subtitle = "Answer quick follow-ups about the latest reply locally without prompting the session (live tuning commands stay active).",
                checked = quickTurnDirectAnswer,
                onCheckedChange = onToggleQuickTurnDirectAnswer,
            )
        }

        if (ttsInputMode == TtsInputMode.SUMMARIZED) {
            SpokenDetailSlider(
                detailLevel = spokenDetailLevel,
                onSelectLevel = onSelectSpokenDetailLevel,
                subtitle = spokenDetailLevel.subtitle,
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(title = "Audio Cues")

        SettingsGroupCard {
            SettingsChoiceGroup(
                label = "Audio cue style",
                options = AudioCueMode.entries.map {
                    SettingsChoiceOption(it, it.title)
                },
                selectedValue = audioCueMode,
                onSelect = onSelectAudioCueMode,
                helperText = audioCueMode.subtitle,
            )

            if (audioCueMode != AudioCueMode.TONES) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (cuePackWarmState.isWarming) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                    Text(
                        text = formatCueWarmStatus(cuePackWarmState),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsSectionHeading(
                title = "Text-to-Speech Fallback Order",
                subtitle = if (isReorderingTts) {
                    "Move fallback engines up or down."
                } else {
                    "Global fallback chain tried top-to-bottom when a role follows TTS Order or fails."
                },
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onToggleReorderingTts,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(if (isReorderingTts) "Done" else "Reorder")
            }
        }

        SettingsGroupCard {
            ttsPipeline.forEachIndexed { index, option ->
                if (index > 0) {
                    SettingsGroupDivider()
                }
                val engineSubtitle = when (option.engine) {
                    TtsEngine.GEMINI_BRIDGE -> "Default: $selectedGeminiVoice · Cloud via :4005"
                    TtsEngine.LOCAL_KOKORO -> "Host default speaker · /api/dictation/tts/speak"
                    TtsEngine.MLKIT_GENAI -> {
                        val badge = formatMlKitBadge(mlKitTtsStatus?.availability)
                        val voicePart = selectedMlKitTtsVoice ?: "Auto"
                        val diag = mlKitTtsStatus?.detail?.takeIf {
                            mlKitTtsStatus.availability == MlKitAvailability.UNAVAILABLE
                        }?.let { "\n$it" }.orEmpty()
                        "Default: $voicePart · $badge$diag"
                    }
                    TtsEngine.ANDROID_SYSTEM -> "Default: ${selectedSystemVoiceLabel ?: "System default"}"
                    TtsEngine.OPENAI_CLOUD -> "Default: $selectedOpenAiVoice · Direct /api/tts/speak"
                }
                val rowModifier = if (isReorderingTts) {
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .toggleable(
                            value = option.enabled,
                            role = Role.Switch,
                            onValueChange = { checked ->
                                val updated = ttsPipeline.mapIndexed { idx, cur ->
                                    if (idx == index) cur.copy(enabled = checked) else cur
                                }
                                onUpdateTtsPipeline(updated)
                            },
                        )
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                }
                Row(
                    modifier = rowModifier,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${index + 1}. ${option.engine.title}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = engineSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (isReorderingTts) {
                        IconButton(
                            onClick = {
                                if (index > 0) {
                                    val mutable = ttsPipeline.toMutableList()
                                    val item = mutable.removeAt(index)
                                    mutable.add(index - 1, item)
                                    onUpdateTtsPipeline(mutable)
                                }
                            },
                            enabled = index > 0,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_up),
                                contentDescription = "Move ${option.engine.title} up",
                            )
                        }
                        IconButton(
                            onClick = {
                                if (index < ttsPipeline.lastIndex) {
                                    val mutable = ttsPipeline.toMutableList()
                                    val item = mutable.removeAt(index)
                                    mutable.add(index + 1, item)
                                    onUpdateTtsPipeline(mutable)
                                }
                            },
                            enabled = index < ttsPipeline.lastIndex,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_down),
                                contentDescription = "Move ${option.engine.title} down",
                            )
                        }
                    } else {
                        Switch(
                            checked = option.enabled,
                            onCheckedChange = null,
                            modifier = Modifier.semantics {
                                contentDescription = "Enable ${option.engine.title}"
                            },
                        )
                    }
                }
            }

            SettingsGroupDivider()

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "TTS Cache",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = formatTtsCacheStats(ttsCacheStats),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    onClick = onClearTtsCache,
                    enabled = ttsCacheStats.totalEntries > 0,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Clear")
                }
            }
        }

        val hasUnavailableMlKit = listOf(
            mlKitAdvancedStatus?.availability,
            mlKitBasicStatus?.availability,
            mlKitTtsStatus?.availability,
        ).any { it == MlKitAvailability.UNAVAILABLE }
        if (hasUnavailableMlKit) {
            val screenContext = LocalContext.current
            OutlinedButton(
                onClick = {
                    val report = buildString {
                        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT}, ${Build.TAGS})")
                        appendLine("Packages: ${MlKitSttClient.buildPackageDiagnostic(screenContext)}")
                        appendLine("STT Adv: ${mlKitAdvancedStatus?.availability} | ${mlKitAdvancedStatus?.detail ?: "ok"}")
                        appendLine("STT Basic: ${mlKitBasicStatus?.availability} | ${mlKitBasicStatus?.detail ?: "ok"}")
                        append("TTS GenAI: ${mlKitTtsStatus?.availability} | ${mlKitTtsStatus?.detail ?: "ok"} (voices=$mlKitTtsVoicesCount)")
                    }
                    copyPlainTextToClipboard(screenContext, "OpenChamber ML Kit diagnostics", report)
                    Toast.makeText(screenContext, "Copied ML Kit diagnostics", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text("Copy ML Kit diagnostics")
            }
        }
    }
}
