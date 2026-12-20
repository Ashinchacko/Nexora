package io.nexora.mock.apps.live

import android.content.SharedPreferences
import io.nexora.mock.apps.launcher.safeWebUrl
import io.nexora.mock.apps.store.appIconProfileHash
import io.nexora.mock.apps.store.launcherIconCategories
import io.nexora.mock.auth.Pairing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val MaxEntries = 128
private const val MaxAssociations = 32
private val serverKey = Regex("[a-f0-9]{64}")
private val entryId = Regex("[a-f0-9-]{36}")
private val iconFile = Regex("[a-f0-9-]{36}\\.png")

internal fun launcherServerId(pairing: Pairing): String =
    appIconProfileHash("${pairing.fingerprint}\n${pairing.address}")

internal data class AppAssociation(val context: String, val kind: PodmanKind, val id: String, val name: String)

internal data class LauncherEntry(
    val id: String,
    val name: String,
    val url: String,
    val description: String = "",
    val iconKey: String = "generic",
    val associations: List<AppAssociation> = emptyList(),
)

internal fun normalizedLauncherEntry(entry: LauncherEntry, serverId: String): LauncherEntry? {
    if (!serverKey.matches(serverId) || !entryId.matches(entry.id)) return null
    val name = entry.name.trim()
    val url = entry.url.trim()
    val description = entry.description.trim()
    if (name.length !in 1..100 || name.any(Char::isISOControl) || !safeWebUrl(url) ||
        description.length > 400 || description.any { it.isISOControl() && it != '\n' }) return null
    val prefix = "local-icon:$serverId/"
    val icon = entry.iconKey
    if (icon != "generic" && icon !in launcherIconCategories &&
        (!icon.startsWith(prefix) || !iconFile.matches(icon.removePrefix(prefix)))) return null
    if (entry.associations.size > MaxAssociations || entry.associations.any {
            it.kind !in setOf(PodmanKind.Containers, PodmanKind.Services) ||
                !validRuntimeContext(it.context) || !it.kind.validId(it.id) ||
                it.name.length !in 1..256 || it.name.any(Char::isISOControl)
        }) return null
    return entry.copy(name = name, url = url, description = description,
        associations = entry.associations.distinctBy { Triple(it.context, it.kind, it.id) })
}

internal object LauncherCodec {
    fun encode(entries: List<LauncherEntry>): String = JSONObject().put("version", 1)
        .put("apps", JSONArray(entries.map { entry ->
            JSONObject().put("id", entry.id).put("name", entry.name).put("url", entry.url)
                .put("description", entry.description).put("icon", entry.iconKey)
                .put("associations", JSONArray(entry.associations.map {
                    JSONObject().put("context", it.context).put("kind", it.kind.path)
                        .put("id", it.id).put("name", it.name)
                }))
        })).toString()

    fun decode(snapshot: String?): List<LauncherEntry> {
        if (snapshot == null || snapshot.length > 3_000_000) return emptyList()
        return runCatching {
            val root = JSONObject(snapshot)
            require(root.optInt("version") == 1)
            root.optJSONArray("apps").objects().take(MaxEntries).mapNotNull { entry ->
                runCatching {
                    LauncherEntry(entry.getString("id"), entry.getString("name"), entry.getString("url"),
                        entry.optString("description"), entry.optString("icon", "generic"),
                        entry.optJSONArray("associations").objects().take(MaxAssociations).mapNotNull association@ {
                            val kind = PodmanKind.entries.firstOrNull { kind -> kind.path == it.optString("kind") }
                                ?: return@association null
                            AppAssociation(it.getString("context"), kind, it.getString("id"), it.getString("name"))
                        })
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }
}

internal interface LauncherStore {
    fun read(serverId: String): String?
    fun write(serverId: String, snapshot: String): Boolean
}

internal class PreferencesLauncherStore(private val preferences: SharedPreferences) : LauncherStore {
    override fun read(serverId: String) = preferences.getString(serverId, null)
    override fun write(serverId: String, snapshot: String) =
        preferences.edit().putString(serverId, snapshot).commit()
}

internal class LauncherRegistry(private val store: LauncherStore) {
    private val lock = Mutex()
    private val cache = LinkedHashMap<String, List<LauncherEntry>>()

    fun cached(serverId: String): List<LauncherEntry>? = synchronized(cache) { cache[serverId] }

    private fun remember(serverId: String, entries: List<LauncherEntry>) = synchronized(cache) {
        cache.remove(serverId)
        cache[serverId] = entries
        if (cache.size > 8) cache.remove(cache.keys.first())
        entries
    }

    private fun read(serverId: String) = LauncherCodec.decode(store.read(serverId))
        .mapNotNull { normalizedLauncherEntry(it, serverId) }.distinctBy(LauncherEntry::id)

    suspend fun entries(serverId: String): List<LauncherEntry> = withContext(Dispatchers.IO) {
        require(serverKey.matches(serverId))
        lock.withLock { cached(serverId) ?: remember(serverId, read(serverId)) }
    }

    suspend fun save(serverId: String, entry: LauncherEntry): Boolean = withContext(Dispatchers.IO) {
        val validated = normalizedLauncherEntry(entry, serverId) ?: return@withContext false
        lock.withLock {
            val previous = read(serverId)
            val updated = if (previous.any { it.id == validated.id }) {
                previous.map { if (it.id == validated.id) validated else it }
            } else previous + validated
            val saved = updated.size <= MaxEntries && store.write(serverId, LauncherCodec.encode(updated))
            if (saved) remember(serverId, updated)
            saved
        }
    }

    suspend fun remove(serverId: String, id: String): Boolean = withContext(Dispatchers.IO) {
        require(serverKey.matches(serverId))
        lock.withLock {
            val previous = read(serverId)
            val updated = previous.filterNot { it.id == id }
            val saved = updated.size != previous.size && store.write(serverId, LauncherCodec.encode(updated))
            if (saved) remember(serverId, updated)
            saved
        }
    }
}

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)
