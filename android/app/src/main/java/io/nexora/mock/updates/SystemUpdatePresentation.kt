package io.nexora.mock.updates

import io.nexora.mock.monitoring.stampLabel
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal fun SystemUpdatesState.overviewTitle(): String {
    val checked = snapshot?.takeIf { it.checkedAt != null }
    return when {
        checking -> "Checking for updates…"
        checked == null -> "Update status unavailable"
        checked.packages.isEmpty() && connection == UpdateConnection.Online && checkError == null -> "You're up to date"
        checked.packages.isEmpty() -> "Update status unavailable"
        checked.packages.size == 1 -> "1 update available"
        else -> "${checked.packages.size} updates available"
    }
}

internal fun SystemUpdatesState.finishedUpdates(): List<UpdateJob> =
    (listOfNotNull(job) + history).filter { it.status != UpdateJobStatus.Active && it.finishedAt != null }
        .distinctBy(UpdateJob::id).sortedByDescending(UpdateJob::finishedAt)

internal fun List<UpdatePackage>.searchUpdates(query: String): List<UpdatePackage> {
    val term = query.trim()
    if (term.isEmpty()) return this
    return filter { entry ->
        entry.name.contains(term, ignoreCase = true) || entry.installedVersion.contains(term, ignoreCase = true) ||
            entry.availableVersion.contains(term, ignoreCase = true)
    }
}

internal val UpdateJobStatus.resultLabel: String
    get() = when (this) {
        UpdateJobStatus.Active -> "Updating system"
        UpdateJobStatus.Completed -> "Completed successfully"
        UpdateJobStatus.Failed -> "Update failed"
        UpdateJobStatus.Interrupted -> "Update interrupted"
        UpdateJobStatus.Unknown -> "Result unconfirmed"
    }

internal val UpdateJob.resultLabel: String
    get() = if (status == UpdateJobStatus.Completed && detail != null) "Completed with a warning" else status.resultLabel

internal data class UpdateSecuritySummary(val title: String, val warning: Boolean, val hasDetails: Boolean)

internal fun UpdateSnapshot?.securitySummary(): UpdateSecuritySummary {
    val unfixed = this?.unfixedSecurityCount ?: 0
    val fixes = this?.securityCount ?: 0
    val unverified = this?.unknownVulnerabilities.orEmpty().isNotEmpty()
    val title = when {
        unfixed == 1 -> "1 vulnerable package has no available fix"
        unfixed > 1 -> "$unfixed vulnerable packages have no available fix"
        fixes == 1 -> "1 security update available"
        fixes > 1 -> "$fixes security updates available"
        unverified -> "Security fix availability unverified"
        this?.securityCount == null || unfixedSecurityCount == null || securityStale -> "Security status unavailable"
        else -> "No security updates reported"
    }
    val stale = this?.securityStale == true
    val warning = !stale && (unfixed > 0 || fixes > 0 || unverified)
    return UpdateSecuritySummary(if (stale && title != "Security status unavailable") "$title · Last known" else title,
        warning, this?.securityCount != null || this?.unfixedSecurityCount != null || unverified)
}

internal fun updateCheckedLabel(checkedAt: Instant?, now: Instant): String {
    if (checkedAt == null) return "No successful check yet"
    val minutes = Duration.between(checkedAt, now).toMinutes().coerceAtLeast(0)
    return when (minutes) {
        0L -> "Last checked just now"
        1L -> "Last checked 1 minute ago"
        in 2L..59L -> "Last checked $minutes minutes ago"
        else -> "Last checked ${DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withZone(ZoneId.systemDefault()).format(checkedAt)}"
    }
}

internal fun updateDate(at: Instant, now: Instant): String {
    val zone = ZoneId.systemDefault()
    val today = now.atZone(zone).toLocalDate()
    return when (at.atZone(zone).toLocalDate()) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> stampLabel.format(at)
    }
}

internal fun updateDuration(start: Instant, end: Instant): String {
    val seconds = Duration.between(start, end).seconds.coerceAtLeast(0)
    return when {
        seconds >= 3600 -> "${seconds / 3600}h ${seconds % 3600 / 60}m"
        seconds >= 60 && seconds % 60 == 0L -> "${seconds / 60}m"
        seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds}s"
    }
}
