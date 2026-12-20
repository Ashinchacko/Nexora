package io.nexora.mock.files.live

import io.nexora.mock.files.data.FilesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class LiveBookmark(val target: FileTarget, val name: String, val directory: Boolean)

internal data class LiveHistoryState(
    val favorites: List<LiveBookmark> = emptyList(),
    val recent: List<LiveBookmark> = emptyList(),
)

/** Retains only display metadata, namespaced by the verified pairing identity. */
internal class LiveFilesHistory(serverId: String, private val store: FilesStore) {
    private val key = "live_files_history:$serverId"
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(load())
    val state: StateFlow<LiveHistoryState> = mutableState.asStateFlow()

    suspend fun toggle(bookmark: LiveBookmark) = update { current ->
        if (!bookmark.valid()) throw invalidBookmark()
        val remaining = current.favorites.filterNot { it.target == bookmark.target }
        val favorites = if (remaining.size == current.favorites.size) {
            if (remaining.size >= MAX_FAVORITES) {
                throw LiveFilesFailure("favorites_limit", "Remove a favorite before adding another.")
            }
            remaining + bookmark
        } else {
            remaining
        }
        current.copy(favorites = favorites)
    }

    suspend fun record(bookmark: LiveBookmark) = update { current ->
        if (!bookmark.valid()) throw invalidBookmark()
        val recent = listOf(bookmark) + current.recent.filterNot { it.target == bookmark.target }
        current.copy(recent = recent.take(MAX_RECENT))
    }

    suspend fun clearRecent() = update { it.copy(recent = emptyList()) }

    suspend fun rename(old: FileTarget, newName: String) = update { current ->
        if (!old.valid() || old.path.isEmpty()) throw invalidBookmark()
        if (!validLiveFileName(newName)) throw LiveFilesFailure("invalid_name", "Enter a valid file or folder name.")
        val parent = old.path.substringBeforeLast('/', "")
        val newPath = if (parent.isEmpty()) newName else "$parent/$newName"
        current.copy(
            favorites = current.favorites.remap(old, newPath, newName),
            recent = current.recent.remap(old, newPath, newName),
        )
    }

    private suspend fun update(change: (LiveHistoryState) -> LiveHistoryState): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val previous = mutableState.value
            val next = change(previous)
            if (next != previous) {
                try {
                    store.save(key, next.encode())
                } catch (_: Exception) {
                    throw LiveFilesFailure("history_unavailable", "Could not save Files favorites and recent items.")
                }
                mutableState.value = next
            }
        }
    }

    private fun load(): LiveHistoryState = try {
        val saved = store.load(key)
        if (saved.isNullOrEmpty() || saved.length > MAX_SERIALIZED) {
            LiveHistoryState()
        } else {
            val json = JSONObject(saved)
            require(json.integer("version") == VERSION)
            LiveHistoryState(
                favorites = json.getJSONArray("favorites").bookmarks(MAX_FAVORITES),
                recent = json.getJSONArray("recent").bookmarks(MAX_RECENT),
            )
        }
    } catch (_: Exception) {
        LiveHistoryState()
    }

    private companion object {
        const val VERSION = 1L
        const val MAX_FAVORITES = 100
        const val MAX_RECENT = 30
        const val MAX_SERIALIZED = 640_000
    }

    private fun LiveHistoryState.encode(): String = JSONObject()
        .put("version", VERSION)
        .put("favorites", favorites.encode())
        .put("recent", recent.encode())
        .toString()
        .also { check(it.length <= MAX_SERIALIZED) }

    private fun JSONArray.bookmarks(limit: Int): List<LiveBookmark> {
        require(length() <= limit)
        return objects { saved ->
            LiveBookmark(
                target = FileTarget(saved.string("location_id"), saved.string("path")),
                name = saved.string("name"),
                directory = saved.boolean("directory"),
            ).also { require(it.valid()) }
        }.distinctBy(LiveBookmark::target)
    }
}

private fun List<LiveBookmark>.encode(): JSONArray = JSONArray().also { array ->
    forEach { bookmark ->
        array.put(
            JSONObject()
                .put("location_id", bookmark.target.locationId)
                .put("path", bookmark.target.path)
                .put("name", bookmark.name)
                .put("directory", bookmark.directory),
        )
    }
}

private fun List<LiveBookmark>.remap(old: FileTarget, newPath: String, newName: String): List<LiveBookmark> =
    map { bookmark ->
        val target = bookmark.target
        when {
            target.locationId != old.locationId -> bookmark
            target.path == old.path -> bookmark.copy(target = target.copy(path = newPath), name = newName)
            target.path.startsWith("${old.path}/") ->
                bookmark.copy(target = target.copy(path = newPath + target.path.removePrefix(old.path)))
            else -> bookmark
        }
    }.filter(LiveBookmark::valid).distinctBy(LiveBookmark::target)

private fun LiveBookmark.valid(): Boolean =
    target.valid() && name.length in 1..256 && name.none(Char::isISOControl)

private fun FileTarget.valid(): Boolean =
    locationId.length in 1..128 && locationId.none(Char::isISOControl) &&
        path.length <= 2048 && path.toByteArray(Charsets.UTF_8).size <= 2048 &&
        (path.isEmpty() || path.split('/').all(::validLiveFileName))

private fun invalidBookmark() = LiveFilesFailure("invalid_path", "This Files item could not be saved.")
