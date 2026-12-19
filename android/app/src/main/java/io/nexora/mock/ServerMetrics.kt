package io.nexora.mock

import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.MetricEndpoint
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.monitoring.MonitorRange
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** One lifecycle collector per visible metric, independent of how many cards consume it. */
internal class ServerMetrics(private val auth: PairedAuthRepository) {
    private val cpuState = MutableStateFlow(CpuUiState())
    val cpu = cpuState.asStateFlow()
    private val memoryState = MutableStateFlow(MemoryUiState())
    val memory = memoryState.asStateFlow()

    private val networkState = MutableStateFlow(NetworkUiState())
    val network = networkState.asStateFlow()

    private val storageState = MutableStateFlow(StorageUiState())
    val storage = storageState.asStateFlow()

    suspend fun observeStorage(sessionId: String, selections: Flow<String?>) = poll(
        selections, storageState, StorageUiState(), "Storage",
        { state, _ -> state.copy(historyId = null, history = emptyList()) },
        { StorageUiState(loading = false, error = it) },
    ) { id ->
        val endpoint = MetricEndpoint.Storage
        val current = decodeStorage(auth.metricRequest(sessionId, endpoint))
        if (id == null || !current.hasPerformance(id)) return@poll current
        currentCoroutineContext().ensureActive()
        val range = MonitorRange.FifteenMinutes
        try {
            val data = auth.metricRequest(sessionId, endpoint, range, deviceId = id)
            current.copy(historyId = id, history = decodeStorageHistory(data, range, id))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Keep only the freshly verified inventory. Losing the detail route here
            // would immediately restart its performance request on every failure.
            if (!auth.hasCurrentAccess()) throw failure
            current.copy(error = "I/O history unavailable")
        }
    }

    suspend fun observeNetwork(sessionId: String, requests: Flow<Pair<MonitorRange, String>>) = poll(
        requests, networkState, NetworkUiState(), "Network",
        { state, (_, name) ->
            if (name.isEmpty() || name == state.selected?.name) state.copy(history = emptyList(), historyEnd = null)
            else NetworkUiState(interfaces = state.interfaces)
        },
        { NetworkUiState(loading = false, error = it) },
    ) { (range, name) ->
        val endpoint = MetricEndpoint.Network
        val current = decodeNetwork(auth.metricRequest(sessionId, endpoint), name)
        val index = current.selected?.index ?: return@poll current
        currentCoroutineContext().ensureActive()
        val data = auth.metricRequest(sessionId, endpoint, range, index)
        val (end, samples) = decodeNetworkHistory(data, range, index)
        // A delayed history request can outlive the inventory sample.
        require(end in requireNotNull(current.at)..current.at.plusSeconds(10))
        current.copy(history = samples, historyEnd = end)
    }

    suspend fun observeCpu(sessionId: String, ranges: Flow<MonitorRange?>) = observe(
        sessionId, ranges, MetricEndpoint.Cpu, cpuState, CpuUiState(),
        { CpuUiState(current = it.current) }, ::decodeCpu, ::decodeHistory,
        { reading, history -> CpuUiState(reading, history?.second.orEmpty(), history?.first, loading = false) },
        { CpuUiState(loading = false, error = it) },
    )

    suspend fun observeMemory(sessionId: String, ranges: Flow<MonitorRange?>) = observe(
        sessionId, ranges, MetricEndpoint.Memory, memoryState, MemoryUiState(),
        { MemoryUiState(current = it.current) }, ::decodeMemory, ::decodeMemoryHistory,
        { reading, history -> MemoryUiState(reading, history?.second.orEmpty(), history?.first, loading = false) },
        { MemoryUiState(loading = false, error = it) },
    )

    private suspend fun <State, Reading, Point> observe(
        sessionId: String, ranges: Flow<MonitorRange?>, endpoint: MetricEndpoint,
        state: MutableStateFlow<State>, empty: State, loading: (State) -> State,
        decode: (JSONObject) -> Reading,
        history: (JSONObject, MonitorRange) -> Pair<Instant, List<Point>>,
        ready: (Reading, Pair<Instant, List<Point>>?) -> State,
        failed: (String) -> State,
    ) = poll(ranges, state, empty, if (endpoint == MetricEndpoint.Cpu) "CPU" else "Memory",
        { value, _ -> loading(value) }, failed,
    ) { range ->
        val current = decode(auth.metricRequest(sessionId, endpoint))
        currentCoroutineContext().ensureActive()
        ready(current, range?.let { history(auth.metricRequest(sessionId, endpoint, it), it) })
    }

    private suspend fun <Request, State> poll(
        requests: Flow<Request>, state: MutableStateFlow<State>, empty: State, label: String,
        loading: (State, Request) -> State, failed: (String) -> State, fetch: suspend (Request) -> State,
    ) {
        try {
            requests.collectLatest { request ->
                state.value = loading(state.value, request)
                while (true) {
                    try {
                        val next = fetch(request)
                        currentCoroutineContext().ensureActive()
                        if (!auth.hasCurrentAccess()) return@collectLatest
                        state.value = next
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        state.value = failed(when ((failure as? ApiFailure)?.status) {
                            404 -> "$label monitoring requires an updated Nexora server."
                            503 -> "$label readings unavailable"
                            else -> "$label readings unavailable · Retrying"
                        })
                    }
                    delay(3_000)
                }
            }
        } finally {
            state.value = empty
        }
    }
}
