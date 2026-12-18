package io.nexora.mock.telemetry

import io.nexora.mock.demo.DemoRepository
import io.nexora.mock.demo.DemoState
import io.nexora.mock.transport.AdminSession
import io.nexora.mock.transport.Failure
import io.nexora.mock.transport.SessionClient
import io.nexora.mock.transport.SessionFailure
import java.time.DateTimeException
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException

/** Never expose the mutation methods of DemoRepository through a live provider. */
internal sealed interface MonitoringState {
    data object Closed : MonitoringState
    data class Demo(val snapshot: DemoState) : MonitoringState
    data class Live(
        val profile: String,
        val session: AdminSession? = null,
        val capabilities: Capabilities? = null,
        val latest: Latest? = null,
        val history: History? = null,
        val loading: Boolean = false,
        val failure: Failure? = null,
        val retryAfterSeconds: Long? = null
    ) : MonitoringState
}

/**
 * One selected profile, one latest snapshot and one chart. Selection destroys the
 * old cache synchronously. Network work runs outside the selection lock.
 */
internal class TelemetryRepository(
    private val scope: CoroutineScope,
    private val demo: DemoRepository,
    private val elapsedMillis: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val now: () -> Instant = Instant::now
) : AutoCloseable {
    private class Selection(val profile: String, val client: SessionClient, val job: Job) {
        val ticket = client.generations.value
        val reads = Mutex()
        var receivedAt = 0L
    }

    private val lock = Any()
    private val mutable = MutableStateFlow<MonitoringState>(MonitoringState.Demo(demo.state.value))
    val state = mutable.asStateFlow()
    private var live: Selection? = null
    private var provider: Job? = null

    init { selectDemo() }

    fun selectDemo() = synchronized(lock) {
        provider?.cancel()
        live = null
        mutable.value = MonitoringState.Demo(demo.state.value)
        provider = scope.launch {
            demo.state.collect { snapshot ->
                val job = currentCoroutineContext().job
                synchronized(lock) {
                    if (job.isActive && live == null) mutable.value = MonitoringState.Demo(snapshot)
                }
            }
        }
    }

    fun selectLive(client: SessionClient) {
        val profile = client.profile
        require(profile.isNotBlank())
        synchronized(lock) {
            provider?.cancel()
            val job = SupervisorJob(scope.coroutineContext.job)
            val selected = Selection(profile, client, job)
            provider = job
            live = selected
            mutable.value = MonitoringState.Live(profile)
            scope.launch(job, start = CoroutineStart.UNDISPATCHED) {
                client.generations.first { it != selected.ticket }
                expire(selected)
            }
            scope.launch(job) {
                while (isActive) {
                    delay(1000)
                    ageCache()
                }
            }
        }
    }

    private fun expire(selected: Selection) = synchronized(lock) {
        if (live === selected) {
            mutable.value = MonitoringState.Live(selected.profile, failure = Failure.SIGN_IN_REQUIRED)
            live = null
            selected.job.cancel()
        }
    }

    private fun serverTime(selection: Selection, latest: Latest) =
        latest.servedAt.plusMillis((elapsedMillis() - selection.receivedAt).coerceAtLeast(0))

    fun ageCache(): Unit = synchronized(lock) {
        val selected = live ?: return
        val cached = mutable.value as MonitoringState.Live
        if (selected.ticket != selected.client.generations.value ||
            cached.session?.let { it.expires <= now() } == true) {
            expire(selected)
            return
        }
        val latest = cached.latest ?: return
        val caps = cached.capabilities ?: return
        mutable.value = cached.copy(latest = latest.aged(serverTime(selected, latest), caps))
    }

    /** Caller controls polling. Calling refresh without a query preserves same-boot history. */
    fun refresh(query: HistoryQuery? = null): Job = synchronized(lock) {
        val selected = checkNotNull(live) { "Select a live profile first" }
        scope.launch(selected.job + Dispatchers.IO) {
            selected.reads.withLock {
                val cached = synchronized(lock) {
                    requireActive(selected)
                    (mutable.value as MonitoringState.Live).also {
                        mutable.value = it.copy(loading = true, failure = null, retryAfterSeconds = null)
                    }
                }
                try {
                    fetch(selected, cached, query)
                } catch (error: SessionFailure) {
                    failed(selected, error)
                } catch (_: JSONException) {
                    failed(selected, SessionFailure(Failure.INVALID_RESPONSE))
                } catch (_: DateTimeException) {
                    failed(selected, SessionFailure(Failure.INVALID_RESPONSE))
                } catch (_: IllegalArgumentException) {
                    failed(selected, SessionFailure(Failure.INVALID_RESPONSE))
                } finally {
                    synchronized(lock) {
                        if (live === selected) {
                            mutable.value = (mutable.value as MonitoringState.Live).copy(loading = false)
                        }
                    }
                }
            }
        }
    }

    private fun requireActive(selected: Selection) {
        if (live !== selected || !selected.job.isActive ||
            selected.ticket != selected.client.generations.value) throw CancellationException("Profile changed")
    }

    private suspend fun fetch(selected: Selection, cached: MonitoringState.Live, query: HistoryQuery?) {
        var session = cached.session
        suspend fun get(path: String): String {
            val (verified, body) = selected.client.readTelemetry(selected.ticket, session, path)
            session = verified
            return body
        }
        val caps = cached.capabilities ?: parseCapabilities(get("/api/v1/capabilities"))
        val latest = parseLatest(get("/api/v1/metrics/latest"))
        val received = elapsedMillis()
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            requireActive(selected)
            require(caps.serverId == latest.serverId)
            selected.receivedAt = received
            mutable.value = MonitoringState.Live(
                selected.profile, session, caps, latest.aged(latest.servedAt, caps),
                history = cached.history?.takeIf { query == null && it.bootId == latest.bootId },
                loading = query != null
            )
        }
        if (query == null) return
        val path = try {
            query.path(serverTime(selected, latest))
        } catch (_: IllegalArgumentException) {
            throw SessionFailure(Failure.INVALID_REQUEST)
        }
        val history = parseHistory(get(path), query)
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            requireActive(selected)
            if (history.bootId != latest.bootId) {
                mutable.value = MonitoringState.Live(selected.profile, failure = Failure.INVALID_RESPONSE)
                return
            }
            val current = mutable.value as MonitoringState.Live
            mutable.value = current.copy(history = history)
        }
    }

    private fun failed(selected: Selection, error: SessionFailure): Unit = synchronized(lock) {
        if (live !== selected) return
        val previous = mutable.value as MonitoringState.Live
        mutable.value = when (error.reason) {
            Failure.UNAVAILABLE, Failure.RATE_LIMITED -> previous.copy(
                latest = previous.latest?.stale(), failure = error.reason,
                retryAfterSeconds = error.retryAfterSeconds
            )
            Failure.INVALID_REQUEST, Failure.RESOURCE_NOT_FOUND ->
                previous.copy(history = null, failure = error.reason)
            else -> MonitoringState.Live(selected.profile, failure = error.reason)
        }
    }

    override fun close() = synchronized(lock) {
        provider?.cancel()
        live = null
        mutable.value = MonitoringState.Closed
    }
}
