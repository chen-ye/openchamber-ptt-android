package com.openchamber.ptt.session

import com.openchamber.ptt.storage.PinnedSession
import com.openchamber.ptt.storage.ServerProfile
import java.util.Locale

internal data class SessionChildNode(
    val session: SessionSummary,
    val visualDepth: Int,
)

internal data class SessionRootNode(
    val root: SessionSummary,
    val children: List<SessionChildNode>,
    val latestActivityAtMs: Long,
)

internal data class FilteredSessionRootNode(
    val node: SessionRootNode,
    val visibleChildren: List<SessionChildNode>,
    val autoExpand: Boolean,
)

private val WHITESPACE_REGEX = Regex("\\s+")

internal val SessionSummary.isHiddenByDefault: Boolean
    get() = isArchived || isCompletedSquad || isSessionlessRun

internal fun buildSessionTree(sessions: List<SessionSummary>): List<SessionRootNode> {
    if (sessions.isEmpty()) return emptyList()

    val deduped = ArrayList<SessionSummary>(sessions.size)
    val byId = LinkedHashMap<String, SessionSummary>(sessions.size)
    for (raw in sessions) {
        if (byId.containsKey(raw.id)) continue
        val normalizedParentId = raw.parentId?.trim()?.takeIf { it.isNotEmpty() && it != raw.id }
        val normalized = if (normalizedParentId == raw.parentId) {
            raw
        } else {
            raw.copy(parentId = normalizedParentId)
        }
        byId[normalized.id] = normalized
        deduped.add(normalized)
    }

    val childrenByParentId = LinkedHashMap<String, MutableList<SessionSummary>>()
    for (session in deduped) {
        val parentId = session.parentId ?: continue
        if (parentId in byId) {
            childrenByParentId.getOrPut(parentId) { mutableListOf() }.add(session)
        }
    }
    val sortedChildrenByParentId = childrenByParentId.mapValues { (_, list) ->
        list.sortedByDescending { it.updatedAtMs }
    }

    val emittedIds = HashSet<String>(deduped.size)
    val rootNodes = ArrayList<SessionRootNode>()

    fun buildRootNode(rootSession: SessionSummary): SessionRootNode {
        emittedIds.add(rootSession.id)
        val visited = HashSet<String>()
        visited.add(rootSession.id)
        val flattenedChildren = ArrayList<SessionChildNode>()

        fun dfs(parent: SessionSummary, depth: Int) {
            val siblings = sortedChildrenByParentId[parent.id].orEmpty()
            for (child in siblings) {
                if (child.id in visited || child.id in emittedIds) continue
                visited.add(child.id)
                emittedIds.add(child.id)
                val inheritsDir = child.directory.isBlank() && parent.directory.isNotBlank()
                val inheritedArchived = child.isArchived || parent.isArchived
                val inheritedCompletedSquad = child.isCompletedSquad || parent.isCompletedSquad
                val needsCopy = inheritsDir ||
                    inheritedArchived != child.isArchived ||
                    inheritedCompletedSquad != child.isCompletedSquad
                val resolvedChild = if (!needsCopy) {
                    child
                } else {
                    child.copy(
                        directory = if (inheritsDir) parent.directory else child.directory,
                        nodeId = if (inheritsDir) child.nodeId ?: parent.nodeId else child.nodeId,
                        machineName = if (inheritsDir) child.machineName ?: parent.machineName else child.machineName,
                        machineReach = if (inheritsDir) child.machineReach ?: parent.machineReach else child.machineReach,
                        displayDirectory = if (inheritsDir) {
                            child.displayDirectory.ifBlank { parent.displayDirectory }
                        } else {
                            child.displayDirectory
                        },
                        isArchived = inheritedArchived,
                        isCompletedSquad = inheritedCompletedSquad,
                        isUnread = if (inheritedArchived || inheritedCompletedSquad) false else child.isUnread,
                        isUnreadWithError = if (inheritedArchived || inheritedCompletedSquad) {
                            false
                        } else {
                            child.isUnreadWithError
                        },
                    )
                }
                flattenedChildren.add(
                    SessionChildNode(
                        session = resolvedChild,
                        visualDepth = depth.coerceAtMost(2),
                    ),
                )
                dfs(
                    parent = resolvedChild,
                    depth = depth + 1,
                )
            }
        }

        dfs(
            parent = rootSession,
            depth = 1,
        )

        val relevantChildren = if (rootSession.isHiddenByDefault) {
            flattenedChildren
        } else {
            flattenedChildren.filterNot { it.session.isHiddenByDefault }
        }
        val latestChildActivity = relevantChildren.maxOfOrNull { it.session.updatedAtMs }
        val latestActivityAtMs = if (latestChildActivity != null) {
            maxOf(rootSession.updatedAtMs, latestChildActivity)
        } else {
            rootSession.updatedAtMs
        }

        return SessionRootNode(
            root = rootSession,
            children = flattenedChildren,
            latestActivityAtMs = latestActivityAtMs,
        )
    }

    for (session in deduped) {
        val parentId = session.parentId
        if (parentId == null || parentId !in byId) {
            if (session.id !in emittedIds) {
                rootNodes.add(buildRootNode(session))
            }
        }
    }

    for (session in deduped) {
        if (session.id !in emittedIds) {
            rootNodes.add(buildRootNode(session))
        }
    }

    return rootNodes.sortedByDescending { it.latestActivityAtMs }
}

