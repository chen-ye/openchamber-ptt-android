package com.openchamber.ptt.session

import com.openchamber.ptt.network.OpenChamberHttp
import com.openchamber.ptt.storage.ServerProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

internal class SessionApiException(
    val statusCode: Int?,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal enum class SessionKind {
    STANDARD,
    SUBAGENT,
    OWN_WORK,
    WORKFLOW_AGENT,
    SQUAD_WORKER,
}

internal data class HubNodeSummary(
    val id: String,
    val name: String,
    val reach: String? = null,
) {
    val isReachIssue: Boolean
        get() = reach != null && reach.lowercase() in REACH_ISSUE_VALUES

    companion object {
        private val REACH_ISSUE_VALUES = setOf("unreachable", "refused", "needs_update")
    }
}

internal data class SessionSummary(
    val id: String,
    val title: String,
    val directory: String,
    val parentId: String? = null,
    val updatedAtMs: Long = 0L,
    val isUnread: Boolean = false,
    val isUnreadWithError: Boolean = false,
    val nodeId: String? = null,
    val machineName: String? = null,
    val machineReach: String? = null,
    val displayDirectory: String = directory,
    val kind: SessionKind = SessionKind.STANDARD,
    val poolId: String? = null,
    val isSessionlessRun: Boolean = false,
    val isArchived: Boolean = false,
    val isCompletedSquad: Boolean = false,
)

internal data class ServerSessionsResult(
    val server: ServerProfile,
    val sessions: List<SessionSummary> = emptyList(),
    val roots: List<SessionRootNode> = buildSessionTree(sessions),
    val error: String? = null,
    val isUnauthorized: Boolean = false,
    val nodes: List<HubNodeSummary> = emptyList(),
)

@Serializable
internal data class HubNodeDto(
    val id: String,
    val name: String? = null,
    val reach: String? = null,
)

@Serializable
internal data class SessionLocationDto(
    val directory: String? = null,
)

@Serializable
internal data class SessionTimeDto(
    val created: JsonElement? = null,
    val updated: JsonElement? = null,
    val busy: JsonElement? = null,
    val idle: JsonElement? = null,
    val viewed: JsonElement? = null,
    val archived: JsonElement? = null,
)

@Serializable
internal data class SessionDto(
    val id: String,
    val title: String? = null,
    val directory: String? = null,
    val location: SessionLocationDto? = null,
    val time: SessionTimeDto? = null,
    @SerialName("parentID") val parentID: String? = null,
    val outcome: String? = null,
    val metadata: JsonElement? = null,
)

@Serializable
internal data class SessionCursorDto(
    val next: String? = null,
    val previous: String? = null,
)

@Serializable
internal data class SessionsEnvelopeDto(
    val data: List<SessionDto> = emptyList(),
    val cursor: SessionCursorDto? = null,
    val nodes: List<HubNodeDto> = emptyList(),
)

@Serializable
private data class LeadOverviewInputDto(
    val sessionId: String,
    val compact: Boolean,
)

@Serializable
private data class LeadOverviewRequestDto(
    val action: String,
    val input: LeadOverviewInputDto,
)

@Serializable
private data class LeadOverviewPoolDto(
    val poolId: String? = null,
    val state: String? = null,
    val closedAt: JsonElement? = null,
)

@Serializable
private data class LeadOverviewResponseDto(
    val sessionId: String? = null,
    val pools: List<LeadOverviewPoolDto>? = null,
)

internal class SessionRepository(
    private val httpClient: OkHttpClient,
    private val json: Json = DefaultJson,
    leadOverviewTimeoutMs: Long = DEFAULT_LEAD_OVERVIEW_TIMEOUT_MS,
) {
    private val controlHttpClient: OkHttpClient = httpClient.newBuilder()
        .callTimeout(leadOverviewTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(leadOverviewTimeoutMs, TimeUnit.MILLISECONDS)
        .build()

    suspend fun listAllServerSessions(
        servers: List<ServerProfile>,
    ): List<ServerSessionsResult> = coroutineScope {
        servers.map { server ->
            async {
                if (!server.isSignedIn) {
                    ServerSessionsResult(
                        server = server,
                        error = "Sign in required",
                        isUnauthorized = true,
                    )
                } else {
                    try {
                        val fetched = listSessionsWithMetadata(
                            serverUrl = server.serverUrl,
                            directory = null,
                        )
                        ServerSessionsResult(
                            server = server,
                            sessions = fetched.sessions,
                            roots = fetched.roots,
                            nodes = fetched.nodes,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: SessionApiException) {
                        ServerSessionsResult(
                            server = server,
                            error = if (e.statusCode == 401) {
                                "Session expired — sign in again"
                            } else {
                                e.message ?: "Failed to fetch sessions"
                            },
                            isUnauthorized = e.statusCode == 401,
                        )
                    } catch (t: Throwable) {
                        ServerSessionsResult(
                            server = server,
                            error = t.message ?: "Failed to fetch sessions",
                        )
                    }
                }
            }
        }.awaitAll()
    }

    private data class SessionsFetchResult(
        val sessions: List<SessionSummary>,
        val roots: List<SessionRootNode>,
        val nodes: List<HubNodeSummary>,
    )

    suspend fun listSessions(
        serverUrl: String,
        directory: String? = null,
    ): List<SessionSummary> = listSessionsWithMetadata(serverUrl, directory).sessions

    private suspend fun listSessionsWithMetadata(
        serverUrl: String,
        directory: String? = null,
    ): SessionsFetchResult {
        val baseUrl = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        val collected = mutableListOf<SessionSummary>()
        val archivedIds = HashSet<String>()
        val seenCursors = HashSet<String>()
        val seenRawIds = HashSet<String>()
        val nodesById = LinkedHashMap<String, HubNodeSummary>()
        var cursor: String? = null
        var page = 0

        while (page < MAX_PAGES) {
            page++
            val url = buildString {
                append(baseUrl)
                append("/api/session?limit=")
                append(PAGE_LIMIT)
                val cur = cursor
                if (!cur.isNullOrBlank()) {
                    append("&cursor=")
                    append(OpenChamberHttp.encodeUriComponent(cur))
                }
            }
            val requestBuilder = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")

            if (directory.isNullOrBlank()) {
                OpenChamberHttp.omitDirectoryHeaders(requestBuilder)
            } else {
                OpenChamberHttp.applyDirectoryHeaders(requestBuilder, directory)
            }

            val (statusCode, bodyText) = try {
                OpenChamberHttp.executeText(httpClient, requestBuilder.build())
            } catch (e: IOException) {
                throw SessionApiException(null, "Network error fetching sessions: ${e.message}", e)
            }
            if (statusCode !in 200..299) {
                throw SessionApiException(
                    statusCode,
                    "Failed to fetch sessions ($statusCode): ${bodyText.ifBlank { "HTTP $statusCode" }}",
                )
            }

            val pageResult = withContext(Dispatchers.Default) {
                val envelope = try {
                    json.decodeFromString<SessionsEnvelopeDto>(bodyText)
                } catch (e: Exception) {
                    throw SessionApiException(statusCode, "Invalid sessions JSON payload: ${e.message}", e)
                }
                for (nodeDto in envelope.nodes) {
                    val cleanId = nodeDto.id.trim().takeIf { it.isNotEmpty() } ?: continue
                    val cleanName = nodeDto.name?.trim()?.takeIf { it.isNotEmpty() } ?: cleanId
                    val cleanReach = nodeDto.reach?.trim()?.takeIf { it.isNotEmpty() }
                    nodesById[cleanId] = HubNodeSummary(id = cleanId, name = cleanName, reach = cleanReach)
                }
                if (envelope.data.isEmpty()) {
                    null
                } else {
                    var newRawCount = 0
                    val pageSessions = mutableListOf<SessionSummary>()
                    val pageArchived = mutableListOf<String>()
                    for (dto in envelope.data) {
                        if (!seenRawIds.add(dto.id)) {
                            continue
                        }
                        newRawCount++
                        val archivedMs = parseTimestampMs(dto.time?.archived)
                        val isArchived = (archivedMs ?: 0L) > 0L
                        if (isArchived) {
                            pageArchived.add(dto.id)
                        }
                        pageSessions.add(toSessionSummary(dto, isArchived = isArchived, nodesById = nodesById))
                    }
                    Triple(newRawCount, pageSessions to pageArchived, envelope.cursor?.next?.takeIf { it.isNotBlank() })
                }
            } ?: break

            val (newRawCount, lists, nextCursor) = pageResult
            archivedIds.addAll(lists.second)
            collected.addAll(lists.first)

            if (newRawCount == 0) {
                break
            }
            if (nextCursor == null || !seenCursors.add(nextCursor)) {
                break
            }
            cursor = nextCursor
        }

        val (prepared, leadIdsToQuery) = withContext(Dispatchers.Default) {
            val enriched = if (nodesById.isEmpty()) {
                collected
            } else {
                collected.map { summary ->
                    val nid = summary.nodeId ?: return@map summary
                    val node = nodesById[nid] ?: return@map summary
                    if (summary.machineName == node.name && summary.machineReach == node.reach) {
                        summary
                    } else {
                        summary.copy(machineName = node.name, machineReach = node.reach)
                    }
                }
            }
            val byId = enriched.associateBy { it.id }
            val archivedPropagated = if (archivedIds.isEmpty()) {
                enriched
            } else {
                enriched.map { summary ->
                    if (!summary.isArchived && hasMatchingAncestor(summary.parentId, archivedIds, byId)) {
                        summary.copy(
                            isArchived = true,
                            isUnread = false,
                            isUnreadWithError = false,
                        )
                    } else {
                        summary
                    }
                }
            }
            val leadIds = archivedPropagated
                .asSequence()
                .filter { summary ->
                    summary.kind == SessionKind.SQUAD_WORKER &&
                        !summary.isArchived &&
                        !summary.isSessionlessRun &&
                        !summary.poolId.isNullOrBlank() &&
                        !summary.parentId.isNullOrBlank() &&
                        summary.parentId != summary.id
                }
                .mapNotNull { it.parentId }
                .distinct()
                .toList()
            archivedPropagated to leadIds
        }

        val completedPoolsByLead = if (leadIdsToQuery.isEmpty()) {
            emptyMap()
        } else {
            fetchCompletedPoolsByLead(baseUrl = baseUrl, leadSessionIds = leadIdsToQuery)
        }

        return withContext(Dispatchers.Default) {
            val withSquadStatus = if (completedPoolsByLead.isEmpty()) {
                prepared
            } else {
                val directCompletedIds = HashSet<String>()
                val directlyMarked = prepared.map { summary ->
                    val isCompleted = summary.kind == SessionKind.SQUAD_WORKER &&
                        !summary.isSessionlessRun &&
                        !summary.parentId.isNullOrBlank() &&
                        !summary.poolId.isNullOrBlank() &&
                        completedPoolsByLead[summary.parentId]?.contains(summary.poolId) == true
                    if (isCompleted) {
                        directCompletedIds.add(summary.id)
                        summary.copy(
                            isCompletedSquad = true,
                            isUnread = false,
                            isUnreadWithError = false,
                        )
                    } else {
                        summary
                    }
                }
                if (directCompletedIds.isEmpty()) {
                    directlyMarked
                } else {
                    val markedById = directlyMarked.associateBy { it.id }
                    directlyMarked.map { summary ->
                        if (!summary.isCompletedSquad &&
                            hasMatchingAncestor(summary.parentId, directCompletedIds, markedById)
                        ) {
                            summary.copy(
                                isCompletedSquad = true,
                                isUnread = false,
                                isUnreadWithError = false,
                            )
                        } else {
                            summary
                        }
                    }
                }
            }
            val sorted = withSquadStatus.sortedByDescending { it.updatedAtMs }
            val roots = buildSessionTree(sorted)
            SessionsFetchResult(sessions = sorted, roots = roots, nodes = nodesById.values.toList())
        }
    }

    private suspend fun fetchCompletedPoolsByLead(
        baseUrl: String,
        leadSessionIds: List<String>,
    ): Map<String, Set<String>> = coroutineScope {
        val semaphore = Semaphore(MAX_LEAD_OVERVIEW_CONCURRENCY)
        val entries = leadSessionIds.map { leadId ->
            async {
                semaphore.withPermit {
                    leadId to fetchCompletedPoolIdsForLead(baseUrl, leadId)
                }
            }
        }.awaitAll()
        entries.filter { (_, pools) -> pools.isNotEmpty() }.toMap()
    }

    private suspend fun fetchCompletedPoolIdsForLead(
        baseUrl: String,
        leadSessionId: String,
    ): Set<String> {
        val payload = json.encodeToString(
            LeadOverviewRequestDto(
                action = LEAD_OVERVIEW_ACTION,
                input = LeadOverviewInputDto(
                    sessionId = leadSessionId,
                    compact = true,
                ),
            ),
        )
        val requestBuilder = Request.Builder()
            .url("$baseUrl$CONTROL_ROUTE_PATH")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
        OpenChamberHttp.omitDirectoryHeaders(requestBuilder)

        val (statusCode, bodyText) = try {
            OpenChamberHttp.executeText(controlHttpClient, requestBuilder.build())
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            return emptySet()
        }

        if (statusCode == 401) {
            throw SessionApiException(
                statusCode = 401,
                message = "Session expired while loading squad status (401)",
            )
        }
        if (statusCode !in 200..299 || bodyText.isBlank()) {
            return emptySet()
        }

        val response = try {
            json.decodeFromString<LeadOverviewResponseDto>(bodyText)
        } catch (_: Exception) {
            return emptySet()
        }
        val pools = response.pools.orEmpty()
        if (pools.isEmpty()) {
            return emptySet()
        }

        val completed = HashSet<String>()
        for (pool in pools) {
            val poolId = pool.poolId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val state = pool.state?.trim()?.lowercase(Locale.ROOT)
            val closedAtMs = parseTimestampMs(pool.closedAt) ?: 0L
            if (state in COMPLETED_POOL_STATES || closedAtMs > 0L) {
                completed.add(poolId)
            }
        }
        return completed
    }

    private fun hasMatchingAncestor(
        initialParentId: String?,
        targetIds: Set<String>,
        byId: Map<String, SessionSummary>,
    ): Boolean {
        val visited = HashSet<String>()
        var currentId = initialParentId
        while (currentId != null && visited.add(currentId)) {
            if (currentId in targetIds) {
                return true
            }
            currentId = byId[currentId]?.parentId
        }
        return false
    }

    private data class ParsedOpenChamberMetadata(
        val kind: String? = null,
        val parentId: String? = null,
        val parentKind: String? = null,
        val poolId: String? = null,
        val remoteOwnerSessionId: String? = null,
        val markedUnreadAtMs: Long? = null,
    )

    private fun toSessionSummary(
        dto: SessionDto,
        isArchived: Boolean,
        nodesById: Map<String, HubNodeSummary> = emptyMap(),
    ): SessionSummary {
        val resolvedDir = (dto.location?.directory ?: dto.directory)?.trim().orEmpty()
        val resolvedTitle = dto.title?.takeIf { it.isNotBlank() } ?: dto.id
        val meta = parseOpenChamberMetadata(dto.metadata)
        val wireParentId = dto.parentID?.trim()?.takeIf { it.isNotEmpty() }
        val isRunLink = meta.kind == KIND_WORKFLOW_AGENT && meta.parentKind == PARENT_KIND_RUN
        val metadataParentId = when {
            isRunLink -> null
            meta.kind == KIND_WORKFLOW_AGENT -> meta.parentId
            meta.kind == KIND_OPERATOR_CHILD -> meta.parentId ?: meta.remoteOwnerSessionId
            else -> null
        }
        val effectiveParentId = if (isRunLink) null else (wireParentId ?: metadataParentId)
        val sessionKind = when {
            meta.kind == KIND_WORKFLOW_AGENT && meta.poolId != null -> SessionKind.SQUAD_WORKER
            meta.kind == KIND_WORKFLOW_AGENT -> SessionKind.WORKFLOW_AGENT
            meta.kind == KIND_OPERATOR_CHILD -> SessionKind.OWN_WORK
            wireParentId != null -> SessionKind.SUBAGENT
            else -> SessionKind.STANDARD
        }

        val idleMs = parseTimestampMs(dto.time?.idle)?.takeIf { it > 0L }
        val viewedMs = parseTimestampMs(dto.time?.viewed)?.takeIf { it > 0L }
        val markedUnreadAtMs = meta.markedUnreadAtMs
        val updatedAtMs = parseTimestampMs(dto.time?.updated)?.takeIf { it > 0L }
            ?: parseTimestampMs(dto.time?.created)?.takeIf { it > 0L }
            ?: 0L

        val canBeUnread = (effectiveParentId == null) && !isArchived && !isRunLink
        val hasUnseenTurn = idleMs != null && (viewedMs == null || viewedMs < idleMs)
        val hasUnreadMark = markedUnreadAtMs != null
        val isUnread = canBeUnread && (hasUnseenTurn || hasUnreadMark)
        val isUnreadWithError = canBeUnread && hasUnseenTurn && dto.outcome == "failed"

        val parsedHub = parseHubDirectory(resolvedDir, nodesById)

        return SessionSummary(
            id = dto.id,
            title = resolvedTitle,
            directory = resolvedDir,
            parentId = effectiveParentId,
            updatedAtMs = updatedAtMs,
            isUnread = isUnread,
            isUnreadWithError = isUnreadWithError,
            nodeId = parsedHub?.nodeId,
            machineName = parsedHub?.machineName,
            machineReach = parsedHub?.machineReach,
            displayDirectory = parsedHub?.displayDirectory ?: resolvedDir,
            kind = sessionKind,
            poolId = meta.poolId,
            isSessionlessRun = isRunLink,
            isArchived = isArchived,
            isCompletedSquad = false,
        )
    }

    private data class ParsedHubDirectory(
        val nodeId: String,
        val machineName: String,
        val machineReach: String?,
        val displayDirectory: String,
    )

    private fun parseHubDirectory(
        rawDirectory: String,
        nodesById: Map<String, HubNodeSummary>,
    ): ParsedHubDirectory? {
        val match = HUB_NODE_DIR_REGEX.matchEntire(rawDirectory) ?: return null
        val nodeId = match.groupValues[1].takeIf { it.isNotEmpty() } ?: return null
        val strippedPath = match.groupValues[2].ifEmpty { "/" }
        val node = nodesById[nodeId]
        return ParsedHubDirectory(
            nodeId = nodeId,
            machineName = node?.name ?: nodeId,
            machineReach = node?.reach,
            displayDirectory = strippedPath,
        )
    }

    private fun parseOpenChamberMetadata(metadata: JsonElement?): ParsedOpenChamberMetadata {
        val root = metadata as? JsonObject ?: return ParsedOpenChamberMetadata()
        val openchamber = root["openchamber"] as? JsonObject ?: return ParsedOpenChamberMetadata()
        val markedUnread = openchamber["markedUnread"] as? JsonObject
        val markedUnreadAtMs = markedUnread?.get("at")?.let { parseTimestampMs(it) }?.takeIf { it > 0L }
        val remoteOwner = openchamber["remoteOwner"] as? JsonObject
        return ParsedOpenChamberMetadata(
            kind = openchamber.stringOrNull("kind"),
            parentId = openchamber.stringOrNull("parentID"),
            parentKind = openchamber.stringOrNull("parentKind"),
            poolId = openchamber.stringOrNull("poolId"),
            remoteOwnerSessionId = remoteOwner?.stringOrNull("sessionId"),
            markedUnreadAtMs = markedUnreadAtMs,
        )
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content.trim().takeIf { it.isNotEmpty() }
    }

    private fun parseTimestampMs(element: JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.doubleOrNull?.takeIf { it.isFinite() }?.toLong()
    }

    companion object {
        private const val PAGE_LIMIT = 500
        private const val MAX_PAGES = 20
        private const val MAX_LEAD_OVERVIEW_CONCURRENCY = 6
        private const val DEFAULT_LEAD_OVERVIEW_TIMEOUT_MS = 5_000L
        private const val CONTROL_ROUTE_PATH = "/api/openchamber/control"
        private const val LEAD_OVERVIEW_ACTION = "lead.overview"
        private const val KIND_WORKFLOW_AGENT = "workflow-agent"
        private const val KIND_OPERATOR_CHILD = "operator-child"
        private const val PARENT_KIND_RUN = "run"
        private val COMPLETED_POOL_STATES = setOf("done", "stopped")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val HUB_NODE_DIR_REGEX = Regex("^/nodes/([^/]+)(/.*)?$")

        private val DefaultJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }
}
