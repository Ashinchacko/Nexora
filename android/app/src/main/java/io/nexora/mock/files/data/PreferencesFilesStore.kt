package io.nexora.mock.files.data

import android.content.Context
import android.util.Base64

/** App-private persistence only. Stable profile IDs never become physical filenames or virtual paths. */
class PreferencesFilesStore(context: Context) : FilesStore {
    private val preferences = context.applicationContext.getSharedPreferences("nexora_virtual_files_v1", Context.MODE_PRIVATE)
    private fun key(profileId: String): String {
        require(profileId.length in 1..256) { "Invalid stable profile id" }
        return "profile_" + Base64.encodeToString(profileId.toByteArray(Charsets.UTF_8), Base64.NO_WRAP or Base64.URL_SAFE)
    }
    override fun load(profileId: String): String? = preferences.getString(key(profileId), null)
    override fun save(profileId: String, value: String) {
        require(value.length <= PersistentFilesRepository.MAX_SERIALIZED)
        check(preferences.edit().putString(key(profileId), value).commit()) { "Could not save private virtual filesystem" }
    }
}
