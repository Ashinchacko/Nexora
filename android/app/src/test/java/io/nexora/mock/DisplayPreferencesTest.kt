package io.nexora.mock

import android.content.SharedPreferences
import io.nexora.mock.monitoring.MonitorRange
import io.nexora.mock.settings.*
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class DisplayPreferencesTest {
    private fun prefs(values: MutableMap<String, String>): SharedPreferences {
        val editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) { "putString" -> { values[args!![0] as String] = args[1] as String; proxy }; "apply" -> null; else -> error(method.name) }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) { "getString" -> values[args!![0]] ?: args[1]; "edit" -> editor; else -> error(method.name) }
        } as SharedPreferences
    }
    @Test fun selectionsSurviveStoreRecreationAndProfileRenameButNeverLeakToOtherIds() {
        val values = mutableMapOf("display_name" to "Original", "address" to "stored locally")
        val stableId = ServerProfile.DEMO_ID
        val choice = DisplayPreferences("fs-5", "docker0", MonitorRange.Day, Appearance.Latte)
        DisplayPreferenceStore(prefs(values)).write(stableId, choice)
        val reopened = DisplayPreferenceStore(prefs(values))
        assertEquals(choice, reopened.read(ServerProfile(stableId, "Original", "").edited("Renamed", "addr").id))
        assertEquals(DisplayPreferences(), reopened.read("another.profile"))
        assertEquals("Original", values["display_name"]); assertEquals("stored locally", values["address"])
        assertFalse(values.containsKey("profile_id"))
    }
    @Test fun legacyPreviewSelectionDoesNotOverrideTheRealUplink() {
        val values = mutableMapOf("profile.1.a.nic" to "old-preview")
        assertEquals("", DisplayPreferenceStore(prefs(values)).read("a").nicId)
    }
    @Test fun missingAndUnsupportedValuesUseSafeDefaults() {
        val values = mutableMapOf<String, String>(); val store = DisplayPreferenceStore(prefs(values))
        store.write("a", DisplayPreferences("tmpfs", "docker0", MonitorRange.Hour, Appearance.System))
        values.keys.toList().forEach { key -> values[key] = if (key.endsWith("range") || key.endsWith("theme")) "unknown-version" else "" }
        assertEquals(DisplayPreferences(), store.read("a"))
    }
}
