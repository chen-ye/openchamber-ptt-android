package com.openchamber.ptt.tts

import com.openchamber.ptt.network.OpenChamberHttp
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.concurrent.TimeUnit

class TtsClientTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun wrapPreviewWav(wavBytes: ByteArray, contentType: String = "audio/wav"): String {
        val b64 = Base64.getEncoder().encodeToString(wavBytes)
        val inner = """{"audioBase64":"$b64","contentType":"$contentType"}"""
        return """{"status":200,"body":"${inner.replace("\"", "\\\"")}"}"""
    }

    @Test
    fun `sanitizeForTts runs locally in-process with zero network calls`() = runTest {
        val ttsClient = TtsClient(httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_secret" }))
        val baseUrl = server.url("/").toString().trimEnd('/')

        val result = ttsClient.sanitizeForTts(
            serverUrl = baseUrl,
            text = "```bash\n./gradlew test\n```\nBuild **passed** with 0 warnings.",
        )

        assertTrue(result.contains("Build passed with 0 warnings."))
        assertFalse(result.contains("```"))
        assertFalse(result.contains("**"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `ttsHttpClient and guestPreviewHttpClient enforce bounded timeouts`() {
        val defaultClient = OpenChamberHttp.createClient()
        assertEquals(30_000, defaultClient.readTimeoutMillis)

        val ttsClient = TtsClient(httpClient = defaultClient)
        assertEquals(20_000, ttsClient.ttsHttpClient.readTimeoutMillis)
        assertEquals(20_000, ttsClient.ttsHttpClient.callTimeoutMillis)
        assertEquals(15_000, ttsClient.guestPreviewHttpClient.readTimeoutMillis)
        assertEquals(15_000, ttsClient.guestPreviewHttpClient.callTimeoutMillis)
        assertEquals(6_000, ttsClient.summarizeHttpClient.readTimeoutMillis)
        assertEquals(6_000, ttsClient.summarizeHttpClient.callTimeoutMillis)
    }

    @Test
    fun `synthesizeWithEngine GEMINI_BRIDGE routes through guest preview with stringified body and no directory header`() = runTest {
        val wavBytes = WavParserTest.buildStandardWav(
            sampleRate = 24000,
            channels = 1,
            bitsPerSample = 16,
            pcm = byteArrayOf(1, 2, 3, 4),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(wrapPreviewWav(wavBytes)))

        val httpClient = OpenChamberHttp.createClient(
            tokenProvider = { "oc_tok" },
            directoryForUrlProvider = { "/nodes/abcdef012345/home/user/repo" },
        )
        val ttsClient = TtsClient(httpClient = httpClient)
        val baseUrl = server.url("/").toString().trimEnd('/')

        val audio = ttsClient.synthesizeWithEngine(
            serverUrl = baseUrl,
            text = "Hello pilot",
            engine = TtsEngine.GEMINI_BRIDGE,
        )

        assertEquals("audio/wav", audio.contentType)
        assertArrayEquals(wavBytes, audio.bytes)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals(TtsClient.GUEST_TTS_SERVICE_REQUEST_PATH, req.path)
        assertEquals("Bearer oc_tok", req.getHeader("Authorization"))
        assertNull(req.getHeader("x-opencode-directory"))
        assertNull(req.getHeader("x-opencode-directory-encoding"))

        val outer = json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("POST", outer["method"]?.jsonPrimitive?.content)
        assertEquals("/preview", outer["path"]?.jsonPrimitive?.content)
        val innerRaw = outer["body"]!!.jsonPrimitive.content
        val inner = json.parseToJsonElement(innerRaw).jsonObject
        assertEquals("Kore", inner["voice"]?.jsonPrimitive?.content)
        assertEquals("Hello pilot", inner["input"]?.jsonPrimitive?.content)
        assertEquals(1.0, inner["speed"]!!.jsonPrimitive.double, 0.0001)
        assertFalse(inner.containsKey("baseURL"))
        assertFalse(inner.containsKey("model"))
    }

    @Test
    fun `synthesizeWithEngine GEMINI_BRIDGE splits long text on sentence boundaries and concatenates WAVs`() = runTest {
        val pcm1 = byteArrayOf(1, 0, 2, 0)
        val pcm2 = byteArrayOf(3, 0, 4, 0)
        val wav1 = WavParserTest.buildStandardWav(24000, 1, 16, pcm1)
        val wav2 = WavParserTest.buildStandardWav(24000, 1, 16, pcm2)
        server.enqueue(MockResponse().setResponseCode(200).setBody(wrapPreviewWav(wav1)))
        server.enqueue(MockResponse().setResponseCode(200).setBody(wrapPreviewWav(wav2)))

        val sentenceA = "First sentence is long enough to fill most of the chunk window. ".repeat(14).trim()
        val sentenceB = "Second sentence finishes the spoken briefing cleanly. ".repeat(14).trim()
        val longText = "$sentenceA $sentenceB"
        assertTrue(longText.length > TtsClient.GEMINI_PREVIEW_CHUNK_MAX_CHARS)

        val ttsClient = TtsClient(httpClient = OpenChamberHttp.createClient())
        val baseUrl = server.url("/").toString().trimEnd('/')

        val audio = ttsClient.synthesizeWithEngine(
            serverUrl = baseUrl,
            text = longText,
            engine = TtsEngine.GEMINI_BRIDGE,
        )

        assertEquals(2, server.requestCount)
        assertEquals("audio/wav", audio.contentType)
        val combined = WavParser.parse(audio.bytes)
        assertEquals(24000, combined.sampleRate)
        assertEquals(1, combined.channels)
        assertEquals(16, combined.bitsPerSample)
        assertArrayEquals(pcm1 + pcm2, combined.pcmData)
    }

    @Test
    fun `synthesizeWithEngine GEMINI_BRIDGE surfaces inner 503 and fast-skips when bridge unavailable`() = runTest {
        val unconfInner = """{"error":"targetUrl unconfigured"}"""
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"status":503,"body":"${unconfInner.replace("\"", "\\\"")}"}"""),
        )

        val ttsClient = TtsClient(httpClient = OpenChamberHttp.createClient())
        val baseUrl = server.url("/").toString().trimEnd('/')
        try {
            ttsClient.synthesizeWithEngine(baseUrl, "Test 503", engine = TtsEngine.GEMINI_BRIDGE)
            fail("Expected TtsException(503)")
        } catch (ex: TtsException) {
            assertEquals(503, ex.statusCode)
            assertTrue(ex.message?.contains("targetUrl unconfigured") == true)
        }

        val skippingClient = TtsClient(
            httpClient = OpenChamberHttp.createClient(),
            shouldSkipGeminiBridge = { true },
        )
        try {
            skippingClient.synthesizeWithEngine(baseUrl, "Should skip", engine = TtsEngine.GEMINI_BRIDGE)
            fail("Expected TtsException(503) fast-skip")
        } catch (ex: TtsException) {
            assertEquals(503, ex.statusCode)
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `synthesizeWithEngine LOCAL_KOKORO omits speakerId when null and includes it when pinned`() = runTest {
        val kokoroWav = WavParserTest.buildStandardWav(24000, 1, 16, byteArrayOf(9, 8, 7, 6))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/wav; charset=binary")
                .setBody(Buffer().write(kokoroWav)),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/wav")
                .setBody(Buffer().write(kokoroWav)),
        )

        val ttsClient = TtsClient(httpClient = OpenChamberHttp.createClient())
        val baseUrl = server.url("/").toString().trimEnd('/')

        val audioDefault = ttsClient.synthesizeWithEngine(
            serverUrl = baseUrl,
            text = "Kokoro host default",
            engine = TtsEngine.LOCAL_KOKORO,
            kokoroSpeakerId = null,
        )
        assertEquals("audio/wav", audioDefault.contentType)
        assertArrayEquals(kokoroWav, audioDefault.bytes)

        val reqDefault = server.takeRequest()
        assertEquals("/api/dictation/tts/speak", reqDefault.path)
        val bodyDefault = json.parseToJsonElement(reqDefault.body.readUtf8()).jsonObject
        assertFalse("speakerId must be omitted when null", bodyDefault.containsKey("speakerId"))
        assertEquals(1.0, bodyDefault["speed"]!!.jsonPrimitive.double, 0.0001)

        ttsClient.synthesizeWithEngine(
            serverUrl = baseUrl,
            text = "Kokoro pinned speaker",
            engine = TtsEngine.LOCAL_KOKORO,
            kokoroSpeakerId = 3,
        )
        val bodyPinned = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(3, bodyPinned["speakerId"]!!.jsonPrimitive.int)
    }

    @Test
    fun `synthesizeWithEngine OPENAI_CLOUD defaults non-OpenAI voice to alloy and omits baseURL`() = runTest {
        val wavBytes = WavParserTest.buildStandardWav(24000, 1, 16, byteArrayOf(4, 3, 2, 1))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/wav")
                .setBody(Buffer().write(wavBytes)),
        )

        val ttsClient = TtsClient(
            httpClient = OpenChamberHttp.createClient(
                directoryForUrlProvider = { "/nodes/abcdef012345/home/user/repo" },
            ),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')

        val audio = ttsClient.synthesizeWithEngine(
            serverUrl = baseUrl,
            text = "OpenAI fallback",
            voice = "Sulafat",
            engine = TtsEngine.OPENAI_CLOUD,
        )

        assertArrayEquals(wavBytes, audio.bytes)
        val req = server.takeRequest()
        assertEquals("/api/tts/speak", req.path)
        assertNull(req.getHeader("x-opencode-directory"))
        val body = json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("alloy", body["voice"]?.jsonPrimitive?.content)
        assertEquals("gpt-4o-mini-tts", body["model"]?.jsonPrimitive?.content)
        assertTrue(!body.containsKey("baseURL"))
    }

    @Test
    fun `synthesizeWithEngine throws TtsException with HTTP statusCode on outer 401`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))

        val ttsClient = TtsClient(httpClient = OpenChamberHttp.createClient())
        val baseUrl = server.url("/").toString().trimEnd('/')

        try {
            ttsClient.synthesizeWithEngine(
                serverUrl = baseUrl,
                text = "Expired token",
                engine = TtsEngine.GEMINI_BRIDGE,
            )
            fail("Expected TtsException")
        } catch (ex: TtsException) {
            assertEquals(401, ex.statusCode)
        }
    }

    @Test
    fun `inner guest 401 and 403 map to non-401 upstream status so OpenChamber auth is never cleared`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val ttsClient = TtsClient(httpClient = OpenChamberHttp.createClient())

        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"status":401,"body":"{\"error\":\"invalid gemini api key\"}"}"""),
        )
        try {
            ttsClient.synthesizeWithEngine(baseUrl, "Preview", engine = TtsEngine.GEMINI_BRIDGE)
            fail("Expected TtsException for inner 401")
        } catch (ex: TtsException) {
            assertEquals(502, ex.statusCode)
            assertTrue(ex.message?.contains("invalid gemini api key") == true)
        }

        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"status":403,"body":"{\"error\":\"forbidden\"}"}"""),
        )
        try {
            ttsClient.fetchVoices(baseUrl)
            fail("Expected TtsException for inner 403")
        } catch (ex: TtsException) {
            assertEquals(502, ex.statusCode)
            assertTrue(ex.message?.contains("403") == true)
        }
    }

    @Test
    fun `fetchVoices parses guest service proxy response and omits directory header`() = runTest {
        val innerJson = """{"object":"list","default_voice":"Kore","voices":[{"id":"Kore","name":"Kore","display_name":"Kore","category":"featured","language":"en-US","language_label":"English (US)","gender":"female","accent":"American","style":"Firm","pitch":"medium","description":"Grounded"},{"id":"Puck","name":"Puck","display_name":"Puck","category":"featured","language":"en-US","language_label":"English (US)","gender":"male","accent":"American","style":"Upbeat","pitch":"medium","description":"Upbeat"}]}"""
        val escaped = innerJson.replace("\"", "\\\"")
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":200,"body":"$escaped"}"""))

        val client = TtsClient(
            OpenChamberHttp.createClient(
                tokenProvider = { "oc_client_test" },
                directoryForUrlProvider = { "/nodes/abcdef012345/home/user/repo" },
            ),
        )
        val catalog = client.fetchVoices(server.url("/").toString().trimEnd('/'))

        assertEquals("Kore", catalog.defaultVoice)
        assertEquals(2, catalog.voices.size)
        assertEquals("Puck", catalog.voices[1].id)

        val req = server.takeRequest()
        assertEquals("/api/guests/gemini-tts-bridge/service/request", req.path)
        assertNull(req.getHeader("x-opencode-directory"))
        assertTrue(req.body.readUtf8().contains("/v1/audio/voices"))
    }

    @Test
    fun `prepareTextForTts SUMMARIZED translates via small-model and skips destructive server sanitize`() = runTest {
        val longReply = "Detailed build output: ".repeat(15)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"text":"The build succeeded **cleanly** in `TtsClient.kt`."}"""),
        )

        val ttsClient = TtsClient(httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }))
        val baseUrl = server.url("/").toString().trimEnd('/')

        val prepared = ttsClient.prepareTextForTts(baseUrl, longReply, TtsInputMode.SUMMARIZED)
        assertEquals("The build succeeded cleanly in TtsClient.kt.", prepared)
        assertEquals(1, server.requestCount)

        val smallModelReq = server.takeRequest()
        assertEquals("/api/small-model/generate", smallModelReq.path)
        val smallBody = json.parseToJsonElement(smallModelReq.body.readUtf8()).jsonObject
        assertEquals(longReply.trim(), smallBody["prompt"]?.jsonPrimitive?.content)
        assertEquals(TtsClient.SUMMARIZE_SYSTEM_PROMPT, smallBody["system"]?.jsonPrimitive?.content)
    }

    @Test
    fun `prepareTextForTts SUMMARIZED falls back locally on 404 without calling retired summarize and activates 60s cooldown`() = runTest {
        var nowMs = 1_000L
        val longReply = "Long **reply** text. ".repeat(20)
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"No small model"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Recovered spoken summary."}"""))

        val ttsClient = TtsClient(
            httpClient = OpenChamberHttp.createClient(),
            smallModelCooldownMs = 60_000L,
            clockMs = { nowMs },
        )
        val baseUrl = server.url("/").toString().trimEnd('/')

        // 1st call gets 404 -> falls back in-process immediately (zero /api/text/summarize call)
        val first = ttsClient.prepareTextForTts(baseUrl, longReply, TtsInputMode.SUMMARIZED)
        assertFalse(first.contains("**"))
        assertEquals(1, server.requestCount)
        assertEquals("/api/small-model/generate", server.takeRequest().path)

        // 2nd call within 60s cooldown skips network completely
        nowMs = 30_000L
        val second = ttsClient.prepareTextForTts(baseUrl, longReply, TtsInputMode.SUMMARIZED)
        assertFalse(second.contains("**"))
        assertEquals(1, server.requestCount)

        // 3rd call after 60s cooldown retries /api/small-model/generate cleanly
        nowMs = 62_000L
        val third = ttsClient.prepareTextForTts(baseUrl, longReply, TtsInputMode.SUMMARIZED)
        assertEquals("Recovered spoken summary.", third)
        assertEquals(2, server.requestCount)

        // Short plain prose skips network calls
        assertEquals(
            "Short reply.",
            ttsClient.prepareTextForTts(baseUrl, "Short **reply**.", TtsInputMode.SUMMARIZED),
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `prepareTextForTts SUMMARIZED propagates 401 without setting cooldown`() = runTest {
        val longReply = "Auth check reply. ".repeat(20)
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Back online."}"""))

        val ttsClient = TtsClient(httpClient = OpenChamberHttp.createClient(), clockMs = { 10_000L })
        val baseUrl = server.url("/").toString().trimEnd('/')

        assertEquals(
            "Keep **raw** text",
            ttsClient.prepareTextForTts(baseUrl, "  Keep **raw** text  ", TtsInputMode.RAW),
        )
        assertEquals(0, server.requestCount)

        try {
            ttsClient.prepareTextForTts(baseUrl, longReply, TtsInputMode.SUMMARIZED)
            fail("Expected TtsException(401)")
        } catch (ex: TtsException) {
            assertEquals(401, ex.statusCode)
        }

        // Next call is NOT blocked by cooldown after 401
        val after = ttsClient.prepareTextForTts(baseUrl, longReply, TtsInputMode.SUMMARIZED)
        assertEquals("Back online.", after)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `summarizeForSpeech uses bounded summarizeTimeoutMs and sets cooldown on timeout`() = runTest {
        var nowMs = 5_000L
        val releaseBlockedResponse = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                releaseBlockedResponse.await(15, TimeUnit.SECONDS)
                return MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"text":"Delayed response"}""")
            }
        }

        try {
            val ttsClient = TtsClient(
                httpClient = OpenChamberHttp.createClient(),
                summarizeTimeoutMs = 150L,
                smallModelCooldownMs = 60_000L,
                clockMs = { nowMs },
            )
            assertEquals(150, ttsClient.summarizeHttpClient.readTimeoutMillis)
            assertEquals(TtsClient.DEFAULT_TTS_TIMEOUT_MS.toInt(), ttsClient.ttsHttpClient.readTimeoutMillis)

            val baseUrl = server.url("/").toString().trimEnd('/')
            assertNull(ttsClient.summarizeForSpeech(baseUrl, "Long text ".repeat(30)))
            assertEquals(1, server.requestCount)

            // Within cooldown window, skips immediately
            nowMs = 10_000L
            assertNull(ttsClient.summarizeForSpeech(baseUrl, "Long text ".repeat(30)))
            assertEquals(1, server.requestCount)
        } finally {
            releaseBlockedResponse.countDown()
        }
    }

    @Test
    fun `buildSpokenSystemPrompt contains no hardcoded workstation ports or model IDs`() {
        val prompt = TtsClient.buildSpokenSystemPrompt(SpokenDetailLevel.DETAILED)
        assertFalse(prompt.contains("4005"))
        assertFalse(prompt.contains("4006"))
        assertFalse(prompt.contains("4096"))
        assertFalse(prompt.contains("openchamber_api35"))
        assertFalse(prompt.contains("gemini-3.8-flash-lite-tts"))
    }

    @Test
    fun `prepareTextForTtsDetailed does not poison SUMMARIZED cache when small-model fails and caches genuine summaries`() = runTest {
        var nowMs = 1_000L
        val longReply = "Detailed build output: ".repeat(15)
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"transient"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Genuine spoken summary."}"""))

        val cache = TtsCache(tempFolder.newFolder("client_prep_cache"))
        try {
            val client = TtsClient(
                httpClient = OpenChamberHttp.createClient(),
                ttsCache = cache,
                smallModelCooldownMs = 60_000L,
                clockMs = { nowMs },
            )
            val baseUrl = server.url("/").toString().trimEnd('/')

            // 1st call fails small-model -> falls back locally without poisoning SUMMARIZED cache
            val first = client.prepareTextForTtsDetailed(baseUrl, longReply, TtsInputMode.SUMMARIZED)
            assertFalse(first.cacheHit)
            assertEquals("/api/small-model/generate", server.takeRequest().path)

            // Advance past cooldown -> hits small-model cleanly and populates cache
            nowMs = 65_000L
            val second = client.prepareTextForTtsDetailed(baseUrl, longReply, TtsInputMode.SUMMARIZED)
            assertEquals("Genuine spoken summary.", second.text)
            assertFalse(second.cacheHit)
            assertEquals("/api/small-model/generate", server.takeRequest().path)

            // 3rd call hits cache with 0 network requests
            val third = client.prepareTextForTtsDetailed(baseUrl, longReply, TtsInputMode.SUMMARIZED)
            assertEquals("Genuine spoken summary.", third.text)
            assertTrue(third.cacheHit)
            assertEquals(2, server.requestCount)
        } finally {
            cache.close()
        }
    }

    @Test
    fun `prepareTextForTtsDetailed SANITIZED runs locally with zero network requests`() = runTest {
        val raw = "Markdown **reply** to sanitize."
        val cache = TtsCache(tempFolder.newFolder("client_sanitize_cache"))
        try {
            val client = TtsClient(httpClient = OpenChamberHttp.createClient(), ttsCache = cache)
            val baseUrl = server.url("/").toString().trimEnd('/')

            val first = client.prepareTextForTtsDetailed(baseUrl, raw, TtsInputMode.SANITIZED)
            assertEquals("Markdown reply to sanitize.", first.text)
            assertFalse(first.cacheHit)
            assertEquals(0, server.requestCount)
        } finally {
            cache.close()
        }
    }

    @Test
    fun `synthesizeWithEngineDetailed serves cached audio offline after server shutdown`() = runTest {
        val wavBytes = WavParserTest.buildStandardWav(24000, 1, 16, byteArrayOf(11, 22, 33, 44))
        server.enqueue(MockResponse().setResponseCode(200).setBody(wrapPreviewWav(wavBytes)))

        val cache = TtsCache(tempFolder.newFolder("client_audio_cache"))
        try {
            val client = TtsClient(httpClient = OpenChamberHttp.createClient(), ttsCache = cache)
            val baseUrl = server.url("/").toString().trimEnd('/')

            val first = client.synthesizeWithEngineDetailed(baseUrl, "Offline test", "Kore", TtsEngine.GEMINI_BRIDGE)
            assertFalse(first.cacheHit)
            assertArrayEquals(wavBytes, first.audio.bytes)

            server.shutdown()

            val second = client.synthesizeWithEngineDetailed(baseUrl, "Offline test", "Kore", TtsEngine.GEMINI_BRIDGE)
            assertTrue(second.cacheHit)
            assertEquals("audio/wav", second.audio.contentType)
            assertArrayEquals(wavBytes, second.audio.bytes)
        } finally {
            cache.close()
        }
    }
}
