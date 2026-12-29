package com.openchamber.ptt.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.openchamber.ptt.R
import com.openchamber.ptt.audio.CuePackWarmState
import com.openchamber.ptt.audio.TelecomHangupAction
import com.openchamber.ptt.bubble.BubbleAvailability
import com.openchamber.ptt.bubble.BubbleHelper
import com.openchamber.ptt.network.BridgeReadiness
import com.openchamber.ptt.network.ServerBridgeStatus
import com.openchamber.ptt.service.BluetoothCaptureMode
import com.openchamber.ptt.service.ControlPreset
import com.openchamber.ptt.service.ControlSchemeConfig
import com.openchamber.ptt.service.HeadsetTapMode
import com.openchamber.ptt.service.VolumeKeyDraftMode
import com.openchamber.ptt.service.VolumeKeyRecordingMode
import com.openchamber.ptt.storage.ServerProfile
import com.openchamber.ptt.tts.AudioCueMode
import com.openchamber.ptt.tts.RoleVoiceProfileMap
import com.openchamber.ptt.tts.SpokenDetailLevel
import com.openchamber.ptt.tts.SttEngine
import com.openchamber.ptt.tts.TtsCacheStats
import com.openchamber.ptt.tts.TtsEngineOption
import com.openchamber.ptt.tts.TtsInputMode
import com.openchamber.ptt.tts.TtsPlaybackMode
import com.openchamber.ptt.tts.VoiceRole
import com.openchamber.ptt.voice.MlKitAvailability
import com.openchamber.ptt.voice.MlKitStatusReport
import java.util.Locale

internal enum class SettingsSection(val title: String) {
    CONTROLS("Controls"),
    VOICE("Voice"),
    SERVERS("Servers"),
    SYSTEM("System"),
}

