package com.openchamber.ptt.service

import com.openchamber.ptt.logging.VoiceUxLogger
import com.openchamber.ptt.storage.PinnedSession
import com.openchamber.ptt.storage.StagedDraft
import com.openchamber.ptt.storage.TokenStore
import com.openchamber.ptt.tts.TtsClient
import com.openchamber.ptt.tts.TtsEngine
import com.openchamber.ptt.tts.TtsInputMode
import com.openchamber.ptt.tts.TtsPlaybackResult
import com.openchamber.ptt.tts.TtsResumeBookmark
import com.openchamber.ptt.tts.VoiceRole
import com.openchamber.ptt.voice.AssistantResponseItem
import com.openchamber.ptt.voice.SessionClient
import com.openchamber.ptt.voice.TurnTriggerKind
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

internal data class TtsSpeakRequest(
    val serverUrl: String,
    val text: String,
    val role: VoiceRole = VoiceRole.AGENT,
    val sessionLabel: String? = null,
    val inputModeOverride: TtsInputMode? = null,
    val kind: String = AgentTurnRunner.TTS_KIND_REPLY,
    val notifySpokenSummary: Boolean = true,
    val isManualRead: Boolean = false,
    val messageId: String? = null,
    val onAudibleStart: ((messageId: String?, estimatedDurationMs: Long?) -> Unit)? = null,
)

internal data class VoicePreviewRequest(
    val serverUrl: String,
    val text: String,
    val engine: TtsEngine,
    val voiceId: String? = null,
    val kokoroSpeakerId: Int? = null,
    val role: VoiceRole = VoiceRole.AGENT,
)

/**
 * Single-owner FIFO and preempting coordinator for all TTS playback intents
 * (auto-speak reply draining, operator confirmations, manual Read Aloud, staged draft
 * readback, permission alerts, and idle voice previews).
 *
 * Concurrency guarantees:
 * - **Two-phase preemption** ([preemptWithManualRead], [preemptWithDraftPreview],
 *   [preemptWithVoicePreview]): Phase 1 increments [epoch] under [lock] and clears the
 *   queue *without* enqueuing the replacement; outside [lock], active playback is stopped
 *   and cancelled; Phase 2 re-acquires [lock] and enqueues the replacement only if [epoch]
 *   (and [previewEpoch] for previews) still matches. This guarantees the worker coroutine
 *   cannot dequeue and start the replacement before [stopTts] finishes.
 * - **Scoped cancellation epochs** ([permissionEpoch], [previewEpoch]):
 *   [cancelPermissionAlert] and [cancelVoicePreview] bump only their own epoch and cancel
 *   the active matching `activeIntentJob` directly without calling global [stopTts], so
 *   `TtsPlayer`'s per-caller `invokeOnCompletion` stops hardware for that generation only
 *   and never aborts unrelated reply speech.
 * - **Self-healing TTS state exit**: [runWorkerLoop] invokes [onTtsFinished] whenever a
 *   state-bound TTS intent (`isTtsStateIntent == true`) finishes as `COMPLETED` or
 *   `ABORTED` while still at the current [epoch], with an empty queue and matching
 *   `PttState`, preventing `PttStateMachine` from wedging in `SPEAKING_TTS` or
 *   `STAGED_DRAFT_SPEAKING`.
 * - **Lock-free activity check**: [isPlaybackActive] reads an [AtomicBoolean] so
 *   `SessionResponseController` can query playback busyness under its own lock without
 *   risking AB-BA lock inversion with [lock].
 */
