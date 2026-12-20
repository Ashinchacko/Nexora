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
import kotlinx.coroutines.flow.flowOf
import org.json.JSONObject

/** One lifecycle collector per visible metric, independent of how many cards consume it. */
internal class ServerMetrics(private val auth: PairedAuthRepository) {
    private val cpuState = MutableStateFlow(CpuUiState())
    val cpu = cpuState.asStateFlow()
    private val memoryState = MutableStateFlow(MemoryUiState())
    val memory = memoryState.asStateFlow()

    private val networkState = MutableStateFlow(NetworkUiState())
    val network = networkState.asStateFlow()
    private val storageState = MutableStateFlow<StorageUiState>(StorageUiState.Loading)
    val storage = storageState.asStateFlow()
    private val storageDetailState = MutableStateFlow(StorageDetailUiState())
    val storageDetail = storageDetailState.asStateFlow()

    suspend fun observeStorage(sessionId: String) {
        var lastTimestamp = 0L
        var lastChange = System.nanoTime()
        poll(flowOf(Unit), storageState, StorageUiState.Loading, "Storage",
            { _, _ -> StorageUiState.Loading }, { StorageUiState.Unavailable(it) }, intervalMs = 5_000,
        ) {
            val snapshot = decodeStorage(auth.storageInventory(sessionId))
            val now = System.nanoTime()
            if (snapshot.timestampMs != lastTimestamp) {
                lastTimestamp = snapshot.timestampMs
                lastChange = now
            } else if (now - lastChange > 15_000_000_000L) {
                throw ApiFailure(503, "Storage samples are stale.")
            }
            StorageUiState.Ready(snapshot)
        }
    }

    suspend fun observeStorageDetail(sessionId: String, requests: Flow<StorageDetailRequest>) = poll(
        requests, storageDetailState, StorageDetailUiState(), "Storage",
        { _, request -> StorageDetailUiState(request) },
        { StorageDetailUiState() }, intervalMs = 5_000,
    ) { request ->
        val snapshot = (storage.value as? StorageUiState.Ready)?.snapshot ?: return@poll StorageDetailUiState(request)
        val detail = snapshot.device(request.id) ?: return@poll StorageDetailUiState(request)
        val performance = request.performanceId?.let(snapshot::device)
        val history = performance?.let { drive ->
            detailIfAvailable {
                decodeStorageHistory(auth.storageHistory(sessionId, drive.id, drive.kind == "md", request.range),
                    drive.id, request.range).takeIf { it.timestampMs in (snapshot.timestampMs - 15_000)..(snapshot.timestampMs + 15_000) }
            }
        }
        val activity = detailIfAvailable {
            decodeStorageActivity(auth.storageActivity(sessionId, detail.id, request.array))
        }
        StorageDetailUiState(request, history, activity)
    }

    private suspend fun <T> detailIfAvailable(fetch: suspend () -> T): T? = try {
        fetch()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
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
        loading: (State, Request) -> State, failed: (String) -> State, intervalMs: Long = 3_000, fetch: suspend (Request) -> State,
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
                    delay(intervalMs)
                }
            }
        } finally {
            state.value = empty
        }
    }
}
