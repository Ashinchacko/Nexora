package io.nexora.mock.telemetry

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.json.JSONObject

internal enum class Freshness { FRESH, STALE, UNAVAILABLE }
internal data class Observation<T>(val state: Freshness, val observedAt: Instant?, val reason: String?, val value: T?)
internal data class Capability(val state: String, val reason: String?, val targetSeconds: Long?, val staleSeconds: Long?)
internal data class Capabilities(val serverId: UUID, val metrics: Map<String, Capability>)
internal data class Host(
    val name: String, val os: String, val kernelRelease: String, val cpuModel: String?,
    val physicalCores: Long?, val logicalCpus: Long?, val bootedAt: Instant?, val uptimeSeconds: Long?
)
internal data class Core(val id: String, val utilizationPercent: Double?)
internal data class Load(val oneMinute: Double, val fiveMinutes: Double, val fifteenMinutes: Double)
internal data class Cpu(
    val utilizationPercent: Double, val windowSeconds: Double, val logicalCpus: List<Core>,
    val frequencyMhz: Double?, val loadAverage: Load?
)
internal data class Memory(
    val totalBytes: Long?, val usedBytes: Long?, val availableBytes: Long?,
    val freeBytes: Long?, val cacheBytes: Long?, val buffersBytes: Long?
)
internal data class Swap(val totalBytes: Long?, val usedBytes: Long?)
internal data class Sensor(val id: String, val label: String, val celsius: Double?, val isPrimary: Boolean)
internal data class Link(
    val id: String, val name: String, val kind: String, val up: Boolean, val addresses: List<String>?,
    val speedMbps: Double?, val rxTotalBytes: Long?, val txTotalBytes: Long?,
    val rxBytesPerSecond: Double?, val txBytesPerSecond: Double?, val windowSeconds: Double?
)
internal data class Volume(
    val id: String, val label: String, val filesystemType: String,
    val totalBytes: Long?, val usedBytes: Long?, val availableBytes: Long?, val reservedBytes: Long?
)
internal data class Storage(val volumes: List<Volume>, val unallocatedBytes: Long?)
internal data class Disk(
    val id: String, val label: String, val readBytesPerSecond: Double?,
    val writeBytesPerSecond: Double?, val windowSeconds: Double?
)

internal data class Latest(
    val serverId: UUID, val bootId: String, val servedAt: Instant, val host: Host,
    val cpu: Observation<Cpu>, val memory: Observation<Memory>, val swap: Observation<Swap>,
    val temperature: Observation<List<Sensor>>, val network: Observation<List<Link>>,
    val storage: Observation<Storage>, val diskIo: Observation<List<Disk>>
) {
    // Caller supplies server time advanced by elapsed monotonic time, never the phone wall clock.
    fun aged(at: Instant, capabilities: Capabilities): Latest {
        require(serverId == capabilities.serverId)
        return ageWhere { family, observed ->
            val limit = capabilities.metrics.getValue(family).staleSeconds
            limit != null && Duration.between(observed, maxOf(servedAt, at)).seconds >= limit
        }
    }

    fun stale() = ageWhere { _, _ -> true }

    private fun ageWhere(expired: (String, Instant) -> Boolean): Latest {
        fun <T> Observation<T>.age(key: String) =
            if (state == Freshness.FRESH && observedAt != null && expired(key, observedAt))
                copy(state = Freshness.STALE, reason = "sample_too_old")
            else this
        return copy(
            cpu = cpu.age("cpu"), memory = memory.age("memory"), swap = swap.age("swap"),
            temperature = temperature.age("temperature"), network = network.age("network"),
            storage = storage.age("storage"), diskIo = diskIo.age("disk_io")
        )
    }
}

private fun JSONObject.nullField(key: String) = get(key) === JSONObject.NULL
private fun JSONObject.text(key: String) = requireNotNull(get(key) as? String).also { require(it.isNotBlank()) }
private fun JSONObject.label(key: String) = if (nullField(key)) null else text(key)
private fun JSONObject.flag(key: String) = requireNotNull(get(key) as? Boolean)
private fun JSONObject.count(key: String, minimum: Long = 0): Long? {
    if (nullField(key)) return null
    val n = get(key)
    require(n is Long || n is Int)
    return (n as Number).toLong().also { require(it >= minimum) }
}
private fun JSONObject.number(key: String): Double =
    requireNotNull(get(key) as? Number).toDouble().also { require(it.isFinite()) }
private fun JSONObject.quantity(key: String): Double? =
    if (nullField(key)) null else number(key).also { require(it >= 0) }
