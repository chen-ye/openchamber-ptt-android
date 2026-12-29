package com.openchamber.ptt.tts

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.texttospeech.SpeechSynthesis
import com.google.mlkit.genai.texttospeech.SpeechSynthesizer
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerOptions
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerRequest
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse
import com.google.mlkit.genai.texttospeech.VoiceInfo
import com.openchamber.ptt.voice.MlKitAvailability
import com.openchamber.ptt.voice.MlKitDownloadEvent
import com.openchamber.ptt.voice.MlKitStatusReport
import com.openchamber.ptt.voice.MlKitSttClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class MlKitTtsVoiceSummary(
    val name: String,
    val availability: MlKitAvailability,
    val gender: String = "",
    val localeTag: String = "",
) {
    val description: String
        get() = VoicePipelineDefaults.describeMlKitVoice(name, gender, localeTag)
}

internal interface MlKitTtsClientHandle {
    suspend fun getSupportedVoices(locale: Locale): List<VoiceInfo>
    suspend fun checkStatus(voice: VoiceInfo): Int
    fun download(voice: VoiceInfo): Flow<DownloadStatus>
    fun synthesizeText(
        text: String,
        voice: VoiceInfo,
        useCommunicationUsage: Boolean,
        queueMode: Int,
    ): Flow<SpeechSynthesizerResponse>
    fun stop()
    fun close()
}

private class RealMlKitTtsClientHandle(
    private val delegate: SpeechSynthesizer,
) : MlKitTtsClientHandle {
    override suspend fun getSupportedVoices(locale: Locale): List<VoiceInfo> =
        delegate.getSupportedVoices(locale)

    override suspend fun checkStatus(voice: VoiceInfo): Int =
        delegate.checkStatus(voice)

    override fun download(voice: VoiceInfo): Flow<DownloadStatus> =
        delegate.download(voice)

    override fun synthesizeText(
        text: String,
        voice: VoiceInfo,
        useCommunicationUsage: Boolean,
        queueMode: Int,
    ): Flow<SpeechSynthesizerResponse> {
        val attributes = AudioAttributes.Builder()
            .setUsage(
                if (useCommunicationUsage) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_MEDIA
                },
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = SpeechSynthesizerRequest(
            input = SpeechSynthesizerRequest.Input.Text(text, voice),
            audioAttributes = attributes,
            queueMode = queueMode,
        )
        return delegate.synthesize(request)
    }

    override fun stop() {
        delegate.stop()
    }

    override fun close() {
        delegate.close()
    }
}

