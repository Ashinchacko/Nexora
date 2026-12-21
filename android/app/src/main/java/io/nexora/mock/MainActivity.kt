package io.nexora.mock

import android.content.Context
import android.content.Intent
import android.app.Activity
import android.app.KeyguardManager
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.apps.live.LauncherRegistry
import io.nexora.mock.apps.live.LiveAppsRepository
import io.nexora.mock.apps.live.PreferencesLauncherStore
import io.nexora.mock.apps.live.launcherServerId
import io.nexora.mock.apps.live.observePodmanNotifications
import io.nexora.mock.certificates.CertificateSnapshot
import io.nexora.mock.certificates.certificateNotices
import io.nexora.mock.notifications.data.ServerEventTemplates
import io.nexora.mock.notifications.data.ServerEventType
import io.nexora.mock.ssh.SshConnectAttempt
import io.nexora.mock.ssh.SshTransport
import org.json.JSONObject
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.demo.InMemoryDemoRepository
import io.nexora.mock.design.ProvideNexoraMotion
import io.nexora.mock.files.data.PreferencesFilesStore
import io.nexora.mock.files.live.SftpFilesModel
import io.nexora.mock.auth.Pairing
import io.nexora.mock.notifications.data.NotificationDispatcher
import io.nexora.mock.notifications.data.PersistentNotificationsRepository
import io.nexora.mock.notifications.data.PreferencesNotificationStore
import io.nexora.mock.settings.DisplayPreferenceStore
import io.nexora.mock.terminal.SshTerminalModel
import io.nexora.mock.widgets.WidgetRefresh
import io.nexora.mock.widgets.observeWidgetSnapshots
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val incomingLink = MutableStateFlow<NexoraLink?>(null)
    private val development get() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val auth by lazy { PairedAuthRepository.forContext(applicationContext) }
    private val terminal by lazy { ViewModelProvider(this)[SshTerminalModel::class.java] }
    private val sftp by lazy { ViewModelProvider(this)[SftpFilesModel::class.java] }
    private val filesUnlock = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        sftp.complete(result.resultCode == Activity.RESULT_OK,
            auth.cachedSessionId()?.takeIf { auth.hasCurrentAccess() }, auth.connection.value?.pairing)
    }

    @Suppress("DEPRECATION")
    private fun requestFilesUnlock(sessionId: String, pairing: Pairing) {
        if (!auth.hasCurrentAccess() || auth.cachedSessionId() != sessionId || auth.connection.value?.pairing != pairing) return
        if (!sftp.request(sessionId, pairing)) return
        val keyguard = getSystemService(KeyguardManager::class.java)
        val prompt = keyguard.takeIf { it.isDeviceSecure }
            ?.createConfirmDeviceCredentialIntent("Unlock Nexora Files", "Confirm your device screen lock.")
        if (prompt == null) {
            sftp.promptUnavailable()
        } else {
            try { filesUnlock.launch(prompt) } catch (_: android.content.ActivityNotFoundException) {
                sftp.promptUnavailable()
            }
        }
    }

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
        var launchLink = if (savedInstanceState == null) NexoraLinks.read(intent) else null
        setIntent(Intent(this, MainActivity::class.java))

        val model = ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val (profiles, display, id) = previewPreferences(applicationContext)
                return DashboardViewModel(
                    BundledSnapshotSource(assets), profiles, display, InMemoryDemoRepository(),
                    PreferencesFilesStore(applicationContext), io.nexora.mock.raid.data.PreferencesRaidStore(applicationContext),
                    development, io.nexora.mock.apps.data.PreferencesAppsStore(applicationContext), id, ServerMetrics(auth),
                    LiveAppsRepository(
                        LauncherRegistry(PreferencesLauncherStore(getSharedPreferences("apps_launcher_v1", Context.MODE_PRIVATE))),
                        auth,
                    ),
                ) as T
            }
        })[DashboardViewModel::class.java]

        lifecycleScope.launch {
            auth.state.collect {
                model.metrics.retainOnly(auth.cachedSessionId())
                model.liveApps.retainOnly(auth.cachedSessionId())
                terminal.retainOnly((it as? AuthState.SignedIn)?.session?.id?.takeIf { auth.hasCurrentAccess() })
                when (it) {
                    is AuthState.SignedIn -> if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) sftp.enterForeground()
                    is AuthState.ConnectionLost, is AuthState.Restoring -> sftp.temporarilyOffline(auth.cachedSessionId())
                    else -> sftp.clear()
                }
            }
        }
        // Keep refreshing the same administrator session only while an approved phone transfer needs it.
        lifecycleScope.launch {
            var retry = 3_000L
            while (isActive) {
                delay(retry)
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && sftp.hasActiveTransfers) {
                    when (auth.state.value) {
                        is AuthState.SignedIn, is AuthState.ConnectionLost -> {
                            val state = auth.refresh()
                            retry = if (state is AuthState.ConnectionLost) (retry * 2).coerceAtMost(30_000L) else 9_000L
                        }
                        else -> retry = 3_000L
                    }
                } else retry = 3_000L
            }
        }
        lifecycleScope.launch { auth.connection.collect { sftp.retainPairing(it?.pairing) } }
        lifecycleScope.launch {
            auth.state.map { (it as? AuthState.SignedIn)?.session?.id }.distinctUntilChanged().collectLatest { sessionId ->
                if (sessionId == null) incomingLink.value = null
                WidgetRefresh.accessChanged(applicationContext)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                sftp.enterForeground()
                launch {
                    val restored = if (auth.hasCurrentAccess()) auth.state.value else {
                        auth.beginChecking()
                        auth.refresh()
                    }
                    if (restored is AuthState.SignedIn && auth.hasCurrentAccess()) {
                        incomingLink.compareAndSet(null, launchLink)
                    }
                    launchLink = null
                    var recoveryDelay = 3_000L
                    while (isActive) {
                        val current = auth.state.value
                        val expires = (current as? AuthState.SignedIn)?.session?.expiresAt
                        val interval = if (current is AuthState.ConnectionLost) recoveryDelay
                            else expires?.minus(System.currentTimeMillis())?.coerceIn(100L, 10_000L) ?: 10_000L
                        delay(interval)
                        when (auth.state.value) {
                            is AuthState.SignedIn, is AuthState.ConnectionLost -> {
                                val refreshed = auth.refresh()
                                recoveryDelay = if (refreshed is AuthState.ConnectionLost)
                                    (recoveryDelay * 2).coerceAtMost(30_000L) else 3_000L
                            }
                            else -> recoveryDelay = 3_000L
                        }
                    }
                }
                auth.state.map { (it as? AuthState.SignedIn)?.session?.id }.distinctUntilChanged().collectLatest { session ->
                    if (session != null && auth.hasCurrentAccess()) coroutineScope {
                        launch {
                            while (isActive) {
                                delay(5_000)
                                if (!auth.hasCurrentAccess()) continue
                                if (model.state.value.profile != null) model.demo.advance(5)
                            }
                        }
                        launch { observeWidgetSnapshots(applicationContext, model) }
                        launch {
                            val connection = auth.connection.value ?: return@launch
                            val serverName = connection.server?.name ?: "Server"
                            val notifications = withContext(Dispatchers.IO) { notificationsFor(applicationContext) }
                            observePodmanNotifications(model.liveApps, notifications, session,
                                launcherServerId(connection.pairing), serverName)
                        }
                        launch {
                            val connection = auth.connection.value ?: return@launch
                            val pairing = connection.pairing
                            if (pairing.ssh == null) return@launch
                            val transport = SshTransport(applicationContext)
                            val notifications = withContext(Dispatchers.IO) { notificationsFor(applicationContext) }
                            val profileId = model.state.value.profile?.id ?: launcherServerId(pairing)
                            val allowed = { auth.hasCurrentAccess() && auth.connection.value?.pairing == pairing }
                            while (isActive) {
                                if (allowed()) {
                                    try {
                                        val snapshot = withContext(Dispatchers.IO) {
                                            SshConnectAttempt().use { attempt ->
                                                CertificateSnapshot.decode(JSONObject(
                                                    transport.certificatesStatus(pairing, null, attempt, allowed)))
                                            }
                                        }
                                        if (allowed()) withContext(Dispatchers.IO) {
                                            for (notice in certificateNotices(snapshot)) {
                                                val type = when (notice.kind) {
                                                    "expiring" -> ServerEventType.CERTIFICATE_EXPIRING
                                                    "expired" -> ServerEventType.CERTIFICATE_EXPIRED
                                                    "renewal_failed" -> ServerEventType.CERTIFICATE_RENEWAL_FAILED
                                                    "renewed" -> ServerEventType.CERTIFICATE_RENEWED
                                                    else -> ServerEventType.CERTIFICATE_CONFIGURATION_FAILED
                                                }
                                                notifications.accept(ServerEventTemplates.create(notice.id, profileId,
                                                    connection.server?.name ?: "Server", type, notice.observedAtMs,
                                                    detail = notice.detail))
                                            }
                                        }
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        // A server without the optional certificate helper has no events to deliver.
                                    }
                                }
                                delay(90_000)
                            }
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            val notifications = withContext(Dispatchers.IO) { notificationsFor(applicationContext) }
            setContent {
                ProvideNexoraMotion {
                    AuthenticatedApp(
                        model, auth, notifications, development, startup, incomingLink,
                        terminal = terminal,
                        sftp = sftp,
                        unlockFiles = ::requestFilesUnlock,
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

    override fun onStop() {
        if (!isChangingConfigurations) {
            terminal.clear()
            sftp.leaveForeground()
        }
        super.onStop()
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

/** Prefer an existing paired preview profile, retaining the original local profile on upgrade. */
internal fun previewPreferences(context: Context): Triple<DemoProfileStore, DisplayPreferenceStore, String> {
    val paired = context.getSharedPreferences("paired_simulation_profile", Context.MODE_PRIVATE)
    val legacy = context.getSharedPreferences("demo_server", Context.MODE_PRIVATE)
    val useLegacy = !paired.contains("display_name") && legacy.contains("display_name")
    val displayFile = if (useLegacy) "demo_ui_preferences" else "paired_simulation_display"
    return Triple(
        DemoProfileStore(if (useLegacy) legacy else paired),
        DisplayPreferenceStore(context.getSharedPreferences(displayFile, Context.MODE_PRIVATE)),
        if (useLegacy) ServerProfile.DEMO_ID else "paired-simulation",
    )
}