internal data class PermissionStatusSnapshot(
    val hasRecordAudio: Boolean,
    val hasBluetoothConnect: Boolean,
    val hasPostNotifications: Boolean,
    val isIgnoringBatteryOptimizations: Boolean,
    val bubbleAvailability: BubbleAvailability,
) {
    val missingPermissions: List<String>
        get() = buildList {
            if (!hasRecordAudio) add(Manifest.permission.RECORD_AUDIO)
            if (!hasBluetoothConnect && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (!hasPostNotifications && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

    val allRuntimeGranted: Boolean
        get() = hasRecordAudio && hasBluetoothConnect && hasPostNotifications

    val needsAttention: Boolean
        get() = !allRuntimeGranted || !isIgnoringBatteryOptimizations
}

internal fun readPermissionSnapshot(context: Context): PermissionStatusSnapshot {
    val hasMic = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    val hasBt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

    val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

    val powerManager = context.getSystemService(PowerManager::class.java)
    val batteryExempt = powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true

    return PermissionStatusSnapshot(
        hasRecordAudio = hasMic,
        hasBluetoothConnect = hasBt,
        hasPostNotifications = hasNotif,
        isIgnoringBatteryOptimizations = batteryExempt,
        bubbleAvailability = BubbleHelper.checkAvailability(context),
    )
}

@SuppressLint("BatteryLife")
internal fun launchBatteryOptimizationSettings(context: Context) {
    val requestIntent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    )
    val launched = runCatching {
        context.startActivity(requestIntent)
    }.isSuccess
    if (!launched) {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

@Composable
internal fun PermissionCheckRow(
    label: String,
    granted: Boolean,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                stateDescription = if (granted) "Granted" else "Not granted"
            },
    ) {
        Icon(
            painter = painterResource(if (granted) R.drawable.ic_check_circle else R.drawable.ic_radio_unchecked),
            contentDescription = null,
            tint = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (granted) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun ServerConnectionFields(
    serverUrl: String,
    onServerUrlChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    showPassword: Boolean,
    onToggleShowPassword: () -> Unit,
    isConnected: Boolean,
    isAuthenticating: Boolean,
    authError: String?,
    onConnect: () -> Unit,
) {
    val autofillManager = LocalAutofillManager.current

    OutlinedTextField(
        value = serverUrl,
        onValueChange = onServerUrlChange,
        label = { Text("Server URL") },
        placeholder = { Text("https://openchamber.example.ts.net:14096") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Uri,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Next,
        ),
        modifier = Modifier.fillMaxWidth(),
    )

    OutlinedTextField(
        value = password,
        onValueChange = onPasswordChange,
        label = { Text(if (isConnected) "Password (re-auth)" else "Password") },
        singleLine = true,
        visualTransformation = if (showPassword) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(
            onDone = {
                autofillManager?.commit()
                onConnect()
            },
        ),
        trailingIcon = {
            IconButton(onClick = onToggleShowPassword) {
                Icon(
                    painter = painterResource(if (showPassword) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                    contentDescription = if (showPassword) "Hide password" else "Show password",
                )
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentType = ContentType.Password
            },
    )

    if (!authError.isNullOrBlank()) {
        Text(
            text = authError,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }

    Button(
        onClick = {
            autofillManager?.commit()
            onConnect()
        },
        enabled = !isAuthenticating,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    ) {
        if (isAuthenticating) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
        } else {
            Text(if (isConnected) "Reconnect" else "Connect")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    activeSection: SettingsSection,
    onSelectSection: (SettingsSection) -> Unit,
    snapshot: PermissionStatusSnapshot,
    servers: List<ServerProfile>,
    activeServer: ServerProfile?,
    serverUrl: String,
    onServerUrlChange: (String) -> Unit,
    serverLabel: String,
    onServerLabelChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    showPassword: Boolean,
    onToggleShowPassword: () -> Unit,
    isConnected: Boolean,
    isAuthenticating: Boolean,
    authError: String?,
    startWithAddServerOpen: Boolean,
    onSelectServer: (ServerProfile) -> Unit,
    onRemoveServer: (ServerProfile) -> Unit,
    bridgeStatus: ServerBridgeStatus = ServerBridgeStatus(serverUrl = ""),
    onRefreshBridgeStatus: () -> Unit = {},
    isUsingCustomServerVoice: Boolean,
    onToggleCustomServerVoice: (Boolean) -> Unit,
    ttsPipeline: List<TtsEngineOption>,
    onUpdateTtsPipeline: (List<TtsEngineOption>) -> Unit,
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
    availableLocalSystemVoices: List<String> = emptyList(),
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
    onRequestPermissions: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onOpenBubbleSettings: () -> Unit,
    onOpenTelemetryLog: () -> Unit,
    onOpenAudioDebug: () -> Unit,
    controlScheme: ControlSchemeConfig,
    onApplyControlPreset: (ControlPreset) -> Unit,
    onToggleUseBluetoothMic: (Boolean) -> Unit,
    onSelectBluetoothCaptureMode: (BluetoothCaptureMode) -> Unit,
    onSelectTelecomHangupAction: (TelecomHangupAction) -> Unit,
    onSelectHeadsetTapMode: (HeadsetTapMode) -> Unit,
    onToggleAvrcpTrackControls: (Boolean) -> Unit,
    onSelectVolumeKeyRecordingMode: (VolumeKeyRecordingMode) -> Unit,
    onSelectVolumeKeyDraftMode: (VolumeKeyDraftMode) -> Unit,
    onToggleMirrorRecordingNotification: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    var isReorderingTts by rememberSaveable { mutableStateOf(false) }
    val tabStateHolder = rememberSaveableStateHolder()

    BackHandler {
        if (isReorderingTts) {
            isReorderingTts = false
        } else {
            onNavigateBack()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Settings",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (isReorderingTts) {
                                isReorderingTts = false
                            } else {
                                onNavigateBack()
                            }
                        },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_left),
                            contentDescription = "Back",
                        )
                    }
                },
                actions = {
                    if (activeSection == SettingsSection.VOICE && isConnected) {
                        val isCheckingBridges = bridgeStatus.ttsBridge is BridgeReadiness.Checking ||
                            bridgeStatus.decisionsBridge is BridgeReadiness.Checking
                        IconButton(
                            onClick = onRefreshBridgeStatus,
                            enabled = !isCheckingBridges,
                            modifier = Modifier.semantics {
                                contentDescription = if (isCheckingBridges) {
                                    "Checking server bridge status"
                                } else {
                                    "Refresh server bridge status"
                                }
                            },
                        ) {
                            if (isCheckingBridges) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(
                                    painter = painterResource(R.drawable.ic_refresh),
                                    contentDescription = null,
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (snapshot.needsAttention && activeSection != SettingsSection.SYSTEM) {
                    SettingsInlineNotice(
                        text = if (!snapshot.allRuntimeGranted) {
                            "Required permissions need attention for screen-off and headset PTT."
                        } else {
                            "Battery exemption is recommended so Android keeps screen-off audio alive."
                        },
                        tone = if (!snapshot.allRuntimeGranted) SettingsNoticeTone.ERROR else SettingsNoticeTone.WARNING,
                        actionLabel = "Review",
                        onAction = {
                            isReorderingTts = false
                            onSelectSection(SettingsSection.SYSTEM)
                        },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsSection.entries.forEach { section ->
                        val selected = activeSection == section
                        val showAttentionDot = section == SettingsSection.SYSTEM && snapshot.needsAttention
                        FilterChip(
                            selected = selected,
                            onClick = {
                                if (section != SettingsSection.VOICE) {
                                    isReorderingTts = false
                                }
                                onSelectSection(section)
                            },
                            label = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(section.title)
                                    if (showAttentionDot) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.error),
                                        )
                                    }
                                }
                            },
                            colors = tonalSelectedChipColors(),
                            border = tonalSelectedChipBorder(selected),
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            tabStateHolder.SaveableStateProvider(key = activeSection.name) {
                val sectionScrollState = rememberScrollState()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 640.dp)
                            .fillMaxWidth()
                            .verticalScroll(sectionScrollState)
                            .padding(horizontal = 16.dp)
                            .padding(top = 14.dp, bottom = 28.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        when (activeSection) {
                            SettingsSection.CONTROLS -> ControlsSettingsTab(
                                snapshot = snapshot,
                                controlScheme = controlScheme,
                                onApplyControlPreset = onApplyControlPreset,
                                onToggleUseBluetoothMic = onToggleUseBluetoothMic,
                                onSelectBluetoothCaptureMode = onSelectBluetoothCaptureMode,
                                onSelectTelecomHangupAction = onSelectTelecomHangupAction,
                                onSelectHeadsetTapMode = onSelectHeadsetTapMode,
                                onToggleAvrcpTrackControls = onToggleAvrcpTrackControls,
                                onSelectVolumeKeyRecordingMode = onSelectVolumeKeyRecordingMode,
                                onSelectVolumeKeyDraftMode = onSelectVolumeKeyDraftMode,
                                onToggleMirrorRecordingNotification = onToggleMirrorRecordingNotification,
                                onRequestPermissions = onRequestPermissions,
                            )

                            SettingsSection.VOICE -> VoiceSettingsTab(
                                servers = servers,
                                activeServer = activeServer,
                                isConnected = isConnected,
                                bridgeStatus = bridgeStatus,
                                onRefreshBridgeStatus = onRefreshBridgeStatus,
                                isUsingCustomServerVoice = isUsingCustomServerVoice,
                                onToggleCustomServerVoice = onToggleCustomServerVoice,
                                ttsPipeline = ttsPipeline,
                                onUpdateTtsPipeline = onUpdateTtsPipeline,
                                isReorderingTts = isReorderingTts,
                                onToggleReorderingTts = { isReorderingTts = !isReorderingTts },
                                ttsInputMode = ttsInputMode,
                                onSelectTtsInputMode = onSelectTtsInputMode,
                                ttsPlaybackMode = ttsPlaybackMode,
                                onSelectTtsPlaybackMode = onSelectTtsPlaybackMode,
                                spokenDetailLevel = spokenDetailLevel,
                                onSelectSpokenDetailLevel = onSelectSpokenDetailLevel,
                                audioCueMode = audioCueMode,
                                onSelectAudioCueMode = onSelectAudioCueMode,
                                cuePackWarmState = cuePackWarmState,
                                roleVoiceProfiles = roleVoiceProfiles,
                                availableGeminiVoiceIds = availableGeminiVoiceIds,
                                availableMlKitVoiceNames = availableMlKitVoiceNames,
                                systemVoiceLabels = systemVoiceLabels,
                                availableLocalSystemVoices = availableLocalSystemVoices,
                                ttsCacheStats = ttsCacheStats,
                                onClearTtsCache = onClearTtsCache,
                                selectedGeminiVoice = selectedGeminiVoice,
                                selectedOpenAiVoice = selectedOpenAiVoice,
                                selectedSystemVoiceLabel = selectedSystemVoiceLabel,
                                onOpenVoicePickerForRole = onOpenVoicePickerForRole,
                                sttEngine = sttEngine,
                                onSelectSttEngine = onSelectSttEngine,
                                sttFallbackToParakeet = sttFallbackToParakeet,
                                onToggleSttFallback = onToggleSttFallback,
                                quickTurnDirectAnswer = quickTurnDirectAnswer,
                                onToggleQuickTurnDirectAnswer = onToggleQuickTurnDirectAnswer,
                                quickTranscriptCleanup = quickTranscriptCleanup,
                                onToggleQuickTranscriptCleanup = onToggleQuickTranscriptCleanup,
                                mlKitAdvancedStatus = mlKitAdvancedStatus,
                                mlKitBasicStatus = mlKitBasicStatus,
                                mlKitDownloadStatus = mlKitDownloadStatus,
                                isDownloadingMlKit = isDownloadingMlKit,
                                mlKitTtsStatus = mlKitTtsStatus,
                                mlKitTtsVoicesCount = mlKitTtsVoicesCount,
                                selectedMlKitTtsVoice = selectedMlKitTtsVoice,
                                onDownloadMlKitModel = onDownloadMlKitModel,
                            )

                            SettingsSection.SERVERS -> ServersSettingsTab(
                                servers = servers,
                                activeServer = activeServer,
                                serverUrl = serverUrl,
                                onServerUrlChange = onServerUrlChange,
                                serverLabel = serverLabel,
                                onServerLabelChange = onServerLabelChange,
                                password = password,
                                onPasswordChange = onPasswordChange,
                                showPassword = showPassword,
                                onToggleShowPassword = onToggleShowPassword,
                                isConnected = isConnected,
                                isAuthenticating = isAuthenticating,
                                authError = authError,
                                startWithAddServerOpen = startWithAddServerOpen,
                                onSelectServer = onSelectServer,
                                onRemoveServer = onRemoveServer,
                                onConnect = onConnect,
                                onDisconnect = onDisconnect,
                            )

                            SettingsSection.SYSTEM -> SystemSettingsTab(
                                snapshot = snapshot,
                                onRequestPermissions = onRequestPermissions,
                                onRequestBatteryExemption = onRequestBatteryExemption,
                                onOpenBubbleSettings = onOpenBubbleSettings,
                                onOpenTelemetryLog = onOpenTelemetryLog,
                                onOpenAudioDebug = onOpenAudioDebug,
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun formatMlKitBadge(status: MlKitAvailability?): String = when (status) {
    MlKitAvailability.AVAILABLE -> "Ready"
    MlKitAvailability.DOWNLOADABLE -> "Downloadable"
    MlKitAvailability.DOWNLOADING -> "Downloading"
    MlKitAvailability.UNAVAILABLE -> "Unavailable"
    null -> "Checking…"
}

internal fun formatCueWarmStatus(state: CuePackWarmState): String = when {
    state.isWarming -> "Warming vocal cues: ${state.warmedCount}/${state.totalCount}…"
    state.warmedCount > 0 ->
        "Vocal cues cached: ${state.warmedCount}/${state.totalCount} (${state.engine?.shortTitle ?: "Ready"} · ${state.voiceId ?: "Auto"})"
    else -> "Vocal cues warm automatically when armed"
}

internal fun formatTtsCacheStats(stats: TtsCacheStats): String {
    if (stats.totalEntries == 0) {
        return "Empty · summaries and synthesized audio are cached for instant offline re-reads"
    }
    val mb = stats.totalBytes / (1024.0 * 1024.0)
    val summaryLabel = if (stats.textEntries == 1) "summary" else "summaries"
    val clipLabel = if (stats.audioEntries == 1) "audio clip" else "audio clips"
    return String.format(
        Locale.US,
        "%.1f MB · %d %s · %d %s",
        mb,
        stats.textEntries,
        summaryLabel,
        stats.audioEntries,
        clipLabel,
    )
}
