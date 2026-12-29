package com.openchamber.ptt.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OpenChamberHttpTest {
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
    fun `websocket handshake includes Bearer and canonical Origin and omits implicit directory headers`() {
        val openLatch = CountDownLatch(1)
        val clientClosedLatch = CountDownLatch(1)
        val serverClosedLatch = CountDownLatch(1)
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        serverClosedLatch.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        serverClosedLatch.countDown()
                    }
                },
            ),
        )

        val baseClient = OkHttpClient.Builder().build()
        val client = OpenChamberHttp.createClient(
            tokenProvider = { "oc_client_ws_token" },
            directoryProvider = { "/nodes/abcdef012345/home/user/repo" },
            baseClient = baseClient,
        )

        val wsUrl = server.url("/api/dictation/ws").toString().replaceFirst("http://", "ws://")
        val requestWithSpoofedOrigin = OpenChamberHttp.buildWebSocketRequest(wsUrl)
            .newBuilder()
            .header("Origin", "https://evil.example")
            .build()

        val ws = client.newWebSocket(
            requestWithSpoofedOrigin,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    openLatch.countDown()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    clientClosedLatch.countDown()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    clientClosedLatch.countDown()
                }
            },
        )

        try {
            assertTrue("WebSocket did not open in time", openLatch.await(5, TimeUnit.SECONDS))

            val recorded = server.takeRequest()
            assertEquals("Bearer oc_client_ws_token", recorded.getHeader("Authorization"))
            assertNull(recorded.getHeader("x-opencode-directory"))
            assertNull(recorded.getHeader("x-opencode-directory-encoding"))
            assertEquals("http://${server.hostName}:${server.port}", recorded.getHeader("Origin"))

            ws.close(1000, "done")
            assertTrue("Client WebSocket did not close in time", clientClosedLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Server WebSocket did not close in time", serverClosedLatch.await(5, TimeUnit.SECONDS))
        } finally {
            ws.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `explicit buildWebSocketRequest directory attaches directory headers`() {
        val req = OpenChamberHttp.buildWebSocketRequest(
            url = "ws://example.com:8080/api/custom/ws",
            directory = "/workspace/openchamber",
        )
        assertEquals("%2Fworkspace%2Fopenchamber", req.header(OpenChamberHttp.HEADER_DIRECTORY))
        assertEquals("uri", req.header(OpenChamberHttp.HEADER_DIRECTORY_ENCODING))
        assertEquals("http://example.com:8080", req.header(OpenChamberHttp.HEADER_ORIGIN))
    }

    @Test
    fun `implicit directory header injection applies only to session-scoped paths`() {
        val hostPaths = listOf(
            "/api/session",
            "/api/session?limit=500",
            "/api/guests/gemini-tts-bridge/service/request",
            "/api/guests/gemini-decisions-bridge/service/request",
            "/api/tts/speak",
            "/api/dictation/tts/speak",
            "/api/small-model/generate",
            "/api/health",
        )
        for (path in hostPaths) {
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))

        val client = OpenChamberHttp.createClient(
            tokenForUrlProvider = { "tok_hub" },
            directoryForUrlProvider = { "/nodes/abcdef012345/home/user/repo" },
        )

        for (path in hostPaths) {
            client.newCall(Request.Builder().url(server.url(path)).get().build()).execute().close()
            val req = server.takeRequest()
            assertEquals("Bearer tok_hub", req.getHeader("Authorization"))
            assertNull("Expected no directory header on $path", req.getHeader("x-opencode-directory"))
            assertNull("Expected no directory encoding header on $path", req.getHeader("x-opencode-directory-encoding"))
        }

        // Session-scoped paths DO receive implicit directory injection
        for (path in listOf("/api/session/ses_123", "/api/session/ses_123/message?limit=50")) {
            client.newCall(Request.Builder().url(server.url(path)).get().build()).execute().close()
            val req = server.takeRequest()
            assertEquals(
                "%2Fnodes%2Fabcdef012345%2Fhome%2Fuser%2Frepo",
                req.getHeader("x-opencode-directory"),
            )
            assertEquals("uri", req.getHeader("x-opencode-directory-encoding"))
        }
    }

    @Test
    fun `tokenForUrlProvider routes distinct bearer tokens per server origin`() {
        val serverB = MockWebServer()
        serverB.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("okA"))
            serverB.enqueue(MockResponse().setResponseCode(200).setBody("okB"))

            val urlA = server.url("/api/session").toString()
            val urlB = serverB.url("/api/session").toString()
            val client = OpenChamberHttp.createClient(
                tokenForUrlProvider = { url ->
                    when (url.port) {
                        server.port -> "token_A"
                        serverB.port -> "token_B"
                        else -> null
                    }
                },
            )

            client.newCall(Request.Builder().url(urlA).get().build()).execute().close()
            client.newCall(Request.Builder().url(urlB).get().build()).execute().close()

            assertEquals("Bearer token_A", server.takeRequest().getHeader("Authorization"))
            assertEquals("Bearer token_B", serverB.takeRequest().getHeader("Authorization"))
        } finally {
            serverB.shutdown()
        }
    }

    @Test
    fun `tokenForUrlProvider and directoryForUrlProvider do not fall back to global active providers on unknown URL`() {
        val serverB = MockWebServer()
        serverB.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("okA"))
            serverB.enqueue(MockResponse().setResponseCode(200).setBody("okB"))

            val urlA = server.url("/api/session/ses_a/message").toString()
            val urlB = serverB.url("/api/session/ses_b/message").toString()
            val client = OpenChamberHttp.createClient(
                tokenProvider = { "active_token_should_not_leak" },
                directoryProvider = { "/active/dir/should_not_leak" },
                tokenForUrlProvider = { url -> if (url.port == server.port) "token_A" else null },
                directoryForUrlProvider = { url -> if (url.port == server.port) "/repo/a" else null },
            )

            client.newCall(Request.Builder().url(urlA).get().build()).execute().close()
            client.newCall(Request.Builder().url(urlB).get().build()).execute().close()

            val reqA = server.takeRequest()
            assertEquals("Bearer token_A", reqA.getHeader("Authorization"))
            assertEquals("%2Frepo%2Fa", reqA.getHeader("x-opencode-directory"))

            val reqB = serverB.takeRequest()
            assertNull(reqB.getHeader("Authorization"))
            assertNull(reqB.getHeader("x-opencode-directory"))
        } finally {
            serverB.shutdown()
        }
    }

    @Test
    fun `omitDirectoryHeaders prevents directoryForUrlProvider and directoryProvider injection`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))

        val client = OpenChamberHttp.createClient(
            tokenProvider = { "tok_global" },
            directoryProvider = { "/repo/default" },
            directoryForUrlProvider = { "/repo/scoped" },
        )

        val request = OpenChamberHttp.omitDirectoryHeaders(
            Request.Builder().url(server.url("/api/session/ses_123/message")).get(),
        ).build()
        client.newCall(request).execute().close()

        val recorded = server.takeRequest()
        assertEquals("Bearer tok_global", recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("x-opencode-directory"))
        assertNull(recorded.getHeader("x-opencode-directory-encoding"))
    }
}
