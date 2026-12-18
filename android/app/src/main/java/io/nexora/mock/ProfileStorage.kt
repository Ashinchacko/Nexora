package io.nexora.mock

import io.nexora.mock.files.data.*
import io.nexora.mock.raid.data.*
import io.nexora.mock.apps.data.*

/** One lock linearizes changes to volume availability with virtual file authorization and commit. */
internal class ProfileStorage(profileId: String, raidStore: RaidStore, filesStore: FilesStore, development: Boolean, appsStore: AppsStore = MemoryAppsStore()) {
    private val lock = Any()
    private val inventory = PersistentRaidRepository(profileId, raidStore, development = development)
    private fun locations(s: RaidState) = s.arrays.map { a -> FileVolume(a.id, a.name, a.volumePath,
        s.persistenceWarning == null && s.mountedAvailable(a) && a.mountPath == a.volumePath,
        "${a.level.name} · ${s.status(a)}") }
    private val fileInventory = PersistentFilesRepository(profileId, filesStore, { locations(inventory.state.value) }, lock)
    val files: FilesRepository = fileInventory
    val apps: AppsRepository = PersistentAppsRepository(profileId, appsStore, {
        val readable = fileInventory.state.value.volumes.mapTo(mutableSetOf()) { it.id }
        locations(inventory.state.value).map { it.copy(available = it.available && it.id in readable) }
    })
    val raid: RaidRepository = object : RaidRepository {
        override val state = inventory.state
        override fun preview(operation: RaidOperation) = synchronized(lock) { inventory.preview(operation) }
        private fun transition(run: () -> RaidResult): RaidResult = synchronized(lock) {
            val before = locations(state.value); val result = run()
            if (before != locations(state.value)) fileInventory.refreshVolumes()
            result
        }
        override fun dispatch(request: RaidRequest) = transition { inventory.dispatch(request) }
        override fun advance(seconds: Long) = transition { inventory.advance(seconds) }
    }
}
