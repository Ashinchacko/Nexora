package io.nexora.mock.widgets

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.SystemClock
import android.widget.RemoteViews
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.updateAll
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.nexora.mock.DashboardViewModel
import io.nexora.mock.DemoProfileStore
import io.nexora.mock.ProfileStorage
import io.nexora.mock.R
import io.nexora.mock.ServerProfile
import io.nexora.mock.apps.data.PreferencesAppsStore
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.MockAuthRepository
import io.nexora.mock.demo.InMemoryDemoRepository
import io.nexora.mock.files.data.PreferencesFilesStore
import io.nexora.mock.notifications.data.NotificationDispatcher
import io.nexora.mock.raid.data.PreferencesRaidStore
import io.nexora.mock.settings.DisplayPreferenceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

internal object WidgetRefresh {
    private val seedLock = Mutex()

    suspend fun initialSnapshot(context: Context): WidgetSnapshot? = withContext(Dispatchers.IO) {
        val auth = MockAuthRepository.forContext(context)
        if (!auth.hasAccess()) return@withContext null
        val store = WidgetStore(context)
        store.readSnapshot()?.let { return@withContext it }
        seedLock.withLock {
            store.readSnapshot()?.let { return@withLock it }
            val profile = DemoProfileStore(context.getSharedPreferences("demo_server", Context.MODE_PRIVATE)).read()
            val id = profile?.id ?: ServerProfile.DEMO_ID
            val nic = DisplayPreferenceStore(context.getSharedPreferences("demo_ui_preferences", Context.MODE_PRIVATE)).read(id).nicId
            val storage = ProfileStorage(id, PreferencesRaidStore(context), PreferencesFilesStore(context),
                development = false, appsStore = PreferencesAppsStore(context))
            val snapshot = projectWidgetSnapshot(InMemoryDemoRepository().state.value,
                storage.raid.state.value, storage.apps.state.value, nic, System.currentTimeMillis())
            if (auth.hasCurrentAccess()) store.saveInitialSnapshot(snapshot) else null
        }
    }

    fun widgetsChanged(context: Context) {
        val auth = MockAuthRepository.forContext(context)
        val android = AppWidgetManager.getInstance(context)
        val store = WidgetStore(context)
        val work = WorkManager.getInstance(context)
        placedWidgetIds(context, android).forEach { id ->
            val signedIn = auth.hasCurrentAccess()
            val interval = (if (signedIn) store.readConfig(id) else WidgetConfig()).refreshMinutes.toLong()
            val request = PeriodicWorkRequestBuilder<WidgetRefreshWorker>(interval, TimeUnit.MINUTES)
                .setInitialDelay(interval, TimeUnit.MINUTES)
                .setInputData(workDataOf(WIDGET_ID to id))
                .build()
            work.enqueueUniquePeriodicWork(
                workName(id), if (signedIn) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP, request,
            )
        }
    }

    private fun placedWidgetIds(context: Context, android: AppWidgetManager): List<Int> = android.installedProviders
        .filter { it.provider.packageName == context.packageName && widgetKindFor(it.provider.className) != null }
        .flatMap { android.getAppWidgetIds(it.provider).asList() }

    suspend fun accessChanged(context: Context) = withContext(Dispatchers.IO) {
        val auth = MockAuthRepository.forContext(context)
        val state = auth.refresh()
        if (state is AuthState.SignedIn && auth.hasCurrentAccess()) {
            scheduleAccessExpiry(context, state.session.expiresAt)
            widgetsChanged(context)
        } else {
            NotificationDispatcher.clearDelivered(context)
            val android = AppWidgetManager.getInstance(context)
            val ids = placedWidgetIds(context, android)
            if (ids.isNotEmpty()) {
                val lockedView = RemoteViews(context.packageName, R.layout.widget_locked)
                lockedView.setOnClickPendingIntent(R.id.widget_locked, widgetSignInIntent(context))
                android.updateAppWidget(ids.toIntArray(), lockedView)
            }
            WidgetStore(context).clearLockedSnapshot()
        }
        WidgetStore.invalidate()
        updatePlacedWidgets(context)
    }

