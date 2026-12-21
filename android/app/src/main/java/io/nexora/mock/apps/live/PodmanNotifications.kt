package io.nexora.mock.apps.live

import io.nexora.mock.apps.store.appIconProfileHash
import io.nexora.mock.notifications.data.PersistentNotificationsRepository
import io.nexora.mock.notifications.data.ServerEvent
import io.nexora.mock.notifications.data.ServerEventTemplates
import io.nexora.mock.notifications.data.ServerEventType
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.Instant

internal fun updateEvents(response: JSONObject, serverId: String, serverName: String): List<ServerEvent> = buildList {
    val observed = response.long("checked_at_ms") ?: System.currentTimeMillis()
    response.optJSONArray("items").objects().filter {
        !it.optBoolean("stale") && it.string("state") == "available"
    }.forEach { item ->
        val id = item.string("id") ?: return@forEach
        val context = item.string("context") ?: return@forEach
        val checked = item.string("checked_at")?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (checked == null && response.optBoolean("stale")) return@forEach
        val digest = item.string("available_version") ?: item.string("available_digest") ?: item.string("registry_digest")
            ?: item.optJSONArray("images").objects().mapNotNull { it.string("available_digest") }
                .distinct().sorted().joinToString(",").takeIf(String::isNotBlank)
            ?: return@forEach
        val workload = item.string("service") ?: id
        add(podmanEvent(serverId, serverName, ServerEventType.CONTAINER_UPDATE_AVAILABLE,
            "$context:$workload:$digest", item.string("name"), checked?.toEpochMilli() ?: observed))
    }
    response.optJSONArray("jobs").objects().forEach { job ->
        val state = when (job.string("state")) {
            "completed" -> ServerEventType.CONTAINER_UPDATE_COMPLETED
            "failed" -> ServerEventType.CONTAINER_UPDATE_FAILED
            else -> return@forEach
        }
        val id = job.string("id") ?: return@forEach
        val timestamp = job.long("updated_at_ms") ?: job.long("started_at_ms") ?: observed
        add(podmanEvent(serverId, serverName, state, id,
            job.string("name") ?: job.string("container_name"), timestamp))
    }
}

internal suspend fun observePodmanNotifications(
    repository: LiveAppsRepository, notifications: PersistentNotificationsRepository,
    session: String, serverId: String, serverName: String,
) {
    // Foreground only. The updates GET exposes cached checks and jobs without contacting registries.
    val observedRunning = mutableMapOf<String, Set<String>>()
    delay(3_000)
    while (true) {
        try {
            val status = PodmanStatus.decode(repository.load(session, PodmanRequest.status(), 30_000))
            status.contexts.forEach { context ->
                try {
                    val rows = repository.load(session, PodmanRequest.inventory(context.id, PodmanKind.Containers), 15_000)
                        .inventory(context.id, PodmanKind.Containers)
                    val previouslyRunning = observedRunning[context.id].orEmpty()
                    observedRunning[context.id] = rows.asSequence().filter { it.state == "running" }
                        .map(PodmanRow::id).toSet()
                    var probes = 0
                    rows.forEach row@ { row ->
                        val type = when {
                            row.state == "running" && row.health == "unhealthy" -> ServerEventType.CONTAINER_UNHEALTHY
                            row.state == "failed" || row.state == "dead" -> ServerEventType.CONTAINER_FAILURE
                            row.id in previouslyRunning && row.state == "exited" && probes < 4 &&
                                row.data.long("exit_code")?.let { it in 1..125 } == true -> {
                                probes++
                                val result = try {
                                    repository.load(session, PodmanRequest.detail(context.id, PodmanKind.Containers, row.id),
                                        maxAgeMillis = 0, force = true)
                                } catch (failure: Exception) {
                                    podmanError(failure)
                                    return@row
                                }
                                if (result.opt("stopped_by_user") != false || result.string("state") != "exited") return@row
                                ServerEventType.CONTAINER_FAILURE
                            }
                            else -> return@row
                        }
                        val key = "${row.context}:${row.id}:${row.data.string("started_at").orEmpty()}"
                        notifications.accept(podmanEvent(serverId, serverName, type, key, row.name, System.currentTimeMillis()))
                    }
                    val updates = repository.load(session, PodmanRequest.updates(context.id), 10_000)
                    updateEvents(updates, serverId, serverName).forEach(notifications::accept)
                } catch (failure: Exception) {
                    podmanError(failure)
                }
            }
        } catch (failure: Exception) {
            podmanError(failure)
        }
        delay(45_000)
    }
}

private fun podmanEvent(
    serverId: String, serverName: String, type: ServerEventType, key: String, name: String?, timestamp: Long,
): ServerEvent = ServerEventTemplates.create(
    id = appIconProfileHash("${type.name}:$key"), serverId = serverId, serverName = serverName.take(200),
    type = type, timestamp = timestamp,
    detail = name?.take(180)?.let { "${type.title} for $it." } ?: "${type.title}.",
)
