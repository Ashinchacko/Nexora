package io.nexora.mock.files.data

import org.json.JSONArray
import org.json.JSONObject

internal object FilesCodec {
    private fun strings(values: Collection<String>) = JSONArray(values.toList())
    private fun JSONArray.strings() = (0 until length()).map { getString(it) }
    fun encode(s: FilesState): String = JSONObject().put("version", 1).put("now", s.now).put("next", s.nextTransferId)
        .put("favorites", strings(s.favorites)).put("recents", strings(s.recents))
        .put("entries", JSONArray(s.entries.map { f -> JSONObject().put("path", f.path).put("directory", f.directory).put("kind", f.kind.name)
            .put("size", f.sizeBytes).put("modified", f.modifiedAt).put("owner", f.owner).put("group", f.group).put("mode", f.mode)
            .put("text", f.text ?: JSONObject.NULL).put("metadata", JSONObject(f.metadata)) }))
        .put("transfers", JSONArray(s.transfers.map { t -> JSONObject().put("id", t.id).put("name", t.name).put("direction", t.direction.name)
            .put("destination", t.destination).put("size", t.sizeBytes).put("done", t.transferredBytes).put("status", t.status.name)
            .put("speed", t.speedBytesPerSecond).put("fail", t.failAtPercent ?: JSONObject.NULL).put("error", t.error ?: JSONObject.NULL)
            .put("sources", strings(t.sourcePaths)) })).toString()
    fun decode(raw: String?): FilesState? {
        if (raw == null) return null
        require(raw.length <= PersistentFilesRepository.MAX_SERIALIZED)
        val o = JSONObject(raw); require(o.getInt("version") == 1)
        val files = o.getJSONArray("entries"); require(files.length() <= PersistentFilesRepository.MAX_ENTRIES)
        val transfers = o.getJSONArray("transfers"); require(transfers.length() <= PersistentFilesRepository.MAX_TRANSFERS)
        return FilesState(
            entries = (0 until files.length()).map { i -> val f = files.getJSONObject(i); val meta = f.getJSONObject("metadata")
                VirtualFile(f.getString("path"), f.getBoolean("directory"), FileKind.valueOf(f.getString("kind")), f.getLong("size"), f.getLong("modified"),
                    f.getString("owner"), f.getString("group"), f.getString("mode"), if (f.isNull("text")) null else f.getString("text"), meta.keys().asSequence().associateWith { meta.getString(it) }) },
            favorites = o.getJSONArray("favorites").strings().toSet(), recents = o.getJSONArray("recents").strings(),
            transfers = (0 until transfers.length()).map { i -> val t = transfers.getJSONObject(i)
                FileTransfer(t.getString("id"), t.getString("name"), TransferDirection.valueOf(t.getString("direction")), t.getString("destination"), t.getLong("size"), t.getLong("done"), TransferStatus.valueOf(t.getString("status")), t.getLong("speed"), if (t.isNull("fail")) null else t.getInt("fail"), if (t.isNull("error")) null else t.getString("error"), t.getJSONArray("sources").strings()) },
            now = o.getLong("now"), nextTransferId = o.getLong("next")
        ).also(::validate)
    }
    fun validate(s: FilesState) {
        require(s.entries.size in 1..PersistentFilesRepository.MAX_ENTRIES && s.entries.map { it.path }.distinct().size == s.entries.size)
        require(s.entries.any { it.path == "/" && it.directory })
        require(s.now in 0..253402300799000L && s.nextTransferId > 0 && s.nextTransferId < Long.MAX_VALUE)
        s.entries.forEach { f ->
            require(VirtualPaths.canonical(f.path) == f.path)
            require(f.path == "/" || s.entries.any { it.path == f.parentPath && it.directory }) { "Missing parent folder" }
            require(f.directory == (f.kind == FileKind.Folder) && f.sizeBytes in 0..10_737_418_240L)
            require(f.modifiedAt in 0..253402300799000L)
            require(f.mode.matches(Regex("[0-7]{3}")))
            require(f.owner.matches(Regex("[a-zA-Z_][a-zA-Z0-9_-]{0,31}")) && f.group.matches(Regex("[a-zA-Z_][a-zA-Z0-9_-]{0,31}")))
            require(f.text == null || (f.editable && f.text.length <= PersistentFilesRepository.MAX_TEXT && '\u0000' !in f.text))
            require(f.metadata.size <= 20 && f.metadata.all { it.key.length <= 100 && it.value.length <= 1000 })
        }
        require(s.favorites.size <= PersistentFilesRepository.MAX_ENTRIES && s.recents.size <= 30 && s.recents.distinct().size == s.recents.size)
        require((s.favorites + s.recents).all { p -> s.entries.any { it.path == p } })
        require(s.transfers.size <= PersistentFilesRepository.MAX_TRANSFERS && s.transfers.map { it.id }.distinct().size == s.transfers.size)
        require(s.transfers.count { it.status in setOf(TransferStatus.Queued, TransferStatus.Running) } <= 10)
        s.transfers.forEach { t ->
            require(t.id.startsWith("transfer-") && (t.id.removePrefix("transfer-").toLongOrNull() ?: -1) in 1 until s.nextTransferId)
            require(t.name.isNotBlank() && t.name.length <= 120 && t.error.orEmpty().length <= 1000)
            require(VirtualPaths.canonical(t.destination) == t.destination)
            require(t.sizeBytes in 0..10_737_418_240_000L && t.transferredBytes in 0..t.sizeBytes && t.speedBytesPerSecond in 0..524288L)
            require(t.failAtPercent == null || t.failAtPercent in 1..99)
            require(t.sourcePaths.size <= PersistentFilesRepository.MAX_ENTRIES && t.sourcePaths.all { VirtualPaths.canonical(it) == it })
            if (t.direction == TransferDirection.Upload) VirtualPaths.name(t.name)
        }
    }
}
