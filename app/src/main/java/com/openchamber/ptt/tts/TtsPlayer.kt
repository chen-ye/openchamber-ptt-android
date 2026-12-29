package com.openchamber.ptt.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import com.openchamber.ptt.audio.AudioCodecDecoder
import com.openchamber.ptt.audio.AudioOutputCoordinator
import com.openchamber.ptt.audio.AudioPreroll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class TtsPlaybackResult {
    COMPLETED,
    PAUSED,
    ABORTED,
}

data class TtsPlaybackProgress(
    val messageId: String?,
    val spokenText: String,
    val engine: TtsEngine,
    val voiceId: String?,
    val positionMs: Long,
    val durationMs: Long,
    val isBuffering: Boolean,
    val isExactDuration: Boolean,
    val isSeekable: Boolean,
)

data class TtsResumeBookmark(
    val serverUrl: String,
    val messageId: String?,
    val rawText: String,
    val spokenText: String,
    val role: VoiceRole,
    val sessionLabel: String?,
    val inputMode: TtsInputMode,
    val kind: String,
    val notifySpokenSummary: Boolean,
    val isManualRead: Boolean,
    val engine: TtsEngine,
    val voiceId: String?,
    val kokoroSpeakerId: Int?,
    val positionMs: Long,
    val durationMs: Long,
    val cachedWav: WavAudio? = null,
    val chunkIndex: Int = 0,
    val totalChunks: Int = 1,
    val cumulativeAudibleMs: Long = 0L,
) {
    val isSeekable: Boolean
        get() = cachedWav != null || totalChunks > 1
}

internal interface PcmTrackPlayer {
    suspend fun play(wav: WavAudio, useCommunicationUsage: Boolean = false)

    suspend fun playFromOffset(
        wav: WavAudio,
        prerollFrames: Int = 0,
        startSpeechFrame: Int = 0,
        useCommunicationUsage: Boolean = false,
        onProgress: ((positionMs: Long, durationMs: Long) -> Unit)? = null,
    ) {
        play(wav, useCommunicationUsage)
    }

    fun capturedSpeechFrame(): Int? = null

    fun stopNow()
}

data class SystemTtsVoiceSummary(
    val name: String,
    val label: String,
    val localeTag: String,
    val isNetworkRequired: Boolean,
)

internal interface SystemTtsSpeaker {
    val availableVoices: List<String>
        get() = emptyList()
    suspend fun warmAvailableVoices(): List<String> = availableVoices
    suspend fun synthesizeToWav(
        text: String,
        preferredVoiceName: String? = null,
    ): WavAudio? = null
    suspend fun speak(
        text: String,
        preferredVoiceName: String? = null,
        useCommunicationUsage: Boolean = false,
    )
    suspend fun speak(
        text: String,
        preferredVoiceName: String? = null,
        useCommunicationUsage: Boolean = false,
        onPlaybackStarted: (() -> Unit)?,
    ) {
        onPlaybackStarted?.invoke()
        speak(text, preferredVoiceName, useCommunicationUsage)
    }
    suspend fun speakFromChunk(
        text: String,
        preferredVoiceName: String? = null,
        useCommunicationUsage: Boolean = false,
        startChunkIndex: Int = 0,
        onPlaybackStarted: (() -> Unit)? = null,
        onChunkStarted: ((chunkIndex: Int, totalChunks: Int) -> Unit)? = null,
    ) {
        speak(text, preferredVoiceName, useCommunicationUsage, onPlaybackStarted)
    }
    fun stop()
    fun shutdown()
}

data class TtsSpeakStats(
    val inputMode: TtsInputMode,
    val prepareMs: Long,
    val rawChars: Int,
    val spokenChars: Int,
    val engine: TtsEngine,
    val role: VoiceRole = VoiceRole.AGENT,
    val voiceId: String? = null,
    val kind: String = "reply",
    val prerollMs: Int = 0,
    val textCacheHit: Boolean = false,
    val audioCacheHit: Boolean = false,
)

/**
 * Serialized multi-engine speech player for cloud (`GEMINI_BRIDGE`, `LOCAL_KOKORO`, `OPENAI_CLOUD`)
 * and on-device (`MLKIT_GENAI`, `ANDROID_SYSTEM`) TTS output, supporting exact-frame pause/resume,
 * millisecond seeking, and progress reporting for `MediaStyle` playback controls.
 *
 * - Serializes concurrent callers fairly on [playbackMutex] with an isolated inner child [Job] and
 *   monotonic [abortEpoch] so [stop] returns [TtsPlaybackResult.ABORTED] and [pause] returns
 *   [TtsPlaybackResult.PAUSED] without cancelling caller parent coroutines.
 * - Coordinates cue draining, cold-A2DP TPDF dither pre-roll, and slow-synthesis latency bridges
 *   (450 ms delay + 200 ms comfort-dither keep-alive chunks capped at 12 s) via
 *   [AudioOutputCoordinator].
 * - Retains decoded PCM [WavAudio] and frame offsets in [TtsResumeBookmark] so interruptions and
 *   ±15 s / scrub seeks resume with zero re-synthesis.
 */
