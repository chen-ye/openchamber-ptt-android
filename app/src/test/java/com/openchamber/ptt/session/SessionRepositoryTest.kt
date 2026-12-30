package com.openchamber.ptt.session

import com.openchamber.ptt.network.OpenChamberHttp
import com.openchamber.ptt.storage.PinnedSession
import com.openchamber.ptt.storage.ServerProfile
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SessionRepositoryTest {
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
    fun `listSessions sends Bearer token and directory headers and parses sessions payload`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        {
                          "id": "ses_123",
                          "title": "PTT Android Feature",
                          "location": {
                            "directory": "/workspace/openchamber-ptt-android"
                          }
                        },
                        {
                          "id": "ses_456",
                          "title": null,
                          "location": {
                            "directory": "/workspace/work space"
                          }
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val client = OpenChamberHttp.createClient(
            tokenProvider = { "oc_client_test_token_999" },
        )
        val repository = SessionRepository(httpClient = client)

        val baseUrl = server.url("/").toString().trimEnd('/')
        val requestedDirectory = "/workspace/my repo"
        val sessions = repository.listSessions(
            serverUrl = baseUrl,
            directory = requestedDirectory,
        )

        assertEquals(2, sessions.size)
        assertEquals(
            SessionSummary(
                id = "ses_123",
                title = "PTT Android Feature",
                directory = "/workspace/openchamber-ptt-android",
            ),
            sessions[0],
        )
        assertEquals(
            SessionSummary(
                id = "ses_456",
                title = "ses_456",
                directory = "/workspace/work space",
            ),
            sessions[1],
        )

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/api/session?limit=500", recorded.path)
        assertEquals("Bearer oc_client_test_token_999", recorded.getHeader("Authorization"))
        assertEquals(
            "%2Fworkspace%2Fmy%20repo",
            recorded.getHeader("x-opencode-directory"),
        )
        assertEquals("uri", recorded.getHeader("x-opencode-directory-encoding"))
    }

    @Test
    fun `listSessions omits directory headers when directory is not provided`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"data":[]}"""),
        )

        val client = OpenChamberHttp.createClient(
            tokenProvider = { "oc_client_abc" },
        )
        val repository = SessionRepository(httpClient = client)

        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl, directory = null)

        assertEquals(emptyList<SessionSummary>(), sessions)

        val recorded = server.takeRequest()
        assertEquals("Bearer oc_client_abc", recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("x-opencode-directory"))
        assertNull(recorded.getHeader("x-opencode-directory-encoding"))
    }

    @Test
    fun `listAllServerSessions omits directory headers even when httpClient has directoryForUrlProvider`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"data":[{"id":"ses_1","title":"Global","location":{"directory":"/repo/one"}}]}"""),
        )

        val directoryScopedHttpClient = OpenChamberHttp.createClient(
            tokenForUrlProvider = { "tok_shared" },
            directoryForUrlProvider = { "/nodes/abcdef012345/repo/pinned" },
        )

        val baseUrl = server.url("/").toString().trimEnd('/')
        directoryScopedHttpClient.newCall(Request.Builder().url("$baseUrl/api/health").get().build()).execute().close()

        val repository = SessionRepository(httpClient = directoryScopedHttpClient)
        val results = repository.listAllServerSessions(
            listOf(
                ServerProfile(
                    id = "srv_1",
                    label = "Server 1",
                    serverUrl = baseUrl,
                    token = "tok_shared",
                    lastPinnedSession = PinnedSession("ses_1", "/nodes/abcdef012345/repo/pinned", "Pinned"),
                ),
            ),
        )

        assertEquals(1, results.size)
        assertEquals(listOf("ses_1"), results[0].sessions.map { it.id })
        assertEquals(listOf("ses_1"), results[0].roots.map { it.root.id })

        val normalReq = server.takeRequest()
        assertEquals("/api/health", normalReq.path)
        assertEquals("Bearer tok_shared", normalReq.getHeader("Authorization"))
        assertNull(normalReq.getHeader("x-opencode-directory"))
        assertNull(normalReq.getHeader("x-opencode-directory-encoding"))

        val sessionReq = server.takeRequest()
        assertEquals("/api/session?limit=500", sessionReq.path)
        assertEquals("Bearer tok_shared", sessionReq.getHeader("Authorization"))
        assertNull(sessionReq.getHeader("x-opencode-directory"))
        assertNull(sessionReq.getHeader("x-opencode-directory-encoding"))
    }

    @Test
    fun `listAllServerSessions parses Hub nodes metadata and strips node prefix for display while preserving raw directory`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "nodes": [
                        { "id": "abcdef012345", "name": "dev-box", "reach": "connected" },
                        { "id": "deadbeef1234", "name": "lab-rig", "reach": "unreachable" }
                      ],
                      "data": [
                        {
                          "id": "ses_local",
                          "title": "Local Session",
                          "location": { "directory": "/home/cye/app" },
                          "time": { "updated": 300 }
                        },
                        {
                          "id": "ses_remote_ok",
                          "title": "Remote Dev",
                          "location": { "directory": "/nodes/abcdef012345/home/dev/repo" },
                          "time": { "updated": 200 }
                        },
                        {
                          "id": "ses_remote_down",
                          "title": "Lab Offline",
                          "location": { "directory": "/nodes/deadbeef1234/srv/lab" },
                          "time": { "updated": 100 }
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val baseUrl = server.url("/").toString().trimEnd('/')
        val repository = SessionRepository(httpClient = OpenChamberHttp.createClient(tokenProvider = { "tok" }))
        val results = repository.listAllServerSessions(
            listOf(ServerProfile(id = "hub", label = "Hub", serverUrl = baseUrl, token = "tok")),
        )

        assertEquals(2, results[0].nodes.size)
        val byId = results[0].sessions.associateBy { it.id }

        val local = byId.getValue("ses_local")
        assertNull(local.nodeId)
        assertNull(local.machineName)
        assertNull(local.machineReach)
        assertEquals("/home/cye/app", local.displayDirectory)

        val remoteOk = byId.getValue("ses_remote_ok")
        assertEquals("abcdef012345", remoteOk.nodeId)
        assertEquals("dev-box", remoteOk.machineName)
        assertEquals("connected", remoteOk.machineReach)
        assertEquals("/nodes/abcdef012345/home/dev/repo", remoteOk.directory)
        assertEquals("/home/dev/repo", remoteOk.displayDirectory)

        val remoteDown = byId.getValue("ses_remote_down")
        assertEquals("deadbeef1234", remoteDown.nodeId)
        assertEquals("lab-rig", remoteDown.machineName)
        assertEquals("unreachable", remoteDown.machineReach)
        assertEquals("/nodes/deadbeef1234/srv/lab", remoteDown.directory)
        assertEquals("/srv/lab", remoteDown.displayDirectory)
        assertTrue(results[0].nodes[1].isReachIssue)
        assertFalse(results[0].nodes[0].isReachIssue)
    }

    @Test
    fun `listAllServerSessions loads healthy server even when sibling returns 401`() = runTest {
        val serverB = MockWebServer()
        serverB.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"data":[{"id":"ses_a1","title":"Alpha","location":{"directory":"/a"}}]}"""),
            )
            serverB.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))

            val urlA = server.url("/").toString().trimEnd('/')
            val urlB = serverB.url("/").toString().trimEnd('/')
            val profileA = ServerProfile(id = "a", label = "Server A", serverUrl = urlA, token = "tok_a")
            val profileB = ServerProfile(id = "b", label = "Server B", serverUrl = urlB, token = "tok_b")

            val client = OpenChamberHttp.createClient(
                tokenForUrlProvider = { url ->
                    when (url.port) {
                        server.port -> "tok_a"
                        serverB.port -> "tok_b"
                        else -> null
                    }
                },
            )
            val repository = SessionRepository(httpClient = client)

            val results = repository.listAllServerSessions(listOf(profileA, profileB))
            assertEquals(2, results.size)
            assertEquals(1, results[0].sessions.size)
            assertEquals("ses_a1", results[0].sessions[0].id)
            assertFalse(results[0].isUnauthorized)

            assertTrue(results[1].sessions.isEmpty())
            assertTrue(results[1].isUnauthorized)
            assertEquals("Bearer tok_a", server.takeRequest().getHeader("Authorization"))
            assertEquals("Bearer tok_b", serverB.takeRequest().getHeader("Authorization"))
        } finally {
            serverB.shutdown()
        }
    }

    @Test
    fun `listSessions retains archived sessions flagged isArchived without marking them unread`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        {
                          "id": "ses_active",
                          "title": "Active Session",
                          "location": { "directory": "/repo/active" },
                          "time": { "created": 100, "updated": 200, "idle": 200 }
                        },
                        {
                          "id": "ses_archived",
                          "title": "Old Archived Session",
                          "location": { "directory": "/repo/old" },
                          "outcome": "failed",
                          "time": { "created": 100, "updated": 200, "idle": 200, "archived": 300 },
                          "metadata": { "openchamber": { "markedUnread": { "at": 250 } } }
                        },
                        {
                          "id": "ses_zero",
                          "title": "Zero Timestamp",
                          "location": { "directory": "/repo/zero" },
                          "time": { "created": 100, "updated": 200, "archived": 0 }
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)
        val byId = sessions.associateBy { it.id }

        assertEquals(3, sessions.size)
        assertFalse(byId.getValue("ses_active").isArchived)
        assertTrue(byId.getValue("ses_active").isUnread)

        val archived = byId.getValue("ses_archived")
        assertTrue(archived.isArchived)
        assertFalse(archived.isUnread)
        assertFalse(archived.isUnreadWithError)

        assertFalse(byId.getValue("ses_zero").isArchived)
    }

    @Test
    fun `listSessions paginates with cursor next, deduplicates, and handles trailing empty page`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_1", "title": "First", "time": { "updated": 300 } },
                        { "id": "ses_2", "title": "Second", "time": { "updated": 200 } }
                      ],
                      "cursor": { "next": "cur+page/2=" }
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_2", "title": "Second Duplicate", "time": { "updated": 200 } },
                        { "id": "ses_3", "title": "Third", "time": { "updated": 100 } }
                      ],
                      "cursor": { "next": "cur_page_3" }
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"data":[],"cursor":{}}"""),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)

        assertEquals(listOf("ses_1", "ses_2", "ses_3"), sessions.map { it.id })
        assertEquals("Second", sessions[1].title)

        assertEquals("/api/session?limit=500", server.takeRequest().path)
        assertEquals("/api/session?limit=500&cursor=cur%2Bpage%2F2%3D", server.takeRequest().path)
        assertEquals("/api/session?limit=500&cursor=cur_page_3", server.takeRequest().path)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `listSessions continues pagination when page 1 contains only archived sessions`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_arch_1", "title": "Archived 1", "time": { "updated": 500, "archived": 600 } },
                        { "id": "ses_arch_2", "title": "Archived 2", "time": { "updated": 400, "archived": 600 } }
                      ],
                      "cursor": { "next": "page_2" }
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_live_1", "title": "Live 1", "time": { "updated": 300 } }
                      ],
                      "cursor": { "next": null }
                    }
                    """.trimIndent(),
                ),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)
        val byId = sessions.associateBy { it.id }

        assertEquals(listOf("ses_arch_1", "ses_arch_2", "ses_live_1"), sessions.map { it.id })
        assertTrue(byId.getValue("ses_arch_1").isArchived)
        assertTrue(byId.getValue("ses_arch_2").isArchived)
        assertFalse(byId.getValue("ses_live_1").isArchived)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `listSessions breaks cleanly on cursor loop and returns collected sessions`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_1", "title": "One", "time": { "updated": 200 } }
                      ],
                      "cursor": { "next": "loop_cur" }
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_2", "title": "Two", "time": { "updated": 300 } }
                      ],
                      "cursor": { "next": "loop_cur" }
                    }
                    """.trimIndent(),
                ),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)

        assertEquals(listOf("ses_2", "ses_1"), sessions.map { it.id })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `listSessions parses float scientific timestamps, zero sentinels, metadata marks, errors, and subagents`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        {
                          "id": "ses_float_unread",
                          "title": "Float & Scientific Unread",
                          "time": {
                            "created": 1700000000000.0,
                            "updated": 1.7000000005e12,
                            "busy": 1700000000100.25,
                            "idle": 1700000000500.75,
                            "viewed": 0,
                            "archived": 0.0
                          },
                          "metadata": "non-object-metadata"
                        },
                        {
                          "id": "ses_failed_unseen",
                          "title": "Failed Unseen",
                          "outcome": "failed",
                          "time": {
                            "updated": 1700000000400,
                            "idle": 1700000000400,
                            "viewed": 1700000000300
                          },
                          "metadata": ["unexpected", "array"]
                        },
                        {
                          "id": "ses_marked_unread",
                          "title": "Marked Unread",
                          "outcome": "failed",
                          "time": {
                            "updated": 1700000000300,
                            "idle": 1700000000200,
                            "viewed": 1700000000250
                          },
                          "metadata": {
                            "openchamber": {
                              "markedUnread": { "at": 1.7000000003e12 }
                            }
                          }
                        },
                        {
                          "id": "ses_marked_null_seen",
                          "title": "Seen With Null Mark",
                          "time": {
                            "updated": 1700000000200,
                            "idle": 0,
                            "viewed": 1700000000200
                          },
                          "metadata": {
                            "openchamber": {
                              "markedUnread": null
                            }
                          }
                        },
                        {
                          "id": "ses_subagent",
                          "title": "Subagent Child",
                          "parentID": " ses_float_unread ",
                          "outcome": "failed",
                          "time": {
                            "updated": 1700000000100,
                            "idle": 1700000000100,
                            "viewed": 0
                          },
                          "metadata": {
                            "openchamber": {
                              "markedUnread": { "at": 1700000000100 }
                            }
                          }
                        },
                        {
                          "id": "ses_subagent_blank_parent",
                          "title": "Blank Parent",
                          "parentID": "   ",
                          "time": {
                            "updated": 1700000000050,
                            "idle": 1700000000050
                          },
                          "metadata": true
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)

        val byId = sessions.associateBy { it.id }
        assertEquals(6, sessions.size)

        val floatUnread = byId.getValue("ses_float_unread")
        assertEquals(1700000000500L, floatUnread.updatedAtMs)
        assertNull(floatUnread.parentId)
        assertTrue(floatUnread.isUnread)
        assertFalse(floatUnread.isUnreadWithError)

        val failedUnseen = byId.getValue("ses_failed_unseen")
        assertTrue(failedUnseen.isUnread)
        assertTrue(failedUnseen.isUnreadWithError)

        val markedUnread = byId.getValue("ses_marked_unread")
        assertTrue(markedUnread.isUnread)
        assertFalse(markedUnread.isUnreadWithError)

        val markedNullSeen = byId.getValue("ses_marked_null_seen")
        assertFalse(markedNullSeen.isUnread)
        assertFalse(markedNullSeen.isUnreadWithError)

        val subagent = byId.getValue("ses_subagent")
        assertEquals("ses_float_unread", subagent.parentId)
        assertFalse(subagent.isUnread)
        assertFalse(subagent.isUnreadWithError)

        val blankParent = byId.getValue("ses_subagent_blank_parent")
        assertNull(blankParent.parentId)
        assertTrue(blankParent.isUnread)
    }

    @Test
    fun `listSessions sorts descending by updatedAtMs and preserves relative order on 0L`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_zero_first", "title": "Zero A" },
                        { "id": "ses_older", "title": "Older", "time": { "updated": 100 } },
                        { "id": "ses_zero_second", "title": "Zero B", "time": { "updated": 0 } },
                        { "id": "ses_newest", "title": "Newest", "time": { "updated": 500 } },
                        { "id": "ses_middle", "title": "Middle", "time": { "updated": 300 } },
                        { "id": "ses_zero_third", "title": "Zero C", "time": {} }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)

        assertEquals(
            listOf(
                "ses_newest",
                "ses_middle",
                "ses_older",
                "ses_zero_first",
                "ses_zero_second",
                "ses_zero_third",
            ),
            sessions.map { it.id },
        )
    }

    @Test
    fun `listSessions stops when new cursor returns only duplicate raw ids`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_1", "title": "First", "time": { "updated": 200 } }
                      ],
                      "cursor": { "next": "page_2" }
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_1", "title": "Duplicate", "time": { "updated": 200 } }
                      ],
                      "cursor": { "next": "page_3" }
                    }
                    """.trimIndent(),
                ),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)

        assertEquals(listOf("ses_1"), sessions.map { it.id })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `listSessions caps pagination at MAX_PAGES`() = runTest {
        for (page in 1..22) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """
                        {
                          "data": [
                            { "id": "ses_$page", "title": "Page $page", "time": { "updated": ${1000 - page} } }
                          ],
                          "cursor": { "next": "cur_$page" }
                        }
                        """.trimIndent(),
                    ),
            )
        }

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)

        assertEquals(20, sessions.size)
        assertEquals(20, server.requestCount)
    }

    @Test
    fun `listSessions throws SessionApiException instead of hanging on mid-body IOException`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"data":[{"id":"ses_partial","title":"Truncated"""")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        var caught: SessionApiException? = null
        try {
            repository.listSessions(serverUrl = baseUrl)
        } catch (e: SessionApiException) {
            caught = e
        }
        assertTrue(caught != null)
    }

    @Test
    fun `listSessions marks unarchived descendants of archived parent or ancestor across pages as archived`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_live_root", "title": "Live Root", "time": { "updated": 500 } },
                        { "id": "ses_child_of_archived", "parentID": "ses_arch_root", "title": "Stray Child", "time": { "updated": 450 } },
                        { "id": "ses_grandchild_of_archived", "parentID": "ses_child_of_archived", "title": "Stray Grandchild", "time": { "updated": 440 } },
                        { "id": "ses_genuine_orphan", "parentID": "ses_missing_unknown", "title": "Genuine Orphan", "time": { "updated": 300 } }
                      ],
                      "cursor": { "next": "page_2" }
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_arch_root", "title": "Archived Root", "time": { "updated": 400, "archived": 600 } }
                      ],
                      "cursor": { "next": null }
                    }
                    """.trimIndent(),
                ),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)
        val byId = sessions.associateBy { it.id }

        assertEquals(5, sessions.size)
        assertFalse(byId.getValue("ses_live_root").isArchived)
        assertFalse(byId.getValue("ses_genuine_orphan").isArchived)
        assertTrue(byId.getValue("ses_arch_root").isArchived)
        assertTrue(byId.getValue("ses_child_of_archived").isArchived)
        assertTrue(byId.getValue("ses_grandchild_of_archived").isArchived)
    }

    @Test
    fun `listSessions parses metadata openchamber lineage and excludes nested and run-linked workers from unread`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        {
                          "id": "ses_lead",
                          "title": "Lead Session",
                          "location": { "directory": "/repo/app" },
                          "time": { "updated": 900, "idle": 900 }
                        },
                        {
                          "id": "ses_squad",
                          "title": "Squad Worker",
                          "location": { "directory": "/repo/app" },
                          "outcome": "failed",
                          "time": { "updated": 850, "idle": 850 },
                          "metadata": {
                            "openchamber": {
                              "kind": "workflow-agent",
                              "parentID": "ses_lead",
                              "poolId": "pool_live",
                              "markedUnread": { "at": 860 }
                            }
                          }
                        },
                        {
                          "id": "ses_workflow",
                          "title": "Workflow Agent",
                          "location": { "directory": "/repo/app" },
                          "time": { "updated": 800, "idle": 800 },
                          "metadata": {
                            "openchamber": {
                              "kind": "workflow-agent",
                              "parentID": "ses_lead"
                            }
                          }
                        },
                        {
                          "id": "ses_ownwork",
                          "title": "OwnWork Child",
                          "location": { "directory": "/repo/app" },
                          "time": { "updated": 750, "idle": 750 },
                          "metadata": {
                            "openchamber": {
                              "kind": "operator-child",
                              "parentID": "ses_lead"
                            }
                          }
                        },
                        {
                          "id": "ses_remote_ownwork",
                          "title": "Remote OwnWork Child",
                          "location": { "directory": "/repo/app" },
                          "time": { "updated": 740, "idle": 740 },
                          "metadata": {
                            "openchamber": {
                              "kind": "operator-child",
                              "remoteOwner": {
                                "hub": "hub_1",
                                "hubLabel": "Main Hub",
                                "sessionId": "ses_lead"
                              }
                            }
                          }
                        },
                        {
                          "id": "ses_run_worker",
                          "title": "Sessionless Run Worker",
                          "location": { "directory": "/repo/app" },
                          "time": { "updated": 700, "idle": 700 },
                          "metadata": {
                            "openchamber": {
                              "kind": "workflow-agent",
                              "parentKind": "run",
                              "parentID": "pool_nightly",
                              "poolId": "pool_nightly"
                            }
                          }
                        },
                        {
                          "id": "ses_native_sub",
                          "parentID": "ses_lead",
                          "title": "Native Subagent",
                          "location": { "directory": "/repo/app" },
                          "time": { "updated": 650, "idle": 650 }
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"sessionId":"ses_lead","pools":[{"poolId":"pool_live","state":"running"}]}"""),
        )

        val repository = SessionRepository(
            httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
        )
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(serverUrl = baseUrl)
        val byId = sessions.associateBy { it.id }

        val lead = byId.getValue("ses_lead")
        assertEquals(SessionKind.STANDARD, lead.kind)
        assertNull(lead.parentId)
        assertTrue(lead.isUnread)

        val squad = byId.getValue("ses_squad")
        assertEquals(SessionKind.SQUAD_WORKER, squad.kind)
        assertEquals("ses_lead", squad.parentId)
        assertEquals("pool_live", squad.poolId)
        assertFalse(squad.isSessionlessRun)
        assertFalse(squad.isCompletedSquad)
        assertFalse(squad.isUnread)
        assertFalse(squad.isUnreadWithError)

        val workflow = byId.getValue("ses_workflow")
        assertEquals(SessionKind.WORKFLOW_AGENT, workflow.kind)
        assertEquals("ses_lead", workflow.parentId)
        assertNull(workflow.poolId)
        assertFalse(workflow.isUnread)

        val ownWork = byId.getValue("ses_ownwork")
        assertEquals(SessionKind.OWN_WORK, ownWork.kind)
        assertEquals("ses_lead", ownWork.parentId)
        assertFalse(ownWork.isUnread)

        val remoteOwnWork = byId.getValue("ses_remote_ownwork")
        assertEquals(SessionKind.OWN_WORK, remoteOwnWork.kind)
        assertEquals("ses_lead", remoteOwnWork.parentId)
        assertFalse(remoteOwnWork.isUnread)

        val runWorker = byId.getValue("ses_run_worker")
        assertEquals(SessionKind.SQUAD_WORKER, runWorker.kind)
        assertNull(runWorker.parentId)
        assertEquals("pool_nightly", runWorker.poolId)
        assertTrue(runWorker.isSessionlessRun)
        assertFalse(runWorker.isUnread)

        val nativeSub = byId.getValue("ses_native_sub")
        assertEquals(SessionKind.SUBAGENT, nativeSub.kind)
        assertEquals("ses_lead", nativeSub.parentId)
        assertFalse(nativeSub.isUnread)

        // Only 1 lead.overview call for ses_lead (sessionless run worker is not queried)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `listSessions queries lead overview with omitDirectoryHeaders and marks completed squads and descendants`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "data": [
                        { "id": "ses_lead_1", "title": "Lead 1", "time": { "updated": 900 } },
                        {
                          "id": "ses_w_running",
                          "title": "Running Worker",
                          "time": { "updated": 890 },
                          "metadata": { "openchamber": { "kind": "workflow-agent", "parentID": "ses_lead_1", "poolId": "pool_running" } }
                        },
                        {
                          "id": "ses_w_paused",
                          "title": "Paused Worker",
                          "time": { "updated": 885 },
                          "metadata": { "openchamber": { "kind": "workflow-agent", "parentID": "ses_lead_1", "poolId": "pool_paused" } }
                        },
                        {
                          "id": "ses_w_done",
                          "title": "Done Worker",
                          "time": { "updated": 880 },
                          "metadata": { "openchamber": { "kind": "workflow-agent", "parentID": "ses_lead_1", "poolId": "pool_done" } }
                        },
                        {
                          "id": "ses_w_done_sub",
                          "parentID": "ses_w_done",
                          "title": "Subagent of Done Worker",
                          "time": { "updated": 875 }
                        },
                        {
                          "id": "ses_w_stopped",
                          "title": "Stopped Worker",
                          "time": { "updated": 870 },
                          "metadata": { "openchamber": { "kind": "workflow-agent", "parentID": "ses_lead_1", "poolId": "pool_stopped" } }
                        },
                        {
                          "id": "ses_w_closed_at",
                          "title": "ClosedAt Worker",
                          "time": { "updated": 865 },
                          "metadata": { "openchamber": { "kind": "workflow-agent", "parentID": "ses_lead_1", "poolId": "pool_closed" } }
                        },
                        {
                          "id": "ses_arch_lead",
                          "title": "Archived Lead",
                          "time": { "updated": 500, "archived": 600 }
                        },
                        {
                          "id": "ses_arch_lead_worker",
                          "title": "Worker Under Archived Lead",
                          "time": { "updated": 490 },
                          "metadata": { "openchamber": { "kind": "workflow-agent", "parentID": "ses_arch_lead", "poolId": "pool_arch" } }
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "sessionId": "ses_lead_1",
                      "pools": [
                        { "poolId": "pool_running", "state": "running", "closedAt": null },
                        { "poolId": "pool_paused", "state": "paused", "closedAt": 0 },
                        { "poolId": "pool_done", "state": "done" },
                        { "poolId": "pool_stopped", "state": "stopped" },
                        { "poolId": "pool_closed", "state": "stopping", "closedAt": 1700000000000 }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val client = OpenChamberHttp.createClient(
            tokenForUrlProvider = { "tok_hub" },
            directoryForUrlProvider = { "/nodes/deadbeef0000/home/dev/repo" },
        )
        val repository = SessionRepository(httpClient = client)
        val baseUrl = server.url("/").toString().trimEnd('/')
        val sessions = repository.listSessions(
            serverUrl = baseUrl,
            directory = "/nodes/deadbeef0000/home/dev/repo",
        )
        val byId = sessions.associateBy { it.id }

        assertFalse(byId.getValue("ses_w_running").isCompletedSquad)
        assertFalse(byId.getValue("ses_w_paused").isCompletedSquad)
        assertTrue(byId.getValue("ses_w_done").isCompletedSquad)
        assertTrue(byId.getValue("ses_w_done_sub").isCompletedSquad)
        assertTrue(byId.getValue("ses_w_stopped").isCompletedSquad)
        assertTrue(byId.getValue("ses_w_closed_at").isCompletedSquad)
        assertTrue(byId.getValue("ses_arch_lead_worker").isArchived)

        // Request 1: GET /api/session (explicit directory applied)
        val sessionReq = server.takeRequest()
        assertEquals("GET", sessionReq.method)
        assertEquals("/api/session?limit=500", sessionReq.path)

        // Request 2: POST /api/openchamber/control (MUST omit directory headers; archived lead skipped)
        val controlReq = server.takeRequest()
        assertEquals("POST", controlReq.method)
        assertEquals("/api/openchamber/control", controlReq.path)
        assertEquals("Bearer tok_hub", controlReq.getHeader("Authorization"))
        assertNull(controlReq.getHeader("x-opencode-directory"))
        assertNull(controlReq.getHeader("x-opencode-directory-encoding"))
        val body = controlReq.body.readUtf8()
        assertTrue(body.contains("\"action\":\"lead.overview\""))
        assertTrue(body.contains("\"sessionId\":\"ses_lead_1\""))
        assertTrue(body.contains("\"compact\":true"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `listSessions fails open when lead overview returns 404, 500, or malformed JSON`() = runTest {
        for (errorResponse in listOf(
            MockResponse().setResponseCode(404).setBody("""{"error":"not found"}"""),
            MockResponse().setResponseCode(500).setBody("""{"error":"server error"}"""),
            MockResponse().setResponseCode(200).setBody("not-json"),
        )) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """
                        {
                          "data": [
                            { "id": "ses_lead", "title": "Lead", "time": { "updated": 200 } },
                            {
                              "id": "ses_worker",
                              "title": "Worker",
                              "time": { "updated": 190 },
                              "metadata": { "openchamber": { "kind": "workflow-agent", "parentID": "ses_lead", "poolId": "pool_1" } }
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )
            server.enqueue(errorResponse)

            val repository = SessionRepository(
                httpClient = OpenChamberHttp.createClient(tokenProvider = { "oc_tok" }),
            )
            val baseUrl = server.url("/").toString().trimEnd('/')
            val sessions = repository.listSessions(serverUrl = baseUrl)
            val worker = sessions.first { it.id == "ses_worker" }
            assertEquals("ses_lead", worker.parentId)
            assertFalse(worker.isCompletedSquad)
        }
    }

    @Test
    fun `listAllServerSessions isolates HTTP 401 from lead overview to failing server only`() = runTest {
        val serverB = MockWebServer()
        serverB.start()
        try {
            // Server A: GET /api/session succeeds, POST /api/openchamber/control succeeds
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "data": [
                            { "id": "ses_a_lead", "title": "Lead A", "time": { "updated": 200 } },
                            {
                              "id": "ses_a_worker",
                              "title": "Worker A",
                              "time": { "updated": 190 },
                              "metadata": { "openchamber": { "kind": "workflow-agent", "parentID": "ses_a_lead", "poolId": "pool_a_done" } }
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"sessionId":"ses_a_lead","pools":[{"poolId":"pool_a_done","state":"done"}]}"""),
            )

            // Server B: GET /api/session succeeds, POST /api/openchamber/control returns 401
            serverB.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "data": [
                            { "id": "ses_b_lead", "title": "Lead B", "time": { "updated": 200 } },
                            {
                              "id": "ses_b_worker",
                              "title": "Worker B",
                              "time": { "updated": 190 },
                              "metadata": { "openchamber": { "kind": "workflow-agent", "parentID": "ses_b_lead", "poolId": "pool_b" } }
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )
            serverB.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))

            val urlA = server.url("/").toString().trimEnd('/')
            val urlB = serverB.url("/").toString().trimEnd('/')
            val profileA = ServerProfile(id = "a", label = "Server A", serverUrl = urlA, token = "tok_a")
            val profileB = ServerProfile(id = "b", label = "Server B", serverUrl = urlB, token = "tok_b")

            val client = OpenChamberHttp.createClient(
                tokenForUrlProvider = { url ->
                    when (url.port) {
                        server.port -> "tok_a"
                        serverB.port -> "tok_b"
                        else -> null
                    }
                },
            )
            val repository = SessionRepository(httpClient = client)
            val results = repository.listAllServerSessions(listOf(profileA, profileB))

            assertEquals(2, results.size)
            assertFalse(results[0].isUnauthorized)
            assertEquals(2, results[0].sessions.size)
            assertTrue(results[0].sessions.first { it.id == "ses_a_worker" }.isCompletedSquad)

            assertTrue(results[1].isUnauthorized)
            assertTrue(results[1].sessions.isEmpty())
            assertEquals("Session expired — sign in again", results[1].error)
        } finally {
            serverB.shutdown()
        }
    }
}
