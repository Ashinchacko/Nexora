package io.nexora.mock.apps.live

import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.PairedAuthRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Only fixed routes and validated IDs are sent through the verified paired transport. */
internal class PodmanRequest private constructor(
    val path: String,
    val post: Boolean = false,
    val body: JSONObject? = if (post) JSONObject() else null,
) {
    companion object {
        fun status() = PodmanRequest("podman/status")
        fun inventory(context: String, kind: PodmanKind) = scoped(context, kind.path)
        fun detail(context: String, kind: PodmanKind, id: String) = scoped(context, resource(kind, id))
        fun stats(context: String, id: String) = scoped(context, "${resource(PodmanKind.Containers, id)}/stats")
        fun logs(context: String, kind: PodmanKind, id: String): PodmanRequest {
            require(kind == PodmanKind.Containers || kind == PodmanKind.Services)
            return scoped(context, "${resource(kind, id)}/logs")
        }
        fun action(context: String, kind: PodmanKind, id: String, action: PodmanAction): PodmanRequest {
            require(action.supports(kind))
            return scoped(context, "${resource(kind, id)}/${action.verb}", post = true)
        }
        fun resourceInput(context: String, operation: PodmanResourceInput, value: String): PodmanRequest {
            require(operation.validValue(value))
            val route = scoped(context, operation.path, post = true)
            return PodmanRequest(route.path, post = true, body = JSONObject().put("value", value))
        }
        fun updates(context: String) = scoped(context, "updates")
        fun check(context: String, id: String? = null): PodmanRequest {
            val request = scoped(context, "updates/check", post = true)
            if (id == null) return request
            require(PodmanKind.Containers.validId(id))
            return PodmanRequest("${request.path}&id=$id", post = true)
        }
        fun apply(context: String, id: String, version: String? = null): PodmanRequest {
            require(PodmanKind.Containers.validId(id))
            require(version == null || version.matches(Regex("v(?:0|[1-9][0-9]{0,8})\\.(?:0|[1-9][0-9]{0,8})\\.(?:0|[1-9][0-9]{0,8})")))
            val reviewed = version?.let { "&version=$it" }.orEmpty()
            return PodmanRequest("${scoped(context, "updates/apply").path}&id=$id$reviewed", post = true)
        }

        private fun resource(kind: PodmanKind, id: String): String {
            require(kind.validId(id))
            return "${kind.path}/$id"
        }

        private fun scoped(context: String, path: String, post: Boolean = false): PodmanRequest {
            require(validRuntimeContext(context))
            return PodmanRequest("podman/$path?context=$context", post)
        }
    }
}

internal data class CachedPodmanResponse(val value: JSONObject, val receivedNanos: Long) {
    fun expired(milliseconds: Long): Boolean =
        (System.nanoTime() - receivedNanos) / 1_000_000 >= milliseconds
}

internal class LiveAppsRepository(
    val launcher: LauncherRegistry,
    private val transport: suspend (String, PodmanRequest) -> JSONObject,
) {
    constructor(launcher: LauncherRegistry, auth: PairedAuthRepository) : this(launcher, auth::podmanRequest)

    private data class Key(val session: String, val path: String)

    private val lock = Any()
    private val requests = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var activeSession: String? = null
    private val cache = LinkedHashMap<Key, CachedPodmanResponse>()
    private val inFlight = mutableMapOf<Key, Deferred<JSONObject>>()
    private val updateResults = linkedSetOf<String>()
    private val mutableInventoryRevision = MutableStateFlow(0)
    val inventoryRevision = mutableInventoryRevision.asStateFlow()

    fun retainOnly(sessionId: String?) = synchronized(lock) {
        if (activeSession != sessionId) {
            activeSession = sessionId
            inFlight.values.toList().forEach { it.cancel() }
            inFlight.clear()
            cache.clear()
            updateResults.clear()
        }
    }

    fun cached(sessionId: String, request: PodmanRequest): CachedPodmanResponse? =
        synchronized(lock) { cache[Key(sessionId, request.path)] }

    fun close() = requests.cancel()

    suspend fun load(
        sessionId: String,
        request: PodmanRequest,
        maxAgeMillis: Long,
        force: Boolean = false,
    ): JSONObject {
        require(!request.post)
        val key = Key(sessionId, request.path)
        val pending = synchronized(lock) {
            check(activeSession == sessionId)
            if (!force) cache[key]?.takeUnless { it.expired(maxAgeMillis) }?.let { return it.value }
            inFlight[key] ?: requests.async(start = CoroutineStart.LAZY) {
                val result = transport(sessionId, request)
                synchronized(lock) {
                    if (activeSession == sessionId && result.toString().length <= 512 * 1024) {
                        if (request.path.startsWith("podman/updates?context=")) {
                            val context = request.path.substringAfter("?context=")
                            val finished = result.optJSONArray("jobs").objects().filter {
                                it.string("context") == context && it.string("state") in setOf("completed", "failed")
                            }.mapNotNull { it.string("id") }.map { "$context:$it" }
                            if (updateResults.addAll(finished)) {
                                invalidateInventory(sessionId, context)
                                while (updateResults.size > 512) updateResults.remove(updateResults.first())
                            }
                        }
                        cache.remove(key)
                        cache[key] = CachedPodmanResponse(result, System.nanoTime())
                        if (cache.size > 24) cache.remove(cache.keys.first())
                    }
                }
                result
            }.also { deferred ->
                inFlight[key] = deferred
                deferred.invokeOnCompletion {
                    synchronized(lock) { if (inFlight[key] === deferred) inFlight.remove(key) }
                }
            }
        }
        return pending.await()
    }

    private fun invalidateInventory(sessionId: String, context: String) {
        val paths = PodmanKind.entries.map { "podman/${it.path}" }
        cache.keys.removeAll { key ->
            key.session == sessionId && key.path.endsWith("?context=$context") &&
                paths.any { key.path.startsWith("$it?") || key.path.startsWith("$it/") }
        }
        mutableInventoryRevision.value++
    }

    /** Stats and logs are screen-scoped and never retained as cached content. */
    suspend fun transient(sessionId: String, request: PodmanRequest): JSONObject = transport(sessionId, request)
}

internal fun podmanError(failure: Exception): String {
    if (failure is CancellationException) throw failure
    val api = failure as? ApiFailure
    return when (api?.status) {
        0, 401 -> "Connection lost. Verify your Nexora session and try again."
        403 -> "The server has not authorized this operation."
        404 -> "The resource is missing or the server needs the current Podman integration."
        409 -> "The resource changed or another operation is active. Refresh and try again."
        429 -> "The server is busy. Try again in a moment."
        503 -> when (api.code) {
            "podman_not_installed" -> "Podman is not installed on the server."
            "context_unavailable" -> "The configured Podman account is unavailable."
            "podman_broker_unavailable" -> "The Podman broker is unavailable. Check nexora-podman.socket on the server."
            "podman_policy_unavailable" -> "The Podman owner policy could not be loaded. Check the authorized rootless account on the server."
            else -> "The Podman integration is unavailable. Verify the server broker and the authorized rootless account."
        }
        else -> "Could not complete this Podman request."
    }
}
