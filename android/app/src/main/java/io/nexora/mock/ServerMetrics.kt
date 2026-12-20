package io.nexora.mock

import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.MetricEndpoint
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.auth.Pairing
import io.nexora.mock.extras.ProcessesUi
import io.nexora.mock.extras.decodeProcesses
import io.nexora.mock.monitoring.MonitorRange
import io.nexora.mock.system.ServicesUi
import io.nexora.mock.system.decodeServices
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** The activity's ViewModel retains one verified server and session in memory. */
internal class ServerMetrics(private val auth: PairedAuthRepository) {
    private var active: MetricSession? = null

    fun forSession(id: String, pairing: Pairing): MetricSession =
        active?.takeIf { it.id == id && it.pairing == pairing } ?: MetricSession(id, pairing,
            fetch = { endpoint, range, index, device -> auth.metricRequest(id, endpoint, range, index, device) },
            fetchServices = { auth.serviceInventory(id) },
            fetchProcesses = { auth.processInventory(id) },
            sendServiceAction = { unit, action -> auth.serviceAction(id, unit, action) },
        ).also { active = it }

    fun retainOnly(id: String?) {
        if (active?.id != id) active = null
    }

    fun cachedReadings(id: String): List<OfflineReading> =
        active?.takeIf { it.id == id }?.offlineReadings().orEmpty()
}

internal data class OfflineReading(val label: String, val value: String, val at: Instant)

