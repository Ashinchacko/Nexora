package io.nexora.mock.raid.data

import android.content.Context
import android.util.Base64

/** App-private preference snapshots only. Device names and mount labels are never Android paths. */
class PreferencesRaidStore(context: Context) : RaidStore {
    private val prefs = context.applicationContext.getSharedPreferences("nexora_arch_storage_v1", Context.MODE_PRIVATE)
    private fun key(profile: String): String {
        require(profile.length in 1..256)
        return "profile_" + Base64.encodeToString(profile.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
    }
    override fun load(profileId: String): String? = prefs.getString(key(profileId), null)
    override fun save(profileId: String, value: String) = synchronized(lock) {
        val k = key(profileId); require(value.length <= RaidCodec.MAX_SERIALIZED)
        require(prefs.contains(k) || prefs.all.size < 16) { "Storage profile limit reached" }
        check(prefs.edit().putString(k, value).commit()) { "Could not save private storage simulation" }
    }
    private companion object { val lock = Any() }
}
