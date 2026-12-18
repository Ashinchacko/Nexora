package io.nexora.mock.notifications.data

import org.json.JSONArray
import org.json.JSONObject

internal object NotificationCodec {
    fun encode(ledger: NotificationLedger): String = JSONObject().apply {
        put("version", 1)
        put("enabled", ledger.state.enabled)
        put("demoSent", ledger.state.demoSent)
        put("categories", JSONObject().apply {
            ledger.state.categories.forEach { (category, enabled) -> put(category.name, enabled) }
        })
        put("history", JSONArray().apply { ledger.state.history.forEach { put(encodeEvent(it)) } })
        put("delivered", JSONArray(ledger.delivered))
        put("ongoing", JSONObject().apply {
            ledger.ongoing.forEach { (key, type) -> put(key, type.name) }
        })
        ledger.pending?.let { put("pending", encodeEvent(it)) }
    }.toString()

    fun decode(snapshot: String?): NotificationLedger = snapshot?.let {
        runCatching {
            val json = JSONObject(it)
            if (json.getInt("version") != 1) return NotificationLedger()
            val categories = json.optJSONObject("categories") ?: JSONObject()
            val history = json.optJSONArray("history") ?: JSONArray()
            val delivered = json.optJSONArray("delivered") ?: JSONArray()
            val ongoing = json.optJSONObject("ongoing") ?: JSONObject()
            NotificationLedger(
                state = NotificationState(
                    history = List(history.length(), history::getJSONObject).mapNotNull(::decodeEvent),
                    demoSent = json.optBoolean("demoSent"),
                    enabled = json.optBoolean("enabled", true),
                    categories = NotificationCategory.entries.filter { categories.has(it.name) }
                        .associateWith { categories.optBoolean(it.name, true) },
                ),
                delivered = List(delivered.length(), delivered::getString),
                ongoing = ongoing.keys().asSequence().mapNotNull { key ->
                    ServerEventType.entries.find { it.name == ongoing.optString(key) }?.let { key to it }
                }.toMap(),
                pending = json.optJSONObject("pending")?.let(::decodeEvent),
            )
        }.getOrDefault(NotificationLedger())
    } ?: NotificationLedger()

    private fun encodeEvent(event: ServerEvent) = JSONObject().apply {
        put("id", event.id)
        put("serverId", event.serverId)
        put("serverName", event.serverName)
        put("type", event.type.name)
        put("message", event.message)
        put("timestamp", event.timestamp)
        put("resourceId", event.resourceId)
        put("ongoingKey", event.ongoingKey)
        put("source", event.source.name)
        put("read", event.read)
    }

    private fun decodeEvent(json: JSONObject): ServerEvent? = runCatching {
        ServerEvent(
            id = json.getString("id"),
            serverId = json.getString("serverId"),
            serverName = json.getString("serverName"),
            type = ServerEventType.valueOf(json.getString("type")),
            message = json.getString("message"),
            timestamp = json.getLong("timestamp"),
            resourceId = json.optString("resourceId").takeIf { it.isNotEmpty() },
            ongoingKey = json.optString("ongoingKey").takeIf { it.isNotEmpty() },
            source = ServerEventSource.entries.find { it.name == json.optString("source") }
                ?: if (json.optBoolean("demo")) ServerEventSource.DEMO else ServerEventSource.ARCH_AGENT,
            read = json.optBoolean("read"),
        )
    }.getOrNull()
}
