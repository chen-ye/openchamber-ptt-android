package com.openchamber.ptt.tts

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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

class MlKitTtsSpeaker(
    private val defaultLocale: Locale = Locale.US,
) : SystemTtsSpeaker {
    private val speakMutex = Mutex()
    private val clientLock = Any()
    private val tokenSeq = AtomicLong(0L)
    private var synthesizer: SpeechSynthesizer? = null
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
        return withContext(Dispatchers.IO) {
            val client = getOrCreateClient() ?: return@withContext emptyList()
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
    }

    private fun getOrCreateClientWithError(): Pair<SpeechSynthesizer?, String?> = synchronized(clientLock) {
        if (closed) return null to "client closed"
        synthesizer?.let { return it to null }
        return try {
            val options: SpeechSynthesizerOptions = SpeechSynthesizerOptions.builder(defaultLocale)
                .setVoiceFallbackEnabled(false)
                .build()
            val created = SpeechSynthesis.getClient(options)
            synthesizer = created
            created to null
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null to "getClient failed: ${t::class.simpleName}: ${t.message ?: "unknown"}"
        }
    }

    private fun getOrCreateClient(): SpeechSynthesizer? = getOrCreateClientWithError().first

    private suspend fun resolveSupportedVoices(
        client: SpeechSynthesizer,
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
        context: android.content.Context? = null,
        locale: Locale = defaultLocale,
    ): Pair<MlKitStatusReport, List<MlKitTtsVoiceSummary>> =
        withContext(Dispatchers.IO) {
            val pkgHint = context?.let { MlKitSttClient.buildPackageDiagnostic(it) }
            val (client, clientError) = getOrCreateClientWithError()
            if (client == null) {
                val detail = listOfNotNull(clientError, pkgHint).joinToString(" | ").ifBlank { null }
                return@withContext (MlKitStatusReport(MlKitAvailability.UNAVAILABLE, detail) to emptyList())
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
                    return@withContext (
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

            val maxLen = runCatching { TextToSpeech.getMaxSpeechInputLength() }
                .getOrDefault(3_900)
                .coerceIn(200, MLKIT_CHUNK_MAX_CHARS)
            val chunks = splitTextForSpeech(trimmed, maxLen)
            if (chunks.isEmpty()) return
            val clampedStart = startChunkIndex.coerceIn(0, chunks.lastIndex)

            synchronized(clientLock) {
                if (closed) {
                    throw CancellationException("ML Kit GenAI TTS shut down")
                }
                activeSpeakToken = myToken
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
                        withContext(Dispatchers.IO) {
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
                                val request = SpeechSynthesizerRequest(
                                    input = SpeechSynthesizerRequest.Input.Text(chunk, selectedVoice),
                                    audioAttributes = attributes,
                                    queueMode = queueMode,
                                )
                                onChunkStarted?.invoke(index, chunks.size)
                                if (index == clampedStart) {
                                    onPlaybackStarted?.invoke()
                                }
                                var errorMessage: String? = null
                                client.synthesize(request).collect { response ->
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
        val client = synchronized(clientLock) {
            activeSpeakToken = 0L
            synthesizer
        } ?: return
        runCatching { client.stop() }
    }

    override fun shutdown() {
        val clientToClose = synchronized(clientLock) {
            closed = true
            activeSpeakToken = 0L
            val c = synthesizer
            synthesizer = null
            c
        }
        runCatching { clientToClose?.stop() }
        runCatching { clientToClose?.close() }
    }

    private fun stopIfActiveToken(token: Long) {
        val client = synchronized(clientLock) {
            if (activeSpeakToken == token) {
                activeSpeakToken = 0L
                synthesizer
            } else {
                null
            }
        } ?: return
        runCatching { client.stop() }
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
    }
}