    fun scheduleAccessExpiry(context: Context, expiresAt: Long) {
        val request = OneTimeWorkRequestBuilder<WidgetAccessExpiryWorker>()
            .setInitialDelay((expiresAt - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("nexora-widget-access-$expiresAt", ExistingWorkPolicy.KEEP, request)
    }

    fun widgetRemoved(context: Context, appWidgetId: Int) {
        WidgetStore(context).removeConfig(appWidgetId)
        WorkManager.getInstance(context).cancelUniqueWork(workName(appWidgetId))
    }

    suspend fun configurationChanged(context: Context, appWidgetId: Int) {
        widgetsChanged(context)
        refresh(context, appWidgetId)
    }

    fun linkedInterface(context: Context, appWidgetId: Int?): String? {
        if (appWidgetId == null || !MockAuthRepository.forContext(context).hasCurrentAccess()) return null
        val provider = AppWidgetManager.getInstance(context).getAppWidgetInfo(appWidgetId)?.provider ?: return null
        if (provider.packageName != context.packageName || widgetKindFor(provider.className)?.hasInterface != true) return null
        return WidgetStore(context).readConfig(appWidgetId).interfaceId
    }

    suspend fun refresh(context: Context, appWidgetId: Int) {
        if (!MockAuthRepository.forContext(context).hasAccess()) {
            accessChanged(context)
            return
        }
        val info = AppWidgetManager.getInstance(context).getAppWidgetInfo(appWidgetId) ?: return
        if (info.provider.packageName != context.packageName) return
        val kind = widgetKindFor(info.provider.className) ?: return
        WidgetStore.invalidate()
        val id = try {
            GlanceAppWidgetManager(context).getGlanceIdBy(appWidgetId)
        } catch (_: IllegalArgumentException) {
            return // The launcher removed the widget during refresh.
        }
        widgetFor(kind).update(context, id)
    }

    suspend fun updatePlacedWidgets(context: Context) {
        WidgetKind.entries.forEach { widgetFor(it).updateAll(context) }
    }

    internal const val WIDGET_ID = "widgetId"
    private fun workName(id: Int) = "nexora-widget-$id"
}

/** Best-effort redaction when Android runs the scheduled work after expiry. */
class WidgetAccessExpiryWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        WidgetRefresh.accessChanged(applicationContext)
        return Result.success()
    }
}

/** Refreshes the launcher even without an activity. The last observation keeps its original timestamp. */
class WidgetRefreshWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val id = inputData.getInt(WidgetRefresh.WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (id != AppWidgetManager.INVALID_APPWIDGET_ID) WidgetRefresh.refresh(applicationContext, id)
        return Result.success()
    }
}

internal suspend fun observeWidgetSnapshots(context: Context, model: DashboardViewModel) {
    val auth = MockAuthRepository.forContext(context)
    val store = WidgetStore(context)
    model.state.map { it.profile?.id to it.display.nicId }.distinctUntilChanged().collectLatest { (profileId, nic) ->
        if (profileId == null) return@collectLatest
        val storage = model.storageFor(profileId)
        var lastPublished: WidgetSnapshot? = null
        var lastUpdate = 0L
        combine(model.demo.state, storage.raid.state, storage.apps.state) { demo, raid, apps ->
            projectWidgetSnapshot(demo, raid, apps, nic, System.currentTimeMillis())
        }.conflate().collect { snapshot ->
            val now = SystemClock.elapsedRealtime()
            val previous = lastPublished
            if (previous == null || now - lastUpdate >= 30_000 || snapshot.hasVisibleChange(previous)) {
                if (withContext(Dispatchers.IO) { auth.hasCurrentAccess() && store.saveSnapshot(snapshot) }) {
                    lastPublished = snapshot
                    lastUpdate = now
                    WidgetRefresh.updatePlacedWidgets(context)
                }
            }
        }
    }
}