class TtsPlayer internal constructor(
    private val ttsClient: TtsClient,
    private val pcmPlayerFactory: () -> PcmTrackPlayer,
    internal val systemTtsSpeaker: SystemTtsSpeaker,
    internal val mlKitTtsSpeaker: SystemTtsSpeaker? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val useCommunicationUsage: () -> Boolean = { false },
    private val pipelineProvider: () -> List<TtsEngineOption> = { VoicePipelineDefaults.defaultTtsPipeline },
    private val roleProfilesProvider: () -> RoleVoiceProfileMap = { RoleVoiceProfileMap() },
    private val availableGeminiVoicesProvider: () -> List<String> = { emptyList() },
    private val availableMlKitVoicesProvider: () -> List<String> = {
        mlKitTtsSpeaker?.availableVoices.orEmpty()
    },
    private val availableSystemVoicesProvider: () -> List<String> = {
        systemTtsSpeaker.availableVoices
    },
    private val inputModeProvider: () -> TtsInputMode = { TtsInputMode.SUMMARIZED },
    private val detailLevelProvider: () -> SpokenDetailLevel = { SpokenDetailLevel.BALANCED },
    private val encodedAudioDecoder: (ByteArray, String?) -> WavAudio = { bytes, contentType ->
        AudioCodecDecoder.decodeEncodedBytes(bytes, contentType).toWavAudio()
    },
    private val audioOutputCoordinator: AudioOutputCoordinator? = null,
    private val onStatusEvent: (String) -> Unit = {},
    private val onSpokenTextSynthesized: ((String) -> Unit)? = null,
    private val onSpeakStats: ((TtsSpeakStats) -> Unit)? = null,
    private val onLatencyBridgeNeeded: ((kind: String) -> Unit)? = null,
    private val latencyBridgeDelayMs: Long = DEFAULT_LATENCY_BRIDGE_DELAY_MS,
    private val keepAliveSinkPlayer: (suspend (WavAudio, Boolean) -> Unit)? = null,
    private val onSpokenTextSynthesizedForMessage: ((String?, String) -> Unit)? = null,
    private val onPlaybackProgress: ((TtsPlaybackProgress) -> Unit)? = null,
) {
    constructor(
        context: Context,
        ttsClient: TtsClient,
        useCommunicationUsage: () -> Boolean = { false },
        pipelineProvider: () -> List<TtsEngineOption> = { VoicePipelineDefaults.defaultTtsPipeline },
        roleProfilesProvider: () -> RoleVoiceProfileMap = { RoleVoiceProfileMap() },
        availableGeminiVoicesProvider: () -> List<String> = { emptyList() },
        inputModeProvider: () -> TtsInputMode = { TtsInputMode.SUMMARIZED },
        detailLevelProvider: () -> SpokenDetailLevel = { SpokenDetailLevel.BALANCED },
        audioOutputCoordinator: AudioOutputCoordinator? = null,
        onStatusEvent: (String) -> Unit = {},
        onSpokenTextSynthesized: ((String) -> Unit)? = null,
        onSpeakStats: ((TtsSpeakStats) -> Unit)? = null,
        onLatencyBridgeNeeded: ((kind: String) -> Unit)? = null,
        latencyBridgeDelayMs: Long = DEFAULT_LATENCY_BRIDGE_DELAY_MS,
        onSpokenTextSynthesizedForMessage: ((String?, String) -> Unit)? = null,
        onPlaybackProgress: ((TtsPlaybackProgress) -> Unit)? = null,
    ) : this(
        ttsClient = ttsClient,
        pcmPlayerFactory = { AndroidAudioTrackPlayer() },
        systemTtsSpeaker = AndroidTextToSpeechSpeaker(
            appContext = context.applicationContext,
        ),
        mlKitTtsSpeaker = MlKitTtsSpeaker(),
        ioDispatcher = Dispatchers.IO,
        useCommunicationUsage = useCommunicationUsage,
        pipelineProvider = pipelineProvider,
        roleProfilesProvider = roleProfilesProvider,
        availableGeminiVoicesProvider = availableGeminiVoicesProvider,
        inputModeProvider = inputModeProvider,
        detailLevelProvider = detailLevelProvider,
        audioOutputCoordinator = audioOutputCoordinator,
        onStatusEvent = onStatusEvent,
        onSpokenTextSynthesized = onSpokenTextSynthesized,
        onSpeakStats = onSpeakStats,
        onLatencyBridgeNeeded = onLatencyBridgeNeeded,
        latencyBridgeDelayMs = latencyBridgeDelayMs,
        keepAliveSinkPlayer = null,
        onSpokenTextSynthesizedForMessage = onSpokenTextSynthesizedForMessage,
        onPlaybackProgress = onPlaybackProgress,
    )

    private data class EngineAttemptResult(
        val voiceId: String?,
        val prerollMs: Int,
        val audioCacheHit: Boolean,
    )

    private data class ActiveSessionTracker(
        val generation: Long,
        val serverUrl: String,
        val messageId: String?,
        val rawText: String,
        val role: VoiceRole,
        val sessionLabel: String?,
        val inputMode: TtsInputMode,
        val kind: String,
        val notifySpokenSummary: Boolean,
        val isManualRead: Boolean,
        val bookmarkable: Boolean,
        var spokenText: String,
        var engine: TtsEngine,
        var voiceId: String?,
        var kokoroSpeakerId: Int?,
        var cachedWav: WavAudio? = null,
        var durationMs: Long = 0L,
        var lastPositionMs: Long = 0L,
        var chunkIndex: Int = 0,
        var totalChunks: Int = 1,
        var sliceStartPosMs: Long = 0L,
        var priorAudibleMs: Long = 0L,
    ) {
        fun currentCumulativeAudibleMs(currentPosMs: Long): Long {
            val slicePlayed = (currentPosMs - sliceStartPosMs).coerceAtLeast(0L)
            return (priorAudibleMs + slicePlayed).coerceAtLeast(0L)
        }

        fun toBookmark(
            capturedPositionMs: Long,
            capturedChunkIndex: Int,
        ): TtsResumeBookmark = TtsResumeBookmark(
            serverUrl = serverUrl,
            messageId = messageId,
            rawText = rawText,
            spokenText = spokenText,
            role = role,
            sessionLabel = sessionLabel,
            inputMode = inputMode,
            kind = kind,
            notifySpokenSummary = notifySpokenSummary,
            isManualRead = isManualRead,
            engine = engine,
            voiceId = voiceId,
            kokoroSpeakerId = kokoroSpeakerId,
            positionMs = capturedPositionMs.coerceIn(0L, durationMs.coerceAtLeast(0L)),
            durationMs = durationMs.coerceAtLeast(1L),
            cachedWav = cachedWav,
            chunkIndex = capturedChunkIndex.coerceIn(0, (totalChunks - 1).coerceAtLeast(0)),
            totalChunks = totalChunks.coerceAtLeast(1),
            cumulativeAudibleMs = currentCumulativeAudibleMs(capturedPositionMs),
        )
    }

    private val lock = Any()
    private val playbackMutex = Mutex()
    private val abortEpoch = AtomicLong(0L)
    private val busyFlag = AtomicBoolean(false)
    private val audibleOutputFlag = AtomicBoolean(false)
    private var activeInnerJob: Job? = null
    private var activeTrackPlayer: PcmTrackPlayer? = null
    private var activeKeepAlivePlayer: PcmTrackPlayer? = null
    private var playbackGeneration: Long = 0L
    private var pausedGeneration: Long = 0L
    private var activeSession: ActiveSessionTracker? = null
    private var lastBookmark: TtsResumeBookmark? = null
    private var released: Boolean = false

    val isSpeaking: Boolean
        get() = busyFlag.get()

    val isAudibleOutputActive: Boolean
        get() = audibleOutputFlag.get()

    fun currentBookmark(): TtsResumeBookmark? = synchronized(lock) { lastBookmark }

    fun hasSeekableActiveSession(): Boolean = synchronized(lock) {
        val s = activeSession
        s != null && s.bookmarkable && (s.cachedWav != null || s.totalChunks > 1)
    }

    fun clearBookmark() {
        synchronized(lock) {
            lastBookmark = null
        }
    }

    fun currentAudiblePositionMs(): Long {
        val trackAndSession = synchronized(lock) {
            activeTrackPlayer to activeSession
        }
        val (track, session) = trackAndSession
        if (session != null) {
            val wav = session.cachedWav
            val frame = track?.capturedSpeechFrame()
            if (wav != null && frame != null) {
                return wav.positionMsForFrame(frame)
            }
            return session.lastPositionMs
        }
        return synchronized(lock) { lastBookmark?.positionMs ?: 0L }
    }

    fun currentAudibleElapsedMsOrNull(): Long? {
        val trackAndSession = synchronized(lock) {
            activeTrackPlayer to activeSession
        }
        val (track, session) = trackAndSession
        if (session != null) {
            val wav = session.cachedWav ?: return null
            val frame = track?.capturedSpeechFrame()
            val posMs = if (frame != null) wav.positionMsForFrame(frame) else session.lastPositionMs
            return session.currentCumulativeAudibleMs(posMs)
        }
        return synchronized(lock) {
            val b = lastBookmark ?: return@synchronized null
            if (b.cachedWav == null) null else b.cumulativeAudibleMs
        }
    }

    fun updatePausedBookmarkSeek(targetPositionMs: Long): TtsResumeBookmark? {
        val updated = synchronized(lock) {
            val cur = lastBookmark ?: return null
            if (!cur.isSeekable) return cur
            val dur = cur.durationMs.coerceAtLeast(1L)
            val maxSeek = (dur - SEEK_END_GUARD_MS).coerceAtLeast(0L)
            val clamped = targetPositionMs.coerceIn(0L, maxSeek)
            val nextChunk = if (cur.cachedWav == null && cur.totalChunks > 1 && dur > 0L) {
                ((clamped * cur.totalChunks) / dur).toInt().coerceIn(0, cur.totalChunks - 1)
            } else {
                cur.chunkIndex
            }
            cur.copy(positionMs = clamped, chunkIndex = nextChunk).also {
                lastBookmark = it
            }
        }
        onPlaybackProgress?.invoke(
            TtsPlaybackProgress(
                messageId = updated.messageId,
                spokenText = updated.spokenText,
                engine = updated.engine,
                voiceId = updated.voiceId,
                positionMs = updated.positionMs,
                durationMs = updated.durationMs,
                isBuffering = false,
                isExactDuration = updated.cachedWav != null,
                isSeekable = updated.isSeekable,
            ),
        )
        return updated
    }

    fun pause(): TtsResumeBookmark? {
        val innerToCancel: Job?
        val trackToStop: PcmTrackPlayer?
        val keepAliveToStop: PcmTrackPlayer?
        val sessionSnapshot: ActiveSessionTracker?
        synchronized(lock) {
            val curActive = activeSession
            if (curActive == null || !busyFlag.get()) {
                return lastBookmark
            }
            pausedGeneration = curActive.generation
            abortEpoch.incrementAndGet()
            playbackGeneration += 1L
            busyFlag.set(false)
            audibleOutputFlag.set(false)
            innerToCancel = activeInnerJob
            activeInnerJob = null
            trackToStop = activeTrackPlayer
            activeTrackPlayer = null
            keepAliveToStop = activeKeepAlivePlayer
            activeKeepAlivePlayer = null
            sessionSnapshot = curActive
            activeSession = null
        }

        runCatching { keepAliveToStop?.stopNow() }
        runCatching { trackToStop?.stopNow() }
        runCatching { mlKitTtsSpeaker?.stop() }
        runCatching { systemTtsSpeaker.stop() }
        innerToCancel?.cancel(CancellationException("TTS paused"))

        val bookmark = if (sessionSnapshot != null && sessionSnapshot.bookmarkable) {
            val capturedPos = resolveCapturedPositionMs(sessionSnapshot, trackToStop)
            val capturedBookmark = sessionSnapshot.toBookmark(
                capturedPositionMs = capturedPos,
                capturedChunkIndex = sessionSnapshot.chunkIndex,
            )
            synchronized(lock) {
                lastBookmark = capturedBookmark
            }
            onPlaybackProgress?.invoke(
                TtsPlaybackProgress(
                    messageId = capturedBookmark.messageId,
                    spokenText = capturedBookmark.spokenText,
                    engine = capturedBookmark.engine,
                    voiceId = capturedBookmark.voiceId,
                    positionMs = capturedBookmark.positionMs,
                    durationMs = capturedBookmark.durationMs,
                    isBuffering = false,
                    isExactDuration = capturedBookmark.cachedWav != null,
                    isSeekable = capturedBookmark.isSeekable,
                ),
            )
            capturedBookmark
        } else {
            null
        }
        return bookmark
    }

    suspend fun speak(
        serverUrl: String,
        text: String,
        role: VoiceRole = VoiceRole.AGENT,
        sessionLabel: String? = null,
        inputModeOverride: TtsInputMode? = null,
        kind: String = "reply",
        notifySpokenSummary: Boolean = true,
        isManualRead: Boolean = false,
        messageId: String? = null,
        onAudibleStart: ((messageId: String?, estimatedDurationMs: Long?) -> Unit)? = null,
        onAudibleReset: ((messageId: String?) -> Unit)? = null,
    ) {
        speakWithResult(
            serverUrl = serverUrl,
            text = text,
            role = role,
            sessionLabel = sessionLabel,
            inputModeOverride = inputModeOverride,
            kind = kind,
            notifySpokenSummary = notifySpokenSummary,
            isManualRead = isManualRead,
            messageId = messageId,
            onAudibleStart = onAudibleStart,
            onAudibleReset = onAudibleReset,
        )
    }

    suspend fun speakWithResult(
        serverUrl: String,
        text: String,
        role: VoiceRole = VoiceRole.AGENT,
        sessionLabel: String? = null,
        inputModeOverride: TtsInputMode? = null,
        kind: String = "reply",
        notifySpokenSummary: Boolean = true,
        isManualRead: Boolean = false,
        messageId: String? = null,
        onAudibleStart: ((messageId: String?, estimatedDurationMs: Long?) -> Unit)? = null,
        onAudibleReset: ((messageId: String?) -> Unit)? = null,
    ): TtsPlaybackResult {
        val rawTrimmed = text.trim()
        if (rawTrimmed.isEmpty()) return TtsPlaybackResult.COMPLETED

        val bookmarkable = isBookmarkableKind(kind, role)
        if (bookmarkable) {
            clearBookmark()
        }

        return runSerializedPlaybackSession(
            onPaused = { TtsPlaybackResult.PAUSED },
            onAborted = { TtsPlaybackResult.ABORTED },
        ) { myGeneration ->
            var bridgeJob: Job? = null
            try {
                val effectiveMode = inputModeOverride ?: inputModeProvider()
                val profiles = roleProfilesProvider()
                val enabledPipeline = VoiceRoleResolver.resolvePipelineForRole(
                    basePipeline = pipelineProvider(),
                    roleAssignment = profiles[role],
                )
                if (enabledPipeline.isEmpty()) {
                    throw TtsException(message = "All TTS engines are disabled in Settings")
                }

                val initialEngine = enabledPipeline.first().engine
                val tracker = ActiveSessionTracker(
                    generation = myGeneration,
                    serverUrl = serverUrl,
                    messageId = messageId,
                    rawText = rawTrimmed,
                    role = role,
                    sessionLabel = sessionLabel,
                    inputMode = effectiveMode,
                    kind = kind,
                    notifySpokenSummary = notifySpokenSummary,
                    isManualRead = isManualRead,
                    bookmarkable = bookmarkable,
                    spokenText = rawTrimmed,
                    engine = initialEngine,
                    voiceId = null,
                    kokoroSpeakerId = profiles[role].kokoroSpeakerId,
                )
                synchronized(lock) {
                    if (playbackGeneration == myGeneration) {
                        activeSession = tracker
                    }
                }
                if (bookmarkable) {
                    onPlaybackProgress?.invoke(
                        TtsPlaybackProgress(
                            messageId = messageId,
                            spokenText = rawTrimmed,
                            engine = initialEngine,
                            voiceId = null,
                            positionMs = 0L,
                            durationMs = (rawTrimmed.length * 65L).coerceAtLeast(600L),
                            isBuffering = true,
                            isExactDuration = false,
                            isSeekable = false,
                        ),
                    )
                }

                val bridgeEligible = kind == KIND_REPLY || kind == BRIDGE_KIND_MANUAL_REPLY || isManualRead
                val bridgeKind = if (isManualRead || kind == BRIDGE_KIND_MANUAL_REPLY) {
                    BRIDGE_KIND_MANUAL_REPLY
                } else {
                    KIND_REPLY
                }
                if (bridgeEligible && (onLatencyBridgeNeeded != null || !useCommunicationUsage())) {
                    bridgeJob = launch(ioDispatcher) {
                        delay(latencyBridgeDelayMs)
                        ensureGenerationActive(myGeneration)
                        onLatencyBridgeNeeded?.invoke(bridgeKind)
                        val useCommForBridge = useCommunicationUsage()
                        audioOutputCoordinator?.awaitCueDrainAndResolvePrerollMs(
                            useCommunicationUsage = useCommForBridge,
                        )
                        if (!useCommForBridge && isActive) {
                            val chunkWav = AudioPreroll.createDitheredSilenceWav(
                                durationMs = KEEP_ALIVE_CHUNK_MS.toInt(),
                                sampleRate = ON_DEVICE_PREROLL_SAMPLE_RATE_HZ,
                                channels = 1,
                                ditherPeakLsb = COMFORT_DITHER_PEAK_LSB,
                            )
                            var keepAliveElapsedMs = 0L
                            while (isActive && keepAliveElapsedMs < MAX_KEEP_ALIVE_MS) {
                                ensureGenerationActive(myGeneration)
                                if (useCommunicationUsage()) break
                                val t0 = System.nanoTime()
                                playKeepAliveChunk(chunkWav, myGeneration)
                                val wallMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                                audioOutputCoordinator?.onSpeechPlaybackFinished()
                                val remainingVirtualMs = (KEEP_ALIVE_CHUNK_MS - wallMs).coerceAtLeast(0L)
                                if (remainingVirtualMs > 0L) {
                                    delay(remainingVirtualMs)
                                }
                                keepAliveElapsedMs += maxOf(wallMs, KEEP_ALIVE_CHUNK_MS)
                            }
                        }
                    }
                }

                val prepareStartMs = System.currentTimeMillis()
                val preparedText = ttsClient.prepareTextForTtsDetailed(
                    serverUrl = serverUrl,
                    text = rawTrimmed,
                    inputMode = effectiveMode,
                    sessionLabel = sessionLabel,
                    detailLevel = detailLevelProvider(),
                )
                val spokenText = preparedText.text
                    .trim()
                    .ifEmpty { rawTrimmed }
                val textCacheHit = preparedText.cacheHit
                val prepareElapsedMs = (System.currentTimeMillis() - prepareStartMs).coerceAtLeast(0L)

                tracker.spokenText = spokenText
                ensureGenerationActive(myGeneration)

                val useComm = useCommunicationUsage()
                val geminiVoicePool = availableGeminiVoicesProvider()
                var mlKitVoicePool = availableMlKitVoicesProvider()
                var systemVoicePool = availableSystemVoicesProvider()

                val failures = mutableListOf<String>()
                var lastStatusCode: Int? = null
                var played = false
                var usedEngine: TtsEngine? = null
                var usedVoiceId: String? = null
                var usedPrerollMs = 0
                var usedAudioCacheHit = false

                for (option in enabledPipeline) {
                    ensureGenerationActive(myGeneration)
                    val engine = option.engine
                    if (engine == TtsEngine.MLKIT_GENAI && mlKitVoicePool.isEmpty()) {
                        mlKitVoicePool = warmSpeakerVoicesSafely(mlKitTtsSpeaker, myGeneration)
                    } else if (engine == TtsEngine.ANDROID_SYSTEM && systemVoicePool.isEmpty()) {
                        systemVoicePool = warmSpeakerVoicesSafely(systemTtsSpeaker, myGeneration)
                    }
                    val resolvedVoice = VoiceRoleResolver.resolveVoiceForEngine(
                        engine = engine,
                        role = role,
                        profiles = profiles,
                        availableGeminiVoices = geminiVoicePool,
                        availableMlKitVoices = mlKitVoicePool,
                        availableSystemVoices = systemVoicePool,
                    )
                    tracker.engine = engine
                    tracker.voiceId = resolvedVoice.voiceId
                    tracker.kokoroSpeakerId = resolvedVoice.kokoroSpeakerId
                    tracker.cachedWav = null
                    tracker.durationMs = 0L
                    tracker.totalChunks = 1
                    tracker.chunkIndex = 0
                    tracker.lastPositionMs = 0L
                    tracker.sliceStartPosMs = 0L
                    tracker.priorAudibleMs = 0L

                    var audibleStartedForAttempt = false
                    val attemptResult = try {
                        playSingleEngineAttempt(
                            myGeneration = myGeneration,
                            tracker = tracker,
                            serverUrl = serverUrl,
                            spokenText = spokenText,
                            engine = engine,
                            requestedVoiceId = resolvedVoice.voiceId,
                            kokoroSpeakerId = resolvedVoice.kokoroSpeakerId,
                            useComm = useComm,
                            requireServerUrlForCloud = false,
                            emitStatusEvents = true,
                            notifySpokenSummary = notifySpokenSummary,
                            messageId = messageId,
                            startPositionMs = 0L,
                            startChunkIndex = 0,
                            preDecodedWav = null,
                            beforePlayback = { finishSynthesisBridge(bridgeJob) },
                            onAudibleMarked = { audibleStartedForAttempt = true },
                            onAudibleStart = onAudibleStart,
                        )
                    } catch (ce: CancellationException) {
                        if (!currentCoroutineContext().isActive || isGenerationStopped(myGeneration)) {
                            throw ce
                        }
                        if (audibleStartedForAttempt) {
                            onAudibleReset?.invoke(messageId)
                        }
                        val msg = ce.message?.takeIf { it.isNotBlank() } ?: "TTS speaker stopped unexpectedly"
                        failures += "${engine.title}: $msg"
                        runCatching {
                            Log.w(TAG, "TTS engine ${engine.title} stopped unexpectedly while generation active", ce)
                        }
                        null
                    } catch (t: Throwable) {
                        if (audibleStartedForAttempt) {
                            onAudibleReset?.invoke(messageId)
                        }
                        val code = (t as? TtsException)?.statusCode
                        if (code == 401 || lastStatusCode == null) {
                            lastStatusCode = code ?: lastStatusCode
                        }
                        val msg = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
                        failures += "${engine.title}: $msg"
                        runCatching { Log.w(TAG, "TTS engine ${engine.title} failed", t) }
                        null
                    }
                    if (attemptResult != null) {
                        played = true
                        usedEngine = engine
                        usedVoiceId = attemptResult.voiceId
                        usedPrerollMs = attemptResult.prerollMs
                        usedAudioCacheHit = attemptResult.audioCacheHit
                        break
                    }
                }

                ensureGenerationActive(myGeneration)
                finishSynthesisBridge(bridgeJob)

                if (!played) {
                    throw TtsException(
                        statusCode = lastStatusCode,
                        message = "TTS failed (${failures.joinToString("; ")})",
                    )
                }
                if (bookmarkable) {
                    clearBookmark()
                }
                if (usedEngine != null) {
                    onSpeakStats?.invoke(
                        TtsSpeakStats(
                            inputMode = effectiveMode,
                            prepareMs = prepareElapsedMs,
                            rawChars = rawTrimmed.length,
                            spokenChars = spokenText.length,
                            engine = usedEngine,
                            role = role,
                            voiceId = usedVoiceId,
                            kind = kind,
                            prerollMs = usedPrerollMs,
                            textCacheHit = textCacheHit,
                            audioCacheHit = usedAudioCacheHit,
                        ),
                    )
                }
                TtsPlaybackResult.COMPLETED
            } finally {
                cancelBridgeJob(bridgeJob)
            }
        }
    }

    suspend fun resumeBookmark(
        bookmark: TtsResumeBookmark,
        startPositionMs: Long = bookmark.positionMs,
        startChunkIndex: Int = bookmark.chunkIndex,
        onAudibleStart: ((messageId: String?, estimatedDurationMs: Long?) -> Unit)? = null,
        onAudibleReset: ((messageId: String?) -> Unit)? = null,
    ): TtsPlaybackResult {
        if (bookmark.spokenText.isBlank()) return TtsPlaybackResult.COMPLETED
        if (bookmark.cachedWav == null && startPositionMs <= 0L && startChunkIndex <= 0) {
            return speakWithResult(
                serverUrl = bookmark.serverUrl,
                text = bookmark.rawText,
                role = bookmark.role,
                sessionLabel = bookmark.sessionLabel,
                inputModeOverride = bookmark.inputMode,
                kind = bookmark.kind,
                notifySpokenSummary = bookmark.notifySpokenSummary,
                isManualRead = bookmark.isManualRead,
                messageId = bookmark.messageId,
                onAudibleStart = onAudibleStart,
                onAudibleReset = onAudibleReset,
            )
        }

        return runSerializedPlaybackSession(
            onPaused = { TtsPlaybackResult.PAUSED },
            onAborted = { TtsPlaybackResult.ABORTED },
        ) { myGeneration ->
            val tracker = ActiveSessionTracker(
                generation = myGeneration,
                serverUrl = bookmark.serverUrl,
                messageId = bookmark.messageId,
                rawText = bookmark.rawText,
                role = bookmark.role,
                sessionLabel = bookmark.sessionLabel,
                inputMode = bookmark.inputMode,
                kind = bookmark.kind,
                notifySpokenSummary = bookmark.notifySpokenSummary,
                isManualRead = bookmark.isManualRead,
                bookmarkable = true,
                spokenText = bookmark.spokenText,
                engine = bookmark.engine,
                voiceId = bookmark.voiceId,
                kokoroSpeakerId = bookmark.kokoroSpeakerId,
                cachedWav = bookmark.cachedWav,
                durationMs = bookmark.durationMs,
                lastPositionMs = startPositionMs,
                chunkIndex = startChunkIndex,
                totalChunks = bookmark.totalChunks,
                sliceStartPosMs = startPositionMs,
                priorAudibleMs = bookmark.cumulativeAudibleMs,
            )
            synchronized(lock) {
                if (playbackGeneration == myGeneration) {
                    activeSession = tracker
                }
            }

            val useComm = useCommunicationUsage()
            var audibleStarted = false
            try {
                playSingleEngineAttempt(
                    myGeneration = myGeneration,
                    tracker = tracker,
                    serverUrl = bookmark.serverUrl,
                    spokenText = bookmark.spokenText,
                    engine = bookmark.engine,
                    requestedVoiceId = bookmark.voiceId,
                    kokoroSpeakerId = bookmark.kokoroSpeakerId,
                    useComm = useComm,
                    requireServerUrlForCloud = false,
                    emitStatusEvents = true,
                    notifySpokenSummary = false,
                    messageId = bookmark.messageId,
                    startPositionMs = startPositionMs,
                    startChunkIndex = startChunkIndex,
                    preDecodedWav = bookmark.cachedWav,
                    beforePlayback = null,
                    onAudibleMarked = { audibleStarted = true },
                    onAudibleStart = onAudibleStart,
                )
            } catch (ce: CancellationException) {
                if (!currentCoroutineContext().isActive || isGenerationStopped(myGeneration)) {
                    throw ce
                }
                if (audibleStarted) {
                    onAudibleReset?.invoke(bookmark.messageId)
                }
                return@runSerializedPlaybackSession TtsPlaybackResult.ABORTED
            }

            ensureGenerationActive(myGeneration)
            clearBookmark()
            TtsPlaybackResult.COMPLETED
        }
    }

    suspend fun speakPreview(
        serverUrl: String,
        text: String,
        engine: TtsEngine,
        voiceId: String? = null,
        kokoroSpeakerId: Int? = null,
        role: VoiceRole = VoiceRole.AGENT,
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        runSerializedPlaybackSession(
            onPaused = {},
            onAborted = {},
        ) { myGeneration ->
            val useComm = useCommunicationUsage()
            val cleanVoiceId = voiceId?.trim()?.takeIf { it.isNotEmpty() }

            val attemptResult = try {
                playSingleEngineAttempt(
                    myGeneration = myGeneration,
                    tracker = null,
                    serverUrl = serverUrl,
                    spokenText = trimmed,
                    engine = engine,
                    requestedVoiceId = cleanVoiceId,
                    kokoroSpeakerId = kokoroSpeakerId,
                    useComm = useComm,
                    requireServerUrlForCloud = true,
                    emitStatusEvents = false,
                    notifySpokenSummary = false,
                    messageId = null,
                    startPositionMs = 0L,
                    startChunkIndex = 0,
                    preDecodedWav = null,
                )
            } catch (ce: CancellationException) {
                if (!currentCoroutineContext().isActive || isGenerationStopped(myGeneration)) {
                    throw ce
                }
                throw TtsException(
                    message = ce.message?.takeIf { it.isNotBlank() } ?: "${engine.title} stopped unexpectedly",
                    cause = ce,
                )
            } catch (t: Throwable) {
                ensureGenerationActive(myGeneration)
                throw t
            }

            onSpeakStats?.invoke(
                TtsSpeakStats(
                    inputMode = TtsInputMode.RAW,
                    prepareMs = 0L,
                    rawChars = trimmed.length,
                    spokenChars = trimmed.length,
                    engine = engine,
                    role = role,
                    voiceId = attemptResult.voiceId,
                    kind = KIND_PREVIEW,
                    prerollMs = attemptResult.prerollMs,
                    textCacheHit = false,
                    audioCacheHit = attemptResult.audioCacheHit,
                ),
            )
        }
    }

    private suspend fun finishSynthesisBridge(bridgeJob: Job?) {
        val job = bridgeJob ?: return
        val keepAlive = synchronized(lock) {
            activeKeepAlivePlayer.also { activeKeepAlivePlayer = null }
        }
        runCatching { keepAlive?.stopNow() }
        job.cancelAndJoin()
    }

    private suspend fun playSingleEngineAttempt(
        myGeneration: Long,
        tracker: ActiveSessionTracker?,
        serverUrl: String,
        spokenText: String,
        engine: TtsEngine,
        requestedVoiceId: String?,
        kokoroSpeakerId: Int?,
        useComm: Boolean,
        requireServerUrlForCloud: Boolean,
        emitStatusEvents: Boolean,
        notifySpokenSummary: Boolean,
        messageId: String?,
        startPositionMs: Long,
        startChunkIndex: Int,
        preDecodedWav: WavAudio?,
        beforePlayback: (suspend () -> Unit)? = null,
        onAudibleMarked: (() -> Unit)? = null,
        onAudibleStart: ((messageId: String?, estimatedDurationMs: Long?) -> Unit)? = null,
    ): EngineAttemptResult {
        if (engine == TtsEngine.MLKIT_GENAI || engine == TtsEngine.ANDROID_SYSTEM) {
            val speaker = if (engine == TtsEngine.MLKIT_GENAI) {
                mlKitTtsSpeaker
                    ?: throw TtsException(message = "ML Kit GenAI TTS speaker not configured")
            } else {
                systemTtsSpeaker
            }
            if (engine == TtsEngine.ANDROID_SYSTEM) {
                val synthesizedWav = preDecodedWav ?: speaker.synthesizeToWav(
                    text = spokenText,
                    preferredVoiceName = requestedVoiceId,
                )
                if (synthesizedWav != null && synthesizedWav.pcmData.isNotEmpty()) {
                    ensureGenerationActive(myGeneration)
                    return playBufferedWavAttempt(
                        myGeneration = myGeneration,
                        tracker = tracker,
                        spokenText = spokenText,
                        engine = engine,
                        reportedVoiceId = requestedVoiceId,
                        wav = synthesizedWav,
                        audioCacheHit = preDecodedWav != null,
                        useComm = useComm,
                        emitStatusEvents = emitStatusEvents,
                        notifySpokenSummary = notifySpokenSummary,
                        messageId = messageId,
                        startPositionMs = startPositionMs,
                        beforePlayback = beforePlayback,
                        onAudibleMarked = onAudibleMarked,
                        onAudibleStart = onAudibleStart,
                    )
                }
            }

            ensureGenerationActive(myGeneration)
            beforePlayback?.invoke()
            val prerollMs = audioOutputCoordinator?.awaitCueDrainAndResolvePrerollMs(useComm) ?: 0
            ensureGenerationActive(myGeneration)
            if (emitStatusEvents) {
                val routeLabel = if (useComm) "SCO" else "Media"
                onStatusEvent("${engine.title} ($routeLabel)")
            }
            if (notifySpokenSummary) {
                onSpokenTextSynthesized?.invoke(spokenText)
                onSpokenTextSynthesizedForMessage?.invoke(messageId, spokenText)
            }
            val estimatedMs = (spokenText.length * 65L).coerceAtLeast(600L)
            tracker?.durationMs = estimatedMs
            tracker?.cachedWav = null

            var playbackStarted = false
            try {
                audioOutputCoordinator?.onSpeechPlaybackStarted()
                playbackStarted = true
                if (prerollMs > 0) {
                    val wakeupWav = AudioPreroll.createDitheredSilenceWav(
                        durationMs = prerollMs,
                        sampleRate = ON_DEVICE_PREROLL_SAMPLE_RATE_HZ,
                        channels = 1,
                    )
                    playParsedWavSlice(
                        wav = wakeupWav,
                        prerollFrames = 0,
                        startSpeechFrame = 0,
                        myGeneration = myGeneration,
                        useComm = useComm,
                        onProgress = null,
                    )
                    ensureGenerationActive(myGeneration)
                }
                speaker.speakFromChunk(
                    text = spokenText,
                    preferredVoiceName = requestedVoiceId,
                    useCommunicationUsage = useComm,
                    startChunkIndex = startChunkIndex,
                    onPlaybackStarted = {
                        if (tryMarkAudibleOutputStarted(myGeneration)) {
                            onAudibleMarked?.invoke()
                            onAudibleStart?.invoke(messageId, estimatedMs)
                        }
                    },
                    onChunkStarted = { chunkIdx, total ->
                        if (tracker != null) {
                            tracker.chunkIndex = chunkIdx
                            tracker.totalChunks = total.coerceAtLeast(1)
                            val approxPos = if (total > 0) {
                                ((chunkIdx.toLong() * estimatedMs) / total.toLong()).coerceIn(0L, estimatedMs)
                            } else {
                                0L
                            }
                            tracker.lastPositionMs = approxPos
                            if (tracker.bookmarkable) {
                                onPlaybackProgress?.invoke(
                                    TtsPlaybackProgress(
                                        messageId = messageId,
                                        spokenText = spokenText,
                                        engine = engine,
                                        voiceId = requestedVoiceId,
                                        positionMs = approxPos,
                                        durationMs = estimatedMs,
                                        isBuffering = false,
                                        isExactDuration = false,
                                        isSeekable = total > 1,
                                    ),
                                )
                            }
                        }
                    },
                )
            } finally {
                audibleOutputFlag.set(false)
                if (playbackStarted) {
                    audioOutputCoordinator?.onSpeechPlaybackFinished()
                }
            }
            return EngineAttemptResult(
                voiceId = requestedVoiceId,
                prerollMs = prerollMs,
                audioCacheHit = false,
            )
        }

        if (requireServerUrlForCloud && serverUrl.isBlank()) {
            throw TtsException(message = "Connect to an OpenChamber server to preview ${engine.title}")
        }
        val engineVoice = requestedVoiceId ?: when (engine) {
            TtsEngine.OPENAI_CLOUD -> VoicePipelineDefaults.DEFAULT_OPENAI_VOICE
            else -> TtsClient.DEFAULT_TTS_VOICE
        }
        val wav: WavAudio
        val audioCacheHit: Boolean
        if (preDecodedWav != null) {
            wav = preDecodedWav
            audioCacheHit = true
        } else {
            val synthesized = ttsClient.synthesizeWithEngineDetailed(
                serverUrl = serverUrl,
                text = spokenText,
                voice = engineVoice,
                engine = engine,
                kokoroSpeakerId = kokoroSpeakerId,
            )
            val audio = synthesized.audio
            audioCacheHit = synthesized.cacheHit
            ensureGenerationActive(myGeneration)
            wav = if (isRiffWav(audio.bytes)) {
                WavParser.parse(audio.bytes)
            } else {
                withContext(ioDispatcher) {
                    ensureGenerationActive(myGeneration)
                    encodedAudioDecoder(audio.bytes, audio.contentType)
                }
            }
        }
        ensureGenerationActive(myGeneration)
        val reportedVoiceId = if (engine == TtsEngine.LOCAL_KOKORO) {
            null
        } else {
            requestedVoiceId ?: engineVoice
        }
        return playBufferedWavAttempt(
            myGeneration = myGeneration,
            tracker = tracker,
            spokenText = spokenText,
            engine = engine,
            reportedVoiceId = reportedVoiceId,
            wav = wav,
            audioCacheHit = audioCacheHit,
            useComm = useComm,
            emitStatusEvents = emitStatusEvents,
            notifySpokenSummary = notifySpokenSummary,
            messageId = messageId,
            startPositionMs = startPositionMs,
            beforePlayback = beforePlayback,
            onAudibleMarked = onAudibleMarked,
            onAudibleStart = onAudibleStart,
        )
    }

    private suspend fun playBufferedWavAttempt(
        myGeneration: Long,
        tracker: ActiveSessionTracker?,
        spokenText: String,
        engine: TtsEngine,
        reportedVoiceId: String?,
        wav: WavAudio,
        audioCacheHit: Boolean,
        useComm: Boolean,
        emitStatusEvents: Boolean,
        notifySpokenSummary: Boolean,
        messageId: String?,
        startPositionMs: Long,
        beforePlayback: (suspend () -> Unit)?,
        onAudibleMarked: (() -> Unit)?,
        onAudibleStart: ((messageId: String?, estimatedDurationMs: Long?) -> Unit)?,
    ): EngineAttemptResult {
        beforePlayback?.invoke()
        val speechDurationMs = wav.durationMs.coerceAtLeast(1L)
        val startFrame = wav.frameForPositionMs(startPositionMs)
            .coerceIn(0, (wav.totalFrames - 1).coerceAtLeast(0))
        val effectiveStartMs = wav.positionMsForFrame(startFrame)
        val speechSlice = wav.sliceFromFrame(startFrame)

        if (tracker != null) {
            tracker.cachedWav = wav
            tracker.durationMs = speechDurationMs
            tracker.lastPositionMs = effectiveStartMs
            tracker.sliceStartPosMs = effectiveStartMs
            tracker.totalChunks = 1
            tracker.chunkIndex = 0
        }

        val prerollMs = audioOutputCoordinator?.awaitCueDrainAndResolvePrerollMs(useComm) ?: 0
        ensureGenerationActive(myGeneration)
        val playableWav = AudioPreroll.prependDitheredPreroll(speechSlice, prerollMs)
        val prerollFrames = (playableWav.totalFrames - speechSlice.totalFrames).coerceAtLeast(0)

        if (notifySpokenSummary) {
            onSpokenTextSynthesized?.invoke(spokenText)
            onSpokenTextSynthesizedForMessage?.invoke(messageId, spokenText)
        }
        if (emitStatusEvents) {
            val routeLabel = if (useComm) "SCO" else "Media"
            val durSec = speechDurationMs / 1000.0
            onStatusEvent("${engine.title} (${wav.sampleRate}Hz, ${"%.1f".format(durSec)}s, $routeLabel)")
        }

        var playbackStarted = false
        try {
            audioOutputCoordinator?.onSpeechPlaybackStarted()
            playbackStarted = true
            if (!tryMarkAudibleOutputStarted(myGeneration)) {
                throw CancellationException("TTS stopped")
            }
            onAudibleMarked?.invoke()
            onAudibleStart?.invoke(messageId, speechDurationMs)
            if (tracker != null && tracker.bookmarkable) {
                onPlaybackProgress?.invoke(
                    TtsPlaybackProgress(
                        messageId = messageId,
                        spokenText = spokenText,
                        engine = engine,
                        voiceId = reportedVoiceId,
                        positionMs = effectiveStartMs,
                        durationMs = speechDurationMs,
                        isBuffering = false,
                        isExactDuration = true,
                        isSeekable = true,
                    ),
                )
            }
            playParsedWavSlice(
                wav = playableWav,
                prerollFrames = prerollFrames,
                startSpeechFrame = startFrame,
                myGeneration = myGeneration,
                useComm = useComm,
                onProgress = { posMs, durMs ->
                    if (tracker != null) {
                        tracker.lastPositionMs = posMs
                        if (tracker.bookmarkable) {
                            onPlaybackProgress?.invoke(
                                TtsPlaybackProgress(
                                    messageId = messageId,
                                    spokenText = spokenText,
                                    engine = engine,
                                    voiceId = reportedVoiceId,
                                    positionMs = posMs,
                                    durationMs = durMs,
                                    isBuffering = false,
                                    isExactDuration = true,
                                    isSeekable = true,
                                ),
                            )
                        }
                    }
                },
            )
        } finally {
            audibleOutputFlag.set(false)
            if (playbackStarted) {
                audioOutputCoordinator?.onSpeechPlaybackFinished()
            }
        }
        return EngineAttemptResult(
            voiceId = reportedVoiceId,
            prerollMs = prerollMs,
            audioCacheHit = audioCacheHit,
        )
    }

    private fun resolveCapturedPositionMs(
        session: ActiveSessionTracker,
        track: PcmTrackPlayer?,
    ): Long {
        val wav = session.cachedWav
        val frame = track?.capturedSpeechFrame()
        if (wav != null && frame != null) {
            return wav.positionMsForFrame(frame).coerceIn(0L, session.durationMs.coerceAtLeast(1L))
        }
        return session.lastPositionMs.coerceIn(0L, session.durationMs.coerceAtLeast(1L))
    }

    private suspend fun warmSpeakerVoicesSafely(
        speaker: SystemTtsSpeaker?,
        myGeneration: Long,
    ): List<String> {
        if (speaker == null) return emptyList()
        return try {
            speaker.warmAvailableVoices()
        } catch (ce: CancellationException) {
            if (!currentCoroutineContext().isActive || isGenerationStopped(myGeneration)) {
                throw ce
            }
            emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun playWav(wavBytes: ByteArray) {
        val wav = WavParser.parse(wavBytes)
        runSerializedPlaybackSession(
            onPaused = {},
            onAborted = {},
        ) { myGeneration ->
            var playbackStarted = false
            try {
                val useComm = useCommunicationUsage()
                ensureGenerationActive(myGeneration)
                val prerollMs = audioOutputCoordinator?.awaitCueDrainAndResolvePrerollMs(useComm) ?: 0
                ensureGenerationActive(myGeneration)
                val playableWav = AudioPreroll.prependDitheredPreroll(wav, prerollMs)
                val prerollFrames = (playableWav.totalFrames - wav.totalFrames).coerceAtLeast(0)
                audioOutputCoordinator?.onSpeechPlaybackStarted()
                playbackStarted = true
                if (!tryMarkAudibleOutputStarted(myGeneration)) {
                    throw CancellationException("TTS stopped")
                }
                playParsedWavSlice(
                    wav = playableWav,
                    prerollFrames = prerollFrames,
                    startSpeechFrame = 0,
                    myGeneration = myGeneration,
                    useComm = useComm,
                    onProgress = null,
                )
            } finally {
                audibleOutputFlag.set(false)
                if (playbackStarted) {
                    audioOutputCoordinator?.onSpeechPlaybackFinished()
                }
            }
        }
    }

    fun stop() {
        val innerToCancel: Job?
        val trackToStop: PcmTrackPlayer?
        val keepAliveToStop: PcmTrackPlayer?
        synchronized(lock) {
            abortEpoch.incrementAndGet()
            playbackGeneration += 1L
            pausedGeneration = 0L
            lastBookmark = null
            activeSession = null
            busyFlag.set(false)
            audibleOutputFlag.set(false)
            innerToCancel = activeInnerJob
            activeInnerJob = null
            trackToStop = activeTrackPlayer
            activeTrackPlayer = null
            keepAliveToStop = activeKeepAlivePlayer
            activeKeepAlivePlayer = null
        }
        runCatching { keepAliveToStop?.stopNow() }
        runCatching { trackToStop?.stopNow() }
        runCatching { mlKitTtsSpeaker?.stop() }
        runCatching { systemTtsSpeaker.stop() }
        innerToCancel?.cancel(CancellationException("TTS stopped by barge-in"))
    }

    fun release() {
        synchronized(lock) {
            released = true
        }
        stop()
        runCatching { mlKitTtsSpeaker?.shutdown() }
        runCatching { systemTtsSpeaker.shutdown() }
    }

    private suspend fun <T> runSerializedPlaybackSession(
        onPaused: () -> T,
        onAborted: () -> T,
        block: suspend CoroutineScope.(myGeneration: Long) -> T,
    ): T {
        val entryEpoch = abortEpoch.get()
        return playbackMutex.withLock {
            val myGeneration = synchronized(lock) {
                if (abortEpoch.get() != entryEpoch) {
                    -1L
                } else if (released) {
                    -2L
                } else {
                    playbackGeneration += 1L
                    pausedGeneration = 0L
                    busyFlag.set(true)
                    playbackGeneration
                }
            }
            if (myGeneration == -1L) {
                return@withLock onAborted()
            }
            if (myGeneration == -2L) {
                throw CancellationException("TtsPlayer has been released")
            }

            val callerJob = currentCoroutineContext().job
            val callerCancelHandle = callerJob.invokeOnCompletion { cause ->
                if (cause != null) {
                    abortGenerationHardwareAndInnerJob(myGeneration)
                }
            }

            var innerResult: T? = null
            var hasResult = false
            var aborted = false

            try {
                try {
                    coroutineScope {
                        val inner = launch(start = CoroutineStart.LAZY) {
                            innerResult = block(myGeneration)
                            hasResult = true
                        }
                        val registered = synchronized(lock) {
                            if (!released &&
                                playbackGeneration == myGeneration &&
                                abortEpoch.get() == entryEpoch &&
                                callerJob.isActive
                            ) {
                                activeInnerJob = inner
                                true
                            } else {
                                false
                            }
                        }
                        if (!registered) {
                            inner.cancel(CancellationException("TTS stopped"))
                            aborted = true
                        } else {
                            inner.start()
                            inner.join()
                            if (inner.isCancelled) {
                                aborted = true
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    if (!currentCoroutineContext().isActive) {
                        abortGenerationHardwareAndInnerJob(myGeneration)
                        throw ce
                    }
                    aborted = true
                }

                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("TTS caller cancelled")
                }
                if (aborted || !hasResult) {
                    val wasPaused = synchronized(lock) { pausedGeneration == myGeneration }
                    return@withLock if (wasPaused) onPaused() else onAborted()
                }
                @Suppress("UNCHECKED_CAST")
                return@withLock innerResult as T
            } finally {
                callerCancelHandle.dispose()
                audibleOutputFlag.set(false)
                busyFlag.set(false)
                endPlaybackSession(myGeneration)
            }
        }
    }

    private fun abortGenerationHardwareAndInnerJob(expectedGeneration: Long) {
        val innerToCancel: Job?
        val trackToStop: PcmTrackPlayer?
        val keepAliveToStop: PcmTrackPlayer?
        synchronized(lock) {
            if (playbackGeneration != expectedGeneration) {
                return
            }
            playbackGeneration += 1L
            activeSession = null
            busyFlag.set(false)
            audibleOutputFlag.set(false)
            innerToCancel = activeInnerJob
            activeInnerJob = null
            trackToStop = activeTrackPlayer
            activeTrackPlayer = null
            keepAliveToStop = activeKeepAlivePlayer
            activeKeepAlivePlayer = null
        }
        runCatching { keepAliveToStop?.stopNow() }
        runCatching { trackToStop?.stopNow() }
        runCatching { mlKitTtsSpeaker?.stop() }
        runCatching { systemTtsSpeaker.stop() }
        innerToCancel?.cancel(CancellationException("TTS caller cancelled"))
    }

    private fun tryMarkAudibleOutputStarted(expectedGeneration: Long): Boolean =
        synchronized(lock) {
            if (released || playbackGeneration != expectedGeneration) {
                false
            } else {
                audibleOutputFlag.set(true)
                true
            }
        }

    private fun cancelBridgeJob(bridgeJob: Job?) {
        val keepAlive = synchronized(lock) {
            activeKeepAlivePlayer.also { activeKeepAlivePlayer = null }
        }
        runCatching { keepAlive?.stopNow() }
        bridgeJob?.cancel()
    }

    private suspend fun playKeepAliveChunk(
        wav: WavAudio,
        myGeneration: Long,
    ) {
        if (wav.pcmData.isEmpty()) return
        val custom = keepAliveSinkPlayer
        if (custom != null) {
            custom.invoke(wav, false)
            return
        }
        val player = pcmPlayerFactory()
        synchronized(lock) {
            if (released || playbackGeneration != myGeneration) {
                throw CancellationException("TTS stopped")
            }
            activeKeepAlivePlayer = player
        }
        try {
            withContext(ioDispatcher) {
                player.play(wav, false)
            }
        } catch (ce: CancellationException) {
            runCatching { player.stopNow() }
            throw ce
        } finally {
            synchronized(lock) {
                if (activeKeepAlivePlayer === player) {
                    activeKeepAlivePlayer = null
                }
            }
        }
    }

    private suspend fun playParsedWavSlice(
        wav: WavAudio,
        prerollFrames: Int,
        startSpeechFrame: Int,
        myGeneration: Long,
        useComm: Boolean,
        onProgress: ((positionMs: Long, durationMs: Long) -> Unit)?,
    ) {
        if (wav.pcmData.isEmpty()) return

        val player = pcmPlayerFactory()
        synchronized(lock) {
            if (released || playbackGeneration != myGeneration) {
                throw CancellationException("TTS stopped")
            }
            activeTrackPlayer = player
        }
        try {
            withContext(ioDispatcher) {
                player.playFromOffset(
                    wav = wav,
                    prerollFrames = prerollFrames,
                    startSpeechFrame = startSpeechFrame,
                    useCommunicationUsage = useComm,
                    onProgress = onProgress,
                )
            }
        } catch (ce: CancellationException) {
            runCatching { player.stopNow() }
            throw ce
        } finally {
            synchronized(lock) {
                if (activeTrackPlayer === player) {
                    activeTrackPlayer = null
                }
            }
        }
    }

    private fun isGenerationStopped(expectedGeneration: Long): Boolean =
        synchronized(lock) {
            released || playbackGeneration != expectedGeneration
        }

    private fun ensureGenerationActive(expectedGeneration: Long) {
        if (isGenerationStopped(expectedGeneration)) {
            throw CancellationException("TTS stopped")
        }
    }

    private fun endPlaybackSession(myGeneration: Long) {
        synchronized(lock) {
            if (playbackGeneration == myGeneration) {
                activeInnerJob = null
                activeTrackPlayer = null
                activeKeepAlivePlayer = null
                activeSession = null
            }
        }
    }

    companion object {
        private const val TAG = "TtsPlayer"
        private const val ON_DEVICE_PREROLL_SAMPLE_RATE_HZ = 24_000
        private const val MAX_SYSTEM_TTS_VOICES = 30
        const val DEFAULT_LATENCY_BRIDGE_DELAY_MS = 450L
        const val KIND_REPLY = "reply"
        const val KIND_PREVIEW = "preview"
        const val BRIDGE_KIND_MANUAL_REPLY = "manual_reply"
        internal const val KEEP_ALIVE_CHUNK_MS = 200L
        internal const val MAX_KEEP_ALIVE_MS = 12_000L
        internal const val COMFORT_DITHER_PEAK_LSB = 18
        internal const val SEEK_END_GUARD_MS = 250L

        private fun isBookmarkableKind(kind: String, role: VoiceRole): Boolean =
            kind != KIND_PREVIEW &&
                kind != "draft_preview" &&
                kind != "permission_alert" &&
                role != VoiceRole.CUE

        suspend fun querySystemTtsVoices(context: Context): List<SystemTtsVoiceSummary> =
            withContext(Dispatchers.IO) {
                val appCtx = context.applicationContext
                val ready = CompletableDeferred<Boolean>()
                var engine: TextToSpeech? = null
                try {
                    engine = TextToSpeech(appCtx) { status ->
                        ready.complete(status == TextToSpeech.SUCCESS)
                    }
                    val ok = withTimeoutOrNull(5_000L) { ready.await() } ?: false
                    if (!ok) return@withContext emptyList()
                    val rawVoices = runCatching { engine.voices }.getOrNull().orEmpty()
                    rankSystemTtsVoices(rawVoices)
                } finally {
                    runCatching { engine?.shutdown() }
                }
            }

        /**
         * Returns the ordered offline (local-only) voice names from [summaries] so UI `Auto`
         * voice resolution matches the runtime [AndroidTextToSpeechSpeaker] local-voice pool.
         */
        fun localVoiceNamesFrom(summaries: List<SystemTtsVoiceSummary>): List<String> =
            summaries
                .asSequence()
                .filter { !it.isNetworkRequired }
                .mapNotNull { it.name.trim().takeIf(String::isNotEmpty) }
                .distinct()
                .toList()

        internal fun rankSystemTtsVoices(
            voices: Collection<android.speech.tts.Voice>,
            defaultLang: String = Locale.getDefault().language,
            limit: Int = MAX_SYSTEM_TTS_VOICES,
        ): List<SystemTtsVoiceSummary> = voices
            .asSequence()
            .filter { v ->
                val locale = v.locale
                val notInstalled = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
                locale != null &&
                    !notInstalled &&
                    (locale.language.equals(defaultLang, ignoreCase = true) ||
                        locale.language.equals("en", ignoreCase = true))
            }
            .sortedWith(
                compareBy<android.speech.tts.Voice>(
                    { !it.locale.language.equals(defaultLang, ignoreCase = true) },
                    { it.isNetworkConnectionRequired },
                    { it.name },
                ),
            )
            .distinctBy { it.name }
            .take(limit)
            .map { v ->
                SystemTtsVoiceSummary(
                    name = v.name,
                    label = formatSystemVoiceLabel(v),
                    localeTag = v.locale?.toLanguageTag().orEmpty(),
                    isNetworkRequired = v.isNetworkConnectionRequired,
                )
            }
            .toList()

        internal fun formatSystemVoiceLabel(voice: android.speech.tts.Voice): String {
            val tag = voice.locale?.toLanguageTag().orEmpty()
            val tail = voice.name.substringAfterLast('-').ifBlank { voice.name }
            return if (tag.isNotBlank()) "$tail ($tag)" else voice.name
        }

        internal fun isRiffWav(bytes: ByteArray): Boolean =
            bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'A'.code.toByte() &&
                bytes[10] == 'V'.code.toByte() &&
                bytes[11] == 'E'.code.toByte()
    }
}

internal fun splitTextForSpeech(text: String, maxLen: Int): List<String> {
    if (text.length <= maxLen) return listOf(text)
    val chunks = mutableListOf<String>()
    var index = 0
    while (index < text.length) {
        val end = minOf(index + maxLen, text.length)
        if (end == text.length) {
            val tail = text.substring(index).trim()
            if (tail.isNotEmpty()) chunks += tail
            break
        }
        val minPreferred = index + (maxLen / 2)
        val sentenceSplit = findLastSentenceBoundary(text, minPreferred, end)
        val splitAt = sentenceSplit ?: text.lastIndexOf(' ', end).let { spaceIdx ->
            if (spaceIdx > minPreferred) spaceIdx else end
        }
        val part = text.substring(index, splitAt).trim()
        if (part.isNotEmpty()) {
            chunks += part
        }
        index = if (splitAt > index) splitAt else end
        while (index < text.length && text[index].isWhitespace()) {
            index += 1
        }
    }
    return chunks.filter { it.isNotEmpty() }
}

private fun findLastSentenceBoundary(text: String, minIndex: Int, endExclusive: Int): Int? {
    var i = endExclusive - 1
    while (i >= minIndex) {
        val ch = text[i]
        if (ch == '\n') {
            return i
        }
        if ((ch == '.' || ch == '!' || ch == '?') &&
            (i + 1 < text.length && text[i + 1].isWhitespace())
        ) {
            return i + 1
        }
        i -= 1
    }
    return null
}
