package io.nexora.mock.settings

import android.content.SharedPreferences
import io.nexora.mock.monitoring.MonitorRange

internal enum class Appearance(val label: String) { Mocha("Monochrome"), Latte("Light"), System("System") }
internal data class DisplayPreferences(val storageId: String = "", val nicId: String = "",
    val range: MonitorRange = MonitorRange.FiveMinutes, val theme: Appearance = Appearance.Mocha)

/** Separate private preference file, stable ID namespace; never modifies legacy display_name/address/profile_id. */
internal class DisplayPreferenceStore(private val preferences: SharedPreferences) {
    private fun prefix(id: String) = "profile.${id.length}.$id."
    fun read(id: String): DisplayPreferences {
        val defaults = DisplayPreferences(); val key = prefix(id)
        fun get(field: String) = preferences.getString(key + field, null)
        return DisplayPreferences(
            get("live_storage")?.takeIf { it.isNotBlank() } ?: defaults.storageId,
            get("live_nic")?.takeIf { it.isNotBlank() } ?: defaults.nicId,
            MonitorRange.entries.find { it.name == get("range") } ?: defaults.range,
            Appearance.entries.find { it.name == get("theme") } ?: defaults.theme,
        )
    }
    fun write(id: String, value: DisplayPreferences) {
        val key = prefix(id)
        preferences.edit().putString(key + "live_storage", value.storageId).putString(key + "live_nic", value.nicId)
            .putString(key + "range", value.range.name).putString(key + "theme", value.theme.name).apply()
    }
}
