package com.openchamber.ptt

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openchamber.ptt.auth.AuthClient
import com.openchamber.ptt.bubble.BubbleAvailability
import com.openchamber.ptt.bubble.BubbleHelper
import com.openchamber.ptt.diagnostics.AudioDebugRegistry
import com.openchamber.ptt.diagnostics.AudioPlatformDiagnosticMonitor
import com.openchamber.ptt.logging.VoiceUxLogger
import com.openchamber.ptt.network.OpenChamberHttp
import com.openchamber.ptt.service.BluetoothCaptureMode
import com.openchamber.ptt.service.PttForegroundService
import com.openchamber.ptt.service.PttState
import com.openchamber.ptt.session.SessionRepository
import com.openchamber.ptt.storage.TokenStore
import com.openchamber.ptt.tts.SttEngine
import com.openchamber.ptt.tts.TtsClient
import com.openchamber.ptt.tts.TtsInputMode
import com.openchamber.ptt.tts.VoiceRole
import com.openchamber.ptt.ui.AudioDebugScreen
import com.openchamber.ptt.ui.HeroPttControl
import com.openchamber.ptt.ui.PermissionCheckRow
import com.openchamber.ptt.ui.PermissionStatusSnapshot
import com.openchamber.ptt.ui.PermissionWarningBanner
import com.openchamber.ptt.ui.ServerConnectionFields
import com.openchamber.ptt.ui.SessionPill
import com.openchamber.ptt.ui.SettingsScreen
import com.openchamber.ptt.ui.SettingsSection
import com.openchamber.ptt.ui.SpokenDetailSlider
import com.openchamber.ptt.ui.StagedDraftCard
import com.openchamber.ptt.ui.StatusPill
import com.openchamber.ptt.ui.TurnTranscriptPanel
import com.openchamber.ptt.ui.VoiceCockpitSheets
import com.openchamber.ptt.ui.VoicePickerScreen
import com.openchamber.ptt.ui.VoiceUxLogScreen
import com.openchamber.ptt.ui.copyPlainTextToClipboard
import com.openchamber.ptt.ui.launchBatteryOptimizationSettings
import com.openchamber.ptt.ui.rememberVoiceCockpitState
import com.openchamber.ptt.ui.theme.OpenChamberPttTheme
import com.openchamber.ptt.voice.MlKitDownloadEvent
import com.openchamber.ptt.voice.MlKitStatusReport
import com.openchamber.ptt.voice.MlKitSttClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

class MainActivity : ComponentActivity() {
    private var boundService by mutableStateOf<PttForegroundService?>(null)
    private var isServiceBound = false
    private var pendingSettingsSection by mutableStateOf<SettingsSection?>(null)
    private var isViewingAudioDebug: Boolean = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? PttForegroundService.PttBinder
            boundService = binder?.service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        consumeIntentExtras(intent)

        val appContext = applicationContext
        val tokenStore = TokenStore.getInstance(appContext)
        val httpClient = OpenChamberHttp.createClient(
            tokenForUrlProvider = { url -> tokenStore.getTokenForUrl(url) },
        )
        val authClient = AuthClient(httpClient)
        val sessionRepository = SessionRepository(httpClient)
        val ttsClient = TtsClient(httpClient)

        setContent {
            OpenChamberPttTheme {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    OpenChamberPttScreen(
                        tokenStore = tokenStore,
                        authClient = authClient,
                        sessionRepository = sessionRepository,
                        ttsClient = ttsClient,
                        boundService = boundService,
                        pendingSettingsSection = pendingSettingsSection,
                        onConsumePendingSettingsSection = { pendingSettingsSection = null },
                        onViewingAudioDebugChanged = { isViewingAudioDebug = it },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIntentExtras(intent)
    }

    private fun consumeIntentExtras(intent: Intent?) {
        val raw = intent?.getStringExtra(EXTRA_OPEN_SETTINGS_SECTION)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return
        val section = runCatching { SettingsSection.valueOf(raw) }.getOrNull() ?: SettingsSection.CONTROLS
        pendingSettingsSection = section
        intent.removeExtra(EXTRA_OPEN_SETTINGS_SECTION)
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, PttForegroundService::class.java)
        isServiceBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            boundService?.stopVoicePreview()
        }
        if (isServiceBound) {
            runCatching { unbindService(serviceConnection) }
            isServiceBound = false
        }
        boundService = null
        super.onStop()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isViewingAudioDebug && event != null) {
            AudioPlatformDiagnosticMonitor.recordForegroundKeyEvent(event)
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (isViewingAudioDebug && event != null) {
            AudioPlatformDiagnosticMonitor.recordForegroundKeyEvent(event)
        }
        return super.onKeyUp(keyCode, event)
    }

    companion object {
        const val DEFAULT_SERVER_URL = ""
        const val EXTRA_OPEN_SETTINGS_SECTION = "com.openchamber.ptt.extra.OPEN_SETTINGS_SECTION"
    }
}

