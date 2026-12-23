package io.nexora.mock

import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.MetricEndpoint
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.auth.Pairing
import io.nexora.mock.monitoring.HistoryRequest
import io.nexora.mock.monitoring.HistoryWindow
import io.nexora.mock.monitoring.MonitorRange
import io.nexora.mock.system.ServicesUi
import io.nexora.mock.system.decodeServices
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** The activity's ViewModel retains one verified server and session in memory. */
internal class ServerMetrics(private val auth: PairedAuthRepository) {
    private var active: MetricSession? = null

    fun forSession(id: String, pairing: Pairing): MetricSession =
        active?.takeIf { it.id == id && it.pairing == pairing } ?: MetricSession(id, pairing,
            fetch = { endpoint, range, index, device -> auth.metricRequest(id, endpoint, range, index, device) },
            fetchHistory = { endpoint, request, index, device, since ->
                auth.metricRequest(id, endpoint, request.range, index, device, request.end, since)
            },
            fetchServices = { auth.serviceInventory(id) },
            sendServiceAction = { unit, action -> auth.serviceAction(id, unit, action) },
        ).also { active = it }

    fun retainOnly(id: String?) {
        if (active?.id != id) active = null
    }

    fun cachedReadings(id: String): List<OfflineReading> =
        active?.takeIf { it.id == id }?.offlineReadings().orEmpty()
}

internal enum class RefreshMetric { Cpu, Memory, Network, Services }

private class MetricRefresh {
    val pending = MutableStateFlow<CompletableDeferred<Unit>?>(null)

    suspend fun request() {
        val done = CompletableDeferred<Unit>()
        if (!pending.compareAndSet(null, done)) return
        try {
            withTimeoutOrNull(15_000) { done.await() }
        } finally {
            pending.compareAndSet(done, null)
        }
    }

    fun complete(done: CompletableDeferred<Unit>?) {
        if (done != null && pending.compareAndSet(done, null)) done.complete(Unit)
    }

    suspend fun waitForNext(wait: Long) {
        withTimeoutOrNull(wait) { pending.first { it != null } }
    }
}

internal data class OfflineReading(val label: String, val value: String, val at: Instant)