internal fun countArchivedOrCompletedSessions(roots: List<SessionRootNode>): Int {
    var count = 0
    for (rootNode in roots) {
        if (rootNode.root.isHiddenByDefault) {
            count += 1
        } else {
            count += rootNode.children.count { it.session.isHiddenByDefault }
        }
    }
    return count
}

internal fun filterSessionTree(
    roots: List<SessionRootNode>,
    query: String,
    unreadOnly: Boolean,
    showArchivedOrCompleted: Boolean = false,
): List<FilteredSessionRootNode> {
    val visibilityScoped = if (showArchivedOrCompleted) {
        roots
    } else {
        roots.filterNot { it.root.isHiddenByDefault }
    }
    val unreadFiltered = if (unreadOnly) {
        visibilityScoped.filter { it.root.isUnread }
    } else {
        visibilityScoped
    }

    val candidates = unreadFiltered.map { rootNode ->
        val eligibleChildren = if (showArchivedOrCompleted) {
            rootNode.children
        } else {
            rootNode.children.filterNot { it.session.isHiddenByDefault }
        }
        val latestChildActivity = eligibleChildren.maxOfOrNull { it.session.updatedAtMs }
        val effectiveActivityAtMs = if (latestChildActivity != null) {
            maxOf(rootNode.root.updatedAtMs, latestChildActivity)
        } else {
            rootNode.root.updatedAtMs
        }
        Triple(rootNode, eligibleChildren, effectiveActivityAtMs)
    }.sortedByDescending { it.third }

    val trimmedQuery = query.trim()
    val tokens = if (trimmedQuery.isEmpty()) {
        emptyList()
    } else {
        trimmedQuery.lowercase(Locale.ROOT).split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
    }

    if (tokens.isEmpty()) {
        return candidates.map { (rootNode, eligibleChildren, _) ->
            FilteredSessionRootNode(
                node = rootNode,
                visibleChildren = eligibleChildren,
                autoExpand = false,
            )
        }
    }

    return candidates.mapNotNull { (rootNode, eligibleChildren, _) ->
        val unmatchedRootTokens = tokens.filterNot { matchesSingleToken(rootNode.root, it) }
        val rootMatches = unmatchedRootTokens.isEmpty()
        val matchingChildren = eligibleChildren.filter { childNode ->
            val child = childNode.session
            if (!rootMatches) {
                unmatchedRootTokens.all { matchesSingleToken(child, it) }
            } else {
                matchesTokens(child, tokens) &&
                    childHasDistinctTokenMatch(child, rootNode.root.directory, tokens)
            }
        }
        if (!rootMatches && matchingChildren.isEmpty()) {
            null
        } else {
            FilteredSessionRootNode(
                node = rootNode,
                visibleChildren = matchingChildren.ifEmpty { eligibleChildren },
                autoExpand = matchingChildren.isNotEmpty(),
            )
        }
    }
}

