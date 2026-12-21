package io.nexora.mock.driveprotection

import io.nexora.mock.StorageDevice
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject

internal const val DRIVE_PROTECTION = "Drive Protection"
internal const val DRIVE_PROTECTION_DEMO = "Drive Protection demo"

internal val protectionId = Regex("[a-f0-9]{16,64}")

internal enum class ProtectionAction(val command: String, val label: String) {
    Enable("enable", "Enable protection"),
    Disable("disable", "Disable protection"),
    Acknowledge("acknowledge", "Ignore warning"),
    Restore("restore", "Restore protection"),
}

internal data class ProtectionIncident(
    val id: String,
    val device: String,
    val drive: String,
    val storage: List<String>,
    val risk: String,
    val detail: String,
    val firstSeen: Long,
    val acknowledged: Boolean,
    val shutdownAt: Long?,
    val shutdownState: String,
    val active: Boolean,
    val shutdownReason: String = "",
    val revision: Int = 1,
)

internal data class ProtectionDrive(
    val id: String, val model: String, val storage: List<String>, val risk: String, val temperature: Double?,
    val present: Boolean = true, val reason: String = "", val detail: String = "",
    val name: String = "", val inventorySerial: String = "",
)

internal data class ProtectionReport(
    val enabled: Boolean, val observedAt: Long, val countdownSeconds: Int,
    val incidents: List<ProtectionIncident>, val devices: List<ProtectionDrive>,
)

internal fun protectionRisk(value: String): String = when (value.lowercase()) {
    "healthy" -> "Healthy"
    "low" -> "Low risk"
    "medium" -> "Medium risk"
    "high" -> "High risk"
    else -> "Health unknown"
}

private fun JSONObject.storageNames(): List<String> {
    val items = optJSONArray("storage") ?: return emptyList()
    return (0 until minOf(items.length(), 16)).mapNotNull {
        (items.opt(it) as? String)?.trim()?.take(96)?.takeIf(String::isNotEmpty)
    }
}

internal fun decodeProtection(value: JSONObject): ProtectionReport {
    require(value.getInt("version") == 1)
    val incidents = value.getJSONArray("incidents")
    val devices = value.getJSONArray("devices")
    require(incidents.length() <= 256 && devices.length() <= 128)
    fun reading(row: JSONObject) = row.optString("risk", row.optString("status"))
    return ProtectionReport(value.getBoolean("enabled"), value.getLong("observed_at"),
        value.getInt("countdown_seconds").also { require(it in 1..600) },
        (0 until incidents.length()).mapNotNull {
            val row = incidents.getJSONObject(it)
            val id = row.getString("id")
            if (!protectionId.matches(id)) return@mapNotNull null
            ProtectionIncident(id, row.optString("device_id"), row.optString("drive", "Physical drive").take(128),
                row.storageNames(), reading(row), row.optString("detail").take(400), row.optLong("first_seen"),
                row.optBoolean("acknowledged"), row.optLong("shutdown_at").takeIf { time -> time > 0 },
                row.optString("shutdown_state"), row.optBoolean("active", true), row.optString("shutdown_reason").take(160),
                row.optInt("revision", 1).coerceAtLeast(1))
        }, (0 until devices.length()).map {
            val row = devices.getJSONObject(it)
            ProtectionDrive(row.optString("device_id", row.optString("id")), row.optString("model",
                row.optString("drive", "Physical drive")).take(128), row.storageNames(), reading(row),
                row.optDouble("temperature_celsius").takeIf { degrees -> degrees in -50.0..150.0 },
                row.optBoolean("present", true), row.optString("reason").take(80), row.optString("detail").take(320),
                row.optString("name").take(48), row.optString("inventory_serial").take(64))
        })
}

internal fun ProtectionReport.driveFor(device: StorageDevice): ProtectionDrive? {
    val serial = device.serial.trim().lowercase(Locale.ROOT)
    if (serial.isBlank()) return null
    val fingerprint = MessageDigest.getInstance("SHA-256").digest(serial.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
    return devices.singleOrNull { it.present && it.name == device.name && it.inventorySerial == fingerprint }
}