/** There is one sequential polling loop per visible resource, with no background fetches. */
internal class MetricSession(
    val id: String,
    val pairing: Pairing,
    private val fetch: suspend (MetricEndpoint, MonitorRange?, Int?, String?) -> JSONObject,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val fetchServices: suspend () -> JSONObject = { error("Services unavailable") },
    private val sendServiceAction: suspend (String, String) -> Unit = { _, _ -> error("Service actions unavailable") },
    private val fetchHistory: suspend (MetricEndpoint, HistoryRequest, Int?, String?, Instant?) -> JSONObject =
        { endpoint, request, index, device, _ -> fetch(endpoint, request.range, index, device) },
) {
    private val cpuState = MutableStateFlow(CpuUiState())
    val cpu = cpuState.asStateFlow()
    private val memoryState = MutableStateFlow(MemoryUiState())
    val memory = memoryState.asStateFlow()
    private val networkState = MutableStateFlow(NetworkUiState())
    val network = networkState.asStateFlow()
    private val storageState = MutableStateFlow(StorageUiState())
    val storage = storageState.asStateFlow()
    private val serviceState = MutableStateFlow(ServicesUi())
    val services = serviceState.asStateFlow()
    private val serviceRevision = MutableStateFlow(0L)
    private val refreshSignals = RefreshMetric.entries.associateWith { MetricRefresh() }

    suspend fun refresh(metric: RefreshMetric) = refreshSignals.getValue(metric).request()

    suspend fun observeServices() = poll(serviceRevision, "Services", refreshSignals[RefreshMetric.Services]) { _, error ->
        serviceState.value = if (error == null) {
            val units = decodeServices(fetchServices())
            currentCoroutineContext().ensureActive()
            ServicesUi(units = units, loading = false)
        } else serviceState.value.copy(loading = false, error = error)
        SERVICES_INTERVAL
    }

    suspend fun serviceAction(unit: String, action: String) {
        try {
            sendServiceAction(unit, action)
        } finally {
            serviceRevision.update { it + 1 }
        }
    }

    private val cpuNow = MetricCache<Unit, CpuReading>(1, now)
    private val memoryNow = MetricCache<Unit, MemoryReading>(1, now)
    private val networkNow = MetricCache<Unit, NetworkUiState>(1, now)
    private val storageNow = MetricCache<Unit, StorageUiState>(1, now)
    private val cpuSeries = MetricCache<HistoryRequest, MetricHistory<CpuSample>>(12, now)
    private val memorySeries = MetricCache<HistoryRequest, MetricHistory<MemorySample>>(12, now)
    private val networkSeries = MetricCache<Triple<String, Int, HistoryRequest>, MetricHistory<NetworkSample>>(16, now)
    private val storageSeries = MetricCache<Pair<String, HistoryRequest>, MetricHistory<StorageSample>>(12, now)

    fun offlineReadings(): List<OfflineReading> = buildList {
        cpuNow[Unit]?.let { it.usagePercent?.let { used ->
            add(OfflineReading("CPU", io.nexora.mock.monitoring.percent(used), it.at))
        } }
        memoryNow[Unit]?.let { it.usedBytes?.let { used ->
            add(OfflineReading("RAM used", io.nexora.mock.design.formatBytes(used), it.at))
        } }
    }

    suspend fun observeCpu(requests: Flow<Pair<MonitorRange?, Long>>) =
        observeCpuWindow(requests.map { (range, interval) -> range?.let(::HistoryRequest) to interval })

    fun expireStorageInventory() = storageNow.expire(Unit)

    fun refreshTemperature(request: HistoryRequest) {
        cpuNow.expire(Unit)
        cpuSeries.expire(request)
        storageNow.expire(Unit)
    }

    suspend fun observeCpuWindow(requests: Flow<Pair<HistoryRequest?, Long>>) =
        poll(requests, "CPU", refreshSignals[RefreshMetric.Cpu], onManual = { (request, _) ->
            cpuNow.expire(Unit)
            request?.let(cpuSeries::expire)
        }) { (request, interval), error ->
            fun publish(issue: String?) {
                val current = cpuNow[Unit]
                val history = request?.let { cpuSeries[it] }
                cpuState.value = CpuUiState(current, history?.points.orEmpty(), history?.end,
                    loading = current == null && issue == null, error = issue, historyWindow = history?.windowFor(request), historyRequest = request)
            }
            publish(error ?: cpuState.value.error ?: cpuNow.stale(Unit, interval, "CPU"))
            if (error != null) return@poll interval
            cpuNow.refresh(Unit, interval) { decodeCpu(fetch(MetricEndpoint.Cpu, null, null, null)) }
            publish(null)
            val period = maxOf(interval, HISTORY_INTERVAL)
            if (request != null) history(cpuSeries, request, request, period, CpuSample::at) { window, since ->
                val raw = fetchHistory(MetricEndpoint.Cpu, window, null, null, since)
                decodeMetricHistory(raw, window, decodeHistory(raw, window.range).second)
            }
            publish(null)
            val currentDue = cpuNow.remaining(Unit, interval)
            if (request == null) currentDue else minOf(currentDue, cpuSeries.remaining(request, historyTtl(request, period)))
        }

    suspend fun observeMemoryWindow(requests: Flow<HistoryRequest?>) = poll(requests, "Memory", refreshSignals[RefreshMetric.Memory], onManual = { request ->
        memoryNow.expire(Unit)
        request?.let(memorySeries::expire)
    }) { request, error ->
        fun publish(issue: String?) {
            val current = memoryNow[Unit]
            val history = request?.let { memorySeries[it] }
            memoryState.value = MemoryUiState(current, history?.points.orEmpty(), history?.end,
                loading = current == null && issue == null, error = issue, historyWindow = history?.windowFor(request), historyRequest = request)
        }
        publish(error ?: memoryState.value.error ?: memoryNow.stale(Unit, CURRENT_INTERVAL, "Memory"))
        if (error != null) return@poll CURRENT_INTERVAL
        memoryNow.refresh(Unit, CURRENT_INTERVAL) { decodeMemory(fetch(MetricEndpoint.Memory, null, null, null)) }
        publish(null)
        if (request != null) history(memorySeries, request, request, HISTORY_INTERVAL, MemorySample::at) { window, since ->
            val raw = fetchHistory(MetricEndpoint.Memory, window, null, null, since)
            decodeMetricHistory(raw, window, decodeMemoryHistory(raw, window.range).second)
        }
        publish(null)
        val currentDue = memoryNow.remaining(Unit, CURRENT_INTERVAL)
        if (request == null) currentDue else minOf(currentDue, memorySeries.remaining(request, historyTtl(request, HISTORY_INTERVAL)))
    }

    suspend fun observeNetwork(requests: Flow<Pair<MonitorRange, String>>) =
        observeNetworkWindow(requests.map { (range, name) -> HistoryRequest(range) to name })

    suspend fun observeNetworkWindow(requests: Flow<Pair<HistoryRequest, String>>) = poll(requests, "Network", refreshSignals[RefreshMetric.Network], onManual = { (request, name) ->
        networkNow[Unit]?.let { state ->
            val selected = if (name.isEmpty()) state.selected else state.interfaces.singleOrNull { it.name == name }
            selected?.let { networkSeries.expire(Triple(it.name, it.index, request)) }
        }
        networkNow.expire(Unit)
    }) { (request, name), error ->
        fun publish(issue: String?): NetworkNic? {
            val raw = networkNow[Unit]
            val selected = raw?.let { state ->
                if (name.isEmpty()) state.selected else state.interfaces.singleOrNull { it.name == name }
            }
            val history = selected?.let { networkSeries[Triple(it.name, it.index, request)] }
            networkState.value = raw?.copy(selected = selected, history = history?.points.orEmpty(),
                historyEnd = history?.end, historyWindow = history?.windowFor(request), historyRequest = request, error = issue ?: if (selected == null) {
                    if (name.isEmpty()) raw.error else "Selected interface unavailable · Choose another interface"
                } else null)
                ?: NetworkUiState(loading = issue == null, error = issue)
            return selected
        }
        publish(error ?: networkState.value.error?.takeIf { it.startsWith("Network refresh") }
            ?: networkNow.stale(Unit, CURRENT_INTERVAL, "Network"))
        if (error != null) return@poll CURRENT_INTERVAL
        networkNow.refresh(Unit, CURRENT_INTERVAL) { decodeNetwork(fetch(MetricEndpoint.Network, null, null, null), "") }
        val historyKey = publish(null)?.let { nic -> Triple(nic.name, nic.index, request) }
        if (historyKey != null) {
            history(networkSeries, historyKey, request, HISTORY_INTERVAL, NetworkSample::at) { window, since ->
                val index = historyKey.second
                val raw = fetchHistory(MetricEndpoint.Network, window, index, null, since)
                decodeMetricHistory(raw, window, decodeNetworkHistory(raw, window.range, index).second)
            }
        }
        publish(null)
        val currentDue = networkNow.remaining(Unit, CURRENT_INTERVAL)
        if (historyKey == null) currentDue else minOf(currentDue, networkSeries.remaining(historyKey, historyTtl(request, HISTORY_INTERVAL)))
    }

    suspend fun observeStorageWindows(selections: Flow<Pair<String?, HistoryRequest>>, onInventoryResult: () -> Unit = {}) =
        poll(selections, "Storage") { (selection, request), error ->
            val key = selection?.let { it to request }
            fun publish(issue: String?): Boolean {
                val current = storageNow[Unit]
                val canGraph = selection != null && current?.hasPerformance(selection) == true
                val history = key?.takeIf { canGraph }?.let { storageSeries[it] }
                storageState.value = current?.copy(historyId = selection.takeIf { history != null },
                    history = history?.points.orEmpty(), error = issue, historyWindow = history?.windowFor(request), historyRequest = request)
                    ?: StorageUiState(loading = issue == null, error = issue)
                return canGraph
            }
            publish(error ?: storageState.value.error ?: storageNow.stale(Unit, STORAGE_INTERVAL, "Storage"))
            if (error != null) {
                onInventoryResult()
                return@poll STORAGE_INTERVAL
            }
            storageNow.refresh(Unit, STORAGE_INTERVAL) { decodeStorage(fetch(MetricEndpoint.Storage, null, null, null)) }
            val canGraph = publish(null)
            onInventoryResult()
            if (canGraph && key != null) {
                history(storageSeries, key, request, STORAGE_HISTORY_INTERVAL, StorageSample::at) { window, since ->
                    val raw = fetchHistory(MetricEndpoint.Storage, window, null, key.first, since)
                    decodeMetricHistory(raw, window, decodeStorageHistory(raw, window.range, key.first))
                }
            }
            publish(null)
            val inventoryDue = storageNow.remaining(Unit, STORAGE_INTERVAL)
            if (key == null || storageNow[Unit]?.hasPerformance(key.first) != true) inventoryDue
            else minOf(inventoryDue, storageSeries.remaining(key, historyTtl(request, STORAGE_HISTORY_INTERVAL)))
        }

    private suspend fun <K, T> history(
        cache: MetricCache<K, MetricHistory<T>>, key: K, window: HistoryRequest, interval: Long,
        timestamp: (T) -> Instant, request: suspend (HistoryRequest, Instant?) -> MetricHistory<T>,
    ) {
        val refreshRecent = cache.age(key) in 0..45_000
        cache.refresh(key, historyTtl(window, interval)) {
            val old = cache[key]
            if (window.end != null || old == null || old.points.isEmpty() || !refreshRecent) {
                request(window, null)
            } else if (old.window == null) {
                if (window.range == MonitorRange.Minute) request(window, null)
                else appendHistory(old, request(HistoryRequest(MonitorRange.Minute), null), window.range, timestamp)
                    ?: request(window, null)
            } else {
                val since = old.end.minusMillis(old.window.intervalMs * 2)
                mergeHistory(old, request(window, since), since, timestamp) ?: request(window, null)
            }
        }
    }

    private fun historyTtl(request: HistoryRequest, interval: Long) =
        if (request.end == null) interval else HISTORICAL_INTERVAL

    private suspend fun <Request> poll(
        requests: Flow<Request>,
        label: String,
        manual: MetricRefresh? = null,
        onManual: (Request) -> Unit = {},
        update: suspend (Request, String?) -> Long,
    ) = requests.collectLatest { request ->
        var retry = 3_000L
        while (true) {
            val refreshing = manual?.pending?.value
            if (refreshing != null) onManual(request)
            val wait = try {
                update(request, null).also { retry = 3_000L }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                val issue = when ((failure as? ApiFailure)?.status) {
                    401 -> return@collectLatest
                    404 -> "$label refresh requires an updated Nexora server"
                    else -> "$label refresh unavailable"
                }
                update(request, issue)
                retry.also { retry = (retry * 2).coerceAtMost(30_000L) }
            }
            if (manual == null) {
                delay(wait)
            } else {
                manual.complete(refreshing)
                manual.waitForNext(wait)
            }
        }
    }

    private companion object {
        const val CURRENT_INTERVAL = 3_000L
        const val HISTORY_INTERVAL = 6_000L
        const val HISTORICAL_INTERVAL = 300_000L
        const val SERVICES_INTERVAL = 7_000L
        const val STORAGE_INTERVAL = 30_000L
        const val STORAGE_HISTORY_INTERVAL = 9_000L
    }
}