private fun childHasDistinctTokenMatch(
    child: SessionSummary,
    rootDirectory: String,
    tokens: List<String>,
): Boolean {
    val titleLower = child.title.lowercase(Locale.ROOT)
    val idLower = child.id.lowercase(Locale.ROOT)
    val childDirLower = child.directory.lowercase(Locale.ROOT)
    val childDisplayDirLower = child.displayDirectory.lowercase(Locale.ROOT)
    val childMachineLower = child.machineName?.lowercase(Locale.ROOT).orEmpty()
    val rootDirLower = rootDirectory.lowercase(Locale.ROOT)
    val hasDistinctDir = childDirLower.isNotEmpty() && childDirLower != rootDirLower
    return tokens.any { token ->
        titleLower.contains(token) ||
            idLower.contains(token) ||
            (hasDistinctDir && (
                childDirLower.contains(token) ||
                    childDisplayDirLower.contains(token) ||
                    childMachineLower.contains(token)
                ))
    }
}

private fun matchesSingleToken(
    session: SessionSummary,
    token: String,
): Boolean {
    return session.title.lowercase(Locale.ROOT).contains(token) ||
        session.directory.lowercase(Locale.ROOT).contains(token) ||
        session.displayDirectory.lowercase(Locale.ROOT).contains(token) ||
        session.machineName?.lowercase(Locale.ROOT)?.contains(token) == true ||
        session.id.lowercase(Locale.ROOT).contains(token)
}

private fun matchesTokens(
    session: SessionSummary,
    tokens: List<String>,
): Boolean = tokens.all { matchesSingleToken(session, it) }

internal fun resolvePinnedSession(
    roots: List<SessionRootNode>,
    currentPinned: PinnedSession,
): PinnedSession? {
    for (rootNode in roots) {
        if (rootNode.root.id == currentPinned.sessionId) {
            return PinnedSession(
                sessionId = rootNode.root.id,
                directory = rootNode.root.directory.ifBlank { currentPinned.directory },
                title = rootNode.root.title,
            )
        }
        val childMatch = rootNode.children.firstOrNull { it.session.id == currentPinned.sessionId }
        if (childMatch != null) {
            return PinnedSession(
                sessionId = childMatch.session.id,
                directory = childMatch.session.directory.ifBlank { currentPinned.directory },
                title = childMatch.session.title,
            )
        }
    }
    return null
}

internal fun findRootIdForSession(
    roots: List<SessionRootNode>,
    sessionId: String,
): String? {
    if (sessionId.isBlank()) return null
    if (roots.any { it.root.id == sessionId }) return null
    return roots.firstOrNull { rootNode ->
        rootNode.children.any { it.session.id == sessionId }
    }?.root?.id
}

internal fun resolveAutoPinCandidate(roots: List<SessionRootNode>): SessionSummary? =
    roots
        .filterNot { it.root.isHiddenByDefault }
        .singleOrNull()
        ?.root
        ?.takeIf { it.parentId.isNullOrBlank() }

internal fun mergeRefreshedServerGroups(
    previousGroups: List<ServerSessionsResult>,
    freshResults: List<ServerSessionsResult>,
    updatedServers: List<ServerProfile>,
): List<ServerSessionsResult> {
    val previousByServerId = previousGroups.associateBy { it.server.id }
    val updatedServerById = updatedServers.associateBy { it.id }

    return freshResults.mapNotNull { res ->
        val freshServer = updatedServerById[res.server.id] ?: return@mapNotNull null
        if (!freshServer.isSignedIn) {
            return@mapNotNull res.copy(
                server = freshServer,
                sessions = emptyList(),
                roots = emptyList(),
            )
        }
        val shouldRetainCached = !res.error.isNullOrBlank() &&
            !res.isUnauthorized &&
            res.sessions.isEmpty()
        if (shouldRetainCached) {
            val cachedGroup = previousByServerId[res.server.id]
            res.copy(
                server = freshServer,
                sessions = cachedGroup?.sessions.orEmpty(),
                roots = cachedGroup?.roots.orEmpty(),
            )
        } else {
            res.copy(server = freshServer)
        }
    }
}
