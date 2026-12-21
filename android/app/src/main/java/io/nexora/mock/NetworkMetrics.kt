package io.nexora.mock

import io.nexora.mock.monitoring.HistoryRequest
import io.nexora.mock.monitoring.HistoryWindow
import io.nexora.mock.monitoring.MonitorRange
import java.time.Instant
import org.json.JSONObject

internal data class NetworkNic(
    val index: Int, val name: String, val kind: String, val status: String,
    val addresses: List<String>, val speedMbps: Long?,
    val receivedBytes: Long?, val sentBytes: Long?,
    val download: Double?, val upload: Double?,
)

internal data class NetworkSample(
    val at: Instant, val download: Double?, val upload: Double?, val extrema: MetricExtrema = MetricExtrema(),
)

internal data class NetworkUiState(
    val at: Instant? = null, val interfaces: List<NetworkNic> = emptyList(),
    val selected: NetworkNic? = null, val history: List<NetworkSample> = emptyList(),
    val historyEnd: Instant? = null, val loading: Boolean = true, val error: String? = null,
    val historyWindow: HistoryWindow? = null,
    val historyRequest: HistoryRequest? = null,
)

private fun JSONObject.rate(direction: String) =
    measurement("${direction}_bytes_per_second")?.also { require(it >= 0) }

private fun JSONObject.counter(key: String): Long? {
    val number = opt(key)
    return when (number) {
        is Long -> number.takeIf { it >= 0 }
        is Int -> number.toLong().takeIf { it >= 0 }
        else -> null
    }
}

internal fun decodeNetwork(data: JSONObject, preferred: String): NetworkUiState {
    val items = data.getJSONArray("interfaces")
    val interfaces = List(items.length()) { i ->
        val item = items.getJSONObject(i)
        val addresses = item.optJSONArray("addresses")
        NetworkNic(
            item.getInt("index").also { require(it > 0) },
            item.getString("name").also { require(it.isNotBlank() && it.none(Char::isISOControl)) },
            item.getString("type"), item.getString("link_status"),
            List(addresses?.length() ?: 0) { requireNotNull(addresses).getString(it) },
            item.counter("link_speed_mbps")?.takeIf { it > 0 },
            item.counter("total_received_bytes"), item.counter("total_transmitted_bytes"),
            item.rate("download"), item.rate("upload"),
        )
    }
    require(interfaces.distinctBy { it.index }.size == interfaces.size)
    val primary = data.optInt("primary_index")
    val selected = interfaces.singleOrNull {
        if (preferred.isEmpty()) it.index == primary else it.name == preferred
    }
    val error = when {
        selected != null -> null
        interfaces.isEmpty() -> "No network interfaces available"
        preferred.isEmpty() -> "Choose a network interface"
        else -> "Selected interface unavailable · Choose another interface"
    }
    return NetworkUiState(data.timestamp(), interfaces, selected, loading = false, error = error)
}

internal fun decodeNetworkHistory(data: JSONObject, range: MonitorRange, index: Int): Pair<Instant, List<NetworkSample>> {
    require(data.getInt("index") == index)
    return recordedHistory(data, range) { at, item ->
        NetworkSample(at, item.rate("download"), item.rate("upload"), item.extrema())
    }
}