internal class MetricCache<K, V>(private val capacity: Int, private val now: () -> Long) {
    private data class Entry<V>(val value: V, val at: Long)
    private val values = LinkedHashMap<K, Entry<V>>(capacity, .75f, true)

    operator fun get(key: K): V? = values[key]?.value
    fun age(key: K): Long = values[key]?.let { if (it.at == Long.MIN_VALUE) Long.MAX_VALUE else now() - it.at }
        ?: Long.MAX_VALUE
    fun expire(key: K) { values[key]?.let { values[key] = Entry(it.value, Long.MIN_VALUE) } }
    fun remaining(key: K, ttl: Long): Long = (ttl - age(key)).coerceIn(1L, ttl)
    fun stale(key: K, ttl: Long, label: String): String? =
        "$label refresh pending · Cached data".takeIf { key in values && age(key) > maxOf(10_000L, 2 * ttl) }

    suspend fun refresh(key: K, ttl: Long, fetch: suspend () -> V) {
        if (age(key) in 0 until ttl) return
        val result = fetch()
        currentCoroutineContext().ensureActive()
        values[key] = Entry(result, now())
        if (values.size > capacity) values.remove(values.keys.first())
    }
}

internal data class MetricHistory<T>(val end: Instant, val points: List<T>, val window: HistoryWindow? = null) {
    fun windowFor(request: HistoryRequest?): HistoryWindow? = window ?: request?.range?.let { range ->
        HistoryWindow(end.minusSeconds(range.seconds), end, earliest = null, intervalMs = maxOf(3_000, range.intervalMs))
    }
}