class MlKitTtsSpeaker internal constructor(
    private val defaultLocale: Locale = Locale.US,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val probeTimeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
    private val clientFactory: (Locale) -> MlKitTtsClientHandle = { locale ->
        val options: SpeechSynthesizerOptions = SpeechSynthesizerOptions.builder(locale)
            .setVoiceFallbackEnabled(false)
            .build()
        RealMlKitTtsClientHandle(SpeechSynthesis.getClient(options))
    },
    private val packageDiagnosticProvider: (Context) -> String = MlKitSttClient::buildPackageDiagnostic,
) : SystemTtsSpeaker {
    constructor(defaultLocale: Locale = Locale.US) : this(
        defaultLocale = defaultLocale,
        ioDispatcher = Dispatchers.IO,
    )

    private val internalScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val speakMutex = Mutex()
    private val clientLock = Any()
    private val tokenSeq = AtomicLong(0L)
    private var synthesizer: MlKitTtsClientHandle? = null
    private var pendingClientCreation: CompletableDeferred<Pair<MlKitTtsClientHandle?, String?>>? = null
    private var pendingStopJob: Job? = null
    private var activeSpeakToken: Long = 0L
    @Volatile
    private var closed = false
    @Volatile
    var availableVoiceNames: List<String> = emptyList()
        private set

    override val availableVoices: List<String>
        get() = availableVoiceNames

    override suspend fun warmAvailableVoices(): List<String> {
        if (availableVoiceNames.isNotEmpty()) {
            return availableVoiceNames
        }
        return withContext(ioDispatcher) {
            val probeDeferred = internalScope.async(ioDispatcher) {
                val client = getOrCreateClient() ?: return@async emptyList()
                val (_, voices) = runCatching { resolveSupportedVoices(client, defaultLocale) }
                    .getOrDefault(defaultLocale to emptyList())
                val readyVoices = voices.filter { v ->
                    runCatching { client.checkStatus(v) }.getOrNull() == FeatureStatus.AVAILABLE
                }
                if (readyVoices.isNotEmpty()) {
                    availableVoiceNames = readyVoices.map { it.name }
                }
                availableVoiceNames
            }
            val result = try {
                withTimeoutOrNull(probeTimeoutMs) { probeDeferred.await() }
            } finally {
                if (!probeDeferred.isCompleted) {
                    probeDeferred.cancel()
                }
            }
            result ?: availableVoiceNames
        }
    }

    private suspend fun getOrCreateClientWithError(): Pair<MlKitTtsClientHandle?, String?> {
        var isCreator = false
        val creationDeferred: CompletableDeferred<Pair<MlKitTtsClientHandle?, String?>>
        synchronized(clientLock) {
            if (closed) return null to "client closed"
            synthesizer?.let { return it to null }
            val existing = pendingClientCreation
            if (existing != null) {
                creationDeferred = existing
            } else {
                creationDeferred = CompletableDeferred()
                pendingClientCreation = creationDeferred
                isCreator = true
            }
        }
        if (!isCreator) {
            return creationDeferred.await()
        }

        // Run SpeechSynthesis.getClient() outside clientLock so shutdown() / stop() never block Main.
        val createJob = internalScope.async(ioDispatcher) {
            val outcome: Pair<MlKitTtsClientHandle?, String?> = try {
                val created = clientFactory(defaultLocale)
                var lateClientToClose: MlKitTtsClientHandle? = null
                synchronized(clientLock) {
                    if (closed) {
                        if (pendingClientCreation === creationDeferred) {
                            pendingClientCreation = null
                        }
                        lateClientToClose = created
                    } else {
                        synthesizer = created
                        if (pendingClientCreation === creationDeferred) {
                            pendingClientCreation = null
                        }
                    }
                }
                if (lateClientToClose != null) {
                    closeClientOffMain(lateClientToClose)
                    null to "client closed"
                } else {
                    created to null
                }
            } catch (ce: CancellationException) {
                synchronized(clientLock) {
                    if (pendingClientCreation === creationDeferred) {
                        pendingClientCreation = null
                    }
                }
                null to "client creation cancelled"
            } catch (t: Throwable) {
                synchronized(clientLock) {
                    if (pendingClientCreation === creationDeferred) {
                        pendingClientCreation = null
                    }
                }
                null to "getClient failed: ${t::class.simpleName}: ${t.message ?: "unknown"}"
            }
            creationDeferred.complete(outcome)
            outcome
        }
        return try {
            createJob.await()
        } catch (ce: CancellationException) {
            // Leave createJob running so late client completion still closes cleanly if shutdown occurs.
            throw ce
        }
    }

    private suspend fun getOrCreateClient(): MlKitTtsClientHandle? = getOrCreateClientWithError().first

    private fun closeClientOffMain(client: MlKitTtsClientHandle?) {
        if (client == null) return
        internalScope.launch(ioDispatcher) {
            runCatching { client.stop() }
            runCatching { client.close() }
        }
    }

    private suspend fun resolveSupportedVoices(
        client: MlKitTtsClientHandle,
        preferredLocale: Locale,
    ): Pair<Locale, List<VoiceInfo>> {
        val candidates = buildList {
            add(preferredLocale)
            val sys = Locale.getDefault()
            if (sys != preferredLocale) add(sys)
            if (preferredLocale != Locale.ROOT) add(Locale.ROOT)
        }
        for (candidate in candidates) {
            val found = client.getSupportedVoices(candidate)
            if (found.isNotEmpty()) {
                return candidate to found
            }
        }
        return preferredLocale to emptyList()
    }

    suspend fun inspectStatus(
        context: Context? = null,
        locale: Locale = defaultLocale,
    ): Pair<MlKitStatusReport, List<MlKitTtsVoiceSummary>> =
        withContext(ioDispatcher) {
            val pkgHint = context?.let(packageDiagnosticProvider)
            val probeDeferred = internalScope.async(ioDispatcher) {
                val (client, clientError) = getOrCreateClientWithError()
                if (client == null) {
                    val detail = listOfNotNull(clientError, pkgHint).joinToString(" | ").ifBlank { null }
                    return@async (MlKitStatusReport(MlKitAvailability.UNAVAILABLE, detail) to emptyList())
                }
                try {
                    val (matchedLocale, voices) = resolveSupportedVoices(client, locale)
                    if (voices.isEmpty()) {
                        val tried = buildList {
                            add(locale)
                            val sys = Locale.getDefault()
                            if (sys != locale) add(sys)
                            if (locale != Locale.ROOT) add(Locale.ROOT)
                        }.joinToString("/") {
                            it.toLanguageTag().takeIf { tag -> tag.isNotBlank() && tag != "und" } ?: "root"
                        }
                        return@async (
                            MlKitStatusReport(
                                MlKitAvailability.UNAVAILABLE,
                                "0 supported voices [$tried]${pkgHint?.let { " ($it)" }.orEmpty()}",
                            ) to emptyList()
                        )
                    }
                    val summaries = voices.map { v ->
                        val statusCode = runCatching { client.checkStatus(v) }.getOrNull()
                        val avail = when (statusCode) {
                            FeatureStatus.AVAILABLE -> MlKitAvailability.AVAILABLE
                            FeatureStatus.DOWNLOADABLE -> MlKitAvailability.DOWNLOADABLE
                            FeatureStatus.DOWNLOADING -> MlKitAvailability.DOWNLOADING
                            else -> MlKitAvailability.UNAVAILABLE
                        }
                        val genderStr = when (v.gender) {
                            VoiceInfo.Gender.FEMALE -> "Female"
                            VoiceInfo.Gender.MALE -> "Male"
                            else -> ""
                        }
                        MlKitTtsVoiceSummary(
                            name = v.name,
                            availability = avail,
                            gender = genderStr,
                            localeTag = v.locale.toLanguageTag(),
                        )
                    }
                    val overall = when {
                        summaries.any { it.availability == MlKitAvailability.AVAILABLE } -> MlKitAvailability.AVAILABLE
                        summaries.any { it.availability == MlKitAvailability.DOWNLOADING } -> MlKitAvailability.DOWNLOADING
                        summaries.any { it.availability == MlKitAvailability.DOWNLOADABLE } -> MlKitAvailability.DOWNLOADABLE
                        else -> MlKitAvailability.UNAVAILABLE
                    }
                    availableVoiceNames = summaries
                        .filter { it.availability == MlKitAvailability.AVAILABLE }
                        .map { it.name }
                    val detail = if (overall == MlKitAvailability.UNAVAILABLE) {
                        "voices=${voices.size} (${matchedLocale.toLanguageTag()})${pkgHint?.let { ", $it" }.orEmpty()}"
                    } else {
                        null
                    }
                    MlKitStatusReport(overall, detail) to summaries
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    MlKitStatusReport(
                        MlKitAvailability.UNAVAILABLE,
                        "${t::class.simpleName}: ${t.message ?: "unknown"}${pkgHint?.let { " ($it)" }.orEmpty()}",
                    ) to emptyList()
                }
            }
            val result = try {
                withTimeoutOrNull(probeTimeoutMs) { probeDeferred.await() }
            } finally {
                if (!probeDeferred.isCompleted) {
                    probeDeferred.cancel()
                }
            }
            result ?: (
                MlKitStatusReport(
                    MlKitAvailability.UNAVAILABLE,
                    "inspectStatus timed out after ${probeTimeoutMs}ms${pkgHint?.let { " ($it)" }.orEmpty()}",
                ) to emptyList()
            )
        }

    fun downloadVoice(
        voiceName: String? = null,
        locale: Locale = defaultLocale,
    ): Flow<MlKitDownloadEvent> = flow {
        val client = getOrCreateClient()
            ?: throw IllegalStateException("ML Kit GenAI TTS unavailable on this device")
        val (_, voices) = resolveSupportedVoices(client, locale)
        val target = resolveVoice(voices, voiceName)
            ?: throw IllegalStateException("No supported ML Kit GenAI TTS voice found")
        client.download(target).collect { status ->
            when (status) {
                is DownloadStatus.DownloadProgress -> emit(MlKitDownloadEvent.Progress(status.totalBytesDownloaded))
                is DownloadStatus.DownloadCompleted -> emit(MlKitDownloadEvent.Completed)
                is DownloadStatus.DownloadFailed -> emit(MlKitDownloadEvent.Failed(status.e.message ?: "Download failed"))
                else -> Unit
            }
        }
    }

    override suspend fun speak(
        text: String,
        preferredVoiceName: String?,
        useCommunicationUsage: Boolean,
    ) {
        speak(
            text = text,
            preferredVoiceName = preferredVoiceName,
            useCommunicationUsage = useCommunicationUsage,
            onPlaybackStarted = null,
        )
    }

    override suspend fun speak(
        text: String,
        preferredVoiceName: String?,
        useCommunicationUsage: Boolean,
        onPlaybackStarted: (() -> Unit)?,
    ) {
        speakFromChunk(
            text = text,
            preferredVoiceName = preferredVoiceName,
            useCommunicationUsage = useCommunicationUsage,
            startChunkIndex = 0,
            onPlaybackStarted = onPlaybackStarted,
            onChunkStarted = null,
        )
    }

    override suspend fun speakFromChunk(
        text: String,
        preferredVoiceName: String?,
        useCommunicationUsage: Boolean,
        startChunkIndex: Int,
        onPlaybackStarted: (() -> Unit)?,
        onChunkStarted: ((chunkIndex: Int, totalChunks: Int) -> Unit)?,
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        speakMutex.withLock {
            val myToken = tokenSeq.incrementAndGet()
            val client = getOrCreateClient()
                ?: throw TtsException(message = "ML Kit GenAI TTS unavailable on this device")

            val (_, voices) = runCatching { resolveSupportedVoices(client, defaultLocale) }
                .getOrDefault(defaultLocale to emptyList())
            val readyVoices = voices.filter { v ->
                runCatching { client.checkStatus(v) }.getOrNull() == FeatureStatus.AVAILABLE
            }
            availableVoiceNames = readyVoices.map { it.name }
            val selectedVoice = resolveVoice(readyVoices, preferredVoiceName)
                ?: throw TtsException(message = "No installed ML Kit GenAI TTS voice available")

            val maxLen = runCatching { TextToSpeech.getMaxSpeechInputLength() }
                .getOrDefault(3_900)
                .coerceIn(200, MLKIT_CHUNK_MAX_CHARS)
            val chunks = splitTextForSpeech(trimmed, maxLen)
            if (chunks.isEmpty()) return
            val clampedStart = startChunkIndex.coerceIn(0, chunks.lastIndex)

            // Wait for any in-flight async client.stop() before claiming activeSpeakToken so an
            // older stop cannot race onto Dispatchers.IO and cancel this newer utterance.
            while (true) {
                val pendingStop = synchronized(clientLock) {
                    if (closed) {
                        throw CancellationException("ML Kit GenAI TTS shut down")
                    }
                    val activeStop = pendingStopJob
                    if (activeStop == null || activeStop.isCompleted) {
                        activeSpeakToken = myToken
                        null
                    } else {
                        activeStop
                    }
                } ?: break
                val completed = withTimeoutOrNull(probeTimeoutMs) {
                    pendingStop.join()
                    true
                } ?: false
                if (!completed) {
                    synchronized(clientLock) {
                        if (closed) {
                            throw CancellationException("ML Kit GenAI TTS shut down")
                        }
                        if (pendingStopJob === pendingStop) {
                            pendingStopJob = null
                        }
                        activeSpeakToken = myToken
                    }
                    break
                }
            }

            try {
                coroutineScope {
                    val finished = AtomicBoolean(false)
                    val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                        suspendCancellableCoroutine<Unit> { cont ->
                            cont.invokeOnCancellation {
                                if (!finished.get()) {
                                    stopIfActiveToken(myToken)
                                }
                            }
                        }
                    }
                    try {
                        withContext(ioDispatcher) {
                            for (index in clampedStart until chunks.size) {
                                val chunk = chunks[index]
                                val stillOwner = synchronized(clientLock) { !closed && activeSpeakToken == myToken }
                                if (!stillOwner) {
                                    throw CancellationException("ML Kit GenAI TTS stopped")
                                }
                                val queueMode = if (index == clampedStart) {
                                    SpeechSynthesizerRequest.QueueMode.QUEUE_FLUSH
                                } else {
                                    SpeechSynthesizerRequest.QueueMode.QUEUE_ADD
                                }
                                onChunkStarted?.invoke(index, chunks.size)
                                if (index == clampedStart) {
                                    onPlaybackStarted?.invoke()
                                }
                                var errorMessage: String? = null
                                client.synthesizeText(
                                    text = chunk,
                                    voice = selectedVoice,
                                    useCommunicationUsage = useCommunicationUsage,
                                    queueMode = queueMode,
                                ).collect { response ->
                                    when (response) {
                                        is SpeechSynthesizerResponse.Error -> {
                                            errorMessage = "ML Kit GenAI TTS error (${response.errorCode})"
                                        }
                                        is SpeechSynthesizerResponse.StatusUpdate -> {
                                            if (response.status == SpeechSynthesizerResponse.Status.STOP) {
                                                throw CancellationException("ML Kit GenAI TTS stopped")
                                            }
                                        }
                                        else -> Unit
                                    }
                                }
                                val err = errorMessage
                                if (err != null) {
                                    throw TtsException(message = err)
                                }
                            }
                        }
                    } finally {
                        finished.set(true)
                        cancelWatcher.cancel()
                    }
                }
            } finally {
                synchronized(clientLock) {
                    if (activeSpeakToken == myToken) {
                        activeSpeakToken = 0L
                    }
                }
            }
        }
    }

    override fun stop() {
        val stopJobToStart = synchronized(clientLock) {
            activeSpeakToken = 0L
            val client = synthesizer ?: return
            scheduleClientStopLocked(client)
        }
        stopJobToStart.start()
    }

    override fun shutdown() {
        val clientToClose: MlKitTtsClientHandle?
        val pendingToComplete: CompletableDeferred<Pair<MlKitTtsClientHandle?, String?>>?
        val pendingStop: Job?
        synchronized(clientLock) {
            closed = true
            activeSpeakToken = 0L
            clientToClose = synthesizer
            synthesizer = null
            pendingToComplete = pendingClientCreation
            pendingClientCreation = null
            pendingStop = pendingStopJob
            pendingStopJob = null
        }
        pendingToComplete?.complete(null to "client closed")
        pendingStop?.cancel()
        closeClientOffMain(clientToClose)
    }

    private fun stopIfActiveToken(token: Long) {
        val stopJobToStart = synchronized(clientLock) {
            if (activeSpeakToken != token) {
                return
            }
            activeSpeakToken = 0L
            val client = synthesizer ?: return
            scheduleClientStopLocked(client)
        }
        stopJobToStart.start()
    }

    private fun scheduleClientStopLocked(client: MlKitTtsClientHandle): Job {
        val prevStop = pendingStopJob
        val job = internalScope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                if (prevStop != null && !prevStop.isCompleted) {
                    withTimeoutOrNull(probeTimeoutMs) { prevStop.join() }
                }
                val shouldStop = synchronized(clientLock) {
                    !closed && activeSpeakToken == 0L && synthesizer === client
                }
                if (shouldStop) {
                    runCatching { client.stop() }
                }
            } finally {
                val myJob = coroutineContext[Job]
                synchronized(clientLock) {
                    if (pendingStopJob === myJob) {
                        pendingStopJob = null
                    }
                }
            }
        }
        pendingStopJob = job
        return job
    }

    private fun resolveVoice(
        voices: List<VoiceInfo>,
        preferredName: String?,
    ): VoiceInfo? {
        if (voices.isEmpty()) return null
        if (!preferredName.isNullOrBlank()) {
            voices.firstOrNull { it.name.equals(preferredName, ignoreCase = true) }?.let { return it }
        }
        return voices.firstOrNull()
    }

    companion object {
        private const val MLKIT_CHUNK_MAX_CHARS = 240
        internal const val DEFAULT_PROBE_TIMEOUT_MS = 6_000L
    }
}
