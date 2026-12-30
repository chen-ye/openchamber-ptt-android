package com.openchamber.ptt.voice

import com.openchamber.ptt.network.OpenChamberHttp
import com.openchamber.ptt.session.SessionApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EventStreamClientTest {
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

    @Test
    fun `filters strictly by targetSessionId ignores heartbeats and shutdown interruptions and maps TurnEvents`() =
        runTest {
            server.enqueue(
                MockResponse().withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"type":"ready","scope":"global"}""")
                            // 15s server heartbeat - must be ignored
                            webSocket.send(
                                """{"type":"event","directory":"global","payload":{"type":"openchamber:heartbeat","timestamp":1700000000000}}""",
                            )
                            // Subagent events - must be filtered out
                            webSocket.send(
                                """{"type":"event","eventId":"evt_sub_1","payload":{"id":"evt_sub_1","type":"permission.asked","data":{"id":"per_sub","sessionID":"ses_subagent","action":"bash"}}}""",
                            )
                            webSocket.send(
                                """{"type":"event","eventId":"evt_sub_2","payload":{"id":"evt_sub_2","type":"session.execution.succeeded","data":{"sessionID":"ses_subagent"}}}""",
                            )
                            webSocket.send(
                                """{"type":"event","eventId":"evt_sub_3","payload":{"id":"evt_sub_3","type":"session.execution.failed","data":{"sessionID":"ses_subagent","error":{"message":"sub fail"}}}}""",
                            )
                            // Target session shutdown interruption - must be ignored
                            webSocket.send(
                                """{"type":"event","eventId":"evt_shut","payload":{"id":"evt_shut","type":"session.execution.interrupted","data":{"sessionID":"ses_target","reason":"shutdown"}}}""",
                            )
                            // Target session permission.asked
                            webSocket.send(
                                """{"type":"event","eventId":"evt_perm","payload":{"id":"evt_perm","type":"permission.asked","data":{"id":"per_1","sessionID":"ses_target","action":"bash","resources":["ls"]}}}""",
                            )
                            // Target session user interruption
                            webSocket.send(
                                """{"type":"event","eventId":"evt_int","payload":{"id":"evt_int","type":"session.execution.interrupted","data":{"sessionID":"ses_target","reason":"user"}}}""",
                            )
                            // Target session failure
                            webSocket.send(
                                """{"type":"event","eventId":"evt_fail","payload":{"id":"evt_fail","type":"session.execution.failed","data":{"sessionID":"ses_target","error":{"type":"ProviderError","message":"rate limited"}}}}""",
                            )
                            // Target session completion
                            webSocket.send(
                                """{"type":"event","eventId":"evt_done","payload":{"id":"evt_done","type":"session.execution.succeeded","data":{"sessionID":"ses_target"}}}""",
                            )
                        }
                    },
                ),
            )

            val client = OpenChamberHttp.createClient(
                tokenProvider = { "oc_client_events_token" },
            )
            val streamClient = EventStreamClient(
                httpClient = client,
                initialReconnectDelayMs = 20L,
                maxReconnectDelayMs = 100L,
            )

            val baseUrl = server.url("/").toString().trimEnd('/')
            val events = streamClient
                .observeTurnEvents(serverUrl = baseUrl, targetSessionId = "ses_target")
                .take(5)
                .toList()

            assertEquals(
                listOf(
                    TurnEvent.StreamConnected,
                    TurnEvent.PermissionAsked("bash"),
                    TurnEvent.Interrupted("user"),
                    TurnEvent.Failed("rate limited"),
                    TurnEvent.Completed,
                ),
                events,
            )

            val recorded = server.takeRequest()
            assertEquals("/api/global/event/ws", recorded.path)
            assertEquals("Bearer oc_client_events_token", recorded.getHeader("Authorization"))
            assertEquals("http://${server.hostName}:${server.port}", recorded.getHeader("Origin"))
        }

    @Test
    fun `reconnects with lastEventId query parameter after disconnect`() = runTest {
        // First connection sends an event from another session (advancing cursor) then closes
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ready","scope":"global"}""")
                        webSocket.send(
                            """{"type":"event","eventId":"evt-42","payload":{"id":"evt-42","type":"session.text.delta","data":{"sessionID":"ses_other","delta":"hi"}}}""",
                        )
                        webSocket.close(1011, "upstream restart")
                    }
                },
            ),
        )

        // Second connection expects ?lastEventId=evt-42 and delivers completion for target session
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ready","scope":"global"}""")
                        webSocket.send(
                            """{"type":"event","eventId":"evt-43","payload":{"id":"evt-43","type":"session.execution.succeeded","data":{"sessionID":"ses_target"}}}""",
                        )
                    }
                },
            ),
        )

        val streamClient = EventStreamClient(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_client_reconnect" }),
            initialReconnectDelayMs = 20L,
            maxReconnectDelayMs = 50L,
        )

        val baseUrl = server.url("/").toString().trimEnd('/')
        val events = streamClient
            .observeTurnEvents(serverUrl = baseUrl, targetSessionId = "ses_target")
            .take(4)
            .toList()

        assertEquals(
            listOf(
                TurnEvent.StreamConnected,
                TurnEvent.StreamDisconnected,
                TurnEvent.StreamConnected,
                TurnEvent.Completed,
            ),
            events,
        )

        val firstReq = server.takeRequest()
        assertEquals("/api/global/event/ws", firstReq.path)

        val secondReq = server.takeRequest()
        assertEquals("/api/global/event/ws?lastEventId=evt-42", secondReq.path)
    }

    @Test
    fun `maps openchamber session-status idle to Completed and ignores busy`() {
        val streamClient = EventStreamClient(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_client_test" }),
        )

        val busyParsed = streamClient.parseFrame(
            """{"type":"event","eventId":"evt-50","payload":{"type":"openchamber:session-status","properties":{"sessionID":"ses_target","status":"busy","timestamp":1}}}""",
            targetSessionId = "ses_target",
        )
        assertEquals(null, busyParsed.turnEvent)

        val idleParsed = streamClient.parseFrame(
            """{"type":"event","eventId":"evt-51","payload":{"type":"openchamber:session-status","properties":{"sessionID":"ses_target","status":"idle","timestamp":2}}}""",
            targetSessionId = "ses_target",
        )
        assertEquals(TurnEvent.Completed, idleParsed.turnEvent)

        val permReplied = streamClient.parseFrame(
            """{"type":"event","eventId":"evt-52","payload":{"type":"permission.replied","properties":{"sessionID":"ses_target","requestID":"req-1"}}}""",
            targetSessionId = "ses_target",
        )
        assertEquals(TurnEvent.PermissionResolved, permReplied.turnEvent)
    }

    @Test
    fun `maps session synthetic frames for targetSessionId and ignores other sessions`() {
        val streamClient = EventStreamClient(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_client_test" }),
        )

        val withMetadata = streamClient.parseFrame(
            """{"type":"event","eventId":"evt-60","payload":{"id":"evt-60","type":"session.synthetic","data":{"sessionID":"ses_target","text":"Subagent finished","description":"wake","metadata":{"source":"openchamber-session"}}}}""",
            targetSessionId = "ses_target",
        )
        assertEquals(TurnEvent.SyntheticArrived(source = "openchamber-session"), withMetadata.turnEvent)

        val withoutMetadata = streamClient.parseFrame(
            """{"type":"event","eventId":"evt-61","payload":{"id":"evt-61","type":"session.synthetic","data":{"sessionID":"ses_target","text":"Subagent finished"}}}""",
            targetSessionId = "ses_target",
        )
        assertEquals(TurnEvent.SyntheticArrived(source = null), withoutMetadata.turnEvent)

        val otherSession = streamClient.parseFrame(
            """{"type":"event","eventId":"evt-62","payload":{"id":"evt-62","type":"session.synthetic","data":{"sessionID":"ses_other","text":"Subagent finished","metadata":{"source":"openchamber-session"}}}}""",
            targetSessionId = "ses_target",
        )
        assertNull(otherSession.turnEvent)
        assertEquals("evt-62", otherSession.eventId)
    }

    @Test
    fun `fails immediately with SessionApiException 401 on unauthorized handshake without reconnecting`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":"Unauthorized"}"""),
        )
        // Enqueue a second valid upgrade so any erroneous reconnect would succeed instead of throwing.
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ready","scope":"global"}""")
                        webSocket.send(
                            """{"type":"event","eventId":"evt-70","payload":{"id":"evt-70","type":"session.execution.succeeded","data":{"sessionID":"ses_target"}}}""",
                        )
                    }
                },
            ),
        )

        val streamClient = EventStreamClient(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "expired_token" }),
            initialReconnectDelayMs = 10L,
            maxReconnectDelayMs = 50L,
        )

        val baseUrl = server.url("/").toString().trimEnd('/')
        try {
            streamClient
                .observeTurnEvents(serverUrl = baseUrl, targetSessionId = "ses_target")
                .take(1)
                .toList()
            fail("Expected SessionApiException(401) on HTTP 401 WebSocket handshake")
        } catch (e: SessionApiException) {
            assertEquals(401, e.statusCode)
        }

        assertEquals(1, server.requestCount)
    }

    @Test
    fun `reconnects after transient 503 handshake error and delivers turn events`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setBody("Service Unavailable"),
        )
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ready","scope":"global"}""")
                        webSocket.send(
                            """{"type":"event","eventId":"evt-71","payload":{"id":"evt-71","type":"session.execution.succeeded","data":{"sessionID":"ses_target"}}}""",
                        )
                    }
                },
            ),
        )

        val streamClient = EventStreamClient(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_client_retry" }),
            initialReconnectDelayMs = 10L,
            maxReconnectDelayMs = 50L,
        )

        val baseUrl = server.url("/").toString().trimEnd('/')
        val events = streamClient
            .observeTurnEvents(serverUrl = baseUrl, targetSessionId = "ses_target")
            .take(3)
            .toList()

        assertEquals(
            listOf(
                TurnEvent.StreamDisconnected,
                TurnEvent.StreamConnected,
                TurnEvent.Completed,
            ),
            events,
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `emits StreamConnected once per socket strictly on ready frame and honors replayReset`() = runBlocking {
        val firstOpened = CountDownLatch(1)
        val releaseReady = CountDownLatch(1)

        // Socket 1: holds ready frame until subscriber checks TCP-open silence, sends duplicate ready + event, then closes
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        firstOpened.countDown()
                        Thread {
                            if (releaseReady.await(10, TimeUnit.SECONDS)) {
                                webSocket.send("""{"type":"ready","scope":"global"}""")
                                webSocket.send("""{"type":"ready","scope":"global"}""")
                                webSocket.send(
                                    """{"type":"event","eventId":"evt-99","payload":{"id":"evt-99","type":"session.text.delta","data":{"sessionID":"ses_other","delta":"x"}}}""",
                                )
                                webSocket.close(1011, "restart1")
                            }
                        }.start()
                    }
                },
            ),
        )
        // Socket 2: receives ?lastEventId=evt-99, returns replayReset=true, then closes without new events
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ready","scope":"global","replayReset":true}""")
                        webSocket.close(1011, "restart2")
                    }
                },
            ),
        )
        // Socket 3: must omit ?lastEventId because replayReset cleared it
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ready","scope":"global"}""")
                        webSocket.send(
                            """{"type":"event","eventId":"evt-100","payload":{"id":"evt-100","type":"session.execution.succeeded","data":{"sessionID":"ses_target"}}}""",
                        )
                    }
                },
            ),
        )

        val streamClient = EventStreamClient(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_ready_test" }),
            initialReconnectDelayMs = 10L,
            maxReconnectDelayMs = 30L,
        )
        val baseUrl = server.url("/").toString().trimEnd('/')

        val seenEvents = java.util.concurrent.CopyOnWriteArrayList<TurnEvent>()
        val allSixCollected = async(Dispatchers.IO) {
            streamClient.observeTurnEvents(serverUrl = baseUrl, targetSessionId = "ses_target")
                .take(6)
                .collect { event -> seenEvents += event }
        }
        try {
            assertTrue(firstOpened.await(10, TimeUnit.SECONDS))
            assertTrue("Must not emit StreamConnected on TCP open before ready frame", seenEvents.isEmpty())
            releaseReady.countDown()

            withTimeout(10_000L) {
                allSixCollected.await()
            }
            assertEquals(
                listOf(
                    TurnEvent.StreamConnected,
                    TurnEvent.StreamDisconnected,
                    TurnEvent.StreamConnected,
                    TurnEvent.StreamDisconnected,
                    TurnEvent.StreamConnected,
                    TurnEvent.Completed,
                ),
                seenEvents.toList(),
            )

            assertEquals("/api/global/event/ws", server.takeRequest().path)
            assertEquals("/api/global/event/ws?lastEventId=evt-99", server.takeRequest().path)
            assertEquals("/api/global/event/ws", server.takeRequest().path)
        } finally {
            releaseReady.countDown()
            allSixCollected.cancel()
        }
    }
}
