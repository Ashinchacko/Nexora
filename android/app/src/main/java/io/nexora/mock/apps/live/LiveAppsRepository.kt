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
import org.json.JSONObject

/** Only fixed routes and validated IDs are sent through the verified paired transport. */
internal class PodmanRequest private constructor(val path: String, val post: Boolean = false) {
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
            require(kind in setOf(PodmanKind.Containers, PodmanKind.Services, PodmanKind.Pods))
            return scoped(context, "${resource(kind, id)}/${action.verb}", post = true)
        }
        fun updates(context: String) = scoped(context, "updates")
        fun check(context: String, id: String? = null): PodmanRequest {
            val request = scoped(context, "updates/check", post = true)
            if (id == null) return request
            require(PodmanKind.Containers.validId(id))
            return PodmanRequest("${request.path}&id=$id", post = true)
        }
        fun apply(context: String, id: String): PodmanRequest {
            require(PodmanKind.Containers.validId(id))
            return PodmanRequest("${scoped(context, "updates/apply").path}&id=$id", post = true)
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

    fun retainOnly(sessionId: String?) = synchronized(lock) {
        if (activeSession != sessionId) {
            activeSession = sessionId
            inFlight.values.toList().forEach { it.cancel() }
            inFlight.clear()
            cache.clear()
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

    /** Stats and logs are screen-scoped and never retained as cached content. */
    suspend fun transient(sessionId: String, request: PodmanRequest): JSONObject = transport(sessionId, request)
}

internal fun podmanError(failure: Exception): String {
    if (failure is CancellationException) throw failure
    return when ((failure as? ApiFailure)?.status) {
        0, 401 -> "Connection lost. Verify your Nexora session and try again."
        403 -> "The server has not authorized this operation."
        404 -> "The server does not provide this Podman resource."
        409 -> "The resource changed or another operation is active. Refresh and try again."
        429 -> "The server is busy. Try again in a moment."
        else -> "Could not complete this Podman request."
    }
}
