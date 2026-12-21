package io.nexora.mock.apps.live

import org.json.JSONArray
import org.json.JSONObject

internal enum class PodmanKind(val path: String, val label: String) {
    Containers("containers", "Containers"), Services("services", "Services"), Pods("pods", "Pods"),
    Images("images", "Images"), Volumes("volumes", "Volumes"), Networks("networks", "Networks");

    fun validId(id: String): Boolean = when (this) {
        Containers, Pods -> id.matches(Regex("[a-f0-9]{64}"))
        Services -> id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.@-]{0,191}\\.service"))
        else -> id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}"))
    }
}

internal fun validRuntimeContext(context: String) = context.matches(Regex("[a-z][a-z0-9-]{0,31}"))

internal data class PodmanContext(
    val id: String, val owner: String, val rootless: Boolean, val resourceActions: Set<String> = emptySet(),
) {
    val label get() = if (rootless) "Rootless · $owner" else "Rootful · $owner"
}

internal data class PodmanStatus(val installed: Boolean, val contexts: List<PodmanContext>) {
    companion object {
        fun decode(json: JSONObject): PodmanStatus = PodmanStatus(
            json.getBoolean("installed"),
            json.optJSONArray("contexts").objects().mapNotNull {
                val id = it.string("id").orEmpty()
                if (!validRuntimeContext(id)) null else PodmanContext(
                    id, it.string("owner") ?: id, it.optBoolean("rootless"), it.optJSONArray("resource_actions").strings().toSet(),
                )
            }.distinctBy(PodmanContext::id),
        )
    }
}

internal data class PodmanRow(
    val context: String,
    val id: String,
    val name: String,
    val state: String = "",
    val image: String? = null,
    val health: String? = null,
    val actions: List<String> = emptyList(),
    val data: JSONObject = JSONObject(),
) {
    companion object {
        fun decode(json: JSONObject, context: String, kind: PodmanKind): PodmanRow? {
            val id = json.string("id") ?: return null
            val name = json.string("name") ?: return null
            if (!kind.validId(id) || json.string("context") != context) return null
            return PodmanRow(context, id, name, json.string("state").orEmpty(), json.string("image"), json.string("health"),
                json.optJSONArray("actions").strings().filter { verb ->
                    PodmanAction.entries.any { it.verb == verb && it.supports(kind) }
                }, json)
        }
    }
}

internal enum class LiveContainerFilter { All, Running, Stopped }

internal fun filteredContainers(rows: List<PodmanRow>, query: String, filter: LiveContainerFilter): List<PodmanRow> {
    val trimmed = query.trim()
    return rows.filter {
        val matchesFilter = when (filter) {
            LiveContainerFilter.All -> true
            LiveContainerFilter.Running -> it.state.equals("running", true)
            LiveContainerFilter.Stopped -> it.state.lowercase() in setOf("exited", "stopped")
        }
        matchesFilter && (it.name.contains(trimmed, ignoreCase = true) ||
            it.image.orEmpty().contains(trimmed, ignoreCase = true))
    }
}

internal enum class PodmanAction(val verb: String, val label: String) {
    Start("start", "Start"), Stop("stop", "Stop"), Restart("restart", "Restart"),
    Pause("pause", "Pause"), Resume("resume", "Resume"), Remove("remove", "Remove"), Size("size", "Calculate size");

    fun supports(kind: PodmanKind) = when (this) {
        Start, Stop, Restart -> kind in setOf(PodmanKind.Containers, PodmanKind.Pods, PodmanKind.Services)
        Pause, Resume -> kind == PodmanKind.Containers
        Remove -> kind != PodmanKind.Services
        Size -> kind == PodmanKind.Volumes
    }
}

internal enum class PodmanResourceInput(val kind: PodmanKind, val verb: String, val title: String) {
    PullImage(PodmanKind.Images, "pull", "Pull image"),
    CreateVolume(PodmanKind.Volumes, "create", "Create volume"),
    CreateNetwork(PodmanKind.Networks, "create", "Create network");

    val path get() = "${kind.path}/$verb"
    val maxLength get() = if (this == PullImage) 512 else 255

    fun validValue(value: String) = if (this == PullImage) {
        val registry = value.substringBefore('/')
        val name = value.substringBefore('@')
        value.length <= maxLength && value.matches(Regex("[a-z0-9][a-zA-Z0-9._/:@-]*")) &&
            name.contains('/') && (registry == "localhost" || registry.any { it == '.' || it == ':' }) &&
            name.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
            ('@' !in value || value.substringAfter('@').matches(Regex("sha256:[a-f0-9]{64}")))
    } else value.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,254}"))
}

internal fun JSONObject.string(name: String): String? =
    (opt(name) as? String)?.trim()?.takeIf { it.isNotEmpty() }

internal fun JSONObject.long(name: String): Long? = (opt(name) as? Number)?.toLong()?.takeIf { it >= 0 }
internal fun JSONObject.double(name: String): Double? =
    (opt(name) as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }

internal fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) as? String }.filter(String::isNotBlank)
