package com.openchamber.ptt.service

import android.content.SharedPreferences
import com.openchamber.ptt.audio.CueEvent
import com.openchamber.ptt.logging.VoiceUxLogger
import com.openchamber.ptt.network.OpenChamberHttp
import com.openchamber.ptt.storage.PinnedSession
import com.openchamber.ptt.storage.SessionReplyCursor
import com.openchamber.ptt.storage.StagedDraft
import com.openchamber.ptt.storage.TokenStore
import com.openchamber.ptt.tts.AudioCueMode
import com.openchamber.ptt.tts.PcmTrackPlayer
import com.openchamber.ptt.tts.SpokenDetailLevel
import com.openchamber.ptt.tts.SystemTtsSpeaker
import com.openchamber.ptt.tts.TtsClient
import com.openchamber.ptt.tts.TtsEngine
import com.openchamber.ptt.tts.TtsEngineOption
import com.openchamber.ptt.tts.TtsException
import com.openchamber.ptt.tts.TtsInputMode
import com.openchamber.ptt.tts.TtsPlaybackResult
import com.openchamber.ptt.tts.TtsPlayer
import com.openchamber.ptt.tts.TtsResumeBookmark
import com.openchamber.ptt.tts.VoiceRole
import com.openchamber.ptt.tts.WavAudio
import com.openchamber.ptt.voice.AssistantResponseItem
import com.openchamber.ptt.voice.DirectVoiceAnswer
import com.openchamber.ptt.voice.EventStreamClient
import com.openchamber.ptt.voice.PromptOrganizer
import com.openchamber.ptt.voice.PromptTurnSettlement
import com.openchamber.ptt.voice.SessionClient
import com.openchamber.ptt.voice.SessionTurnProjection
import com.openchamber.ptt.voice.TurnEvent
import com.openchamber.ptt.voice.TurnTriggerKind
import com.openchamber.ptt.voice.UnreadReplyPreview
import com.openchamber.ptt.voice.VoiceControlPlane
import com.openchamber.ptt.voice.VoiceReplyContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AgentTurnRunnerTest {
    @get:Rule
    val globalTimeout: Timeout = Timeout.seconds(30)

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

    private class InMemoryPrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = SENTINEL }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v === SENTINEL || v == null) map.remove(k) else map[k] = v
                }
            }
        }
        private object SENTINEL
    }

    private data class Harness(
        val store: TokenStore,
        val serverId: String,
        val sessionKey: String,
        val stateMachine: PttStateMachine,
        val runner: AgentTurnRunner,
        val controller: SessionResponseController?,
        val speakRequests: CopyOnWriteArrayList<TtsSpeakRequest>,
        val previewRequests: CopyOnWriteArrayList<VoicePreviewRequest>,
        val directAnswers: CopyOnWriteArrayList<DirectVoiceAnswer?>,
        val postedAlerts: CopyOnWriteArrayList<String>,
        val cancelAlertCount: AtomicInteger,
        val organizingChanges: CopyOnWriteArrayList<Boolean>,
        val organizingStoppedLatch: CountDownLatch,
        var lastReply: String?,
        var lastTranscript: String?,
        var lastSpokenSummary: String?,
        var statusText: String,
        var stagedDraft: StagedDraft?,
        var pendingQuickTranscript: String?,
        var activeKeyOverride: String? = null,
        var voiceReplyContextOverride: VoiceReplyContext? = null,
        var targetMessageIdOverride: String? = null,
    )

    private fun createHarness(
        scope: CoroutineScope,
        baseUrl: String,
        initialState: PttState = PttState.WAITING_AGENT,
        permissionAlertDelayMs: Long = 30L,
        wireController: Boolean = false,
        onFinishedLatch: CountDownLatch? = null,
        onTtsFinishedCallback: () -> Unit = {},
        onAgentCompletedCallback: (Boolean) -> Unit = {},
        onPermissionResolvedCallback: () -> Unit = {},
        onPostPermissionAlertCallback: (String) -> Unit = {},
        onCancelPermissionAlertCallback: () -> Unit = {},
        speakHook: suspend (TtsSpeakRequest) -> TtsPlaybackResult = { TtsPlaybackResult.COMPLETED },
        speakPreviewHook: (suspend (VoicePreviewRequest) -> Unit)? = null,
        stopTts: () -> Unit = {},
        withStandalonePlaybackFocus: suspend (suspend () -> Unit) -> Unit = { it() },
        isPlaybackFocusGranted: () -> Boolean = { true },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        timerDispatcher: CoroutineDispatcher = ioDispatcher,
        clockElapsedMs: () -> Long = { System.currentTimeMillis() },
        onPlayCue: (CueEvent) -> Unit = {},
        stillWorkingCueDelayMs: Long = AgentTurnRunner.DEFAULT_STILL_WORKING_DELAY_MS,
        observeTurnEventsOverride: ((String, String) -> kotlinx.coroutines.flow.Flow<TurnEvent>)? = null,
        onSyncForManualReadAloudOverride: (suspend () -> Unit)? = null,
    ): Harness {
        val store = TokenStore(InMemoryPrefs())
        val srv = store.upsertServer(baseUrl, label = "Local", token = "tok_primary", makeActive = true)
        val pinned = PinnedSession("ses_1", "/proj", "Payments")
        store.updatePinnedSession(srv.id, pinned)
        val key = TokenStore.sessionKeyFor(srv.id, pinned)
        val other = store.upsertServer("http://10.0.0.9:4096", label = "Other", token = "tok_other", makeActive = false)
        assertNotNull(other)

        val http = OpenChamberHttp.createClient(
            tokenForUrlProvider = { url -> store.getTokenForUrl(url) },
            directoryForUrlProvider = { url -> store.getDirectoryForUrl(url) },
        )
        val sessionClient = SessionClient(http)
        val eventStreamClient = EventStreamClient(http, initialReconnectDelayMs = 10L, maxReconnectDelayMs = 50L)
        val sm = PttStateMachine(initialState = initialState)
        val speakRequests = CopyOnWriteArrayList<TtsSpeakRequest>()
        val previewRequests = CopyOnWriteArrayList<VoicePreviewRequest>()
        val directAnswers = CopyOnWriteArrayList<DirectVoiceAnswer?>()
        val postedAlerts = CopyOnWriteArrayList<String>()
        val cancelAlertCount = AtomicInteger(0)
        val organizingChanges = CopyOnWriteArrayList<Boolean>()
        val organizingStoppedLatch = CountDownLatch(1)

        lateinit var harness: Harness
        val controller = if (wireController) {
            SessionResponseController(
                scope = scope,
                tokenStore = store,
                sessionClient = sessionClient,
                eventStreamClient = eventStreamClient,
                currentState = { sm.currentState },
                isPlaybackActive = { harness.runner.isPlaybackActive || sm.currentState == PttState.SPEAKING_TTS },
                onTriggerAutoSpeak = { sm.dispatch(PttEvent.PlayQueuedReply) },
                onFeedUpdated = { feed ->
                    harness.lastReply = feed.focusedResponse?.assistantText
                },
            )
        } else {
            null
        }

        val runner = AgentTurnRunner(
            scope = scope,
            tokenStore = store,
            sessionClient = sessionClient,
            eventStreamClient = eventStreamClient,
            promptOrganizer = PromptOrganizer(http),
            voiceControlPlane = VoiceControlPlane(http),
            voiceUxLogger = VoiceUxLogger(logFile = null),
            speakTts = { req ->
                speakRequests += req
                speakHook(req)
            },
            stopTts = stopTts,
            withStandalonePlaybackFocus = withStandalonePlaybackFocus,
            currentState = { sm.currentState },
            activeSessionKey = { harness.activeKeyOverride ?: harness.sessionKey },
            currentStagedDraft = { harness.stagedDraft },
            updateStagedDraft = { harness.stagedDraft = it },
            currentPendingQuickTranscript = { harness.pendingQuickTranscript },
            clearPendingQuickTranscript = { harness.pendingQuickTranscript = null },
            setPendingQuickTranscript = { harness.pendingQuickTranscript = it },
            currentLastReply = { harness.lastReply },
            updateLastReply = { harness.lastReply = it },
            updateLastTranscript = { harness.lastTranscript = it },
            updateLastSpokenSummary = { harness.lastSpokenSummary = it },
            updateStatusText = { harness.statusText = it },
            setOrganizingDraft = { active ->
                organizingChanges += active
                if (!active) organizingStoppedLatch.countDown()
            },
            syncActiveBubble = {},
            onTranscriptReady = { text -> sm.dispatch(PttEvent.TranscriptReady(text)) },
            onDraftPreviewReady = { sm.dispatch(PttEvent.DraftPreviewReady) },
            onAgentCompleted = { hasTts ->
                sm.dispatch(PttEvent.AgentCompleted(hasTts))
                onAgentCompletedCallback(hasTts)
                if (!hasTts) onFinishedLatch?.countDown()
            },
            onAgentInterrupted = {
                sm.dispatch(PttEvent.AgentInterrupted)
                onFinishedLatch?.countDown()
            },
            onPermissionAsked = { reason -> sm.dispatch(PttEvent.PermissionAsked(reason)) },
            onPermissionResolved = {
                sm.dispatch(PttEvent.PermissionResolved)
                onPermissionResolvedCallback()
            },
            onTtsFinished = {
                onTtsFinishedCallback()
                sm.dispatch(PttEvent.TtsFinished)
                onFinishedLatch?.countDown()
            },
            onError = { msg, authExpired ->
                sm.dispatch(PttEvent.Error(msg, isAuthExpired = authExpired))
                onFinishedLatch?.countDown()
            },
            onPostPermissionAlertNotification = { tool ->
                postedAlerts += tool
                onPostPermissionAlertCallback(tool)
            },
            onCancelPermissionAlertNotification = {
                cancelAlertCount.incrementAndGet()
                onCancelPermissionAlertCallback()
            },
            observeTurnEvents = observeTurnEventsOverride
                ?: controller?.let { it::observeEventsForActiveTurn }
                ?: eventStreamClient::observeTurnEvents,
            buildVoiceReplyContext = {
                harness.voiceReplyContextOverride
                    ?: controller?.buildVoiceReplyContext()
                    ?: VoiceReplyContext(focusedReply = harness.lastReply)
            },
            currentReplyContextTargetMessageId = {
                harness.targetMessageIdOverride ?: controller?.currentReplyContextTargetMessageId()
            },
            onDirectAnswer = { ans ->
                directAnswers += ans
                controller?.setDirectAnswer(ans)
            },
            setActivePromptTurn = { active -> controller?.setActivePromptTurn(active) },
            ensureAutoSpeakAnchorBeforeTurn = { id, ts -> controller?.ensureAutoSpeakAnchorBeforeTurn(id, ts) },
            ensureCursorSeededBeforeTurn = { id, ts -> controller?.ensureCursorSeededBeforeTurn(id, ts) },
            syncForPromptTurnCompletion = if (controller != null) {
                { sentUserId, preSendId ->
                    controller.syncForPromptTurnCompletion(
                        sentUserMessageId = sentUserId,
                        preSendLatestRecordId = preSendId,
                    )
                }
            } else {
                null
            },
            onSyncForManualReadAloud = onSyncForManualReadAloudOverride ?: if (controller != null) {
                {
                    controller.syncSessionTurns(
                        reason = "manual_read_aloud",
                        triggerAutoSpeak = false,
                        throwOnError = true,
                    )
                }
            } else {
                null
            },
            hasCachedResponses = if (controller != null) {
                controller::hasCachedResponses
            } else {
                { !harness.lastReply.isNullOrBlank() }
            },
            nextAutoSpeakItem = { controller?.nextItemToAutoSpeak() },
            nextUnreadItem = { controller?.nextUnreadItem() },
            itemsForManualReadAloud = { controller?.itemsForManualReadAloud().orEmpty() },
            markItemHeard = { item -> controller?.markItemHeard(item) },
            setSpeakingMessage = { id -> controller?.setSpeakingMessage(id) },
            onSpeechAudibleStart = { id, dur -> controller?.notifySpeechPlaybackStarted(id, dur) },
            clockElapsedMs = clockElapsedMs,
            ioDispatcher = ioDispatcher,
            timerDispatcher = timerDispatcher,
            permissionAlertDelayMs = permissionAlertDelayMs,
            eventStreamReadyTimeoutMs = 5_000L,
            onPlayCue = onPlayCue,
            stillWorkingCueDelayMs = stillWorkingCueDelayMs,
            speakPreview = speakPreviewHook?.let { hook ->
                { req ->
                    previewRequests += req
                    hook(req)
                }
            },
            isPlaybackFocusGranted = isPlaybackFocusGranted,
        )

        harness = Harness(
            store = store,
            serverId = srv.id,
            sessionKey = key,
            stateMachine = sm,
            runner = runner,
            controller = controller,
            speakRequests = speakRequests,
            previewRequests = previewRequests,
            directAnswers = directAnswers,
            postedAlerts = postedAlerts,
            cancelAlertCount = cancelAlertCount,
            organizingChanges = organizingChanges,
            organizingStoppedLatch = organizingStoppedLatch,
            lastReply = null,
            lastTranscript = null,
            lastSpokenSummary = null,
            statusText = "",
            stagedDraft = null,
            pendingQuickTranscript = null,
        )
        controller?.bindSession(
            BoundServerSession(
                serverId = srv.id,
                serverUrl = baseUrl,
                pinnedSession = pinned,
                sessionKey = key,
            ),
            forceClear = true,
        )
        return harness
    }

    @Test
    fun `VoiceControlPlane LiveTuning and AnswerDirectly use VoiceReplyContext and DirectVoiceAnswer without clobbering lastSpokenSummary`() =
        runBlocking {
            val liveInner = """{"model":"gemini-decision-1","answers":{"route":{"choice":"live_tuning"},"tuning_detail":{"choice":"detailed"},"tuning_mode":{"choice":"raw"}}}"""
            val answerInner = """{"model":"gemini-decision-1","answers":{"route":{"choice":"answer_directly"},"tuning_detail":{"choice":"none"},"tuning_mode":{"choice":"none"}}}"""
            val decisionQueue = ArrayDeque(
                listOf(
                    """{"status":200,"body":"${liveInner.replace("\"", "\\\"")}"}""",
                    """{"status":200,"body":"${answerInner.replace("\"", "\\\"")}"}""",
                ),
            )
            val decisionPayloads = CopyOnWriteArrayList<String>()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/guests/gemini-decisions-bridge/service/request" -> {
                        decisionPayloads += request.body.readUtf8()
                        MockResponse().setResponseCode(200).setBody(decisionQueue.removeFirst())
                    }
                    "/api/small-model/generate" ->
                        MockResponse().setResponseCode(200).setBody("""{"text":"Option two uses Kokoro locally."}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val done1 = CountDownLatch(1)
                val h1 = createHarness(scope, baseUrl, initialState = PttState.WAITING_AGENT, onFinishedLatch = done1)
                h1.lastReply = "Original coding reply stays intact."
                h1.lastSpokenSummary = "Original spoken summary."
                h1.pendingQuickTranscript = "Switch to detailed raw mode"

                h1.runner.dispatchPrompt(fromStagedDraft = false)
                assertTrue(done1.await(10, TimeUnit.SECONDS))

                assertEquals("Original coding reply stays intact.", h1.lastReply)
                assertEquals("Original spoken summary.", h1.lastSpokenSummary)
                assertTrue(h1.directAnswers.isEmpty())
                assertEquals(SpokenDetailLevel.DETAILED, h1.store.getEffectiveSpokenDetailLevel(h1.serverId))
                assertEquals(TtsInputMode.RAW, h1.store.getEffectiveTtsInputMode(h1.serverId))
                assertEquals(1, h1.speakRequests.size)
                assertEquals(VoiceRole.OPERATOR, h1.speakRequests[0].role)
                assertEquals(TtsInputMode.RAW, h1.speakRequests[0].inputModeOverride)
                assertEquals(AgentTurnRunner.TTS_KIND_CONTROL, h1.speakRequests[0].kind)
                assertFalse(h1.speakRequests[0].notifySpokenSummary)

                // Second call: AnswerDirectly populates DirectVoiceAnswer and preserves BOTH lastReply & lastSpokenSummary when enabled
                val done2 = CountDownLatch(1)
                val h2 = createHarness(scope, baseUrl, initialState = PttState.WAITING_AGENT, onFinishedLatch = done2)
                h2.store.saveQuickTurnDirectAnswer(true, customServerId = null)
                h2.lastReply = "Option 1: Gemini. Option 2: Local Kokoro."
                h2.lastSpokenSummary = "Summary: Gemini or Kokoro."
                h2.targetMessageIdOverride = "msg_focus_2"
                h2.voiceReplyContextOverride = VoiceReplyContext(
                    focusedReply = "Option 1: Gemini. Option 2: Local Kokoro.",
                    focusedTriggerLabel = "Build worker",
                    sameTurnSiblings = listOf("Checked local voices."),
                    pendingUnreadPreviews = listOf(
                        UnreadReplyPreview("msg_unread_3", "Lint", "0 errors found."),
                    ),
                )
                h2.pendingQuickTranscript = "What was option 2?"

                h2.runner.dispatchPrompt(fromStagedDraft = false)
                assertTrue(done2.await(10, TimeUnit.SECONDS))

                assertEquals("Option 1: Gemini. Option 2: Local Kokoro.", h2.lastReply)
                assertEquals("Summary: Gemini or Kokoro.", h2.lastSpokenSummary)
                assertEquals(1, h2.directAnswers.size)
                assertEquals(
                    DirectVoiceAnswer(
                        question = "What was option 2?",
                        spokenAnswer = "Option two uses Kokoro locally.",
                        targetMessageId = "msg_focus_2",
                    ),
                    h2.directAnswers[0],
                )
                assertEquals(AgentTurnRunner.TTS_KIND_CONTROL, h2.speakRequests[0].kind)
                assertEquals(VoiceRole.OPERATOR, h2.speakRequests[0].role)
                assertEquals(TtsInputMode.RAW, h2.speakRequests[0].inputModeOverride)
                assertFalse(h2.speakRequests[0].notifySpokenSummary)
                assertEquals("Option two uses Kokoro locally.", h2.speakRequests[0].text)

                val secondBodyRaw = Json.parseToJsonElement(decisionPayloads[1])
                    .jsonObject["body"]!!.jsonPrimitive.content
                val secondState = Json.parseToJsonElement(secondBodyRaw)
                    .jsonObject["state"]!!.jsonObject
                assertEquals(true, secondState["has_pending_unread"]?.jsonPrimitive?.booleanOrNull)
                assertTrue(secondState["last_assistant_reply"]!!.jsonPrimitive.content.contains("Build worker"))
                assertTrue(secondState["pending_unread_replies"]!!.jsonPrimitive.content.contains("[UNREAD · Lint]"))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `PassThrough turn sends voice-prefixed prompt ignores SyntheticArrived handles delayed permission and speaks multi-step reply sequentially`() =
        runBlocking {
            val passInner = """{"model":"gemini-decision-1","answers":{"route":{"choice":"pass_through"},"tuning_detail":{"choice":"none"},"tuning_mode":{"choice":"none"}}}"""
            val promptSentLatch = CountDownLatch(1)
            val permissionSpokeLatch = CountDownLatch(1)
            val permissionResolvedLatch = CountDownLatch(1)
            val replyReadCount = AtomicInteger(0)
            var sentPromptBody = ""
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/guests/gemini-decisions-bridge/service/request" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"status":200,"body":"${passInner.replace("\"", "\\\"")}"}""")
                    messagesPath -> {
                        if (replyReadCount.getAndIncrement() == 0) {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"data":[{"id":"msg_old","type":"assistant","time":{"created":100,"completed":150},"content":[{"type":"text","text":"old reply"}]}],"cursor":{}}""")
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "data": [
                                        {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":500}},
                                        {"id":"msg_step2","type":"assistant","finish":"stop","time":{"created":400,"completed":450},"content":[{"type":"text","text":"All tests passed."}]},
                                        {"id":"msg_step1","type":"assistant","finish":"tool-calls","time":{"created":300,"completed":350},"content":[{"type":"text","text":"Running gradle suite."}]},
                                        {"id":"msg_user","type":"user","time":{"created":250},"text":"[voice]\nrun gradle tests"},
                                        {"id":"msg_old","type":"assistant","time":{"created":100,"completed":150},"content":[{"type":"text","text":"old reply"}]}
                                      ],
                                      "cursor":{}
                                    }
                                    """.trimIndent(),
                                )
                        }
                    }
                    "/api/session/ses_1/prompt" -> {
                        sentPromptBody = request.body.readUtf8()
                        promptSentLatch.countDown()
                        MockResponse().setResponseCode(200).setBody("""{"id":"msg_user"}""")
                    }
                    "/api/global/event/ws" -> MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send("""{"type":"ready","scope":"global"}""")
                                Thread {
                                    if (!promptSentLatch.await(10, TimeUnit.SECONDS)) return@Thread
                                    webSocket.send("""{"type":"event","eventId":"e0","payload":{"type":"session.synthetic","data":{"sessionID":"ses_1","metadata":{"source":"subagent"}}}}""")
                                    webSocket.send("""{"type":"event","eventId":"e1","payload":{"type":"permission.asked","data":{"sessionID":"ses_1","action":"bash"}}}""")
                                    if (!permissionSpokeLatch.await(10, TimeUnit.SECONDS)) return@Thread
                                    webSocket.send("""{"type":"event","eventId":"e2","payload":{"type":"permission.resolved","data":{"sessionID":"ses_1"}}}""")
                                    if (!permissionResolvedLatch.await(10, TimeUnit.SECONDS)) return@Thread
                                    webSocket.send("""{"type":"event","eventId":"e3","payload":{"type":"session.execution.succeeded","data":{"sessionID":"ses_1"}}}""")
                                }.start()
                            }
                        },
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val doneLatch = CountDownLatch(1)
                val baseUrl = server.url("/").toString().trimEnd('/')
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    permissionAlertDelayMs = 25L,
                    wireController = true,
                    onFinishedLatch = doneLatch,
                    onPermissionResolvedCallback = { permissionResolvedLatch.countDown() },
                    speakHook = { req ->
                        if (req.kind == AgentTurnRunner.TTS_KIND_PERMISSION) {
                            permissionSpokeLatch.countDown()
                        }
                        TtsPlaybackResult.COMPLETED
                    },
                )
                harness.pendingQuickTranscript = "run gradle tests"

                harness.runner.dispatchPrompt(fromStagedDraft = false)
                assertTrue("Expected turn completion", doneLatch.await(10, TimeUnit.SECONDS))

                assertTrue(sentPromptBody.contains("[voice]\\nrun gradle tests"))
                assertEquals(listOf("bash"), harness.postedAlerts)
                assertTrue(harness.cancelAlertCount.get() >= 2)
                assertEquals("All tests passed.", harness.lastReply)
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)
                assertEquals("msg_step2", harness.store.getReplyCursor(harness.sessionKey)?.lastHeardMessageId)
                assertTrue(harness.controller!!.feedState.value.unreadQueue.isEmpty())

                val permissionSpeak = harness.speakRequests.firstOrNull { it.kind == AgentTurnRunner.TTS_KIND_PERMISSION }
                assertNotNull(permissionSpeak)
                assertEquals(VoiceRole.OPERATOR, permissionSpeak?.role)
                assertEquals(TtsInputMode.RAW, permissionSpeak?.inputModeOverride)
                assertFalse(permissionSpeak?.notifySpokenSummary ?: true)

                val replySpeaks = harness.speakRequests.filter { it.kind == AgentTurnRunner.TTS_KIND_REPLY }
                assertEquals(listOf("Running gradle suite.", "All tests passed."), replySpeaks.map { it.text })
                assertEquals("Payments", replySpeaks.first().sessionLabel)
                assertTrue(replySpeaks.all { it.role == VoiceRole.AGENT })
                assertTrue(replySpeaks.all { it.notifySpokenSummary })
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `commit staged draft clears draft only after sendPrompt and 401 clears only failing server token`() =
        runBlocking {
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath ->
                        MockResponse().setResponseCode(401).setBody("Unauthorized")
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val doneLatch = CountDownLatch(1)
                val baseUrl = server.url("/").toString().trimEnd('/')
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    onFinishedLatch = doneLatch,
                )
                val draft = StagedDraft(
                    sessionKey = harness.sessionKey,
                    rawBursts = listOf("fix bug"),
                    organizedText = "Fix bug in service",
                    updatedAtMs = 1_000L,
                )
                harness.store.saveStagedDraft(draft)
                harness.stagedDraft = draft

                harness.runner.dispatchPrompt(fromStagedDraft = true)
                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))

                assertEquals(PttState.ERROR, harness.stateMachine.currentState)
                assertNull(harness.store.getServer(harness.serverId)?.token)
                val other = harness.store.getServers().first { it.id != harness.serverId }
                assertEquals("tok_other", other.token)
                // Draft must NOT be cleared if sendPrompt never succeeded
                assertNotNull(harness.store.getStagedDraft(harness.sessionKey))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `organizeAndSpeakDraft persists draft speaks RAW preview and activeSessionKey guard prevents stale UI mutation`() =
        runBlocking {
            val organizerStarted = CountDownLatch(1)
            val allowOrganizerFinish = CountDownLatch(1)
            val modeSwitch = AtomicBoolean(false)

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/small-model/generate" -> {
                        if (modeSwitch.get()) {
                            organizerStarted.countDown()
                            allowOrganizerFinish.await(15, TimeUnit.SECONDS)
                        }
                        MockResponse().setResponseCode(200)
                            .setBody("""{"text":"Organized prompt text."}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val doneLatch = CountDownLatch(1)
                val h1 = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.TRANSCRIBING_STAGE,
                    onFinishedLatch = doneLatch,
                )
                h1.runner.organizeAndSpeakDraft("uh make sure we test this")
                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))

                val saved = h1.store.getStagedDraft(h1.sessionKey)
                assertNotNull(saved)
                assertEquals("Organized prompt text.", saved?.organizedText)
                assertEquals(1, h1.speakRequests.size)
                assertEquals(VoiceRole.OPERATOR, h1.speakRequests[0].role)
                assertEquals(TtsInputMode.RAW, h1.speakRequests[0].inputModeOverride)
                assertEquals(AgentTurnRunner.TTS_KIND_DRAFT_PREVIEW, h1.speakRequests[0].kind)
                assertFalse(h1.speakRequests[0].notifySpokenSummary)
                assertEquals(PttState.STAGED_DRAFT, h1.stateMachine.currentState)

                // Now test reorganizeCurrentDraft while active session switches mid-flight
                modeSwitch.set(true)
                val h2 = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.STAGED_DRAFT,
                )
                val existingDraft = StagedDraft(
                    sessionKey = h2.sessionKey,
                    rawBursts = listOf("first"),
                    organizedText = "Original organized draft",
                    updatedAtMs = 1_000L,
                )
                h2.store.saveStagedDraft(existingDraft)
                h2.stagedDraft = existingDraft
                h2.lastTranscript = "Other session transcript"

                h2.runner.reorganizeCurrentDraft()
                assertTrue(organizerStarted.await(10, TimeUnit.SECONDS))
                h2.activeKeyOverride = "other_srv|other_ses|/other"
                allowOrganizerFinish.countDown()
                assertTrue(h2.organizingStoppedLatch.await(10, TimeUnit.SECONDS))

                // Saved in TokenStore under original sessionKey, but current session's UI state wasn't overwritten
                assertEquals("Organized prompt text.", h2.store.getStagedDraft(h2.sessionKey)?.organizedText)
                assertEquals("Other session transcript", h2.lastTranscript)
                assertEquals("Original organized draft", h2.stagedDraft?.organizedText)
                assertFalse(h2.organizingChanges.last())
            } finally {
                allowOrganizerFinish.countDown()
                scope.cancel()
            }
        }

    @Test
    fun `readLastReply refreshes from server speaks sequentially and handles offline cache vs 401`() =
        runBlocking {
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val responseMode = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path != messagesPath) return MockResponse().setResponseCode(404)
                    return when (responseMode.get()) {
                        0 -> MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "data": [
                                {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":400}},
                                {"id":"m2","type":"assistant","finish":"stop","time":{"created":300,"completed":350},"content":[{"type":"text","text":"Second part."}]},
                                {"id":"m1","type":"assistant","finish":"tool-calls","time":{"created":200,"completed":250},"content":[{"type":"text","text":"First part."}]},
                                {"id":"u1","type":"user","time":{"created":100},"text":"Explain"}
                              ],
                              "cursor":{}
                            }
                            """.trimIndent(),
                        )
                        1 -> MockResponse().setResponseCode(503).setBody("Offline")
                        else -> MockResponse().setResponseCode(401).setBody("Unauthorized")
                    }
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val done1 = CountDownLatch(1)
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.SPEAKING_TTS,
                    wireController = true,
                    onFinishedLatch = done1,
                )
                harness.runner.readLastReply()
                assertTrue(done1.await(10, TimeUnit.SECONDS))

                assertEquals(listOf("First part.", "Second part."), harness.speakRequests.map { it.text })
                assertEquals(AgentTurnRunner.TTS_KIND_REPLY, harness.speakRequests[0].kind)
                assertTrue(harness.speakRequests[0].isManualRead)
                assertTrue(harness.speakRequests.all { it.role == VoiceRole.AGENT })
                assertTrue(harness.speakRequests[0].notifySpokenSummary)
                assertEquals("Payments", harness.speakRequests[0].sessionLabel)
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)

                // Non-401 failure with populated cache falls back to cached turns
                val done2 = CountDownLatch(1)
                val h2 = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.SPEAKING_TTS,
                    wireController = true,
                    onFinishedLatch = done2,
                )
                responseMode.set(0)
                h2.controller!!.syncSessionTurns("seed")
                responseMode.set(1)
                h2.runner.readLastReply()
                assertTrue(done2.await(10, TimeUnit.SECONDS))
                assertEquals(listOf("First part.", "Second part."), h2.speakRequests.map { it.text })
                assertEquals(PttState.ARMED_IDLE, h2.stateMachine.currentState)

                // 401 failure MUST fail with auth error even when cache is populated
                val done3 = CountDownLatch(1)
                val h3 = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.SPEAKING_TTS,
                    wireController = true,
                    onFinishedLatch = done3,
                )
                responseMode.set(0)
                h3.controller!!.syncSessionTurns("seed")
                responseMode.set(2)
                h3.runner.readLastReply()
                assertTrue(done3.await(10, TimeUnit.SECONDS))
                assertEquals(PttState.ERROR, h3.stateMachine.currentState)
                assertNull(h3.store.getServer(h3.serverId)?.token)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `speakPendingReplies drains queued unread items sequentially including arrivals during playback`() =
        runBlocking {
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val bodyRef = AtomicReference(
                """
                {
                  "data": [
                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"First async reply."}]},
                    {"id":"u1","type":"user","time":{"created":100},"text":"Start"}
                  ],
                  "cursor":{}
                }
                """.trimIndent(),
            )
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> MockResponse().setResponseCode(200).setBody(bodyRef.get())
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val doneLatch = CountDownLatch(1)
                lateinit var harness: Harness
                harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.SPEAKING_TTS,
                    wireController = true,
                    onFinishedLatch = doneLatch,
                    speakHook = { req ->
                        if (req.text == "First async reply.") {
                            // Mid-playback async arrival
                            bodyRef.set(
                                """
                                {
                                  "data": [
                                    {"id":"idle_2","type":"idle","outcome":"succeeded","time":{"created":600}},
                                    {"id":"a2","type":"assistant","finish":"stop","time":{"created":500,"completed":550},"content":[{"type":"text","text":"Arrived mid playback."}]},
                                    {"id":"syn_2","type":"synthetic","time":{"created":400},"metadata":{"source":"subagent","agent":"build"},"text":"<subagent>done</subagent>"},
                                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"First async reply."}]},
                                    {"id":"u1","type":"user","time":{"created":100},"text":"Start"}
                                  ],
                                  "cursor":{}
                                }
                                """.trimIndent(),
                            )
                            harness.controller!!.syncSessionTurns("mid_playback_arrival")
                        }
                        TtsPlaybackResult.COMPLETED
                    },
                )
                harness.store.saveReplyCursor(
                    harness.sessionKey,
                    SessionReplyCursor(
                        armedBaselineMessageId = SessionTurnProjection.SESSION_START_BASELINE,
                        updatedAtMs = 1L,
                    ),
                )
                harness.controller!!.syncSessionTurns("initial")
                harness.runner.speakPendingReplies()

                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
                assertEquals(
                    listOf("First async reply.", "Arrived mid playback."),
                    harness.speakRequests.map { it.text },
                )
                assertTrue(harness.speakRequests.all { it.role == VoiceRole.AGENT })
                assertEquals("a2", harness.store.getReplyCursor(harness.sessionKey)?.lastHeardMessageId)
                assertTrue(harness.controller.feedState.value.unreadQueue.isEmpty())
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `speakPendingReplies and readLastReply fail loudly instead of stranding SPEAKING_TTS when pinned session is missing`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val done1 = CountDownLatch(1)
                val h1 = createHarness(scope, baseUrl, initialState = PttState.SPEAKING_TTS, onFinishedLatch = done1)
                h1.store.updatePinnedSession(h1.serverId, null)
                h1.runner.speakPendingReplies()
                assertTrue(done1.await(10, TimeUnit.SECONDS))
                assertEquals(PttState.ERROR, h1.stateMachine.currentState)

                val done2 = CountDownLatch(1)
                val h2 = createHarness(scope, baseUrl, initialState = PttState.SPEAKING_TTS, onFinishedLatch = done2)
                h2.store.updatePinnedSession(h2.serverId, null)
                h2.runner.readLastReply()
                assertTrue(done2.await(10, TimeUnit.SECONDS))
                assertEquals(PttState.ERROR, h2.stateMachine.currentState)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `when quickTurnDirectAnswer is disabled by default even answer_directly passes prompt straight through while LiveTuning stays active`() =
        runBlocking {
            val answerInner = """{"model":"gemini-decision-1","answers":{"route":{"choice":"answer_directly"},"tuning_detail":{"choice":"none"},"tuning_mode":{"choice":"none"}}}"""
            val promptSentLatch = CountDownLatch(1)
            val replyReadCount = AtomicInteger(0)
            var sentPromptBody = ""
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/guests/gemini-decisions-bridge/service/request" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"status":200,"body":"${answerInner.replace("\"", "\\\"")}"}""")
                    "/api/small-model/generate" ->
                        MockResponse().setResponseCode(500).setBody("Must not be called when direct answers disabled")
                    messagesPath -> {
                        if (replyReadCount.getAndIncrement() == 0) {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"data":[{"id":"msg_old","type":"assistant","content":[{"type":"text","text":"Previous reply"}]}]}""")
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"data":[{"id":"idle_2","type":"idle","outcome":"succeeded","time":{"created":300}},{"id":"msg_new","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"Session answered directly."}]},{"id":"msg_old","type":"assistant","content":[{"type":"text","text":"Previous reply"}]}]}""")
                        }
                    }
                    "/api/session/ses_1/prompt" -> {
                        sentPromptBody = request.body.readUtf8()
                        promptSentLatch.countDown()
                        MockResponse().setResponseCode(200).setBody("""{"id":"msg_u2"}""")
                    }
                    "/api/global/event/ws" -> MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send("""{"type":"ready","scope":"global"}""")
                                Thread {
                                    promptSentLatch.await(10, TimeUnit.SECONDS)
                                    webSocket.send("""{"type":"event","eventId":"e1","payload":{"type":"session.execution.succeeded","data":{"sessionID":"ses_1"}}}""")
                                }.start()
                            }
                        },
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val doneLatch = CountDownLatch(1)
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    onFinishedLatch = doneLatch,
                )
                assertFalse(harness.store.getEffectiveQuickTurnDirectAnswer(harness.serverId))
                harness.lastReply = "Previous reply"
                harness.pendingQuickTranscript = "What was option 2?"

                harness.runner.dispatchPrompt(fromStagedDraft = false)
                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))

                assertTrue(sentPromptBody.contains("[voice]\\nWhat was option 2?"))
                assertTrue(harness.directAnswers.filterNotNull().isEmpty())
                assertEquals(listOf("Session answered directly."), harness.speakRequests.map { it.text })
                assertEquals(AgentTurnRunner.TTS_KIND_REPLY, harness.speakRequests[0].kind)
                assertEquals(VoiceRole.AGENT, harness.speakRequests[0].role)

                // And LiveTuning still works even when quickTurnDirectAnswer is disabled
                val liveInner = """{"model":"gemini-decision-1","answers":{"route":{"choice":"live_tuning"},"tuning_detail":{"choice":"detailed"},"tuning_mode":{"choice":"none"}}}"""
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/api/guests/gemini-decisions-bridge/service/request" ->
                            MockResponse().setResponseCode(200)
                                .setBody("""{"status":200,"body":"${liveInner.replace("\"", "\\\"")}"}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                val liveDone = CountDownLatch(1)
                val hLive = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    onFinishedLatch = liveDone,
                )
                assertFalse(hLive.store.getEffectiveQuickTurnDirectAnswer(hLive.serverId))
                hLive.pendingQuickTranscript = "Switch to detailed"
                hLive.runner.dispatchPrompt(fromStagedDraft = false)
                assertTrue(liveDone.await(10, TimeUnit.SECONDS))
                assertEquals(SpokenDetailLevel.DETAILED, hLive.store.getEffectiveSpokenDetailLevel(hLive.serverId))
                assertEquals(AgentTurnRunner.TTS_KIND_CONTROL, hLive.speakRequests.single().kind)
                assertEquals(VoiceRole.OPERATOR, hLive.speakRequests.single().role)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `finalizeQuickTranscript preserves raw transcript verbatim without calling small-model generate`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val smallModelHits = AtomicInteger(0)
                val baseUrl = server.url("/").toString().trimEnd('/')
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.path == OpenChamberHttp.SMALL_MODEL_GENERATE_PATH) {
                            smallModelHits.incrementAndGet()
                        }
                        return MockResponse().setResponseCode(500)
                    }
                }
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.TRANSCRIBING_SEND,
                )

                val raw = "  um actually check foo_bar.kt --no-verify please  "
                assertFalse(harness.store.getEffectiveQuickTranscriptCleanup(harness.serverId))
                harness.runner.finalizeQuickTranscript(
                    serverId = harness.serverId,
                    serverUrl = baseUrl,
                    sessionKey = harness.sessionKey,
                    pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                    rawTranscript = raw,
                )

                assertEquals(0, smallModelHits.get())
                assertEquals("um actually check foo_bar.kt --no-verify please", harness.pendingQuickTranscript)
                assertEquals("um actually check foo_bar.kt --no-verify please", harness.lastTranscript)
                assertEquals(PttState.SEND_GRACE, harness.stateMachine.currentState)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `finalizeQuickTranscript runs small-model cleanup when quickTranscriptCleanup is enabled`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val smallModelHits = AtomicInteger(0)
                val baseUrl = server.url("/").toString().trimEnd('/')
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.path == OpenChamberHttp.SMALL_MODEL_GENERATE_PATH) {
                            smallModelHits.incrementAndGet()
                            return MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"text":"maybe check foo_bar.kt --no-verify please"}""")
                        }
                        return MockResponse().setResponseCode(404)
                    }
                }
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.TRANSCRIBING_SEND,
                )
                harness.store.saveQuickTranscriptCleanup(true)

                val raw = "  um maybe check foo_bar.kt --no-verify please  "
                harness.runner.finalizeQuickTranscript(
                    serverId = harness.serverId,
                    serverUrl = baseUrl,
                    sessionKey = harness.sessionKey,
                    pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                    rawTranscript = raw,
                )

                assertEquals(1, smallModelHits.get())
                assertEquals("maybe check foo_bar.kt --no-verify please", harness.pendingQuickTranscript)
                assertEquals("maybe check foo_bar.kt --no-verify please", harness.lastTranscript)
                assertEquals(PttState.SEND_GRACE, harness.stateMachine.currentState)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `LiveTuning persists audioCueMode in TokenStore`() = runBlocking {
        val liveCueInner = """{"model":"gemini-decision-1","answers":{"route":{"choice":"live_tuning"},"tuning_detail":{"choice":"none"},"tuning_mode":{"choice":"none"},"tuning_cues":{"choice":"vocal"}}}"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/guests/gemini-decisions-bridge/service/request" ->
                    MockResponse().setResponseCode(200)
                        .setBody("""{"status":200,"body":"${liveCueInner.replace("\"", "\\\"")}"}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val doneLatch = CountDownLatch(1)
            val harness = createHarness(
                scope = scope,
                baseUrl = baseUrl,
                initialState = PttState.WAITING_AGENT,
                onFinishedLatch = doneLatch,
            )
            assertEquals(AudioCueMode.HYBRID, harness.store.getEffectiveAudioCueMode(harness.serverId))
            harness.pendingQuickTranscript = "Turn on vocal cues"

            harness.runner.dispatchPrompt(fromStagedDraft = false)
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))

            assertEquals(AudioCueMode.VOCAL, harness.store.getEffectiveAudioCueMode(harness.serverId))
            assertEquals("Switched to Vocal cues.", harness.speakRequests.single().text)
        } finally {
            scope.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `runAgentTurn emits STILL_WORKING cue once after delay and cancels on early permission or completion`() =
        runBlocking {
            val eventsFlow = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
            val playedCues = CopyOnWriteArrayList<CueEvent>()
            val stillWorkingLatch = CountDownLatch(1)
            val promptSentLatch = AtomicReference(CountDownLatch(1))
            val replyReadCount = AtomicInteger(0)
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> {
                        if (replyReadCount.getAndIncrement() == 0) {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"data":[{"id":"msg_old","type":"assistant","time":{"created":100,"completed":150},"content":[{"type":"text","text":"old"}]}],"cursor":{}}""")
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "data": [
                                        {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                                        {"id":"msg_new","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"Done."}]},
                                        {"id":"msg_u1","type":"user","time":{"created":180},"text":"[voice]\nRun slow build"},
                                        {"id":"msg_old","type":"assistant","time":{"created":100,"completed":150},"content":[{"type":"text","text":"old"}]}
                                      ],
                                      "cursor":{}
                                    }
                                    """.trimIndent(),
                                )
                        }
                    }
                    "/api/session/ses_1/prompt" -> {
                        promptSentLatch.get().countDown()
                        MockResponse().setResponseCode(200).setBody("""{"id":"msg_u1"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val done1 = CountDownLatch(1)
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    onFinishedLatch = done1,
                    onPlayCue = { cue ->
                        playedCues += cue
                        if (cue == CueEvent.STILL_WORKING) {
                            stillWorkingLatch.countDown()
                        }
                    },
                    stillWorkingCueDelayMs = 80L,
                    observeTurnEventsOverride = { _, _ ->
                        eventsFlow.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                )

                // 1. Slow turn -> STILL_WORKING fires once
                val turn1Job = scope.launch {
                    harness.runner.runAgentTurn(
                        serverId = harness.serverId,
                        serverUrl = baseUrl,
                        pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                        promptText = "Run slow build",
                        fromStagedDraft = false,
                    )
                }
                assertTrue(promptSentLatch.get().await(10, TimeUnit.SECONDS))
                assertTrue(stillWorkingLatch.await(10, TimeUnit.SECONDS))
                assertEquals(listOf(CueEvent.STILL_WORKING), playedCues.toList())

                eventsFlow.emit(TurnEvent.Completed)
                turn1Job.join()
                assertTrue(done1.await(10, TimeUnit.SECONDS))
                assertEquals(listOf(CueEvent.STILL_WORKING), playedCues.toList())
                assertFalse(harness.speakRequests.last().isManualRead)

                // 2. PermissionAsked before delay cancels stillWorkingJob while state stays WAITING_AGENT
                // Driven via standalone TestCoroutineScheduler + UnconfinedTestDispatcher(timerScheduler) with real Dispatchers.IO.
                val timerScheduler = TestCoroutineScheduler()
                val virtualTimerDispatcher = UnconfinedTestDispatcher(timerScheduler)
                val eventsFlow2 = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
                val playedCues2 = CopyOnWriteArrayList<CueEvent>()
                val promptSent2 = CountDownLatch(1)
                val loopReadyFence = CountDownLatch(1)
                val watchForDisconnectClock = AtomicBoolean(false)
                val permissionScheduledFence = CountDownLatch(1)
                val permissionAlertPosted = CountDownLatch(1)
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        messagesPath -> MockResponse().setResponseCode(200)
                            .setBody("""{"data":[{"id":"msg_old","type":"assistant","time":{"created":100,"completed":150},"content":[{"type":"text","text":"old"}]}],"cursor":{}}""")
                        "/api/session/ses_1/prompt" -> {
                            promptSent2.countDown()
                            MockResponse().setResponseCode(200).setBody("""{"id":"msg_u2"}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                val done2 = CountDownLatch(1)
                val h2 = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    permissionAlertDelayMs = 10_000L,
                    stillWorkingCueDelayMs = AgentTurnRunner.DEFAULT_STILL_WORKING_DELAY_MS,
                    ioDispatcher = Dispatchers.IO,
                    timerDispatcher = virtualTimerDispatcher,
                    clockElapsedMs = {
                        if (watchForDisconnectClock.get()) {
                            permissionScheduledFence.countDown()
                        }
                        timerScheduler.currentTime
                    },
                    onFinishedLatch = done2,
                    onPostPermissionAlertCallback = { permissionAlertPosted.countDown() },
                    onCancelPermissionAlertCallback = { loopReadyFence.countDown() },
                    onPlayCue = { cue -> playedCues2 += cue },
                    observeTurnEventsOverride = { _, _ ->
                        eventsFlow2.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                )
                val seededDraft = StagedDraft(
                    sessionKey = h2.sessionKey,
                    rawBursts = listOf("check"),
                    organizedText = "Run quick permission check",
                    updatedAtMs = 1L,
                )
                h2.store.saveStagedDraft(seededDraft)
                h2.stagedDraft = seededDraft

                val turn2Job = scope.launch(Dispatchers.IO) {
                    h2.runner.runAgentTurn(
                        serverId = h2.serverId,
                        serverUrl = baseUrl,
                        pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                        promptText = "Run quick permission check",
                        fromStagedDraft = true,
                    )
                }
                assertTrue(promptSent2.await(10, TimeUnit.SECONDS))
                // Causal FIFO sentinel #1: proves sendPrompt completed, stagedDraft cleared, stillWorkingJob registered,
                // and runAgentTurn is actively consuming turnLoopEvents at virtual t=0ms.
                eventsFlow2.emit(TurnEvent.PermissionResolved)
                assertTrue(loopReadyFence.await(10, TimeUnit.SECONDS))
                assertNull(h2.stagedDraft)
                assertEquals(0L, timerScheduler.currentTime)

                // PermissionAsked arrives at t=0ms -> cancels stillWorkingJob and schedules permissionDelayJob (10_000ms).
                // Causal FIFO sentinel #2 (StreamDisconnected -> clockElapsedMs) proves PermissionAsked finished before advancing time.
                watchForDisconnectClock.set(true)
                eventsFlow2.emit(TurnEvent.PermissionAsked("bash"))
                eventsFlow2.emit(TurnEvent.StreamDisconnected)
                assertTrue(permissionScheduledFence.await(10, TimeUnit.SECONDS))

                // Advance past stillWorkingCueDelayMs (8_000ms) while still below permissionAlertDelayMs (10_000ms)
                timerScheduler.advanceTimeBy(8_500L)
                timerScheduler.runCurrent()
                assertEquals(PttState.WAITING_AGENT, h2.stateMachine.currentState)
                assertTrue(CueEvent.STILL_WORKING !in playedCues2)

                // Advancing to 10_000ms enqueues PermissionAlertDue and transitions to PERMISSION_BLOCKED cleanly
                timerScheduler.advanceTimeBy(1_500L)
                timerScheduler.runCurrent()
                assertTrue(permissionAlertPosted.await(10, TimeUnit.SECONDS))
                assertEquals(PttState.PERMISSION_BLOCKED, h2.stateMachine.currentState)
                assertTrue(CueEvent.STILL_WORKING !in playedCues2)

                eventsFlow2.emit(TurnEvent.Interrupted("cancelled"))
                turn2Job.join()
                assertTrue(done2.await(10, TimeUnit.SECONDS))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `runAgentTurn survives earlier turn Completed via TurnStillRunning and settles on sentUserMessageId turn`() =
        runBlocking {
            val eventsFlow = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
            val promptSentLatch = CountDownLatch(1)
            val firstCompletedFetchedLatch = CountDownLatch(1)
            val getCount = AtomicInteger(0)
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val currentBody = AtomicReference(
                """
                {
                  "data": [
                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":200}},
                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":150,"completed":180},"content":[{"type":"text","text":"Earlier reply"}]},
                    {"id":"u1","type":"user","time":{"created":100},"text":"One"}
                  ],
                  "cursor":{}
                }
                """.trimIndent(),
            )

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> {
                        // GET #1 = baseline in createHarness.bindSession / runAgentTurn; post-prompt Completed triggers next GET
                        if (promptSentLatch.count == 0L && getCount.incrementAndGet() >= 1) {
                            firstCompletedFetchedLatch.countDown()
                        }
                        MockResponse().setResponseCode(200).setBody(currentBody.get())
                    }
                    "/api/session/ses_1/prompt" -> {
                        promptSentLatch.countDown()
                        MockResponse().setResponseCode(200).setBody("""{"id":"u2"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val doneLatch = CountDownLatch(1)
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    wireController = true,
                    onFinishedLatch = doneLatch,
                    observeTurnEventsOverride = { _, _ ->
                        eventsFlow.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                )

                val turnJob = scope.launch {
                    harness.runner.runAgentTurn(
                        serverId = harness.serverId,
                        serverUrl = baseUrl,
                        pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                        promptText = "Second prompt",
                        fromStagedDraft = false,
                    )
                }
                assertTrue(promptSentLatch.await(10, TimeUnit.SECONDS))

                // Earlier turn's Completed arrives while u2 is not yet visible -> TurnStillRunning keeps WAITING_AGENT
                eventsFlow.emit(TurnEvent.Completed)
                assertTrue(firstCompletedFetchedLatch.await(10, TimeUnit.SECONDS))
                assertEquals(PttState.WAITING_AGENT, harness.stateMachine.currentState)
                assertTrue(harness.speakRequests.isEmpty())

                // Real reply for u2 completes
                currentBody.set(
                    """
                    {
                      "data": [
                        {"id":"idle_2","type":"idle","outcome":"succeeded","time":{"created":500}},
                        {"id":"a2","type":"assistant","finish":"stop","time":{"created":400,"completed":450},"content":[{"type":"text","text":"Final reply for u2"}]},
                        {"id":"u2","type":"user","time":{"created":300},"text":"[voice]\nSecond prompt"},
                        {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":200}},
                        {"id":"a1","type":"assistant","finish":"stop","time":{"created":150,"completed":180},"content":[{"type":"text","text":"Earlier reply"}]},
                        {"id":"u1","type":"user","time":{"created":100},"text":"One"}
                      ],
                      "cursor":{}
                    }
                    """.trimIndent(),
                )
                eventsFlow.emit(TurnEvent.Completed)
                turnJob.join()
                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))

                assertEquals(listOf("Final reply for u2"), harness.speakRequests.map { it.text })
                assertEquals("a2", harness.store.getReplyCursor(harness.sessionKey)?.lastHeardMessageId)
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `runAgentTurn retries FlushLagRetryNeeded and recovers Reply 1 after 250ms`() =
        runBlocking {
            val eventsFlow = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
            val promptSentLatch = CountDownLatch(1)
            val getCount = AtomicInteger(0)
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> {
                        when (getCount.getAndIncrement()) {
                            0 -> MockResponse().setResponseCode(200).setBody("""{"data":[],"cursor":{}}""")
                            1 -> MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "data": [
                                    {"id":"a1","type":"assistant","time":{"created":200},"content":[{"type":"text","text":"Partial..."}]},
                                    {"id":"u1","type":"user","time":{"created":100},"text":"[voice]\nPrompt 1"}
                                  ],
                                  "cursor":{}
                                }
                                """.trimIndent(),
                            )
                            else -> MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "data": [
                                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"Recovered after lag."}]},
                                    {"id":"u1","type":"user","time":{"created":100},"text":"[voice]\nPrompt 1"}
                                  ],
                                  "cursor":{}
                                }
                                """.trimIndent(),
                            )
                        }
                    }
                    "/api/session/ses_1/prompt" -> {
                        promptSentLatch.countDown()
                        MockResponse().setResponseCode(200).setBody("""{"id":"u1"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val doneLatch = CountDownLatch(1)
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    wireController = true,
                    onFinishedLatch = doneLatch,
                    observeTurnEventsOverride = { _, _ ->
                        eventsFlow.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                )

                val turnJob = scope.launch {
                    harness.runner.runAgentTurn(
                        serverId = harness.serverId,
                        serverUrl = baseUrl,
                        pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                        promptText = "Prompt 1",
                        fromStagedDraft = false,
                    )
                }
                assertTrue(promptSentLatch.await(10, TimeUnit.SECONDS))
                eventsFlow.emit(TurnEvent.Completed)
                turnJob.join()

                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
                assertTrue(getCount.get() >= 3)
                assertEquals(listOf("Recovered after lag."), harness.speakRequests.map { it.text })
                assertEquals("a1", harness.store.getReplyCursor(harness.sessionKey)?.lastHeardMessageId)
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `PreemptWithManualRead does not call markItemHeard on ABORTED reply and mid-sync abort skips speaking`() =
        runBlocking {
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val body = """
                {
                  "data": [
                    {"id":"idle_2","type":"idle","outcome":"succeeded","time":{"created":500}},
                    {"id":"a2","type":"assistant","finish":"stop","time":{"created":450,"completed":480},"content":[{"type":"text","text":"Second reply"}]},
                    {"id":"u2","type":"user","time":{"created":400},"text":"Two"},
                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"First reply"}]},
                    {"id":"u1","type":"user","time":{"created":100},"text":"One"}
                  ],
                  "cursor":{}
                }
            """.trimIndent()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> MockResponse().setResponseCode(200).setBody(body)
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val doneLatch = CountDownLatch(1)
                val firstSpeakStarted = CountDownLatch(1)
                val releaseFirstSpeak = CompletableDeferred<Unit>()
                val stoppedFlag = AtomicBoolean(false)
                var heardAtManualStart: String? = "UNSET"
                lateinit var harness: Harness
                harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.SPEAKING_TTS,
                    wireController = true,
                    onFinishedLatch = doneLatch,
                    stopTts = {
                        stoppedFlag.set(true)
                        releaseFirstSpeak.complete(Unit)
                    },
                    speakHook = { req ->
                        if (!req.isManualRead && req.messageId == "a1") {
                            firstSpeakStarted.countDown()
                            releaseFirstSpeak.await()
                            if (stoppedFlag.get()) TtsPlaybackResult.ABORTED else TtsPlaybackResult.COMPLETED
                        } else {
                            if (req.isManualRead && req.messageId == "a1") {
                                heardAtManualStart = harness.store.getReplyCursor(harness.sessionKey)?.lastHeardMessageId
                            }
                            TtsPlaybackResult.COMPLETED
                        }
                    },
                )
                harness.store.saveReplyCursor(
                    harness.sessionKey,
                    SessionReplyCursor(armedBaselineMessageId = SessionTurnProjection.SESSION_START_BASELINE, updatedAtMs = 1L),
                )
                harness.controller!!.syncSessionTurns("seed")
                harness.runner.speakPendingReplies()

                assertTrue(firstSpeakStarted.await(10, TimeUnit.SECONDS))
                harness.runner.readLastReply()
                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))

                // The aborted auto-speak of a1 must NOT have marked a1 heard before ManualRead started!
                assertNull(heardAtManualStart)
                // ManualRead then spoke both a1 & a2 to COMPLETED and marked a2 heard at the end
                assertEquals(listOf("a1", "a1", "a2"), harness.speakRequests.map { it.messageId })
                assertEquals("a2", harness.store.getReplyCursor(harness.sessionKey)?.lastHeardMessageId)
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)

                // Part 2: Mid-sync cancellation inside PreemptWithManualRead aborts BEFORE speakTts
                val syncEntered = CountDownLatch(1)
                val allowSyncExit = CompletableDeferred<Unit>()
                val h2 = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.SPEAKING_TTS,
                    wireController = true,
                    onSyncForManualReadAloudOverride = {
                        syncEntered.countDown()
                        allowSyncExit.await()
                    },
                )
                h2.runner.readLastReply()
                assertTrue(syncEntered.await(10, TimeUnit.SECONDS))
                h2.runner.cancelSpeechJobs()
                allowSyncExit.complete(Unit)
                withTimeout(10_000L) {
                    h2.runner.awaitSpeechIdle()
                }
                assertTrue(h2.speakRequests.isEmpty())
                assertFalse(h2.runner.isPlaybackActive)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `EnqueueOperatorSpeech queues FIFO without killing active reply speech then drains trailing items before onTtsFinished`() =
        runBlocking {
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val bodyRef = AtomicReference(
                """
                {
                  "data": [
                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"First reply."}]},
                    {"id":"u1","type":"user","time":{"created":100},"text":"One"}
                  ],
                  "cursor":{}
                }
                """.trimIndent(),
            )
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> MockResponse().setResponseCode(200).setBody(bodyRef.get())
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val doneLatch = CountDownLatch(1)
                val finishedCount = AtomicInteger(0)
                val stopCalls = AtomicInteger(0)
                val a1Started = CountDownLatch(1)
                val allowA1Finish = CompletableDeferred<Unit>()

                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.SPEAKING_TTS,
                    wireController = true,
                    onFinishedLatch = doneLatch,
                    onTtsFinishedCallback = { finishedCount.incrementAndGet() },
                    stopTts = { stopCalls.incrementAndGet() },
                    speakHook = { req ->
                        if (req.messageId == "a1") {
                            a1Started.countDown()
                            allowA1Finish.await()
                        }
                        TtsPlaybackResult.COMPLETED
                    },
                )

                harness.store.saveReplyCursor(
                    harness.sessionKey,
                    SessionReplyCursor(armedBaselineMessageId = SessionTurnProjection.SESSION_START_BASELINE, updatedAtMs = 1L),
                )
                harness.controller!!.syncSessionTurns("seed")
                harness.runner.speakPendingReplies()
                assertTrue(a1Started.await(10, TimeUnit.SECONDS))

                // Enqueue operator speech + add trailing reply a2 while a1 is still speaking
                harness.runner.enqueueOperatorSpeech(
                    serverId = harness.serverId,
                    serverUrl = baseUrl,
                    pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                    text = "Switched to Detailed.",
                    speechKind = AgentTurnRunner.TTS_KIND_CONTROL,
                )
                bodyRef.set(
                    """
                    {
                      "data": [
                        {"id":"idle_2","type":"idle","outcome":"succeeded","time":{"created":600}},
                        {"id":"a2","type":"assistant","finish":"stop","time":{"created":500,"completed":550},"content":[{"type":"text","text":"Trailing auto reply."}]},
                        {"id":"u2","type":"user","time":{"created":400},"text":"Two"},
                        {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                        {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"First reply."}]},
                        {"id":"u1","type":"user","time":{"created":100},"text":"One"}
                      ],
                      "cursor":{}
                    }
                    """.trimIndent(),
                )
                harness.controller.syncSessionTurns("trailing_arrival")

                // Unblock a1 -> FIFO order must be a1 -> operator speech -> trailing a2, then single onTtsFinished()
                assertEquals(0, stopCalls.get())
                assertEquals(0, finishedCount.get())
                allowA1Finish.complete(Unit)

                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
                assertEquals(0, stopCalls.get())
                assertEquals(1, finishedCount.get())
                assertEquals(
                    listOf("First reply.", "Switched to Detailed.", "Trailing auto reply."),
                    harness.speakRequests.map { it.text },
                )
                assertEquals(
                    listOf(VoiceRole.AGENT, VoiceRole.OPERATOR, VoiceRole.AGENT),
                    harness.speakRequests.map { it.role },
                )
                assertEquals("a2", harness.store.getReplyCursor(harness.sessionKey)?.lastHeardMessageId)
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `PermissionAsked and PermissionResolved cancel only permission speech without killing unrelated speech`() =
        runBlocking {
            val eventsFlow = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
            val promptSentLatch = CountDownLatch(1)
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val currentBody = AtomicReference("""{"data":[],"cursor":{}}""")

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> MockResponse().setResponseCode(200).setBody(currentBody.get())
                    "/api/session/ses_1/prompt" -> {
                        promptSentLatch.countDown()
                        MockResponse().setResponseCode(200).setBody("""{"id":"u1"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val doneLatch = CountDownLatch(1)
                val focusEntries = AtomicInteger(0)
                val focusExits = AtomicInteger(0)
                val focusExitedLatch = CountDownLatch(1)
                val stopCalls = AtomicInteger(0)
                val permStarted = CountDownLatch(1)
                val permCancelled = CountDownLatch(1)
                val allowPermExit = CompletableDeferred<Unit>()

                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    permissionAlertDelayMs = 20L,
                    wireController = true,
                    onFinishedLatch = doneLatch,
                    stopTts = {
                        stopCalls.incrementAndGet()
                    },
                    withStandalonePlaybackFocus = { block ->
                        focusEntries.incrementAndGet()
                        try {
                            block()
                        } finally {
                            focusExits.incrementAndGet()
                            focusExitedLatch.countDown()
                        }
                    },
                    speakHook = { req ->
                        if (req.kind == AgentTurnRunner.TTS_KIND_PERMISSION) {
                            permStarted.countDown()
                            try {
                                allowPermExit.await()
                                TtsPlaybackResult.COMPLETED
                            } catch (ce: CancellationException) {
                                permCancelled.countDown()
                                throw ce
                            }
                        } else {
                            TtsPlaybackResult.COMPLETED
                        }
                    },
                    observeTurnEventsOverride = { _, _ ->
                        eventsFlow.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                )

                val turnJob = scope.launch {
                    harness.runner.runAgentTurn(
                        serverId = harness.serverId,
                        serverUrl = baseUrl,
                        pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                        promptText = "Run bash",
                        fromStagedDraft = false,
                    )
                }
                assertTrue(promptSentLatch.await(10, TimeUnit.SECONDS))

                eventsFlow.emit(TurnEvent.PermissionAsked("bash"))
                assertTrue(permStarted.await(10, TimeUnit.SECONDS))
                assertEquals(PttState.PERMISSION_BLOCKED, harness.stateMachine.currentState)
                assertEquals(1, focusEntries.get())

                // Resolving permission cancels ONLY the permission alert job directly without calling global stopTts() or onTtsFinished()
                eventsFlow.emit(TurnEvent.PermissionResolved)
                assertTrue(permCancelled.await(10, TimeUnit.SECONDS))
                assertTrue(focusExitedLatch.await(10, TimeUnit.SECONDS))
                assertEquals(0, stopCalls.get())
                assertEquals(1, focusExits.get())
                assertEquals(1L, doneLatch.count)
                assertEquals(PttState.WAITING_AGENT, harness.stateMachine.currentState)

                // Turn completes with reply -> speaks cleanly
                currentBody.set(
                    """
                    {
                      "data": [
                        {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                        {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"Command finished."}]},
                        {"id":"u1","type":"user","time":{"created":100},"text":"[voice]\nRun bash"}
                      ],
                      "cursor":{}
                    }
                    """.trimIndent(),
                )
                eventsFlow.emit(TurnEvent.Completed)
                turnJob.join()
                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
                assertEquals(
                    listOf(AgentTurnRunner.TTS_KIND_PERMISSION, AgentTurnRunner.TTS_KIND_REPLY),
                    harness.speakRequests.map { it.kind },
                )
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)

                // Part 2: PermissionResolved while unrelated speech is active must NOT call stopTts()
                val unrelatedEvents = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 4)
                val h2PromptSent = CountDownLatch(1)
                val h2CancelAlertLatch = CountDownLatch(1)
                val h2UnrelatedDone = CountDownLatch(1)
                val h2StopCalls = AtomicInteger(0)
                val h2SpeakStarted = CountDownLatch(1)
                val h2AllowSpeakFinish = CompletableDeferred<Unit>()
                currentBody.set(
                    """
                    {
                      "data": [
                        {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                        {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"Unrelated active speech."}]},
                        {"id":"u1","type":"user","time":{"created":100},"text":"One"}
                      ],
                      "cursor":{}
                    }
                    """.trimIndent(),
                )
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        messagesPath -> MockResponse().setResponseCode(200).setBody(currentBody.get())
                        "/api/session/ses_1/prompt" -> {
                            h2PromptSent.countDown()
                            MockResponse().setResponseCode(200).setBody("""{"id":"u2"}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                val h2 = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.SPEAKING_TTS,
                    wireController = true,
                    onFinishedLatch = h2UnrelatedDone,
                    onCancelPermissionAlertCallback = { h2CancelAlertLatch.countDown() },
                    stopTts = { h2StopCalls.incrementAndGet() },
                    speakHook = {
                        h2SpeakStarted.countDown()
                        h2AllowSpeakFinish.await()
                        TtsPlaybackResult.COMPLETED
                    },
                    observeTurnEventsOverride = { _, _ ->
                        unrelatedEvents.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                )
                h2.store.saveReplyCursor(
                    h2.sessionKey,
                    SessionReplyCursor(armedBaselineMessageId = SessionTurnProjection.SESSION_START_BASELINE, updatedAtMs = 1L),
                )
                h2.controller!!.syncSessionTurns("seed")
                h2.runner.speakPendingReplies()
                assertTrue(h2SpeakStarted.await(10, TimeUnit.SECONDS))

                val bgTurn = scope.launch {
                    h2.runner.runAgentTurn(
                        serverId = h2.serverId,
                        serverUrl = baseUrl,
                        pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                        promptText = "Check",
                        fromStagedDraft = false,
                    )
                }
                assertTrue(h2PromptSent.await(10, TimeUnit.SECONDS))
                unrelatedEvents.emit(TurnEvent.PermissionResolved)
                assertTrue(h2CancelAlertLatch.await(10, TimeUnit.SECONDS))
                assertEquals(0, h2StopCalls.get())

                h2AllowSpeakFinish.complete(Unit)
                assertTrue(h2UnrelatedDone.await(10, TimeUnit.SECONDS))
                assertEquals("a1", h2.store.getReplyCursor(h2.sessionKey)?.lastHeardMessageId)
                bgTurn.cancel()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `real TtsPlayer with SpeechCoordinator handles rapid preemptWithManualRead preemptWithDraftPreview self-healing abort and direct cancelPermissionAlert`() =
        runBlocking {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val store = TokenStore(InMemoryPrefs())
            val srv = store.upsertServer(baseUrl, label = "Local", token = "tok_primary", makeActive = true)
            val pinned = PinnedSession("ses_1", "/proj", "Payments")
            store.updatePinnedSession(srv.id, pinned)
            val sessionKey = TokenStore.sessionKeyFor(srv.id, pinned)
            val http = OpenChamberHttp.createClient(
                tokenForUrlProvider = { url -> store.getTokenForUrl(url) },
                directoryForUrlProvider = { url -> store.getDirectoryForUrl(url) },
            )
            val sessionClient = SessionClient(http)
            val ttsClient = TtsClient(http)

            val speakerLock = Any()
            var activeCancel: CompletableDeferred<Unit>? = null
            val startedTexts = CopyOnWriteArrayList<String>()
            val completedTexts = CopyOnWriteArrayList<String>()
            val speakerStopCalls = AtomicInteger(0)
            // null = hold indefinitely via cancelSignal.await() until preempted/stopped; non-null = quick-finish ms
            val quickFinishMsByText = AtomicReference<(String) -> Long?>({ null })
            val onSpeakStartedHook = AtomicReference<((String) -> Unit)?>(null)

            val fakeSystemSpeaker = object : SystemTtsSpeaker {
                override suspend fun speak(
                    text: String,
                    preferredVoiceName: String?,
                    useCommunicationUsage: Boolean,
                ) {
                    startedTexts += text
                    onSpeakStartedHook.get()?.invoke(text)
                    val cancelSignal = CompletableDeferred<Unit>()
                    synchronized(speakerLock) {
                        activeCancel = cancelSignal
                    }
                    try {
                        val quickMs = quickFinishMsByText.get().invoke(text)
                        val stoppedEarly = if (quickMs == null) {
                            cancelSignal.await()
                            true
                        } else if (quickMs <= 0L) {
                            cancelSignal.isCompleted
                        } else {
                            withTimeoutOrNull(quickMs) {
                                cancelSignal.await()
                                true
                            } ?: false
                        }
                        if (stoppedEarly) {
                            throw CancellationException("Speaker stopped")
                        }
                        completedTexts += text
                    } finally {
                        synchronized(speakerLock) {
                            if (activeCancel === cancelSignal) {
                                activeCancel = null
                            }
                        }
                    }
                }

                override fun stop() {
                    speakerStopCalls.incrementAndGet()
                    synchronized(speakerLock) { activeCancel }?.complete(Unit)
                }

                override fun shutdown() = Unit
            }

            val noopTrackPlayer = object : PcmTrackPlayer {
                override suspend fun play(wav: WavAudio, useCommunicationUsage: Boolean) = Unit
                override fun stopNow() = Unit
            }

            val ttsPlayer = TtsPlayer(
                ttsClient = ttsClient,
                pcmPlayerFactory = { noopTrackPlayer },
                systemTtsSpeaker = fakeSystemSpeaker,
                mlKitTtsSpeaker = null,
                ioDispatcher = Dispatchers.IO,
                pipelineProvider = { listOf(TtsEngineOption(TtsEngine.ANDROID_SYSTEM, enabled = true)) },
                inputModeProvider = { TtsInputMode.RAW },
            )

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                // Sub-case 1: Rapid preemptWithManualRead burst while worker rotates across real TtsPlayer
                val sm1 = PttStateMachine(initialState = PttState.SPEAKING_TTS)
                val manualDoneLatch = AtomicReference(CountDownLatch(1))
                val currentManualItem = AtomicReference(
                    AssistantResponseItem(
                        messageId = "m0",
                        turnId = "t0",
                        triggerKind = TurnTriggerKind.USER_PROMPT,
                        triggerLabel = null,
                        triggerText = null,
                        assistantText = "Manual reply #0",
                        createdAtMs = 1L,
                        isFinalStep = true,
                        isCompleted = true,
                    ),
                )
                val firstStarted = CountDownLatch(1)
                onSpeakStartedHook.set { text ->
                    if (text == "Manual reply #1") firstStarted.countDown()
                }
                quickFinishMsByText.set { text ->
                    when {
                        text == "Manual reply #16" -> 0L
                        text.endsWith("#4") || text.endsWith("#8") || text.endsWith("#12") -> 1L
                        else -> null
                    }
                }
                val coordinator1 = SpeechCoordinator(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { req ->
                        ttsPlayer.speakWithResult(
                            serverUrl = req.serverUrl,
                            text = req.text,
                            role = req.role,
                            sessionLabel = req.sessionLabel,
                            inputModeOverride = req.inputModeOverride,
                            kind = req.kind,
                            notifySpokenSummary = req.notifySpokenSummary,
                            isManualRead = req.isManualRead,
                            messageId = req.messageId,
                        )
                    },
                    stopTts = { ttsPlayer.stop() },
                    currentState = { sm1.currentState },
                    onTtsFinished = {
                        sm1.dispatch(PttEvent.TtsFinished)
                        if (completedTexts.contains("Manual reply #16")) {
                            manualDoneLatch.get().countDown()
                        }
                    },
                    onError = { msg, auth -> sm1.dispatch(PttEvent.Error(msg, isAuthExpired = auth)) },
                    onSyncForManualReadAloud = {},
                    itemsForManualReadAloud = { listOf(currentManualItem.get()) },
                )

                currentManualItem.set(currentManualItem.get().copy(messageId = "m1", assistantText = "Manual reply #1"))
                coordinator1.preemptWithManualRead(srv.id, baseUrl, pinned, drainTrailingAutoItems = false)
                assertTrue("Expected first manual read to enter TtsPlayer", firstStarted.await(10, TimeUnit.SECONDS))

                for (i in 2..15) {
                    if (sm1.currentState != PttState.SPEAKING_TTS) {
                        sm1.dispatch(PttEvent.PlayLastReply)
                    }
                    currentManualItem.set(
                        currentManualItem.get().copy(messageId = "m$i", assistantText = "Manual reply #$i"),
                    )
                    coordinator1.preemptWithManualRead(srv.id, baseUrl, pinned, drainTrailingAutoItems = false)
                    delay(if (i % 3 == 0) 4L else 1L)
                }
                if (sm1.currentState != PttState.SPEAKING_TTS) {
                    sm1.dispatch(PttEvent.PlayLastReply)
                }
                currentManualItem.set(currentManualItem.get().copy(messageId = "m16", assistantText = "Manual reply #16"))
                coordinator1.preemptWithManualRead(srv.id, baseUrl, pinned, drainTrailingAutoItems = false)

                assertTrue("Final manual read must complete and exit SPEAKING_TTS", manualDoneLatch.get().await(10, TimeUnit.SECONDS))
                assertTrue("Final manual read must not be self-cancelled", completedTexts.contains("Manual reply #16"))
                assertEquals(PttState.ARMED_IDLE, sm1.currentState)
                assertFalse(coordinator1.isPlaybackActive)

                // Sub-case 2: Rapid preemptWithDraftPreview burst with real TtsPlayer
                completedTexts.clear()
                val sm2 = PttStateMachine(initialState = PttState.STAGED_DRAFT_SPEAKING)
                val draftDoneLatch = CountDownLatch(1)
                val draft1Started = CountDownLatch(1)
                onSpeakStartedHook.set { text ->
                    if (text == "Draft #1") draft1Started.countDown()
                }
                quickFinishMsByText.set { text -> if (text == "Draft #12") 0L else null }
                val coordinator2 = SpeechCoordinator(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { req ->
                        ttsPlayer.speakWithResult(
                            serverUrl = req.serverUrl,
                            text = req.text,
                            role = req.role,
                            inputModeOverride = req.inputModeOverride,
                            kind = req.kind,
                            notifySpokenSummary = req.notifySpokenSummary,
                        )
                    },
                    stopTts = { ttsPlayer.stop() },
                    currentState = { sm2.currentState },
                    onTtsFinished = {
                        sm2.dispatch(PttEvent.TtsFinished)
                        if (completedTexts.contains("Draft #12")) {
                            draftDoneLatch.countDown()
                        }
                    },
                    onError = { msg, auth -> sm2.dispatch(PttEvent.Error(msg, isAuthExpired = auth)) },
                )

                coordinator2.preemptWithDraftPreview(
                    serverId = srv.id,
                    serverUrl = baseUrl,
                    draft = StagedDraft(sessionKey, listOf("b1"), "Draft #1", updatedAtMs = 1L),
                )
                assertTrue(draft1Started.await(10, TimeUnit.SECONDS))
                for (i in 2..12) {
                    coordinator2.preemptWithDraftPreview(
                        serverId = srv.id,
                        serverUrl = baseUrl,
                        draft = StagedDraft(sessionKey, listOf("b$i"), "Draft #$i", updatedAtMs = i.toLong()),
                    )
                    if (i < 12) delay(2L)
                }

                assertTrue("Draft preview must exit STAGED_DRAFT_SPEAKING", draftDoneLatch.await(10, TimeUnit.SECONDS))
                assertTrue("Final draft preview must complete cleanly", completedTexts.contains("Draft #12"))
                assertEquals(PttState.STAGED_DRAFT, sm2.currentState)
                assertFalse(coordinator2.isPlaybackActive)

                // Sub-case 3: External TtsPlayer.stop() without epoch bump self-heals SPEAKING_TTS via onTtsFinished
                val sm3 = PttStateMachine(initialState = PttState.SPEAKING_TTS)
                val selfHealDoneLatch = CountDownLatch(1)
                val externalStarted = CountDownLatch(1)
                onSpeakStartedHook.set { text ->
                    if (text == "External abort reply.") externalStarted.countDown()
                }
                quickFinishMsByText.set { null }
                val coordinator3 = SpeechCoordinator(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { req ->
                        ttsPlayer.speakWithResult(
                            serverUrl = req.serverUrl,
                            text = req.text,
                            role = req.role,
                            inputModeOverride = req.inputModeOverride,
                            kind = req.kind,
                            notifySpokenSummary = req.notifySpokenSummary,
                        )
                    },
                    stopTts = { ttsPlayer.stop() },
                    currentState = { sm3.currentState },
                    onTtsFinished = {
                        sm3.dispatch(PttEvent.TtsFinished)
                        selfHealDoneLatch.countDown()
                    },
                    onError = { msg, auth -> sm3.dispatch(PttEvent.Error(msg, isAuthExpired = auth)) },
                )
                val waitJob = scope.launch {
                    coordinator3.enqueueExplicitItemsAndAwait(
                        serverId = srv.id,
                        serverUrl = baseUrl,
                        pinnedSession = pinned,
                        items = listOf(
                            AssistantResponseItem(
                                messageId = "ext_1",
                                turnId = "t_ext",
                                triggerKind = TurnTriggerKind.USER_PROMPT,
                                triggerLabel = null,
                                triggerText = null,
                                assistantText = "External abort reply.",
                                createdAtMs = 1L,
                                isFinalStep = true,
                                isCompleted = true,
                            ),
                        ),
                    )
                }
                assertTrue(externalStarted.await(10, TimeUnit.SECONDS))
                ttsPlayer.stop()
                waitJob.join()
                assertTrue("Self-healing onTtsFinished must unstick SPEAKING_TTS", selfHealDoneLatch.await(10, TimeUnit.SECONDS))
                assertEquals(PttState.ARMED_IDLE, sm3.currentState)
                assertFalse(coordinator3.isPlaybackActive)

                // Sub-case 4: cancelPermissionAlert cancels job directly so TtsPlayer stops hardware without global stopTts()
                val sm4 = PttStateMachine(initialState = PttState.PERMISSION_BLOCKED)
                val permStartedLatch = CountDownLatch(1)
                val permFocusExitedLatch = CountDownLatch(1)
                val globalStopCalls = AtomicInteger(0)
                val permTtsFinishedCalls = AtomicInteger(0)
                val speakerStopsBefore = speakerStopCalls.get()
                onSpeakStartedHook.set { text ->
                    if (text.contains("bash", ignoreCase = true)) permStartedLatch.countDown()
                }
                quickFinishMsByText.set { null }
                val coordinator4 = SpeechCoordinator(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { req ->
                        ttsPlayer.speakWithResult(
                            serverUrl = req.serverUrl,
                            text = req.text,
                            role = req.role,
                            inputModeOverride = req.inputModeOverride,
                            kind = req.kind,
                            notifySpokenSummary = req.notifySpokenSummary,
                        )
                    },
                    stopTts = {
                        globalStopCalls.incrementAndGet()
                        ttsPlayer.stop()
                    },
                    withStandalonePlaybackFocus = { block ->
                        try {
                            block()
                        } finally {
                            permFocusExitedLatch.countDown()
                        }
                    },
                    currentState = { sm4.currentState },
                    onTtsFinished = { permTtsFinishedCalls.incrementAndGet() },
                    onError = { msg, auth -> sm4.dispatch(PttEvent.Error(msg, isAuthExpired = auth)) },
                )
                coordinator4.enqueuePermissionAlert(srv.id, baseUrl, "bash")
                assertTrue(permStartedLatch.await(10, TimeUnit.SECONDS))
                coordinator4.cancelPermissionAlert()
                assertTrue(permFocusExitedLatch.await(10, TimeUnit.SECONDS))
                assertEquals(0, globalStopCalls.get())
                assertTrue(
                    "TtsPlayer callerJob.invokeOnCompletion must stop hardware directly",
                    speakerStopCalls.get() > speakerStopsBefore,
                )
                assertEquals(0, permTtsFinishedCalls.get())
            } finally {
                ttsPlayer.release()
                scope.cancel()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `runAgentTurn recovers fast-turn sentUserIdx lag after FLUSH_LAG_RETRY_1_MS when no second Completed arrives and handles events during wait`() =
        runBlocking {
            val eventsFlow = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
            val promptSentLatch = CountDownLatch(1)
            val firstSyncLatch = CountDownLatch(1)
            val allowFirstSyncReturn = CountDownLatch(1)
            val syntheticQueuedLatch = CountDownLatch(1)
            val allowFirstSyncReturn2 = CountDownLatch(1)
            val getCount = AtomicInteger(0)
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val preSendBody = """
                {
                  "data": [
                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":200}},
                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":150,"completed":180},"content":[{"type":"text","text":"Earlier reply"}]},
                    {"id":"u1","type":"user","time":{"created":100},"text":"One"}
                  ],
                  "cursor":{}
                }
            """.trimIndent()
            val flushedBody = """
                {
                  "data": [
                    {"id":"idle_2","type":"idle","outcome":"succeeded","time":{"created":500}},
                    {"id":"a2","type":"assistant","finish":"stop","time":{"created":400,"completed":450},"content":[{"type":"text","text":"Fast turn recovered after lag."}]},
                    {"id":"u2","type":"user","time":{"created":300},"text":"[voice]\nQuick question"},
                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":200}},
                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":150,"completed":180},"content":[{"type":"text","text":"Earlier reply"}]},
                    {"id":"u1","type":"user","time":{"created":100},"text":"One"}
                  ],
                  "cursor":{}
                }
            """.trimIndent()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> {
                        // Call 0: baseline before sendPrompt
                        // Call 1: initial sync on fast TurnEvent.Completed -> u2 missing (sentUserIdx < 0 -> TurnStillRunning)
                        // Call 2+: 250ms silent-timeout re-check -> u2 + a2 flushed -> ReadyToSpeak
                        val idx = getCount.getAndIncrement()
                        if (idx == 1) {
                            firstSyncLatch.countDown()
                            allowFirstSyncReturn.await(10, TimeUnit.SECONDS)
                        }
                        val body = if (idx <= 1) preSendBody else flushedBody
                        MockResponse().setResponseCode(200).setBody(body)
                    }
                    "/api/session/ses_1/prompt" -> {
                        promptSentLatch.countDown()
                        MockResponse().setResponseCode(200).setBody("""{"id":"u2"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val doneLatch = CountDownLatch(1)
                val waitTimerScheduler = TestCoroutineScheduler()
                val midWaitCues = CopyOnWriteArrayList<CueEvent>()
                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    wireController = true,
                    onFinishedLatch = doneLatch,
                    timerDispatcher = UnconfinedTestDispatcher(waitTimerScheduler),
                    stillWorkingCueDelayMs = 8_000L,
                    onPlayCue = { cue -> midWaitCues += cue },
                    observeTurnEventsOverride = { _, _ ->
                        flow {
                            emit(TurnEvent.StreamConnected)
                            eventsFlow.collect { ev ->
                                emit(ev)
                                if (ev is TurnEvent.SyntheticArrived) {
                                    syntheticQueuedLatch.countDown()
                                }
                            }
                        }
                    },
                )

                val turnJob = scope.launch {
                    harness.runner.runAgentTurn(
                        serverId = harness.serverId,
                        serverUrl = baseUrl,
                        pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                        promptText = "Quick question",
                        fromStagedDraft = false,
                    )
                }
                assertTrue(promptSentLatch.await(10, TimeUnit.SECONDS))

                // Emit ONLY ONE Completed, then queue StillWorkingDue + SyntheticArrived into turnLoopEvents
                // while turnJob is gated inside GET #1 (before the 250ms TurnStillRunning timer starts ticking).
                eventsFlow.emit(TurnEvent.Completed)
                assertTrue(firstSyncLatch.await(10, TimeUnit.SECONDS))
                waitTimerScheduler.advanceTimeBy(8_000L)
                waitTimerScheduler.runCurrent()
                eventsFlow.emit(TurnEvent.SyntheticArrived(source = "subagent"))
                assertTrue(syntheticQueuedLatch.await(10, TimeUnit.SECONDS))
                allowFirstSyncReturn.countDown()

                turnJob.join()
                assertTrue("Expected fast-turn lag recovery", doneLatch.await(10, TimeUnit.SECONDS))
                assertTrue(getCount.get() >= 3)
                assertEquals(listOf(CueEvent.STILL_WORKING), midWaitCues.toList())
                assertEquals(listOf("Fast turn recovered after lag."), harness.speakRequests.map { it.text })
                assertEquals("a2", harness.store.getReplyCursor(harness.sessionKey)?.lastHeardMessageId)
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)

                // Part 2: Non-synthetic event arriving during the 250ms wait is handled immediately (never dropped)
                val eventsFlow2 = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
                val promptSent2 = CountDownLatch(1)
                val firstSync2 = CountDownLatch(1)
                val failedQueuedLatch2 = CountDownLatch(1)
                val getCount2 = AtomicInteger(0)
                val failedDone2 = CountDownLatch(1)
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        messagesPath -> {
                            if (promptSent2.count == 0L && getCount2.incrementAndGet() == 1) {
                                firstSync2.countDown()
                                allowFirstSyncReturn2.await(10, TimeUnit.SECONDS)
                            }
                            MockResponse().setResponseCode(200).setBody(preSendBody)
                        }
                        "/api/session/ses_1/prompt" -> {
                            promptSent2.countDown()
                            MockResponse().setResponseCode(200).setBody("""{"id":"u3"}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                val h2 = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    wireController = true,
                    onFinishedLatch = failedDone2,
                    observeTurnEventsOverride = { _, _ ->
                        flow {
                            emit(TurnEvent.StreamConnected)
                            eventsFlow2.collect { ev ->
                                emit(ev)
                                if (ev is TurnEvent.Failed) {
                                    failedQueuedLatch2.countDown()
                                }
                            }
                        }
                    },
                )
                assertEquals(
                    PromptTurnSettlement.TurnStillRunning,
                    h2.controller!!.syncForPromptTurnCompletion("u3", "idle_1"),
                )
                val turnJob2 = scope.launch {
                    h2.runner.runAgentTurn(
                        serverId = h2.serverId,
                        serverUrl = baseUrl,
                        pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                        promptText = "Will fail mid-wait",
                        fromStagedDraft = false,
                    )
                }
                assertTrue(promptSent2.await(10, TimeUnit.SECONDS))
                eventsFlow2.emit(TurnEvent.Completed)
                assertTrue(firstSync2.await(10, TimeUnit.SECONDS))
                eventsFlow2.emit(TurnEvent.Failed("Provider timeout"))
                assertTrue(failedQueuedLatch2.await(10, TimeUnit.SECONDS))
                allowFirstSyncReturn2.countDown()

                turnJob2.join()
                assertTrue(failedDone2.await(10, TimeUnit.SECONDS))
                assertEquals(PttState.ERROR, h2.stateMachine.currentState)
                assertEquals("Provider timeout", h2.stateMachine.lastError.value)
            } finally {
                allowFirstSyncReturn.countDown()
                allowFirstSyncReturn2.countDown()
                scope.cancel()
            }
        }

    @Test
    fun `speakVoicePreview runs under SpeechCoordinator standalone focus handles errors without ERROR state and stopVoicePreview ignores unrelated speech`() =
        runBlocking {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val focusEntries = AtomicInteger(0)
                val focusExits = AtomicInteger(0)
                val finishedCount = AtomicInteger(0)
                val preview1Started = CountDownLatch(1)
                val preview1Cancelled = CountDownLatch(1)
                val preview2Completed = CountDownLatch(1)
                val preview3ErrorLatch = CountDownLatch(1)
                val releasePreview1 = CompletableDeferred<Unit>()
                val previewErrorRef = AtomicReference<Throwable?>(null)

                val harness = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.ARMED_IDLE,
                    onTtsFinishedCallback = { finishedCount.incrementAndGet() },
                    withStandalonePlaybackFocus = { block ->
                        focusEntries.incrementAndGet()
                        try {
                            block()
                        } finally {
                            focusExits.incrementAndGet()
                        }
                    },
                    speakPreviewHook = { req ->
                        when (req.text) {
                            "Sample one" -> {
                                preview1Started.countDown()
                                try {
                                    releasePreview1.await()
                                } catch (ce: CancellationException) {
                                    preview1Cancelled.countDown()
                                    throw ce
                                }
                            }
                            "Sample two" -> {
                                preview2Completed.countDown()
                            }
                            "Sample 401" -> {
                                throw TtsException(statusCode = 401, message = "Unauthorized")
                            }
                        }
                    },
                )

                harness.runner.speakVoicePreview(
                    VoicePreviewRequest(
                        serverUrl = baseUrl,
                        text = "Sample one",
                        engine = TtsEngine.ANDROID_SYSTEM,
                        role = VoiceRole.AGENT,
                    ),
                )
                assertTrue(preview1Started.await(10, TimeUnit.SECONDS))

                // Second preview preempts the first cleanly
                harness.runner.speakVoicePreview(
                    VoicePreviewRequest(
                        serverUrl = baseUrl,
                        text = "Sample two",
                        engine = TtsEngine.ANDROID_SYSTEM,
                        role = VoiceRole.OPERATOR,
                    ),
                )
                assertTrue(preview1Cancelled.await(10, TimeUnit.SECONDS))
                assertTrue(preview2Completed.await(10, TimeUnit.SECONDS))
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)
                assertEquals(0, finishedCount.get())

                // Preview error calls onPreviewFailed and clears 401 token WITHOUT putting PttStateMachine into ERROR
                harness.runner.speakVoicePreview(
                    request = VoicePreviewRequest(
                        serverUrl = baseUrl,
                        text = "Sample 401",
                        engine = TtsEngine.GEMINI_BRIDGE,
                        voiceId = "Kore",
                        role = VoiceRole.AGENT,
                    ),
                    onPreviewFailed = { err ->
                        previewErrorRef.set(err)
                        preview3ErrorLatch.countDown()
                    },
                )
                assertTrue(preview3ErrorLatch.await(10, TimeUnit.SECONDS))
                assertNotNull(previewErrorRef.get())
                assertEquals(PttState.ARMED_IDLE, harness.stateMachine.currentState)
                assertNull(harness.store.getServer(harness.serverId)?.token)
                assertEquals(0, finishedCount.get())
                assertTrue(focusEntries.get() >= 3)
                assertEquals(focusEntries.get(), focusExits.get())

                // stopVoicePreview must NOT cancel unrelated active speech
                val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        messagesPath -> MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "data": [
                                {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                                {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"Active reply."}]}
                              ],
                              "cursor":{}
                            }
                            """.trimIndent(),
                        )
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                val replyDone = CountDownLatch(1)
                val replyStarted = CountDownLatch(1)
                val releaseReply = CompletableDeferred<Unit>()
                val h2StopCalls = AtomicInteger(0)
                val h2 = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.SPEAKING_TTS,
                    wireController = true,
                    onFinishedLatch = replyDone,
                    stopTts = { h2StopCalls.incrementAndGet() },
                    speakHook = {
                        replyStarted.countDown()
                        releaseReply.await()
                        TtsPlaybackResult.COMPLETED
                    },
                )
                h2.store.saveReplyCursor(
                    h2.sessionKey,
                    SessionReplyCursor(armedBaselineMessageId = SessionTurnProjection.SESSION_START_BASELINE, updatedAtMs = 1L),
                )
                h2.controller!!.syncSessionTurns("seed")
                h2.runner.speakPendingReplies()
                assertTrue(replyStarted.await(10, TimeUnit.SECONDS))

                h2.runner.stopVoicePreview()
                assertEquals(0, h2StopCalls.get())
                releaseReply.complete(Unit)
                assertTrue(replyDone.await(10, TimeUnit.SECONDS))
                assertEquals("a1", h2.store.getReplyCursor(h2.sessionKey)?.lastHeardMessageId)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `denied playback focus prevents SPEAKING_TTS and STAGED_DRAFT_SPEAKING speech enqueue from IO callers`() =
        runBlocking {
            val liveInner = """{"model":"gemini-decision-1","answers":{"route":{"choice":"live_tuning"},"tuning_detail":{"choice":"detailed"},"tuning_mode":{"choice":"none"}}}"""
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val readCount = AtomicInteger(0)
            val promptSentLatch = CountDownLatch(1)
            val eventsFlow = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 4)

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/guests/gemini-decisions-bridge/service/request" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"status":200,"body":"${liveInner.replace("\"", "\\\"")}"}""")
                    "/api/small-model/generate" ->
                        MockResponse().setResponseCode(200).setBody("""{"text":"Organized draft text."}""")
                    messagesPath -> {
                        if (readCount.getAndIncrement() == 0) {
                            MockResponse().setResponseCode(200).setBody("""{"data":[],"cursor":{}}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "data": [
                                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"Reply blocked by active call."}]},
                                    {"id":"u1","type":"user","time":{"created":100},"text":"[voice]\nHello"}
                                  ],
                                  "cursor":{}
                                }
                                """.trimIndent(),
                            )
                        }
                    }
                    "/api/session/ses_1/prompt" -> {
                        promptSentLatch.countDown()
                        MockResponse().setResponseCode(200).setBody("""{"id":"u1"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')

                // 1. LiveTuning with denied playback focus does not enqueue speakTts
                val liveCompletedLatch = CountDownLatch(1)
                val hLive = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    isPlaybackFocusGranted = { false },
                    onAgentCompletedCallback = { liveCompletedLatch.countDown() },
                )
                hLive.pendingQuickTranscript = "Switch to detailed"
                hLive.runner.dispatchPrompt(fromStagedDraft = false)
                assertTrue(liveCompletedLatch.await(10, TimeUnit.SECONDS))
                assertEquals(SpokenDetailLevel.DETAILED, hLive.store.getEffectiveSpokenDetailLevel(hLive.serverId))
                assertTrue("LiveTuning must not speak when focus denied", hLive.speakRequests.isEmpty())
                assertFalse(hLive.runner.isPlaybackActive)

                // 2. runAgentTurn ReadyToSpeak with denied playback focus does not enqueue speakTts
                val hTurn = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.WAITING_AGENT,
                    wireController = true,
                    isPlaybackFocusGranted = { false },
                    observeTurnEventsOverride = { _, _ ->
                        eventsFlow.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                )
                val turnJob = scope.launch {
                    hTurn.runner.runAgentTurn(
                        serverId = hTurn.serverId,
                        serverUrl = baseUrl,
                        pinnedSession = PinnedSession("ses_1", "/proj", "Payments"),
                        promptText = "Hello",
                        fromStagedDraft = false,
                    )
                }
                assertTrue(promptSentLatch.await(10, TimeUnit.SECONDS))
                eventsFlow.emit(TurnEvent.Completed)
                turnJob.join()
                assertTrue("runAgentTurn must not speak when focus denied", hTurn.speakRequests.isEmpty())
                assertFalse(hTurn.runner.isPlaybackActive)

                // 3. organizeAndSpeakDraft with denied playback focus saves draft without launching draft preview speech
                val hDraft = createHarness(
                    scope = scope,
                    baseUrl = baseUrl,
                    initialState = PttState.TRANSCRIBING_STAGE,
                    isPlaybackFocusGranted = { false },
                )
                hDraft.runner.organizeAndSpeakDraft("raw draft note")
                assertTrue(hDraft.organizingStoppedLatch.await(10, TimeUnit.SECONDS))
                assertEquals("Organized draft text.", hDraft.store.getStagedDraft(hDraft.sessionKey)?.organizedText)
                assertTrue("Draft preview must not speak when focus denied", hDraft.speakRequests.isEmpty())
                assertFalse(hDraft.runner.isPlaybackActive)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `SpeechCoordinator pauseSpeech parks active reply without marking heard or calling onTtsFinished and preemptWithResume drains remaining items`() =
        runBlocking {
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val body = """
                {
                  "data": [
                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":500}},
                    {"id":"a2","type":"assistant","finish":"stop","time":{"created":300,"completed":350},"content":[{"type":"text","text":"Second reply."}]},
                    {"id":"a1","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"First reply."}]},
                    {"id":"u1","type":"user","time":{"created":100},"text":"Two replies"}
                  ],
                  "cursor":{}
                }
            """.trimIndent()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> MockResponse().setResponseCode(200).setBody(body)
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val sm = PttStateMachine(initialState = PttState.SPEAKING_TTS)
                val store = TokenStore(InMemoryPrefs())
                val srv = store.upsertServer(baseUrl, label = "Host", token = "tok")
                val pinned = PinnedSession("ses_1", "/proj", "Payments")
                store.updatePinnedSession(srv.id, pinned)
                val sessionKey = TokenStore.sessionKeyFor(srv.id, pinned)
                store.saveReplyCursor(
                    sessionKey,
                    SessionReplyCursor(armedBaselineMessageId = SessionTurnProjection.SESSION_START_BASELINE, updatedAtMs = 1L),
                )

                val httpClient = OpenChamberHttp.createClient()
                val sessionClient = SessionClient(httpClient)
                val eventStreamClient = EventStreamClient(httpClient)
                val controller = SessionResponseController(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    eventStreamClient = eventStreamClient,
                    currentState = { sm.currentState },
                    isPlaybackActive = { sm.currentState == PttState.SPEAKING_TTS || sm.currentState == PttState.PAUSED_TTS },
                )
                controller.bindSession(
                    BoundServerSession(srv.id, baseUrl, pinned, sessionKey),
                    forceClear = true,
                )
                controller.syncSessionTurns("seed")

                val a1Started = CountDownLatch(1)
                val a1PausedGate = CompletableDeferred<Unit>()
                val finishedLatch = CountDownLatch(1)
                val finishedCount = AtomicInteger(0)
                val resumedMessages = CopyOnWriteArrayList<String>()
                val completedMessages = CopyOnWriteArrayList<String>()

                val coordinator = SpeechCoordinator(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { req ->
                        if (req.messageId == "a1") {
                            a1Started.countDown()
                            a1PausedGate.await()
                            TtsPlaybackResult.PAUSED
                        } else {
                            req.messageId?.let { completedMessages += it }
                            TtsPlaybackResult.COMPLETED
                        }
                    },
                    resumeTtsBookmark = { bookmark ->
                        bookmark.messageId?.let { resumedMessages += it }
                        TtsPlaybackResult.COMPLETED
                    },
                    currentState = { sm.currentState },
                    onTtsFinished = {
                        finishedCount.incrementAndGet()
                        sm.dispatch(PttEvent.TtsFinished)
                        finishedLatch.countDown()
                    },
                    onError = { msg, auth -> sm.dispatch(PttEvent.Error(msg, isAuthExpired = auth)) },
                    nextAutoSpeakItem = controller::nextItemToAutoSpeak,
                    nextUnreadItem = controller::nextUnreadItem,
                    itemsForManualReadAloud = controller::itemsForManualReadAloud,
                    findResponseById = controller::findResponseById,
                    markItemHeard = controller::markItemHeard,
                )

                coordinator.enqueueDrainAutoReplies(srv.id, baseUrl, pinned)
                assertTrue(a1Started.await(10, TimeUnit.SECONDS))

                // Pause while speaking a1
                sm.dispatch(PttEvent.PausePlayback(byTransientFocusLoss = false))
                val bookmark = coordinator.pauseSpeech {
                    a1PausedGate.complete(Unit)
                    TtsResumeBookmark(
                        serverUrl = baseUrl,
                        messageId = "a1",
                        rawText = "First reply.",
                        spokenText = "First reply.",
                        role = VoiceRole.AGENT,
                        sessionLabel = "Payments",
                        inputMode = TtsInputMode.RAW,
                        kind = AgentTurnRunner.TTS_KIND_REPLY,
                        notifySpokenSummary = true,
                        isManualRead = false,
                        engine = TtsEngine.GEMINI_BRIDGE,
                        voiceId = "Kore",
                        kokoroSpeakerId = 0,
                        positionMs = 450L,
                        durationMs = 1_000L,
                    )
                }
                withTimeout(10_000L) {
                    coordinator.awaitWorkerIdle()
                }

                assertEquals(PttState.PAUSED_TTS, sm.currentState)
                assertEquals(0, finishedCount.get())
                assertNull(store.getReplyCursor(sessionKey)?.lastHeardMessageId)

                // Resume a1 -> finishes a1, marks a1 heard, drains trailing a2, then triggers onTtsFinished!
                sm.dispatch(PttEvent.ResumePlayback)
                coordinator.preemptWithResume(
                    serverId = srv.id,
                    serverUrl = baseUrl,
                    pinnedSession = pinned,
                    bookmark = bookmark!!,
                    defaultDrainTrailingAutoItems = true,
                )
                assertTrue(finishedLatch.await(10, TimeUnit.SECONDS))
                assertEquals(listOf("a1"), resumedMessages.toList())
                assertEquals(listOf("a2"), completedMessages.toList())
                assertEquals("a2", store.getReplyCursor(sessionKey)?.lastHeardMessageId)
                assertEquals(1, finishedCount.get())
                assertEquals(PttState.ARMED_IDLE, sm.currentState)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `resumed auto-speak enforces AutoSpeakWatermark and skips pre-arm unread desktop history`() =
        runBlocking {
            val messagesPath = "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}"
            val preArmBody = """
                {
                  "data": [
                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                    {"id":"a_pre_arm","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"Pre-arm desktop reply."}]},
                    {"id":"u_pre","type":"user","time":{"created":180},"text":"Desktop prompt"},
                    {"id":"idle_0","type":"idle","outcome":"succeeded","time":{"created":160}},
                    {"id":"a_0","type":"assistant","finish":"stop","time":{"created":120,"completed":150},"content":[{"type":"text","text":"Earlier heard reply."}]},
                    {"id":"u_0","type":"user","time":{"created":100},"text":"Earlier prompt"}
                  ],
                  "cursor":{}
                }
            """.trimIndent()
            val postArmBody = """
                {
                  "data": [
                    {"id":"idle_2","type":"idle","outcome":"succeeded","time":{"created":600}},
                    {"id":"a_new2","type":"assistant","finish":"stop","time":{"created":500,"completed":550},"content":[{"type":"text","text":"Post-arm reply 2."}]},
                    {"id":"a_new1","type":"assistant","finish":"stop","time":{"created":400,"completed":450},"content":[{"type":"text","text":"Post-arm reply 1."}]},
                    {"id":"u_new","type":"user","time":{"created":350},"text":"[voice]\nPrompt"},
                    {"id":"idle_1","type":"idle","outcome":"succeeded","time":{"created":300}},
                    {"id":"a_pre_arm","type":"assistant","finish":"stop","time":{"created":200,"completed":250},"content":[{"type":"text","text":"Pre-arm desktop reply."}]},
                    {"id":"u_pre","type":"user","time":{"created":180},"text":"Desktop prompt"},
                    {"id":"idle_0","type":"idle","outcome":"succeeded","time":{"created":160}},
                    {"id":"a_0","type":"assistant","finish":"stop","time":{"created":120,"completed":150},"content":[{"type":"text","text":"Earlier heard reply."}]},
                    {"id":"u_0","type":"user","time":{"created":100},"text":"Earlier prompt"}
                  ],
                  "cursor":{}
                }
            """.trimIndent()
            val currentBody = AtomicReference(preArmBody)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    messagesPath -> MockResponse().setResponseCode(200).setBody(currentBody.get())
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val sm = PttStateMachine(initialState = PttState.SPEAKING_TTS)
                val store = TokenStore(InMemoryPrefs())
                val srv = store.upsertServer(baseUrl, label = "Host", token = "tok")
                val pinned = PinnedSession("ses_1", "/proj", "Payments")
                store.updatePinnedSession(srv.id, pinned)
                val sessionKey = TokenStore.sessionKeyFor(srv.id, pinned)
                store.saveReplyCursor(
                    sessionKey,
                    SessionReplyCursor(
                        lastHeardMessageId = "a_0",
                        lastHeardCreatedAtMs = 150L,
                        armedBaselineMessageId = "a_0",
                        armedBaselineCreatedAtMs = 150L,
                    ),
                )

                val httpClient = OpenChamberHttp.createClient()
                val sessionClient = SessionClient(httpClient)
                val eventStreamClient = EventStreamClient(httpClient)
                val controller = SessionResponseController(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    eventStreamClient = eventStreamClient,
                    currentState = { sm.currentState },
                    isPlaybackActive = { sm.currentState == PttState.SPEAKING_TTS || sm.currentState == PttState.PAUSED_TTS },
                )
                controller.bindSession(
                    BoundServerSession(srv.id, baseUrl, pinned, sessionKey),
                    forceClear = true,
                )
                controller.setArmed(true)
                controller.syncSessionTurns("arm")
                assertTrue(controller.feedState.value.unreadQueue.any { it.messageId == "a_pre_arm" })
                assertEquals("a_pre_arm", controller.nextUnreadItem()?.messageId)
                assertEquals(null, controller.nextItemToAutoSpeak())

                // Post-arm replies arrive while a_pre_arm remains unread prior to AutoSpeakWatermark
                currentBody.set(postArmBody)
                controller.syncSessionTurns("post-arm")
                assertEquals("a_pre_arm", controller.nextUnreadItem()?.messageId)
                assertEquals("a_new1", controller.nextItemToAutoSpeak()?.messageId)

                val doneLatch = CountDownLatch(1)
                val spokenIds = CopyOnWriteArrayList<String>()

                val coordinator = SpeechCoordinator(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { req ->
                        req.messageId?.let { spokenIds += it }
                        TtsPlaybackResult.COMPLETED
                    },
                    resumeTtsBookmark = { bookmark ->
                        bookmark.messageId?.let { spokenIds += it }
                        TtsPlaybackResult.COMPLETED
                    },
                    currentState = { sm.currentState },
                    onTtsFinished = {
                        sm.dispatch(PttEvent.TtsFinished)
                        doneLatch.countDown()
                    },
                    onError = { msg, auth -> sm.dispatch(PttEvent.Error(msg, isAuthExpired = auth)) },
                    nextAutoSpeakItem = controller::nextItemToAutoSpeak,
                    nextUnreadItem = controller::nextUnreadItem,
                    itemsForManualReadAloud = controller::itemsForManualReadAloud,
                    findResponseById = controller::findResponseById,
                    markItemHeard = controller::markItemHeard,
                )

                // Resuming a non-manual bookmark before a_pre_arm (a_0) with trailing drain MUST
                // use nextAutoSpeakItem() rather than nextUnreadItem(), skipping a_pre_arm!
                val bookmarkBeforePreArm = TtsResumeBookmark(
                    serverUrl = baseUrl,
                    messageId = "a_0",
                    rawText = "Earlier heard reply.",
                    spokenText = "Earlier heard reply.",
                    role = VoiceRole.AGENT,
                    sessionLabel = "Payments",
                    inputMode = TtsInputMode.RAW,
                    kind = AgentTurnRunner.TTS_KIND_REPLY,
                    notifySpokenSummary = true,
                    isManualRead = false,
                    engine = TtsEngine.GEMINI_BRIDGE,
                    voiceId = "Kore",
                    kokoroSpeakerId = 0,
                    positionMs = 100L,
                    durationMs = 1_000L,
                )
                coordinator.preemptWithResume(
                    serverId = srv.id,
                    serverUrl = baseUrl,
                    pinnedSession = pinned,
                    bookmark = bookmarkBeforePreArm,
                    defaultDrainTrailingAutoItems = true,
                )
                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))

                assertFalse("Pre-arm desktop reply must NOT be auto-spoken after resume", "a_pre_arm" in spokenIds)
                assertEquals(listOf("a_0", "a_new1", "a_new2"), spokenIds.toList())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `WAITING_AGENT settles via HTTP reconciliation poll when WebSocket disconnects mid-turn`() =
        runBlocking<Unit> {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val eventsFlow = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
                val pollCount = AtomicInteger(0)
                val promptSentLatch = CountDownLatch(1)
                val completedLatch = CountDownLatch(1)
                val completedHasTts = AtomicInteger(-1)

                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}" ->
                            MockResponse().setResponseCode(200).setBody("""{"data":[],"cursor":{}}""")
                        "/api/session/ses_1/prompt" -> {
                            promptSentLatch.countDown()
                            MockResponse().setResponseCode(200).setBody("""{"id":"u_1"}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }

                val store = TokenStore(InMemoryPrefs())
                val srv = store.upsertServer(baseUrl, label = "Host", token = "tok")
                val pinned = PinnedSession("ses_1", "/proj", "Payments")
                store.updatePinnedSession(srv.id, pinned)
                val sm = PttStateMachine(initialState = PttState.WAITING_AGENT)
                val httpClient = OpenChamberHttp.createClient()
                val sessionClient = SessionClient(httpClient)
                val runner = AgentTurnRunner(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    eventStreamClient = EventStreamClient(httpClient),
                    promptOrganizer = PromptOrganizer(httpClient),
                    voiceControlPlane = VoiceControlPlane(httpClient, shouldSkipDecisionBridge = { true }),
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { TtsPlaybackResult.COMPLETED },
                    currentState = { sm.currentState },
                    activeSessionKey = { TokenStore.sessionKeyFor(srv.id, pinned) },
                    currentStagedDraft = { null },
                    updateStagedDraft = {},
                    currentPendingQuickTranscript = { null },
                    clearPendingQuickTranscript = {},
                    setPendingQuickTranscript = {},
                    updateLastTranscript = {},
                    updateLastSpokenSummary = {},
                    updateStatusText = {},
                    setOrganizingDraft = {},
                    syncActiveBubble = {},
                    onTranscriptReady = {},
                    onDraftPreviewReady = { sm.dispatch(PttEvent.DraftPreviewReady) },
                    onAgentCompleted = { hasTts ->
                        completedHasTts.set(if (hasTts) 1 else 0)
                        completedLatch.countDown()
                    },
                    onAgentInterrupted = {},
                    onPermissionAsked = {},
                    onPermissionResolved = {},
                    onTtsFinished = {},
                    onError = { _, _ -> },
                    onPostPermissionAlertNotification = {},
                    onCancelPermissionAlertNotification = {},
                    observeTurnEvents = { _, _ ->
                        eventsFlow.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                    syncForPromptTurnCompletion = { _, _ ->
                        if (pollCount.incrementAndGet() >= 2) {
                            PromptTurnSettlement.ReadyToSpeak
                        } else {
                            PromptTurnSettlement.TurnStillRunning
                        }
                    },
                    disconnectedPollIntervalMs = 40L,
                    connectedHeartbeatPollIntervalMs = 30_000L,
                    maxContinuousUnreachableMs = 45_000L,
                    clockElapsedMs = { System.currentTimeMillis() },
                )

                val turnJob = launch(Dispatchers.IO) {
                    runner.runAgentTurn(srv.id, baseUrl, pinned, "hello", fromStagedDraft = false)
                }
                assertTrue(promptSentLatch.await(10, TimeUnit.SECONDS))
                // WS drops mid-turn without ever emitting Completed
                eventsFlow.emit(TurnEvent.StreamDisconnected)
                assertTrue("Expected HTTP reconciliation to settle WAITING_AGENT", completedLatch.await(10, TimeUnit.SECONDS))
                assertEquals(1, completedHasTts.get())
                assertTrue(pollCount.get() >= 2)
                turnJob.cancel()
                turnJob.join()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `WAITING_AGENT exits cleanly with error after continuous unreachable guard expires`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val eventsFlow = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
                val promptSentLatch = CountDownLatch(1)
                val errorLatch = CountDownLatch(1)
                val errorMessages = CopyOnWriteArrayList<String>()
                var nowElapsedMs = 1_000L

                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}" ->
                            MockResponse().setResponseCode(200).setBody("""{"data":[],"cursor":{}}""")
                        "/api/session/ses_1/prompt" -> {
                            promptSentLatch.countDown()
                            MockResponse().setResponseCode(200).setBody("""{"id":"u_1"}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }

                val store = TokenStore(InMemoryPrefs())
                val srv = store.upsertServer(baseUrl, label = "Host", token = "tok")
                val pinned = PinnedSession("ses_1", "/proj", "Payments")
                store.updatePinnedSession(srv.id, pinned)
                val sm = PttStateMachine(initialState = PttState.WAITING_AGENT)
                val httpClient = OpenChamberHttp.createClient()
                val sessionClient = SessionClient(httpClient)
                val runner = AgentTurnRunner(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = sessionClient,
                    eventStreamClient = EventStreamClient(httpClient),
                    promptOrganizer = PromptOrganizer(httpClient),
                    voiceControlPlane = VoiceControlPlane(httpClient, shouldSkipDecisionBridge = { true }),
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { TtsPlaybackResult.COMPLETED },
                    currentState = { sm.currentState },
                    activeSessionKey = { TokenStore.sessionKeyFor(srv.id, pinned) },
                    currentStagedDraft = { null },
                    updateStagedDraft = {},
                    currentPendingQuickTranscript = { null },
                    clearPendingQuickTranscript = {},
                    setPendingQuickTranscript = {},
                    updateLastTranscript = {},
                    updateLastSpokenSummary = {},
                    updateStatusText = {},
                    setOrganizingDraft = {},
                    syncActiveBubble = {},
                    onTranscriptReady = {},
                    onDraftPreviewReady = { sm.dispatch(PttEvent.DraftPreviewReady) },
                    onAgentCompleted = {},
                    onAgentInterrupted = {},
                    onPermissionAsked = {},
                    onPermissionResolved = {},
                    onTtsFinished = {},
                    onError = { msg, _ ->
                        msg?.let { errorMessages += it }
                        errorLatch.countDown()
                    },
                    onPostPermissionAlertNotification = {},
                    onCancelPermissionAlertNotification = {},
                    observeTurnEvents = { _, _ ->
                        eventsFlow.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                    syncForPromptTurnCompletion = { _, _ ->
                        nowElapsedMs += 25_000L
                        throw java.io.IOException("Network unreachable")
                    },
                    clockElapsedMs = { nowElapsedMs },
                    disconnectedPollIntervalMs = 30L,
                    connectedHeartbeatPollIntervalMs = 5_000L,
                    maxContinuousUnreachableMs = 45_000L,
                )

                val turnJob = launch(Dispatchers.IO) {
                    runner.runAgentTurn(srv.id, baseUrl, pinned, "hello", fromStagedDraft = false)
                }
                assertTrue(promptSentLatch.await(10, TimeUnit.SECONDS))
                eventsFlow.emit(TurnEvent.StreamDisconnected)
                assertTrue("Expected unreachable guard to exit WAITING_AGENT", errorLatch.await(10, TimeUnit.SECONDS))
                assertTrue(errorMessages.any { it.contains("Lost connection", ignoreCase = true) })
                turnJob.join()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `WAITING_AGENT preserves pre-prompt StreamDisconnected, retries FlushLagRetryNeeded, and escapes half-open WS offline`() =
        runBlocking<Unit> {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}" ->
                            MockResponse().setResponseCode(200).setBody("""{"data":[],"cursor":{}}""")
                        "/api/session/ses_1/prompt" ->
                            MockResponse().setResponseCode(200).setBody("""{"id":"u_1"}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                val store = TokenStore(InMemoryPrefs())
                val srv = store.upsertServer(baseUrl, label = "Host", token = "tok")
                val pinned = PinnedSession("ses_1", "/proj", "Payments")
                store.updatePinnedSession(srv.id, pinned)
                val sm = PttStateMachine(initialState = PttState.WAITING_AGENT)
                val httpClient = OpenChamberHttp.createClient()

                // Part A: Initial StreamDisconnected from an armed stream unblocks pre-send wait immediately,
                // triggers fast disconnected polling (not 15s heartbeat), and retries FlushLagRetryNeeded inline.
                val pollCalls = AtomicInteger(0)
                val settledLatch = CountDownLatch(1)
                val runnerA = AgentTurnRunner(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = SessionClient(httpClient),
                    eventStreamClient = EventStreamClient(httpClient),
                    promptOrganizer = PromptOrganizer(httpClient),
                    voiceControlPlane = VoiceControlPlane(httpClient, shouldSkipDecisionBridge = { true }),
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { TtsPlaybackResult.COMPLETED },
                    currentState = { sm.currentState },
                    activeSessionKey = { TokenStore.sessionKeyFor(srv.id, pinned) },
                    currentStagedDraft = { null },
                    updateStagedDraft = {},
                    currentPendingQuickTranscript = { null },
                    clearPendingQuickTranscript = {},
                    setPendingQuickTranscript = {},
                    updateLastTranscript = {},
                    updateLastSpokenSummary = {},
                    updateStatusText = {},
                    setOrganizingDraft = {},
                    syncActiveBubble = {},
                    onTranscriptReady = {},
                    onDraftPreviewReady = { sm.dispatch(PttEvent.DraftPreviewReady) },
                    onAgentCompleted = { settledLatch.countDown() },
                    onAgentInterrupted = {},
                    onPermissionAsked = {},
                    onPermissionResolved = {},
                    onTtsFinished = {},
                    onError = { _, _ -> },
                    onPostPermissionAlertNotification = {},
                    onCancelPermissionAlertNotification = {},
                    observeTurnEvents = { _, _ ->
                        flow {
                            emit(TurnEvent.StreamDisconnected)
                            awaitCancellation()
                        }
                    },
                    syncForPromptTurnCompletion = { _, _ ->
                        if (pollCalls.incrementAndGet() == 1) {
                            PromptTurnSettlement.FlushLagRetryNeeded
                        } else {
                            PromptTurnSettlement.ReadyToSpeak
                        }
                    },
                    clockElapsedMs = { System.currentTimeMillis() },
                    disconnectedPollIntervalMs = 40L,
                    connectedHeartbeatPollIntervalMs = 30_000L,
                    maxContinuousUnreachableMs = 45_000L,
                )
                val jobA = launch(Dispatchers.IO) {
                    runnerA.runAgentTurn(srv.id, baseUrl, pinned, "hi", fromStagedDraft = false)
                }
                assertTrue("Expected fast disconnected poll + flush-lag retry settlement", settledLatch.await(10, TimeUnit.SECONDS))
                assertEquals(2, pollCalls.get())
                jobA.cancel()
                jobA.join()

                // Part B: Half-open WS (StreamConnected, never disconnected) with continuous HTTP failures still trips offline escape!
                var nowElapsedMs = 1_000L
                val errorLatch = CountDownLatch(1)
                val runnerB = AgentTurnRunner(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = SessionClient(httpClient),
                    eventStreamClient = EventStreamClient(httpClient),
                    promptOrganizer = PromptOrganizer(httpClient),
                    voiceControlPlane = VoiceControlPlane(httpClient, shouldSkipDecisionBridge = { true }),
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { TtsPlaybackResult.COMPLETED },
                    currentState = { sm.currentState },
                    activeSessionKey = { TokenStore.sessionKeyFor(srv.id, pinned) },
                    currentStagedDraft = { null },
                    updateStagedDraft = {},
                    currentPendingQuickTranscript = { null },
                    clearPendingQuickTranscript = {},
                    setPendingQuickTranscript = {},
                    updateLastTranscript = {},
                    updateLastSpokenSummary = {},
                    updateStatusText = {},
                    setOrganizingDraft = {},
                    syncActiveBubble = {},
                    onTranscriptReady = {},
                    onDraftPreviewReady = { sm.dispatch(PttEvent.DraftPreviewReady) },
                    onAgentCompleted = {},
                    onAgentInterrupted = {},
                    onPermissionAsked = {},
                    onPermissionResolved = {},
                    onTtsFinished = {},
                    onError = { _, _ -> errorLatch.countDown() },
                    onPostPermissionAlertNotification = {},
                    onCancelPermissionAlertNotification = {},
                    observeTurnEvents = { _, _ ->
                        flow {
                            emit(TurnEvent.StreamConnected)
                            awaitCancellation()
                        }
                    },
                    syncForPromptTurnCompletion = { _, _ ->
                        nowElapsedMs += 25_000L
                        throw java.io.IOException("502 proxy loop")
                    },
                    clockElapsedMs = { nowElapsedMs },
                    disconnectedPollIntervalMs = 30L,
                    connectedHeartbeatPollIntervalMs = 40L,
                    maxContinuousUnreachableMs = 45_000L,
                )
                val jobB = launch(Dispatchers.IO) {
                    runnerB.runAgentTurn(srv.id, baseUrl, pinned, "hi", fromStagedDraft = false)
                }
                assertTrue("Expected offline escape even with half-open WS", errorLatch.await(10, TimeUnit.SECONDS))
                jobB.join()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `WAITING_AGENT ignores initial StreamConnected without spurious poll and reconciles immediately on real mid-turn reconnect`() =
        runBlocking<Unit> {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val eventsFlow = MutableSharedFlow<TurnEvent>(extraBufferCapacity = 8)
                val promptSentLatch = CountDownLatch(1)
                val duplicateConnectedDrainedLatch = CountDownLatch(1)
                val reconcileCount = AtomicInteger(0)
                val settledLatch = CountDownLatch(1)

                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/api/session/ses_1/message?limit=${SessionClient.DEFAULT_PAGE_LIMIT}" ->
                            MockResponse().setResponseCode(200).setBody("""{"data":[],"cursor":{}}""")
                        "/api/session/ses_1/prompt" -> {
                            promptSentLatch.countDown()
                            MockResponse().setResponseCode(200).setBody("""{"id":"u_1"}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }

                val store = TokenStore(InMemoryPrefs())
                val srv = store.upsertServer(baseUrl, label = "Host", token = "tok")
                val pinned = PinnedSession("ses_1", "/proj", "Payments")
                store.updatePinnedSession(srv.id, pinned)
                val sm = PttStateMachine(initialState = PttState.WAITING_AGENT)
                val httpClient = OpenChamberHttp.createClient()
                val runner = AgentTurnRunner(
                    scope = scope,
                    tokenStore = store,
                    sessionClient = SessionClient(httpClient),
                    eventStreamClient = EventStreamClient(httpClient),
                    promptOrganizer = PromptOrganizer(httpClient),
                    voiceControlPlane = VoiceControlPlane(httpClient, shouldSkipDecisionBridge = { true }),
                    voiceUxLogger = VoiceUxLogger(logFile = null),
                    speakTts = { TtsPlaybackResult.COMPLETED },
                    currentState = { sm.currentState },
                    activeSessionKey = { TokenStore.sessionKeyFor(srv.id, pinned) },
                    currentStagedDraft = { null },
                    updateStagedDraft = {},
                    currentPendingQuickTranscript = { null },
                    clearPendingQuickTranscript = {},
                    setPendingQuickTranscript = {},
                    updateLastTranscript = {},
                    updateLastSpokenSummary = {},
                    updateStatusText = {},
                    setOrganizingDraft = {},
                    syncActiveBubble = {},
                    onTranscriptReady = {},
                    onDraftPreviewReady = { sm.dispatch(PttEvent.DraftPreviewReady) },
                    onAgentCompleted = { settledLatch.countDown() },
                    onAgentInterrupted = {},
                    onPermissionAsked = {},
                    onPermissionResolved = {},
                    onTtsFinished = {},
                    onError = { _, _ -> },
                    onPostPermissionAlertNotification = {},
                    onCancelPermissionAlertNotification = { duplicateConnectedDrainedLatch.countDown() },
                    observeTurnEvents = { _, _ ->
                        eventsFlow.onSubscription { emit(TurnEvent.StreamConnected) }
                    },
                    syncForPromptTurnCompletion = { _, _ ->
                        reconcileCount.incrementAndGet()
                        PromptTurnSettlement.ReadyToSpeak
                    },
                    clockElapsedMs = { System.currentTimeMillis() },
                    disconnectedPollIntervalMs = 30_000L,
                    connectedHeartbeatPollIntervalMs = 30_000L,
                    maxContinuousUnreachableMs = 45_000L,
                )

                val turnJob = launch(Dispatchers.IO) {
                    runner.runAgentTurn(srv.id, baseUrl, pinned, "hello", fromStagedDraft = false)
                }
                assertTrue(promptSentLatch.await(10, TimeUnit.SECONDS))

                // Duplicate StreamConnected while already connected must NOT trigger ws_reconnect reconciliation.
                // Follow immediately with PermissionResolved and await onCancelPermissionAlertNotification as a
                // causal FIFO sentinel proving the single-writer loop processed duplicate StreamConnected first.
                eventsFlow.emit(TurnEvent.StreamConnected)
                eventsFlow.emit(TurnEvent.PermissionResolved)
                assertTrue(duplicateConnectedDrainedLatch.await(10, TimeUnit.SECONDS))
                assertEquals(0, reconcileCount.get())

                // Real disconnect -> reconnect MUST immediately trigger ws_reconnect reconciliation
                eventsFlow.emit(TurnEvent.StreamDisconnected)
                eventsFlow.emit(TurnEvent.StreamConnected)
                assertTrue("Expected immediate reconciliation on WS reconnect", settledLatch.await(10, TimeUnit.SECONDS))
                assertEquals(1, reconcileCount.get())
                turnJob.join()
            } finally {
                scope.cancel()
            }
        }
}
