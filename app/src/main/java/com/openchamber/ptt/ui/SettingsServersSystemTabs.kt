package com.openchamber.ptt.ui

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openchamber.ptt.R
import com.openchamber.ptt.bubble.BubbleAvailability
import com.openchamber.ptt.network.OpenChamberHttp
import com.openchamber.ptt.storage.ServerProfile

@Composable
internal fun ServersSettingsTab(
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
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    var showServerForm by rememberSaveable(startWithAddServerOpen, servers.size) {
        mutableStateOf(startWithAddServerOpen || servers.isEmpty() || activeServer?.isSignedIn != true)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsSectionHeading(
                title = "Saved Servers",
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    if (!showServerForm) {
                        onServerUrlChange("")
                        onServerLabelChange("")
                        onPasswordChange("")
                    }
                    showServerForm = !showServerForm
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(if (showServerForm) "Hide form" else "+ Add server")
            }
        }

        if (servers.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                servers.forEach { profile ->
                    val isActive = profile.id == activeServer?.id
                    val hasTrailingAction = !profile.isSignedIn || servers.size > 1
                    val statusLabel = buildString {
                        if (isActive) append("Active · ")
                        append(if (profile.isSignedIn) "Signed in" else "Sign in needed")
                        if (profile.voiceOverride != null) append(" · Custom voice")
                    }
                    val baseColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    val containerColor = if (isActive) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f).compositeOver(baseColor)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainer
                    }
                    val selectionBorder = if (isActive) {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.38f))
                    } else {
                        null
                    }
                    Surface(
                        color = containerColor,
                        border = selectionBorder,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clip(RoundedCornerShape(12.dp)),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 56.dp)
                                    .selectable(
                                        selected = isActive,
                                        role = Role.RadioButton,
                                        onClick = {
                                            onSelectServer(profile)
                                            if (!profile.isSignedIn) {
                                                showServerForm = true
                                            }
                                        },
                                    )
                                    .padding(
                                        start = 14.dp,
                                        end = if (hasTrailingAction) 10.dp else 14.dp,
                                        top = 10.dp,
                                        bottom = 10.dp,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = profile.displayLabel,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = profile.serverUrl,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = statusLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (profile.isSignedIn) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        },
                                    )
                                }
                                if (isActive) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_check),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            if (hasTrailingAction) {
                                VerticalDivider(
                                    modifier = Modifier.height(28.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                )
                                if (!profile.isSignedIn) {
                                    TextButton(
                                        onClick = {
                                            onSelectServer(profile)
                                            showServerForm = true
                                        },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                        modifier = Modifier
                                            .padding(horizontal = 4.dp)
                                            .heightIn(min = 48.dp),
                                    ) {
                                        Text("Sign in")
                                    }
                                } else {
                                    TextButton(
                                        onClick = { onRemoveServer(profile) },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                        modifier = Modifier
                                            .padding(horizontal = 4.dp)
                                            .heightIn(min = 48.dp),
                                    ) {
                                        Text("Remove")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showServerForm) {
            OutlinedTextField(
                value = serverLabel,
                onValueChange = onServerLabelChange,
                label = { Text("Label (optional, e.g. Workstation)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            ServerConnectionFields(
                serverUrl = serverUrl,
                onServerUrlChange = onServerUrlChange,
                password = password,
                onPasswordChange = onPasswordChange,
                showPassword = showPassword,
                onToggleShowPassword = onToggleShowPassword,
                isConnected = activeServer?.serverUrl.equals(
                    OpenChamberHttp.normalizeBaseUrl(serverUrl),
                    ignoreCase = true,
                ) && activeServer?.isSignedIn == true,
                isAuthenticating = isAuthenticating,
                authError = authError,
                onConnect = onConnect,
            )
        }

        if (isConnected && activeServer?.isSignedIn == true) {
            OutlinedButton(
                onClick = onDisconnect,
                enabled = !isAuthenticating,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp)
                    .heightIn(min = 48.dp),
            ) {
                Text("Sign out of ${activeServer.displayLabel}")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SystemSettingsTab(
    snapshot: PermissionStatusSnapshot,
    onRequestPermissions: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onOpenBubbleSettings: () -> Unit,
    onOpenTelemetryLog: () -> Unit,
    onOpenAudioDebug: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(title = "Permissions & Multitasking")

        SettingsGroupCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PermissionCheckRow(label = "Microphone", granted = snapshot.hasRecordAudio)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PermissionCheckRow(label = "Bluetooth Connect", granted = snapshot.hasBluetoothConnect)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    PermissionCheckRow(label = "Notifications", granted = snapshot.hasPostNotifications)
                }
                PermissionCheckRow(
                    label = "Floating Bubbles (${if (snapshot.bubbleAvailability == BubbleAvailability.AVAILABLE) "Enabled" else "Off"})",
                    granted = snapshot.bubbleAvailability == BubbleAvailability.AVAILABLE,
                )
                PermissionCheckRow(
                    label = "Unrestricted battery",
                    granted = snapshot.isIgnoringBatteryOptimizations,
                )
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!snapshot.allRuntimeGranted) {
                FilledTonalButton(
                    onClick = onRequestPermissions,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Grant")
                }
            }
            OutlinedButton(
                onClick = onOpenBubbleSettings,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text("Bubble Settings")
            }
            if (!snapshot.isIgnoringBatteryOptimizations) {
                OutlinedButton(
                    onClick = onRequestBatteryExemption,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Battery")
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeading(title = "Diagnostics")

        SettingsGroupCard {
            SettingsChevronRow(
                title = "Voice UX Telemetry Log",
                onClick = onOpenTelemetryLog,
                subtitle = "Capture latencies, tap counts, and local JSONL export.",
            )
            SettingsGroupDivider()
            SettingsChevronRow(
                title = "Live Audio & BT Debug",
                onClick = onOpenAudioDebug,
                subtitle = "Real-time SCO, Telecom, media-button, and volume-key monitor.",
            )
        }
    }
}