private fun JSONObject.window() = quantity("window_seconds")?.also { require(it > 0) }
private fun JSONObject.percent() = quantity("utilization_percent")?.also { require(it <= 100) }
private fun JSONObject.utc(key: String) = Instant.parse(text(key).also { require(it.endsWith("Z")) })
private fun JSONObject.server() = text("server_id").let { id ->
    UUID.fromString(id).also { require(it.toString().equals(id, true)) }
}

internal fun parseCapabilities(raw: String): Capabilities {
    val root = JSONObject(raw)
    val metrics = root.getJSONObject("metrics")
    val families = listOf("cpu", "memory", "swap", "temperature", "network", "storage", "disk_io")
    return Capabilities(root.server(), families.associateWith { key ->
        with(metrics.getJSONObject(key)) {
            val state = text("state")
            if (state !in setOf("available", "unsupported", "denied", "unavailable"))
                Capability("unavailable", "unknown_state", null, null)
            else Capability(state, label("reason"), count("target_interval_seconds", 1),
                count("stale_after_seconds", 1))
        }
    })
}

private fun <T> JSONObject.items(key: String, map: JSONObject.(String) -> T): List<T> {
    val array = getJSONArray(key)
    val ids = mutableSetOf<String>()
    return List(array.length()) { i ->
        val row = array.getJSONObject(i)
        val id = row.text("id")
        require(ids.add(id))
        row.map(id)
    }
}

private fun <T> JSONObject.observation(key: String, served: Instant, map: JSONObject.() -> T): Observation<T> {
    val item = getJSONObject(key)
    return with(item) {
        when (val state = text("state")) {
            "fresh", "stale" -> {
                val fresh = state == "fresh"
                val reason = label("reason")
                require(if (fresh) reason == null else reason == "sample_too_old")
                val time = utc("observed_at")
                require(time <= served)
                Observation(if (fresh) Freshness.FRESH else Freshness.STALE, time, reason, getJSONObject("value").map())
            }
            "unavailable" -> {
                require(nullField("value") && nullField("observed_at"))
                Observation<T>(Freshness.UNAVAILABLE, null, text("reason"), null)
            }
            else -> Observation<T>(Freshness.UNAVAILABLE, null, "unknown_state", null)
        }
    }
}

internal fun parseLatest(raw: String): Latest {
    val root = JSONObject(raw)
    val served = root.utc("served_at")
    val host = with(root.getJSONObject("host")) {
        Host(text("name"), text("os"), text("kernel_release"), label("cpu_model"),
            count("physical_cores", 1), count("logical_cpus", 1),
            if (nullField("booted_at")) null else utc("booted_at"), count("uptime_seconds"))
    }
    return with(root.getJSONObject("metrics")) {
        Latest(root.server(), root.text("boot_id"), served, host,
            cpu = observation("cpu", served) {
                val load = if (nullField("load_average")) null else with(getJSONObject("load_average")) {
                    Load(number("one_minute"), number("five_minutes"), number("fifteen_minutes"))
                }
                Cpu(requireNotNull(percent()), requireNotNull(window()),
                    items("logical_cpus") { Core(it, percent()) }, quantity("frequency_mhz"), load)
            },
            memory = observation("memory", served) {
                Memory(count("total_bytes"), count("used_bytes"), count("available_bytes"),
                    count("free_bytes"), count("cache_bytes"), count("buffers_bytes"))
            },
            swap = observation("swap", served) { Swap(count("total_bytes"), count("used_bytes")) },
            temperature = observation("temperature", served) {
                items("sensors") { Sensor(it, text("label"),
                    if (nullField("celsius")) null else number("celsius"), flag("is_primary")) }
            },
            network = observation("network", served) {
                items("interfaces") {
                    val addresses = if (nullField("addresses")) null else getJSONArray("addresses").let { array ->
                        List(array.length()) { i -> requireNotNull(array.get(i) as? String) }
                    }
                    Link(it, text("name"), text("kind"), flag("up"), addresses, quantity("speed_mbps"),
                        count("rx_total_bytes"), count("tx_total_bytes"), quantity("rx_bytes_per_second"),
                        quantity("tx_bytes_per_second"), window())
                }
            },
            storage = observation("storage", served) {
                Storage(items("volumes") {
                    Volume(it, text("label"), text("filesystem_type"), count("total_bytes"),
                        count("used_bytes"), count("available_bytes"), count("reserved_bytes"))
                }, count("unallocated_bytes"))
            },
            diskIo = observation("disk_io", served) {
                items("devices") {
                    Disk(it, text("label"), quantity("read_bytes_per_second"),
                        quantity("write_bytes_per_second"), window())
                }
            })
    }
}