/** There is one sequential polling loop per visible resource, with no background fetches. */
internal class MetricSession(
    val id: String,
    val pairing: Pairing,
    private val fetch: suspend (MetricEndpoint, MonitorRange?, Int?, String?) -> JSONObject,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val fetchServices: suspend () -> JSONObject = { error("Services unavailable") },
    private val fetchProcesses: suspend () -> JSONObject = { error("Processes unavailable") },
    private val sendServiceAction: suspend (String, String) -> Unit = { _, _ -> error("Service actions unavailable") },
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
    private val processRevision = MutableStateFlow(0L)
    fun refreshProcesses() = processRevision.update { it + 1 }
    private val processState = MutableStateFlow(ProcessesUi())
    val processes = processState.asStateFlow()

    suspend fun observeServices() = poll(serviceRevision, "Services") { _, error ->
        serviceState.value = if (error == null) {
            val units = decodeServices(fetchServices())
            currentCoroutineContext().ensureActive()
            ServicesUi(units = units, loading = false)
        } else ServicesUi(loading = false, error = error)
        SERVICES_INTERVAL
    }

    suspend fun observeProcesses() = poll(processRevision, "Processes") { _, error ->
        processState.value = if (error == null) {
            val processes = decodeProcesses(fetchProcesses())
            currentCoroutineContext().ensureActive()
            processes
        } else processState.value.copy(loading = false, error = error)
        CURRENT_INTERVAL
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
    private val cpuSeries = MetricCache<MonitorRange, MetricHistory<CpuSample>>(5, now)
    private val memorySeries = MetricCache<MonitorRange, MetricHistory<MemorySample>>(5, now)
    private val networkSeries = MetricCache<Triple<String, Int, MonitorRange>, MetricHistory<NetworkSample>>(12, now)
    private val storageSeries = MetricCache<String, MetricHistory<StorageSample>>(12, now)

    fun offlineReadings(): List<OfflineReading> = buildList {
        cpuNow[Unit]?.let { it.usagePercent?.let { used ->
            add(OfflineReading("CPU", io.nexora.mock.monitoring.percent(used), it.at))
        } }
        memoryNow[Unit]?.let { it.usedBytes?.let { used ->
            add(OfflineReading("RAM used", io.nexora.mock.design.formatBytes(used), it.at))
        } }
    }

    suspend fun observeCpu(requests: Flow<Pair<MonitorRange?, Long>>) = poll(requests, "CPU") { (range, interval), error ->
        fun publish(issue: String?) {
            val current = cpuNow[Unit]
            val history = range?.let { cpuSeries[it] }
            cpuState.value = CpuUiState(current, history?.points.orEmpty(), history?.end,
                loading = current == null && issue == null, error = issue)
        }
        publish(error ?: cpuState.value.error ?: cpuNow.stale(Unit, interval, "CPU"))
        if (error != null) return@poll interval
        cpuNow.refresh(Unit, interval) { decodeCpu(fetch(MetricEndpoint.Cpu, null, null, null)) }
        publish(null)
        if (range != null) history(cpuSeries, range, range, maxOf(interval, HISTORY_INTERVAL), CpuSample::at) {
            val (end, points) = decodeHistory(fetch(MetricEndpoint.Cpu, it, null, null), it)
            MetricHistory(end, points)
        }
        publish(null)
        val currentDue = cpuNow.remaining(Unit, interval)
        if (range == null) currentDue else minOf(currentDue, cpuSeries.remaining(range, maxOf(interval, HISTORY_INTERVAL)))
    }

    suspend fun observeMemory(requests: Flow<MonitorRange?>) = poll(requests, "Memory") { range, error ->
        fun publish(issue: String?) {
            val current = memoryNow[Unit]
            val history = range?.let { memorySeries[it] }
            memoryState.value = MemoryUiState(current, history?.points.orEmpty(), history?.end,
                loading = current == null && issue == null, error = issue)
        }
        publish(error ?: memoryState.value.error ?: memoryNow.stale(Unit, CURRENT_INTERVAL, "Memory"))
        if (error != null) return@poll CURRENT_INTERVAL
        memoryNow.refresh(Unit, CURRENT_INTERVAL) { decodeMemory(fetch(MetricEndpoint.Memory, null, null, null)) }
        publish(null)
        if (range != null) history(memorySeries, range, range, HISTORY_INTERVAL, MemorySample::at) {
            val (end, points) = decodeMemoryHistory(fetch(MetricEndpoint.Memory, it, null, null), it)
            MetricHistory(end, points)
        }
        publish(null)
        val currentDue = memoryNow.remaining(Unit, CURRENT_INTERVAL)
        if (range == null) currentDue else minOf(currentDue, memorySeries.remaining(range, HISTORY_INTERVAL))
    }

    suspend fun observeNetwork(requests: Flow<Pair<MonitorRange, String>>) = poll(requests, "Network") { (range, name), error ->
        fun publish(issue: String?): NetworkNic? {
            val raw = networkNow[Unit]
            val selected = raw?.let { state ->
                if (name.isEmpty()) state.selected else state.interfaces.singleOrNull { it.name == name }
            }
            val history = selected?.let { networkSeries[Triple(it.name, it.index, range)] }
            networkState.value = raw?.copy(selected = selected, history = history?.points.orEmpty(),
                historyEnd = history?.end, error = issue ?: if (selected == null) {
                    if (name.isEmpty()) raw.error else "Selected interface unavailable · Choose another interface"
                } else null)
                ?: NetworkUiState(loading = issue == null, error = issue)
            return selected
        }
        publish(error ?: networkState.value.error?.takeIf { it.startsWith("Network refresh") }
            ?: networkNow.stale(Unit, CURRENT_INTERVAL, "Network"))
        if (error != null) return@poll CURRENT_INTERVAL
        networkNow.refresh(Unit, CURRENT_INTERVAL) { decodeNetwork(fetch(MetricEndpoint.Network, null, null, null), "") }
        val historyKey = publish(null)?.let { nic -> Triple(nic.name, nic.index, range) }
        if (historyKey != null) {
            history(networkSeries, historyKey, range, HISTORY_INTERVAL, NetworkSample::at) {
                val index = historyKey.second
                val (end, points) = decodeNetworkHistory(fetch(MetricEndpoint.Network, it, index, null), it, index)
                val currentAt = requireNotNull(networkNow[Unit]?.at)
                require(end in currentAt..currentAt.plusSeconds(10))
                MetricHistory(end, points)
            }
        }
        publish(null)
        val currentDue = networkNow.remaining(Unit, CURRENT_INTERVAL)
        if (historyKey == null) currentDue else minOf(currentDue, networkSeries.remaining(historyKey, HISTORY_INTERVAL))
    }

    suspend fun observeStorage(selections: Flow<String?>) = poll(selections, "Storage") { selection, error ->
        fun publish(issue: String?): Boolean {
            val current = storageNow[Unit]
            val canGraph = selection != null && current?.hasPerformance(selection) == true
            val history = selection?.takeIf { canGraph }?.let { storageSeries[it] }
            storageState.value = current?.copy(historyId = selection.takeIf { history != null },
                history = history?.points.orEmpty(), error = issue) ?: StorageUiState(loading = issue == null, error = issue)
            return canGraph
        }
        publish(error ?: storageState.value.error ?: storageNow.stale(Unit, STORAGE_INTERVAL, "Storage"))
        if (error != null) return@poll STORAGE_INTERVAL
        storageNow.refresh(Unit, STORAGE_INTERVAL) { decodeStorage(fetch(MetricEndpoint.Storage, null, null, null)) }
        if (publish(null) && selection != null) {
            history(storageSeries, selection, MonitorRange.FifteenMinutes, STORAGE_HISTORY_INTERVAL, StorageSample::at) {
                val response = fetch(MetricEndpoint.Storage, it, null, selection)
                MetricHistory(response.timestamp(), decodeStorageHistory(response, it, selection))
            }
        }
        publish(null)
        val inventoryDue = storageNow.remaining(Unit, STORAGE_INTERVAL)
        if (selection == null || storageNow[Unit]?.hasPerformance(selection) != true) inventoryDue
        else minOf(inventoryDue, storageSeries.remaining(selection, STORAGE_HISTORY_INTERVAL))
    }

    private suspend fun <K, T> history(
        cache: MetricCache<K, MetricHistory<T>>, key: K, range: MonitorRange, interval: Long,
        timestamp: (T) -> Instant, request: suspend (MonitorRange) -> MetricHistory<T>,
    ) {
        val allowTail = range != MonitorRange.Minute && cache.age(key) in 0..45_000
        cache.refresh(key, interval) {
            val old = cache[key]
            if (allowTail && old != null && old.points.isNotEmpty()) {
                appendHistory(old, request(MonitorRange.Minute), range, timestamp) ?: request(range)
            } else request(range)
        }
    }

    private suspend fun <Request> poll(
        requests: Flow<Request>, label: String, update: suspend (Request, String?) -> Long,
    ) = requests.collectLatest { request ->
        var retry = 3_000L
        while (true) {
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
            delay(wait)
        }
    }

    private companion object {
        const val CURRENT_INTERVAL = 3_000L
        const val HISTORY_INTERVAL = 6_000L
        const val SERVICES_INTERVAL = 7_000L
        const val STORAGE_INTERVAL = 30_000L
        const val STORAGE_HISTORY_INTERVAL = 9_000L
    }
}

internal class MetricCache<K, V>(private val capacity: Int, private val now: () -> Long) {
    private data class Entry<V>(val value: V, val at: Long)
    private val values = LinkedHashMap<K, Entry<V>>(capacity, .75f, true)

    operator fun get(key: K): V? = values[key]?.value
    fun age(key: K): Long = values[key]?.let { now() - it.at } ?: Long.MAX_VALUE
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

internal data class MetricHistory<T>(val end: Instant, val points: List<T>)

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
