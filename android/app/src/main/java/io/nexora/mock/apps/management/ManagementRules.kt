package io.nexora.mock.apps.management

import io.nexora.mock.apps.data.*
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private val stamp: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC)
internal fun timeLabel(ms: Long): String = stamp.format(Instant.ofEpochMilli(ms))
internal fun matchingApps(search: String, category: String) = AppsCatalog.entries.filter {
    (category == "All" || category == it.category.label) &&
        listOf(it.name, it.summary, it.description, it.category.label).any { text -> text.contains(search.trim(), true) }
}
internal fun lifecycle(r: AppResource) = r.kind == ResourceKind.Container || r.kind == ResourceKind.Pod
internal fun applicableActions(s: AppsState, r: AppResource): List<ResourceAction> {
    if (s.jobs.any { it.appId == r.appId && it.active }) return emptyList()
    val users = s.resources.filter { r.id in it.dependencies }
    val blocking = users.any { it.status == AppStatus.Running || it.status == AppStatus.Paused }
    val ready = r.dependencies.all { dependency -> s.resources.any { it.id == dependency && (!lifecycle(it) || it.status == AppStatus.Running) } }
    return buildList {
        if (lifecycle(r)) {
            if (ready && r.status in setOf(AppStatus.Failed, AppStatus.Stopped)) add(ResourceAction.Start)
            if (!blocking && r.status in setOf(AppStatus.Running, AppStatus.Paused, AppStatus.Failed)) add(ResourceAction.Stop)
            if (ready && r.status in setOf(AppStatus.Running, AppStatus.Failed, AppStatus.Stopped)) add(ResourceAction.Restart)
            if (!blocking && r.status == AppStatus.Running) add(ResourceAction.Pause)
            if (ready && r.status == AppStatus.Paused) add(ResourceAction.Resume)
        }
        if (users.isEmpty() && (!lifecycle(r) || r.status !in setOf(AppStatus.Running, AppStatus.Paused))) add(ResourceAction.Remove)
    }
}
internal enum class ContainerFilter(val status: AppStatus?) {
    All(null), Running(AppStatus.Running), Stopped(AppStatus.Stopped);

    fun includes(actual: AppStatus) = status == null || status == actual
}

internal fun searchContainers(containers: List<AppResource>, query: String, filter: ContainerFilter): List<AppResource> {
    val term = query.trim()
    return containers.filter { filter.includes(it.status) && it.name.contains(term, ignoreCase = true) }
}

internal fun removalBlock(state: AppsState, container: AppResource): String? = when {
    state.jobs.any { it.appId == container.appId && it.active } -> "Wait for the app operation to finish."
    state.resources.any { container.id in it.dependencies } -> "Other resources reference this container."
    container.status in setOf(AppStatus.Running, AppStatus.Paused) -> "Stop the container to remove it."
    else -> null
}