private fun <T> decodeMetricHistory(raw: JSONObject, request: HistoryRequest, points: List<T>): MetricHistory<T> {
    val window = historyWindow(raw, request.range)
    require(request.end == null || request.end == window.end)
    return MetricHistory(window.end, points, window.takeIf { raw.has("window_start_ms") })
}

internal fun <T> mergeHistory(
    previous: MetricHistory<T>, tail: MetricHistory<T>, since: Instant, at: (T) -> Instant,
): MetricHistory<T>? {
    val window = tail.window ?: return null
    if (tail.end < previous.end || previous.window?.intervalMs != window.intervalMs) return null
    val earliest = window.earliest ?: return null
    val interval = window.intervalMs
    val bucketStart = since.toEpochMilli().let { it - Math.floorMod(it, interval) }
    val boundary = maxOf(window.start, Instant.ofEpochMilli(bucketStart))
    // The first tail bucket before the boundary only provides context for gap detection.
    val retained = previous.points.filter { at(it) in window.bounds && at(it) >= earliest && at(it) < boundary }
    val replacements = tail.points.filter { at(it) >= boundary }
    val points = retained + replacements
    return tail.copy(points = points).takeIf { points.size <= 420 }
}

/** The overlapping tail proves continuity and supplies original samples, including null gaps. */
internal fun <T> appendHistory(
    previous: MetricHistory<T>, tail: MetricHistory<T>, range: MonitorRange, at: (T) -> Instant,
): MetricHistory<T>? {
    if (tail.end < previous.end || tail.points.isEmpty()) return null
    val overlap = tail.points.first()
    val first = at(overlap)
    val oldIndex = previous.points.binarySearchBy(first, selector = at)
    // Downsampled windows may lack the first tail point. One common reading still proves
    // there is no gap between the cached window and the server's newest samples.
    if (oldIndex < 0 || previous.points[oldIndex] != overlap) {
        val oldEnd = previous.points.lastOrNull() ?: return null
        val index = tail.points.binarySearchBy(at(oldEnd), selector = at)
        if (index < 0 || tail.points[index] != oldEnd) return null
    }
    val start = tail.end.minusSeconds(range.seconds)
    val points = previous.points.filter { at(it) >= start && at(it) < first } + tail.points
    return if (points.size <= 420) MetricHistory(tail.end, points) else null
}
