package io.nexora.mock.notifications.data

import android.content.Context

class PreferencesNotificationStore(context: Context) : NotificationStore {
    private val preferences = context.applicationContext.getSharedPreferences("nexora_notifications_v1", Context.MODE_PRIVATE)

    override fun load(): String? = preferences.getString(KEY, null)

    override fun save(snapshot: String): Boolean = preferences.edit().putString(KEY, snapshot).commit()

    private companion object {
        const val KEY = "notification_ledger"
    }
}