internal class SpeechCoordinator(
    private val scope: CoroutineScope,
    private val tokenStore: TokenStore,
    private val sessionClient: SessionClient,
    private val voiceUxLogger: VoiceUxLogger,
    private val speakTts: suspend (TtsSpeakRequest) -> TtsPlaybackResult,
    private val resumeTtsBookmark: (suspend (TtsResumeBookmark) -> TtsPlaybackResult)? = null,
    private val speakPreview: (suspend (VoicePreviewRequest) -> Unit)? = null,
    private val stopTts: () -> Unit = {},
    private val withStandalonePlaybackFocus: suspend (suspend () -> Unit) -> Unit = { it() },
    private val currentState: () -> PttState,
    private val currentLastReply: () -> String? = { null },
    private val updateLastReply: (String?) -> Unit = {},
    private val updateLastSpokenSummary: (String?) -> Unit = {},
    private val updateStatusText: (String) -> Unit = {},
    private val syncActiveBubble: (statusSummary: String?) -> Unit = {},
    private val onTtsFinished: () -> Unit,
    private val onError: (message: String?, isAuthExpired: Boolean) -> Unit,
    private val onSyncForManualReadAloud: (suspend () -> Unit)? = null,
    private val standaloneFallbackMode: Boolean = false,
    private val hasCachedResponses: () -> Boolean = { !currentLastReply().isNullOrBlank() },
    private val nextAutoSpeakItem: () -> AssistantResponseItem? = { null },
    private val nextUnreadItem: () -> AssistantResponseItem? = { null },
    private val itemsForManualReadAloud: () -> List<AssistantResponseItem> = { emptyList() },
    private val findResponseById: (String) -> AssistantResponseItem? = { null },
    private val markItemHeard: (AssistantResponseItem) -> Unit = {},
    private val setSpeakingMessage: (String?) -> Unit = {},
    private val onSpeechAudibleStart: (messageId: String?, estimatedDurationMs: Long?) -> Unit = { _, _ -> },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private enum class ActiveSpeechKind {
        DRAIN_AUTO_REPLIES,
        OPERATOR_SPEECH,
        PERMISSION_ALERT,
        MANUAL_READ,
        DRAFT_PREVIEW,
        EXPLICIT_ITEMS,
        RESUME_BOOKMARK,
        VOICE_PREVIEW,
    }

    private enum class IntentOutcome {
        COMPLETED,
        PAUSED,
        ABORTED,
        ERROR,
    }

    private data class PausedContinuation(
        val messageId: String?,
        val remainingExplicitItems: List<AssistantResponseItem>,
        val drainTrailingAutoItems: Boolean,
        val isManualRead: Boolean,
    )

    private sealed interface SpeechIntent {
        val epoch: Long
        val kind: ActiveSpeechKind
        val isTtsStateIntent: Boolean
            get() = kind != ActiveSpeechKind.PERMISSION_ALERT &&
                kind != ActiveSpeechKind.VOICE_PREVIEW

        data class DrainAutoReplies(
            override val epoch: Long,
            val serverId: String,
            val serverUrl: String,
            val pinnedSession: PinnedSession,
            val waiters: MutableList<CompletableDeferred<Unit>> = mutableListOf(),
        ) : SpeechIntent {
            override val kind: ActiveSpeechKind = ActiveSpeechKind.DRAIN_AUTO_REPLIES
        }

        data class OperatorSpeech(
            override val epoch: Long,
            val serverId: String,
            val serverUrl: String,
            val pinnedSession: PinnedSession,
            val text: String,
            val speechKind: String,
            val waiters: MutableList<CompletableDeferred<Unit>> = mutableListOf(),
        ) : SpeechIntent {
            override val kind: ActiveSpeechKind = ActiveSpeechKind.OPERATOR_SPEECH
        }

        data class PermissionAlert(
            override val epoch: Long,
            val permissionEpoch: Long,
            val serverId: String,
            val serverUrl: String,
            val toolName: String,
        ) : SpeechIntent {
            override val kind: ActiveSpeechKind = ActiveSpeechKind.PERMISSION_ALERT
        }

        data class ManualRead(
            override val epoch: Long,
            val serverId: String,
            val serverUrl: String,
            val pinnedSession: PinnedSession,
            val drainTrailingAutoItems: Boolean,
        ) : SpeechIntent {
            override val kind: ActiveSpeechKind = ActiveSpeechKind.MANUAL_READ
        }

        data class DraftPreview(
            override val epoch: Long,
            val serverId: String?,
            val serverUrl: String,
            val draft: StagedDraft,
        ) : SpeechIntent {
            override val kind: ActiveSpeechKind = ActiveSpeechKind.DRAFT_PREVIEW
        }

        data class ExplicitItems(
            override val epoch: Long,
            val serverId: String,
            val serverUrl: String,
            val pinnedSession: PinnedSession,
            val items: List<AssistantResponseItem>,
            val drainTrailingAutoItems: Boolean = false,
            val isManualRead: Boolean = false,
            val waiters: MutableList<CompletableDeferred<Unit>> = mutableListOf(),
        ) : SpeechIntent {
            override val kind: ActiveSpeechKind = ActiveSpeechKind.EXPLICIT_ITEMS
        }

        data class ResumeBookmark(
            override val epoch: Long,
            val serverId: String,
            val serverUrl: String,
            val pinnedSession: PinnedSession,
            val bookmark: TtsResumeBookmark,
            val remainingExplicitItems: List<AssistantResponseItem>,
            val drainTrailingAutoItems: Boolean,
            val isManualRead: Boolean,
        ) : SpeechIntent {
            override val kind: ActiveSpeechKind = ActiveSpeechKind.RESUME_BOOKMARK
        }

        data class VoicePreview(
            override val epoch: Long,
            val previewEpoch: Long,
            val serverId: String?,
            val request: VoicePreviewRequest,
            val onPreviewFailed: ((Throwable) -> Unit)? = null,
        ) : SpeechIntent {
            override val kind: ActiveSpeechKind = ActiveSpeechKind.VOICE_PREVIEW
        }
    }

    private val lock = Any()
    private val playbackActiveFlag = AtomicBoolean(false)
    private var epoch: Long = 0L
    private var permissionEpoch: Long = 0L
    private var previewEpoch: Long = 0L
    private val queue = ArrayDeque<SpeechIntent>()
    private var workerJob: Job? = null
    private var activeIntentJob: Job? = null
    private var activeIntent: SpeechIntent? = null
    private var drainRecheckRequested: Boolean = false
    private val activeDrainWaiters = mutableListOf<CompletableDeferred<Unit>>()
    private var pausedContinuation: PausedContinuation? = null
    private var activeCurrentMessageId: String? = null
    private var activeRemainingExplicitItems: List<AssistantResponseItem> = emptyList()
    private var activeDrainTrailing: Boolean = false
    private var activeIsManualRead: Boolean = false

    val isPlaybackActive: Boolean
        get() = playbackActiveFlag.get()

    fun enqueueDrainAutoReplies(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
    ) {
        enqueueDrainAutoRepliesInternal(serverId, serverUrl, pinnedSession, waiter = null)
    }

    suspend fun enqueueDrainAutoRepliesAndAwait(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
    ) {
        val waiter = CompletableDeferred<Unit>()
        enqueueDrainAutoRepliesInternal(serverId, serverUrl, pinnedSession, waiter = waiter)
        waiter.await()
    }

    private fun enqueueDrainAutoRepliesInternal(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        waiter: CompletableDeferred<Unit>?,
    ) {
        val jobToStart: Job?
        synchronized(lock) {
            val curActive = activeIntent
            if ((curActive is SpeechIntent.DrainAutoReplies || curActive is SpeechIntent.OperatorSpeech) &&
                curActive.epoch == epoch
            ) {
                drainRecheckRequested = true
                if (waiter != null) activeDrainWaiters += waiter
                playbackActiveFlag.set(true)
                jobToStart = ensureWorkerLocked()
            } else {
                val existingQueued = queue.firstOrNull {
                    it is SpeechIntent.DrainAutoReplies && it.epoch == epoch
                } as? SpeechIntent.DrainAutoReplies
                if (existingQueued != null) {
                    if (waiter != null) existingQueued.waiters += waiter
                    playbackActiveFlag.set(true)
                    jobToStart = ensureWorkerLocked()
                } else {
                    val intent = SpeechIntent.DrainAutoReplies(
                        epoch = epoch,
                        serverId = serverId,
                        serverUrl = serverUrl,
                        pinnedSession = pinnedSession,
                    )
                    if (waiter != null) intent.waiters += waiter
                    queue.addLast(intent)
                    playbackActiveFlag.set(true)
                    jobToStart = ensureWorkerLocked()
                }
            }
        }
        jobToStart?.start()
    }

    fun enqueueOperatorSpeech(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        text: String,
        speechKind: String,
    ) {
        enqueueOperatorSpeechInternal(serverId, serverUrl, pinnedSession, text, speechKind, waiter = null)
    }

    suspend fun enqueueOperatorSpeechAndAwait(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        text: String,
        speechKind: String,
    ) {
        val waiter = CompletableDeferred<Unit>()
        enqueueOperatorSpeechInternal(serverId, serverUrl, pinnedSession, text, speechKind, waiter = waiter)
        waiter.await()
    }

    private fun enqueueOperatorSpeechInternal(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        text: String,
        speechKind: String,
        waiter: CompletableDeferred<Unit>?,
    ) {
        val jobToStart: Job?
        synchronized(lock) {
            val intent = SpeechIntent.OperatorSpeech(
                epoch = epoch,
                serverId = serverId,
                serverUrl = serverUrl,
                pinnedSession = pinnedSession,
                text = text,
                speechKind = speechKind,
            )
            if (waiter != null) intent.waiters += waiter
            queue.addLast(intent)
            playbackActiveFlag.set(true)
            jobToStart = ensureWorkerLocked()
        }
        jobToStart?.start()
    }

    suspend fun enqueueExplicitItemsAndAwait(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        items: List<AssistantResponseItem>,
    ) {
        val waiter = CompletableDeferred<Unit>()
        val jobToStart: Job?
        synchronized(lock) {
            val intent = SpeechIntent.ExplicitItems(
                epoch = epoch,
                serverId = serverId,
                serverUrl = serverUrl,
                pinnedSession = pinnedSession,
                items = items,
            )
            intent.waiters += waiter
            queue.addLast(intent)
            playbackActiveFlag.set(true)
            jobToStart = ensureWorkerLocked()
        }
        jobToStart?.start()
        waiter.await()
    }

    fun enqueuePermissionAlert(
        serverId: String,
        serverUrl: String,
        toolName: String,
    ) {
        val jobToStart: Job?
        synchronized(lock) {
            queue.removeAll { it is SpeechIntent.PermissionAlert }
            queue.addLast(
                SpeechIntent.PermissionAlert(
                    epoch = epoch,
                    permissionEpoch = permissionEpoch,
                    serverId = serverId,
                    serverUrl = serverUrl,
                    toolName = toolName,
                ),
            )
            playbackActiveFlag.set(true)
            jobToStart = ensureWorkerLocked()
        }
        jobToStart?.start()
    }

    fun cancelPermissionAlert() {
        val jobToCancel: Job?
        synchronized(lock) {
            permissionEpoch += 1L
            queue.removeAll { it is SpeechIntent.PermissionAlert }
            jobToCancel = if (activeIntent is SpeechIntent.PermissionAlert) {
                activeIntentJob
            } else {
                null
            }
        }
        jobToCancel?.cancel(CancellationException("Permission resolved"))
    }

    fun preemptWithManualRead(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        drainTrailingAutoItems: Boolean,
    ) {
        synchronized(lock) {
            pausedContinuation = null
        }
        preemptTwoPhase(cancelReason = "Preempted by manual read") { targetEpoch, _ ->
            SpeechIntent.ManualRead(
                epoch = targetEpoch,
                serverId = serverId,
                serverUrl = serverUrl,
                pinnedSession = pinnedSession,
                drainTrailingAutoItems = drainTrailingAutoItems,
            )
        }
    }

    fun preemptWithExplicitItem(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        item: AssistantResponseItem,
        drainTrailingAutoItems: Boolean = false,
        isManualRead: Boolean = true,
    ) {
        synchronized(lock) {
            pausedContinuation = null
        }
        preemptTwoPhase(cancelReason = "Preempted by explicit response") { targetEpoch, _ ->
            SpeechIntent.ExplicitItems(
                epoch = targetEpoch,
                serverId = serverId,
                serverUrl = serverUrl,
                pinnedSession = pinnedSession,
                items = listOf(item),
                drainTrailingAutoItems = drainTrailingAutoItems,
                isManualRead = isManualRead,
            )
        }
    }

    fun preemptWithResume(
        serverId: String,
        serverUrl: String,
        pinnedSession: PinnedSession,
        bookmark: TtsResumeBookmark,
        defaultDrainTrailingAutoItems: Boolean,
    ) {
        val cont = synchronized(lock) {
            val existing = pausedContinuation
            if (existing != null && existing.messageId == bookmark.messageId) {
                pausedContinuation = null
                existing
            } else {
                pausedContinuation = null
                null
            }
        }
        preemptTwoPhase(
            cancelReason = "Preempted by playback resume",
            stopHardware = false,
        ) { targetEpoch, _ ->
            SpeechIntent.ResumeBookmark(
                epoch = targetEpoch,
                serverId = serverId,
                serverUrl = serverUrl,
                pinnedSession = pinnedSession,
                bookmark = bookmark,
                remainingExplicitItems = cont?.remainingExplicitItems.orEmpty(),
                drainTrailingAutoItems = cont?.drainTrailingAutoItems ?: defaultDrainTrailingAutoItems,
                isManualRead = cont?.isManualRead ?: bookmark.isManualRead,
            )
        }
    }

    fun pauseSpeech(pauseTts: () -> TtsResumeBookmark?): TtsResumeBookmark? {
        val waitersToRelease: List<CompletableDeferred<Unit>>
        val jobToCancel: Job?
        synchronized(lock) {
            epoch += 1L
            permissionEpoch += 1L
            previewEpoch += 1L
            val curActive = activeIntent
            val trailing = drainRecheckRequested ||
                activeDrainTrailing ||
                curActive is SpeechIntent.DrainAutoReplies ||
                (curActive is SpeechIntent.ManualRead && curActive.drainTrailingAutoItems) ||
                (curActive is SpeechIntent.ExplicitItems && curActive.drainTrailingAutoItems) ||
                (curActive is SpeechIntent.ResumeBookmark && curActive.drainTrailingAutoItems)
            pausedContinuation = PausedContinuation(
                messageId = activeCurrentMessageId,
                remainingExplicitItems = activeRemainingExplicitItems,
                drainTrailingAutoItems = trailing,
                isManualRead = activeIsManualRead ||
                    curActive is SpeechIntent.ManualRead ||
                    (curActive is SpeechIntent.ResumeBookmark && curActive.isManualRead),
            )
            drainRecheckRequested = false
            waitersToRelease = collectAndClearAllWaitersLocked()
            queue.clear()
            jobToCancel = activeIntentJob
            playbackActiveFlag.set(false)
        }
        val bookmark = pauseTts()
        jobToCancel?.cancel(CancellationException("Speech paused"))
        waitersToRelease.forEach { it.complete(Unit) }
        return bookmark
    }

    fun clearPausedContinuation() {
        synchronized(lock) {
            pausedContinuation = null
        }
    }

    internal suspend fun awaitWorkerIdle() {
        while (true) {
            val job = synchronized(lock) { workerJob } ?: return
            job.join()
        }
    }

    fun preemptWithDraftPreview(
        serverId: String?,
        serverUrl: String,
        draft: StagedDraft,
    ) {
        preemptTwoPhase(cancelReason = "Preempted by draft preview") { targetEpoch, _ ->
            SpeechIntent.DraftPreview(
                epoch = targetEpoch,
                serverId = serverId,
                serverUrl = serverUrl,
                draft = draft,
            )
        }
    }

    fun preemptWithVoicePreview(
        serverId: String?,
        request: VoicePreviewRequest,
        onPreviewFailed: ((Throwable) -> Unit)? = null,
    ) {
        if (currentState().isBusyWithTurn || currentState() == PttState.PAUSED_TTS) return
        preemptTwoPhase(
            cancelReason = "Preempted by voice preview",
            shouldProceedPhase2Locked = { targetEpoch, targetPreviewEpoch ->
                epoch == targetEpoch &&
                    previewEpoch == targetPreviewEpoch &&
                    !currentState().isBusyWithTurn &&
                    currentState() != PttState.PAUSED_TTS
            },
        ) { targetEpoch, targetPreviewEpoch ->
            SpeechIntent.VoicePreview(
                epoch = targetEpoch,
                previewEpoch = targetPreviewEpoch,
                serverId = serverId,
                request = request,
                onPreviewFailed = onPreviewFailed,
            )
        }
    }

    fun cancelVoicePreview() {
        val jobToCancel: Job?
        synchronized(lock) {
            previewEpoch += 1L
            queue.removeAll { it is SpeechIntent.VoicePreview }
            jobToCancel = if (activeIntent is SpeechIntent.VoicePreview) {
                activeIntentJob
            } else {
                null
            }
        }
        jobToCancel?.cancel(CancellationException("Voice preview stopped"))
    }

    fun abortAllSpeech() {
        val targetEpoch: Long
        val waitersToRelease: List<CompletableDeferred<Unit>>
        val jobToCancel: Job?
        synchronized(lock) {
            epoch += 1L
            permissionEpoch += 1L
            previewEpoch += 1L
            drainRecheckRequested = false
            pausedContinuation = null
            activeCurrentMessageId = null
            activeRemainingExplicitItems = emptyList()
            activeDrainTrailing = false
            activeIsManualRead = false
            waitersToRelease = collectAndClearAllWaitersLocked()
            queue.clear()
            targetEpoch = epoch
            jobToCancel = activeIntentJob
            playbackActiveFlag.set(false)
        }
        if (isEpochActive(targetEpoch)) {
            setSpeakingMessage(null)
            stopTts()
        }
        jobToCancel?.cancel(CancellationException("Speech aborted"))
        waitersToRelease.forEach { it.complete(Unit) }
    }

    private inline fun preemptTwoPhase(
        cancelReason: String,
        stopHardware: Boolean = true,
        crossinline shouldProceedPhase2Locked: (targetEpoch: Long, targetPreviewEpoch: Long) -> Boolean = { targetEpoch, _ ->
            epoch == targetEpoch
        },
        crossinline buildIntentLocked: (targetEpoch: Long, targetPreviewEpoch: Long) -> SpeechIntent,
    ) {
        val targetEpoch: Long
        val targetPreviewEpoch: Long
        val waitersToRelease: List<CompletableDeferred<Unit>>
        val jobToCancel: Job?
        synchronized(lock) {
            epoch += 1L
            permissionEpoch += 1L
            previewEpoch += 1L
            drainRecheckRequested = false
            waitersToRelease = collectAndClearAllWaitersLocked()
            queue.clear()
            targetEpoch = epoch
            targetPreviewEpoch = previewEpoch
            jobToCancel = activeIntentJob
        }
        if (stopHardware && isEpochActive(targetEpoch)) {
            setSpeakingMessage(null)
            stopTts()
        }
        jobToCancel?.cancel(CancellationException(cancelReason))
        waitersToRelease.forEach { it.complete(Unit) }

        val jobToStart: Job? = synchronized(lock) {
            if (shouldProceedPhase2Locked(targetEpoch, targetPreviewEpoch)) {
                queue.addLast(buildIntentLocked(targetEpoch, targetPreviewEpoch))
                playbackActiveFlag.set(true)
                ensureWorkerLocked()
            } else {
                null
            }
        }
        jobToStart?.start()
    }

    private fun ensureWorkerLocked(): Job? {
        if (workerJob?.isActive == true) return null
        lateinit var myJob: Job
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            runWorkerLoop(myJob)
        }
        myJob = job
        workerJob = job
        return job
    }

    private suspend fun runWorkerLoop(myWorkerJob: Job) {
        try {
            supervisorScope {
                while (isActive) {
                    val intent = synchronized(lock) {
                        if (queue.isEmpty()) {
                            playbackActiveFlag.set(false)
                            if (workerJob === myWorkerJob) {
                                workerJob = null
                            }
                            null
                        } else {
                            val next = queue.removeFirst()
                            activeIntent = next
                            playbackActiveFlag.set(true)
                            next
                        }
                    } ?: break

                    var outcome = IntentOutcome.ABORTED
                    val child = launch(start = CoroutineStart.LAZY) {
                        outcome = executeIntent(intent)
                    }
                    val registered = synchronized(lock) {
                        val epochOk = epoch == intent.epoch
                        val permOk = intent !is SpeechIntent.PermissionAlert ||
                            permissionEpoch == intent.permissionEpoch
                        val previewOk = intent !is SpeechIntent.VoicePreview ||
                            previewEpoch == intent.previewEpoch
                        if (epochOk && permOk && previewOk && activeIntent === intent) {
                            activeIntentJob = child
                            true
                        } else {
                            false
                        }
                    }
                    if (!registered) {
                        child.cancel()
                    } else {
                        child.start()
                        child.join()
                    }

                    var shouldNotifyFinished = false
                    val waitersToComplete: List<CompletableDeferred<Unit>>
                    synchronized(lock) {
                        if (activeIntent === intent) {
                            activeIntent = null
                        }
                        if (activeIntentJob === child) {
                            activeIntentJob = null
                        }
                        if (drainRecheckRequested &&
                            epoch == intent.epoch &&
                            outcome == IntentOutcome.COMPLETED &&
                            (intent is SpeechIntent.DrainAutoReplies || intent is SpeechIntent.OperatorSpeech) &&
                            queue.none { it is SpeechIntent.OperatorSpeech } &&
                            currentState() == PttState.SPEAKING_TTS
                        ) {
                            drainRecheckRequested = false
                            val (sid, surl, ps) = if (intent is SpeechIntent.DrainAutoReplies) {
                                Triple(intent.serverId, intent.serverUrl, intent.pinnedSession)
                            } else {
                                val op = intent as SpeechIntent.OperatorSpeech
                                Triple(op.serverId, op.serverUrl, op.pinnedSession)
                            }
                            val carryWaiters = activeDrainWaiters.toMutableList()
                            activeDrainWaiters.clear()
                            queue.addFirst(
                                SpeechIntent.DrainAutoReplies(
                                    epoch = intent.epoch,
                                    serverId = sid,
                                    serverUrl = surl,
                                    pinnedSession = ps,
                                    waiters = carryWaiters,
                                ),
                            )
                            waitersToComplete = intentWaitersOf(intent)
                        } else {
                            drainRecheckRequested = false
                            waitersToComplete = buildList {
                                addAll(intentWaitersOf(intent))
                                addAll(activeDrainWaiters)
                            }
                            activeDrainWaiters.clear()
                            val stateMatches = stateMatchesIntent(intent.kind, currentState())
                            shouldNotifyFinished = intent.isTtsStateIntent &&
                                (outcome == IntentOutcome.COMPLETED || outcome == IntentOutcome.ABORTED) &&
                                epoch == intent.epoch &&
                                queue.isEmpty() &&
                                stateMatches
                            if (queue.isEmpty()) {
                                playbackActiveFlag.set(false)
                            }
                        }
                    }

                    waitersToComplete.forEach { it.complete(Unit) }

                    if (shouldNotifyFinished) {
                        val stillCurrent = synchronized(lock) {
                            epoch == intent.epoch &&
                                queue.isEmpty() &&
                                activeIntent == null &&
                                stateMatchesIntent(intent.kind, currentState())
                        }
                        if (stillCurrent) {
                            onTtsFinished()
                        }
                    }
                }
            }
        } finally {
            val leftoverWaiters: List<CompletableDeferred<Unit>>
            synchronized(lock) {
                if (workerJob === myWorkerJob) {
                    activeIntentJob = null
                    activeIntent = null
                    drainRecheckRequested = false
                    leftoverWaiters = collectAndClearAllWaitersLocked()
                    queue.clear()
                    playbackActiveFlag.set(false)
                    workerJob = null
                } else {
                    leftoverWaiters = emptyList()
                }
            }
            leftoverWaiters.forEach { it.complete(Unit) }
        }
    }

    private fun stateMatchesIntent(kind: ActiveSpeechKind, state: PttState): Boolean = when (kind) {
        ActiveSpeechKind.DRAFT_PREVIEW -> state == PttState.STAGED_DRAFT_SPEAKING
        ActiveSpeechKind.PERMISSION_ALERT,
        ActiveSpeechKind.VOICE_PREVIEW,
        -> false
        ActiveSpeechKind.DRAIN_AUTO_REPLIES,
        ActiveSpeechKind.OPERATOR_SPEECH,
        ActiveSpeechKind.MANUAL_READ,
        ActiveSpeechKind.EXPLICIT_ITEMS,
        ActiveSpeechKind.RESUME_BOOKMARK,
        -> state == PttState.SPEAKING_TTS
    }

    private suspend fun executeIntent(intent: SpeechIntent): IntentOutcome = when (intent) {
        is SpeechIntent.DrainAutoReplies -> {
            try {
                speakQueuedAutoItemsLoop(
                    myEpoch = intent.epoch,
                    serverUrl = intent.serverUrl,
                    pinnedSession = intent.pinnedSession,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                setSpeakingMessage(null)
                handleUnauthorizedIfNeeded(intent.serverId, t)
                onError(
                    t.message?.takeIf { it.isNotBlank() } ?: "TTS playback failed",
                    PttForegroundService.isUnauthorizedError(t),
                )
                IntentOutcome.ERROR
            }
        }

        is SpeechIntent.OperatorSpeech -> {
            try {
                if (!isEpochActive(intent.epoch) ||
                    currentState() != PttState.SPEAKING_TTS ||
                    !currentCoroutineContext().isActive
                ) {
                    return IntentOutcome.ABORTED
                }
                val result = speakTts(
                    TtsSpeakRequest(
                        serverUrl = intent.serverUrl,
                        text = intent.text,
                        role = VoiceRole.OPERATOR,
                        inputModeOverride = TtsInputMode.RAW,
                        kind = intent.speechKind,
                        notifySpokenSummary = false,
                    ),
                )
                if (result == TtsPlaybackResult.PAUSED) {
                    return IntentOutcome.PAUSED
                }
                if (result != TtsPlaybackResult.COMPLETED ||
                    !isEpochActive(intent.epoch) ||
                    currentState() != PttState.SPEAKING_TTS ||
                    !currentCoroutineContext().isActive
                ) {
                    return IntentOutcome.ABORTED
                }
                speakQueuedAutoItemsLoop(
                    myEpoch = intent.epoch,
                    serverUrl = intent.serverUrl,
                    pinnedSession = intent.pinnedSession,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                setSpeakingMessage(null)
                handleUnauthorizedIfNeeded(intent.serverId, t)
                onError(
                    t.message?.takeIf { it.isNotBlank() } ?: "TTS failed",
                    PttForegroundService.isUnauthorizedError(t),
                )
                IntentOutcome.ERROR
            }
        }

        is SpeechIntent.PermissionAlert -> {
            try {
                if (!isEpochActive(intent.epoch) ||
                    !isPermissionEpochActive(intent.permissionEpoch) ||
                    currentState() != PttState.PERMISSION_BLOCKED ||
                    !currentCoroutineContext().isActive
                ) {
                    return IntentOutcome.ABORTED
                }
                withStandalonePlaybackFocus {
                    if (!isEpochActive(intent.epoch) ||
                        !isPermissionEpochActive(intent.permissionEpoch) ||
                        currentState() != PttState.PERMISSION_BLOCKED ||
                        !currentCoroutineContext().isActive
                    ) {
                        return@withStandalonePlaybackFocus
                    }
                    speakTts(
                        TtsSpeakRequest(
                            serverUrl = intent.serverUrl,
                            text = PttForegroundService.formatPermissionAlertSpeech(intent.toolName),
                            role = VoiceRole.OPERATOR,
                            inputModeOverride = TtsInputMode.RAW,
                            kind = AgentTurnRunner.TTS_KIND_PERMISSION,
                            notifySpokenSummary = false,
                        ),
                    )
                }
                IntentOutcome.COMPLETED
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                IntentOutcome.ERROR
            }
        }

        is SpeechIntent.ManualRead -> executeManualRead(intent)

        is SpeechIntent.DraftPreview -> {
            try {
                if (!isEpochActive(intent.epoch) ||
                    currentState() != PttState.STAGED_DRAFT_SPEAKING ||
                    !currentCoroutineContext().isActive
                ) {
                    return IntentOutcome.ABORTED
                }
                val result = speakTts(
                    TtsSpeakRequest(
                        serverUrl = intent.serverUrl,
                        text = intent.draft.organizedText,
                        role = VoiceRole.OPERATOR,
                        inputModeOverride = TtsInputMode.RAW,
                        kind = AgentTurnRunner.TTS_KIND_DRAFT_PREVIEW,
                        notifySpokenSummary = false,
                    ),
                )
                if (result != TtsPlaybackResult.COMPLETED ||
                    !isEpochActive(intent.epoch) ||
                    currentState() != PttState.STAGED_DRAFT_SPEAKING ||
                    !currentCoroutineContext().isActive
                ) {
                    return IntentOutcome.ABORTED
                }
                voiceUxLogger.log(
                    category = VoiceUxLogger.CAT_TTS,
                    event = "completed",
                    sessionKey = intent.draft.sessionKey,
                    metrics = mapOf(
                        "kind" to AgentTurnRunner.TTS_KIND_DRAFT_PREVIEW,
                        "chars" to intent.draft.organizedText.length,
                    ),
                )
                IntentOutcome.COMPLETED
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val sid = intent.serverId ?: tokenStore.getActiveServer()?.id
                if (sid != null) {
                    handleUnauthorizedIfNeeded(sid, t)
                }
                if (isEpochActive(intent.epoch) &&
                    currentState() == PttState.STAGED_DRAFT_SPEAKING &&
                    currentCoroutineContext().isActive
                ) {
                    IntentOutcome.COMPLETED
                } else {
                    IntentOutcome.ABORTED
                }
            }
        }

        is SpeechIntent.ExplicitItems -> {
            try {
                speakExplicitItemsLoop(
                    myEpoch = intent.epoch,
                    serverUrl = intent.serverUrl,
                    pinnedSession = intent.pinnedSession,
                    initialItems = intent.items,
                    drainTrailingAutoItems = intent.drainTrailingAutoItems,
                    isManualRead = intent.isManualRead,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                setSpeakingMessage(null)
                handleUnauthorizedIfNeeded(intent.serverId, t)
                onError(
                    t.message?.takeIf { it.isNotBlank() } ?: "TTS playback failed",
                    PttForegroundService.isUnauthorizedError(t),
                )
                IntentOutcome.ERROR
            }
        }

        is SpeechIntent.ResumeBookmark -> executeResumeBookmark(intent)

        is SpeechIntent.VoicePreview -> executeVoicePreview(intent)
    }

    private suspend fun executeVoicePreview(intent: SpeechIntent.VoicePreview): IntentOutcome {
        val previewRunner = speakPreview ?: return IntentOutcome.COMPLETED
        return try {
            if (!isEpochActive(intent.epoch) ||
                !isPreviewEpochActive(intent.previewEpoch) ||
                currentState().isBusyWithTurn ||
                currentState() == PttState.PAUSED_TTS ||
                !currentCoroutineContext().isActive
            ) {
                return IntentOutcome.ABORTED
            }
            var executed = false
            withStandalonePlaybackFocus {
                if (!isEpochActive(intent.epoch) ||
                    !isPreviewEpochActive(intent.previewEpoch) ||
                    currentState().isBusyWithTurn ||
                    currentState() == PttState.PAUSED_TTS ||
                    !currentCoroutineContext().isActive
                ) {
                    return@withStandalonePlaybackFocus
                }
                executed = true
                previewRunner.invoke(intent.request)
            }
            if (!executed ||
                !isEpochActive(intent.epoch) ||
                !isPreviewEpochActive(intent.previewEpoch) ||
                !currentCoroutineContext().isActive
            ) {
                IntentOutcome.ABORTED
            } else {
                IntentOutcome.COMPLETED
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val sid = intent.serverId ?: tokenStore.getActiveServer()?.id
            if (sid != null) {
                handleUnauthorizedIfNeeded(sid, t)
            }
            if (isEpochActive(intent.epoch) &&
                isPreviewEpochActive(intent.previewEpoch) &&
                currentCoroutineContext().isActive
            ) {
                intent.onPreviewFailed?.invoke(t)
            }
            IntentOutcome.ERROR
        }
    }

    private suspend fun executeManualRead(intent: SpeechIntent.ManualRead): IntentOutcome {
        return try {
            if (!isEpochActive(intent.epoch) ||
                currentState() != PttState.SPEAKING_TTS ||
                !currentCoroutineContext().isActive
            ) {
                return IntentOutcome.ABORTED
            }
            val initialItems: List<AssistantResponseItem>
            if (onSyncForManualReadAloud != null) {
                val refreshError = try {
                    onSyncForManualReadAloud.invoke()
                    null
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    t
                }
                if (!isEpochActive(intent.epoch) ||
                    currentState() != PttState.SPEAKING_TTS ||
                    !currentCoroutineContext().isActive
                ) {
                    return IntentOutcome.ABORTED
                }
                if (refreshError != null) {
                    if (PttForegroundService.isUnauthorizedError(refreshError)) {
                        handleUnauthorizedIfNeeded(intent.serverId, refreshError)
                        onError(
                            refreshError.message?.takeIf { it.isNotBlank() } ?: "Session expired",
                            true,
                        )
                        return IntentOutcome.ERROR
                    }
                    if (!hasCachedResponses()) {
                        onError(
                            refreshError.message?.takeIf { it.isNotBlank() } ?: "Failed to read previous message",
                            false,
                        )
                        return IntentOutcome.ERROR
                    }
                }
                initialItems = itemsForManualReadAloud()
            } else {
                val refreshResult = runCatching {
                    sessionClient.fetchTurnsWindow(
                        serverUrl = intent.serverUrl,
                        sessionId = intent.pinnedSession.sessionId,
                        directory = intent.pinnedSession.directory,
                        maxPages = 2,
                        pageLimit = SessionClient.DEFAULT_PAGE_LIMIT,
                    )
                }
                if (!isEpochActive(intent.epoch) ||
                    currentState() != PttState.SPEAKING_TTS ||
                    !currentCoroutineContext().isActive
                ) {
                    return IntentOutcome.ABORTED
                }
                val refreshError = refreshResult.exceptionOrNull()
                if (refreshError != null) {
                    if (refreshError is CancellationException) throw refreshError
                    if (PttForegroundService.isUnauthorizedError(refreshError)) {
                        handleUnauthorizedIfNeeded(intent.serverId, refreshError)
                        onError(
                            refreshError.message?.takeIf { it.isNotBlank() } ?: "Session expired",
                            true,
                        )
                        return IntentOutcome.ERROR
                    }
                    val cached = currentLastReply()?.takeIf { it.isNotBlank() }
                    if (cached == null) {
                        onError(
                            refreshError.message?.takeIf { it.isNotBlank() } ?: "Failed to read previous message",
                            false,
                        )
                        return IntentOutcome.ERROR
                    }
                    initialItems = listOf(
                        AssistantResponseItem(
                            messageId = "cached_reply",
                            turnId = "cached_turn",
                            triggerKind = TurnTriggerKind.USER_PROMPT,
                            triggerLabel = null,
                            triggerText = null,
                            assistantText = cached,
                            createdAtMs = 0L,
                            isFinalStep = true,
                            isCompleted = true,
                        ),
                    )
                } else {
                    val window = refreshResult.getOrThrow()
                    initialItems = window.turns.lastOrNull { it.responses.isNotEmpty() }?.responses.orEmpty()
                }
            }

            if (!isEpochActive(intent.epoch) ||
                currentState() != PttState.SPEAKING_TTS ||
                !currentCoroutineContext().isActive
            ) {
                return IntentOutcome.ABORTED
            }

            if (initialItems.isEmpty()) {
                updateStatusText("No previous assistant reply in this session")
                return if (isEpochActive(intent.epoch) &&
                    currentState() == PttState.SPEAKING_TTS &&
                    currentCoroutineContext().isActive
                ) {
                    IntentOutcome.COMPLETED
                } else {
                    IntentOutcome.ABORTED
                }
            }

            speakExplicitItemsLoop(
                myEpoch = intent.epoch,
                serverUrl = intent.serverUrl,
                pinnedSession = intent.pinnedSession,
                initialItems = initialItems,
                drainTrailingAutoItems = intent.drainTrailingAutoItems,
                isManualRead = true,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            setSpeakingMessage(null)
            handleUnauthorizedIfNeeded(intent.serverId, t)
            onError(
                t.message?.takeIf { it.isNotBlank() } ?: "Failed to read previous message",
                PttForegroundService.isUnauthorizedError(t),
            )
            IntentOutcome.ERROR
        }
    }

    private suspend fun speakQueuedAutoItemsLoop(
        myEpoch: Long,
        serverUrl: String,
        pinnedSession: PinnedSession,
    ): IntentOutcome {
        val sessionLabel = PttForegroundService.formatSpeechSessionLabel(pinnedSession)
        val attemptedIds = HashSet<String>()
        while (currentCoroutineContext().isActive &&
            isEpochActive(myEpoch) &&
            currentState() == PttState.SPEAKING_TTS
        ) {
            val nextItem = nextAutoSpeakItem()
            if (nextItem == null) {
                val recheck = synchronized(lock) {
                    if (drainRecheckRequested && epoch == myEpoch) {
                        drainRecheckRequested = false
                        true
                    } else {
                        false
                    }
                }
                if (recheck) continue
                break
            }
            if (!attemptedIds.add(nextItem.messageId)) break
            if (nextItem.assistantText.isBlank()) {
                markItemHeard(nextItem)
                continue
            }
            synchronized(lock) {
                activeCurrentMessageId = nextItem.messageId
                activeRemainingExplicitItems = emptyList()
                activeDrainTrailing = true
                activeIsManualRead = false
            }
            setSpeakingMessage(nextItem.messageId)
            val result = speakTts(
                TtsSpeakRequest(
                    serverUrl = serverUrl,
                    text = nextItem.assistantText,
                    role = VoiceRole.AGENT,
                    sessionLabel = sessionLabel,
                    kind = AgentTurnRunner.TTS_KIND_REPLY,
                    notifySpokenSummary = true,
                    messageId = nextItem.messageId,
                    onAudibleStart = onSpeechAudibleStart,
                ),
            )
            if (result == TtsPlaybackResult.PAUSED) {
                return IntentOutcome.PAUSED
            }
            if (result != TtsPlaybackResult.COMPLETED ||
                !isEpochActive(myEpoch) ||
                currentState() != PttState.SPEAKING_TTS ||
                !currentCoroutineContext().isActive
            ) {
                setSpeakingMessage(null)
                return IntentOutcome.ABORTED
            }
            synchronized(lock) {
                if (activeCurrentMessageId == nextItem.messageId) {
                    activeCurrentMessageId = null
                }
            }
            markItemHeard(nextItem)
            setSpeakingMessage(null)
            val yieldToQueuedIntent = synchronized(lock) {
                epoch == myEpoch && queue.any { it !is SpeechIntent.DrainAutoReplies }
            }
            if (yieldToQueuedIntent) {
                break
            }
        }
        setSpeakingMessage(null)
        return if (isEpochActive(myEpoch) &&
            currentState() == PttState.SPEAKING_TTS &&
            currentCoroutineContext().isActive
        ) {
            IntentOutcome.COMPLETED
        } else {
            IntentOutcome.ABORTED
        }
    }

    private suspend fun speakExplicitItemsLoop(
        myEpoch: Long,
        serverUrl: String,
        pinnedSession: PinnedSession,
        initialItems: List<AssistantResponseItem>,
        drainTrailingAutoItems: Boolean,
        isManualRead: Boolean,
    ): IntentOutcome {
        val sessionLabel = PttForegroundService.formatSpeechSessionLabel(pinnedSession)
        val attemptedIds = HashSet<String>()

        for ((index, item) in initialItems.withIndex()) {
            if (!isEpochActive(myEpoch) ||
                currentState() != PttState.SPEAKING_TTS ||
                !currentCoroutineContext().isActive
            ) {
                setSpeakingMessage(null)
                return IntentOutcome.ABORTED
            }
            if (!attemptedIds.add(item.messageId)) continue
            if (item.assistantText.isBlank()) {
                markItemHeard(item)
                continue
            }
            synchronized(lock) {
                activeCurrentMessageId = item.messageId
                activeRemainingExplicitItems = initialItems.drop(index + 1)
                activeDrainTrailing = drainTrailingAutoItems
                activeIsManualRead = isManualRead
            }
            setSpeakingMessage(item.messageId)
            if (standaloneFallbackMode) {
                if (currentLastReply() != item.assistantText) {
                    updateLastSpokenSummary(null)
                }
                updateLastReply(item.assistantText)
                syncActiveBubble(null)
            }
            val result = speakTts(
                TtsSpeakRequest(
                    serverUrl = serverUrl,
                    text = item.assistantText,
                    role = VoiceRole.AGENT,
                    sessionLabel = sessionLabel,
                    kind = AgentTurnRunner.TTS_KIND_REPLY,
                    notifySpokenSummary = true,
                    isManualRead = isManualRead,
                    messageId = item.messageId,
                    onAudibleStart = onSpeechAudibleStart,
                ),
            )
            if (result == TtsPlaybackResult.PAUSED) {
                return IntentOutcome.PAUSED
            }
            if (result != TtsPlaybackResult.COMPLETED ||
                !isEpochActive(myEpoch) ||
                currentState() != PttState.SPEAKING_TTS ||
                !currentCoroutineContext().isActive
            ) {
                setSpeakingMessage(null)
                return IntentOutcome.ABORTED
            }
            synchronized(lock) {
                if (activeCurrentMessageId == item.messageId) {
                    activeCurrentMessageId = null
                    activeRemainingExplicitItems = emptyList()
                }
            }
            markItemHeard(item)
            setSpeakingMessage(null)
        }

        if (drainTrailingAutoItems) {
            while (currentCoroutineContext().isActive &&
                isEpochActive(myEpoch) &&
                currentState() == PttState.SPEAKING_TTS
            ) {
                val trailing = (if (isManualRead) nextUnreadItem() else nextAutoSpeakItem()) ?: break
                if (!attemptedIds.add(trailing.messageId)) break
                if (trailing.assistantText.isBlank()) {
                    markItemHeard(trailing)
                    continue
                }
                synchronized(lock) {
                    activeCurrentMessageId = trailing.messageId
                    activeRemainingExplicitItems = emptyList()
                    activeDrainTrailing = true
                    activeIsManualRead = isManualRead
                }
                setSpeakingMessage(trailing.messageId)
                val result = speakTts(
                    TtsSpeakRequest(
                        serverUrl = serverUrl,
                        text = trailing.assistantText,
                        role = VoiceRole.AGENT,
                        sessionLabel = sessionLabel,
                        kind = AgentTurnRunner.TTS_KIND_REPLY,
                        notifySpokenSummary = true,
                        messageId = trailing.messageId,
                        onAudibleStart = onSpeechAudibleStart,
                    ),
                )
                if (result == TtsPlaybackResult.PAUSED) {
                    return IntentOutcome.PAUSED
                }
                if (result != TtsPlaybackResult.COMPLETED ||
                    !isEpochActive(myEpoch) ||
                    currentState() != PttState.SPEAKING_TTS ||
                    !currentCoroutineContext().isActive
                ) {
                    setSpeakingMessage(null)
                    return IntentOutcome.ABORTED
                }
                synchronized(lock) {
                    if (activeCurrentMessageId == trailing.messageId) {
                        activeCurrentMessageId = null
                    }
                }
                markItemHeard(trailing)
                setSpeakingMessage(null)
            }
        }

        setSpeakingMessage(null)
        return if (isEpochActive(myEpoch) &&
            currentState() == PttState.SPEAKING_TTS &&
            currentCoroutineContext().isActive
        ) {
            IntentOutcome.COMPLETED
        } else {
            IntentOutcome.ABORTED
        }
    }

    private suspend fun executeResumeBookmark(intent: SpeechIntent.ResumeBookmark): IntentOutcome {
        val resumeRunner = resumeTtsBookmark ?: return IntentOutcome.ABORTED
        return try {
            if (!isEpochActive(intent.epoch) ||
                currentState() != PttState.SPEAKING_TTS ||
                !currentCoroutineContext().isActive
            ) {
                return IntentOutcome.ABORTED
            }
            synchronized(lock) {
                activeCurrentMessageId = intent.bookmark.messageId
                activeRemainingExplicitItems = intent.remainingExplicitItems
                activeDrainTrailing = intent.drainTrailingAutoItems
                activeIsManualRead = intent.isManualRead
            }
            setSpeakingMessage(intent.bookmark.messageId)
            val result = resumeRunner(intent.bookmark)
            if (result == TtsPlaybackResult.PAUSED) {
                return IntentOutcome.PAUSED
            }
            if (result != TtsPlaybackResult.COMPLETED ||
                !isEpochActive(intent.epoch) ||
                currentState() != PttState.SPEAKING_TTS ||
                !currentCoroutineContext().isActive
            ) {
                setSpeakingMessage(null)
                return IntentOutcome.ABORTED
            }
            intent.bookmark.messageId?.let { id ->
                findResponseById(id)?.let(markItemHeard)
            }
            synchronized(lock) {
                activeCurrentMessageId = null
                activeRemainingExplicitItems = emptyList()
            }
            setSpeakingMessage(null)
            if (intent.remainingExplicitItems.isNotEmpty()) {
                speakExplicitItemsLoop(
                    myEpoch = intent.epoch,
                    serverUrl = intent.serverUrl,
                    pinnedSession = intent.pinnedSession,
                    initialItems = intent.remainingExplicitItems,
                    drainTrailingAutoItems = intent.drainTrailingAutoItems,
                    isManualRead = intent.isManualRead,
                )
            } else if (intent.drainTrailingAutoItems && !intent.isManualRead) {
                speakQueuedAutoItemsLoop(
                    myEpoch = intent.epoch,
                    serverUrl = intent.serverUrl,
                    pinnedSession = intent.pinnedSession,
                )
            } else if (intent.drainTrailingAutoItems) {
                speakExplicitItemsLoop(
                    myEpoch = intent.epoch,
                    serverUrl = intent.serverUrl,
                    pinnedSession = intent.pinnedSession,
                    initialItems = emptyList(),
                    drainTrailingAutoItems = true,
                    isManualRead = true,
                )
            } else {
                IntentOutcome.COMPLETED
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            setSpeakingMessage(null)
            handleUnauthorizedIfNeeded(intent.serverId, t)
            onError(
                t.message?.takeIf { it.isNotBlank() } ?: "TTS resume failed",
                PttForegroundService.isUnauthorizedError(t),
            )
            IntentOutcome.ERROR
        }
    }

    private fun isEpochActive(expectedEpoch: Long): Boolean =
        synchronized(lock) { epoch == expectedEpoch }

    private fun isPermissionEpochActive(expectedPermEpoch: Long): Boolean =
        synchronized(lock) { permissionEpoch == expectedPermEpoch }

    private fun isPreviewEpochActive(expectedPreviewEpoch: Long): Boolean =
        synchronized(lock) { previewEpoch == expectedPreviewEpoch }

    private fun handleUnauthorizedIfNeeded(serverId: String, t: Throwable) {
        if (PttForegroundService.isUnauthorizedError(t)) {
            tokenStore.clearAuth(serverId)
        }
    }

    private fun intentWaitersOf(intent: SpeechIntent): List<CompletableDeferred<Unit>> = when (intent) {
        is SpeechIntent.DrainAutoReplies -> intent.waiters
        is SpeechIntent.OperatorSpeech -> intent.waiters
        is SpeechIntent.ExplicitItems -> intent.waiters
        is SpeechIntent.PermissionAlert,
        is SpeechIntent.ManualRead,
        is SpeechIntent.DraftPreview,
        is SpeechIntent.ResumeBookmark,
        is SpeechIntent.VoicePreview,
        -> emptyList()
    }

    private fun collectAndClearAllWaitersLocked(): List<CompletableDeferred<Unit>> = buildList {
        activeIntent?.let { addAll(intentWaitersOf(it)) }
        for (queued in queue) {
            addAll(intentWaitersOf(queued))
        }
        addAll(activeDrainWaiters)
        activeDrainWaiters.clear()
    }
}
