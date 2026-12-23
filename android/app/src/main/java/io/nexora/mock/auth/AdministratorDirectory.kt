package io.nexora.mock.auth

import org.json.JSONArray
import org.json.JSONObject

internal data class AdministratorDirectory(val currentId: Long, val accounts: List<ManagedAdministrator>) {
    companion object {
        fun decode(value: JSONObject): AdministratorDirectory {
            val currentId = value.getLong("current_id")
            require(currentId > 0)
            val accounts = value.getJSONArray("administrators").mapBounded(1024) { row ->
                val id = row.getLong("id")
                val active = when (row.getString("status")) {
                    "active" -> true
                    "pending" -> false
                    else -> error("Unknown administrator status")
                }
                val name = row.getString("username")
                require(id != 0L && name.matches(Regex("[a-z0-9][a-z0-9_.-]{2,31}")))
                val devices = row.optJSONArray("devices")?.mapBounded(256) { device ->
                    val deviceId = device.getString("id")
                    require(Pairing.isEnrollmentToken(deviceId))
                    AdministratorDevice(deviceId, device.optString("name").take(64).ifBlank { "Registered device" },
                        device.optLong("created_at"), device.optLong("last_active_at"),
                        device.optBoolean("current"), device.optBoolean("revoked"), device.optInt("session_count", -1))
                }.orEmpty()
                ManagedAdministrator(id, name, row.optString("name").take(64).ifBlank { name },
                    active, row.optLong("created_at"), row.optLong("last_active_at"),
                    row.optLong("expires_at").takeIf { it > 0 }, devices)
            }
            require(accounts.any { it.id == currentId && it.active } && accounts.map { it.id }.distinct().size == accounts.size)
            return AdministratorDirectory(currentId, accounts)
        }
    }
}

internal data class ManagedAdministrator(
    val id: Long,
    val username: String,
    val displayName: String,
    val active: Boolean,
    val createdAt: Long,
    val lastActiveAt: Long,
    val expiresAt: Long?,
    val devices: List<AdministratorDevice>,
)

internal data class AdministratorDevice(
    val id: String,
    val name: String,
    val createdAt: Long,
    val lastActiveAt: Long,
    val current: Boolean,
    val revoked: Boolean,
    val sessionCount: Int = -1,
)

internal sealed interface AdministratorChange {
    val accountId: Long

    data class Remove(override val accountId: Long) : AdministratorChange
    data class RevokeDevice(override val accountId: Long, val deviceId: String) : AdministratorChange
}

private inline fun <T> JSONArray.mapBounded(limit: Int, map: (JSONObject) -> T): List<T> {
    require(length() <= limit)
    return List(length()) { map(getJSONObject(it)) }
}
