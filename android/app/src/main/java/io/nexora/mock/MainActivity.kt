package io.nexora.mock

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.MockAuthRepository
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.demo.InMemoryDemoRepository
import io.nexora.mock.design.ProvideNexoraMotion
import io.nexora.mock.files.data.PreferencesFilesStore
import io.nexora.mock.notifications.data.NotificationDispatcher
import io.nexora.mock.notifications.data.PersistentNotificationsRepository
import io.nexora.mock.notifications.data.PreferencesNotificationStore
import io.nexora.mock.settings.DisplayPreferenceStore
import io.nexora.mock.widgets.WidgetRefresh
import io.nexora.mock.widgets.observeWidgetSnapshots
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val incomingLink = MutableStateFlow<NexoraLink?>(null)
    private val development get() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val auth by lazy { MockAuthRepository.forContext(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Nexora)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33) {
            setRecentsScreenshotEnabled(false)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        val startup = !hasStarted.getAndSet(true)
        val launchLink = if (savedInstanceState == null) NexoraLinks.read(intent) else null
        setIntent(Intent(this, MainActivity::class.java))

        fun dashboard(key: String, profileFile: String, displayFile: String, profileId: String) = ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = DashboardViewModel(
                BundledSnapshotSource(assets), DemoProfileStore(getSharedPreferences(profileFile, MODE_PRIVATE)),
                DisplayPreferenceStore(getSharedPreferences(displayFile, MODE_PRIVATE)), InMemoryDemoRepository(),
                PreferencesFilesStore(applicationContext), io.nexora.mock.raid.data.PreferencesRaidStore(applicationContext),
                development,
                io.nexora.mock.apps.data.PreferencesAppsStore(applicationContext),
                profileId,
            ) as T
        })[key, DashboardViewModel::class.java]
        val model = dashboard("demo-dashboard", "demo_server", "demo_ui_preferences", ServerProfile.DEMO_ID)
        val pairedDashboard = dashboard("paired-dashboard", "paired_simulation_profile", "paired_simulation_display", "paired-simulation")
        val live = ViewModelProvider(this)[PairedAuthViewModel::class.java].repository

        lifecycleScope.launch {
            val restored = auth.refresh()
            if (restored is AuthState.SignedIn) incomingLink.compareAndSet(null, launchLink)
            auth.state.map { (it as? AuthState.SignedIn)?.session?.id }.distinctUntilChanged().collectLatest { sessionId ->
                if (sessionId == null) incomingLink.value = null
                WidgetRefresh.accessChanged(applicationContext)
            }
        }
        lifecycleScope.launch {
            auth.state.map { state ->
                when (state) {
                    is AuthState.SignedIn -> state.session
                    is AuthState.PasswordChangeRequired -> state.session
                    else -> null
                }
            }.distinctUntilChanged().collectLatest { session ->
                if (session != null) {
                    delay((session.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
                    auth.refresh()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    while (isActive) {
                        val current = live.refresh() as? AuthState.SignedIn
                        val untilExpiry = current?.session?.expiresAt?.minus(System.currentTimeMillis()) ?: 30_000L
                        delay(untilExpiry.coerceIn(100L, 30_000L))
                    }
                }
                launch {
                    live.state.map { it is AuthState.SignedIn }.distinctUntilChanged().collectLatest { signedIn ->
                        while (signedIn && isActive) {
                            delay(5_000)
                            val profile = pairedDashboard.state.value.profile ?: continue
                            pairedDashboard.demo.advance(5)
                            if (pairedDashboard.demo.state.value.powerState == "Running") {
                                pairedDashboard.storageFor(profile.id).apps.advance(5)
                            }
                        }
                    }
                }
                auth.refresh()
                combine(auth.state, live.pairing) { demoAuth, pairing -> demoAuth is AuthState.SignedIn && pairing == null }
                    .distinctUntilChanged().collectLatest { signedIn ->
                    if (signedIn) coroutineScope {
                        launch {
                            while (isActive) {
                                delay(5_000)
                                if (!auth.hasCurrentAccess()) {
                                    auth.refresh()
                                    break
                                }
                                val profile = model.state.value.profile ?: continue
                                model.demo.advance(5)
                                if (model.demo.state.value.powerState == "Running") model.storageFor(profile.id).apps.advance(5)
                            }
                        }
                        launch { observeWidgetSnapshots(applicationContext, model) }
                    }
                }
            }
        }

        lifecycleScope.launch {
            val notifications = withContext(Dispatchers.IO) { notificationsFor(applicationContext) }
            setContent {
                ProvideNexoraMotion {
                    AuthenticatedApp(
                        model, pairedDashboard, auth, live, notifications, development, startup, incomingLink,
                        onLinkHandled = { incomingLink.compareAndSet(it, null) },
                        updateSystemBars = { dark ->
                            WindowCompat.getInsetsController(window, window.decorView).apply {
                                isAppearanceLightStatusBars = !dark
                                isAppearanceLightNavigationBars = !dark
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(Intent(this, MainActivity::class.java))
        incomingLink.value = if (auth.hasCurrentAccess()) NexoraLinks.read(intent) else null
    }

    companion object {
        private val hasStarted = AtomicBoolean()
        private var repository: PersistentNotificationsRepository? = null

        @Synchronized
        private fun notificationsFor(context: Context): PersistentNotificationsRepository =
            repository ?: PersistentNotificationsRepository(
                PreferencesNotificationStore(context), NotificationDispatcher(context),
            ).also { repository = it }
    }
}

internal class PairedAuthViewModel(application: Application) : AndroidViewModel(application) {
    val repository = PairedAuthRepository(application)
}
