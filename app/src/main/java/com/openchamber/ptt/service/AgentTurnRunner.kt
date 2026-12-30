package com.openchamber.ptt.service

import android.os.SystemClock
import com.openchamber.ptt.audio.CueEvent
import com.openchamber.ptt.logging.VoiceUxLogger
import com.openchamber.ptt.storage.PinnedSession
import com.openchamber.ptt.storage.StagedDraft
import com.openchamber.ptt.storage.TokenStore
import com.openchamber.ptt.tts.TtsPlaybackResult
import com.openchamber.ptt.tts.TtsResumeBookmark
import com.openchamber.ptt.voice.AssistantResponseItem
import com.openchamber.ptt.voice.DirectVoiceAnswer
import com.openchamber.ptt.voice.EventStreamClient
import com.openchamber.ptt.voice.ParsedSessionRecord
import com.openchamber.ptt.voice.PromptOrganizer
import com.openchamber.ptt.voice.PromptTurnSettlement
import com.openchamber.ptt.voice.SessionClient
import com.openchamber.ptt.voice.TurnEvent
import com.openchamber.ptt.voice.VoiceControlDecision
import com.openchamber.ptt.voice.VoiceControlPlane
import com.openchamber.ptt.voice.VoiceReplyContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class AgentTurnRunner(
    private val scope: CoroutineScope,
    private val tokenStore: TokenStore,
    private val sessionClient: SessionClient,
    private val eventStreamClient: EventStreamClient,
    private val promptOrganizer: PromptOrganizer,
    private val voiceControlPlane: VoiceControlPlane,
    private val voiceUxLogger: VoiceUxLogger,
    private val speakTts: suspend (TtsSpeakRequest) -> TtsPlaybackResult,
    private val resumeTtsBookmark: (suspend (TtsResumeBookmark) -> TtsPlaybackResult)? = null,
    private val stopTts: () -> Unit = {},
    private val withStandalonePlaybackFocus: suspend (suspend () -> Unit) -> Unit = { it() },
    private val currentState: () -> PttState,
    private val activeSessionKey: () -> String?,
    private val currentStagedDraft: () -> StagedDraft?,
    private val updateStagedDraft: (StagedDraft?) -> Unit,
    private val currentPendingQuickTranscript: () -> String?,
    private val clearPendingQuickTranscript: () -> Unit,
    private val setPendingQuickTranscript: (String) -> Unit,
    private val currentLastReply: () -> String? = { null },
    private val updateLastReply: (String?) -> Unit = {},
    private val updateLastTranscript: (String?) -> Unit,
    private val updateLastSpokenSummary: (String?) -> Unit,
    private val updateStatusText: (String) -> Unit,
    private val setOrganizingDraft: (Boolean) -> Unit,
    private val syncActiveBubble: (statusSummary: String?) -> Unit,
    private val onTranscriptReady: (String?) -> Unit,
    private val onDraftPreviewReady: () -> PttTransition,
    private val onAgentCompleted: (hasTts: Boolean) -> Unit,
    private val onAgentInterrupted: () -> Unit,
    private val onPermissionAsked: (tool: String?) -> Unit,
    private val onPermissionResolved: () -> Unit,
    private val onTtsFinished: () -> Unit,
    private val onError: (message: String?, isAuthExpired: Boolean) -> Unit,
    private val onPostPermissionAlertNotification: (tool: String) -> Unit,
    private val onCancelPermissionAlertNotification: () -> Unit,
    private val observeTurnEvents: (serverUrl: String, sessionId: String) -> Flow<TurnEvent> =
        eventStreamClient::observeTurnEvents,
    private val buildVoiceReplyContext: () -> VoiceReplyContext = {
        VoiceReplyContext(focusedReply = currentLastReply())
    },
    private val currentReplyContextTargetMessageId: () -> String? = { null },
    private val onDirectAnswer: (DirectVoiceAnswer?) -> Unit = {},
    private val setActivePromptTurn: (Boolean) -> Unit = {},
    private val ensureAutoSpeakAnchorBeforeTurn: (baselineMessageId: String?, baselineCreatedAtMs: Long) -> Unit = { _, _ -> },
    private val ensureCursorSeededBeforeTurn: (baselineMessageId: String?, baselineCreatedAtMs: Long) -> Unit = { _, _ -> },
    private val syncForPromptTurnCompletion: (suspend (sentUserMessageId: String?, preSendLatestRecordId: String?) -> PromptTurnSettlement)? = null,
    private val onSyncForManualReadAloud: (suspend () -> Unit)? = null,
    private val hasCachedResponses: () -> Boolean = { !currentLastReply().isNullOrBlank() },
    private val nextAutoSpeakItem: () -> AssistantResponseItem? = { null },
    private val nextUnreadItem: () -> AssistantResponseItem? = { null },
    private val itemsForManualReadAloud: () -> List<AssistantResponseItem> = { emptyList() },
    private val findResponseById: (String) -> AssistantResponseItem? = { null },
    private val markItemHeard: (AssistantResponseItem) -> Unit = {},
    private val setSpeakingMessage: (String?) -> Unit = {},
    private val onSpeechAudibleStart: (messageId: String?, estimatedDurationMs: Long?) -> Unit = { _, _ -> },
    private val clockElapsedMs: () -> Long = { defaultElapsedMs() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timerDispatcher: CoroutineDispatcher = ioDispatcher,
    private val permissionAlertDelayMs: Long = PttForegroundService.PERMISSION_ALERT_DELAY_MS,
    private val eventStreamReadyTimeoutMs: Long = EVENT_STREAM_READY_TIMEOUT_MS,
    private val onPlayCue: (CueEvent) -> Unit = {},
    private val stillWorkingCueDelayMs: Long = DEFAULT_STILL_WORKING_DELAY_MS,
    private val speakPreview: (suspend (VoicePreviewRequest) -> Unit)? = null,
    private val isPlaybackFocusGranted: () -> Boolean = { true },
    private val disconnectedPollIntervalMs: Long = DEFAULT_DISCONNECTED_POLL_INTERVAL_MS,
    private val connectedHeartbeatPollIntervalMs: Long = DEFAULT_CONNECTED_HEARTBEAT_POLL_INTERVAL_MS,
    private val maxContinuousUnreachableMs: Long = DEFAULT_MAX_CONTINUOUS_UNREACHABLE_MS,
) {
    private sealed interface TurnLoopEvent {
        data class External(val event: TurnEvent) : TurnLoopEvent
        data class PermissionAlertDue(val token: Long) : TurnLoopEvent
        data class StillWorkingDue(val token: Long) : TurnLoopEvent
    }

    private sealed interface NextTurnEventResult {
        data class Received(val event: TurnEvent) : NextTurnEventResult
        data object Closed : NextTurnEventResult
    }

    private val turnLock = Any()
    private var activeTurnJob: Job? = null
    private var organizeJob: Job? = null
    private var activeOrganizeToken: Any? = null
    private val speechCoordinator = SpeechCoordinator(
        scope = scope,
        tokenStore = tokenStore,
        sessionClient = sessionClient,
        voiceUxLogger = voiceUxLogger,
        speakTts = speakTts,
        resumeTtsBookmark = resumeTtsBookmark,
        speakPreview = speakPreview,
        stopTts = stopTts,
        withStandalonePlaybackFocus = withStandalonePlaybackFocus,
        currentState = currentState,
        currentLastReply = currentLastReply,
        updateLastReply = updateLastReply,
        updateLastSpokenSummary = updateLastSpokenSummary,
        updateStatusText = updateStatusText,
        syncActiveBubble = syncActiveBubble,
        onTtsFinished = onTtsFinished,
        onError = onError,
        onSyncForManualReadAloud = onSyncForManualReadAloud,
        standaloneFallbackMode = (onSyncForManualReadAloud == null && syncForPromptTurnCompletion == null),
        hasCachedResponses = hasCachedResponses,
        nextAutoSpeakItem = nextAutoSpeakItem,
        nextUnreadItem = nextUnreadItem,
        itemsForManualReadAloud = itemsForManualReadAloud,
        findResponseById = findResponseById,
        markItemHeard = markItemHeard,
        setSpeakingMessage = setSpeakingMessage,
        onSpeechAudibleStart = onSpeechAudibleStart,
        ioDispatcher = ioDispatcher,
    )

    val isPlaybackActive: Boolean
        get() = speechCoordinator.isPlaybackActive

    suspend fun finalizeQuickTranscript(
        serverId: String,
        serverUrl: String,
        sessionKey: String,
        pinnedSession: PinnedSession,
        rawTranscript: String,
    ) {
        val trimmedRaw = rawTranscript.trim()
        val finalQuick = if (tokenStore.getEffectiveQuickTranscriptCleanup(serverId)) {
            val cleanupResult = promptOrganizer.cleanQuickTranscript(
                serverUrl = serverUrl,
                rawTranscript = trimmedRaw,
                sessionLabel = PttForegroundService.formatSpeechSessionLabel(pinnedSession),
            )
            voiceUxLogger.log(
                category = VoiceUxLogger.CAT_ORGANIZE,
                event = "quick_cleanup",
                sessionKey = sessionKey,
                metrics = mapOf(
                    "latencyMs" to cleanupResult.latencyMs,
                    "timedOut" to cleanupResult.timedOut,
                    "fallbackUsed" to cleanupResult.fallbackUsed,
                    "inputChars" to trimmedRaw.length,
                    "outputChars" to cleanupResult.text.length,
                ),
            )
            cleanupResult.text.ifBlank { trimmedRaw }
        } else {
            trimmedRaw
        }

        if (currentState() != PttState.TRANSCRIBING_SEND) {
            return
        }

        setPendingQuickTranscript(finalQuick)
        updateLastTranscript(finalQuick)
        syncActiveBubble(null)
        onTranscriptReady(finalQuick)
    }

    fun dispatchPrompt(fromStagedDraft: Boolean) {
        val activeServer = tokenStore.getActiveServer()
        val serverId = activeServer?.id
        val serverUrl = activeServer?.serverUrl
        val pinnedSession = activeServer?.lastPinnedSession
        if (serverId == null || serverUrl.isNullOrBlank() || pinnedSession == null) {
            onError("Server connection or pinned session is missing", false)
            return
        }
        val sessionKey = TokenStore.sessionKeyFor(serverId, pinnedSession)
        val promptText = if (fromStagedDraft) {
            (currentStagedDraft()?.organizedText ?: tokenStore.getStagedDraft(sessionKey)?.organizedText).orEmpty()
        } else {
            currentPendingQuickTranscript().orEmpty()
        }.trim()

        clearPendingQuickTranscript()
        if (promptText.isEmpty()) {
            onError("Cannot send empty prompt", false)
            return
        }
        updateLastTranscript(promptText)

        var jobRef: Job? = null
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                if (!fromStagedDraft) {
                    val customServerId = activeServer.takeIf { it.voiceOverride != null }?.id
                    val allowDirectAnswer = tokenStore.getEffectiveQuickTurnDirectAnswer(serverId)
                    val replyContext = if (allowDirectAnswer) buildVoiceReplyContext() else VoiceReplyContext()
                    val targetMessageId = if (allowDirectAnswer) currentReplyContextTargetMessageId() else null
                    val decision = voiceControlPlane.evaluateTurn(
                        serverUrl = serverUrl,
                        utterance = promptText,
                        replyContext = replyContext,
                        currentDetailLevel = tokenStore.getEffectiveSpokenDetailLevel(serverId),
                        currentInputMode = tokenStore.getEffectiveTtsInputMode(serverId),
                        allowDirectAnswer = allowDirectAnswer,
                        currentCueMode = tokenStore.getEffectiveAudioCueMode(serverId),
                    )
                    when (decision) {
                        is VoiceControlDecision.LiveTuning -> {
                            decision.detailLevel?.let { tokenStore.saveSpokenDetailLevel(it, customServerId) }
                            decision.inputMode?.let { tokenStore.saveTtsInputMode(it, customServerId) }
                            decision.cueMode?.let { tokenStore.saveAudioCueMode(it, customServerId) }
                            voiceUxLogger.log(
                                category = VoiceUxLogger.CAT_TURN,
                                event = "live_tuning",
                                sessionKey = sessionKey,
                                metrics = mapOf(
                                    "detailLevel" to decision.detailLevel?.name,
                                    "inputMode" to decision.inputMode?.name,
                                    "cueMode" to decision.cueMode?.name,
                                ),
                            )
                            updateStatusText(decision.confirmationSpeech)
                            syncActiveBubble(decision.confirmationSpeech)
                            onAgentCompleted(true)
                            if (currentState() == PttState.SPEAKING_TTS && isPlaybackFocusGranted()) {
                                speechCoordinator.enqueueOperatorSpeechAndAwait(
                                    serverId = serverId,
                                    serverUrl = serverUrl,
                                    pinnedSession = pinnedSession,
                                    text = decision.confirmationSpeech,
                                    speechKind = TTS_KIND_CONTROL,
                                )
                            }
                            return@launch
                        }

                        is VoiceControlDecision.AnswerDirectly -> {
                            voiceUxLogger.log(
                                category = VoiceUxLogger.CAT_TURN,
                                event = "answer_directly",
                                sessionKey = sessionKey,
                                metrics = mapOf("chars" to decision.spokenAnswer.length),
                            )
                            onDirectAnswer(
                                DirectVoiceAnswer(
                                    question = promptText,
                                    spokenAnswer = decision.spokenAnswer,
                                    targetMessageId = targetMessageId,
                                ),
                            )
                            updateStatusText(decision.spokenAnswer)
                            syncActiveBubble(decision.spokenAnswer)
                            onAgentCompleted(true)
                            if (currentState() == PttState.SPEAKING_TTS && isPlaybackFocusGranted()) {
                                speechCoordinator.enqueueOperatorSpeechAndAwait(
                                    serverId = serverId,
                                    serverUrl = serverUrl,
                                    pinnedSession = pinnedSession,
                                    text = decision.spokenAnswer,
                                    speechKind = TTS_KIND_CONTROL,
                                )
                            }
                            return@launch
                        }

                        VoiceControlDecision.PassThrough -> Unit
                    }
                }

                runAgentTurn(
                    serverId = serverId,
                    serverUrl = serverUrl,
                    pinnedSession = pinnedSession,
                    promptText = promptText,
                    fromStagedDraft = fromStagedDraft,
                )
            } finally {
                synchronized(turnLock) {
                    if (activeTurnJob === jobRef) {
                        activeTurnJob = null
                    }
                }
            }
        }
        jobRef = job

        val prev: Job?
        synchronized(turnLock) {
            prev = activeTurnJob
            activeTurnJob = job
        }
        prev?.cancel(CancellationException("Superseded by new prompt"))
        job.start()
    }

    internal fun enqueueOperatorSpeech(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        text: String,
        speechKind: String = TTS_KIND_CONTROL,
    ) {
        if (!isPlaybackFocusGranted()) return
        speechCoordinator.enqueueOperatorSpeech(
            serverId = serverId,
            serverUrl = serverUrl,
            pinnedSession = pinnedSession,
            text = text,
            speechKind = speechKind,
        )
    }

    internal suspend fun runAgentTurn(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        promptText: String,
        fromStagedDraft: Boolean,
    ) {
        val turnStartedMs = clockElapsedMs()
        val sessionKey = TokenStore.sessionKeyFor(serverId, pinnedSession)
        onDirectAnswer(null)
        try {
            val baselineWindow = sessionClient.fetchTurnsWindow(
                serverUrl = serverUrl,
                sessionId = pinnedSession.sessionId,
                directory = pinnedSession.directory,
                maxPages = 1,
                pageLimit = SessionClient.DEFAULT_PAGE_LIMIT,
            )
            val baselineSettledId = baselineWindow.latestSettledMessageId
            val baselineSettledCreatedAt = baselineSettledId?.let { id ->
                baselineWindow.records.firstOrNull { it.id == id }?.createdAtMs
            } ?: 0L
            val baselineAssistantId = baselineWindow.records
                .lastOrNull { it is ParsedSessionRecord.AssistantRecord }
                ?.id
            val preSendLatestRecordId = baselineWindow.records.lastOrNull()?.id

            val anchorId = baselineSettledId ?: baselineAssistantId
            val anchorCreatedAt = anchorId?.let { id ->
                baselineWindow.records.firstOrNull { it.id == id }?.createdAtMs
            } ?: 0L
            ensureAutoSpeakAnchorBeforeTurn(anchorId, anchorCreatedAt)
            ensureCursorSeededBeforeTurn(
                baselineSettledId,
                baselineSettledCreatedAt,
            )

            coroutineScope {
                val wsReady = CompletableDeferred<Unit>()
                val streamLock = Any()
                var preAcceptConnected = false
                var acceptingEvents = false
                val turnLoopEvents = Channel<TurnLoopEvent>(Channel.UNLIMITED)
                val eventCollectorJob = launch(ioDispatcher) {
                    try {
                        observeTurnEvents(
                            serverUrl,
                            pinnedSession.sessionId,
                        ).collect { event ->
                            var completeHandshake = false
                            synchronized(streamLock) {
                                if (acceptingEvents) {
                                    turnLoopEvents.trySend(TurnLoopEvent.External(event))
                                } else {
                                    when (event) {
                                        TurnEvent.StreamConnected -> {
                                            preAcceptConnected = true
                                            completeHandshake = true
                                        }
                                        TurnEvent.StreamDisconnected -> {
                                            preAcceptConnected = false
                                            if (syncForPromptTurnCompletion != null) {
                                                completeHandshake = true
                                            }
                                        }
                                        else -> Unit
                                    }
                                }
                            }
                            if (completeHandshake) {
                                wsReady.complete(Unit)
                            }
                        }
                    } finally {
                        wsReady.complete(Unit)
                        turnLoopEvents.close()
                    }
                }

                var nextTimerToken = 0L
                var activePermissionToken = 0L
                var activePermissionTool: String? = null
                var permissionDelayJob: Job? = null
                var activeStillWorkingToken = 0L
                var stillWorkingJob: Job? = null

                fun cancelStillWorkingTimer() {
                    activeStillWorkingToken = 0L
                    stillWorkingJob?.cancel()
                    stillWorkingJob = null
                }

                fun clearActivePermissionAlert(transitionResolvedState: Boolean) {
                    activePermissionToken = 0L
                    activePermissionTool = null
                    permissionDelayJob?.cancel()
                    permissionDelayJob = null
                    onCancelPermissionAlertNotification()
                    if (transitionResolvedState && currentState() == PttState.PERMISSION_BLOCKED) {
                        onPermissionResolved()
                    }
                    speechCoordinator.cancelPermissionAlert()
                }

                fun handlePermissionAlertDue(due: TurnLoopEvent.PermissionAlertDue) {
                    val tool = activePermissionTool
                    if (due.token == activePermissionToken && tool != null) {
                        activePermissionToken = 0L
                        activePermissionTool = null
                        permissionDelayJob = null
                        onPermissionAsked(tool)
                        onPostPermissionAlertNotification(tool)
                        speechCoordinator.enqueuePermissionAlert(
                            serverId = serverId,
                            serverUrl = serverUrl,
                            toolName = tool,
                        )
                    }
                }

                fun handleStillWorkingDue(due: TurnLoopEvent.StillWorkingDue) {
                    if (due.token == activeStillWorkingToken) {
                        activeStillWorkingToken = 0L
                        stillWorkingJob = null
                        if (currentState() == PttState.WAITING_AGENT) {
                            onPlayCue(CueEvent.STILL_WORKING)
                        }
                    }
                }

                suspend fun receiveNextTurnEvent(): NextTurnEventResult {
                    while (true) {
                        val res = turnLoopEvents.receiveCatching()
                        if (res.isClosed) {
                            return NextTurnEventResult.Closed
                        }
                        when (val item = res.getOrNull()) {
                            null -> return NextTurnEventResult.Closed
                            is TurnLoopEvent.PermissionAlertDue -> handlePermissionAlertDue(item)
                            is TurnLoopEvent.StillWorkingDue -> handleStillWorkingDue(item)
                            is TurnLoopEvent.External -> {
                                if (item.event !is TurnEvent.SyntheticArrived) {
                                    return NextTurnEventResult.Received(item.event)
                                }
                            }
                        }
                    }
                }

                try {
                    withTimeoutOrNull(eventStreamReadyTimeoutMs) {
                        wsReady.await()
                    }
                    var wsConnected: Boolean
                    synchronized(streamLock) {
                        wsConnected = preAcceptConnected
                        acceptingEvents = true
                    }
                    setActivePromptTurn(true)

                    val sentUserMessageId = sessionClient.sendPrompt(
                        serverUrl = serverUrl,
                        sessionId = pinnedSession.sessionId,
                        directory = pinnedSession.directory,
                        text = PttForegroundService.formatVoicePrompt(promptText),
                    )

                    if (fromStagedDraft) {
                        tokenStore.clearStagedDraft(sessionKey)
                        updateStagedDraft(null)
                        voiceUxLogger.log(VoiceUxLogger.CAT_DRAFT, "committed", sessionKey)
                    }

                    val stillWorkingToken = ++nextTimerToken
                    activeStillWorkingToken = stillWorkingToken
                    stillWorkingJob = launch(timerDispatcher) {
                        delay(stillWorkingCueDelayMs)
                        turnLoopEvents.trySend(TurnLoopEvent.StillWorkingDue(stillWorkingToken))
                    }

                    suspend fun settleReadyToSpeak(): Boolean {
                        cancelStillWorkingTimer()
                        clearActivePermissionAlert(transitionResolvedState = false)
                        voiceUxLogger.log(
                            category = VoiceUxLogger.CAT_TURN,
                            event = "completed",
                            sessionKey = sessionKey,
                            metrics = mapOf(
                                "turnMs" to (clockElapsedMs() - turnStartedMs),
                                "hasReply" to true,
                                "fromDraft" to fromStagedDraft,
                            ),
                        )
                        onAgentCompleted(true)
                        setActivePromptTurn(false)
                        if (currentState() == PttState.SPEAKING_TTS && isPlaybackFocusGranted()) {
                            speechCoordinator.enqueueDrainAutoRepliesAndAwait(
                                serverId = serverId,
                                serverUrl = serverUrl,
                                pinnedSession = pinnedSession,
                            )
                        }
                        return true
                    }

                    fun settleNoSpeech(settlement: PromptTurnSettlement): Boolean {
                        cancelStillWorkingTimer()
                        clearActivePermissionAlert(transitionResolvedState = false)
                        voiceUxLogger.log(
                            category = VoiceUxLogger.CAT_TURN,
                            event = "completed",
                            sessionKey = sessionKey,
                            metrics = mapOf(
                                "turnMs" to (clockElapsedMs() - turnStartedMs),
                                "hasReply" to false,
                                "fromDraft" to fromStagedDraft,
                                "settlement" to settlement.toString(),
                            ),
                        )
                        onAgentCompleted(false)
                        setActivePromptTurn(false)
                        return true
                    }

                    var pendingEvent: TurnEvent? = null
                    var unreachableSinceElapsedMs: Long? = if (wsConnected) null else clockElapsedMs()

                    suspend fun reconcileWithFlushLagRetries(
                        reconciler: suspend (sentUserMessageId: String?, preSendLatestRecordId: String?) -> PromptTurnSettlement,
                    ): PromptTurnSettlement {
                        var settlement = reconciler.invoke(sentUserMessageId, preSendLatestRecordId)
                        if (settlement == PromptTurnSettlement.FlushLagRetryNeeded) {
                            delay(FLUSH_LAG_RETRY_1_MS)
                            settlement = reconciler.invoke(sentUserMessageId, preSendLatestRecordId)
                            if (settlement == PromptTurnSettlement.FlushLagRetryNeeded) {
                                delay(FLUSH_LAG_RETRY_2_MS)
                                settlement = reconciler.invoke(sentUserMessageId, preSendLatestRecordId)
                            }
                        }
                        return settlement
                    }

                    suspend fun tryReconcileSettlement(reason: String): Boolean {
                        val reconciler = syncForPromptTurnCompletion ?: return false
                        val settlement = try {
                            reconcileWithFlushLagRetries(reconciler)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            if (PttForegroundService.isUnauthorizedError(t)) {
                                throw t
                            }
                            // Start or advance the offline escape clock on ANY non-401 reconciliation HTTP failure,
                            // including half-open TCP blackholes or 502 proxy loops where WS has not timed out yet.
                            val nowElapsed = clockElapsedMs()
                            val since = unreachableSinceElapsedMs ?: nowElapsed.also {
                                unreachableSinceElapsedMs = it
                            }
                            if (nowElapsed - since >= maxContinuousUnreachableMs) {
                                cancelStillWorkingTimer()
                                clearActivePermissionAlert(transitionResolvedState = false)
                                voiceUxLogger.log(
                                    category = VoiceUxLogger.CAT_TURN,
                                    event = "unreachable_timeout",
                                    sessionKey = sessionKey,
                                    metrics = mapOf(
                                        "reason" to reason,
                                        "turnMs" to (nowElapsed - turnStartedMs),
                                        "unreachableMs" to (nowElapsed - since),
                                    ),
                                )
                                onError("Lost connection to OpenChamber host while waiting for reply", false)
                                return true
                            }
                            return false
                        }
                        unreachableSinceElapsedMs = null
                        return when (settlement) {
                            PromptTurnSettlement.ReadyToSpeak -> settleReadyToSpeak()
                            PromptTurnSettlement.SettledNoSpeech -> settleNoSpeech(settlement)
                            PromptTurnSettlement.TurnStillRunning,
                            PromptTurnSettlement.FlushLagRetryNeeded,
                            -> false
                        }
                    }

                    suspend fun handleTurnEvent(turnEvent: TurnEvent): Boolean = when (turnEvent) {
                        TurnEvent.StreamConnected -> {
                            val wasConnected = wsConnected
                            wsConnected = true
                            unreachableSinceElapsedMs = null
                            if (!wasConnected && syncForPromptTurnCompletion != null) {
                                tryReconcileSettlement("ws_reconnect")
                            } else {
                                false
                            }
                        }

                        TurnEvent.StreamDisconnected -> {
                            wsConnected = false
                            if (unreachableSinceElapsedMs == null) {
                                unreachableSinceElapsedMs = clockElapsedMs()
                            }
                            false
                        }

                        is TurnEvent.PermissionAsked -> {
                            cancelStillWorkingTimer()
                            permissionDelayJob?.cancel()
                            val token = ++nextTimerToken
                            activePermissionToken = token
                            activePermissionTool = turnEvent.tool
                            permissionDelayJob = this@coroutineScope.launch(timerDispatcher) {
                                delay(permissionAlertDelayMs)
                                turnLoopEvents.trySend(TurnLoopEvent.PermissionAlertDue(token))
                            }
                            false
                        }

                        TurnEvent.PermissionResolved -> {
                            clearActivePermissionAlert(transitionResolvedState = true)
                            false
                        }

                        is TurnEvent.SyntheticArrived -> false

                        TurnEvent.Completed -> {
                            if (syncForPromptTurnCompletion != null) {
                                val settlement = reconcileWithFlushLagRetries(syncForPromptTurnCompletion)

                                when (settlement) {
                                    PromptTurnSettlement.TurnStillRunning -> {
                                        val nextEventResult: NextTurnEventResult? =
                                            withTimeoutOrNull(FLUSH_LAG_RETRY_1_MS) {
                                                receiveNextTurnEvent()
                                            }
                                        when (nextEventResult) {
                                            null -> {
                                                val rechecked = syncForPromptTurnCompletion.invoke(
                                                    sentUserMessageId,
                                                    preSendLatestRecordId,
                                                )
                                                when (rechecked) {
                                                    PromptTurnSettlement.ReadyToSpeak -> settleReadyToSpeak()
                                                    PromptTurnSettlement.SettledNoSpeech -> settleNoSpeech(rechecked)
                                                    PromptTurnSettlement.TurnStillRunning,
                                                    PromptTurnSettlement.FlushLagRetryNeeded,
                                                    -> false
                                                }
                                            }
                                            NextTurnEventResult.Closed -> true
                                            is NextTurnEventResult.Received -> {
                                                pendingEvent = nextEventResult.event
                                                false
                                            }
                                        }
                                    }

                                    PromptTurnSettlement.ReadyToSpeak -> settleReadyToSpeak()

                                    PromptTurnSettlement.SettledNoSpeech,
                                    PromptTurnSettlement.FlushLagRetryNeeded,
                                    -> settleNoSpeech(settlement)
                                }
                            } else {
                                cancelStillWorkingTimer()
                                clearActivePermissionAlert(transitionResolvedState = false)

                                val afterWindow = sessionClient.fetchTurnsWindow(
                                    serverUrl = serverUrl,
                                    sessionId = pinnedSession.sessionId,
                                    directory = pinnedSession.directory,
                                    stopAtMessageIds = baselineAssistantId?.let(::setOf).orEmpty(),
                                    maxPages = SessionClient.DEFAULT_MAX_PAGES,
                                    pageLimit = SessionClient.DEFAULT_PAGE_LIMIT,
                                )
                                val afterIdx = baselineAssistantId?.let { id ->
                                    afterWindow.records.indexOfFirst { it.id == id }
                                } ?: -1
                                val newerIds = if (afterIdx >= 0) {
                                    afterWindow.records.subList(afterIdx + 1, afterWindow.records.size)
                                        .asSequence()
                                        .map { it.id }
                                        .toHashSet()
                                } else {
                                    null
                                }
                                val itemsToSpeak = afterWindow.turns
                                    .asSequence()
                                    .flatMap { it.responses.asSequence() }
                                    .filter { it.isCompleted && it.assistantText.isNotBlank() }
                                    .filter { newerIds == null || it.messageId in newerIds }
                                    .toList()

                                voiceUxLogger.log(
                                    category = VoiceUxLogger.CAT_TURN,
                                    event = "completed",
                                    sessionKey = sessionKey,
                                    metrics = mapOf(
                                        "turnMs" to (clockElapsedMs() - turnStartedMs),
                                        "hasReply" to itemsToSpeak.isNotEmpty(),
                                        "fromDraft" to fromStagedDraft,
                                    ),
                                )

                                if (itemsToSpeak.isNotEmpty()) {
                                    updateLastSpokenSummary(null)
                                    updateLastReply(itemsToSpeak.last().assistantText)
                                    syncActiveBubble(null)
                                    onAgentCompleted(true)
                                    setActivePromptTurn(false)
                                    if (currentState() == PttState.SPEAKING_TTS && isPlaybackFocusGranted()) {
                                        speechCoordinator.enqueueExplicitItemsAndAwait(
                                            serverId = serverId,
                                            serverUrl = serverUrl,
                                            pinnedSession = pinnedSession,
                                            items = itemsToSpeak,
                                        )
                                    }
                                } else {
                                    onAgentCompleted(false)
                                    setActivePromptTurn(false)
                                }
                                true
                            }
                        }

                        is TurnEvent.Failed -> {
                            cancelStillWorkingTimer()
                            clearActivePermissionAlert(transitionResolvedState = false)
                            voiceUxLogger.log(
                                category = VoiceUxLogger.CAT_TURN,
                                event = "failed",
                                sessionKey = sessionKey,
                                metrics = mapOf("turnMs" to (clockElapsedMs() - turnStartedMs)),
                            )
                            onError(turnEvent.message.ifBlank { "Agent execution failed" }, false)
                            true
                        }

                        is TurnEvent.Interrupted -> {
                            cancelStillWorkingTimer()
                            clearActivePermissionAlert(transitionResolvedState = false)
                            updateStatusText("Turn interrupted (${turnEvent.reason})")
                            voiceUxLogger.log(
                                category = VoiceUxLogger.CAT_TURN,
                                event = "interrupted",
                                sessionKey = sessionKey,
                                metrics = mapOf(
                                    "reason" to turnEvent.reason,
                                    "turnMs" to (clockElapsedMs() - turnStartedMs),
                                ),
                            )
                            onAgentInterrupted()
                            true
                        }
                    }

                    while (true) {
                        val buffered = pendingEvent
                        val turnEvent = if (buffered != null) {
                            pendingEvent = null
                            buffered
                        } else if (syncForPromptTurnCompletion != null) {
                            val pollMs = if (wsConnected) {
                                connectedHeartbeatPollIntervalMs
                            } else {
                                disconnectedPollIntervalMs
                            }
                            val timed = withTimeoutOrNull(pollMs) {
                                receiveNextTurnEvent()
                            }
                            when (timed) {
                                null -> {
                                    val reason = if (wsConnected) "heartbeat" else "disconnected_poll"
                                    if (tryReconcileSettlement(reason)) break
                                    continue
                                }
                                NextTurnEventResult.Closed -> break
                                is NextTurnEventResult.Received -> timed.event
                            }
                        } else {
                            when (val received = receiveNextTurnEvent()) {
                                NextTurnEventResult.Closed -> break
                                is NextTurnEventResult.Received -> received.event
                            }
                        }
                        if (handleTurnEvent(turnEvent)) break
                    }
                } finally {
                    activePermissionToken = 0L
                    activePermissionTool = null
                    activeStillWorkingToken = 0L
                    setActivePromptTurn(false)
                    stillWorkingJob?.cancel()
                    permissionDelayJob?.cancel()
                    speechCoordinator.cancelPermissionAlert()
                    eventCollectorJob.cancel()
                    turnLoopEvents.close()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            handleUnauthorizedIfNeeded(serverId, t)
            val is401 = PttForegroundService.isUnauthorizedError(t)
            voiceUxLogger.log(
                category = VoiceUxLogger.CAT_TURN,
                event = if (is401) "auth_401" else "error",
                sessionKey = sessionKey,
                metrics = mapOf("turnMs" to (clockElapsedMs() - turnStartedMs)),
            )
            onError(
                t.message?.takeIf { it.isNotBlank() } ?: "Voice turn failed",
                is401,
            )
        }
    }

    fun speakPendingReplies() {
        if (!isPlaybackFocusGranted()) return
        val activeServer = tokenStore.getActiveServer()
        val pinnedSession = activeServer?.lastPinnedSession
        if (activeServer == null || pinnedSession == null) {
            onError("Server connection or pinned session is missing", false)
            return
        }
        speechCoordinator.enqueueDrainAutoReplies(
            serverId = activeServer.id,
            serverUrl = activeServer.serverUrl,
            pinnedSession = pinnedSession,
        )
    }

    fun readLastReply() {
        if (!isPlaybackFocusGranted()) return
        val activeServer = tokenStore.getActiveServer()
        val pinnedSession = activeServer?.lastPinnedSession
        if (activeServer == null || pinnedSession == null) {
            onError("Server connection or pinned session is missing", false)
            return
        }
        speechCoordinator.preemptWithManualRead(
            serverId = activeServer.id,
            serverUrl = activeServer.serverUrl,
            pinnedSession = pinnedSession,
            drainTrailingAutoItems = (onSyncForManualReadAloud != null),
        )
    }

    fun pauseSpeech(pauseTts: () -> TtsResumeBookmark?): TtsResumeBookmark? =
        speechCoordinator.pauseSpeech(pauseTts)

    fun clearPausedContinuation() {
        speechCoordinator.clearPausedContinuation()
    }

    fun resumeBookmark(bookmark: TtsResumeBookmark) {
        if (!isPlaybackFocusGranted()) return
        val activeServer = tokenStore.getActiveServer()
        val pinnedSession = activeServer?.lastPinnedSession
        if (activeServer == null || pinnedSession == null) {
            onError("Server connection or pinned session is missing", false)
            return
        }
        speechCoordinator.preemptWithResume(
            serverId = activeServer.id,
            serverUrl = activeServer.serverUrl,
            pinnedSession = pinnedSession,
            bookmark = bookmark,
            defaultDrainTrailingAutoItems = (onSyncForManualReadAloud != null),
        )
    }

    fun playExplicitItem(item: AssistantResponseItem) {
        if (!isPlaybackFocusGranted()) return
        val activeServer = tokenStore.getActiveServer()
        val pinnedSession = activeServer?.lastPinnedSession
        if (activeServer == null || pinnedSession == null) {
            onError("Server connection or pinned session is missing", false)
            return
        }
        speechCoordinator.preemptWithExplicitItem(
            serverId = activeServer.id,
            serverUrl = activeServer.serverUrl,
            pinnedSession = pinnedSession,
            item = item,
            drainTrailingAutoItems = (onSyncForManualReadAloud != null),
            isManualRead = true,
        )
    }

    fun launchDraftPreviewSpeech(serverUrl: String, draft: StagedDraft) {
        if (!isPlaybackFocusGranted()) return
        val activeServerId = tokenStore.getActiveServer()?.id
            ?: draft.sessionKey.substringBefore('|').takeIf { it.isNotBlank() }
        speechCoordinator.preemptWithDraftPreview(
            serverId = activeServerId,
            serverUrl = serverUrl,
            draft = draft,
        )
    }

    fun speakVoicePreview(
        request: VoicePreviewRequest,
        serverId: String? = tokenStore.getActiveServer()?.id,
        onPreviewFailed: ((Throwable) -> Unit)? = null,
    ) {
        speechCoordinator.preemptWithVoicePreview(
            serverId = serverId,
            request = request,
            onPreviewFailed = onPreviewFailed,
        )
    }

    fun stopVoicePreview() {
        speechCoordinator.cancelVoicePreview()
    }

    fun organizeAndSpeakDraft(rawBurst: String) {
        val activeServer = tokenStore.getActiveServer()
        val pinnedSession = activeServer?.lastPinnedSession
        val burst = rawBurst.trim().takeIf { it.isNotEmpty() }
        if (activeServer == null || pinnedSession == null || burst == null) {
            onError("No draft burst available to organize", false)
            return
        }

        val serverId = activeServer.id
        val serverUrl = activeServer.serverUrl
        val sessionKey = TokenStore.sessionKeyFor(serverId, pinnedSession)
        val sessionLabel = PttForegroundService.formatSpeechSessionLabel(pinnedSession)

        val token = Any()
        var jobRef: Job? = null
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            setOrganizingDraft(true)
            try {
                val existing = tokenStore.getStagedDraft(sessionKey)
                val result = promptOrganizer.organizeDraft(
                    serverUrl = serverUrl,
                    existingDraft = existing?.organizedText,
                    newBurst = burst,
                    sessionLabel = sessionLabel,
                )
                voiceUxLogger.log(
                    category = VoiceUxLogger.CAT_ORGANIZE,
                    event = if (existing == null) "organize_new" else "smart_merge",
                    sessionKey = sessionKey,
                    metrics = mapOf(
                        "latencyMs" to result.latencyMs,
                        "timedOut" to result.timedOut,
                        "fallbackUsed" to result.fallbackUsed,
                        "inputChars" to burst.length,
                        "outputChars" to result.text.length,
                    ),
                )

                val saved = StagedDraft(
                    sessionKey = sessionKey,
                    rawBursts = (existing?.rawBursts ?: emptyList()) + burst,
                    organizedText = result.text,
                    previousOrganizedText = existing?.organizedText?.takeIf { it != result.text },
                    updatedAtMs = wallClockMs(),
                )
                tokenStore.saveStagedDraft(saved)

                voiceUxLogger.log(
                    category = VoiceUxLogger.CAT_DRAFT,
                    event = if (existing == null) "staged" else "appended",
                    sessionKey = sessionKey,
                    metrics = mapOf("bursts" to saved.rawBursts.size, "chars" to saved.organizedText.length),
                )

                if (activeSessionKey() == sessionKey) {
                    updateStagedDraft(saved)
                    updateLastTranscript(saved.organizedText)
                    syncActiveBubble(null)

                    if (currentState() == PttState.TRANSCRIBING_STAGE) {
                        val tr = onDraftPreviewReady()
                        if (tr.current == PttState.STAGED_DRAFT_SPEAKING && isPlaybackFocusGranted()) {
                            launchDraftPreviewSpeech(serverUrl, saved)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                handleUnauthorizedIfNeeded(serverId, t)
                if (activeSessionKey() == sessionKey) {
                    onError(
                        t.message?.takeIf { it.isNotBlank() } ?: "Failed to organize draft",
                        PttForegroundService.isUnauthorizedError(t),
                    )
                }
            } finally {
                synchronized(turnLock) {
                    if (activeOrganizeToken === token) {
                        activeOrganizeToken = null
                        if (organizeJob === jobRef) {
                            organizeJob = null
                        }
                        setOrganizingDraft(false)
                    }
                }
            }
        }
        jobRef = job

        val prev: Job?
        synchronized(turnLock) {
            prev = organizeJob
            activeOrganizeToken = token
            organizeJob = job
        }
        prev?.cancel()
        job.start()
    }

    fun reorganizeCurrentDraft() {
        val activeServer = tokenStore.getActiveServer() ?: return
        val pinnedSession = activeServer.lastPinnedSession ?: return
        val key = TokenStore.sessionKeyFor(activeServer.id, pinnedSession)
        val cur = tokenStore.getStagedDraft(key) ?: currentStagedDraft() ?: return
        if (cur.organizedText.isBlank()) return

        val token = Any()
        var jobRef: Job? = null
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            setOrganizingDraft(true)
            try {
                val res = promptOrganizer.reorganizeWholeDraft(
                    serverUrl = activeServer.serverUrl,
                    draftText = cur.organizedText,
                    sessionLabel = PttForegroundService.formatSpeechSessionLabel(pinnedSession),
                )
                voiceUxLogger.log(
                    category = VoiceUxLogger.CAT_ORGANIZE,
                    event = "reorganize_manual",
                    sessionKey = key,
                    metrics = mapOf(
                        "latencyMs" to res.latencyMs,
                        "timedOut" to res.timedOut,
                        "fallbackUsed" to res.fallbackUsed,
                        "inputChars" to cur.organizedText.length,
                        "outputChars" to res.text.length,
                    ),
                )
                val next = cur.copy(
                    organizedText = res.text,
                    previousOrganizedText = cur.organizedText.takeIf { it != res.text } ?: cur.previousOrganizedText,
                    updatedAtMs = wallClockMs(),
                )
                tokenStore.saveStagedDraft(next)
                if (activeSessionKey() == key) {
                    updateStagedDraft(next)
                    updateLastTranscript(next.organizedText)
                    syncActiveBubble(null)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                handleUnauthorizedIfNeeded(activeServer.id, t)
                if (activeSessionKey() == key) {
                    onError(
                        t.message?.takeIf { it.isNotBlank() } ?: "Failed to reorganize draft",
                        PttForegroundService.isUnauthorizedError(t),
                    )
                }
            } finally {
                synchronized(turnLock) {
                    if (activeOrganizeToken === token) {
                        activeOrganizeToken = null
                        if (organizeJob === jobRef) {
                            organizeJob = null
                        }
                        setOrganizingDraft(false)
                    }
                }
            }
        }
        jobRef = job

        val prev: Job?
        synchronized(turnLock) {
            prev = organizeJob
            activeOrganizeToken = token
            organizeJob = job
        }
        prev?.cancel()
        job.start()
    }

    fun cancelOrganize() {
        val orgJob: Job?
        synchronized(turnLock) {
            activeOrganizeToken = null
            orgJob = organizeJob
            organizeJob = null
        }
        setOrganizingDraft(false)
        orgJob?.cancel()
    }

    fun cancelSpeechJobs() {
        speechCoordinator.abortAllSpeech()
    }

    internal suspend fun awaitSpeechIdle() {
        speechCoordinator.awaitWorkerIdle()
    }

    fun cancelActiveTurnAndReadReply(reason: String) {
        val turnJob: Job?
        synchronized(turnLock) {
            turnJob = activeTurnJob
            activeTurnJob = null
        }
        setActivePromptTurn(false)
        speechCoordinator.abortAllSpeech()
        turnJob?.cancel(CancellationException(reason))
    }

    fun cancelAll() {
        val orgJob: Job?
        val turnJob: Job?
        synchronized(turnLock) {
            activeOrganizeToken = null
            orgJob = organizeJob
            organizeJob = null
            turnJob = activeTurnJob
            activeTurnJob = null
        }
        setOrganizingDraft(false)
        setActivePromptTurn(false)
        speechCoordinator.abortAllSpeech()
        orgJob?.cancel()
        turnJob?.cancel(CancellationException("PTT cancelled"))
    }

    private fun handleUnauthorizedIfNeeded(serverId: String, t: Throwable) {
        if (PttForegroundService.isUnauthorizedError(t)) {
            tokenStore.clearAuth(serverId)
        }
    }

    companion object {
        internal const val TTS_KIND_REPLY = "reply"
        internal const val TTS_KIND_DRAFT_PREVIEW = "draft_preview"
        internal const val TTS_KIND_PERMISSION = "permission_alert"
        internal const val TTS_KIND_CONTROL = "control_plane"
        internal const val EVENT_STREAM_READY_TIMEOUT_MS = 5_000L
        internal const val DEFAULT_STILL_WORKING_DELAY_MS = 8_000L
        internal const val DEFAULT_DISCONNECTED_POLL_INTERVAL_MS = 5_000L
        internal const val DEFAULT_CONNECTED_HEARTBEAT_POLL_INTERVAL_MS = 15_000L
        internal const val DEFAULT_MAX_CONTINUOUS_UNREACHABLE_MS = 45_000L
        internal const val FLUSH_LAG_RETRY_1_MS = 250L
        internal const val FLUSH_LAG_RETRY_2_MS = 650L

        private fun defaultElapsedMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }
    }
}
