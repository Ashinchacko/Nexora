package io.nexora.mock.apps.data

import android.content.Context
import android.util.Base64

class PreferencesAppsStore(context: Context) : AppsStore {
    private val prefs = context.applicationContext.getSharedPreferences("nexora_arch_apps_v1", Context.MODE_PRIVATE)
    private fun key(profileId: String): String { require(profileId.length in 1..256); return "profile_" + Base64.encodeToString(profileId.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP) }
    override fun load(profileId: String) = prefs.getString(key(profileId), null)
    override fun save(profileId: String, value: String) = synchronized(lock) {
        val k = key(profileId); require(value.length <= AppsCodec.MAX_SIZE); require(prefs.contains(k) || prefs.all.size < 16) { "App profile limit reached" }
        check(prefs.edit().putString(k, value).commit()) { "Could not save app simulation" }
    }
    private companion object { val lock = Any() }
}
