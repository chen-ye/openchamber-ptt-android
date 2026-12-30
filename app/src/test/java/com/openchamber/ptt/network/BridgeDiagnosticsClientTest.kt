package com.openchamber.ptt.network

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class BridgeDiagnosticsClientTest {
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

    private fun wrapInner(status: Int, innerJson: String): String =
        """{"status":$status,"body":"${innerJson.replace("\"", "\\\"")}"}"""

    @Test
    fun `maps ready tts-bridge status and decisions-bridge state and omits directory headers`() = runTest {
        val ttsInner = """{"rows":[{"id":"tts-bridge","dot":"success","value":"Configured"}]}"""
        val decisionsInner = """{"defaultModel":"gemini-decision-2","auth":{"configured":true},"stats":{"healthy":true}}"""
        // Fetch runs concurrently so dispatch by request body path
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                assertNull("Must omit x-opencode-directory", request.getHeader("x-opencode-directory"))
                return when {
                    request.path == BridgeDiagnosticsClient.GUEST_TTS_SERVICE_REQUEST_PATH && body.contains("/status") ->
                        MockResponse().setResponseCode(200).setBody(wrapInner(200, ttsInner))
                    request.path == BridgeDiagnosticsClient.GUEST_DECISIONS_SERVICE_REQUEST_PATH && body.contains("/state") ->
                        MockResponse().setResponseCode(200).setBody(wrapInner(200, decisionsInner))
                    else -> MockResponse().setResponseCode(404).setBody("unexpected")
                }
            }
        }

        val httpClient = OpenChamberHttp.createClient(
            tokenForUrlProvider = { "tok_hub" },
            directoryForUrlProvider = { "/nodes/abcdef012345/home/user/repo" },
        )
        val client = BridgeDiagnosticsClient(httpClient = httpClient, clockMs = { 42_000L })
        val baseUrl = server.url("/").toString().trimEnd('/')

        val status = client.refreshServerStatus(baseUrl, checkTtsBridge = true, force = true)
        assertEquals(BridgeReadiness.Ready("Configured"), status.ttsBridge)
        assertEquals(BridgeReadiness.Ready("gemini-decision-2"), status.decisionsBridge)
        assertEquals(42_000L, status.checkedAtMs)
        assertFalse(client.shouldSkipTtsBridge(baseUrl))
        assertFalse(client.shouldSkipDecisionsBridge(baseUrl))
    }

    @Test
    fun `maps 404, 400 DISABLED, 502 SERVICE_FAILED, and unconfigured responses`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = BridgeDiagnosticsClient(OpenChamberHttp.createClient())

        // 404 -> NotInstalled (skip runtime calls)
        server.enqueue(MockResponse().setResponseCode(404).setBody("Not found"))
        val notInstalled = client.checkTtsBridge(baseUrl)
        assertEquals(BridgeReadiness.NotInstalled, notInstalled)
        assertTrue(notInstalled.shouldSkipRuntimeCalls)

        // 400 DISABLED -> Disabled (skip runtime calls)
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"code":"DISABLED","message":"Bridge disabled"}"""))
        val disabled = client.checkDecisionsBridge(baseUrl)
        assertTrue(disabled is BridgeReadiness.Disabled)
        assertTrue(disabled.shouldSkipRuntimeCalls)

        // 502 SERVICE_FAILED -> ServiceFailed (do not permanently skip runtime calls)
        server.enqueue(MockResponse().setResponseCode(502).setBody("""{"code":"SERVICE_FAILED","message":"Crash"}"""))
        val failed = client.checkTtsBridge(baseUrl)
        assertTrue(failed is BridgeReadiness.ServiceFailed)
        assertFalse(failed.shouldSkipRuntimeCalls)

        // 200 unconfigured row for tts-bridge -> Unconfigured (skip runtime calls)
        val unconfTts = """{"rows":[{"id":"tts-bridge","dot":"warning","value":"(unconfigured)"}]}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(wrapInner(200, unconfTts)))
        val unconfTtsRes = client.checkTtsBridge(baseUrl)
        assertTrue(unconfTtsRes is BridgeReadiness.Unconfigured)
        assertTrue(unconfTtsRes.shouldSkipRuntimeCalls)

        // 200 missing credentials for decisions-bridge -> Unconfigured (skip runtime calls)
        val unconfDec = """{"auth":{"configured":false,"warning":{"severity":"error","message":"missing key"}},"stats":{"healthy":false}}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(wrapInner(200, unconfDec)))
        val unconfDecRes = client.checkDecisionsBridge(baseUrl)
        assertEquals(BridgeReadiness.Unconfigured("missing key"), unconfDecRes)
        assertTrue(unconfDecRes.shouldSkipRuntimeCalls)
    }

    @Test
    fun `propagates HTTP 401 as BridgeDiagnosticsException`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        val client = BridgeDiagnosticsClient(OpenChamberHttp.createClient())
        val baseUrl = server.url("/").toString().trimEnd('/')

        try {
            client.checkTtsBridge(baseUrl)
            fail("Expected BridgeDiagnosticsException(401)")
        } catch (ex: BridgeDiagnosticsException) {
            assertEquals(401, ex.statusCode)
        }

        try {
            client.checkDecisionsBridge(baseUrl)
            fail("Expected BridgeDiagnosticsException(401)")
        } catch (ex: BridgeDiagnosticsException) {
            assertEquals(401, ex.statusCode)
        }
    }

    @Test
    fun `single-flight coalesces concurrent refreshServerStatus calls per server URL`() = runTest {
        val ttsInner = """{"rows":[{"id":"tts-bridge","dot":"success","value":"OK"}]}"""
        val decisionsInner = """{"defaultModel":"gemini-decision-2","auth":{"configured":true},"stats":{"healthy":true}}"""
        val hitCount = java.util.concurrent.atomic.AtomicInteger(0)
        val bothProbesStarted = java.util.concurrent.CountDownLatch(2)
        val releaseProbes = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                hitCount.incrementAndGet()
                bothProbesStarted.countDown()
                releaseProbes.await(10, TimeUnit.SECONDS)
                return when (request.path) {
                    BridgeDiagnosticsClient.GUEST_TTS_SERVICE_REQUEST_PATH ->
                        MockResponse().setResponseCode(200)
                            .setBody(wrapInner(200, ttsInner))
                    BridgeDiagnosticsClient.GUEST_DECISIONS_SERVICE_REQUEST_PATH ->
                        MockResponse().setResponseCode(200)
                            .setBody(wrapInner(200, decisionsInner))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val client = BridgeDiagnosticsClient(OpenChamberHttp.createClient())
        val baseUrl = server.url("/").toString().trimEnd('/')
        val callers = listOf(
            async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                client.refreshServerStatus(baseUrl, checkTtsBridge = true, force = true)
            },
            async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                client.refreshServerStatus("$baseUrl/", checkTtsBridge = true, force = true)
            },
            async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                client.refreshServerStatus(baseUrl, checkTtsBridge = true, force = false)
            },
        )
        assertTrue(bothProbesStarted.await(10, TimeUnit.SECONDS))
        releaseProbes.countDown()
        val results = callers.awaitAll()

        assertEquals(2, hitCount.get())
        results.forEach {
            assertEquals(BridgeReadiness.Ready("OK"), it.ttsBridge)
            assertEquals(BridgeReadiness.Ready("gemini-decision-2"), it.decisionsBridge)
        }
    }

    @Test
    fun `inner guest 401 and 403 map to Unconfigured without throwing BridgeDiagnosticsException 401`() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = BridgeDiagnosticsClient(OpenChamberHttp.createClient())

        server.enqueue(MockResponse().setResponseCode(200).setBody(wrapInner(401, """{"error":"bad gemini key"}""")))
        val tts401 = client.checkTtsBridge(baseUrl)
        assertEquals(BridgeReadiness.Unconfigured("bad gemini key"), tts401)
        assertTrue(tts401.shouldSkipRuntimeCalls)

        server.enqueue(MockResponse().setResponseCode(200).setBody(wrapInner(403, """{"message":"forbidden upstream"}""")))
        val dec403 = client.checkDecisionsBridge(baseUrl)
        assertEquals(BridgeReadiness.Unconfigured("forbidden upstream"), dec403)
        assertTrue(dec403.shouldSkipRuntimeCalls)
    }

    @Test
    fun `checkTtsBridge true joining an in-flight checkTtsBridge false upgrades cleanly without duplicating state call`() = runTest {
        val stateHits = java.util.concurrent.atomic.AtomicInteger(0)
        val statusHits = java.util.concurrent.atomic.AtomicInteger(0)
        val stateStarted = java.util.concurrent.CountDownLatch(1)
        val releaseState = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when (request.path) {
                BridgeDiagnosticsClient.GUEST_DECISIONS_SERVICE_REQUEST_PATH -> {
                    stateHits.incrementAndGet()
                    stateStarted.countDown()
                    releaseState.await(10, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200)
                        .setBody(wrapInner(200, """{"defaultModel":"gemini-decision-2","auth":{"configured":true},"stats":{"healthy":true}}"""))
                }
                BridgeDiagnosticsClient.GUEST_TTS_SERVICE_REQUEST_PATH -> {
                    statusHits.incrementAndGet()
                    MockResponse().setResponseCode(200)
                        .setBody(wrapInner(200, """{"rows":[{"id":"tts-bridge","dot":"success","value":"Ready"}]}"""))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val client = BridgeDiagnosticsClient(OpenChamberHttp.createClient())
        val baseUrl = server.url("/").toString().trimEnd('/')
        val decisionsOnly = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            client.refreshServerStatus(baseUrl, checkTtsBridge = false, force = true)
        }
        assertTrue(stateStarted.await(10, TimeUnit.SECONDS))
        val upgraded = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            client.refreshServerStatus(baseUrl, checkTtsBridge = true, force = true)
        }
        releaseState.countDown()

        val firstResult = decisionsOnly.await()
        val upgradedResult = upgraded.await()
        assertEquals(BridgeReadiness.Unknown, firstResult.ttsBridge)
        assertEquals(BridgeReadiness.Ready("gemini-decision-2"), firstResult.decisionsBridge)
        assertEquals(BridgeReadiness.Ready("Ready"), upgradedResult.ttsBridge)
        assertEquals(BridgeReadiness.Ready("gemini-decision-2"), upgradedResult.decisionsBridge)
        assertEquals("Should not duplicate /state probe", 1, stateHits.get())
        assertEquals("Should probe /status once to upgrade", 1, statusHits.get())
    }
}
