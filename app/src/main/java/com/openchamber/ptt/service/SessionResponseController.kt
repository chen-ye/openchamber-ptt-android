package com.openchamber.ptt.service

import android.os.SystemClock
import com.openchamber.ptt.session.SessionApiException
import com.openchamber.ptt.storage.PinnedSession
import com.openchamber.ptt.storage.SessionReplyCursor
import com.openchamber.ptt.storage.TokenStore
import com.openchamber.ptt.voice.AssistantResponseItem
import com.openchamber.ptt.voice.AutoSpeakWatermark
import com.openchamber.ptt.voice.DirectVoiceAnswer
import com.openchamber.ptt.voice.EventStreamClient
import com.openchamber.ptt.voice.ParsedSessionRecord
import com.openchamber.ptt.voice.PromptTurnSettlement
import com.openchamber.ptt.voice.ResponseFeedState
import com.openchamber.ptt.voice.SessionClient
import com.openchamber.ptt.voice.SessionTurn
import com.openchamber.ptt.voice.SessionTurnProjection
import com.openchamber.ptt.voice.SpokenSummaryState
import com.openchamber.ptt.voice.TurnEvent
import com.openchamber.ptt.voice.TurnTriggerKind
import com.openchamber.ptt.voice.TurnsWindow
import com.openchamber.ptt.voice.UnreadReplyPreview
import com.openchamber.ptt.voice.VoiceReplyContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class BoundServerSession(
    val serverId: String,
    val serverUrl: String,
    val pinnedSession: PinnedSession,
    val sessionKey: String = TokenStore.sessionKeyFor(serverId, pinnedSession),
)

/**
 * Coordinates per-session turn synchronization, armed WebSocket event observation,
 * auto-speak watermark/cursor tracking, and unread response feed state for the
 * currently bound OpenChamber session.
 *
 * Pure turn projection, auto-speak eligibility, settlement classification, and
 * audible barge-in commit thresholds delegate to [SessionTurnProjection].
 */
