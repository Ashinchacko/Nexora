package io.nexora.mock

import io.nexora.mock.monitoring.MonitorRange
import org.json.JSONArray
import org.json.JSONObject

internal sealed interface StorageUiState {
    data object Loading : StorageUiState
    data class Unavailable(val message: String) : StorageUiState
    data class Ready(val snapshot: StorageSnapshot) : StorageUiState
}

internal data class StorageSnapshot(val timestampMs: Long, val devices: List<StorageDevice>, val arrays: List<StorageDevice>) {
    fun device(id: String): StorageDevice? = devices.find { it.id == id } ?: arrays.find { it.id == id }
}

internal data class StorageDevice(
    val id: String, val device: String, val name: String, val path: String, val kind: String,
    val model: String, val vendor: String, val identifier: String, val transport: String, val health: String,
    val level: String, val state: String, val syncAction: String, val system: Boolean, val removable: Boolean,
    val raidIds: List<String>, val capacityBytes: Long?, val filesystemTotalBytes: Long?, val usedBytes: Long?,
    val availableBytes: Long?, val unallocatedBytes: Long?, val powerOnHours: Long?, val temperatureC: Double?,
    val wearPercent: Double?, val readBytesPerSecond: Double?, val writeBytesPerSecond: Double?,
    val syncProgressPercent: Double?, val criticalWarning: Int?, val configuredMembers: Int?,
    val activeMembers: Int?, val failedMembers: Int?, val spareMembers: Int?,
    val filesystems: List<StorageFilesystem>, val members: List<StorageMember>,
)

internal data class StorageFilesystem(
    val id: String, val type: String, val mountPoints: List<String>, val profiles: List<String>,
    val totalBytes: Long?, val usedBytes: Long?, val availableBytes: Long?,
)

internal data class StorageMember(
    val slot: Int?, val deviceId: String?, val device: String, val path: String, val model: String,
    val capacityBytes: Long?, val state: String,
)

internal data class StorageHistory(val id: String, val timestampMs: Long, val samples: List<StorageSample>)
internal data class StorageSample(val timestampMs: Long, val readBytesPerSecond: Double?, val writeBytesPerSecond: Double?)
internal data class StorageActivity(val monitoringSinceMs: Long, val events: List<StorageEvent>)
internal data class StorageEvent(val timestampMs: Long, val message: String)

internal data class StorageDetailRequest(val id: String, val array: Boolean, val performanceId: String?, val range: MonitorRange)
internal data class StorageDetailUiState(
    val request: StorageDetailRequest? = null,
    val history: StorageHistory? = null,
    val activity: StorageActivity? = null,
)

internal val storageIdPattern = Regex("[A-Za-z0-9_-]{1,96}")

internal fun decodeStorage(data: JSONObject): StorageSnapshot {
    val devices = data.getJSONArray("devices").items(::decodeStorageDevice)
    val arrays = data.getJSONArray("arrays").items(::decodeStorageDevice)
    require((devices + arrays).map(StorageDevice::id).toSet().size == devices.size + arrays.size)
    return StorageSnapshot(data.timestamp().toEpochMilli(), devices, arrays)
}

private fun decodeStorageDevice(item: JSONObject): StorageDevice = with(item) {
    val id = getString("id").also { require(it.matches(storageIdPattern)) }
    val capacity = byteCount("capacity_bytes")
    val total = byteCount("filesystem_total_bytes")
    val used = byteCount("used_bytes")
    val available = byteCount("available_bytes")
    validateStorageAccounting(total, used, available)
    StorageDevice(
        id = id, device = label("device"), name = label("name").ifBlank { label("device") },
        path = label("path"), kind = label("kind"), model = label("model"), vendor = label("vendor"),
        identifier = label("identifier"), transport = label("transport"), health = label("health"),
        level = label("level"), state = label("state"), syncAction = label("sync_action"),
        system = optBoolean("system"), removable = optBoolean("removable"),
        raidIds = textList("raid_ids").onEach { require(it.matches(storageIdPattern)) }, capacityBytes = capacity,
        filesystemTotalBytes = total, usedBytes = used, availableBytes = available, unallocatedBytes = byteCount("unallocated_bytes"),
        powerOnHours = byteCount("power_on_hours"), temperatureC = measurement("temperature_c"),
        wearPercent = measurement("wear_percent")?.takeIf { it >= 0 },
        readBytesPerSecond = ioRate("read"), writeBytesPerSecond = ioRate("write"),
        syncProgressPercent = measurement("sync_progress_percent")?.takeIf { it in 0.0..100.0 },
        criticalWarning = count("critical_warning"), configuredMembers = count("configured_members"),
        activeMembers = count("active_members"), failedMembers = count("failed_members"), spareMembers = count("spare_members"),
        filesystems = optJSONArray("filesystems")?.items { filesystem ->
            val fsTotal = filesystem.byteCount("total_bytes")
            val fsUsed = filesystem.byteCount("used_bytes")
            val fsAvailable = filesystem.byteCount("available_bytes")
            validateStorageAccounting(fsTotal, fsUsed, fsAvailable)
            StorageFilesystem(filesystem.label("id"), filesystem.label("type"), filesystem.textList("mount_points"),
                filesystem.textList("profiles"), fsTotal, fsUsed, fsAvailable)
        }.orEmpty(),
        members = optJSONArray("members")?.items {
            StorageMember(it.count("slot"), it.label("device_id").takeIf(String::isNotEmpty)?.also { id ->
                require(id.matches(storageIdPattern))
            }, it.label("device"), it.label("path"), it.label("model"), it.byteCount("capacity_bytes"), it.label("state"))
        }.orEmpty(),
    )
}

internal fun decodeStorageHistory(data: JSONObject, expectedId: String, range: MonitorRange): StorageHistory {
    require(data.getString("id") == expectedId)
    val (end, samples) = recordedHistory(data, range) { at, item ->
        StorageSample(at.toEpochMilli(), item.ioRate("read"), item.ioRate("write"))
    }
    return StorageHistory(expectedId, end.toEpochMilli(), samples)
}

internal fun decodeStorageActivity(data: JSONObject): StorageActivity {
    val since = data.byteCount("monitoring_since_ms") ?: 0L
    val events = data.getJSONArray("events").items {
        val at = it.timestamp().toEpochMilli()
        require(at >= since)
        StorageEvent(at, it.label("message").also { message -> require(message.isNotBlank()) })
    }
    return StorageActivity(since, events.sortedBy { it.timestampMs })
}

private fun validateStorageAccounting(total: Long?, used: Long?, available: Long?) {
    if (total != null) {
        require(used == null || used <= total)
        require(available == null || available <= total - (used ?: 0))
    }
}

private fun JSONObject.byteCount(key: String): Long? {
    if (isNull(key)) return null
    val raw = get(key)
    require(raw is Int || raw is Long)
    return (raw as Number).toLong().also { require(it >= 0) }
}

private fun JSONObject.count(key: String) = byteCount(key)?.also { require(it <= Int.MAX_VALUE) }?.toInt()

private fun JSONObject.ioRate(key: String) = measurement("${key}_bytes_per_second")?.also { require(it >= 0) }

private fun cleanStorageLabel(raw: String) = raw.filterNot(Char::isISOControl).take(1024)
private fun JSONObject.label(key: String) = cleanStorageLabel((opt(key) as? String).orEmpty())

private fun JSONObject.textList(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    return List(array.length()) { cleanStorageLabel(array.getString(it)) }
}

private inline fun <T> JSONArray.items(decode: (JSONObject) -> T): List<T> =
    List(length()) { index -> decode(getJSONObject(index)) }