private sealed interface MainRoute {
    data object Cockpit : MainRoute
    data object Settings : MainRoute
    data class VoicePicker(
        val initialRole: VoiceRole = VoiceRole.AGENT,
        val openedFromSettings: Boolean = false,
    ) : MainRoute
    data object VoiceUxLog : MainRoute
    data object AudioDebug : MainRoute
}

private val mainRouteStackSaver = listSaver<List<MainRoute>, String>(
    save = { stack ->
        stack.map { route ->
            when (route) {
                MainRoute.Cockpit -> "cockpit"
                MainRoute.Settings -> "settings"
                is MainRoute.VoicePicker -> "voice:${route.initialRole.name}:${if (route.openedFromSettings) 1 else 0}"
                MainRoute.VoiceUxLog -> "telemetry"
                MainRoute.AudioDebug -> "audio_debug"
            }
        }
    },
    restore = { encoded ->
        encoded.mapNotNull { item ->
            when {
                item == "cockpit" -> MainRoute.Cockpit
                item == "settings" -> MainRoute.Settings
                item == "telemetry" -> MainRoute.VoiceUxLog
                item == "audio_debug" -> MainRoute.AudioDebug
                item.startsWith("voice:") -> {
                    val parts = item.split(":")
                    val role = parts.getOrNull(1)?.let { r ->
                        runCatching { VoiceRole.valueOf(r) }.getOrNull()
                    } ?: VoiceRole.AGENT
                    val fromSettings = parts.getOrNull(2) == "1"
                    MainRoute.VoicePicker(initialRole = role, openedFromSettings = fromSettings)
                }
                else -> null
            }
        }.ifEmpty { listOf(MainRoute.Cockpit) }
    },
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun OpenChamberPttScreen(
    tokenStore: TokenStore,
    authClient: AuthClient,
    sessionRepository: SessionRepository,
    ttsClient: TtsClient,
    boundService: PttForegroundService?,
    pendingSettingsSection: SettingsSection? = null,
    onConsumePendingSettingsSection: () -> Unit = {},
    onViewingAudioDebugChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var authError by remember { mutableStateOf<String?>(null) }
    val cockpit = rememberVoiceCockpitState(
        tokenStore = tokenStore,
        sessionRepository = sessionRepository,
        ttsClient = ttsClient,
        boundService = boundService,
        defaultStatusText = "Ready",
        requireMicForAutoLoad = false,
        onSessionExpiredAuthError = { authError = it },
    )

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        cockpit.refreshPermissionSnapshot()
    }

    var serverUrl by rememberSaveable {
        mutableStateOf(cockpit.activeServer?.serverUrl ?: MainActivity.DEFAULT_SERVER_URL)
    }
    var serverLabelInput by rememberSaveable { mutableStateOf(cockpit.activeServer?.label.orEmpty()) }
    var password by rememberSaveable { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    var isAuthenticating by remember { mutableStateOf(false) }

    var routeStack by rememberSaveable(stateSaver = mainRouteStackSaver) {
        mutableStateOf(listOf(MainRoute.Cockpit))
    }
    var openAddServerInSettings by rememberSaveable { mutableStateOf(false) }
    var settingsSection by rememberSaveable { mutableStateOf(SettingsSection.CONTROLS) }
    val routeStateHolder = rememberSaveableStateHolder()
    val currentRoute = routeStack.lastOrNull() ?: MainRoute.Cockpit
    val viewingAudioDebug = currentRoute == MainRoute.AudioDebug

    DisposableEffect(viewingAudioDebug) {
        onViewingAudioDebugChanged(viewingAudioDebug)
        onDispose {
            if (viewingAudioDebug) {
                onViewingAudioDebugChanged(false)
            }
        }
    }

    fun openSettingsRoute(section: SettingsSection, addServerOpen: Boolean = false) {
        settingsSection = section
        openAddServerInSettings = addServerOpen
        val base = routeStack.filterNot { it is MainRoute.Settings }
        routeStack = base + MainRoute.Settings
    }

    fun pushRoute(route: MainRoute) {
        if (routeStack.lastOrNull() != route) {
            routeStack = routeStack + route
        }
    }

    fun popRoute() {
        val top = routeStack.lastOrNull()
        if (top is MainRoute.VoicePicker) {
            cockpit.stopVoicePreview()
        }
        if (top is MainRoute.Settings) {
            openAddServerInSettings = false
        }
        if (routeStack.size > 1) {
            routeStack = routeStack.dropLast(1)
        }
    }

    fun popToCockpit() {
        cockpit.stopVoicePreview()
        openAddServerInSettings = false
        routeStack = listOf(MainRoute.Cockpit)
    }

    LaunchedEffect(pendingSettingsSection) {
        val target = pendingSettingsSection ?: return@LaunchedEffect
        openSettingsRoute(target, addServerOpen = false)
        onConsumePendingSettingsSection()
    }

    val fallbackUxLogger = remember(context) { VoiceUxLogger(context) }
    DisposableEffect(fallbackUxLogger) {
        onDispose { fallbackUxLogger.close() }
    }
    var uxSummary by remember { mutableStateOf(VoiceUxLogger.EMPTY_SUMMARY) }

    fun refreshTelemetrySummary() {
        scope.launch(Dispatchers.IO) {
            val next = boundService?.readVoiceUxSummary() ?: fallbackUxLogger.readSummary()
            withContext(Dispatchers.Main) {
                uxSummary = next
            }
        }
    }

    val mlKitClient = remember { MlKitSttClient() }
    var mlKitAdvancedStatus by remember { mutableStateOf<MlKitStatusReport?>(null) }
    var mlKitBasicStatus by remember { mutableStateOf<MlKitStatusReport?>(null) }
    var mlKitDownloadStatus by remember { mutableStateOf<String?>(null) }
    var isDownloadingMlKit by remember { mutableStateOf(false) }
    val refreshMlKitSttJobHolder = remember { object { var job: Job? = null } }

    LaunchedEffect(cockpit.activeServer?.id, cockpit.activeServer?.serverUrl) {
        val active = cockpit.activeServer
        if (active != null) {
            serverUrl = active.serverUrl
        }
    }

    fun refreshMlKitSttStatuses(force: Boolean = true) {
        if (refreshMlKitSttJobHolder.job?.isActive == true) {
            return
        }
        if (!force && mlKitAdvancedStatus != null && mlKitBasicStatus != null) {
            return
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                mlKitAdvancedStatus = mlKitClient.checkAvailability(SttEngine.MLKIT_GENAI_ADVANCED, context)
                mlKitBasicStatus = mlKitClient.checkAvailability(SttEngine.MLKIT_GENAI_BASIC, context)
            } finally {
                if (refreshMlKitSttJobHolder.job === coroutineContext[Job]) {
                    refreshMlKitSttJobHolder.job = null
                }
            }
        }
        refreshMlKitSttJobHolder.job = job
        job.start()
    }

    LaunchedEffect(currentRoute) {
        when (currentRoute) {
            MainRoute.Settings -> {
                refreshMlKitSttStatuses(force = false)
                cockpit.refreshMlKitTtsStatus(force = false)
                cockpit.refreshSystemVoices(force = false)
                cockpit.refreshBridgeStatus(force = false)
            }
            is MainRoute.VoicePicker -> {
                cockpit.ensureVoiceCatalogLoaded()
            }
            MainRoute.VoiceUxLog -> {
                refreshTelemetrySummary()
            }
            MainRoute.AudioDebug -> {
                AudioPlatformDiagnosticMonitor.refreshSnapshot(context)
            }
            MainRoute.Cockpit -> Unit
        }
    }

    LaunchedEffect(currentRoute, cockpit.cuePackWarmState.isWarming) {
        if (currentRoute == MainRoute.Settings) {
            cockpit.refreshTtsCacheStats()
        }
    }

    fun performConnect() {
        val normalizedUrl = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        if (normalizedUrl.isBlank()) {
            authError = "Server URL is required"
            return
        }
        if (password.isBlank()) {
            authError = "Password is required"
            return
        }
        scope.launch {
            isAuthenticating = true
            authError = null
            try {
                val token = authClient.authenticate(
                    serverUrl = normalizedUrl,
                    password = password,
                    dedupeKey = "mobile:android:ptt:${tokenStore.getOrCreateInstallId()}",
                )
                val prevActiveId = tokenStore.getActiveServer()?.id
                val profile = tokenStore.upsertServer(
                    serverUrl = normalizedUrl,
                    label = serverLabelInput.takeIf { it.isNotBlank() },
                    token = token,
                    makeActive = true,
                )
                serverUrl = profile.serverUrl
                serverLabelInput = ""
                password = ""
                openAddServerInSettings = false
                cockpit.syncServerStateFromStore()
                if (prevActiveId != profile.id) {
                    cockpit.clearVoicesCache()
                    if (boundService != null) {
                        boundService.onActiveSessionOrServerChanged()
                    } else {
                        cockpit.refreshBridgeStatus(force = true)
                    }
                } else {
                    cockpit.refreshBridgeStatus(force = true)
                }
                cockpit.refreshSessions()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                authError = t.message ?: "Authentication failed"
            } finally {
                isAuthenticating = false
            }
        }
    }

    fun performDisconnectActiveServer() {
        val target = tokenStore.getActiveServer()
        if (target != null) {
            boundService?.disarm()
            tokenStore.clearAuth(target.id)
        }
        BubbleHelper.dismissBubble(context)
        cockpit.syncServerStateFromStore()
        if (!cockpit.isConnected) {
            cockpit.clearServerGroups()
        } else {
            cockpit.refreshSessions()
        }
        authError = null
        cockpit.clearSessionsError()
    }

    fun launchBubble() {
        cockpit.refreshPermissionSnapshot()
        val snapshot = cockpit.permissionSnapshot
        when (snapshot.bubbleAvailability) {
            BubbleAvailability.AVAILABLE -> {
                val bubble = BubbleHelper.formatBubbleContent(
                    sessionTitle = cockpit.pinnedSession?.title,
                    statusSummary = cockpit.statusText,
                    feed = cockpit.responseFeed,
                    userTranscript = cockpit.lastTranscript,
                    lastReply = cockpit.lastReply,
                )
                val ok = BubbleHelper.showOrUpdateBubble(
                    context = context,
                    sessionTitle = bubble.sessionTitle,
                    statusSummary = bubble.statusSummary,
                    userPrompt = bubble.userPrompt,
                    agentReply = bubble.agentReply,
                    autoExpand = true,
                )
                if (!ok) {
                    scope.launch {
                        val res = snackbarHostState.showSnackbar(
                            message = "Could not open floating bubble — check notification bubble settings",
                            actionLabel = "Settings",
                            duration = SnackbarDuration.Long,
                        )
                        if (res == SnackbarResult.ActionPerformed) {
                            BubbleHelper.openBubbleSettings(context)
                        }
                    }
                }
            }

            BubbleAvailability.DISABLED_BY_USER -> {
                scope.launch {
                    val res = snackbarHostState.showSnackbar(
                        message = "Allow Bubbles for OpenChamber PTT in Android settings",
                        actionLabel = "Settings",
                        duration = SnackbarDuration.Long,
                    )
                    if (res == SnackbarResult.ActionPerformed) {
                        BubbleHelper.openBubbleSettings(context)
                    }
                }
            }

            BubbleAvailability.NOTIFICATIONS_DISABLED -> {
                val missing = snapshot.missingPermissions
                if (missing.isNotEmpty()) {
                    permissionLauncher.launch(missing.toTypedArray())
                } else {
                    BubbleHelper.openBubbleSettings(context)
                }
            }
        }
    }

    val isOperateReady = cockpit.isOperateReady

    val routeKey = when (currentRoute) {
        MainRoute.Cockpit -> "cockpit"
        MainRoute.Settings -> "settings"
        is MainRoute.VoicePicker -> "voice_${currentRoute.initialRole.name}_${currentRoute.openedFromSettings}"
        MainRoute.VoiceUxLog -> "telemetry"
        MainRoute.AudioDebug -> "audio_debug"
    }

    routeStateHolder.SaveableStateProvider(key = routeKey) {
        when (currentRoute) {
            MainRoute.Cockpit -> {
                Scaffold(
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    text = "OpenChamber PTT",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            actions = {
                                if (isOperateReady) {
                                    IconButton(onClick = { launchBubble() }) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_chat_bubble),
                                            contentDescription = "Float voice bubble",
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        openSettingsRoute(SettingsSection.CONTROLS, addServerOpen = false)
                                    },
                                ) {
                                    Box {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_settings),
                                            contentDescription = if (cockpit.permissionSnapshot.needsAttention) {
                                                "Settings, permissions or sign-in attention needed"
                                            } else {
                                                "Settings"
                                            },
                                        )
                                        if (cockpit.permissionSnapshot.needsAttention) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .align(Alignment.TopEnd)
                                                    .background(
                                                        color = MaterialTheme.colorScheme.error,
                                                        shape = CircleShape,
                                                    ),
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    },
                ) { innerPadding ->
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .imePadding(),
                    ) {
                        val isWideLayout = (maxWidth >= 600.dp || (maxWidth >= 540.dp && maxWidth > maxHeight)) &&
                            isOperateReady

                        @Composable
                        fun renderPrimaryControls() {
                            SessionPill(
                                pinnedSession = cockpit.pinnedSession,
                                isConnected = cockpit.isConnected,
                                isLoading = cockpit.isLoadingSessions,
                                serverLabel = cockpit.activeServer?.displayLabel,
                                showServerLabel = cockpit.servers.size > 1,
                                onClick = { cockpit.openSessionPicker() },
                            )

                            if (!cockpit.sessionsError.isNullOrBlank()) {
                                Text(
                                    text = cockpit.sessionsError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }

                            if (cockpit.pttState == PttState.PERMISSION_BLOCKED) {
                                PermissionWarningBanner(
                                    toolName = cockpit.permissionPrompt ?: "tool",
                                    canReArm = cockpit.canArm,
                                    onOpenOpenChamber = {
                                        cockpit.openInOfficialApp(fallbackServerUrl = serverUrl)
                                    },
                                    onReArm = { cockpit.armPtt() },
                                )
                            }

                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center,
                            ) {
                                StatusPill(pttState = cockpit.pttState)
                            }

                            HeroPttControl(
                                pttState = cockpit.pttState,
                                statusText = cockpit.statusText,
                                recordingStartedAtElapsedMs = cockpit.recordingStartedAt,
                                canArm = cockpit.canArm,
                                compact = isWideLayout,
                                onArm = { cockpit.armPtt() },
                                onTapPtt = { cockpit.tapPtt() },
                                onStageCapture = { cockpit.stageCurrentRecording() },
                                onDiscard = { cockpit.discardCurrent() },
                                onPullBackToDraft = { cockpit.pullBackToDraft() },
                                sendGraceRemainingMs = cockpit.sendGraceRemainingMs,
                                pendingQuickTranscript = cockpit.pendingQuickTranscript,
                                controlScheme = cockpit.controlSchemeConfig,
                                hasDraft = cockpit.activeDraft != null,
                                isStandalonePlayback = cockpit.isStandalonePlayback,
                            )

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val headsetMicLabel = if (cockpit.useBluetoothMic &&
                                    cockpit.bluetoothCaptureMode == BluetoothCaptureMode.TELECOM_HFP
                                ) {
                                    "Headset mic · Call"
                                } else {
                                    "Headset mic"
                                }
                                FilterChip(
                                    selected = cockpit.useBluetoothMic,
                                    onClick = { cockpit.toggleUseBluetoothMic() },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    label = { Text(headsetMicLabel) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_bluetooth_audio),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                )

                                AssistChip(
                                    onClick = { cockpit.openVoicePicker() },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    label = {
                                        Text(
                                            text = cockpit.activeVoiceChipLabel,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_graphic_eq),
                                            contentDescription = "Voice",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                )

                                if (cockpit.pttState != PttState.DISARMED) {
                                    AssistChip(
                                        onClick = { cockpit.disarmPtt() },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        label = { Text("Disarm") },
                                        leadingIcon = {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_power),
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        @Composable
                        fun renderSecondaryContent() {
                            if (cockpit.ttsInputMode == TtsInputMode.SUMMARIZED) {
                                SpokenDetailSlider(
                                    detailLevel = cockpit.spokenDetailLevel,
                                    onSelectLevel = { cockpit.selectSpokenDetailLevel(it) },
                                )
                            }

                            val activeDraft = cockpit.activeDraft
                            if (activeDraft != null && cockpit.pttState != PttState.WAITING_AGENT) {
                                StagedDraftCard(
                                    draft = activeDraft,
                                    pttState = cockpit.pttState,
                                    isOrganizing = cockpit.isOrganizingDraft,
                                    onUpdateDraftText = { cockpit.updateDraftText(it) },
                                    onCommitDraft = { cockpit.commitStagedDraft() },
                                    onReorganizeDraft = { cockpit.reorganizeCurrentDraft() },
                                    onRevertDraft = { cockpit.revertDraftToPrevious() },
                                    onDiscardDraft = { cockpit.discardStagedDraft(activeDraft) },
                                )
                            }

                            TurnTranscriptPanel(
                                lastTranscript = cockpit.lastTranscript,
                                lastReply = cockpit.lastReply,
                                lastSpokenSummary = cockpit.lastSpokenSummary,
                                lastTtsInfo = cockpit.lastTtsInfo,
                                serviceError = cockpit.serviceError,
                                pttState = cockpit.pttState,
                                responseFeed = cockpit.responseFeed,
                                showQueueStrip = true,
                                isSpeaking = cockpit.pttState == PttState.SPEAKING_TTS,
                                isPaused = cockpit.pttState == PttState.PAUSED_TTS,
                                playbackMode = cockpit.ttsPlaybackMode,
                                canReadAloud = cockpit.canReadAloud,
                                onReadAloudClick = { cockpit.readPreviousMessage() },
                                onStopPlaybackClick = { cockpit.stopPlayback() },
                                onStepResponse = { delta -> cockpit.stepResponse(delta) },
                                onSelectResponse = { messageId -> cockpit.selectResponse(messageId) },
                                onMarkAllRead = { cockpit.markAllResponsesRead() },
                                onDismissDirectAnswer = { cockpit.dismissDirectAnswer() },
                                onOpenInOpenChamber = if (cockpit.pinnedSession != null || serverUrl.isNotBlank()) {
                                    { cockpit.openInOfficialApp(fallbackServerUrl = serverUrl) }
                                } else {
                                    null
                                },
                            )
                        }

                        if (!isOperateReady) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                SetupFlowContent(
                                    snapshot = cockpit.permissionSnapshot,
                                    serverUrl = serverUrl,
                                    onServerUrlChange = { serverUrl = it },
                                    password = password,
                                    onPasswordChange = { password = it },
                                    showPassword = showPassword,
                                    onToggleShowPassword = { showPassword = !showPassword },
                                    isConnected = cockpit.isConnected,
                                    isAuthenticating = isAuthenticating,
                                    authError = authError,
                                    onRequestPermissions = {
                                        val missing = cockpit.permissionSnapshot.missingPermissions
                                        if (missing.isNotEmpty()) {
                                            permissionLauncher.launch(missing.toTypedArray())
                                        }
                                    },
                                    onRequestBatteryExemption = {
                                        launchBatteryOptimizationSettings(context)
                                    },
                                    onConnect = { performConnect() },
                                )
                            }
                        } else if (isWideLayout) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(0.95f)
                                        .fillMaxHeight()
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    renderPrimaryControls()
                                }
                                Column(
                                    modifier = Modifier
                                        .weight(1.05f)
                                        .fillMaxHeight()
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    renderSecondaryContent()
                                }
                            }
                        } else {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .widthIn(max = 560.dp)
                                        .fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    renderPrimaryControls()
                                    renderSecondaryContent()
                                }
                            }
                        }
                    }
                }
            }

            MainRoute.Settings -> {
                SettingsScreen(
                    activeSection = settingsSection,
                    onSelectSection = { settingsSection = it },
                    snapshot = cockpit.permissionSnapshot,
                    servers = cockpit.servers,
                    activeServer = cockpit.activeServer,
                    serverUrl = serverUrl,
                    onServerUrlChange = { serverUrl = it },
                    serverLabel = serverLabelInput,
                    onServerLabelChange = { serverLabelInput = it },
                    password = password,
                    onPasswordChange = { password = it },
                    showPassword = showPassword,
                    onToggleShowPassword = { showPassword = !showPassword },
                    isConnected = cockpit.isConnected,
                    isAuthenticating = isAuthenticating,
                    authError = authError,
                    startWithAddServerOpen = openAddServerInSettings,
                    onSelectServer = { targetServer ->
                        if (targetServer.isSignedIn) {
                            cockpit.switchToSignedInServer(targetServer)
                            serverUrl = targetServer.serverUrl
                        } else {
                            serverUrl = targetServer.serverUrl
                            serverLabelInput = targetServer.label
                            password = ""
                            authError = null
                        }
                    },
                    onRemoveServer = { targetServer ->
                        cockpit.removeServer(targetServer)
                    },
                    bridgeStatus = cockpit.bridgeStatus,
                    onRefreshBridgeStatus = {
                        cockpit.refreshBridgeStatus(force = true)
                    },
                    isUsingCustomServerVoice = cockpit.customServerId != null,
                    onToggleCustomServerVoice = { useCustom ->
                        cockpit.toggleCustomServerVoice(useCustom)
                    },
                    ttsPipeline = cockpit.ttsPipeline,
                    onUpdateTtsPipeline = { updated ->
                        cockpit.updateTtsPipeline(updated)
                    },
                    ttsInputMode = cockpit.ttsInputMode,
                    onSelectTtsInputMode = { mode ->
                        cockpit.selectTtsInputMode(mode)
                    },
                    ttsPlaybackMode = cockpit.ttsPlaybackMode,
                    onSelectTtsPlaybackMode = { mode ->
                        cockpit.selectTtsPlaybackMode(mode)
                    },
                    spokenDetailLevel = cockpit.spokenDetailLevel,
                    onSelectSpokenDetailLevel = { level ->
                        cockpit.selectSpokenDetailLevel(level)
                    },
                    audioCueMode = cockpit.audioCueMode,
                    onSelectAudioCueMode = { mode ->
                        cockpit.selectAudioCueMode(mode)
                    },
                    cuePackWarmState = cockpit.cuePackWarmState,
                    roleVoiceProfiles = cockpit.roleVoiceProfiles,
                    availableGeminiVoiceIds = cockpit.availableGeminiVoiceIds,
                    availableMlKitVoiceNames = cockpit.availableMlKitVoiceNames,
                    availableLocalSystemVoices = cockpit.localSystemVoiceNames,
                    systemVoiceLabels = cockpit.systemVoiceLabels,
                    ttsCacheStats = cockpit.ttsCacheStats,
                    onClearTtsCache = {
                        cockpit.clearTtsCache()
                    },
                    selectedGeminiVoice = cockpit.selectedVoice,
                    selectedOpenAiVoice = cockpit.selectedOpenAiVoice,
                    selectedSystemVoiceLabel = cockpit.selectedSystemVoiceLabel,
                    onOpenVoicePickerForRole = { targetRole ->
                        pushRoute(
                            MainRoute.VoicePicker(
                                initialRole = targetRole,
                                openedFromSettings = true,
                            ),
                        )
                    },
                    sttEngine = cockpit.sttEngine,
                    onSelectSttEngine = { engine ->
                        cockpit.selectSttEngine(engine)
                    },
                    sttFallbackToParakeet = cockpit.sttFallbackToParakeet,
                    onToggleSttFallback = { enabled ->
                        cockpit.toggleSttFallback(enabled)
                    },
                    quickTurnDirectAnswer = cockpit.quickTurnDirectAnswer,
                    onToggleQuickTurnDirectAnswer = { enabled ->
                        cockpit.toggleQuickTurnDirectAnswer(enabled)
                    },
                    quickTranscriptCleanup = cockpit.quickTranscriptCleanup,
                    onToggleQuickTranscriptCleanup = { enabled ->
                        cockpit.toggleQuickTranscriptCleanup(enabled)
                    },
                    mlKitAdvancedStatus = mlKitAdvancedStatus,
                    mlKitBasicStatus = mlKitBasicStatus,
                    mlKitDownloadStatus = mlKitDownloadStatus,
                    isDownloadingMlKit = isDownloadingMlKit,
                    mlKitTtsStatus = cockpit.mlKitTtsStatus,
                    mlKitTtsVoicesCount = cockpit.mlKitTtsVoices.size,
                    selectedMlKitTtsVoice = cockpit.selectedMlKitTtsVoice,
                    onDownloadMlKitModel = { targetEngine ->
                        scope.launch {
                            isDownloadingMlKit = true
                            mlKitDownloadStatus = "Starting download…"
                            try {
                                mlKitClient.downloadModel(targetEngine).collect { ev ->
                                    when (ev) {
                                        is MlKitDownloadEvent.Progress -> {
                                            val mb = ev.bytesDownloaded / (1024.0 * 1024.0)
                                            mlKitDownloadStatus = "Downloading %.1f MB…".format(mb)
                                        }
                                        MlKitDownloadEvent.Completed -> {
                                            mlKitDownloadStatus = "Model downloaded"
                                            refreshMlKitSttStatuses(force = true)
                                            cockpit.refreshMlKitTtsStatus(force = true)
                                        }
                                        is MlKitDownloadEvent.Failed -> {
                                            mlKitDownloadStatus = "Download failed: ${ev.message}"
                                        }
                                    }
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                mlKitDownloadStatus = "Download failed: ${t.message}"
                            } finally {
                                isDownloadingMlKit = false
                            }
                        }
                    },
                    onRequestPermissions = {
                        val missing = cockpit.permissionSnapshot.missingPermissions
                        if (missing.isNotEmpty()) {
                            permissionLauncher.launch(missing.toTypedArray())
                        }
                    },
                    onRequestBatteryExemption = {
                        launchBatteryOptimizationSettings(context)
                    },
                    onOpenBubbleSettings = {
                        BubbleHelper.openBubbleSettings(context)
                    },
                    onOpenTelemetryLog = {
                        refreshTelemetrySummary()
                        pushRoute(MainRoute.VoiceUxLog)
                    },
                    onOpenAudioDebug = {
                        pushRoute(MainRoute.AudioDebug)
                    },
                    controlScheme = cockpit.controlSchemeConfig,
                    onApplyControlPreset = { preset ->
                        cockpit.applyControlPreset(preset)
                    },
                    onToggleUseBluetoothMic = { enabled ->
                        cockpit.setUseBluetoothMic(enabled)
                    },
                    onSelectBluetoothCaptureMode = { mode ->
                        cockpit.selectBluetoothCaptureMode(mode)
                    },
                    onSelectTelecomHangupAction = { action ->
                        cockpit.selectTelecomHangupAction(action)
                    },
                    onSelectHeadsetTapMode = { mode ->
                        cockpit.selectHeadsetTapMode(mode)
                    },
                    onToggleAvrcpTrackControls = { enabled ->
                        cockpit.toggleAvrcpTrackControls(enabled)
                    },
                    onSelectVolumeKeyRecordingMode = { mode ->
                        cockpit.selectVolumeKeyRecordingMode(mode)
                    },
                    onSelectVolumeKeyDraftMode = { mode ->
                        cockpit.selectVolumeKeyDraftMode(mode)
                    },
                    onToggleMirrorRecordingNotification = { enabled ->
                        cockpit.setMirrorRecordingNotif(enabled)
                    },
                    onConnect = { performConnect() },
                    onDisconnect = {
                        performDisconnectActiveServer()
                        if (!cockpit.isConnected) {
                            popToCockpit()
                        }
                    },
                    onNavigateBack = { popRoute() },
                )
            }

            is MainRoute.VoicePicker -> {
                VoicePickerScreen(
                    ttsPipeline = cockpit.ttsPipeline,
                    roleProfiles = cockpit.roleVoiceProfiles,
                    initialRole = currentRoute.initialRole,
                    geminiVoices = cockpit.voices,
                    isLoadingGemini = cockpit.isLoadingVoices,
                    geminiError = cockpit.voicesError,
                    ttsBridgeReadiness = cockpit.bridgeStatus.ttsBridge,
                    onRefreshGemini = { cockpit.refreshGeminiVoicesAndBridge() },
                    onEnsureGeminiLoaded = { cockpit.refreshVoicesIfNeeded() },
                    onSelectGeminiVoice = { role, voiceId -> cockpit.selectRoleGeminiVoice(role, voiceId) },
                    mlKitStatus = cockpit.mlKitTtsStatus,
                    mlKitVoices = cockpit.mlKitTtsVoices,
                    mlKitDownloadStatus = cockpit.mlKitTtsDownloadStatus,
                    isDownloadingMlKit = cockpit.isDownloadingMlKitTts,
                    onRefreshMlKit = { cockpit.refreshMlKitTtsStatus() },
                    onSelectMlKitVoice = { role, voiceName -> cockpit.selectRoleMlKitVoice(role, voiceName) },
                    onDownloadMlKitVoice = { voiceName ->
                        cockpit.downloadMlKitTtsVoice(voiceName ?: cockpit.selectedMlKitTtsVoice)
                    },
                    onSelectOpenAiVoice = { role, voiceId -> cockpit.selectRoleOpenAiVoice(role, voiceId) },
                    systemVoices = cockpit.systemVoices,
                    localSystemVoiceNames = cockpit.localSystemVoiceNames,
                    isLoadingSystemVoices = cockpit.isLoadingSystemVoices,
                    onRefreshSystemVoices = { cockpit.refreshSystemVoices() },
                    onSelectSystemVoice = { role, voiceName -> cockpit.selectRoleSystemVoice(role, voiceName) },
                    onSetRolePreferredEngine = { role, engine -> cockpit.setRolePreferredEngine(role, engine) },
                    onPreviewVoice = { role, engine, voiceId ->
                        cockpit.previewVoiceSample(
                            role = role,
                            engine = engine,
                            voiceId = voiceId,
                            kokoroSpeakerId = cockpit.roleVoiceProfiles[role].kokoroSpeakerId,
                        )
                    },
                    onOpenTtsSettings = if (!currentRoute.openedFromSettings) {
                        {
                            cockpit.stopVoicePreview()
                            openSettingsRoute(SettingsSection.VOICE, addServerOpen = false)
                        }
                    } else {
                        { popRoute() }
                    },
                    onNavigateBack = { popRoute() },
                )
            }

            MainRoute.VoiceUxLog -> {
                VoiceUxLogScreen(
                    summary = uxSummary,
                    onRefresh = { refreshTelemetrySummary() },
                    onCopyJsonl = {
                        scope.launch(Dispatchers.IO) {
                            val jsonl = boundService?.exportVoiceUxLog() ?: fallbackUxLogger.exportJsonl()
                            withContext(Dispatchers.Main) {
                                copyPlainTextToClipboard(context, "OpenChamber Voice UX JSONL", jsonl)
                                Toast.makeText(context, "Copied Voice UX JSONL log", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onClear = {
                        scope.launch(Dispatchers.IO) {
                            boundService?.clearVoiceUxLog() ?: fallbackUxLogger.clear()
                            val next = boundService?.readVoiceUxSummary() ?: fallbackUxLogger.readSummary()
                            withContext(Dispatchers.Main) {
                                uxSummary = next
                            }
                        }
                    },
                    onNavigateBack = { popRoute() },
                )
            }

            MainRoute.AudioDebug -> {
                BackHandler(onBack = { popRoute() })
                AudioDebugScreen(
                    buffer = AudioDebugRegistry.shared,
                    onRefresh = { AudioPlatformDiagnosticMonitor.refreshSnapshot(context) },
                    onNavigateBack = { popRoute() },
                )
            }
        }
    }

    VoiceCockpitSheets(
        state = cockpit,
        onSignInServer = { targetServer ->
            serverUrl = targetServer.serverUrl
            serverLabelInput = targetServer.label
            password = ""
            authError = null
            openSettingsRoute(SettingsSection.SERVERS, addServerOpen = true)
        },
        onAddServer = {
            serverUrl = ""
            serverLabelInput = ""
            password = ""
            authError = null
            openSettingsRoute(SettingsSection.SERVERS, addServerOpen = true)
        },
        onOpenSettings = {
            openSettingsRoute(SettingsSection.VOICE, addServerOpen = false)
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SetupFlowContent(
    snapshot: PermissionStatusSnapshot,
    serverUrl: String,
    onServerUrlChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    showPassword: Boolean,
    onToggleShowPassword: () -> Unit,
    isConnected: Boolean,
    isAuthenticating: Boolean,
    authError: String?,
    onRequestPermissions: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onConnect: () -> Unit,
) {
    val showServerFirst = snapshot.hasRecordAudio
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = if (showServerFirst) "Connect to OpenChamber" else "Set up voice mode",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (showServerFirst) {
                    "Sign in to load your sessions and arm push-to-talk."
                } else {
                    "Grant microphone access and connect to your OpenChamber server once."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val serverCard: @Composable () -> Unit = {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "OpenChamber Server",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (isConnected) {
                            Text(
                                text = "Connected",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }

                    ServerConnectionFields(
                        serverUrl = serverUrl,
                        onServerUrlChange = onServerUrlChange,
                        password = password,
                        onPasswordChange = onPasswordChange,
                        showPassword = showPassword,
                        onToggleShowPassword = onToggleShowPassword,
                        isConnected = isConnected,
                        isAuthenticating = isAuthenticating,
                        authError = authError,
                        onConnect = onConnect,
                    )
                }
            }
        }

        val permissionsCard: @Composable () -> Unit = {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Permissions",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    PermissionCheckRow(label = "Microphone (voice capture)", granted = snapshot.hasRecordAudio)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        PermissionCheckRow(label = "Nearby devices (Bluetooth headset)", granted = snapshot.hasBluetoothConnect)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        PermissionCheckRow(label = "Notifications (Bubbles & status)", granted = snapshot.hasPostNotifications)
                    }
                    PermissionCheckRow(
                        label = "Unrestricted battery (optional)",
                        granted = snapshot.isIgnoringBatteryOptimizations,
                    )

                    if (!snapshot.allRuntimeGranted || !snapshot.isIgnoringBatteryOptimizations) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!snapshot.allRuntimeGranted) {
                                Button(
                                    onClick = onRequestPermissions,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("Grant Permissions")
                                }
                            }
                            if (!snapshot.isIgnoringBatteryOptimizations) {
                                OutlinedButton(
                                    onClick = onRequestBatteryExemption,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("Battery Exempt")
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showServerFirst) {
            serverCard()
            if (!snapshot.allRuntimeGranted || !snapshot.isIgnoringBatteryOptimizations) {
                permissionsCard()
            }
        } else {
            permissionsCard()
            serverCard()
        }
    }
}
