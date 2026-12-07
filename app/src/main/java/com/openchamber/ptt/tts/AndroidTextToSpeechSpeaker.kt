package com.openchamber.ptt.tts

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Serialized wrapper around Android [TextToSpeech].
 *
 * Uses a per-speaker [speakMutex] and monotonic utterance ownership tokens so shared callers
 * (such as [com.openchamber.ptt.audio.CuePlayer] and [TtsPlayer]) never race `voice` /
 * `AudioAttributes` mutations or cancel each other's newer utterances via global `engine.stop()`.
 */
internal class AndroidTextToSpeechSpeaker(
    private val appContext: Context,
) : SystemTtsSpeaker {
    private class PendingUtterance(
        val speakToken: Long,
        val done: CompletableDeferred<Unit>,
        onStart: (() -> Unit)? = null,
    ) {
        private val startCallback = AtomicReference(onStart)

        fun fireOnStartOnce() {
            startCallback.getAndSet(null)?.invoke()
        }
    }

    private val speakMutex = Mutex()
    private val lock = Any()
    private val pendingUtterances = ConcurrentHashMap<String, PendingUtterance>()
    private val tokenSeq = AtomicLong(0L)

    private var tts: TextToSpeech? = null
    private var initDeferred: CompletableDeferred<Boolean>? = null
    private var initialized: Boolean = false
    private var released: Boolean = false
    private var activeSpeakToken: Long = 0L

    @Volatile
    var availableLocalVoiceNames: List<String> = emptyList()
        private set

    override val availableVoices: List<String>
        get() = availableLocalVoiceNames

    override suspend fun warmAvailableVoices(): List<String> {
        if (availableLocalVoiceNames.isEmpty()) {
            ensureInitialized()
        }
        return availableLocalVoiceNames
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
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        speakMutex.withLock {
            val myToken = tokenSeq.incrementAndGet()
            val engine = ensureInitialized()
                ?: throw TtsException(message = "Android TextToSpeech engine failed to initialize")

            synchronized(lock) {
                if (released) {
                    throw CancellationException("Android TTS shut down")
                }
                activeSpeakToken = myToken
            }

            try {
                val preferredName = preferredVoiceName?.trim()?.takeIf { it.isNotEmpty() }
                if (preferredName != null) {
                    runCatching {
                        val voices = engine.voices
                        val matched = voices?.firstOrNull { it.name == preferredName }
                            ?: voices?.firstOrNull { it.name.equals(preferredName, ignoreCase = true) }
                        if (matched != null) {
                            engine.voice = matched
                        }
                    }
                } else {
                    runCatching {
                        engine.defaultVoice?.let { engine.voice = it }
                    }
                }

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
                runCatching { engine.setAudioAttributes(attributes) }

                val maxLen = runCatching { TextToSpeech.getMaxSpeechInputLength() }
                    .getOrDefault(DEFAULT_MAX_SPEECH_INPUT_LENGTH)
                    .coerceAtLeast(200)
                val chunks = splitTextForSpeech(trimmed, maxLen)
                if (chunks.isEmpty()) return

                for ((index, chunk) in chunks.withIndex()) {
                    val utteranceId = UUID.randomUUID().toString()
                    val queueMode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                    speakSingleUtterance(
                        engine = engine,
                        speakToken = myToken,
                        text = chunk,
                        queueMode = queueMode,
                        utteranceId = utteranceId,
                        onStart = if (index == 0) onPlaybackStarted else null,
                    )
                }
            } finally {
                synchronized(lock) {
                    if (activeSpeakToken == myToken) {
                        activeSpeakToken = 0L
                    }
                }
            }
        }
    }

    override fun stop() {
        val engine = synchronized(lock) {
            activeSpeakToken = 0L
            tts
        }
        runCatching { engine?.stop() }
        val iterator = pendingUtterances.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            entry.value.done.cancel(CancellationException("Android TTS stopped"))
            iterator.remove()
        }
    }

    override fun shutdown() {
        val engineToShutdown: TextToSpeech?
        synchronized(lock) {
            released = true
            initialized = false
            activeSpeakToken = 0L
            initDeferred?.cancel(CancellationException("Android TTS shut down"))
            initDeferred = null
            engineToShutdown = tts
            tts = null
        }
        stop()
        runCatching { engineToShutdown?.shutdown() }
    }

    private fun stopIfActiveToken(token: Long) {
        val engineToStop = synchronized(lock) {
            if (activeSpeakToken == token) {
                activeSpeakToken = 0L
                tts
            } else {
                null
            }
        }
        if (engineToStop != null) {
            runCatching { engineToStop.stop() }
        }
        val iterator = pendingUtterances.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.speakToken == token) {
                entry.value.done.cancel(CancellationException("TTS utterance cancelled"))
                iterator.remove()
            }
        }
    }

    private suspend fun ensureInitialized(): TextToSpeech? {
        val deferred = synchronized(lock) {
            if (released) return null
            if (initialized && tts != null) return tts
            initDeferred?.let { return@synchronized it }

            val newDeferred = CompletableDeferred<Boolean>()
            initDeferred = newDeferred

            var createdEngine: TextToSpeech? = null
            createdEngine = TextToSpeech(appContext) { status ->
                val success = status == TextToSpeech.SUCCESS
                synchronized(lock) {
                    if (released) {
                        runCatching { createdEngine?.shutdown() }
                        newDeferred.complete(false)
                    } else if (success) {
                        initialized = true
                        createdEngine?.let { availableLocalVoiceNames = extractLocalVoiceNames(it) }
                        newDeferred.complete(true)
                    } else {
                        initialized = false
                        initDeferred = null
                        tts = null
                        runCatching { createdEngine?.shutdown() }
                        newDeferred.complete(false)
                    }
                }
            }

            createdEngine.setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId == null) return
                        pendingUtterances[utteranceId]?.fireOnStartOnce()
                    }

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == null) return
                        pendingUtterances.remove(utteranceId)?.done?.complete(Unit)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == null) return
                        pendingUtterances.remove(utteranceId)?.done?.completeExceptionally(
                            TtsException(message = "Android TextToSpeech playback error"),
                        )
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId == null) return
                        pendingUtterances.remove(utteranceId)?.done?.completeExceptionally(
                            TtsException(message = "Android TextToSpeech playback error ($errorCode)"),
                        )
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId == null) return
                        pendingUtterances.remove(utteranceId)?.done?.cancel(
                            CancellationException("Android TextToSpeech utterance stopped"),
                        )
                    }
                },
            )

            tts = createdEngine
            newDeferred
        }

        val ready = withTimeoutOrNull(INIT_TIMEOUT_MS) {
            deferred.await()
        } ?: false

        if (!ready) {
            synchronized(lock) {
                if (!initialized) {
                    initDeferred = null
                    runCatching { tts?.shutdown() }
                    tts = null
                }
            }
            return null
        }

        val activeEngine = synchronized(lock) { if (!released && initialized) tts else null }
        if (activeEngine != null && availableLocalVoiceNames.isEmpty()) {
            availableLocalVoiceNames = extractLocalVoiceNames(activeEngine)
        }
        return activeEngine
    }

    private fun extractLocalVoiceNames(engine: TextToSpeech): List<String> {
        val rawVoices = runCatching { engine.voices }.getOrNull().orEmpty()
        return TtsPlayer.localVoiceNamesFrom(
            TtsPlayer.rankSystemTtsVoices(rawVoices, limit = Int.MAX_VALUE),
        )
    }

    private suspend fun speakSingleUtterance(
        engine: TextToSpeech,
        speakToken: Long,
        text: String,
        queueMode: Int,
        utteranceId: String,
        onStart: (() -> Unit)? = null,
    ) = suspendCancellableCoroutine { continuation ->
        val deferred = CompletableDeferred<Unit>()
        pendingUtterances[utteranceId] = PendingUtterance(
            speakToken = speakToken,
            done = deferred,
            onStart = onStart,
        )

        deferred.invokeOnCompletion { cause ->
            pendingUtterances.remove(utteranceId)
            if (continuation.isCancelled) return@invokeOnCompletion
            if (cause == null) {
                continuation.resume(Unit)
            } else {
                continuation.resumeWithException(cause)
            }
        }

        continuation.invokeOnCancellation {
            pendingUtterances.remove(utteranceId)
            deferred.cancel(CancellationException("TTS utterance cancelled"))
            stopIfActiveToken(speakToken)
        }

        val stillOwner = synchronized(lock) { !released && activeSpeakToken == speakToken }
        if (!stillOwner) {
            pendingUtterances.remove(utteranceId)
            deferred.cancel(CancellationException("TTS utterance superseded"))
            return@suspendCancellableCoroutine
        }

        val speakResult = engine.speak(text, queueMode, null, utteranceId)
        if (speakResult == TextToSpeech.ERROR) {
            pendingUtterances.remove(utteranceId)
            deferred.completeExceptionally(
                TtsException(message = "Android TextToSpeech.speak returned ERROR"),
            )
        }
    }

    companion object {
        private const val INIT_TIMEOUT_MS = 5_000L
        private const val DEFAULT_MAX_SPEECH_INPUT_LENGTH = 3_900
    }
}
