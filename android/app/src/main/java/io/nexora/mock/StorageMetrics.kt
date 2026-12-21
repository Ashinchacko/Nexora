package io.nexora.mock

import io.nexora.mock.monitoring.HistoryRequest
import io.nexora.mock.monitoring.HistoryWindow
import io.nexora.mock.monitoring.MonitorRange
import java.time.Instant
import org.json.JSONObject

internal data class StorageUiState(
    val devices: List<StorageDevice> = emptyList(), val events: List<StorageEvent> = emptyList(),
    val historyId: String? = null, val history: List<StorageSample> = emptyList(),
    val loading: Boolean = true, val error: String? = null, val at: Instant? = null,
    val historyWindow: HistoryWindow? = null,
    val historyRequest: HistoryRequest? = null,
)

internal data class StorageDevice(
    val id: String = "", val name: String = "", val model: String = "", val vendor: String = "",
    val serial: String = "", val kind: String = "", val transport: String = "",
    val removable: Boolean = false, val system: Boolean = false,
    val capacityBytes: Long? = null, val unallocatedBytes: Long? = null,
    val filesystems: List<StorageFilesystem> = emptyList(), val raid: StorageRaid? = null,
    val health: StorageHealth? = null, val read: Double? = null, val write: Double? = null,
    val childIds: List<String> = emptyList(), val partitions: List<StoragePartition> = emptyList(),
) {
    // The server deduplicates mounts by filesystem. Never infer used space from raw sectors.
    private fun sumMounted(field: (StorageFilesystem) -> Long?): Long? {
        val mounted = filesystems.filter { it.mounts.isNotEmpty() }
        if (mounted.isEmpty()) return null
        var sum = 0L
        for (fs in mounted) {
            val n = field(fs) ?: return null
            if (n < 0 || n > Long.MAX_VALUE - sum) return null
            sum += n
        }
        return sum
    }
    val fsTotal get() = sumMounted { it.totalBytes }?.takeIf { it > 0 }
    val fsUsed get() = sumMounted { it.usedBytes }
    val fsAvailable get() = sumMounted { it.availableBytes }
}

internal data class StorageFilesystem(
    val type: String = "", val mounts: List<String> = emptyList(), val totalBytes: Long? = null,
    val usedBytes: Long? = null, val availableBytes: Long? = null, val profile: String = "", val label: String = "", val uuid: String = "",
)
internal data class StoragePartition(val name: String, val type: String, val capacityBytes: Long?, val mounts: List<String>)
internal data class StorageRaid(
    val uuid: String = "", val level: String = "", val state: String = "", val health: String = "",
    val syncAction: String = "", val configured: Int? = null, val active: Int? = null, val failed: Int? = null,
    val spares: Int? = null, val progressPercent: Double? = null, val members: List<StorageMember> = emptyList(),
)
internal data class StorageMember(
    val slot: Int? = null, val deviceId: String = "", val name: String = "", val state: String = "",
    val capacityBytes: Long? = null, val ioId: String = "",
)
internal data class StorageHealth(
    val status: String = "", val temperatureC: Double? = null, val powerOnHours: Long? = null,
    val wearPercent: Double? = null, val warning: String = "", val reason: String = "",
)
internal data class StorageEvent(val at: Instant, val deviceId: String, val message: String)
internal data class StorageSample(
    val at: Instant, val read: Double?, val write: Double?, val utilizationPercent: Double? = null,
    val temperatureC: Double? = null, val extrema: MetricExtrema = MetricExtrema(),
)

private fun JSONObject.text(key: String) = opt(key) as? String ?: ""
private fun JSONObject.quantity(key: String): Long? = when (val n = opt(key)) {
    is Long -> n.takeIf { it >= 0 }
    is Int -> n.toLong().takeIf { it >= 0 }
    else -> null
}
private fun JSONObject.countValue(key: String) = quantity(key)?.takeIf { it <= Int.MAX_VALUE }?.toInt()
private fun JSONObject.speed(operation: String) = measurement("${operation}_bytes_per_second")?.also { require(it >= 0) }
private fun JSONObject.strings(key: String): List<String> {
    val items = optJSONArray(key) ?: return emptyList()
    return List(items.length()) { items.getString(it) }
}
private fun <T> JSONObject.rows(key: String, parse: JSONObject.() -> T): List<T> {
    val items = optJSONArray(key) ?: return emptyList()
    return List(items.length()) { items.getJSONObject(it).parse() }
}

private fun JSONObject.device() = StorageDevice(
    id = getString("id").also { require(storageId.matches(it)) },
    name = getString("name"), model = text("model"), vendor = text("vendor"), serial = text("serial"),
    kind = text("kind"), transport = text("transport"), removable = optBoolean("removable"), system = optBoolean("system"),
    capacityBytes = quantity("capacity_bytes"), unallocatedBytes = quantity("unallocated_bytes"),
    childIds = strings("child_ids"), read = speed("read"), write = speed("write"),
    filesystems = rows("filesystems") {
        val total = quantity("total_bytes")
        val used = quantity("used_bytes")
        val available = quantity("available_bytes")
        require(total == null || (used ?: 0) <= total && (available ?: 0) <= total)
        StorageFilesystem(text("type"), strings("mounts"), total, used, available, text("profile"), text("label"), text("uuid"))
    },
    partitions = rows("partitions") { StoragePartition(getString("name"), text("type"), quantity("capacity_bytes"), strings("mounts")) },
    health = optJSONObject("health")?.run {
        StorageHealth(text("status"), measurement("temperature_c"), quantity("power_on_hours"),
            measurement("wear_percent"), text("warning"), text("reason"))
    },
    raid = optJSONObject("raid")?.run {
        StorageRaid(text("uuid"), text("level"), text("state"), text("health"), text("sync_action"),
            countValue("configured"), countValue("active"), countValue("failed"), countValue("spares"),
            measurement("progress_percent")?.takeIf { it in 0.0..100.0 }, rows("members") {
                StorageMember(countValue("slot"), text("device_id"), text("name"), text("state"), quantity("capacity_bytes"), text("io_id"))
            })
    },
)

internal val storageId = Regex("[0-9a-f]{32}")

internal fun decodeStorage(data: JSONObject): StorageUiState {
    val devices = data.rows("devices") { device() }
    require(data.has("devices") && devices.distinctBy { it.id }.size == devices.size)
    return StorageUiState(devices, data.rows("events") {
        StorageEvent(timestamp(), getString("device_id"), getString("message"))
    }, loading = false, at = data.timestamp())
}

internal fun StorageUiState.hasPerformance(id: String) = storageId.matches(id) && devices.any { device ->
    device.id == id || device.raid?.members.orEmpty().any { it.ioId == id }
}

internal fun decodeStorageHistory(data: JSONObject, range: MonitorRange, id: String): List<StorageSample> {
    require(data.getString("id") == id)
    return recordedHistory(data, range) { at, row ->
        StorageSample(at, row.speed("read"), row.speed("write"),
            row.measurement("utilization_percent")?.also { require(it in 0.0..100.0) },
            row.measurement("temperature_celsius"), row.extrema())
    }.second
}
