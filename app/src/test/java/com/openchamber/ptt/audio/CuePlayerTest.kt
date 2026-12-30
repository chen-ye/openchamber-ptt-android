package com.openchamber.ptt.audio

import com.openchamber.ptt.logging.VoiceUxLogger
import com.openchamber.ptt.network.OpenChamberHttp
import com.openchamber.ptt.tts.AudioCueMode
import com.openchamber.ptt.tts.PcmTrackPlayer
import com.openchamber.ptt.tts.RoleVoiceProfileMap
import com.openchamber.ptt.tts.SystemTtsSpeaker
import com.openchamber.ptt.tts.TtsAudio
import com.openchamber.ptt.tts.TtsCache
import com.openchamber.ptt.tts.TtsClient
import com.openchamber.ptt.tts.TtsEngine
import com.openchamber.ptt.tts.TtsEngineOption
import com.openchamber.ptt.tts.TtsInputMode
import com.openchamber.ptt.tts.TtsPlaybackResult
import com.openchamber.ptt.tts.TtsPlayer
import com.openchamber.ptt.tts.WavAudio
import com.openchamber.ptt.tts.WavParserTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CuePlayerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun wrapGeminiPreview(wavBytes: ByteArray): String {
        val b64 = java.util.Base64.getEncoder().encodeToString(wavBytes)
        val inner = """{"audioBase64":"$b64","contentType":"audio/wav"}"""
        return """{"status":200,"body":"${inner.replace("\"", "\\\"")}"}"""
    }

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `VocalCuePackWarmer warms all 19 phrases with VoiceRole CUE distinct voice and skips cached phrases on re-run`() =
        runTest {
            val synthesizedVoices = CopyOnWriteArrayList<String>()
            val synthesizedTexts = CopyOnWriteArrayList<String>()
            val requestCount = AtomicInteger(0)
            val wavBytes = WavParserTest.buildStandardWav(
                sampleRate = 24_000,
                channels = 1,
                bitsPerSample = 16,
                pcm = byteArrayOf(0x11, 0x22, 0x33, 0x44),
            )
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestCount.incrementAndGet()
                    val outer = request.body.readUtf8()
                    val innerEscaped = Regex(""""body":"((?:\\.|[^"\\])*)"""").find(outer)?.groupValues?.get(1).orEmpty()
                    val inner = innerEscaped.replace("\\\"", "\"").replace("\\\\", "\\")
                    val voice = Regex(""""voice":"([^"]+)"""").find(inner)?.groupValues?.get(1).orEmpty()
                    val text = Regex(""""input":"([^"]+)"""").find(inner)?.groupValues?.get(1).orEmpty()
                    synthesizedVoices += voice
                    synthesizedTexts += text
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(wrapGeminiPreview(wavBytes))
                }
            }

            val cache = TtsCache(tempFolder.newFolder("cue_warm_cache"))
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
                val warmer = VocalCuePackWarmer(
                    scope = this,
                    ttsClient = client,
                    ttsCache = cache,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = Dispatchers.Unconfined,
                )

                assertEquals(19, VocalCueCatalog.ALL_PHRASES.size)
                warmer.warmIfNeeded()

                assertEquals(19, requestCount.get())
                assertTrue(synthesizedVoices.all { it == "Zephyr" })
                assertEquals(VocalCueCatalog.ALL_PHRASES.toSet(), synthesizedTexts.toSet())
                assertEquals(19, warmer.state.value.warmedCount)
                assertEquals(19, warmer.state.value.totalCount)
                assertFalse(warmer.state.value.isWarming)
                assertEquals(TtsEngine.GEMINI_BRIDGE, warmer.state.value.engine)
                assertEquals("Zephyr", warmer.state.value.voiceId)

                // Second run hits cache completely -> 0 extra HTTP requests
                warmer.warmIfNeeded()
                assertEquals(19, requestCount.get())
                assertEquals(19, warmer.state.value.warmedCount)
                assertFalse(warmer.state.value.isWarming)
            } finally {
                cache.close()
            }
        }

    @Test
    fun `live-mic guard forces non-verbal earcons for REC_START MAX_DURATION_WARNING and PERMISSION_NEEDED even in VOCAL mode`() =
        runTest {
            val wavBytes = WavParserTest.buildStandardWav(
                sampleRate = 24_000,
                channels = 1,
                bitsPerSample = 16,
                pcm = byteArrayOf(0x01, 0x02, 0x03, 0x04),
            )
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/wav")
                        .setBody(Buffer().write(wavBytes))
            }

            val cache = TtsCache(tempFolder.newFolder("cue_guard_cache"))
            val playedEarcons = CopyOnWriteArrayList<Earcon>()
            val playedCustomClips = CopyOnWriteArrayList<String?>()
            val earconLatch = CountDownLatch(3)
            val earconPlayer = EarconPlayer(
                context = null,
                clipObserver = { earcon, _ ->
                    playedEarcons += earcon
                    earconLatch.countDown()
                },
                customClipObserver = { tag, _, _ ->
                    playedCustomClips += tag
                },
            )
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
                val warmer = VocalCuePackWarmer(
                    scope = this,
                    ttsClient = client,
                    ttsCache = cache,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.VOCAL },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = Dispatchers.Unconfined,
                )
                warmer.warmIfNeeded()

                val cuePlayer = CuePlayer(
                    scope = this,
                    earconPlayer = earconPlayer,
                    ttsCache = cache,
                    warmer = warmer,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.VOCAL },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = Dispatchers.Unconfined,
                )

                cuePlayer.play(CueEvent.REC_START)
                cuePlayer.play(CueEvent.MAX_DURATION_WARNING)
                cuePlayer.play(CueEvent.PERMISSION_NEEDED)

                assertTrue(earconLatch.await(10, TimeUnit.SECONDS))
                assertEquals(
                    listOf(Earcon.REC_START, Earcon.STAGED_PAUSE, Earcon.PERMISSION_NEEDED),
                    playedEarcons.toList(),
                )
                assertTrue(playedCustomClips.isEmpty())
            } finally {
                earconPlayer.release()
                cache.close()
            }
        }

    @Test
    fun `HYBRID vs VOCAL vs TONES dispatch matrix routes tones vocal clips and silent cues accurately`() =
        runTest {
            val wavPcm = byteArrayOf(0x0A, 0x0B, 0x0C, 0x0D)
            val wavBytes = WavParserTest.buildStandardWav(
                sampleRate = 24_000,
                channels = 1,
                bitsPerSample = 16,
                pcm = wavPcm,
            )
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(wrapGeminiPreview(wavBytes))
            }

            val cache = TtsCache(tempFolder.newFolder("cue_matrix_cache"))
            val events = CopyOnWriteArrayList<String>()
            val latchRef = arrayOfNulls<CountDownLatch>(1)
            val earconPlayer = EarconPlayer(
                context = null,
                clipObserver = { earcon, _ ->
                    events += "earcon:${earcon.cueName}"
                    latchRef[0]?.countDown()
                },
                customClipObserver = { tag, clip, _ ->
                    assertArrayEquals(wavPcm, clip.pcmBytes)
                    events += "vocal:$tag"
                    latchRef[0]?.countDown()
                },
            )
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                var activeMode = AudioCueMode.HYBRID
                val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
                val warmer = VocalCuePackWarmer(
                    scope = this,
                    ttsClient = client,
                    ttsCache = cache,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { activeMode },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = Dispatchers.Unconfined,
                )
                warmer.warmIfNeeded()

                val cuePlayer = CuePlayer(
                    scope = this,
                    earconPlayer = earconPlayer,
                    ttsCache = cache,
                    warmer = warmer,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { activeMode },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = Dispatchers.Unconfined,
                )

                // 1. HYBRID: SEND_GRACE -> tone, QUICK_STOP_ACK -> vocal, EMPTY_SPEECH -> vocal, STILL_WORKING -> vocal
                activeMode = AudioCueMode.HYBRID
                latchRef[0] = CountDownLatch(4)
                cuePlayer.play(CueEvent.SEND_GRACE)
                cuePlayer.play(CueEvent.QUICK_STOP_ACK)
                cuePlayer.play(CueEvent.EMPTY_SPEECH)
                cuePlayer.play(CueEvent.STILL_WORKING)
                assertTrue(latchRef[0]!!.await(10, TimeUnit.SECONDS))
                assertEquals(
                    listOf(
                        "earcon:send_grace",
                        "vocal:quick_stop_ack",
                        "vocal:empty_speech",
                        "vocal:still_working",
                    ),
                    events.toList(),
                )
                events.clear()

                // 2. VOCAL: SEND_GRACE -> vocal, QUICK_STOP_ACK -> vocal, EMPTY_SPEECH -> vocal, STILL_WORKING -> vocal
                activeMode = AudioCueMode.VOCAL
                latchRef[0] = CountDownLatch(4)
                cuePlayer.play(CueEvent.SEND_GRACE)
                cuePlayer.play(CueEvent.QUICK_STOP_ACK)
                cuePlayer.play(CueEvent.EMPTY_SPEECH)
                cuePlayer.play(CueEvent.STILL_WORKING)
                assertTrue(latchRef[0]!!.await(10, TimeUnit.SECONDS))
                assertEquals(
                    listOf(
                        "vocal:send_grace",
                        "vocal:quick_stop_ack",
                        "vocal:empty_speech",
                        "vocal:still_working",
                    ),
                    events.toList(),
                )
                events.clear()

                // 3. TONES: QUICK_STOP_ACK & STILL_WORKING & REPLY_PREPARING & READING_REPLY silent,
                // SEND_GRACE -> earcon:send_grace, EMPTY_SPEECH -> earcon:cancel_discard
                activeMode = AudioCueMode.TONES
                latchRef[0] = CountDownLatch(2)
                cuePlayer.play(CueEvent.QUICK_STOP_ACK)
                cuePlayer.play(CueEvent.STILL_WORKING)
                cuePlayer.play(CueEvent.REPLY_PREPARING)
                cuePlayer.play(CueEvent.READING_REPLY)
                cuePlayer.play(CueEvent.SEND_GRACE)
                cuePlayer.play(CueEvent.EMPTY_SPEECH)
                assertTrue(latchRef[0]!!.await(10, TimeUnit.SECONDS))
                assertEquals(
                    listOf("earcon:send_grace", "earcon:cancel_discard"),
                    events.toList(),
                )
            } finally {
                earconPlayer.release()
                cache.close()
            }
        }

    @Test
    fun `cold cache miss falls back instantaneously to earcon and triggers background warming`() =
        runTest {
            val wavBytes = WavParserTest.buildStandardWav(
                sampleRate = 24_000,
                channels = 1,
                bitsPerSample = 16,
                pcm = byteArrayOf(0x01, 0x02, 0x03, 0x04),
            )
            val warmComplete = CountDownLatch(19)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    warmComplete.countDown()
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(wrapGeminiPreview(wavBytes))
                }
            }

            val cache = TtsCache(tempFolder.newFolder("cue_miss_cache"))
            val earcons = CopyOnWriteArrayList<Earcon>()
            val customTags = CopyOnWriteArrayList<String?>()
            val fallbackLatch = CountDownLatch(1)
            val vocalLatch = CountDownLatch(1)
            val earconPlayer = EarconPlayer(
                context = null,
                clipObserver = { earcon, _ ->
                    earcons += earcon
                    fallbackLatch.countDown()
                },
                customClipObserver = { tag, _, _ ->
                    customTags += tag
                    vocalLatch.countDown()
                },
            )
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
                val warmer = VocalCuePackWarmer(
                    scope = this,
                    ttsClient = client,
                    ttsCache = cache,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = Dispatchers.IO,
                )
                val cuePlayer = CuePlayer(
                    scope = this,
                    earconPlayer = earconPlayer,
                    ttsCache = cache,
                    warmer = warmer,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = Dispatchers.IO,
                )

                // Cache is cold -> EMPTY_SPEECH falls back immediately to Earcon.CANCEL_DISCARD and triggers warmer
                cuePlayer.play(CueEvent.EMPTY_SPEECH)
                assertTrue(fallbackLatch.await(10, TimeUnit.SECONDS))
                assertEquals(listOf(Earcon.CANCEL_DISCARD), earcons.toList())
                assertTrue(customTags.isEmpty())

                // Once background warmer completes, playing EMPTY_SPEECH uses pre-cached vocal PcmClip
                assertTrue(warmComplete.await(15, TimeUnit.SECONDS))
                withContext(Dispatchers.Default) {
                    withTimeout(10_000L) {
                        warmer.state.first { !it.isWarming && it.warmedCount == 19 }
                    }
                }

                cuePlayer.play(CueEvent.EMPTY_SPEECH)
                assertTrue(vocalLatch.await(10, TimeUnit.SECONDS))
                assertEquals(listOf("empty_speech"), customTags.toList())
            } finally {
                earconPlayer.release()
                cache.close()
            }
        }

    @Test
    fun `CuePlayer decodes non-WAV MP3 cached vocal clip via encodedAudioDecoder`() = runTest {
        val fakeMp3Bytes = byteArrayOf(0x49, 0x44, 0x33, 0x01, 0x02, 0x03)
        val decodedPcm = byteArrayOf(0x21, 0x22, 0x23, 0x24)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "audio/mpeg")
                    .setBody(Buffer().write(fakeMp3Bytes))
        }

        val cache = TtsCache(tempFolder.newFolder("cue_mp3_cache"))
        val playedPcms = CopyOnWriteArrayList<ByteArray>()
        val decodeCount = AtomicInteger(0)
        val latch = CountDownLatch(2)
        val earconPlayer = EarconPlayer(
            context = null,
            customClipObserver = { _, clip, _ ->
                playedPcms += clip.pcmBytes
                latch.countDown()
            },
        )
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
            val warmer = VocalCuePackWarmer(
                scope = this,
                ttsClient = client,
                ttsCache = cache,
                serverUrlProvider = { baseUrl },
                cueModeProvider = { AudioCueMode.HYBRID },
                pipelineProvider = { listOf(TtsEngineOption(TtsEngine.OPENAI_CLOUD, enabled = true)) },
                roleProfilesProvider = { RoleVoiceProfileMap() },
                ioDispatcher = Dispatchers.Unconfined,
            )
            warmer.warmIfNeeded()

            val cuePlayer = CuePlayer(
                scope = this,
                earconPlayer = earconPlayer,
                ttsCache = cache,
                warmer = warmer,
                serverUrlProvider = { baseUrl },
                cueModeProvider = { AudioCueMode.HYBRID },
                pipelineProvider = { listOf(TtsEngineOption(TtsEngine.OPENAI_CLOUD, enabled = true)) },
                roleProfilesProvider = { RoleVoiceProfileMap() },
                encodedAudioDecoder = { _, _ ->
                    decodeCount.incrementAndGet()
                    WavAudio(
                        sampleRate = 24_000,
                        channels = 1,
                        bitsPerSample = 16,
                        pcmData = decodedPcm,
                        audioFormat = WavAudio.FORMAT_PCM,
                    )
                },
                ioDispatcher = Dispatchers.Unconfined,
            )

            // Play twice -> decodes once and hits memoized PcmClip on second play
            cuePlayer.play(CueEvent.STAGE_ORGANIZING)
            cuePlayer.play(CueEvent.STAGE_ORGANIZING)

            assertTrue(latch.await(10, TimeUnit.SECONDS))
            assertEquals(1, decodeCount.get())
            assertEquals(2, playedPcms.size)
            assertArrayEquals(decodedPcm, playedPcms[0])
            assertArrayEquals(decodedPcm, playedPcms[1])

            // Clearing cache resets warmer state and decoded RAM cache cleanly
            cache.clear()
            cuePlayer.clearDecodedClipCache()
            warmer.resetAfterCacheClear()
            assertEquals(0, warmer.state.value.warmedCount)
            assertFalse(warmer.state.value.isWarming)
        } finally {
            earconPlayer.release()
            cache.close()
        }
    }

    @Test
    fun `on-device latency bridge cues play when TTS is not yet audible and coordinate drain with AudioOutputCoordinator`() =
        runTest {
            val cache = TtsCache(tempFolder.newFolder("cue_on_device_cache"))
            val earconPlayer = EarconPlayer(context = null)
            val speakStarted = CompletableDeferred<Unit>()
            val allowSpeakFinish = CompletableDeferred<Unit>()
            val spokenPhrases = CopyOnWriteArrayList<String>()
            var ttsAudible = false
            val coordinator = AudioOutputCoordinator(clockElapsedMs = { System.nanoTime() / 1_000_000L })

            val fakeSystemSpeaker = object : SystemTtsSpeaker {
                override val availableVoices: List<String> = listOf("sys-cue")
                override suspend fun speak(text: String, preferredVoiceName: String?, useCommunicationUsage: Boolean) {
                    spokenPhrases += text
                    speakStarted.complete(Unit)
                    allowSpeakFinish.await()
                }
                override fun stop() {
                    allowSpeakFinish.complete(Unit)
                }
                override fun shutdown() = Unit
            }

            try {
                val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
                val warmer = VocalCuePackWarmer(
                    scope = this,
                    ttsClient = client,
                    ttsCache = cache,
                    serverUrlProvider = { null },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.ANDROID_SYSTEM, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    availableSystemVoicesProvider = { listOf("sys-cue") },
                    ioDispatcher = Dispatchers.IO,
                )
                val cuePlayer = CuePlayer(
                    scope = this,
                    earconPlayer = earconPlayer,
                    ttsCache = cache,
                    warmer = warmer,
                    serverUrlProvider = { null },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.ANDROID_SYSTEM, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    availableSystemVoicesProvider = { listOf("sys-cue") },
                    isTtsAudibleProvider = { ttsAudible },
                    audioOutputCoordinator = coordinator,
                    systemTtsSpeaker = fakeSystemSpeaker,
                    ioDispatcher = Dispatchers.IO,
                )

                // Even while synthesis is busy (ttsAudible == false), REPLY_PREPARING speaks and arms AudioOutputCoordinator
                cuePlayer.play(CueEvent.REPLY_PREPARING)
                withContext(Dispatchers.Default) {
                    withTimeout(10_000L) { speakStarted.await() }
                }
                assertEquals(listOf("Summarizing."), spokenPhrases.toList())

                // Drain awaits active on-device cue until it stops
                val drainJob = async(Dispatchers.Default) {
                    coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false)
                }
                allowSpeakFinish.complete(Unit)
                val preroll = withContext(Dispatchers.Default) {
                    withTimeout(10_000L) { drainJob.await() }
                }
                assertEquals(0, preroll)

                // When ttsAudible == true, on-device vocal cue is suppressed instead of talking over active speech
                ttsAudible = true
                cuePlayer.play(CueEvent.READING_REPLY)
                assertEquals(listOf("Summarizing."), spokenPhrases.toList())
            } finally {
                allowSpeakFinish.complete(Unit)
                earconPlayer.release()
                cache.close()
            }
        }

    @Test
    fun `cloud vocal play checks RAM decodedClipCache before disk and offloads cold disk decode to ioDispatcher`() =
        runTest {
            val fakeMp3Bytes = byteArrayOf(0x49, 0x44, 0x33, 0x05, 0x06, 0x07)
            val decodedPcm = byteArrayOf(0x31, 0x32, 0x33, 0x34)
            val cache = TtsCache(tempFolder.newFolder("cue_io_offload_cache"))
            val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "cue-io-worker") }
            val ioDispatcher = ioExecutor.asCoroutineDispatcher()
            val decodeThread = AtomicReference<String?>(null)
            val playedTags = CopyOnWriteArrayList<String?>()
            val firstLatch = CountDownLatch(1)
            val secondLatch = CountDownLatch(1)
            val playCount = AtomicInteger(0)

            val earconPlayer = EarconPlayer(
                context = null,
                customClipObserver = { tag, clip, _ ->
                    assertArrayEquals(decodedPcm, clip.pcmBytes)
                    playedTags += tag
                    if (playCount.incrementAndGet() == 1) {
                        firstLatch.countDown()
                    } else {
                        secondLatch.countDown()
                    }
                },
            )
            try {
                val baseUrl = "http://localhost:4096"
                val key = cache.audioCacheKey(
                    serverUrl = baseUrl,
                    engine = TtsEngine.OPENAI_CLOUD,
                    voice = "ash",
                    spokenText = CueEvent.STAGE_ORGANIZING.vocalPhrase!!,
                )
                cache.putAudio(key, TtsAudio(bytes = fakeMp3Bytes, contentType = "audio/mpeg"))

                val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
                val warmer = VocalCuePackWarmer(
                    scope = this,
                    ttsClient = client,
                    ttsCache = cache,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.OPENAI_CLOUD, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = ioDispatcher,
                )
                val cuePlayer = CuePlayer(
                    scope = this,
                    earconPlayer = earconPlayer,
                    ttsCache = cache,
                    warmer = warmer,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.OPENAI_CLOUD, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    encodedAudioDecoder = { _, _ ->
                        decodeThread.set(Thread.currentThread().name)
                        WavAudio(
                            sampleRate = 24_000,
                            channels = 1,
                            bitsPerSample = 16,
                            pcmData = decodedPcm,
                            audioFormat = WavAudio.FORMAT_PCM,
                        )
                    },
                    ioDispatcher = ioDispatcher,
                )

                // First play: RAM miss -> dispatches disk read + decode on ioDispatcher worker thread
                cuePlayer.play(CueEvent.STAGE_ORGANIZING)
                assertTrue(firstLatch.await(10, TimeUnit.SECONDS))
                assertEquals(true, decodeThread.get()?.startsWith("cue-io-worker"))

                // Delete disk files without clearing RAM decodedClipCache -> second play hits RAM without disk I/O
                cache.clear()
                cuePlayer.play(CueEvent.STAGE_ORGANIZING)
                assertTrue(secondLatch.await(10, TimeUnit.SECONDS))
                assertEquals(listOf("stage_organizing", "stage_organizing"), playedTags.toList())
            } finally {
                earconPlayer.release()
                cache.close()
                ioDispatcher.close()
                ioExecutor.shutdownNow()
            }
        }

    @Test
    fun `newer cue supersedes pending cloud IO decode so stale vocal clip never plays out of order`() =
        runTest {
            val fakeMp3Bytes = byteArrayOf(0x49, 0x44, 0x33, 0x09, 0x0A, 0x0B)
            val decodedPcm = byteArrayOf(0x41, 0x42, 0x43, 0x44)
            val cache = TtsCache(tempFolder.newFolder("cue_supersede_cache"))
            val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "cue-supersede-io") }
            val ioDispatcher = ioExecutor.asCoroutineDispatcher()
            val decodeEntered = CountDownLatch(1)
            val allowDecodeFinish = CountDownLatch(1)
            val playedTags = CopyOnWriteArrayList<String?>()
            val playedEarcons = CopyOnWriteArrayList<Earcon>()
            val recLatch = CountDownLatch(1)
            val staleClipLatch = CountDownLatch(1)

            val earconPlayer = EarconPlayer(
                context = null,
                clipObserver = { earcon, _ ->
                    playedEarcons += earcon
                    if (earcon == Earcon.REC_START) recLatch.countDown()
                },
                customClipObserver = { tag, _, _ ->
                    playedTags += tag
                    staleClipLatch.countDown()
                },
            )
            try {
                val baseUrl = "http://localhost:4096"
                val key = cache.audioCacheKey(
                    serverUrl = baseUrl,
                    engine = TtsEngine.OPENAI_CLOUD,
                    voice = "ash",
                    spokenText = CueEvent.STAGE_ORGANIZING.vocalPhrase!!,
                )
                cache.putAudio(key, TtsAudio(bytes = fakeMp3Bytes, contentType = "audio/mpeg"))

                val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
                val warmer = VocalCuePackWarmer(
                    scope = this,
                    ttsClient = client,
                    ttsCache = cache,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.OPENAI_CLOUD, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = ioDispatcher,
                )
                val cuePlayer = CuePlayer(
                    scope = this,
                    earconPlayer = earconPlayer,
                    ttsCache = cache,
                    warmer = warmer,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.OPENAI_CLOUD, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    encodedAudioDecoder = { _, _ ->
                        decodeEntered.countDown()
                        allowDecodeFinish.await(15, TimeUnit.SECONDS)
                        WavAudio(
                            sampleRate = 24_000,
                            channels = 1,
                            bitsPerSample = 16,
                            pcmData = decodedPcm,
                            audioFormat = WavAudio.FORMAT_PCM,
                        )
                    },
                    ioDispatcher = ioDispatcher,
                )

                // Start slow cloud IO decode, then immediately supersede with REC_START
                cuePlayer.play(CueEvent.STAGE_ORGANIZING)
                assertTrue(decodeEntered.await(10, TimeUnit.SECONDS))

                cuePlayer.play(CueEvent.REC_START)
                assertTrue(recLatch.await(10, TimeUnit.SECONDS))

                allowDecodeFinish.countDown()
                assertFalse(
                    "Superseded cloud vocal clip must not play over REC_START",
                    staleClipLatch.await(150, TimeUnit.MILLISECONDS),
                )
                assertEquals(listOf(Earcon.REC_START), playedEarcons.toList())
                assertTrue(playedTags.isEmpty())
            } finally {
                allowDecodeFinish.countDown()
                earconPlayer.release()
                cache.close()
                ioDispatcher.close()
                ioExecutor.shutdownNow()
            }
        }

    @Test
    fun `CuePlayer converts 24-bit 32-bit PCM and 32-bit IEEE float WAVs to PCM16 and logs vocal_decode_failed on bad payloads`() =
        runTest {
            val cache = TtsCache(tempFolder.newFolder("cue_wav_formats_cache"))
            val uxLogFile = tempFolder.newFile("cue_decode_ux.jsonl")
            val uxLogger = VoiceUxLogger(logFile = uxLogFile, writeExecutor = null)
            val playedClips = CopyOnWriteArrayList<PcmClip>()
            val fallbackEarcons = CopyOnWriteArrayList<Earcon>()
            val clipLatch = CountDownLatch(3)
            val fallbackLatch = CountDownLatch(1)

            val earconPlayer = EarconPlayer(
                context = null,
                clipObserver = { earcon, _ ->
                    fallbackEarcons += earcon
                    fallbackLatch.countDown()
                },
                customClipObserver = { _, clip, _ ->
                    playedClips += clip
                    clipLatch.countDown()
                },
            )
            try {
                val baseUrl = "http://localhost:4096"
                fun putCueWav(cue: CueEvent, wavBytes: ByteArray) {
                    val key = cache.audioCacheKey(
                        serverUrl = baseUrl,
                        engine = TtsEngine.GEMINI_BRIDGE,
                        voice = "Zephyr",
                        spokenText = cue.vocalPhrase!!,
                    )
                    cache.putAudio(key, TtsAudio(bytes = wavBytes, contentType = "audio/wav"))
                }

                // 1. 24-bit signed LE PCM: +max (0x7FFFFF -> 0x7FFF) and -min (0x800000 -> 0x8000)
                val pcm24 = byteArrayOf(
                    0x00, 0xFF.toByte(), 0x7F,
                    0x00, 0x00, 0x80.toByte(),
                )
                putCueWav(
                    CueEvent.QUICK_STOP_ACK,
                    buildCustomWav(24_000, 1, 24, WavAudio.FORMAT_PCM, pcm24),
                )

                // 2. 32-bit signed LE PCM: +max and -min
                val pcm32 = byteArrayOf(
                    0x00, 0x00, 0xFF.toByte(), 0x7F,
                    0x00, 0x00, 0x00, 0x80.toByte(),
                )
                putCueWav(
                    CueEvent.STAGE_ORGANIZING,
                    buildCustomWav(24_000, 1, 32, WavAudio.FORMAT_PCM, pcm32),
                )

                // 3. 32-bit IEEE float: +1.0f (-> 32767), -1.0f (-> -32767)
                val floatBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                    .putFloat(1.0f)
                    .putFloat(-1.0f)
                    .array()
                putCueWav(
                    CueEvent.STAGE_APPENDING,
                    buildCustomWav(24_000, 1, 32, WavAudio.FORMAT_IEEE_FLOAT, floatBuf),
                )

                // 4. Corrupt RIFF WAV payload -> triggers vocal_decode_failed + fallback earcon
                putCueWav(
                    CueEvent.EMPTY_SPEECH,
                    "RIFF\u0008\u0000\u0000\u0000WAVEbad!".toByteArray(Charsets.US_ASCII),
                )

                val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
                val warmer = VocalCuePackWarmer(
                    scope = this,
                    ttsClient = client,
                    ttsCache = cache,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    ioDispatcher = Dispatchers.Unconfined,
                )
                val cuePlayer = CuePlayer(
                    scope = this,
                    earconPlayer = earconPlayer,
                    ttsCache = cache,
                    warmer = warmer,
                    serverUrlProvider = { baseUrl },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.GEMINI_BRIDGE, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    voiceUxLogger = uxLogger,
                    ioDispatcher = Dispatchers.Unconfined,
                )

                cuePlayer.play(CueEvent.QUICK_STOP_ACK)
                cuePlayer.play(CueEvent.STAGE_ORGANIZING)
                cuePlayer.play(CueEvent.STAGE_APPENDING)
                cuePlayer.play(CueEvent.EMPTY_SPEECH)

                assertTrue(clipLatch.await(10, TimeUnit.SECONDS))
                assertTrue(fallbackLatch.await(10, TimeUnit.SECONDS))

                val expectedPcm16MinMax = byteArrayOf(0xFF.toByte(), 0x7F, 0x00, 0x80.toByte())
                val expectedFloatPcm16 = byteArrayOf(0xFF.toByte(), 0x7F, 0x01, 0x80.toByte())
                assertArrayEquals(expectedPcm16MinMax, playedClips[0].pcmBytes)
                assertArrayEquals(expectedPcm16MinMax, playedClips[1].pcmBytes)
                assertArrayEquals(expectedFloatPcm16, playedClips[2].pcmBytes)
                assertEquals(listOf(Earcon.CANCEL_DISCARD), fallbackEarcons.toList())

                val failedEvent = uxLogger.readEvents().firstOrNull { it.event == "vocal_decode_failed" }
                assertNotNull("Expected vocal_decode_failed event to be logged", failedEvent)
                assertEquals("empty_speech", failedEvent?.metrics?.get("cue"))
            } finally {
                earconPlayer.release()
                cache.close()
            }
        }

    @Test
    fun `CuePlayer cancellation never stops shared speaker while TtsPlayer is speaking and explicit drain prevents overlap`() =
        runTest {
            val cache = TtsCache(tempFolder.newFolder("cue_shared_speaker_cache"))
            val earconPlayer = EarconPlayer(context = null)
            val coordinator = AudioOutputCoordinator(clockElapsedMs = { System.nanoTime() / 1_000_000L })

            val speakMutex = Mutex()
            val activeSpeakCount = AtomicInteger(0)
            val maxConcurrentSpeaks = AtomicInteger(0)
            val globalStopCount = AtomicInteger(0)
            val cueStarted = CompletableDeferred<Unit>()
            val allowCueFinish = CompletableDeferred<Unit>()
            val replyStarted = CompletableDeferred<Unit>()
            val allowReplyFinish = CompletableDeferred<Unit>()
            val spokenLog = CopyOnWriteArrayList<String>()

            val sharedSpeaker = object : SystemTtsSpeaker {
                override val availableVoices: List<String> = listOf("sys-agent", "sys-op", "sys-cue")

                override suspend fun speak(
                    text: String,
                    preferredVoiceName: String?,
                    useCommunicationUsage: Boolean,
                ) {
                    speak(text, preferredVoiceName, useCommunicationUsage, onPlaybackStarted = null)
                }

                override suspend fun speak(
                    text: String,
                    preferredVoiceName: String?,
                    useCommunicationUsage: Boolean,
                    onPlaybackStarted: (() -> Unit)?,
                ) {
                    speakMutex.withLock {
                        val concurrent = activeSpeakCount.incrementAndGet()
                        maxConcurrentSpeaks.accumulateAndGet(concurrent) { a, b -> maxOf(a, b) }
                        try {
                            spokenLog += "$text@$preferredVoiceName"
                            onPlaybackStarted?.invoke()
                            if (text == "Summarizing.") {
                                cueStarted.complete(Unit)
                                allowCueFinish.await()
                            } else {
                                replyStarted.complete(Unit)
                                allowReplyFinish.await()
                            }
                        } finally {
                            activeSpeakCount.decrementAndGet()
                        }
                    }
                }

                override fun stop() {
                    globalStopCount.incrementAndGet()
                    allowCueFinish.cancel(CancellationException("global stop"))
                    allowReplyFinish.cancel(CancellationException("global stop"))
                }

                override fun shutdown() = Unit
            }

            val fakeTrack = object : PcmTrackPlayer {
                override suspend fun play(wav: WavAudio, useCommunicationUsage: Boolean) = Unit
                override fun stopNow() = Unit
            }

            try {
                val client = TtsClient(OpenChamberHttp.createClient(), ttsCache = cache)
                val ttsPlayer = TtsPlayer(
                    ttsClient = client,
                    pcmPlayerFactory = { fakeTrack },
                    systemTtsSpeaker = sharedSpeaker,
                    ioDispatcher = Dispatchers.IO,
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.ANDROID_SYSTEM, enabled = true)) },
                    inputModeProvider = { TtsInputMode.RAW },
                    audioOutputCoordinator = coordinator,
                )
                val warmer = VocalCuePackWarmer(
                    scope = this,
                    ttsClient = client,
                    ttsCache = cache,
                    serverUrlProvider = { null },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.ANDROID_SYSTEM, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    availableSystemVoicesProvider = { sharedSpeaker.availableVoices },
                    ioDispatcher = Dispatchers.IO,
                )
                val cuePlayer = CuePlayer(
                    scope = this,
                    earconPlayer = earconPlayer,
                    ttsCache = cache,
                    warmer = warmer,
                    serverUrlProvider = { null },
                    cueModeProvider = { AudioCueMode.HYBRID },
                    pipelineProvider = { listOf(TtsEngineOption(TtsEngine.ANDROID_SYSTEM, enabled = true)) },
                    roleProfilesProvider = { RoleVoiceProfileMap() },
                    availableSystemVoicesProvider = { sharedSpeaker.availableVoices },
                    isTtsAudibleProvider = { ttsPlayer.isAudibleOutputActive },
                    audioOutputCoordinator = coordinator,
                    systemTtsSpeaker = sharedSpeaker,
                    ioDispatcher = Dispatchers.IO,
                )

                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        // 1. Start on-device cue on shared speaker, then launch TtsPlayer reply concurrently
                        cuePlayer.play(CueEvent.REPLY_PREPARING)
                        cueStarted.await()

                        val replyJob = async {
                            ttsPlayer.speakWithResult("http://localhost:4096", "Final answer.")
                        }

                        // Reply waits for cue completionSignal before entering shared speaker
                        assertFalse(replyStarted.isCompleted)
                        allowCueFinish.complete(Unit)
                        replyStarted.await()

                        // 2. Calling cancelOnDeviceCue / playing an earcon while TtsPlayer speaks
                        //    must NOT invoke global sharedSpeaker.stop() or abort TtsPlayer!
                        cuePlayer.cancelOnDeviceCue()
                        cuePlayer.play(CueEvent.SEND_GRACE)
                        assertEquals(0, globalStopCount.get())

                        allowReplyFinish.complete(Unit)
                        assertEquals(TtsPlaybackResult.COMPLETED, replyJob.await())
                        assertEquals(1, maxConcurrentSpeaks.get())
                        assertEquals(
                            listOf("Summarizing.@sys-cue", "Final answer.@sys-agent"),
                            spokenLog.toList(),
                        )
                    }
                }
            } finally {
                allowCueFinish.complete(Unit)
                allowReplyFinish.complete(Unit)
                earconPlayer.release()
                cache.close()
            }
        }

    private fun buildCustomWav(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        audioFormat: Int,
        pcm: ByteArray,
    ): ByteArray {
        val blockAlign = channels * (bitsPerSample / 8)
        val byteRate = sampleRate * blockAlign
        val buffer = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + pcm.size)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)
        buffer.putShort(audioFormat.toShort())
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign.toShort())
        buffer.putShort(bitsPerSample.toShort())
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(pcm.size)
        buffer.put(pcm)
        return buffer.array()
    }
}
