package io.nexora.mock

import android.content.SharedPreferences
import io.nexora.mock.demo.DemoRepository
import io.nexora.mock.files.data.FilesRepository
import io.nexora.mock.files.data.FilesStore
import io.nexora.mock.raid.data.RaidStore
import io.nexora.mock.apps.data.AppsStore
import io.nexora.mock.apps.data.MemoryAppsStore
import io.nexora.mock.apps.live.LiveAppsRepository
import io.nexora.mock.settings.DisplayPreferenceStore
import io.nexora.mock.settings.DisplayPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A local demo identity, never a connection target or credential container. */
internal data class ServerProfile(val id: String, val name: String, val address: String) {
    fun edited(name: String, address: String): ServerProfile {
        require(name.isNotBlank()) { "A display name is required" }
        return copy(name = name.trim(), address = address.trim())
    }
    companion object { const val DEMO_ID = "bundled-demo" }
}

internal interface ProfileStore {
    fun read(): ServerProfile?
    fun save(profile: ServerProfile)
}

/** Existing preference file/keys intentionally retained; no destructive migration. */
internal class DemoProfileStore(private val preferences: SharedPreferences) : ProfileStore {
    override fun read(): ServerProfile? {
        val name = preferences.getString("display_name", null)?.takeIf { it.isNotBlank() } ?: return null
        return ServerProfile(preferences.getString("profile_id", ServerProfile.DEMO_ID) ?: ServerProfile.DEMO_ID,
            name, preferences.getString("address", "").orEmpty())
    }
    override fun save(profile: ServerProfile) {
        preferences.edit().putString("profile_id", profile.id).putString("display_name", profile.name)
            .putString("address", profile.address).apply()
    }
}

internal sealed interface SnapshotState {
    data object Loading : SnapshotState
    data object Unavailable : SnapshotState
    data class Ready(val snapshot: Snapshot) : SnapshotState
}

internal fun loadSnapshot(source: SnapshotSource): SnapshotState = try {
    SnapshotState.Ready(source.load())
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    SnapshotState.Unavailable
}

internal enum class ServiceSort { Name, Status }
internal data class ServiceQuery(val text: String = "", val status: String? = null, val sort: ServiceSort = ServiceSort.Name)
internal fun queryServices(services: List<ServiceReading>, query: ServiceQuery): List<ServiceReading> {
    val matching = services.filter {
        (query.status == null || it.status == query.status) &&
            (it.name.contains(query.text.trim(), true) || it.description.contains(query.text.trim(), true))
    }
    return when (query.sort) {
        ServiceSort.Name -> matching.sortedBy { it.name.lowercase() }
        ServiceSort.Status -> matching.sortedWith(compareBy<ServiceReading> {
            listOf("Failed", "Unavailable", "Stopped", "Running").indexOf(it.status)
        }.thenBy { it.name.lowercase() })
    }
}

internal data class ProfileScreenState(val services: ServiceQuery = ServiceQuery(), val mountSearch: String = "")
internal data class DashboardState(
    val profile: ServerProfile? = null,
    val snapshot: SnapshotState = SnapshotState.Loading,
    val screens: Map<String, ProfileScreenState> = emptyMap(),
    val display: DisplayPreferences = DisplayPreferences(),
) {
    val screen: ProfileScreenState get() = screens[profile?.id] ?: ProfileScreenState()
    fun withScreen(value: ProfileScreenState): DashboardState = profile?.let { copy(screens = screens + (it.id to value)) } ?: this
}

/** Injected by the activity; snapshot I/O never runs in a composable or on the main thread. */
internal class DashboardViewModel(private val source: SnapshotSource, private val profiles: ProfileStore,
    private val preferences: DisplayPreferenceStore, val demo: DemoRepository,
    private val filesStore: FilesStore, private val raidStore: RaidStore, private val development: Boolean,
    private val appsStore: AppsStore = MemoryAppsStore(),
    private val defaultProfileId: String = ServerProfile.DEMO_ID,
    val metrics: ServerMetrics, val liveApps: LiveAppsRepository) : ViewModel() {
    private val stores = mutableMapOf<String, ProfileStorage>()

    override fun onCleared() {
        liveApps.close()
        super.onCleared()
    }

    /** Reuse one inventory/authorization boundary across navigation and rotation. */
    suspend fun storageFor(profileId: String): ProfileStorage = withContext(Dispatchers.IO) {
        synchronized(stores) {
            require(profileId in stores || stores.size < 16) { "Storage profile limit reached" }
            stores.getOrPut(profileId) { ProfileStorage(profileId, raidStore, filesStore, development, appsStore) }
        }
    }
    suspend fun filesFor(profileId: String): FilesRepository = storageFor(profileId).files

    private val mutable = MutableStateFlow(profiles.read().let { profile -> DashboardState(profile = profile,
        display = profile?.id?.let(preferences::read) ?: DisplayPreferences()) })
    val state: StateFlow<DashboardState> = mutable.asStateFlow()
    private var loading = false
    init { reload() }
    fun reload() {
        if (loading) return
        loading = true
        mutable.value = mutable.value.copy(snapshot = SnapshotState.Loading)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { loadSnapshot(source) }
                mutable.value = mutable.value.copy(snapshot = result)
            } finally { loading = false }
        }
    }
    fun saveProfile(name: String, address: String) {
        val profile = (mutable.value.profile ?: ServerProfile(defaultProfileId, "Nexora demo", "")).edited(name, address)
        profiles.save(profile)
        mutable.value = mutable.value.copy(profile = profile, display = preferences.read(profile.id))
    }
    fun display(change: (DisplayPreferences) -> DisplayPreferences) {
        val old = mutable.value; val id = old.profile?.id ?: return
        val display = change(old.display)
        preferences.write(id, display)
        mutable.value = old.copy(display = display)
    }
    fun services(query: ServiceQuery) { mutable.value = mutable.value.withScreen(mutable.value.screen.copy(services = query)) }
    fun mounts(text: String) { mutable.value = mutable.value.withScreen(mutable.value.screen.copy(mountSearch = text)) }
}
