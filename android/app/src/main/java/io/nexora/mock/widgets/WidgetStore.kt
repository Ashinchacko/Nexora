package io.nexora.mock.widgets

import android.content.Context
import io.nexora.mock.auth.PairedAuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

internal class WidgetStore(context: Context) {
    private val preferences = context.getSharedPreferences("nexora_widgets", Context.MODE_PRIVATE)
    private val auth = PairedAuthRepository.forContext(context)

    fun readSnapshot(): WidgetSnapshot? {
        if (!auth.hasCurrentAccess()) return null
        return preferences.getString(SNAPSHOT, null)?.let { runCatching { WidgetSnapshotCodec.decode(it) }.getOrNull() }
    }

    fun saveSnapshot(snapshot: WidgetSnapshot): Boolean = synchronized(writeLock) {
        if (!auth.hasCurrentAccess()) return false
        val previous = readSnapshot()
        if (previous != null && previous.updatedAtMillis > snapshot.updatedAtMillis) return false
        preferences.edit().putString(SNAPSHOT, WidgetSnapshotCodec.encode(snapshot)).commit().also { saved ->
            if (saved) invalidate()
        }
    }

    fun saveInitialSnapshot(snapshot: WidgetSnapshot): WidgetSnapshot? = synchronized(writeLock) {
        readSnapshot() ?: snapshot.takeIf { saveSnapshot(it) }
    }

    fun clearLockedSnapshot() = synchronized(writeLock) {
        if (!auth.hasCurrentAccess() && preferences.contains(SNAPSHOT)) {
            preferences.edit().remove(SNAPSHOT).commit()
        }
    }

    fun readConfig(appWidgetId: Int): WidgetConfig {
        val prefix = "widget.$appWidgetId."
        val defaults = WidgetConfig()
        val metrics = preferences.getStringSet(prefix + "metrics", null)
        return WidgetConfig(
            preferences.getStringSet(prefix + "storage", emptySet()).orEmpty().toSet(),
            preferences.getString(prefix + "interface", null),
            WidgetTheme.entries.find { it.name == preferences.getString(prefix + "theme", null) } ?: defaults.theme,
            metrics?.let { values -> WidgetMetric.entries.filter { it.name in values }.toSet() } ?: defaults.metrics,
            preferences.getInt(prefix + "refresh", defaults.refreshMinutes).takeIf { it in widgetRefreshIntervals }
                ?: defaults.refreshMinutes
        )
    }

    fun saveConfig(appWidgetId: Int, config: WidgetConfig): Boolean = synchronized(writeLock) {
        val prefix = "widget.$appWidgetId."
        require(config.refreshMinutes in widgetRefreshIntervals)
        preferences.edit()
            .putStringSet(prefix + "storage", config.storageIds.toSet())
            .putString(prefix + "interface", config.interfaceId)
            .putString(prefix + "theme", config.theme.name)
            .putStringSet(prefix + "metrics", config.metrics.mapTo(mutableSetOf()) { it.name })
            .putInt(prefix + "refresh", config.refreshMinutes)
            .commit().also { saved -> if (saved) invalidate() }
    }

    fun removeConfig(appWidgetId: Int) {
        synchronized(writeLock) {
            val prefix = "widget.$appWidgetId."
            val editor = preferences.edit()
            preferences.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
            editor.apply()
        }
    }

    companion object {
        private const val SNAPSHOT = "snapshot.v1"
        private val writeLock = Any()
        private val revisions = MutableStateFlow(0L)
        val changes = revisions.asStateFlow()
        fun invalidate() = revisions.update { it + 1 }
    }
}

internal object WidgetSnapshotCodec {
    fun encode(snapshot: WidgetSnapshot): String = JSONObject()
        .put("host", snapshot.hostname)
        .put("status", snapshot.status.name)
        .put("uptime", snapshot.uptimeSeconds)
        .put("updated", snapshot.updatedAtMillis)
        .put("cpu", snapshot.cpuPercent)
        .put("ram", snapshot.ramPercent)
        .put("liveStorage", true)
        .put("interfaces", JSONArray(snapshot.interfaces.map { nic ->
            JSONObject().put("id", nic.id).put("name", nic.name)
                .put("down", nic.downBytesPerSecond).put("up", nic.upBytesPerSecond)
        }))
        .put("storage", JSONArray(snapshot.storage.map { disk ->
            JSONObject().put("id", disk.id).put("name", disk.name).put("used", disk.usedBytes)
                .put("total", disk.totalBytes).put("health", disk.health.name).put("label", disk.statusLabel)
                .put("rebuild", disk.rebuildPercent)
        }))
        .put("runningServices", snapshot.runningServices)
        .put("failedServices", snapshot.failedServices)
        .put("runningContainers", snapshot.runningContainers)
        .put("failedContainers", snapshot.failedContainers)
        .put("storageHealth", snapshot.storageHealth.name)
        .put("samples", JSONArray(snapshot.samples.map { sample ->
            val network = JSONObject()
            sample.network.forEach { (id, rate) ->
                network.put(id, JSONObject().put("down", rate.downBytesPerSecond).put("up", rate.upBytesPerSecond))
            }
            JSONObject().put("at", sample.atMillis).put("cpu", sample.cpuPercent).put("ram", sample.ramPercent).put("network", network)
        }))
        .put("defaultInterface", snapshot.defaultInterfaceId)
        .toString()

    fun decode(value: String): WidgetSnapshot = JSONObject(value).run {
        val liveStorage = optBoolean("liveStorage")
        WidgetSnapshot(
            getString("host"), WidgetServerStatus.valueOf(getString("status")), nullableLong("uptime"),
            getLong("updated"), nullableDouble("cpu"), nullableDouble("ram"),
            objects("interfaces").map { nic ->
                WidgetInterface(nic.getString("id"), nic.getString("name"), nic.nullableLong("down"), nic.nullableLong("up"))
            },
            if (!liveStorage) emptyList() else objects("storage").map { disk ->
                WidgetStorage(disk.getString("id"), disk.getString("name"), disk.nullableLong("used"),
                    disk.nullableLong("total"), WidgetHealth.valueOf(disk.getString("health")), disk.getString("label"),
                    disk.nullableLong("rebuild")?.toInt())
            },
            getInt("runningServices"), getInt("failedServices"), getInt("runningContainers"), getInt("failedContainers"),
            if (liveStorage) WidgetHealth.valueOf(getString("storageHealth")) else WidgetHealth.Unknown,
            objects("samples").map { sample ->
                val network = sample.getJSONObject("network")
                WidgetSample(sample.getLong("at"), sample.nullableDouble("cpu"), sample.nullableDouble("ram"),
                    network.keys().asSequence().associateWith { id ->
                        val rate = network.getJSONObject(id)
                        WidgetRate(rate.nullableLong("down"), rate.nullableLong("up"))
                    })
            },
            if (isNull("defaultInterface")) null else getString("defaultInterface")
        )
    }

    private fun JSONObject.objects(key: String): List<JSONObject> = getJSONArray(key).let { array ->
        List(array.length()) { array.getJSONObject(it) }
    }

    private fun JSONObject.nullableLong(key: String) = if (isNull(key)) null else getLong(key)
    private fun JSONObject.nullableDouble(key: String) = if (isNull(key)) null else getDouble(key)
}
