package com.openchamber.ptt.tts

import com.openchamber.ptt.network.OpenChamberHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class TtsException(
    val statusCode: Int? = null,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

@Serializable
data class TtsVoice(
    val id: String,
    val name: String = "",
    @SerialName("display_name") val displayName: String = "",
    val category: String = "",
    val language: String = "",
    @SerialName("language_label") val languageLabel: String = "",
    val gender: String = "",
    val accent: String = "",
    val style: String = "",
    val pitch: String = "",
    val description: String = "",
) {
    val label: String
        get() = displayName.ifBlank { name.ifBlank { id } }
}

@Serializable
data class VoiceCatalog(
    @SerialName("default_voice") val defaultVoice: String = TtsClient.DEFAULT_TTS_VOICE,
    val voices: List<TtsVoice> = emptyList(),
)

data class TtsAudio(
    val bytes: ByteArray,
    val contentType: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TtsAudio) return false
        return contentType == other.contentType && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + contentType.hashCode()
        return result
    }
}

data class PreparedSpeechText(
    val text: String,
    val cacheHit: Boolean,
)

data class SynthesizedSpeechAudio(
    val audio: TtsAudio,
    val cacheHit: Boolean,
)

open class TtsClient(
    private val httpClient: OkHttpClient,
    private val json: Json = DefaultJson,
    private val summarizeTimeoutMs: Long = DEFAULT_SUMMARIZE_TIMEOUT_MS,
    private val voicesTimeoutMs: Long = DEFAULT_VOICES_TIMEOUT_MS,
    private val ttsCache: TtsCache? = null,
    private val guestPreviewTimeoutMs: Long = DEFAULT_GUEST_PREVIEW_TIMEOUT_MS,
    private val ttsCallTimeoutMs: Long = DEFAULT_TTS_TIMEOUT_MS,
    private val smallModelCooldownMs: Long = DEFAULT_SMALL_MODEL_COOLDOWN_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val shouldSkipGeminiBridge: (serverUrl: String) -> Boolean = { false },
) {
    internal val ttsHttpClient: OkHttpClient = httpClient.newBuilder()
        .callTimeout(ttsCallTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(ttsCallTimeoutMs, TimeUnit.MILLISECONDS)
        .build()

    internal val guestPreviewHttpClient: OkHttpClient = httpClient.newBuilder()
        .callTimeout(guestPreviewTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(guestPreviewTimeoutMs, TimeUnit.MILLISECONDS)
        .build()

    internal val summarizeHttpClient: OkHttpClient = httpClient.newBuilder()
        .callTimeout(summarizeTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(summarizeTimeoutMs, TimeUnit.MILLISECONDS)
        .build()

    internal val voicesHttpClient: OkHttpClient = httpClient.newBuilder()
        .callTimeout(voicesTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(voicesTimeoutMs, TimeUnit.MILLISECONDS)
        .build()

    private val smallModelCooldownUntilMs = ConcurrentHashMap<String, Long>()

    suspend fun prepareTextForTts(
        serverUrl: String,
        text: String,
        inputMode: TtsInputMode,
        sessionLabel: String? = null,
        detailLevel: SpokenDetailLevel = SpokenDetailLevel.BALANCED,
    ): String = prepareTextForTtsDetailed(
        serverUrl = serverUrl,
        text = text,
        inputMode = inputMode,
        sessionLabel = sessionLabel,
        detailLevel = detailLevel,
    ).text

    open suspend fun prepareTextForTtsDetailed(
        serverUrl: String,
        text: String,
        inputMode: TtsInputMode,
        sessionLabel: String? = null,
        detailLevel: SpokenDetailLevel = SpokenDetailLevel.BALANCED,
    ): PreparedSpeechText {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return PreparedSpeechText(text = "", cacheHit = false)
        return when (inputMode) {
            TtsInputMode.RAW -> PreparedSpeechText(text = trimmed, cacheHit = false)
            TtsInputMode.SANITIZED -> {
                val normalized = normalizeSpokenOutput(trimmed).ifEmpty { trimmed }
                PreparedSpeechText(text = normalized, cacheHit = false)
            }
            TtsInputMode.SUMMARIZED -> {
                if (!shouldTranslateForSpeech(trimmed)) {
                    val normalized = normalizeSpokenOutput(trimmed).ifEmpty { trimmed }
                    return PreparedSpeechText(text = normalized, cacheHit = false)
                }
                val cache = ttsCache
                if (cache != null) {
                    cache.getPreparedText(trimmed, TtsInputMode.SUMMARIZED, detailLevel)?.let { cached ->
                        return PreparedSpeechText(text = cached, cacheHit = true)
                    }
                    val flightKey = "prep:${cache.textCacheKey(trimmed, TtsInputMode.SUMMARIZED, detailLevel)}"
                    cache.singleFlight(flightKey) {
                        cache.getPreparedText(trimmed, TtsInputMode.SUMMARIZED, detailLevel)?.let { cached ->
                            return@singleFlight PreparedSpeechText(text = cached, cacheHit = true)
                        }
                        val translated = summarizeForSpeech(
                            serverUrl = serverUrl,
                            text = trimmed,
                            sessionLabel = sessionLabel,
                            detailLevel = detailLevel,
                        )
                        if (translated != null) {
                            val normalized = normalizeSpokenOutput(translated).ifEmpty { trimmed }
                            cache.putPreparedText(trimmed, TtsInputMode.SUMMARIZED, detailLevel, normalized)
                            PreparedSpeechText(text = normalized, cacheHit = false)
                        } else {
                            // Do not poison SUMMARIZED cache with local fallback on transient error.
                            PreparedSpeechText(
                                text = normalizeSpokenOutput(trimmed).ifEmpty { trimmed },
                                cacheHit = false,
                            )
                        }
                    }
                } else {
                    val translated = summarizeForSpeech(
                        serverUrl = serverUrl,
                        text = trimmed,
                        sessionLabel = sessionLabel,
                        detailLevel = detailLevel,
                    )
                    if (translated != null) {
                        PreparedSpeechText(
                            text = normalizeSpokenOutput(translated).ifEmpty { trimmed },
                            cacheHit = false,
                        )
                    } else {
                        PreparedSpeechText(
                            text = normalizeSpokenOutput(trimmed).ifEmpty { trimmed },
                            cacheHit = false,
                        )
                    }
                }
            }
        }
    }

    suspend fun summarizeForSpeech(
        serverUrl: String,
        text: String,
        sessionLabel: String? = null,
        detailLevel: SpokenDetailLevel = SpokenDetailLevel.BALANCED,
    ): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null

        val baseUrl = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        val cooldownUntil = smallModelCooldownUntilMs[baseUrl] ?: 0L
        if (cooldownUntil > clockMs()) {
            return null
        }

        val cleanLabel = sessionLabel?.trim()?.takeIf { it.isNotEmpty() }
        val prompt = if (cleanLabel != null) {
            "Session: $cleanLabel\n\nAssistant reply:\n$trimmed"
        } else {
            trimmed
        }

        val payload = json.encodeToString(
            SmallModelGenerateRequest(
                prompt = prompt,
                system = buildSpokenSystemPrompt(detailLevel),
            ),
        )
        val request = OpenChamberHttp.omitDirectoryHeaders(
            Request.Builder()
                .url("$baseUrl$SMALL_MODEL_GENERATE_PATH")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json"),
        ).build()

        return try {
            val response = executeBytes(summarizeHttpClient, request, "summarizing text for TTS")
            if (response.statusCode == 401) {
                throw TtsException(statusCode = 401, message = "Unauthorized summarizing text for TTS")
            }
            if (response.statusCode == 404 || response.statusCode in 500..599) {
                markSmallModelCooldown(baseUrl)
                return null
            }
            if (response.statusCode !in 200..299 || response.bytes.isEmpty()) {
                return null
            }
            val bodyText = response.bytes.toString(Charsets.UTF_8).trim()
            if (bodyText.isEmpty()) return null
            val obj = runCatching { json.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
                ?: return null
            val generated = obj.stringOrNull("text")?.trim()?.takeIf { it.isNotEmpty() }
            if (generated != null) {
                smallModelCooldownUntilMs.remove(baseUrl)
            }
            generated
        } catch (ce: CancellationException) {
            throw ce
        } catch (te: TtsException) {
            if (te.statusCode == 401) throw te
            if (isTimeoutError(te)) {
                markSmallModelCooldown(baseUrl)
            }
            null
        } catch (t: Throwable) {
            if (isTimeoutError(t)) {
                markSmallModelCooldown(baseUrl)
            }
            null
        }
    }

    private fun markSmallModelCooldown(baseUrl: String) {
        if (smallModelCooldownMs > 0L) {
            smallModelCooldownUntilMs[baseUrl] = clockMs() + smallModelCooldownMs
        }
    }

    private fun isTimeoutError(t: Throwable): Boolean {
        if (t is InterruptedIOException || t.cause is InterruptedIOException) return true
        val msg = t.message.orEmpty()
        val causeMsg = t.cause?.message.orEmpty()
        return msg.contains("timeout", ignoreCase = true) ||
            msg.contains("timed out", ignoreCase = true) ||
            causeMsg.contains("timeout", ignoreCase = true) ||
            causeMsg.contains("timed out", ignoreCase = true)
    }

    /**
     * Local, zero-latency plain-text sanitizer replacing the retired `/api/text/summarize` (410) endpoint.
     */
    suspend fun sanitizeForTts(
        @Suppress("UNUSED_PARAMETER") serverUrl: String,
        text: String,
    ): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        return normalizeSpokenOutput(trimmed).ifEmpty { trimmed }
    }

    suspend fun fetchVoices(
        serverUrl: String,
        category: String = "featured",
    ): VoiceCatalog {
        val baseUrl = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        val payload = json.encodeToString(
            GuestServiceRequest(
                method = "GET",
                path = VOICES_PATH,
                query = mapOf("category" to category),
            ),
        )
        val request = OpenChamberHttp.omitDirectoryHeaders(
            Request.Builder()
                .url("$baseUrl$GUEST_TTS_SERVICE_REQUEST_PATH")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json"),
        ).build()

        val response = executeBytes(voicesHttpClient, request, "fetching TTS voices")
        if (response.statusCode !in 200..299 || response.bytes.isEmpty()) {
            throw TtsException(
                statusCode = response.statusCode,
                message = "Failed to fetch voices (${response.statusCode})",
            )
        }

        val wrapperText = response.bytes.toString(Charsets.UTF_8)
        val wrapperObj = runCatching { json.parseToJsonElement(wrapperText) as? JsonObject }.getOrNull()
            ?: throw TtsException(statusCode = response.statusCode, message = "Invalid voices response")
        val innerStatus = wrapperObj["status"]?.jsonPrimitive?.intOrNull ?: response.statusCode
        val safeInnerStatus = mapInnerGuestStatusCode(innerStatus)
        val innerBody = wrapperObj.stringOrNull("body")
            ?: throw TtsException(statusCode = safeInnerStatus, message = "Missing voices payload")

        if (innerStatus !in 200..299) {
            throw TtsException(statusCode = safeInnerStatus, message = "TTS bridge voices error ($innerStatus)")
        }

        return runCatching { json.decodeFromString<VoiceCatalog>(innerBody) }
            .getOrElse { err ->
                throw TtsException(statusCode = safeInnerStatus, message = "Invalid voices JSON: ${err.message}", cause = err)
            }
    }

    suspend fun synthesizeWithEngine(
        serverUrl: String,
        text: String,
        voice: String = DEFAULT_TTS_VOICE,
        engine: TtsEngine,
        kokoroSpeakerId: Int? = null,
    ): TtsAudio = synthesizeWithEngineDetailed(
        serverUrl = serverUrl,
        text = text,
        voice = voice,
        engine = engine,
        kokoroSpeakerId = kokoroSpeakerId,
    ).audio

    open suspend fun synthesizeWithEngineDetailed(
        serverUrl: String,
        text: String,
        voice: String = DEFAULT_TTS_VOICE,
        engine: TtsEngine,
        kokoroSpeakerId: Int? = null,
    ): SynthesizedSpeechAudio {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            throw TtsException(message = "Cannot synthesize empty text")
        }
        if (engine == TtsEngine.MLKIT_GENAI) {
            throw TtsException(message = "MLKIT_GENAI is handled locally by TtsPlayer")
        }
        if (engine == TtsEngine.ANDROID_SYSTEM) {
            throw TtsException(message = "ANDROID_SYSTEM is handled locally by TtsPlayer")
        }
        val baseUrl = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        val chosenVoice = voice.trim().ifEmpty { DEFAULT_TTS_VOICE }
        val cache = ttsCache
        if (cache != null) {
            val cacheKey = cache.audioCacheKey(
                serverUrl = baseUrl,
                engine = engine,
                voice = chosenVoice,
                spokenText = trimmed,
                speed = DEFAULT_TTS_SPEED,
                kokoroSpeakerId = kokoroSpeakerId,
            )
            cache.getAudio(cacheKey)?.let { hit ->
                return SynthesizedSpeechAudio(audio = hit, cacheHit = true)
            }
            return cache.singleFlight("audio:$cacheKey") {
                cache.getAudio(cacheKey)?.let { hit ->
                    return@singleFlight SynthesizedSpeechAudio(audio = hit, cacheHit = true)
                }
                val audio = synthesizeUncached(
                    baseUrl = baseUrl,
                    text = trimmed,
                    voice = chosenVoice,
                    engine = engine,
                    kokoroSpeakerId = kokoroSpeakerId,
                )
                cache.putAudio(cacheKey, audio)
                SynthesizedSpeechAudio(audio = audio, cacheHit = false)
            }
        }
        val audio = synthesizeUncached(
            baseUrl = baseUrl,
            text = trimmed,
            voice = chosenVoice,
            engine = engine,
            kokoroSpeakerId = kokoroSpeakerId,
        )
        return SynthesizedSpeechAudio(audio = audio, cacheHit = false)
    }

    private suspend fun synthesizeUncached(
        baseUrl: String,
        text: String,
        voice: String,
        engine: TtsEngine,
        kokoroSpeakerId: Int?,
    ): TtsAudio = when (engine) {
        TtsEngine.GEMINI_BRIDGE -> {
            if (shouldSkipGeminiBridge(baseUrl)) {
                throw TtsException(
                    statusCode = 503,
                    message = "Gemini TTS bridge is unavailable on this server",
                )
            }
            requestPrimaryTts(baseUrl, text, voice).getOrThrow()
        }
        TtsEngine.LOCAL_KOKORO -> requestKokoroFallbackTts(baseUrl, text, kokoroSpeakerId)
        TtsEngine.OPENAI_CLOUD -> requestOpenAiCloudTts(baseUrl, text, voice)
        TtsEngine.MLKIT_GENAI -> throw TtsException(message = "MLKIT_GENAI is handled locally by TtsPlayer")
        TtsEngine.ANDROID_SYSTEM -> throw TtsException(message = "ANDROID_SYSTEM is handled locally by TtsPlayer")
    }

    private suspend fun requestPrimaryTts(
        baseUrl: String,
        text: String,
        voice: String,
    ): Result<TtsAudio> {
        val chunks = splitTextForSpeech(text, GEMINI_PREVIEW_CHUNK_MAX_CHARS)
            .ifEmpty { listOf(text) }
        return try {
            if (chunks.size == 1) {
                Result.success(requestSingleGeminiPreviewChunk(baseUrl, chunks.first(), voice))
            } else {
                val wavChunks = ArrayList<WavAudio>(chunks.size)
                for (chunk in chunks) {
                    val audio = requestSingleGeminiPreviewChunk(baseUrl, chunk, voice)
                    val wav = try {
                        WavParser.parse(audio.bytes)
                    } catch (e: WavParseException) {
                        throw TtsException(
                            message = "Gemini TTS bridge returned non-WAV audio for chunked reply: ${e.message}",
                            cause = e,
                        )
                    }
                    wavChunks += wav
                }
                val combined = WavParser.concatenate(wavChunks)
                Result.success(
                    TtsAudio(
                        bytes = WavParser.encode(combined),
                        contentType = DEFAULT_AUDIO_CONTENT_TYPE,
                    ),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (te: TtsException) {
            Result.failure(te)
        } catch (t: Throwable) {
            Result.failure(
                TtsException(
                    message = t.message?.takeIf { it.isNotBlank() } ?: "Gemini TTS bridge failed",
                    cause = t,
                ),
            )
        }
    }

    private suspend fun requestSingleGeminiPreviewChunk(
        baseUrl: String,
        chunkText: String,
        voice: String,
    ): TtsAudio {
        val previewBody = json.encodeToString(
            GeminiPreviewRequest(
                voice = voice,
                input = chunkText,
                speed = DEFAULT_TTS_SPEED,
            ),
        )
        val guestPayload = json.encodeToString(
            GuestServiceRequest(
                method = "POST",
                path = PREVIEW_PATH,
                body = previewBody,
            ),
        )
        val request = OpenChamberHttp.omitDirectoryHeaders(
            Request.Builder()
                .url("$baseUrl$GUEST_TTS_SERVICE_REQUEST_PATH")
                .post(guestPayload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json"),
        ).build()

        val response = executeBytes(guestPreviewHttpClient, request, "synthesizing Gemini TTS preview")
        if (response.statusCode !in 200..299) {
            throw TtsException(
                statusCode = response.statusCode,
                message = "Gemini TTS bridge failed (${response.statusCode})",
            )
        }
        if (response.bytes.isEmpty()) {
            throw TtsException(
                statusCode = response.statusCode,
                message = "Gemini TTS bridge returned an empty response",
            )
        }
        val wrapperText = response.bytes.toString(Charsets.UTF_8)
        val wrapperObj = runCatching { json.parseToJsonElement(wrapperText) as? JsonObject }.getOrNull()
            ?: throw TtsException(statusCode = response.statusCode, message = "Invalid Gemini TTS bridge response")
        val innerStatus = wrapperObj["status"]?.jsonPrimitive?.intOrNull ?: response.statusCode
        val safeInnerStatus = mapInnerGuestStatusCode(innerStatus)
        val innerBody = wrapperObj.stringOrNull("body")
        if (innerStatus !in 200..299) {
            val detail = extractBridgeErrorMessage(innerBody)
            throw TtsException(
                statusCode = safeInnerStatus,
                message = detail ?: "Gemini TTS bridge error ($innerStatus)",
            )
        }
        if (innerBody.isNullOrBlank()) {
            throw TtsException(statusCode = safeInnerStatus, message = "Missing Gemini TTS bridge audio payload")
        }
        val innerObj = runCatching { json.parseToJsonElement(innerBody) as? JsonObject }.getOrNull()
            ?: throw TtsException(statusCode = safeInnerStatus, message = "Invalid Gemini TTS preview JSON")
        val audioBase64 = innerObj.stringOrNull("audioBase64")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw TtsException(statusCode = safeInnerStatus, message = "Gemini TTS bridge returned empty audioBase64")
        val decodedBytes = runCatching { Base64.getDecoder().decode(audioBase64) }.getOrElse { err ->
            throw TtsException(
                statusCode = safeInnerStatus,
                message = "Invalid base64 audio from Gemini TTS bridge: ${err.message}",
                cause = err,
            )
        }
        if (decodedBytes.isEmpty()) {
            throw TtsException(statusCode = safeInnerStatus, message = "Gemini TTS bridge returned empty audio")
        }
        val contentType = innerObj.stringOrNull("contentType")
            ?.substringBefore(';')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: innerObj.stringOrNull("mimeType")
                ?.substringBefore(';')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_AUDIO_CONTENT_TYPE
        return TtsAudio(bytes = decodedBytes, contentType = contentType)
    }

    private fun extractBridgeErrorMessage(innerBody: String?): String? {
        val trimmed = innerBody?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
        val msg = obj?.stringOrNull("error") ?: obj?.stringOrNull("message")
        return msg?.trim()?.takeIf { it.isNotEmpty() }
            ?: trimmed.takeIf { !trimmed.startsWith("{") }
    }

    // Never surface inner guest-service 401/403 as OpenChamber session expiry (outer HTTP already authenticated).
    private fun mapInnerGuestStatusCode(innerStatus: Int): Int =
        if (innerStatus == 401 || innerStatus == 403) 502 else innerStatus

    private suspend fun requestOpenAiCloudTts(
        baseUrl: String,
        text: String,
        voice: String,
    ): TtsAudio {
        val openAiVoice = normalizeOpenAiVoice(voice)
        val payload = json.encodeToString(
            OpenAiSpeakRequest(
                text = text,
                voice = openAiVoice,
                model = DEFAULT_OPENAI_MODEL,
                speed = DEFAULT_TTS_SPEED,
            ),
        )
        val request = OpenChamberHttp.omitDirectoryHeaders(
            Request.Builder()
                .url("$baseUrl$TTS_SPEAK_PATH")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", AUDIO_ACCEPT_HEADER),
        ).build()

        val response = executeBytes(ttsHttpClient, request, "synthesizing OpenAI Cloud TTS")
        if (response.statusCode !in 200..299) {
            throw TtsException(
                statusCode = response.statusCode,
                message = "OpenAI Cloud TTS failed (${response.statusCode})",
            )
        }
        if (response.bytes.isEmpty()) {
            throw TtsException(
                statusCode = response.statusCode,
                message = "OpenAI Cloud TTS returned an empty audio body",
            )
        }
        return TtsAudio(
            bytes = response.bytes,
            contentType = response.contentType ?: "audio/mpeg",
        )
    }

    private suspend fun requestKokoroFallbackTts(
        baseUrl: String,
        text: String,
        speakerId: Int? = null,
    ): TtsAudio {
        val payload = buildJsonObject {
            put("text", text)
            if (speakerId != null) {
                put("speakerId", speakerId)
            }
            put("speed", DEFAULT_TTS_SPEED)
        }.toString()
        val request = OpenChamberHttp.omitDirectoryHeaders(
            Request.Builder()
                .url("$baseUrl$KOKORO_SPEAK_PATH")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", AUDIO_ACCEPT_HEADER),
        ).build()

        val response = executeBytes(ttsHttpClient, request, "synthesizing Kokoro fallback TTS")
        if (response.statusCode !in 200..299) {
            throw TtsException(
                statusCode = response.statusCode,
                message = "Kokoro TTS failed (${response.statusCode})",
            )
        }
        if (response.bytes.isEmpty()) {
            throw TtsException(
                statusCode = response.statusCode,
                message = "Kokoro TTS returned an empty audio body",
            )
        }
        return TtsAudio(
            bytes = response.bytes,
            contentType = response.contentType ?: DEFAULT_AUDIO_CONTENT_TYPE,
        )
    }

    private suspend fun executeBytes(
        client: OkHttpClient,
        request: Request,
        action: String,
    ): HttpBytesResponse = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation {
            call.cancel()
        }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    continuation.resumeWithException(
                        TtsException(message = "Network error $action: ${e.message}", cause = e),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            val bytes = resp.body?.bytes() ?: ByteArray(0)
                            val contentType = resp.header("Content-Type")
                                ?.substringBefore(';')
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                            if (!continuation.isCancelled) {
                                continuation.resume(
                                    HttpBytesResponse(
                                        statusCode = resp.code,
                                        bytes = bytes,
                                        contentType = contentType,
                                    ),
                                )
                            }
                        }
                    } catch (e: IOException) {
                        if (!continuation.isCancelled) {
                            continuation.resumeWithException(
                                TtsException(message = "Error reading response $action: ${e.message}", cause = e),
                            )
                        }
                    }
                }
            },
        )
    }

    private data class HttpBytesResponse(
        val statusCode: Int,
        val bytes: ByteArray,
        val contentType: String?,
    )

    @Serializable
    private data class GuestServiceRequest(
        val method: String,
        val path: String,
        val query: Map<String, String> = emptyMap(),
        val body: String? = null,
    )

    @Serializable
    private data class GeminiPreviewRequest(
        val voice: String,
        val input: String,
        val speed: Double = DEFAULT_TTS_SPEED,
    )

    @Serializable
    private data class SmallModelGenerateRequest(
        val prompt: String,
        val system: String,
    )

    @Serializable
    private data class OpenAiSpeakRequest(
        val text: String,
        val voice: String = DEFAULT_OPENAI_VOICE,
        val model: String = DEFAULT_OPENAI_MODEL,
        val speed: Double = DEFAULT_TTS_SPEED,
    )

    companion object {
        const val SMALL_MODEL_GENERATE_PATH = OpenChamberHttp.SMALL_MODEL_GENERATE_PATH
        const val TTS_SPEAK_PATH = "/api/tts/speak"
        const val KOKORO_SPEAK_PATH = "/api/dictation/tts/speak"
        const val GUEST_TTS_SERVICE_REQUEST_PATH = "/api/guests/gemini-tts-bridge/service/request"
        const val VOICES_PATH = "/v1/audio/voices"
        const val PREVIEW_PATH = "/preview"

        const val TTS_SUMMARIZE_MIN_CHARS = 180
        const val GEMINI_PREVIEW_CHUNK_MAX_CHARS = 1_200

        fun buildSpokenSystemPrompt(detailLevel: SpokenDetailLevel): String {
            val abstractionGuidance = when (detailLevel) {
                SpokenDetailLevel.ESSENTIALS ->
                    "Abstraction level — Essentials: Target 2 to 5 concise sentences unless listing actionable user choices: preserve EVERY actionable decision, choice/option, blocker, caveat, and closing question, " +
                        "while summarizing informational benchmark/reference tables into a one-sentence takeaway without per-row metrics, citation domains, filenames, class names, hex codes, API routes, or protocol internals. " +
                        "Only ask a closing question if the original reply asks one."
                SpokenDetailLevel.BALANCED ->
                    "Abstraction level — Balanced: Cover every outcome, option, tradeoff, caveat, and closing question, " +
                        "naming key files or components with spoken extensions (for example, 'docker-compose dot yml', never full directory prefixes) and omitting opaque commit SHAs, lockfile digests, UUIDs, and session IDs."
                SpokenDetailLevel.DETAILED ->
                    "Abstraction level — Detailed: Deliver a thorough technical briefing for the ear—walk through all options, behaviors, state/method/endpoint roles, " +
                        "metrics, error details, and edge cases in logical order, translating tables and code into clear spoken explanations (refer to hex codes, SHAs, digests, and IDs by meaning rather than spelling them character-by-character, and drop boilerplate home-directory prefixes)."
            }
            return "You are a written-to-spoken translator for a software engineer working eyes-free with no screen access. " +
                "NEVER omit actionable user options, choices, questions, warnings, caveats, or key outcomes (distinguish user choices from informational reference tables). " +
                "Translate markdown, tables, bullet lists, URLs, and code into natural spoken prose in the same language as the reply.\n" +
                "UI blocks & tables:\n" +
                "- Treat fenced `openui-lang` blocks as visual cards, steps, charts, and tables: speak ONLY the domain titles, steps, and data rows inside them (count data rows, never header columns as options); NEVER narrate DSL container primitives (`Stack`, `Card`, `Steps`, `Table`, `BarChart`, `Series`, `Callout`, `row`, or tone arguments like `success`/`warning`/`info`/`error`).\n" +
                "- When a table column header lists alternate triggers or aliases (for example `2x Tap or NEXT` and `3x Tap, PREV, or X`), state that mapping once up front before reading the rows, and keep state-level metadata columns (such as earcons) bound to the state itself rather than inventing per-action side effects.\n" +
                "Spoken phrasing rules:\n" +
                "- Never speak literal separator names like 'underscore', 'dash', or 'slash' chains: " +
                "turn `SEND_GRACE` into 'Send Grace', `my-service-v2` into 'my service v2', `worker_pool_01` into 'worker pool 01', " +
                "and `src/auth/AuthService.kt` into 'AuthService dot kt under src auth'.\n" +
                "- Expand shorthands cleanly: say 'single tap', 'double tap', 'triple tap' (never 'one times tap'), 'or' for `/` between triggers (never 'for'), 'Previous' (never 'Prev'), 'undoes' (never 'undos'), '2025 to 2026' for ranges, and 'reduced by' vs 'down to' accurately.\n" +
                "- Never read hex codes, commit SHAs, SHA-256 digests, UUIDs, or opaque session IDs aloud—refer to them by meaning ('the PLAY opcode', 'updated digest', 'the explore task') unless comparing two exact hashes is the main subject; keep 4-digit port numbers as normal numbers ('port 8080') and turn HTTP codes into speech ('four oh one unauthorized').\n" +
                "- Cite URLs by source or bare domain only ('on granda dot org', 'on arXiv'), and paraphrase CLI commands/loopback URLs ('with the server flag on localhost port 3000') without raw `http://` or `--`.\n" +
                "- Use commas, periods, double dashes (--), ellipses (...), and sparing ALL CAPS on critical status words for pacing. Never output markdown syntax, bullet characters, backticks, bracketed/angle-bracket audio tags, SSML, or IPA.\n" +
                abstractionGuidance
        }

        val SUMMARIZE_SYSTEM_PROMPT: String = buildSpokenSystemPrompt(SpokenDetailLevel.BALANCED)

        internal fun shouldTranslateForSpeech(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed.length >= TTS_SUMMARIZE_MIN_CHARS) return true
            return trimmed.contains("```") ||
                trimmed.contains('`') ||
                trimmed.contains("http://") ||
                trimmed.contains("https://") ||
                trimmed.contains("](") ||
                MARKDOWN_LINE_REGEX.containsMatchIn(trimmed) ||
                PATH_LIKE_REGEX.containsMatchIn(trimmed)
        }

        internal fun normalizeSpokenOutput(text: String): String {
            return text
                .replace(Regex("""\[([^\]]+)]\(([^)]+)\)"""), "$1")
                .replace(Regex("""\[\s*(?:short|medium|long)?\s*pause\s*]""", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("""<\s*/?\s*(?:(?:short|medium|long)?\s*pause|sigh|laugh|gasp|uhm|break\b[^>]*)\s*>""", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("""https?://"""), "")
                .replace("```", " ")
                .replace("`", "")
                .replace("**", "")
                .replace("__", "")
                .replace(Regex("""(?m)^\s{0,3}#{1,6}\s+"""), "")
                .replace(Regex("""(?m)^\s*[-*+]\s+"""), "")
                .replace(Regex("""(?<!\*)\*([^*\n]+?)\*(?!\*)"""), "$1")
                .replace(Regex("""(?<=[\p{L}\p{N}])_(?=[\p{L}\p{N}])"""), " ")
                .replace(Regex("""(?<=[\p{L}\p{N})])\h*\n+\s*"""), ". ")
                .replace(Regex("""\h+([.!?,;:])"""), "$1")
                .replace(Regex("""\s+"""), " ")
                .trim()
        }

        private val MARKDOWN_LINE_REGEX = Regex("""(?m)^\s*(?:#{1,6}\s+|[-*+]\s+|\d+\.\s+|\|.+\|)""")
        private val PATH_LIKE_REGEX = Regex("""(?:^|\s)(?:~?/|[\w.-]+/[\w./-]+)""")
        const val DEFAULT_TTS_VOICE = "Kore"
        const val DEFAULT_OPENAI_VOICE = VoicePipelineDefaults.DEFAULT_OPENAI_VOICE
        const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini-tts"
        const val DEFAULT_TTS_SPEED = 1.0
        private val OPENAI_VOICES = setOf(
            "alloy", "ash", "ballad", "coral", "echo", "fable",
            "nova", "onyx", "sage", "shimmer", "verse", "marin", "cedar",
        )

        internal fun normalizeOpenAiVoiceOrNull(voice: String?): String? {
            val normalized = voice?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            return normalized.takeIf { it in OPENAI_VOICES }
        }

        internal fun normalizeOpenAiVoice(voice: String): String =
            normalizeOpenAiVoiceOrNull(voice) ?: DEFAULT_OPENAI_VOICE

        const val DEFAULT_TTS_TIMEOUT_MS = 20_000L
        const val DEFAULT_GUEST_PREVIEW_TIMEOUT_MS = 15_000L
        const val DEFAULT_SUMMARIZE_TIMEOUT_MS = 6_000L
        const val DEFAULT_SMALL_MODEL_COOLDOWN_MS = 60_000L
        const val DEFAULT_VOICES_TIMEOUT_MS = 12_000L

        private const val DEFAULT_AUDIO_CONTENT_TYPE = "audio/wav"
        private const val AUDIO_ACCEPT_HEADER = "audio/wav, audio/*;q=0.9, application/octet-stream;q=0.8"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val DefaultJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            isLenient = true
        }
    }
}

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull
