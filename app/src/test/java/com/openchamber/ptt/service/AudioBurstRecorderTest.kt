package com.openchamber.ptt.service

import com.openchamber.ptt.logging.VoiceUxLogger
import com.openchamber.ptt.network.OpenChamberHttp
import com.openchamber.ptt.storage.PinnedSession
import com.openchamber.ptt.tts.SttEngine
import com.openchamber.ptt.voice.DictationClient
import com.openchamber.ptt.voice.DictationException
import com.openchamber.ptt.voice.MlKitSttClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AudioBurstRecorderTest {
    @get:Rule
    val globalTimeout: Timeout = Timeout.seconds(30)
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = Files.createTempDirectory("audio-burst-test").toFile()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private class FakePcmCaptureSource(
        private val chunks: List<ByteArray>,
        private val blockUntilStoppedAfterChunks: Boolean = false,
    ) : PcmCaptureSource {
        private var index = 0
        private val stopLatch = CountDownLatch(1)
        val allChunksCaptured = CompletableDeferred<Unit>()
        val stopped = AtomicBoolean(false)
        val releaseCount = AtomicInteger(0)

        override fun startRecording() = Unit

        override fun readBlocking(buffer: ByteArray, sizeInBytes: Int): Int {
            if (stopped.get()) return -1
            if (index < chunks.size) {
                val src = chunks[index++]
                val count = minOf(src.size, sizeInBytes)
                System.arraycopy(src, 0, buffer, 0, count)
                return count
            }
            allChunksCaptured.complete(Unit)
            if (blockUntilStoppedAfterChunks) {
                stopLatch.await()
                return -1
            }
            return -1
        }

        override fun stopIfRecording() {
            stopped.set(true)
            stopLatch.countDown()
        }

        override fun release() {
            stopped.set(true)
            stopLatch.countDown()
            releaseCount.incrementAndGet()
        }
    }

    private fun enqueueDictationWs(
        finalTranscript: String,
        partialText: String = "partial text",
    ) {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ready"}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val obj = json.parseToJsonElement(text).jsonObject
                        val type = obj["type"]?.jsonPrimitive?.content
                        val id = obj["dictationId"]?.jsonPrimitive?.content ?: return
                        when (type) {
                            "start" -> {
                                webSocket.send("""{"type":"ack","dictationId":"$id","ackSeq":-1}""")
                            }
                            "chunk" -> {
                                val seq = obj["seq"]?.jsonPrimitive?.int ?: return
                                webSocket.send("""{"type":"ack","dictationId":"$id","ackSeq":$seq}""")
                                if (seq == 0 && partialText.isNotBlank()) {
                                    webSocket.send("""{"type":"partial","dictationId":"$id","text":"$partialText"}""")
                                }
                            }
                            "finish" -> {
                                webSocket.send("""{"type":"finish_accepted","dictationId":"$id","timeoutMs":5000}""")
                                webSocket.send("""{"type":"final","dictationId":"$id","text":"$finalTranscript"}""")
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
    }

    @Test
    fun `CaptureController attach fails after stop and release is idempotent`() {
        val controller = CaptureController()
        val source = FakePcmCaptureSource(emptyList())
        assertTrue(controller.attach(source))

        controller.requestStop()
        assertTrue(controller.isStopRequested)
        assertTrue(source.stopped.get())

        val lateSource = FakePcmCaptureSource(emptyList())
        assertFalse(controller.attach(lateSource))

        controller.release()
        controller.release()
        assertEquals(1, source.releaseCount.get())
    }

    @Test
    fun `Parakeet streaming captures PCM chunks forwards non-blank partials and logs telemetry`() = runBlocking {
        enqueueDictationWs(finalTranscript = "run the unit tests", partialText = "run the")
        val logFile = File(tempDir, "ux.jsonl")
        val logger = VoiceUxLogger(logFile = logFile)
        val partials = CopyOnWriteArrayList<String>()
        val partialReceived = CompletableDeferred<Unit>()
        var currentState = PttState.RECORDING
        val source = FakePcmCaptureSource(
            chunks = listOf(byteArrayOf(1, 2, 3, 4), byteArrayOf(5, 6, 7, 8)),
            blockUntilStoppedAfterChunks = true,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val http = OpenChamberHttp.createClient(tokenProvider = { "tok" })

        try {
            val recorder = AudioBurstRecorder(
                scope = scope,
                dictationClient = DictationClient(http),
                mlKitSttClient = MlKitSttClient(),
                voiceUxLogger = logger,
                currentState = { currentState },
                sessionKeyProvider = { "srv|ses_1|/dir" },
                lastTtsStopElapsedMsProvider = { 0L },
                hasRecordAudioPermission = { true },
                useBluetoothMicProvider = { false },
                sttEngineProvider = { SttEngine.OPENCHAMBER_PARAKEET },
                sttFallbackToParakeetProvider = { true },
                onPlayWarningCue = {},
                onMaxCapAutoStage = {},
                onPartialTranscript = {
                    partials += it
                    partialReceived.complete(Unit)
                },
                onStatusUpdate = {},
                clockElapsedMs = { System.currentTimeMillis() },
                captureSourceFactory = { source },
            )

            val doneLatch = CountDownLatch(1)
            var capturedOutcome: CaptureOutcome? = null
            var capturedError: Throwable? = null
            recorder.startBurst(
                serverId = "srv",
                serverUrl = server.url("/").toString().trimEnd('/'),
                pinnedSession = PinnedSession("ses_1", "/dir", "Demo"),
                onStoppedEarly = {
                    val err = AssertionError("Unexpected early stop")
                    source.allChunksCaptured.completeExceptionally(err)
                    partialReceived.completeExceptionally(err)
                    doneLatch.countDown()
                },
                onOutcome = { _, _, _, outcome ->
                    capturedOutcome = outcome
                    doneLatch.countDown()
                },
                onFailure = { _, err ->
                    capturedError = err
                    source.allChunksCaptured.completeExceptionally(err)
                    partialReceived.completeExceptionally(err)
                    doneLatch.countDown()
                },
            )

            withTimeout(10_000L) {
                source.allChunksCaptured.await()
                partialReceived.await()
            }
            currentState = PttState.TRANSCRIBING_SEND
            recorder.requestStop()

            assertTrue("Expected capture outcome", doneLatch.await(5, TimeUnit.SECONDS))
            capturedError?.let { throw it }
            assertNotNull(capturedOutcome)
            assertEquals("run the unit tests", capturedOutcome?.transcript)
            assertFalse(capturedOutcome?.fallbackUsed ?: true)
            assertFalse(capturedOutcome?.hitMaxCap ?: true)
            assertEquals(listOf("run the"), partials)
            assertEquals(1, source.releaseCount.get())

            val events = logger.readEvents()
            assertEquals(1, events.size)
            assertEquals(VoiceUxLogger.CAT_CAPTURE, events[0].category)
            assertEquals("send", events[0].metrics["stopMode"])
            assertEquals("false", events[0].metrics["fallbackUsed"])
            assertEquals("4", events[0].metrics["wordCount"])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `ML Kit error falls back to Parakeet with buffered PCM while empty transcript returns null`() = runBlocking {
        enqueueDictationWs(finalTranscript = "fallback parakeet result", partialText = "")
        val logFile = File(tempDir, "ux_fallback.jsonl")
        val logger = VoiceUxLogger(logFile = logFile)
        val statuses = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val http = OpenChamberHttp.createClient(tokenProvider = { "tok" })

        try {
            val source1 = FakePcmCaptureSource(
                chunks = listOf(byteArrayOf(1, 2, 3, 4)),
                blockUntilStoppedAfterChunks = true,
            )
            val fallbackController = CaptureController()
            val recorderWithFallback = AudioBurstRecorder(
                scope = scope,
                dictationClient = DictationClient(http),
                mlKitSttClient = MlKitSttClient(),
                voiceUxLogger = logger,
                currentState = { PttState.TRANSCRIBING_SEND },
                sessionKeyProvider = { "srv|ses_1|/dir" },
                lastTtsStopElapsedMsProvider = { 0L },
                hasRecordAudioPermission = { true },
                useBluetoothMicProvider = { false },
                sttEngineProvider = { SttEngine.MLKIT_GENAI_ADVANCED },
                sttFallbackToParakeetProvider = { true },
                onPlayWarningCue = {},
                onMaxCapAutoStage = {},
                onPartialTranscript = {},
                onStatusUpdate = { statuses += it },
                clockElapsedMs = { System.currentTimeMillis() },
                captureSourceFactory = { source1 },
                mlKitTranscribe = { _, _, _ ->
                    // Simulate ML Kit failing early while user finishes burst, then stopping capture.
                    withTimeout(10_000L) {
                        source1.allChunksCaptured.await()
                    }
                    fallbackController.requestStop()
                    throw IllegalStateException("ML Kit offline")
                },
            )

            val outcome = recorderWithFallback.recordAndTranscribe(
                serverUrl = server.url("/").toString().trimEnd('/'),
                captureController = fallbackController,
            )
            assertNotNull(outcome)
            assertEquals("fallback parakeet result", outcome?.transcript)
            assertTrue(outcome?.fallbackUsed ?: false)
            assertEquals(listOf("ML Kit fallback → Parakeet…"), statuses)

            val events = logger.readEvents()
            assertEquals("true", events.last().metrics["fallbackUsed"])

            // Empty ML Kit transcript should not hit Parakeet
            val source2 = FakePcmCaptureSource(
                chunks = listOf(byteArrayOf(9, 10)),
                blockUntilStoppedAfterChunks = true,
            )
            val recorderEmpty = AudioBurstRecorder(
                scope = scope,
                dictationClient = DictationClient(http),
                mlKitSttClient = MlKitSttClient(),
                voiceUxLogger = logger,
                currentState = { PttState.TRANSCRIBING_SEND },
                sessionKeyProvider = { "srv|ses_1|/dir" },
                lastTtsStopElapsedMsProvider = { 0L },
                hasRecordAudioPermission = { true },
                useBluetoothMicProvider = { false },
                sttEngineProvider = { SttEngine.MLKIT_GENAI_BASIC },
                sttFallbackToParakeetProvider = { true },
                onPlayWarningCue = {},
                onMaxCapAutoStage = {},
                onPartialTranscript = {},
                onStatusUpdate = {},
                clockElapsedMs = { System.currentTimeMillis() },
                captureSourceFactory = { source2 },
                mlKitTranscribe = { _, _, _ ->
                    throw DictationException("empty", isEmptyTranscript = true)
                },
            )
            val emptyOutcome = recorderEmpty.recordAndTranscribe(
                serverUrl = server.url("/").toString().trimEnd('/'),
                captureController = CaptureController(),
            )
            assertNull(emptyOutcome)
            assertEquals(1, server.requestCount)
        } finally {
            scope.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `barge-in cooldown aborts early without opening AudioRecord and max cap auto-stages with warning cue`() =
        runBlocking {
            val logger = VoiceUxLogger(logFile = null)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val http = OpenChamberHttp.createClient()

            try {
                // 1) Cooldown abort before AudioRecord creation
                var factoryCalled = false
                var stoppedEarlyCalled = false
                val cooldownController = CaptureController()
                cooldownController.requestStop()
                var nowMs = 1_050L
                val cooldownRecorder = AudioBurstRecorder(
                    scope = scope,
                    dictationClient = DictationClient(http),
                    mlKitSttClient = MlKitSttClient(),
                    voiceUxLogger = logger,
                    currentState = { PttState.TRANSCRIBING_SEND },
                    sessionKeyProvider = { "srv|ses_1|/dir" },
                    lastTtsStopElapsedMsProvider = { 1_000L },
                    hasRecordAudioPermission = { true },
                    useBluetoothMicProvider = { false },
                    sttEngineProvider = { SttEngine.OPENCHAMBER_PARAKEET },
                    sttFallbackToParakeetProvider = { false },
                    onPlayWarningCue = {},
                    onMaxCapAutoStage = {},
                    onPartialTranscript = {},
                    onStatusUpdate = {},
                    bargeInCooldownMs = 150L,
                    clockElapsedMs = { nowMs.also { nowMs += 100L } },
                    captureSourceFactory = {
                        factoryCalled = true
                        FakePcmCaptureSource(emptyList())
                    },
                )
                cooldownRecorder.executeBurst(
                    serverId = "srv",
                    serverUrl = "http://127.0.0.1:4096",
                    pinnedSession = PinnedSession("ses_1", "/dir", "Demo"),
                    captureController = cooldownController,
                    onStoppedEarly = { stoppedEarlyCalled = true },
                    onOutcome = { _, _, _, _ -> },
                    onFailure = { _, err -> throw err },
                )
                assertTrue(stoppedEarlyCalled)
                assertFalse(factoryCalled)

                // 2) Warning cue at 285_000ms + max cap auto-stage at 300_000ms on standalone TestCoroutineScheduler
                val stateRef = java.util.concurrent.atomic.AtomicReference(PttState.RECORDING)
                val warningCueCount = AtomicInteger(0)
                val autoStageCount = AtomicInteger(0)
                val maxCapSource = FakePcmCaptureSource(
                    chunks = listOf(byteArrayOf(1, 2, 3, 4)),
                    blockUntilStoppedAfterChunks = true,
                )
                val timerScheduler = TestCoroutineScheduler()
                val virtualTimerDispatcher = UnconfinedTestDispatcher(timerScheduler)
                val maxCapRecorder = AudioBurstRecorder(
                    scope = scope,
                    dictationClient = DictationClient(http),
                    mlKitSttClient = MlKitSttClient(),
                    voiceUxLogger = logger,
                    currentState = { stateRef.get() },
                    sessionKeyProvider = { "srv|ses_1|/dir" },
                    lastTtsStopElapsedMsProvider = { 0L },
                    hasRecordAudioPermission = { true },
                    useBluetoothMicProvider = { false },
                    sttEngineProvider = { SttEngine.MLKIT_GENAI_ADVANCED },
                    sttFallbackToParakeetProvider = { false },
                    onPlayWarningCue = { warningCueCount.incrementAndGet() },
                    onMaxCapAutoStage = {
                        autoStageCount.incrementAndGet()
                        stateRef.set(PttState.TRANSCRIBING_STAGE)
                    },
                    onPartialTranscript = {},
                    onStatusUpdate = {},
                    maxUtteranceWarningMs = PttForegroundService.MAX_UTTERANCE_WARNING_MS,
                    maxUtteranceMs = PttForegroundService.MAX_UTTERANCE_MS,
                    clockElapsedMs = { timerScheduler.currentTime },
                    ioDispatcher = Dispatchers.IO,
                    timerDispatcher = virtualTimerDispatcher,
                    captureSourceFactory = { maxCapSource },
                    mlKitTranscribe = { _, audioChunks, onPartial ->
                        val totalBytes = AtomicInteger(0)
                        audioChunks.collect { totalBytes.addAndGet(it.size) }
                        onPartial("long capture")
                        "long capture (${totalBytes.get()}b)"
                    },
                )

                val outcomeDeferred = async(Dispatchers.IO) {
                    maxCapRecorder.recordAndTranscribe(
                        serverUrl = "http://127.0.0.1:4096",
                        captureController = CaptureController(),
                    )
                }
                withTimeout(10_000L) {
                    maxCapSource.allChunksCaptured.await()
                }

                timerScheduler.advanceTimeBy(PttForegroundService.MAX_UTTERANCE_WARNING_MS - 1L)
                timerScheduler.runCurrent()
                assertEquals(0, warningCueCount.get())
                assertEquals(0, autoStageCount.get())

                timerScheduler.advanceTimeBy(1L)
                timerScheduler.runCurrent()
                assertEquals(1, warningCueCount.get())
                assertEquals(0, autoStageCount.get())

                timerScheduler.advanceTimeBy(
                    PttForegroundService.MAX_UTTERANCE_MS -
                        PttForegroundService.MAX_UTTERANCE_WARNING_MS - 1L,
                )
                timerScheduler.runCurrent()
                assertEquals(0, autoStageCount.get())

                timerScheduler.advanceTimeBy(1L)
                timerScheduler.runCurrent()
                val outcome = withTimeout(10_000L) {
                    outcomeDeferred.await()
                }
                assertNotNull(outcome)
                assertTrue(outcome?.hitMaxCap ?: false)
                assertEquals(1, warningCueCount.get())
                assertEquals(1, autoStageCount.get())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `prepareCaptureTransport defers REC_START and AudioRecord creation and aborts cleanly on quick cancel`() =
        runBlocking {
            val logger = VoiceUxLogger(logFile = null)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val http = OpenChamberHttp.createClient()

            try {
                // 1) Deferred REC_START plays strictly AFTER prepareCaptureTransport returns Ready and BEFORE AudioRecord opens
                val events = CopyOnWriteArrayList<String>()
                val prepStarted = CompletableDeferred<Unit>()
                val allowPrepComplete = CompletableDeferred<Unit>()
                val captureDone = CountDownLatch(1)
                var outcomeTranscript: String? = null
                val readyState = PttState.RECORDING
                val source = FakePcmCaptureSource(
                    chunks = listOf(byteArrayOf(1, 2, 3, 4)),
                    blockUntilStoppedAfterChunks = true,
                )

                lateinit var deferredRecorder: AudioBurstRecorder
                deferredRecorder = AudioBurstRecorder(
                    scope = scope,
                    dictationClient = DictationClient(http),
                    mlKitSttClient = MlKitSttClient(),
                    voiceUxLogger = logger,
                    currentState = { readyState },
                    sessionKeyProvider = { "srv|ses_1|/dir" },
                    lastTtsStopElapsedMsProvider = { 0L },
                    hasRecordAudioPermission = { true },
                    useBluetoothMicProvider = { true },
                    sttEngineProvider = { SttEngine.MLKIT_GENAI_ADVANCED },
                    sttFallbackToParakeetProvider = { false },
                    onPlayWarningCue = {},
                    onMaxCapAutoStage = {},
                    onPartialTranscript = {},
                    onStatusUpdate = {},
                    prepareCaptureTransport = { gen ->
                        events += "prep_start:$gen"
                        prepStarted.complete(Unit)
                        allowPrepComplete.await()
                        events += "prep_ready:$gen"
                        CaptureTransportPrepResult.Ready(playStartCueAfterPrep = true)
                    },
                    onPlayDeferredStartCue = {
                        events += "rec_start_cue"
                    },
                    captureSourceFactory = { useComm ->
                        assertTrue(useComm)
                        events += "open_audio_record"
                        source
                    },
                    mlKitTranscribe = { _, audioChunks, _ ->
                        audioChunks.collect {
                            deferredRecorder.requestStop()
                        }
                        "telecom ready"
                    },
                )

                deferredRecorder.startBurst(
                    serverId = "srv",
                    serverUrl = "http://127.0.0.1:4096",
                    pinnedSession = PinnedSession("ses_1", "/dir", "Demo"),
                    onStoppedEarly = {},
                    onOutcome = { _, _, _, outcome ->
                        outcomeTranscript = outcome?.transcript
                        captureDone.countDown()
                    },
                    onFailure = { _, err -> throw err },
                )

                prepStarted.await()
                assertEquals(listOf("prep_start:1"), events.toList())
                allowPrepComplete.complete(Unit)

                assertTrue(captureDone.await(10, TimeUnit.SECONDS))
                assertEquals("telecom ready", outcomeTranscript)
                assertEquals(
                    listOf("prep_start:1", "prep_ready:1", "rec_start_cue", "open_audio_record"),
                    events.toList(),
                )

                // 2) Cancel (<200ms) while prepareCaptureTransport is still suspending skips REC_START and AudioRecord
                val abortEvents = CopyOnWriteArrayList<String>()
                val abortPrepStarted = CompletableDeferred<Unit>()
                val allowAbortPrepFinish = CompletableDeferred<Unit>()
                var abortStoppedEarly = false
                var abortOutcomeCalled = false
                var cancelState = PttState.RECORDING
                val abortController = CaptureController()

                val abortRecorder = AudioBurstRecorder(
                    scope = scope,
                    dictationClient = DictationClient(http),
                    mlKitSttClient = MlKitSttClient(),
                    voiceUxLogger = logger,
                    currentState = { cancelState },
                    sessionKeyProvider = { "srv|ses_1|/dir" },
                    lastTtsStopElapsedMsProvider = { 0L },
                    hasRecordAudioPermission = { true },
                    useBluetoothMicProvider = { true },
                    sttEngineProvider = { SttEngine.OPENCHAMBER_PARAKEET },
                    sttFallbackToParakeetProvider = { false },
                    onPlayWarningCue = {},
                    onMaxCapAutoStage = {},
                    onPartialTranscript = {},
                    onStatusUpdate = {},
                    prepareCaptureTransport = { _ ->
                        abortPrepStarted.complete(Unit)
                        allowAbortPrepFinish.await()
                        CaptureTransportPrepResult.Aborted
                    },
                    onPlayDeferredStartCue = {
                        abortEvents += "rec_start_cue"
                    },
                    captureSourceFactory = {
                        abortEvents += "open_audio_record"
                        FakePcmCaptureSource(emptyList())
                    },
                )

                val burstJob = scope.launch {
                    abortRecorder.executeBurst(
                        serverId = "srv",
                        serverUrl = "http://127.0.0.1:4096",
                        pinnedSession = PinnedSession("ses_1", "/dir", "Demo"),
                        captureController = abortController,
                        onStoppedEarly = { abortStoppedEarly = true },
                        onOutcome = { _, _, _, _ -> abortOutcomeCalled = true },
                        onFailure = { _, err -> throw err },
                    )
                }

                abortPrepStarted.await()
                cancelState = PttState.TRANSCRIBING_SEND
                abortController.requestStop()
                allowAbortPrepFinish.complete(Unit)
                burstJob.join()

                assertTrue(abortStoppedEarly)
                assertFalse(abortOutcomeCalled)
                assertTrue(abortEvents.isEmpty())
            } finally {
                scope.cancel()
            }
        }
}
