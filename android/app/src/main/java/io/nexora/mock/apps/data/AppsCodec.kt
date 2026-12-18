package io.nexora.mock.apps.data

import org.json.JSONArray
import org.json.JSONObject

internal object AppsCodec {
    const val MAX_SIZE = 512 * 1024
    private fun obj(vararg p: Pair<String, Any?>) = JSONObject().apply { p.forEach { put(it.first, it.second ?: JSONObject.NULL) } }
    private fun JSONObject.text(k: String): String? = if (isNull(k)) null else getString(k)
    private fun JSONObject.strings(k: String) = getJSONArray(k).let { a -> require(a.length() <= 256); (0 until a.length()).map { a.getString(it) } }
    private fun <T> JSONObject.list(k: String, f: (JSONObject) -> T): List<T> = getJSONArray(k).let { a -> require(a.length() <= 256); (0 until a.length()).map { f(a.getJSONObject(it)) } }
    fun encode(s: AppsState): String = obj("v" to AppsCatalog.SCHEMA_VERSION, "now" to s.now, "next" to s.nextId, "rev" to s.revision, "order" to JSONArray(s.order),
        "shortcuts" to JSONArray(s.shortcuts.map { obj("id" to it.id, "name" to it.name, "url" to it.url, "pin" to it.pinned, "iconKey" to it.iconKey) }),
        "apps" to JSONArray(s.apps.map { obj(
            "id" to it.id, "catalog" to it.catalogId, "name" to it.name, "mode" to it.mode.name,
            "version" to it.version, "port" to it.port, "volume" to it.volumeId, "path" to it.storagePath,
            "status" to it.status.name, "pin" to it.pinned, "cpu" to it.cpuPercent, "memory" to it.memoryBytes,
            "env" to JSONObject(it.environment), "availableVersion" to it.availableVersion,
            "kind" to it.kind.name, "iconKey" to it.iconKey, "progress" to it.progress,
            "localFile" to it.localMetadata?.fileName, "localSize" to it.localMetadata?.sizeBytes, "localType" to it.localMetadata?.type?.name
        ) }),
        "resources" to JSONArray(s.resources.map { obj("id" to it.id, "app" to it.appId, "name" to it.name, "kind" to it.kind.name, "status" to it.status.name, "deps" to JSONArray(it.dependencies), "image" to it.image, "size" to it.sizeBytes) }),
        "jobs" to JSONArray(s.jobs.map { obj("id" to it.id, "app" to it.appId, "stage" to it.stage.name, "elapsed" to it.elapsedSeconds, "error" to it.error) }),
        "logs" to JSONArray(s.logs.map { obj("at" to it.at, "app" to it.appId, "message" to it.message) })).toString().also { require(it.length <= MAX_SIZE) }
    fun decode(raw: String): AppsState {
        require(raw.length <= MAX_SIZE)
        val o = JSONObject(raw)
        val schema = o.getInt("v")
        require(schema == 1 || schema == AppsCatalog.SCHEMA_VERSION)
        val legacy = schema == 1
        return AppsState(
            o.list("shortcuts") { AppShortcut(it.getString("id"), it.getString("name"), it.getString("url"), it.getBoolean("pin"), if (legacy) null else it.text("iconKey")) },
            o.list("apps") { a -> ManagedApp(
                id = a.getString("id"),
                catalogId = a.getString("catalog"),
                name = a.getString("name"),
                mode = AppMode.valueOf(a.getString("mode")),
                version = a.getString("version"),
                port = a.getInt("port"),
                volumeId = a.getString("volume"),
                storagePath = a.getString("path"),
                status = AppStatus.valueOf(a.getString("status")),
                pinned = a.getBoolean("pin"),
                cpuPercent = a.getDouble("cpu"),
                memoryBytes = a.getLong("memory"),
                environment = a.getJSONObject("env").let { e -> e.keys().asSequence().associateWith(e::getString) },
                availableVersion = if (legacy) null else a.text("availableVersion"),
                kind = if (legacy) AppKind.ServerApp else AppKind.valueOf(a.getString("kind")),
                iconKey = if (legacy) null else a.text("iconKey"),
                progress = if (legacy) 0 else a.getInt("progress"),
                localMetadata = if (a.isNull("localFile")) null else LocalAppMetadata(a.getString("localFile"), a.getLong("localSize"), LocalAppType.valueOf(a.getString("localType")))
            ) },
            o.list("resources") { AppResource(it.getString("id"), it.getString("app"), it.getString("name"), ResourceKind.valueOf(it.getString("kind")), AppStatus.valueOf(it.getString("status")), it.strings("deps"), it.text("image"), it.getLong("size")) },
            o.list("jobs") { AppJob(it.getString("id"), it.getString("app"), InstallStage.valueOf(it.getString("stage")), it.getLong("elapsed"), it.text("error")) },
            o.list("logs") { AppLog(it.getLong("at"), it.getString("app"), it.getString("message")) }, o.strings("order"), o.getLong("now"), o.getLong("next"), o.getLong("rev")).also(::validate)
    }
    fun validate(s: AppsState) {
        require(s.apps.size <= 32 && s.shortcuts.size <= 64 && s.resources.size <= 256 && s.jobs.size <= 64 && s.logs.size <= 256)
        val ids = s.apps.map { it.id } + s.shortcuts.map { it.id }
        require(ids.distinct().size == ids.size && s.order.toSet() == ids.toSet() && s.order.size == ids.size)
        require((ids + s.resources.map { it.id } + s.jobs.map { it.id }).all { it.matches(Regex("[A-Za-z0-9_-]{1,100}")) })
        require(s.resources.map { it.id }.distinct().size == s.resources.size && s.jobs.map { it.id }.distinct().size == s.jobs.size)
        require(s.shortcuts.all { it.name.length in 1..80 && validWebUrl(it.url) })
        require(s.apps.all {
            val knownCatalogId = AppsCatalog.find(it.catalogId) != null
            val localCatalogId = (it.kind == AppKind.AndroidApp || it.localMetadata?.type == LocalAppType.ArchPackage) && it.catalogId.matches(Regex("^local-[0-9]+$"))
            (knownCatalogId || localCatalogId) && it.name.length in 1..80 && it.port in 1..65535 &&
                io.nexora.mock.files.data.VirtualPaths.canonical(it.storagePath) == it.storagePath &&
                it.environment.size <= 32 && it.environment.values.all { v -> v == "••••••••" } &&
                it.progress in 0..100
        })
        require(s.apps.all { app -> app.localMetadata?.let { metadata ->
            metadata.type != LocalAppType.NexoraManifest &&
                io.nexora.mock.apps.launcher.validateLocalAppMetadata(metadata.fileName, metadata.sizeBytes) == metadata &&
                app.mode == AppMode.Native &&
                (metadata.type == LocalAppType.AndroidApk) == (app.kind == AppKind.AndroidApp)
        } ?: true })
        require(s.resources.none { s.app(it.appId)?.kind == AppKind.AndroidApp })
        require(s.apps.map { it.port }.distinct().size == s.apps.size)
        require(s.resources.all { r -> s.app(r.appId) != null && r.dependencies.all { dep -> s.resources.any { it.id == dep && it.appId == r.appId } } })
        require(s.jobs.all { s.app(it.appId) != null && it.elapsedSeconds in 0..30 } && s.jobs.filter { it.active }.map { it.appId }.distinct().size == s.jobs.count { it.active })
        require(s.nextId in 1..1_000_000_000 && s.now in 0..253402300799000L && s.revision >= 0)
    }
}
