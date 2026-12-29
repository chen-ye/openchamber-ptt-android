package com.openchamber.ptt.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class BridgeDiagnosticsException(
    val statusCode: Int?,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

sealed interface BridgeReadiness {
    val shouldSkipRuntimeCalls: Boolean
        get() = false

    data object Unknown : BridgeReadiness
    data object Checking : BridgeReadiness
    data class Ready(val detail: String? = null) : BridgeReadiness
    data class Unconfigured(val detail: String? = null) : BridgeReadiness {
        override val shouldSkipRuntimeCalls: Boolean = true
    }
    data class Disabled(val detail: String? = null) : BridgeReadiness {
        override val shouldSkipRuntimeCalls: Boolean = true
    }
    data object NotInstalled : BridgeReadiness {
        override val shouldSkipRuntimeCalls: Boolean = true
    }
    data class ServiceFailed(val detail: String? = null) : BridgeReadiness
    data class Error(val detail: String? = null) : BridgeReadiness
}

data class ServerBridgeStatus(
    val serverUrl: String,
    val ttsBridge: BridgeReadiness = BridgeReadiness.Unknown,
    val decisionsBridge: BridgeReadiness = BridgeReadiness.Unknown,
    val checkedAtMs: Long = 0L,
)

/**
 * Focused, metadata-only readiness checker for `gemini-tts-bridge` (`GET /status`) and
 * `gemini-decisions-bridge` (`GET /state`) via OpenChamber's authenticated guest-service proxy.
 *
 * Strictly omits directory headers, enforces a 5-second timeout per check, coalesces concurrent
 * checks per normalized server URL (single-flight), caches results in memory, and propagates HTTP
 * 401 so callers can isolate auth expiry per server.
 */
class BridgeDiagnosticsClient(
    httpClient: OkHttpClient,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val json: Json = DefaultJson,
) {
    private val checkHttpClient: OkHttpClient = httpClient.newBuilder()
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    private class InFlightEntry(
        val includesTts: Boolean,
        val deferred: Deferred<ServerBridgeStatus>,
    )

    private val lock = Any()
    private val flightScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = HashMap<String, InFlightEntry>()
    private val _statuses = MutableStateFlow<Map<String, ServerBridgeStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, ServerBridgeStatus>> = _statuses.asStateFlow()

    fun statusFor(serverUrl: String): ServerBridgeStatus {
        val normalized = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        if (normalized.isEmpty()) return ServerBridgeStatus(serverUrl = "")
        return _statuses.value[normalized] ?: ServerBridgeStatus(serverUrl = normalized)
    }

    fun shouldSkipTtsBridge(serverUrl: String): Boolean =
        statusFor(serverUrl).ttsBridge.shouldSkipRuntimeCalls

    fun shouldSkipDecisionsBridge(serverUrl: String): Boolean =
        statusFor(serverUrl).decisionsBridge.shouldSkipRuntimeCalls

    fun clear(serverUrl: String) {
        val normalized = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        val jobToCancel: Deferred<ServerBridgeStatus>?
        synchronized(lock) {
            jobToCancel = inFlight.remove(normalized)?.deferred
            if (_statuses.value.containsKey(normalized)) {
                _statuses.value = _statuses.value - normalized
            }
        }
        jobToCancel?.cancel()
    }

    fun clearAll() {
        val jobsToCancel: List<Deferred<ServerBridgeStatus>>
        synchronized(lock) {
            jobsToCancel = inFlight.values.map { it.deferred }
            inFlight.clear()
            _statuses.value = emptyMap()
        }
        jobsToCancel.forEach { it.cancel() }
    }

    suspend fun refreshServerStatus(
        serverUrl: String,
        checkTtsBridge: Boolean = true,
        force: Boolean = false,
    ): ServerBridgeStatus {
        val baseUrl = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        if (baseUrl.isEmpty()) return ServerBridgeStatus(serverUrl = "")

        var needDecisions = true
        var needTts = checkTtsBridge
        var allowCacheHit = !force

        while (true) {
            val existing = _statuses.value[baseUrl]
            if (allowCacheHit && existing != null) {
                val decisionsKnown = existing.decisionsBridge !is BridgeReadiness.Unknown &&
                    existing.decisionsBridge !is BridgeReadiness.Checking
                val ttsKnown = !needTts ||
                    (existing.ttsBridge !is BridgeReadiness.Unknown && existing.ttsBridge !is BridgeReadiness.Checking)
                if (decisionsKnown && ttsKnown) {
                    return existing
                }
            }

            var entryToAwait: InFlightEntry? = null
            var isCreator = false
            var waitThenUpgradeTts = false

            synchronized(lock) {
                val current = inFlight[baseUrl]
                if (current != null && !current.deferred.isCompleted && !current.deferred.isCancelled) {
                    entryToAwait = current
                    if (needTts && !current.includesTts) {
                        waitThenUpgradeTts = true
                    }
                } else {
                    val prevStatus = _statuses.value[baseUrl] ?: ServerBridgeStatus(serverUrl = baseUrl)
                    val checkingStatus = prevStatus.copy(
                        ttsBridge = if (needTts) BridgeReadiness.Checking else prevStatus.ttsBridge,
                        decisionsBridge = if (needDecisions) BridgeReadiness.Checking else prevStatus.decisionsBridge,
                    )
                    _statuses.value = _statuses.value + (baseUrl to checkingStatus)
                    val runDecisions = needDecisions
                    val runTts = needTts
                    lateinit var createdEntry: InFlightEntry
                    val createdDeferred = flightScope.async(start = CoroutineStart.LAZY) {
                        try {
                            val updated = fetchStatus(
                                baseUrl = baseUrl,
                                checkTtsBridge = runTts,
                                checkDecisionsBridge = runDecisions,
                                previous = prevStatus,
                            )
                            synchronized(lock) {
                                if (inFlight[baseUrl] === createdEntry) {
                                    _statuses.value = _statuses.value + (baseUrl to updated)
                                }
                            }
                            updated
                        } catch (ce: CancellationException) {
                            synchronized(lock) {
                                if (inFlight[baseUrl] === createdEntry && _statuses.value[baseUrl] == checkingStatus) {
                                    _statuses.value = _statuses.value + (baseUrl to prevStatus)
                                }
                            }
                            throw ce
                        } catch (t: Throwable) {
                            synchronized(lock) {
                                if (inFlight[baseUrl] === createdEntry && _statuses.value[baseUrl] == checkingStatus) {
                                    _statuses.value = _statuses.value + (baseUrl to prevStatus)
                                }
                            }
                            throw t
                        } finally {
                            synchronized(lock) {
                                if (inFlight[baseUrl] === createdEntry) {
                                    inFlight.remove(baseUrl)
                                }
                            }
                        }
                    }
                    createdEntry = InFlightEntry(includesTts = runTts, deferred = createdDeferred)
                    inFlight[baseUrl] = createdEntry
                    entryToAwait = createdEntry
                    isCreator = true
                }
            }

            val entry = entryToAwait!!
            if (isCreator) {
                entry.deferred.start()
            }
            val result = entry.deferred.await()
            if (waitThenUpgradeTts) {
                needDecisions = false
                needTts = true
                allowCacheHit = false
                continue
            }
            return result
        }
    }

    private suspend fun fetchStatus(
        baseUrl: String,
        checkTtsBridge: Boolean,
        checkDecisionsBridge: Boolean,
        previous: ServerBridgeStatus,
    ): ServerBridgeStatus = coroutineScope {
        val decisionsDeferred = if (checkDecisionsBridge) async { checkDecisionsBridge(baseUrl) } else null
        val ttsDeferred = if (checkTtsBridge) async { checkTtsBridge(baseUrl) } else null
        val decisions = decisionsDeferred?.await() ?: previous.decisionsBridge
        val tts = ttsDeferred?.await() ?: previous.ttsBridge
        ServerBridgeStatus(
            serverUrl = baseUrl,
            ttsBridge = tts,
            decisionsBridge = decisions,
            checkedAtMs = clockMs(),
        )
    }

    internal suspend fun checkTtsBridge(serverUrl: String): BridgeReadiness {
        val baseUrl = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        val payload = json.encodeToString(GuestStatusRequest(method = "GET", path = TTS_STATUS_PATH))
        val request = OpenChamberHttp.omitDirectoryHeaders(
            Request.Builder()
                .url("$baseUrl$GUEST_TTS_SERVICE_REQUEST_PATH")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json"),
        ).build()

        val (status, respText) = try {
            OpenChamberHttp.executeText(checkHttpClient, request)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ioe: IOException) {
            return BridgeReadiness.Error(ioe.message?.takeIf { it.isNotBlank() } ?: "Network error")
        }

        val outerFailure = mapOuterHttpFailure(status, respText, "gemini-tts-bridge")
        if (outerFailure != null) return outerFailure

        val wrapper = parseJsonObject(respText) ?: return BridgeReadiness.Error("Invalid status response")
        val innerStatus = wrapper["status"]?.jsonPrimitive?.intOrNull ?: status
        val innerBody = wrapper.stringOrNull("body")
        val innerFailure = mapInnerHttpFailure(innerStatus, innerBody.orEmpty())
        if (innerFailure != null) return innerFailure
        if (innerBody.isNullOrBlank()) return BridgeReadiness.Error("Empty bridge status")

        val bodyObj = parseJsonObject(innerBody) ?: return BridgeReadiness.Error("Invalid status payload")
        return parseTtsStatusObject(bodyObj)
    }

    internal suspend fun checkDecisionsBridge(serverUrl: String): BridgeReadiness {
        val baseUrl = OpenChamberHttp.normalizeBaseUrl(serverUrl)
        val payload = json.encodeToString(GuestStatusRequest(method = "GET", path = DECISIONS_STATE_PATH))
        val request = OpenChamberHttp.omitDirectoryHeaders(
            Request.Builder()
                .url("$baseUrl$GUEST_DECISIONS_SERVICE_REQUEST_PATH")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json"),
        ).build()

        val (status, respText) = try {
            OpenChamberHttp.executeText(checkHttpClient, request)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ioe: IOException) {
            return BridgeReadiness.Error(ioe.message?.takeIf { it.isNotBlank() } ?: "Network error")
        }

        val outerFailure = mapOuterHttpFailure(status, respText, "gemini-decisions-bridge")
        if (outerFailure != null) return outerFailure

        val wrapper = parseJsonObject(respText) ?: return BridgeReadiness.Error("Invalid state response")
        val innerStatus = wrapper["status"]?.jsonPrimitive?.intOrNull ?: status
        val innerBody = wrapper.stringOrNull("body")
        val innerFailure = mapInnerHttpFailure(innerStatus, innerBody.orEmpty())
        if (innerFailure != null) return innerFailure
        if (innerBody.isNullOrBlank()) return BridgeReadiness.Error("Empty bridge state")

        val bodyObj = parseJsonObject(innerBody) ?: return BridgeReadiness.Error("Invalid state payload")
        return parseDecisionsStateObject(bodyObj)
    }

    private fun mapOuterHttpFailure(status: Int, body: String, bridgeName: String): BridgeReadiness? {
        if (status == 401) {
            throw BridgeDiagnosticsException(statusCode = 401, message = "Unauthorized checking $bridgeName (401)")
        }
        return mapCommonFailure(status, body)
    }

    private fun mapInnerHttpFailure(status: Int, body: String): BridgeReadiness? {
        if (status in 200..299) return null
        if (status == 401 || status == 403) {
            val obj = parseJsonObject(body)
            val detail = obj?.stringOrNull("message")
                ?: obj?.stringOrNull("error")
                ?: body.trim().takeIf { it.isNotEmpty() && !it.startsWith("{") }
                ?: "upstream authentication failed ($status)"
            // Never throw BridgeDiagnosticsException(401) for inner guest-service auth errors —
            // OpenChamber already authenticated the client session at the outer HTTP layer.
            return BridgeReadiness.Unconfigured(detail)
        }
        return mapCommonFailure(status, body)
    }

    private fun mapCommonFailure(status: Int, body: String): BridgeReadiness? {
        if (status in 200..299) return null
        val obj = parseJsonObject(body)
        val code = (obj?.stringOrNull("code") ?: obj?.stringOrNull("error") ?: "").uppercase()
        val detail = obj?.stringOrNull("message")
            ?: obj?.stringOrNull("error")
            ?: body.trim().takeIf { it.isNotEmpty() && !it.startsWith("{") }
        return when {
            status == 404 -> BridgeReadiness.NotInstalled
            status == 400 && (
                code.contains("DISABLED") ||
                    code.contains("NO_SERVICE") ||
                    body.contains("DISABLED", ignoreCase = true) ||
                    body.contains("NO_SERVICE", ignoreCase = true)
                ) -> BridgeReadiness.Disabled(detail?.takeIf { it.isNotBlank() })
            status == 502 || code.contains("SERVICE_FAILED") ->
                BridgeReadiness.ServiceFailed(detail?.takeIf { it.isNotBlank() } ?: "Service failed")
            else -> BridgeReadiness.Error(detail?.takeIf { it.isNotBlank() } ?: "HTTP $status")
        }
    }

    private fun parseTtsStatusObject(obj: JsonObject): BridgeReadiness {
        val rows = (obj["rows"] as? JsonArray)
            ?: ((obj["status"] as? JsonObject)?.get("rows") as? JsonArray)
        val targetRow = rows
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { row ->
                row.stringOrNull("id")?.equals("tts-bridge", ignoreCase = true) == true ||
                    row.stringOrNull("key")?.equals("tts-bridge", ignoreCase = true) == true ||
                    row.stringOrNull("label")?.contains("tts-bridge", ignoreCase = true) == true ||
                    row.stringOrNull("name")?.contains("tts-bridge", ignoreCase = true) == true
            }
        if (targetRow != null) {
            val dot = targetRow.stringOrNull("dot")?.lowercase()
            val value = targetRow.stringOrNull("value")
                ?: targetRow.stringOrNull("detail")
                ?: targetRow.stringOrNull("summary")
                ?: targetRow.stringOrNull("text")
            if (dot == "success" && value?.contains("unconfigured", ignoreCase = true) != true) {
                return BridgeReadiness.Ready(value?.takeIf { it.isNotBlank() })
            }
            val reason = when {
                value?.contains("unconfigured", ignoreCase = true) == true -> value
                !value.isNullOrBlank() -> value
                else -> "missing targetUrl"
            }
            return BridgeReadiness.Unconfigured(reason)
        }
        val raw = obj.toString()
        if (raw.contains("unconfigured", ignoreCase = true)) {
            return BridgeReadiness.Unconfigured("missing targetUrl")
        }
        return BridgeReadiness.Unconfigured("missing tts-bridge status row")
    }

    private fun parseDecisionsStateObject(obj: JsonObject): BridgeReadiness {
        val auth = obj["auth"] as? JsonObject
        val authConfigured = auth?.boolOrNull("configured") == true
        val warningEl = auth?.get("warning")
        val warningObj = warningEl as? JsonObject
        val warningSeverity = warningObj?.stringOrNull("severity")?.lowercase()
        val warningMessage = warningObj?.stringOrNull("message")
            ?: (warningEl as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val stats = obj["stats"] as? JsonObject
        val healthy = stats?.boolOrNull("healthy") == true
        val defaultModel = obj.stringOrNull("defaultModel")
            ?: (obj["config"] as? JsonObject)?.stringOrNull("defaultModel")

        return if (authConfigured && warningSeverity != "error" && healthy) {
            BridgeReadiness.Ready(detail = defaultModel?.takeIf { it.isNotBlank() })
        } else {
            val detail = warningMessage
                ?: if (!authConfigured) {
                    "missing credentials"
                } else if (!healthy) {
                    "bridge unhealthy"
                } else {
                    "needs setup"
                }
            BridgeReadiness.Unconfigured(detail = detail)
        }
    }

    private fun parseJsonObject(text: String): JsonObject? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        return runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    }

    @Serializable
    private data class GuestStatusRequest(
        val method: String,
        val path: String,
    )

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
        const val GUEST_TTS_SERVICE_REQUEST_PATH = "/api/guests/gemini-tts-bridge/service/request"
        const val GUEST_DECISIONS_SERVICE_REQUEST_PATH = "/api/guests/gemini-decisions-bridge/service/request"
        const val TTS_STATUS_PATH = "/status"
        const val DECISIONS_STATE_PATH = "/state"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val DefaultJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            isLenient = true
        }
    }
}

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.boolOrNull(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull
