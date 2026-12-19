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
    ) {
        val label = if (endpoint == MetricEndpoint.Cpu) "CPU" else "Memory"
        try {
            ranges.collectLatest { range ->
                state.value = loading(state.value)
                while (true) {
                    try {
                        val current = decode(auth.metricRequest(sessionId, endpoint))
                        currentCoroutineContext().ensureActive()
                        val points = range?.let { history(auth.metricRequest(sessionId, endpoint, it), it) }
                        currentCoroutineContext().ensureActive()
                        if (!auth.hasCurrentAccess()) return@collectLatest
                        state.value = ready(current, points)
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
