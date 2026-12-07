package com.openchamber.ptt.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.openchamber.ptt.audio.TelecomHangupAction
import com.openchamber.ptt.service.BluetoothCaptureMode
import com.openchamber.ptt.service.ControlHintFormatter
import com.openchamber.ptt.service.ControlPreset
import com.openchamber.ptt.service.ControlSchemeConfig
import com.openchamber.ptt.service.HeadsetTapMode
import com.openchamber.ptt.service.VolumeKeyDraftMode
import com.openchamber.ptt.service.VolumeKeyRecordingMode

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ControlsSettingsTab(
    snapshot: PermissionStatusSnapshot,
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
    onRequestPermissions: () -> Unit,
) {
    val activePreset = controlScheme.resolvedPreset

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(
            title = "Control Preset",
            subtitle = "Device-global headset and button defaults. Any control below can be tuned individually.",
            trailingBadge = if (activePreset == ControlPreset.CUSTOM) ControlPreset.CUSTOM.shortLabel else null,
        )

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(ControlPreset.STANDARD, ControlPreset.SHOKZ_SINGLE_TAP).forEach { preset ->
                val selected = activePreset == preset
                FilterChip(
                    selected = selected,
                    onClick = { onApplyControlPreset(preset) },
                    label = { Text(preset.shortLabel) },
                    colors = tonalSelectedChipColors(),
                    border = tonalSelectedChipBorder(selected),
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }

        ActiveGestureMapCard(
            rows = ControlHintFormatter.formatGestureMapRows(controlScheme),
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(title = "Capture Mic & Bluetooth")

        SettingsGroupCard {
            SettingsSwitchRow(
                title = "Headset mic during recording",
                subtitle = "Off keeps stereo media audio and uses phone mic. On routes microphone via Bluetooth while recording.",
                checked = controlScheme.useBluetoothMic,
                onCheckedChange = onToggleUseBluetoothMic,
            )

            SettingsGroupDivider()

            SettingsChoiceGroup(
                label = "Bluetooth capture mode",
                options = BluetoothCaptureMode.entries.map {
                    SettingsChoiceOption(it, it.shortLabel)
                },
                selectedValue = controlScheme.bluetoothCaptureMode,
                onSelect = onSelectBluetoothCaptureMode,
                helperText = if (!controlScheme.useBluetoothMic) {
                    "${controlScheme.bluetoothCaptureMode.description} Applies whenever Headset mic is enabled."
                } else {
                    controlScheme.bluetoothCaptureMode.description
                },
            )

            if (controlScheme.isTelecomCallEnabled) {
                SettingsGroupDivider()

                SettingsChoiceGroup(
                    label = "When headset hangs up call",
                    options = TelecomHangupAction.entries.map {
                        SettingsChoiceOption(it, it.shortLabel)
                    },
                    selectedValue = controlScheme.telecomHangupAction,
                    onSelect = onSelectTelecomHangupAction,
                    helperText = controlScheme.telecomHangupAction.description,
                )
            }
        }

        if (controlScheme.isTelecomCallEnabled && !controlScheme.useBluetoothMic) {
            SettingsInlineNotice(
                text = "Headset mic is currently off. Enable it to route recording through Call mode (HFP).",
                tone = SettingsNoticeTone.INFO,
                actionLabel = "Turn on",
                onAction = { onToggleUseBluetoothMic(true) },
            )
        }

        if (controlScheme.isTelecomCallEnabled && !snapshot.hasBluetoothConnect) {
            SettingsInlineNotice(
                text = "Bluetooth permission is recommended on Android 12+ to route calls to your headset.",
                tone = SettingsNoticeTone.WARNING,
                actionLabel = "Grant",
                onAction = onRequestPermissions,
            )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(title = "Headset Media Button")

        SettingsGroupCard {
            SettingsChoiceGroup(
                label = "Tap cadence",
                options = HeadsetTapMode.entries.map {
                    SettingsChoiceOption(it, it.shortLabel)
                },
                selectedValue = controlScheme.headsetTapMode,
                onSelect = onSelectHeadsetTapMode,
                helperText = controlScheme.headsetTapMode.description,
            )

            SettingsGroupDivider()

            SettingsSwitchRow(
                title = "AVRCP Next / Previous shortcuts",
                subtitle = "Next triggers 2x action and Previous triggers 3x action. Turn off if headset long-presses skip or discard accidentally.",
                checked = controlScheme.avrcpTrackControlsEnabled,
                onCheckedChange = onToggleAvrcpTrackControls,
            )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(
            title = "Phone Volume Keys (Screen Off)",
            subtitle = "Intercepted only while the screen is off; screen-on presses always control normal volume.",
        )

        SettingsGroupCard {
            SettingsSwitchRow(
                title = "Stop recording with volume keys",
                subtitle = "Android 15+ and standard AOSP (Pixel 12–14 ignores remote session volume); restores media volume immediately.",
                checked = controlScheme.volumeKeyRecordingMode.isEnabled,
                onCheckedChange = { enabled ->
                    onSelectVolumeKeyRecordingMode(
                        if (enabled) {
                            if (controlScheme.volumeKeyRecordingMode.isEnabled) {
                                controlScheme.volumeKeyRecordingMode
                            } else {
                                VolumeKeyRecordingMode.ANY_SEND
                            }
                        } else {
                            VolumeKeyRecordingMode.OFF
                        },
                    )
                },
            )

            if (controlScheme.volumeKeyRecordingMode.isEnabled) {
                SettingsGroupDivider()

                SettingsChoiceGroup(
                    label = "Recording volume action",
                    options = listOf(
                        VolumeKeyRecordingMode.ANY_SEND,
                        VolumeKeyRecordingMode.ANY_STAGE,
                        VolumeKeyRecordingMode.SPLIT_SEND_STAGE,
                    ).map { SettingsChoiceOption(it, it.shortLabel) },
                    selectedValue = controlScheme.volumeKeyRecordingMode,
                    onSelect = onSelectVolumeKeyRecordingMode,
                    helperText = controlScheme.volumeKeyRecordingMode.description,
                )
            }

            SettingsGroupDivider()

            SettingsSwitchRow(
                title = "Control staged draft with volume keys",
                subtitle = "Active screen-off during staged draft and draft preview playback instead of loudness adjustment.",
                checked = controlScheme.volumeKeyDraftMode.isEnabled,
                onCheckedChange = { enabled ->
                    onSelectVolumeKeyDraftMode(
                        if (enabled) {
                            if (controlScheme.volumeKeyDraftMode.isEnabled) {
                                controlScheme.volumeKeyDraftMode
                            } else {
                                VolumeKeyDraftMode.SEND_AND_DISCARD
                            }
                        } else {
                            VolumeKeyDraftMode.OFF
                        },
                    )
                },
            )

            if (controlScheme.volumeKeyDraftMode.isEnabled) {
                SettingsGroupDivider()

                SettingsChoiceGroup(
                    label = "Staged draft volume action",
                    options = listOf(
                        VolumeKeyDraftMode.SEND_AND_DISCARD,
                        VolumeKeyDraftMode.SEND_ONLY,
                    ).map { SettingsChoiceOption(it, it.shortLabel) },
                    selectedValue = controlScheme.volumeKeyDraftMode,
                    onSelect = onSelectVolumeKeyDraftMode,
                    helperText = controlScheme.volumeKeyDraftMode.description,
                )
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(title = "Smartwatch")

        SettingsGroupCard {
            SettingsSwitchRow(
                title = "Mirror recording control to watch",
                subtitle = "Posts a silent notification with 'Stop recording' during capture for Garmin and Wear OS.",
                checked = controlScheme.mirrorRecordingNotification,
                onCheckedChange = onToggleMirrorRecordingNotification,
            )
        }

        if (controlScheme.mirrorRecordingNotification && !snapshot.hasPostNotifications) {
            SettingsInlineNotice(
                text = "Notifications permission is required on Android 13+ for smartwatch apps to see recording controls.",
                tone = SettingsNoticeTone.ERROR,
                actionLabel = "Grant",
                onAction = onRequestPermissions,
            )
        }
    }
}