internal class SessionResponseController(
    private val scope: CoroutineScope,
    private val tokenStore: TokenStore,
    private val sessionClient: SessionClient,
    private val eventStreamClient: EventStreamClient,
    private val currentState: () -> PttState,
    private val isPlaybackActive: () -> Boolean = { false },
    private val onTriggerAutoSpeak: () -> Unit = {},
    private val onFeedUpdated: (ResponseFeedState) -> Unit = {},
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val lookupCachedSpokenSummary: ((String) -> String?)? = null,
    private val clockElapsedMs: () -> Long = { defaultElapsedMs() },
    private val onUnauthorized: ((serverId: String) -> Unit)? = null,
    private val lookupCachedSpokenSummaryInMemory: ((String) -> String?)? = null,
    private val onStreamConnected: (() -> Unit)? = null,
) {
    private sealed interface ActiveSpeechProgress {
        val messageId: String

        data class Preparing(
            override val messageId: String,
        ) : ActiveSpeechProgress

        data class Audible(
            override val messageId: String,
            val startedAtElapsedMs: Long,
            val estimatedDurationMs: Long?,
        ) : ActiveSpeechProgress
    }

    private enum class ArmedStreamPhase {
        CONNECTING,
        READY,
        DISCONNECTED,
    }

    private data class SequencedTurnEvent(
        val seq: Long,
        val event: TurnEvent,
    )

    private val stateLock = Any()
    private val syncMutex = Mutex()
    private val _feedState = MutableStateFlow(ResponseFeedState())
    val feedState: StateFlow<ResponseFeedState> = _feedState.asStateFlow()

    private val activeTurnEvents = MutableSharedFlow<SequencedTurnEvent>(extraBufferCapacity = 64)
    private val windowCache = LinkedHashMap<String, TurnsWindow>(16, 0.75f, true)
    private val seenCompletedIds = HashSet<String>()

    private var boundSession: BoundServerSession? = null
    private var sessionGeneration: Long = 0L
    private var armed: Boolean = false
    private var activePromptTurn: Boolean = false

    private var armEpochCounter: Long = 0L
    private var watermark: AutoSpeakWatermark? = null
    private var activeSpeechProgress: ActiveSpeechProgress? = null
    private var lastInterruptedMessageId: String? = null
    private var userNavigatedFocus: Boolean = false
    private var initialSyncDoneForSession: Boolean = false

    private var armedStreamJob: Job? = null
    private var armedStreamReady: CompletableDeferred<Unit>? = null
    private var armedStreamToken: Any? = null
    private var streamPhase: ArmedStreamPhase = ArmedStreamPhase.DISCONNECTED
    private var streamEventSeq: Long = 0L
    private var isStreamConnected: Boolean = false
    private var streamServerUrl: String? = null
    private var streamSessionId: String? = null

    private var activeSyncLoopToken: Any? = null
    private val hydrationLock = Any()
    private var spokenSummaryHydrationJob: Job? = null
    private var summaryHydrationEpoch: Long = 0L
    private var resyncRequested: Boolean = false
    private var pendingTriggerAutoSpeak: Boolean = false
    private var pendingForceFocusLatest: Boolean = false
    private var pendingReason: String? = null
    private val pendingWaiters = mutableListOf<CompletableDeferred<Result<ResponseFeedState>>>()

    fun bindSession(session: BoundServerSession?, forceClear: Boolean = true) {
        var oldStreamJob: Job? = null
        var oldReadySignal: CompletableDeferred<Unit>? = null
        var newStreamJob: Job? = null
        var oldWaiters: List<CompletableDeferred<Result<ResponseFeedState>>> = emptyList()
        var notifyFeed: ResponseFeedState? = null
        var pendingHydration: PendingSummaryHydration? = null

        synchronized(stateLock) {
            if (session == null) {
                if (!forceClear) return
                val hadState = boundSession != null || _feedState.value != ResponseFeedState()
                boundSession = null
                sessionGeneration += 1L
                clearSessionScopedStateLocked()
                val cancelled = detachArmedStreamLocked()
                oldStreamJob = cancelled.first
                oldReadySignal = cancelled.second
                oldWaiters = clearPendingSyncOnSessionSwitchLocked()
                val empty = ResponseFeedState()
                _feedState.value = empty
                if (hadState) {
                    notifyFeed = empty
                }
            } else {
                val prev = boundSession
                if (prev?.sessionKey == session.sessionKey) {
                    boundSession = session
                    if (armed) {
                        if (watermark == null) {
                            watermark = createUninitializedWatermarkLocked(session)
                        }
                        if (streamServerUrl != session.serverUrl ||
                            streamSessionId != session.pinnedSession.sessionId ||
                            armedStreamJob?.isActive != true
                        ) {
                            val cancelled = detachArmedStreamLocked()
                            oldStreamJob = cancelled.first
                            oldReadySignal = cancelled.second
                            newStreamJob = prepareArmedStreamLocked(session, sessionGeneration)
                        }
                    }
                } else {
                    boundSession = session
                    sessionGeneration += 1L
                    clearSessionScopedStateLocked()
                    val cancelled = detachArmedStreamLocked()
                    oldStreamJob = cancelled.first
                    oldReadySignal = cancelled.second
                    oldWaiters = clearPendingSyncOnSessionSwitchLocked()

                    val cached = if (!forceClear) windowCache[session.sessionKey] else null
                    val nextFeed = if (cached != null) {
                        val cursor = tokenStore.getReplyCursor(session.sessionKey)
                        val projected = SessionTurnProjection.projectResponseFeed(
                            chronologicalRecords = cached.records,
                            turns = cached.turns,
                            cursor = cursor,
                            previousState = ResponseFeedState(),
                            forceFocusLatest = false,
                            reachedHistoryStart = cached.reachedHistoryStart,
                        )
                        seenCompletedIds.addAll(
                            cached.turns.asSequence()
                                .flatMap { it.responses.asSequence() }
                                .filter { it.isCompleted && it.assistantText.isNotBlank() }
                                .map { it.messageId },
                        )
                        initialSyncDoneForSession = true
                        val hydrated = hydrateFocusedSpokenSummaryLocked(projected)
                        pendingHydration = hydrated.second
                        hydrated.first
                    } else {
                        ResponseFeedState()
                    }
                    _feedState.value = nextFeed
                    notifyFeed = nextFeed

                    if (armed) {
                        watermark = createUninitializedWatermarkLocked(session)
                        newStreamJob = prepareArmedStreamLocked(session, sessionGeneration)
                    }
                }
            }
        }

        oldStreamJob?.cancel()
        oldReadySignal?.cancel()
        newStreamJob?.start()
        val switchedFeed = notifyFeed ?: _feedState.value
        oldWaiters.forEach { it.complete(Result.success(switchedFeed)) }
        notifyFeed?.let(onFeedUpdated)
        pendingHydration?.let(::launchAsyncSpokenSummaryHydration)
    }

    fun setArmed(armed: Boolean) {
        var oldStreamJob: Job? = null
        var oldReadySignal: CompletableDeferred<Unit>? = null
        var newStreamJob: Job? = null
        var notifyFeed: ResponseFeedState? = null

        synchronized(stateLock) {
            val wasArmed = this.armed
            this.armed = armed
            if (!armed) {
                activePromptTurn = false
                watermark = null
                activeSpeechProgress = null
                val cancelled = detachArmedStreamLocked()
                oldStreamJob = cancelled.first
                oldReadySignal = cancelled.second
                val cur = _feedState.value
                if (cur.autoSpeakPaused) {
                    val updated = cur.copy(autoSpeakPaused = false)
                    _feedState.value = updated
                    notifyFeed = updated
                }
            } else {
                val session = boundSession
                if (session != null) {
                    if (!wasArmed || watermark == null) {
                        watermark = createUninitializedWatermarkLocked(session)
                    }
                    val alreadyStreamingSameTarget = armedStreamJob?.isActive == true &&
                        streamServerUrl == session.serverUrl &&
                        streamSessionId == session.pinnedSession.sessionId
                    if (!alreadyStreamingSameTarget) {
                        val cancelled = detachArmedStreamLocked()
                        oldStreamJob = cancelled.first
                        oldReadySignal = cancelled.second
                        newStreamJob = prepareArmedStreamLocked(session, sessionGeneration)
                    }
                }
            }
        }

        oldStreamJob?.cancel()
        oldReadySignal?.cancel()
        newStreamJob?.start()
        notifyFeed?.let(onFeedUpdated)
    }

    fun setActivePromptTurn(active: Boolean) {
        synchronized(stateLock) {
            activePromptTurn = active
        }
    }

    fun observeEventsForActiveTurn(
        serverUrl: String,
        sessionId: String,
        onReady: () -> Unit,
    ): Flow<TurnEvent> = channelFlow {
        val readyReported = AtomicBoolean(false)
        fun reportReadyOnce() {
            if (readyReported.compareAndSet(false, true)) {
                onReady()
            }
        }
        val liveBuffer = Channel<SequencedTurnEvent>(Channel.UNLIMITED)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            activeTurnEvents.collect { item ->
                liveBuffer.trySend(item)
            }
        }
        val snapshot: Pair<ArmedStreamPhase, Long>? = synchronized(stateLock) {
            if (armed &&
                armedStreamJob?.isActive == true &&
                streamServerUrl == serverUrl &&
                streamSessionId == sessionId
            ) {
                streamPhase to streamEventSeq
            } else {
                null
            }
        }
        if (snapshot == null) {
            collector.cancel()
            liveBuffer.close()
            eventStreamClient.observeTurnEvents(
                serverUrl = serverUrl,
                targetSessionId = sessionId,
                onReady = ::reportReadyOnce,
            ).collect { event ->
                send(event)
            }
            return@channelFlow
        }
        try {
            val (initialPhase, snapshotSeq) = snapshot
            var lastEmittedConnected: Boolean? = null
            when (initialPhase) {
                ArmedStreamPhase.READY -> {
                    lastEmittedConnected = true
                    reportReadyOnce()
                    send(TurnEvent.StreamConnected)
                }
                ArmedStreamPhase.DISCONNECTED -> {
                    lastEmittedConnected = false
                    send(TurnEvent.StreamDisconnected)
                }
                ArmedStreamPhase.CONNECTING -> {
                    // Initial handshake is in flight; await live READY or DISCONNECTED transition.
                }
            }
            for (item in liveBuffer) {
                if (item.seq <= snapshotSeq) continue
                when (val event = item.event) {
                    TurnEvent.StreamConnected -> {
                        if (lastEmittedConnected == true) continue
                        lastEmittedConnected = true
                        reportReadyOnce()
                        send(TurnEvent.StreamConnected)
                    }
                    TurnEvent.StreamDisconnected -> {
                        if (lastEmittedConnected == false) continue
                        lastEmittedConnected = false
                        send(TurnEvent.StreamDisconnected)
                    }
                    else -> send(event)
                }
            }
        } finally {
            collector.cancel()
            liveBuffer.close()
        }
    }

    fun ensureAutoSpeakAnchorBeforeTurn(
        baselineMessageId: String?,
        baselineCreatedAtMs: Long = 0L,
    ) {
        synchronized(stateLock) {
            if (watermark is AutoSpeakWatermark.Established) {
                return
            }
            val cleaned = baselineMessageId?.trim()?.takeIf { it.isNotEmpty() }
            val anchorId = cleaned ?: SessionTurnProjection.SESSION_START_BASELINE
            val anchorTs = if (anchorId == SessionTurnProjection.SESSION_START_BASELINE) {
                0L
            } else if (baselineCreatedAtMs > 0L) {
                baselineCreatedAtMs
            } else {
                boundSession?.sessionKey
                    ?.let { windowCache[it]?.records?.firstOrNull { rec -> rec.id == anchorId }?.createdAtMs }
                    ?: 0L
            }
            val epoch = (watermark as? AutoSpeakWatermark.Uninitialized)?.armEpoch ?: ++armEpochCounter
            watermark = AutoSpeakWatermark.Established(
                armEpoch = epoch,
                anchorMessageId = anchorId,
                anchorCreatedAtMs = anchorTs,
            )
        }
    }

    fun ensureCursorSeededBeforeTurn(
        baselineMessageId: String?,
        baselineCreatedAtMs: Long = 0L,
    ) {
        synchronized(stateLock) {
            val session = boundSession ?: return
            if (tokenStore.getReplyCursor(session.sessionKey) != null) return
            val cleaned = baselineMessageId?.trim()?.takeIf { it.isNotEmpty() }
                ?: SessionTurnProjection.SESSION_START_BASELINE
            val createdAt = if (cleaned == SessionTurnProjection.SESSION_START_BASELINE) {
                0L
            } else {
                baselineCreatedAtMs
            }
            tokenStore.saveReplyCursor(
                session.sessionKey,
                SessionReplyCursor(
                    armedBaselineMessageId = cleaned,
                    armedBaselineCreatedAtMs = createdAt,
                    updatedAtMs = wallClockMs(),
                ),
            )
        }
    }

    fun requestBackgroundSync(
        reason: String,
        triggerAutoSpeak: Boolean = false,
        forceFocusLatest: Boolean = false,
    ) {
        val loopTokenToStart: Any?
        synchronized(stateLock) {
            if (boundSession == null) return
            enqueueSyncRequestLocked(
                reason = reason,
                triggerAutoSpeak = triggerAutoSpeak,
                forceFocusLatest = forceFocusLatest,
                waiter = null,
            )
            loopTokenToStart = if (activeSyncLoopToken == null) {
                Any().also { activeSyncLoopToken = it }
            } else {
                null
            }
        }
        if (loopTokenToStart != null) {
            launchSyncLoop(loopTokenToStart, reason)
        }
    }

    suspend fun syncSessionTurns(
        reason: String,
        triggerAutoSpeak: Boolean = false,
        forceFocusLatest: Boolean = false,
        throwOnError: Boolean = false,
    ): ResponseFeedState {
        val waiter = CompletableDeferred<Result<ResponseFeedState>>()
        val loopTokenToStart: Any?
        synchronized(stateLock) {
            if (boundSession == null) {
                return _feedState.value
            }
            enqueueSyncRequestLocked(
                reason = reason,
                triggerAutoSpeak = triggerAutoSpeak,
                forceFocusLatest = forceFocusLatest,
                waiter = waiter,
            )
            loopTokenToStart = if (activeSyncLoopToken == null) {
                Any().also { activeSyncLoopToken = it }
            } else {
                null
            }
        }
        if (loopTokenToStart != null) {
            launchSyncLoop(loopTokenToStart, reason)
        }
        val result = waiter.await()
        return result.getOrElse { err ->
            if (err is CancellationException) throw err
            if (throwOnError) throw err
            _feedState.value
        }
    }

    suspend fun syncForPromptTurnCompletion(
        sentUserMessageId: String?,
        preSendLatestRecordId: String?,
    ): PromptTurnSettlement {
        syncSessionTurns(
            reason = "turn_completed",
            triggerAutoSpeak = false,
            throwOnError = true,
        )
        return synchronized(stateLock) {
            val session = boundSession ?: return@synchronized PromptTurnSettlement.SettledNoSpeech
            val window = windowCache[session.sessionKey] ?: return@synchronized PromptTurnSettlement.SettledNoSpeech
            SessionTurnProjection.classifyPromptTurnSettlement(
                window = window,
                feed = _feedState.value,
                sentUserMessageId = sentUserMessageId,
                preSendLatestRecordId = preSendLatestRecordId,
                watermark = watermark,
                armed = armed,
            )
        }
    }

    fun hasCachedResponses(): Boolean = synchronized(stateLock) {
        if (_feedState.value.allResponses.isNotEmpty()) return true
        val key = boundSession?.sessionKey ?: return false
        windowCache[key]?.turns?.any { it.responses.isNotEmpty() } == true
    }

    fun nextItemToAutoSpeak(): AssistantResponseItem? = synchronized(stateLock) {
        val session = boundSession ?: return null
        val feed = _feedState.value
        nextItemToAutoSpeakLocked(feed, windowCache[session.sessionKey])
    }

    fun nextUnreadItem(): AssistantResponseItem? = synchronized(stateLock) {
        _feedState.value.unreadQueue.firstOrNull()
    }

    fun itemsForManualReadAloud(): List<AssistantResponseItem> {
        var notifyFeed: ResponseFeedState? = null
        val items: List<AssistantResponseItem>
        synchronized(stateLock) {
            val restored = restoreCachedFeedIfEmptyLocked()
            var feed = _feedState.value
            if (feed.autoSpeakPaused) {
                feed = feed.copy(autoSpeakPaused = false)
                _feedState.value = feed
                notifyFeed = feed
            } else if (restored) {
                notifyFeed = feed
            }
            items = if (feed.unreadQueue.isNotEmpty()) {
                feed.unreadQueue
            } else {
                feed.activeTurn?.responses.orEmpty()
            }
        }
        notifyFeed?.let(onFeedUpdated)
        return items
    }

    fun markItemHeard(item: AssistantResponseItem) {
        var notifyFeed: ResponseFeedState? = null
        synchronized(stateLock) {
            val session = boundSession ?: return
            val clearInterrupted = lastInterruptedMessageId != null && item.messageId != lastInterruptedMessageId
            if (clearInterrupted) {
                lastInterruptedMessageId = null
            }
            if (activeSpeechProgress?.messageId == item.messageId) {
                activeSpeechProgress = null
            }
            val changed = markItemHeardLocked(session, item)
            if (changed) {
                val reprojected = reprojectCurrentFeedLocked(forceFocusLatest = false)
                _feedState.value = reprojected
                notifyFeed = reprojected
            }
        }
        notifyFeed?.let(onFeedUpdated)
    }

    fun markAllResponsesRead() {
        var notifyFeed: ResponseFeedState? = null
        synchronized(stateLock) {
            val session = boundSession ?: return
            val cur = _feedState.value
            lastInterruptedMessageId = null
            activeSpeechProgress = null
            val latestCompleted = cur.allResponses.lastOrNull { it.isCompleted }
                ?: cur.inspectableResponses.lastOrNull { it.isCompleted }
            if (latestCompleted != null) {
                markItemHeardLocked(session, latestCompleted)
            }
            val baseReprojected = reprojectCurrentFeedLocked(forceFocusLatest = false)
            val finalFeed = if (baseReprojected.autoSpeakPaused) {
                baseReprojected.copy(autoSpeakPaused = false)
            } else {
                baseReprojected
            }
            if (finalFeed != cur) {
                _feedState.value = finalFeed
                notifyFeed = finalFeed
            }
        }
        notifyFeed?.let(onFeedUpdated)
    }

    fun notifySpeechPlaybackStarted(
        messageId: String?,
        estimatedDurationMs: Long?,
    ) {
        val cleanedId = messageId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val sanitizedDuration = estimatedDurationMs?.takeIf { it > 0L }
        val startedAt = clockElapsedMs()
        synchronized(stateLock) {
            if (_feedState.value.speakingMessageId != cleanedId) {
                return
            }
            activeSpeechProgress = ActiveSpeechProgress.Audible(
                messageId = cleanedId,
                startedAtElapsedMs = startedAt,
                estimatedDurationMs = sanitizedDuration,
            )
        }
    }

    fun resetSpeechProgressToPreparing(messageId: String?) {
        val cleanedId = messageId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        synchronized(stateLock) {
            if (_feedState.value.speakingMessageId == cleanedId) {
                activeSpeechProgress = ActiveSpeechProgress.Preparing(cleanedId)
            }
        }
    }

    fun findResponseById(messageId: String): AssistantResponseItem? = synchronized(stateLock) {
        val cleaned = messageId.trim().takeIf { it.isNotEmpty() } ?: return@synchronized null
        val cur = _feedState.value
        cur.allResponses.firstOrNull { it.messageId == cleaned }
            ?: cur.unreadQueue.firstOrNull { it.messageId == cleaned }
            ?: cur.inspectableResponses.firstOrNull { it.messageId == cleaned }
    }

    fun markItemHeardById(messageId: String?) {
        val item = messageId?.let(::findResponseById) ?: return
        markItemHeard(item)
    }

    fun onUserBargeIn(
        nowElapsedMs: Long = clockElapsedMs(),
        audibleMsOverride: Long? = null,
    ) {
        var notifyFeed: ResponseFeedState? = null
        synchronized(stateLock) {
            val session = boundSession
            val cur = _feedState.value
            val speakingId = cur.speakingMessageId
            val progress = activeSpeechProgress
            activeSpeechProgress = null
            if (speakingId != null) {
                lastInterruptedMessageId = speakingId
                val effectiveAudibleMs = audibleMsOverride?.coerceAtLeast(0L)
                    ?: if (progress is ActiveSpeechProgress.Audible && progress.messageId == speakingId) {
                        (nowElapsedMs - progress.startedAtElapsedMs).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                val shouldCommitHeard = progress is ActiveSpeechProgress.Audible &&
                    progress.messageId == speakingId &&
                    SessionTurnProjection.isAudibleCommitThresholdReached(
                        audibleMs = effectiveAudibleMs,
                        estimatedDurationMs = progress.estimatedDurationMs,
                    )
                if (shouldCommitHeard && session != null) {
                    val item = cur.allResponses.firstOrNull { it.messageId == speakingId }
                        ?: cur.unreadQueue.firstOrNull { it.messageId == speakingId }
                    if (item != null) {
                        markItemHeardLocked(session, item)
                    }
                }
                val reprojected = reprojectCurrentFeedLocked(forceFocusLatest = false)
                val updated = reprojected.copy(
                    focusedMessageId = speakingId,
                    speakingMessageId = null,
                    autoSpeakPaused = true,
                )
                _feedState.value = updated
                notifyFeed = updated
            } else if (!cur.autoSpeakPaused) {
                val updated = cur.copy(
                    speakingMessageId = null,
                    autoSpeakPaused = true,
                )
                _feedState.value = updated
                notifyFeed = updated
            }
        }
        notifyFeed?.let(onFeedUpdated)
    }

    fun onSpeechInterruptedByTransport() {
        var notifyFeed: ResponseFeedState? = null
        synchronized(stateLock) {
            activeSpeechProgress = null
            val cur = _feedState.value
            val speakingId = cur.speakingMessageId
            if (speakingId != null) {
                lastInterruptedMessageId = speakingId
            }
            if (speakingId != null || !cur.autoSpeakPaused) {
                val updated = cur.copy(
                    focusedMessageId = speakingId ?: cur.focusedMessageId,
                    speakingMessageId = null,
                    autoSpeakPaused = true,
                )
                _feedState.value = updated
                notifyFeed = updated
            }
        }
        notifyFeed?.let(onFeedUpdated)
    }

    fun setSpeakingMessage(messageId: String?) {
        var notifyFeed: ResponseFeedState? = null
        synchronized(stateLock) {
            val cleanedId = messageId?.trim()?.takeIf { it.isNotEmpty() }
            val cur = _feedState.value
            if (cleanedId == null) {
                activeSpeechProgress = null
            } else {
                if (cleanedId != lastInterruptedMessageId) {
                    lastInterruptedMessageId = null
                }
                if (activeSpeechProgress?.messageId != cleanedId) {
                    activeSpeechProgress = ActiveSpeechProgress.Preparing(cleanedId)
                }
            }
            val nextFocusedId = if (cleanedId != null &&
                cur.inspectableResponses.any { it.messageId == cleanedId }
            ) {
                cleanedId
            } else {
                cur.focusedMessageId
            }
            if (cleanedId != null && nextFocusedId == cur.inspectableResponses.lastOrNull()?.messageId) {
                userNavigatedFocus = false
            }
            val updated = cur.copy(
                focusedMessageId = nextFocusedId,
                speakingMessageId = cleanedId,
            )
            if (updated != cur) {
                _feedState.value = updated
                notifyFeed = updated
            }
        }
        notifyFeed?.let(onFeedUpdated)
    }

    fun recordSpokenSummary(messageId: String, text: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        var notifyFeed: ResponseFeedState? = null
        synchronized(stateLock) {
            summaryHydrationEpoch += 1L
            cancelSpokenSummaryHydrationLocked()
            val cur = _feedState.value
            val updated = cur.copy(
                spokenSummary = SpokenSummaryState(messageId = messageId, text = cleaned),
            )
            if (updated != cur) {
                _feedState.value = updated
                notifyFeed = updated
            }
        }
        notifyFeed?.let(onFeedUpdated)
    }

    fun setDirectAnswer(answer: DirectVoiceAnswer?) {
        var notifyFeed: ResponseFeedState? = null
        synchronized(stateLock) {
            val cur = _feedState.value
            if (cur.directAnswer != answer) {
                val updated = cur.copy(directAnswer = answer)
                _feedState.value = updated
                notifyFeed = updated
            }
        }
        notifyFeed?.let(onFeedUpdated)
    }

    fun dismissDirectAnswer() {
        setDirectAnswer(null)
    }

    fun selectResponse(messageId: String) {
        var notifyFeed: ResponseFeedState? = null
        var pendingHydration: PendingSummaryHydration? = null
        synchronized(stateLock) {
            val cur = _feedState.value
            val inspectable = cur.inspectableResponses
            val idx = inspectable.indexOfFirst { it.messageId == messageId }
            if (idx < 0) return
            lastInterruptedMessageId = null
            userNavigatedFocus = !(cur.unreadQueue.isEmpty() && idx == inspectable.lastIndex)
            val (updated, miss) = hydrateFocusedSpokenSummaryLocked(cur.copy(focusedMessageId = messageId))
            pendingHydration = miss
            if (updated != cur) {
                _feedState.value = updated
                notifyFeed = updated
            }
        }
        notifyFeed?.let(onFeedUpdated)
        pendingHydration?.let(::launchAsyncSpokenSummaryHydration)
    }

    fun stepResponse(delta: Int) {
        if (delta == 0) return
        var notifyFeed: ResponseFeedState? = null
        var pendingHydration: PendingSummaryHydration? = null
        synchronized(stateLock) {
            val cur = _feedState.value
            val inspectable = cur.inspectableResponses
            if (inspectable.isEmpty()) return
            val currentId = cur.focusedResponse?.messageId
            val currentIdx = currentId?.let { id -> inspectable.indexOfFirst { it.messageId == id } }
                ?.takeIf { it >= 0 }
                ?: inspectable.lastIndex
            val targetIdx = (currentIdx + delta).coerceIn(0, inspectable.lastIndex)
            val targetId = inspectable[targetIdx].messageId
            lastInterruptedMessageId = null
            userNavigatedFocus = !(cur.unreadQueue.isEmpty() && targetIdx == inspectable.lastIndex)
            val (updated, miss) = hydrateFocusedSpokenSummaryLocked(cur.copy(focusedMessageId = targetId))
            pendingHydration = miss
            if (updated != cur) {
                _feedState.value = updated
                notifyFeed = updated
            }
        }
        notifyFeed?.let(onFeedUpdated)
        pendingHydration?.let(::launchAsyncSpokenSummaryHydration)
    }

    fun refreshFocusedSpokenSummaryFromCache() {
        val diskLookup = lookupCachedSpokenSummary ?: return
        val memLookup = lookupCachedSpokenSummaryInMemory
        val targetGen: Long
        val myEpoch: Long
        val focused: AssistantResponseItem?
        var immediateNotify: ResponseFeedState? = null
        var resolvedFromMemory = false
        synchronized(stateLock) {
            summaryHydrationEpoch += 1L
            myEpoch = summaryHydrationEpoch
            targetGen = sessionGeneration
            cancelSpokenSummaryHydrationLocked()
            val cur = _feedState.value
            focused = cur.focusedResponse
            val memText = if (memLookup != null && focused != null) {
                memLookup(focused.assistantText)?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            resolvedFromMemory = memText != null
            val nextSummary = if (focused != null && memText != null) {
                SpokenSummaryState(messageId = focused.messageId, text = memText)
            } else {
                null
            }
            if (cur.spokenSummary != nextSummary) {
                val updated = cur.copy(spokenSummary = nextSummary)
                _feedState.value = updated
                immediateNotify = updated
            }
        }
        immediateNotify?.let(onFeedUpdated)
        if (focused == null || resolvedFromMemory) return

        // Perform blocking disk lookup strictly outside stateLock so Main-thread UI actions never contend.
        val cached = runCatching { diskLookup(focused.assistantText) }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return
        var notifyFeed: ResponseFeedState? = null
        synchronized(stateLock) {
            if (sessionGeneration != targetGen || summaryHydrationEpoch != myEpoch) {
                return@synchronized
            }
            val cur = _feedState.value
            if (cur.focusedResponse?.messageId != focused.messageId) {
                return@synchronized
            }
            if (cur.spokenSummary?.messageId == focused.messageId && cur.spokenSummary.text.isNotBlank()) {
                return@synchronized
            }
            val updated = cur.copy(
                spokenSummary = SpokenSummaryState(messageId = focused.messageId, text = cached),
            )
            _feedState.value = updated
            notifyFeed = updated
        }
        notifyFeed?.let(onFeedUpdated)
    }

    fun maybeTriggerAutoSpeakIfIdle() {
        val shouldTrigger = synchronized(stateLock) {
            val session = boundSession ?: return@synchronized false
            val state = currentState()
            val feed = _feedState.value
            armed &&
                (state == PttState.ARMED_IDLE || state == PttState.STAGED_DRAFT) &&
                !feed.autoSpeakPaused &&
                !isPlaybackActive() &&
                nextItemToAutoSpeakLocked(feed, windowCache[session.sessionKey]) != null
        }
        if (shouldTrigger) {
            onTriggerAutoSpeak()
        }
    }

    fun buildVoiceReplyContext(): VoiceReplyContext = synchronized(stateLock) {
        val feed = _feedState.value
        val focusedItem = resolveVoiceContextFocusedItemLocked(feed)
        val sameTurnSiblings = if (focusedItem != null) {
            feed.turns
                .firstOrNull { it.turnId == focusedItem.turnId }
                ?.responses
                .orEmpty()
                .asSequence()
                .filter { it.messageId != focusedItem.messageId && it.assistantText.isNotBlank() }
                .map { it.assistantText }
                .toList()
        } else {
            emptyList()
        }
        val pendingUnreadPreviews = feed.unreadQueue
            .asSequence()
            .filter { it.messageId != focusedItem?.messageId && it.assistantText.isNotBlank() }
            .map { item ->
                UnreadReplyPreview(
                    messageId = item.messageId,
                    sourceLabel = formatUnreadSourceLabel(item),
                    previewText = item.assistantText,
                )
            }
            .toList()

        VoiceReplyContext(
            focusedReply = focusedItem?.assistantText,
            focusedTriggerLabel = focusedItem?.let(::formatFocusedTriggerLabel),
            sameTurnSiblings = sameTurnSiblings,
            pendingUnreadPreviews = pendingUnreadPreviews,
        )
    }

    fun currentReplyContextTargetMessageId(): String? = synchronized(stateLock) {
        resolveVoiceContextFocusedItemLocked(_feedState.value)?.messageId
    }

    private fun resolveVoiceContextFocusedItemLocked(feed: ResponseFeedState): AssistantResponseItem? {
        val all = feed.allResponses
        val interruptedItem = lastInterruptedMessageId?.let { id ->
            all.firstOrNull { it.messageId == id }
        }
        if (interruptedItem != null) return interruptedItem

        if (userNavigatedFocus) {
            feed.focusedResponse?.let { return it }
        }

        val heardId = boundSession?.let { tokenStore.getReplyCursor(it.sessionKey)?.lastHeardMessageId }
        val heardItem = heardId?.let { id -> all.firstOrNull { it.messageId == id } }
        if (heardItem != null) return heardItem

        return feed.focusedResponse ?: all.lastOrNull()
    }

    private fun launchSyncLoop(loopToken: Any, initialReason: String) {
        val job = scope.launch(ioDispatcher) {
            runSyncLoop(loopToken = loopToken, initialReason = initialReason)
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                cleanupAbandonedSyncLoop(loopToken, cause)
            }
        }
    }

    private suspend fun runSyncLoop(loopToken: Any, initialReason: String) {
        var activeWaiters: List<CompletableDeferred<Result<ResponseFeedState>>> = emptyList()
        try {
            syncMutex.withLock {
                while (true) {
                    val targetSession: BoundServerSession?
                    val targetGen: Long
                    val doAutoSpeak: Boolean
                    val doForceFocus: Boolean
                    val iterationWaiters: List<CompletableDeferred<Result<ResponseFeedState>>>
                    val cursorBeforeFetch: SessionReplyCursor?
                    val fetchArmEpoch: Long?
                    val fetchLiveSeq: Long
                    @Suppress("UNUSED_VARIABLE")
                    val reason: String

                    synchronized(stateLock) {
                        if (!resyncRequested || activeSyncLoopToken !== loopToken) {
                            if (activeSyncLoopToken === loopToken) {
                                activeSyncLoopToken = null
                            }
                            return@withLock
                        }
                        resyncRequested = false
                        doAutoSpeak = pendingTriggerAutoSpeak
                        doForceFocus = pendingForceFocusLatest
                        reason = pendingReason ?: initialReason
                        pendingTriggerAutoSpeak = false
                        pendingForceFocusLatest = false
                        pendingReason = null
                        iterationWaiters = pendingWaiters.toList()
                        pendingWaiters.clear()
                        targetSession = boundSession
                        targetGen = sessionGeneration
                        cursorBeforeFetch = targetSession?.let { tokenStore.getReplyCursor(it.sessionKey) }
                        val watermarkSnapshot = watermark
                        fetchArmEpoch = watermarkSnapshot?.armEpoch
                        fetchLiveSeq = (watermarkSnapshot as? AutoSpeakWatermark.Uninitialized)?.liveCompletionSeq ?: 0L
                    }
                    activeWaiters = iterationWaiters

                    if (targetSession == null) {
                        val feed = _feedState.value
                        iterationWaiters.forEach { it.complete(Result.success(feed)) }
                        activeWaiters = emptyList()
                        continue
                    }

                    val stopTargets = buildSet {
                        cursorBeforeFetch?.lastHeardMessageId
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() && it != SessionTurnProjection.SESSION_START_BASELINE }
                            ?.let(::add)
                        cursorBeforeFetch?.armedBaselineMessageId
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() && it != SessionTurnProjection.SESSION_START_BASELINE }
                            ?.let(::add)
                    }

                    val fetchResult = runCatching {
                        sessionClient.fetchTurnsWindow(
                            serverUrl = targetSession.serverUrl,
                            sessionId = targetSession.pinnedSession.sessionId,
                            directory = targetSession.pinnedSession.directory,
                            stopAtMessageIds = stopTargets,
                            stopOnAnyTarget = true,
                        )
                    }

                    val fetchErr = fetchResult.exceptionOrNull()
                    if (fetchErr != null) {
                        if (fetchErr is CancellationException) throw fetchErr
                        if (fetchErr is SessionApiException && fetchErr.statusCode == 401) {
                            tokenStore.clearAuth(targetSession.serverId)
                        }
                        iterationWaiters.forEach { it.complete(Result.failure(fetchErr)) }
                        activeWaiters = emptyList()
                        continue
                    }

                    val window = fetchResult.getOrThrow()
                    var appliedFeed: ResponseFeedState? = null
                    var shouldFireAutoSpeak = false
                    var pendingHydration: PendingSummaryHydration? = null

                    synchronized(stateLock) {
                        if (boundSession?.sessionKey == targetSession.sessionKey &&
                            sessionGeneration == targetGen
                        ) {
                            val result = applyWindowLocked(
                                session = targetSession,
                                window = window,
                                fetchArmEpoch = fetchArmEpoch,
                                fetchLiveSeq = fetchLiveSeq,
                                forceFocusLatest = doForceFocus,
                                triggerAutoSpeak = doAutoSpeak,
                            )
                            appliedFeed = result.feed
                            shouldFireAutoSpeak = result.shouldTriggerAutoSpeak
                            pendingHydration = result.pendingHydration
                        }
                    }

                    val feedToReturn = appliedFeed ?: _feedState.value
                    if (appliedFeed != null) {
                        onFeedUpdated(feedToReturn)
                    }
                    pendingHydration?.let(::launchAsyncSpokenSummaryHydration)
                    iterationWaiters.forEach { it.complete(Result.success(feedToReturn)) }
                    activeWaiters = emptyList()

                    if (shouldFireAutoSpeak) {
                        onTriggerAutoSpeak()
                    }
                }
            }
        } catch (ce: CancellationException) {
            activeWaiters.forEach { it.complete(Result.failure(ce)) }
            throw ce
        } finally {
            cleanupAbandonedSyncLoop(loopToken, CancellationException("Sync loop terminated"))
        }
    }

    private fun cleanupAbandonedSyncLoop(loopToken: Any, cause: Throwable) {
        val orphanedWaiters: List<CompletableDeferred<Result<ResponseFeedState>>>
        synchronized(stateLock) {
            if (activeSyncLoopToken === loopToken) {
                activeSyncLoopToken = null
                resyncRequested = false
                pendingTriggerAutoSpeak = false
                pendingForceFocusLatest = false
                pendingReason = null
                orphanedWaiters = pendingWaiters.toList()
                pendingWaiters.clear()
            } else {
                orphanedWaiters = emptyList()
            }
        }
        orphanedWaiters.forEach { it.complete(Result.failure(cause)) }
    }

    private data class PendingSummaryHydration(
        val sessionGeneration: Long,
        val hydrationEpoch: Long,
        val messageId: String,
        val rawText: String,
    )

    private data class ApplyWindowOutcome(
        val feed: ResponseFeedState,
        val shouldTriggerAutoSpeak: Boolean,
        val pendingHydration: PendingSummaryHydration?,
    )

    private fun applyWindowLocked(
        session: BoundServerSession,
        window: TurnsWindow,
        fetchArmEpoch: Long?,
        fetchLiveSeq: Long,
        forceFocusLatest: Boolean,
        triggerAutoSpeak: Boolean,
    ): ApplyWindowOutcome {
        cacheWindowLocked(session.sessionKey, window)

        val curWatermark = watermark
        val waitingForNewerResync = curWatermark is AutoSpeakWatermark.Uninitialized &&
            !activePromptTurn &&
            resyncRequested &&
            (fetchArmEpoch != curWatermark.armEpoch || fetchLiveSeq < curWatermark.liveCompletionSeq)

        if (waitingForNewerResync) {
            val existingCursor = tokenStore.getReplyCursor(session.sessionKey)
            val (projected, miss) = hydrateFocusedSpokenSummaryLocked(
                SessionTurnProjection.projectResponseFeed(
                    chronologicalRecords = window.records,
                    turns = window.turns,
                    cursor = existingCursor,
                    previousState = _feedState.value,
                    forceFocusLatest = false,
                    reachedHistoryStart = window.reachedHistoryStart,
                ),
            )
            _feedState.value = projected
            return ApplyWindowOutcome(projected, false, miss)
        }

        var cursor = tokenStore.getReplyCursor(session.sessionKey)
        if (curWatermark is AutoSpeakWatermark.Uninitialized && !activePromptTurn) {
            val cursorHeardId = cursor?.lastHeardMessageId?.trim()?.takeIf { it.isNotEmpty() }
            val cursorHeardTs = if (cursorHeardId != null) cursor.lastHeardCreatedAtMs.coerceAtLeast(0L) else 0L
            val (effectiveFloorId, effectiveFloorTs) = SessionTurnProjection.resolveHigherFloor(
                records = window.records,
                firstId = curWatermark.minFloorMessageId,
                firstCreatedAtMs = curWatermark.minFloorCreatedAtMs,
                secondId = cursorHeardId,
                secondCreatedAtMs = cursorHeardTs,
            )
            val (anchorId, anchorTs) = if (curWatermark.liveCompletionCount > 0) {
                SessionTurnProjection.computeRolledBackSettledAnchor(
                    turns = window.turns,
                    records = window.records,
                    settledTurnsToStepBack = curWatermark.liveCompletionCount,
                    minFloorMessageId = effectiveFloorId,
                    minFloorCreatedAtMs = effectiveFloorTs,
                )
            } else {
                val rawId = window.latestSettledMessageId ?: SessionTurnProjection.SESSION_START_BASELINE
                val rawTs = if (rawId == SessionTurnProjection.SESSION_START_BASELINE) {
                    0L
                } else {
                    window.records.firstOrNull { it.id == rawId }?.createdAtMs ?: 0L
                }
                SessionTurnProjection.clampAnchorToFloor(
                    candidateId = rawId,
                    candidateCreatedAtMs = rawTs,
                    records = window.records,
                    minFloorMessageId = effectiveFloorId,
                    minFloorCreatedAtMs = effectiveFloorTs,
                )
            }
            watermark = AutoSpeakWatermark.Established(
                armEpoch = curWatermark.armEpoch,
                anchorMessageId = anchorId,
                anchorCreatedAtMs = anchorTs,
            )
            if (cursor == null) {
                cursor = SessionReplyCursor(
                    armedBaselineMessageId = anchorId,
                    armedBaselineCreatedAtMs = anchorTs,
                    updatedAtMs = wallClockMs(),
                )
                tokenStore.saveReplyCursor(session.sessionKey, cursor)
            }
        } else if (cursor == null && curWatermark !is AutoSpeakWatermark.Uninitialized) {
            val baselineId = window.latestSettledMessageId ?: SessionTurnProjection.SESSION_START_BASELINE
            val baselineCreatedAt = if (baselineId == SessionTurnProjection.SESSION_START_BASELINE) {
                0L
            } else {
                window.records.firstOrNull { it.id == baselineId }?.createdAtMs ?: 0L
            }
            cursor = SessionReplyCursor(
                armedBaselineMessageId = baselineId,
                armedBaselineCreatedAtMs = baselineCreatedAt,
                updatedAtMs = wallClockMs(),
            )
            tokenStore.saveReplyCursor(session.sessionKey, cursor)
        }

        val allCompleted = window.turns
            .asSequence()
            .flatMap { it.responses.asSequence() }
            .filter { it.isCompleted && it.assistantText.isNotBlank() }
            .toList()

        val wasInitialDone = initialSyncDoneForSession
        val prevFeed = _feedState.value
        val prevLastTurnId = prevFeed.turns.lastOrNull()?.turnId
        val newLastTurnId = window.turns.lastOrNull()?.turnId
        val prevLatestCompletedId = prevFeed.allResponses.lastOrNull { it.isCompleted }?.messageId
        val newLatestCompletedId = allCompleted.lastOrNull()?.messageId
        val prevLatestAnyId = prevFeed.allResponses.lastOrNull()?.messageId
        val newLatestAnyId = window.turns.lastOrNull()?.responses?.lastOrNull()?.messageId

        val newCompletedAfterAnchor = if (!wasInitialDone) {
            false
        } else {
            allCompleted.any { item ->
                item.messageId !in seenCompletedIds &&
                    SessionTurnProjection.isStrictlyAfterAnchor(
                        item = item,
                        records = window.records,
                        reachedHistoryStart = window.reachedHistoryStart,
                        watermark = watermark,
                        armed = armed,
                    )
            }
        }

        for (item in allCompleted) {
            seenCompletedIds.add(item.messageId)
        }
        initialSyncDoneForSession = true

        val nextAutoSpeakPaused = if (newCompletedAfterAnchor) {
            false
        } else {
            prevFeed.autoSpeakPaused
        }

        val newTurnOrResponseArrived = wasInitialDone && (
            newCompletedAfterAnchor ||
                (newLastTurnId != null && newLastTurnId != prevLastTurnId) ||
                (newLatestAnyId != null && newLatestAnyId != prevLatestAnyId) ||
                (newLatestCompletedId != null && newLatestCompletedId != prevLatestCompletedId)
            )

        val playbackBusy = isPlaybackActive()
        if (!playbackBusy && newTurnOrResponseArrived) {
            userNavigatedFocus = false
        }

        val effectiveForceFocusLatest = forceFocusLatest ||
            (!playbackBusy && !userNavigatedFocus && newTurnOrResponseArrived)

        val (projected, miss) = hydrateFocusedSpokenSummaryLocked(
            SessionTurnProjection.projectResponseFeed(
                chronologicalRecords = window.records,
                turns = window.turns,
                cursor = cursor,
                previousState = prevFeed.copy(
                    autoSpeakPaused = nextAutoSpeakPaused,
                    directAnswer = if (newTurnOrResponseArrived) null else prevFeed.directAnswer,
                ),
                forceFocusLatest = effectiveForceFocusLatest,
                reachedHistoryStart = window.reachedHistoryStart,
            ),
        )

        if (projected.focusedMessageId == projected.inspectableResponses.lastOrNull()?.messageId) {
            userNavigatedFocus = false
        }

        _feedState.value = projected

        val state = currentState()
        val shouldTrigger = triggerAutoSpeak &&
            armed &&
            !activePromptTurn &&
            (state == PttState.ARMED_IDLE || state == PttState.STAGED_DRAFT) &&
            !projected.autoSpeakPaused &&
            !playbackBusy &&
            nextItemToAutoSpeakLocked(projected, window) != null

        return ApplyWindowOutcome(projected, shouldTrigger, miss)
    }

    private fun markItemHeardLocked(
        session: BoundServerSession,
        item: AssistantResponseItem,
    ): Boolean {
        val existing = tokenStore.getReplyCursor(session.sessionKey)
        val existingHeardId = existing?.lastHeardMessageId?.trim()?.takeIf { it.isNotEmpty() }
        val records = windowCache[session.sessionKey]?.records.orEmpty()

        if (existingHeardId == item.messageId) {
            return false
        }
        if (existing != null && existingHeardId != null && records.isNotEmpty()) {
            val existingIdx = records.indexOfFirst { it.id == existingHeardId }
            val newIdx = records.indexOfFirst { it.id == item.messageId }
            if (existingIdx >= 0 && newIdx in 0 until existingIdx) {
                return false
            }
        } else if (existing != null && existingHeardId != null && item.createdAtMs > 0L && existing.lastHeardCreatedAtMs > item.createdAtMs) {
            return false
        }

        val updatedCursor = SessionReplyCursor(
            lastHeardMessageId = item.messageId,
            lastHeardCreatedAtMs = item.createdAtMs,
            armedBaselineMessageId = existing?.armedBaselineMessageId
                ?: SessionTurnProjection.SESSION_START_BASELINE,
            armedBaselineCreatedAtMs = existing?.armedBaselineCreatedAtMs ?: 0L,
            updatedAtMs = wallClockMs(),
        )
        tokenStore.saveReplyCursor(session.sessionKey, updatedCursor)
        return true
    }

    private fun reprojectCurrentFeedLocked(forceFocusLatest: Boolean): ResponseFeedState {
        val session = boundSession ?: return _feedState.value
        val cur = _feedState.value
        val cursor = tokenStore.getReplyCursor(session.sessionKey)
        val cached = windowCache[session.sessionKey]
        val records = cached?.records ?: synthesizeRecordsFromTurns(cur.turns)
        val (projected, miss) = hydrateFocusedSpokenSummaryLocked(
            SessionTurnProjection.projectResponseFeed(
                chronologicalRecords = records,
                turns = cur.turns,
                cursor = cursor,
                previousState = cur,
                forceFocusLatest = forceFocusLatest,
                reachedHistoryStart = cached?.reachedHistoryStart ?: false,
            ),
        )
        if (projected.focusedMessageId == projected.inspectableResponses.lastOrNull()?.messageId) {
            userNavigatedFocus = false
        }
        miss?.let(::launchAsyncSpokenSummaryHydration)
        return projected
    }

    private fun restoreCachedFeedIfEmptyLocked(): Boolean {
        val session = boundSession ?: return false
        val cur = _feedState.value
        if (cur.allResponses.isNotEmpty()) return false
        val cached = windowCache[session.sessionKey] ?: return false
        if (cached.turns.none { it.responses.isNotEmpty() }) return false
        val cursor = tokenStore.getReplyCursor(session.sessionKey)
        val (projected, miss) = hydrateFocusedSpokenSummaryLocked(
            SessionTurnProjection.projectResponseFeed(
                chronologicalRecords = cached.records,
                turns = cached.turns,
                cursor = cursor,
                previousState = cur,
                forceFocusLatest = false,
                reachedHistoryStart = cached.reachedHistoryStart,
            ),
        )
        _feedState.value = projected
        miss?.let(::launchAsyncSpokenSummaryHydration)
        return true
    }

    private fun hydrateFocusedSpokenSummaryLocked(
        feed: ResponseFeedState,
    ): Pair<ResponseFeedState, PendingSummaryHydration?> {
        val fastLookup = lookupCachedSpokenSummaryInMemory ?: lookupCachedSpokenSummary ?: return feed to null
        val focused = feed.focusedResponse ?: return feed to null
        if (feed.spokenSummary?.messageId == focused.messageId && feed.spokenSummary.text.isNotBlank()) {
            return feed to null
        }
        val cachedText = fastLookup(focused.assistantText)?.trim()?.takeIf { it.isNotEmpty() }
        if (cachedText != null) {
            return feed.copy(
                spokenSummary = SpokenSummaryState(
                    messageId = focused.messageId,
                    text = cachedText,
                ),
            ) to null
        }
        // Only schedule async disk hydration when a separate non-blocking memory lookup was configured.
        val miss = if (lookupCachedSpokenSummaryInMemory != null && lookupCachedSpokenSummary != null) {
            summaryHydrationEpoch += 1L
            PendingSummaryHydration(
                sessionGeneration = sessionGeneration,
                hydrationEpoch = summaryHydrationEpoch,
                messageId = focused.messageId,
                rawText = focused.assistantText,
            )
        } else {
            null
        }
        return feed to miss
    }

    private fun launchAsyncSpokenSummaryHydration(request: PendingSummaryHydration) {
        val diskLookup = lookupCachedSpokenSummary ?: return
        val job = scope.launch(ioDispatcher) {
            val cached = runCatching { diskLookup(request.rawText) }
                .getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return@launch
            var updatedFeed: ResponseFeedState? = null
            synchronized(stateLock) {
                if (sessionGeneration != request.sessionGeneration) return@synchronized
                if (summaryHydrationEpoch != request.hydrationEpoch) return@synchronized
                val cur = _feedState.value
                if (cur.focusedResponse?.messageId != request.messageId) return@synchronized
                if (cur.spokenSummary?.messageId == request.messageId && cur.spokenSummary.text.isNotBlank()) {
                    return@synchronized
                }
                val next = cur.copy(
                    spokenSummary = SpokenSummaryState(
                        messageId = request.messageId,
                        text = cached,
                    ),
                )
                _feedState.value = next
                updatedFeed = next
            }
            updatedFeed?.let(onFeedUpdated)
        }
        val prev = synchronized(hydrationLock) {
            spokenSummaryHydrationJob.also { spokenSummaryHydrationJob = job }
        }
        prev?.cancel()
    }

    private fun cancelSpokenSummaryHydrationLocked() {
        synchronized(hydrationLock) {
            spokenSummaryHydrationJob?.cancel()
            spokenSummaryHydrationJob = null
        }
    }

    private fun nextItemToAutoSpeakLocked(
        feed: ResponseFeedState,
        window: TurnsWindow?,
    ): AssistantResponseItem? = SessionTurnProjection.nextItemToAutoSpeak(
        feed = feed,
        window = window,
        watermark = watermark,
        armed = armed,
    )

    private fun createUninitializedWatermarkLocked(session: BoundServerSession): AutoSpeakWatermark.Uninitialized {
        val persistedCursor = tokenStore.getReplyCursor(session.sessionKey)
        val minFloorId = persistedCursor?.lastHeardMessageId?.trim()?.takeIf { it.isNotEmpty() }
        val minFloorTs = if (minFloorId != null) {
            persistedCursor.lastHeardCreatedAtMs.coerceAtLeast(0L)
        } else {
            0L
        }
        armEpochCounter += 1L
        return AutoSpeakWatermark.Uninitialized(
            armEpoch = armEpochCounter,
            liveCompletionCount = 0,
            liveCompletionSeq = 0L,
            minFloorMessageId = minFloorId,
            minFloorCreatedAtMs = minFloorTs,
        )
    }

    private fun prepareArmedStreamLocked(
        session: BoundServerSession,
        targetGen: Long,
    ): Job {
        val readySignal = CompletableDeferred<Unit>()
        val streamToken = Any()
        armedStreamReady = readySignal
        armedStreamToken = streamToken
        streamPhase = ArmedStreamPhase.CONNECTING
        isStreamConnected = false
        streamServerUrl = session.serverUrl
        streamSessionId = session.pinnedSession.sessionId
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                eventStreamClient.observeTurnEvents(
                    serverUrl = session.serverUrl,
                    targetSessionId = session.pinnedSession.sessionId,
                    notifyReadyOnReconnect = true,
                    onReady = {
                        var becameReady = false
                        synchronized(stateLock) {
                            val currentGen = armed &&
                                armedStreamToken === streamToken &&
                                boundSession?.sessionKey == session.sessionKey &&
                                sessionGeneration == targetGen
                            if (currentGen && streamPhase != ArmedStreamPhase.READY) {
                                streamPhase = ArmedStreamPhase.READY
                                isStreamConnected = true
                                activeTurnEvents.tryEmit(
                                    SequencedTurnEvent(++streamEventSeq, TurnEvent.StreamConnected),
                                )
                                becameReady = true
                            }
                        }
                        readySignal.complete(Unit)
                        if (becameReady) {
                            onStreamConnected?.invoke()
                        }
                    },
                ).collect { event ->
                    if (event === TurnEvent.StreamConnected) {
                        // StreamConnected is published atomically in onReady once the ready frame arrives.
                        return@collect
                    }
                    var loopTokenToStart: Any? = null
                    var syncReason: String? = null
                    synchronized(stateLock) {
                        val currentGen = armed &&
                            armedStreamToken === streamToken &&
                            boundSession?.sessionKey == session.sessionKey &&
                            sessionGeneration == targetGen
                        if (currentGen) {
                            if (event === TurnEvent.StreamDisconnected) {
                                if (streamPhase != ArmedStreamPhase.DISCONNECTED) {
                                    streamPhase = ArmedStreamPhase.DISCONNECTED
                                    isStreamConnected = false
                                    activeTurnEvents.tryEmit(
                                        SequencedTurnEvent(++streamEventSeq, TurnEvent.StreamDisconnected),
                                    )
                                }
                                return@synchronized
                            }
                            val curWatermark = watermark
                            if (curWatermark is AutoSpeakWatermark.Uninitialized) {
                                when (event) {
                                    TurnEvent.Completed -> {
                                        watermark = curWatermark.copy(
                                            liveCompletionCount = if (curWatermark.inCompletedStreak) {
                                                curWatermark.liveCompletionCount
                                            } else {
                                                curWatermark.liveCompletionCount + 1
                                            },
                                            liveCompletionSeq = curWatermark.liveCompletionSeq + 1L,
                                            inCompletedStreak = true,
                                        )
                                    }
                                    is TurnEvent.SyntheticArrived -> {
                                        if (curWatermark.inCompletedStreak) {
                                            watermark = curWatermark.copy(inCompletedStreak = false)
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                            if (event is TurnEvent.Completed || event is TurnEvent.SyntheticArrived) {
                                val reason = when (event) {
                                    TurnEvent.Completed -> "ws_completed"
                                    is TurnEvent.SyntheticArrived -> "ws_synthetic_${event.source ?: "unknown"}"
                                }
                                syncReason = reason
                                enqueueSyncRequestLocked(
                                    reason = reason,
                                    triggerAutoSpeak = true,
                                    forceFocusLatest = false,
                                    waiter = null,
                                )
                                if (activeSyncLoopToken == null) {
                                    loopTokenToStart = Any().also { activeSyncLoopToken = it }
                                }
                            }
                            activeTurnEvents.tryEmit(SequencedTurnEvent(++streamEventSeq, event))
                        }
                    }
                    val token = loopTokenToStart
                    val reason = syncReason
                    if (token != null && reason != null) {
                        launchSyncLoop(token, reason)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (t is SessionApiException && t.statusCode == 401) {
                    tokenStore.clearAuth(session.serverId)
                    onUnauthorized?.invoke(session.serverId)
                }
            } finally {
                synchronized(stateLock) {
                    if (armedStreamToken === streamToken && streamPhase != ArmedStreamPhase.DISCONNECTED) {
                        streamPhase = ArmedStreamPhase.DISCONNECTED
                        isStreamConnected = false
                        activeTurnEvents.tryEmit(
                            SequencedTurnEvent(++streamEventSeq, TurnEvent.StreamDisconnected),
                        )
                    }
                }
                readySignal.cancel()
            }
        }
        armedStreamJob = job
        return job
    }

    private fun detachArmedStreamLocked(): Pair<Job?, CompletableDeferred<Unit>?> {
        val job = armedStreamJob
        val ready = armedStreamReady
        val hadActiveStream = job != null || streamPhase != ArmedStreamPhase.DISCONNECTED
        armedStreamJob = null
        armedStreamReady = null
        armedStreamToken = null
        streamPhase = ArmedStreamPhase.DISCONNECTED
        isStreamConnected = false
        streamServerUrl = null
        streamSessionId = null
        if (hadActiveStream) {
            activeTurnEvents.tryEmit(SequencedTurnEvent(++streamEventSeq, TurnEvent.StreamDisconnected))
        }
        return job to ready
    }

    private fun clearSessionScopedStateLocked() {
        watermark = null
        activeSpeechProgress = null
        lastInterruptedMessageId = null
        userNavigatedFocus = false
        seenCompletedIds.clear()
        initialSyncDoneForSession = false
        activePromptTurn = false
        summaryHydrationEpoch += 1L
        cancelSpokenSummaryHydrationLocked()
    }

    private fun enqueueSyncRequestLocked(
        reason: String,
        triggerAutoSpeak: Boolean,
        forceFocusLatest: Boolean,
        waiter: CompletableDeferred<Result<ResponseFeedState>>?,
    ) {
        resyncRequested = true
        pendingTriggerAutoSpeak = pendingTriggerAutoSpeak || triggerAutoSpeak
        pendingForceFocusLatest = pendingForceFocusLatest || forceFocusLatest
        pendingReason = reason
        if (waiter != null) {
            pendingWaiters.add(waiter)
        }
    }

    private fun clearPendingSyncOnSessionSwitchLocked(): List<CompletableDeferred<Result<ResponseFeedState>>> {
        resyncRequested = false
        pendingTriggerAutoSpeak = false
        pendingForceFocusLatest = false
        pendingReason = null
        val waiters = pendingWaiters.toList()
        pendingWaiters.clear()
        return waiters
    }

    private fun cacheWindowLocked(sessionKey: String, window: TurnsWindow) {
        windowCache[sessionKey] = window
        if (windowCache.size > MAX_CACHED_WINDOWS) {
            val oldestKey = windowCache.keys.firstOrNull()
            if (oldestKey != null && oldestKey != sessionKey) {
                windowCache.remove(oldestKey)
            }
        }
    }

    private fun formatFocusedTriggerLabel(item: AssistantResponseItem): String? {
        val explicit = item.triggerLabel?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit
        return when (item.triggerKind) {
            TurnTriggerKind.USER_PROMPT -> null
            TurnTriggerKind.ASYNC_SESSION_RESULT -> "Async session"
            TurnTriggerKind.SUBAGENT_REPORT -> "Subagent"
        }
    }

    private fun formatUnreadSourceLabel(item: AssistantResponseItem): String {
        val explicit = item.triggerLabel?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit
        return when (item.triggerKind) {
            TurnTriggerKind.USER_PROMPT -> "Reply"
            TurnTriggerKind.ASYNC_SESSION_RESULT -> "Async session"
            TurnTriggerKind.SUBAGENT_REPORT -> "Subagent"
        }
    }

    private fun synthesizeRecordsFromTurns(turns: List<SessionTurn>): List<ParsedSessionRecord> {
        val list = ArrayList<ParsedSessionRecord>()
        for (turn in turns) {
            for (resp in turn.responses) {
                list.add(
                    ParsedSessionRecord.AssistantRecord(
                        id = resp.messageId,
                        createdAtMs = resp.createdAtMs,
                        completedAtMs = if (resp.isCompleted) resp.createdAtMs else null,
                        finish = if (resp.isCompleted) "stop" else null,
                        hasTimeObject = true,
                        text = resp.assistantText,
                    ),
                )
            }
        }
        return list
    }

    companion object {
        private const val MAX_CACHED_WINDOWS = 32
        internal const val MIN_AUDIBLE_COMMIT_MS = SessionTurnProjection.MIN_AUDIBLE_COMMIT_MS
        internal const val SHORT_CLIP_THRESHOLD_MS = SessionTurnProjection.SHORT_CLIP_THRESHOLD_MS

        private fun defaultElapsedMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }
    }
}
