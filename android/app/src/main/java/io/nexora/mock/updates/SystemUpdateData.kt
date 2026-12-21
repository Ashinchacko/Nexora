package io.nexora.mock.updates

import java.net.URI
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

internal enum class UpdateConnection { Online, Offline, Reconnecting }
internal enum class UpdateJobStatus { Active, Completed, Failed, Interrupted, Unknown }

internal data class UpdatePackage(
    val name: String,
    val installedVersion: String,
    val availableVersion: String,
    val security: Boolean,
    val severity: String?,
    val cves: List<String>,
)

internal data class UpdateAnnouncement(
    val title: String, val url: String, val requiresReview: Boolean, val publishedAt: Instant? = null,
)

internal data class UpdateVulnerability(
    val name: String,
    val installedVersion: String?,
    val fixedVersion: String?,
    val severity: String?,
    val cves: List<String>,
    val advisoryUrl: String?,
)

internal data class UpdateSnapshot(
    val packages: List<UpdatePackage>,
    val securityCount: Int?,
    val checkedAt: Instant?,
    val announcements: List<UpdateAnnouncement>,
    val announcementsAvailable: Boolean,
    val unfixedSecurityCount: Int? = null,
    val fixedVulnerabilities: List<UpdateVulnerability> = emptyList(),
    val unfixedVulnerabilities: List<UpdateVulnerability> = emptyList(),
    val unknownVulnerabilities: List<UpdateVulnerability> = emptyList(),
    val securityCheckedAt: Instant? = null,
    val announcementsCheckedAt: Instant? = null,
    val securityStale: Boolean = false,
    val announcementsStale: Boolean = false,
)

internal data class UpdateJob(
    val id: String,
    val status: UpdateJobStatus,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val updatedPackages: Int?,
    val rebootRecommended: Boolean,
    val exitStatus: Int?,
    val detail: String?,
    val stage: String?,
    val packageChanges: List<String> = emptyList(),
    val logs: List<String> = emptyList(),
    val prompt: UpdatePrompt? = null,
)

internal data class UpdatePrompt(val id: String, val text: String, val selection: Boolean)

internal data class SystemUpdatesState(
    val snapshot: UpdateSnapshot? = null,
    val checking: Boolean = false,
    val checkError: String? = null,
    val connection: UpdateConnection = UpdateConnection.Online,
    val job: UpdateJob? = null,
    val history: List<UpdateJob> = emptyList(),
    val jobBusy: Boolean = false,
    val jobError: String? = null,
    val sshConfigured: Boolean = false,
    val canStart: Boolean = false,
    val authorizing: Boolean = false,
    val awaitingPassword: Boolean = false,
)

internal data class UpdateCheck(val snapshot: UpdateSnapshot?, val checking: Boolean, val error: String?) {
    companion object {
        fun decode(body: JSONObject): UpdateCheck {
            val checkedAt = body.string("checked_at")?.let(Instant::parse)
            val security = body.optJSONObject("security")?.takeIf { it.optString("status") in setOf("available", "stale") }
            val news = body.optJSONObject("announcements")
            val packages = body.optJSONArray("packages").objects(4096).map { item ->
                UpdatePackage(item.getString("name"), item.getString("installed_version"),
                    item.getString("available_version"), item.optBoolean("security_fix"), item.string("severity"),
                    item.optJSONArray("cves").strings(50))
            }
            val notices = news?.optJSONArray("items").objects(30).mapNotNull { item ->
                val url = item.string("url") ?: return@mapNotNull null
                val uri = runCatching { URI(url) }.getOrNull() ?: return@mapNotNull null
                if (!uri.isOfficial("archlinux.org") || !uri.rawPath.orEmpty().startsWith("/news/")) return@mapNotNull null
                UpdateAnnouncement(item.getString("title"), url, item.optBoolean("requires_review"),
                    item.instant("published_at"))
            }
            val fixed = security?.optJSONArray("fixed").vulnerabilities()
            val unfixed = security?.optJSONArray("unfixed").vulnerabilities()
            val unknown = security?.optJSONArray("unknown").vulnerabilities()
            val legacyFixed = packages.filter { it.security }.map {
                UpdateVulnerability(it.name, it.installedVersion, null, it.severity, it.cves, advisoryUrl(null, it.cves))
            }
            val snapshot = if (checkedAt != null || news != null || security != null) UpdateSnapshot(
                packages, security?.number("fix_count"), checkedAt, notices,
                news?.optString("status") in setOf("available", "stale"),
                security?.optJSONArray("unfixed")?.let { unfixed.size },
                if (security?.has("fixed") == true) fixed else legacyFixed, unfixed, unknown,
                security?.instant("checked_at"), news?.instant("checked_at"),
                security?.optString("status") == "stale", news?.optString("status") == "stale",
            ) else null
            return when (body.getString("status")) {
                "checking" -> UpdateCheck(snapshot, true, null)
                "available", "current" -> {
                    require(checkedAt != null && (body.getString("status") == "available") == packages.isNotEmpty())
                    UpdateCheck(snapshot, false, null)
                }
                "repository_unavailable" -> UpdateCheck(snapshot, false, "The Arch package repositories are unavailable.")
                else -> UpdateCheck(snapshot, false, "The server could not check for package updates.")
            }
        }
    }
}

internal data class UpdateJobs(
    val active: UpdateJob?, val history: List<UpdateJob>, val busy: Boolean, val error: String?,
    val protocol: Int = 0,
) {
    val latest get() = active ?: history.firstOrNull()

    companion object {
        fun decode(body: JSONObject): UpdateJobs {
            val active = body.optJSONObject("active")?.let(::decodeJob)
            val history = body.optJSONArray("history").objects(30).map(::decodeJob)
            return UpdateJobs(active, history, body.getBoolean("busy"), body.string("error")?.let(::updateError),
                body.optInt("protocol"))
        }
    }
}

private fun decodeJob(item: JSONObject): UpdateJob {
    val startedAt = Instant.ofEpochMilli(item.getLong("started_at_ms"))
    val status = when (item.getString("state")) {
        "starting", "running" -> UpdateJobStatus.Active
        "succeeded" -> if (item.number("exit_status") == 0) UpdateJobStatus.Completed else UpdateJobStatus.Unknown
        "failed" -> UpdateJobStatus.Failed
        "interrupted" -> UpdateJobStatus.Interrupted
        else -> UpdateJobStatus.Unknown
    }
    return UpdateJob(
        item.getString("id"), status, startedAt,
        if (item.has("completed_at_ms") && !item.isNull("completed_at_ms")) {
            Instant.ofEpochMilli(item.getLong("completed_at_ms"))
        } else null,
        item.number("updated_packages"),
        status == UpdateJobStatus.Completed && item.optBoolean("reboot_recommended"),
        item.number("exit_status"), item.string("error")?.let(::updateError),
        item.string("stage")?.let(::updateStage),
        item.optJSONArray("package_changes").strings(100),
        item.optJSONArray("logs").strings(40).map { it.take(240) },
        item.optJSONObject("prompt")?.let { prompt ->
            val id = prompt.optString("id")
            val text = prompt.optString("text")
            val kind = prompt.optString("kind")
            if (status == UpdateJobStatus.Active && id.matches(Regex("[a-f0-9]{32}")) &&
                text.length in 1..240 && kind in setOf("choice", "selection")) {
                UpdatePrompt(id, text, kind == "selection")
            } else null
        },
    )
}

private fun updateStage(stage: String): String? = when (stage) {
    "preparing" -> "Preparing update"
    "snapshotting" -> "Creating system snapshot"
    "verifying" -> "Verifying completion"
    "awaiting_sudo" -> "Awaiting sudo authentication"
    "synchronizing" -> "Synchronizing package databases"
    "resolving" -> "Resolving dependencies"
    "awaiting_confirmation" -> "Awaiting confirmation"
    "downloading" -> "Downloading packages"
    "verifying_signatures" -> "Verifying package signatures"
    "checking_integrity" -> "Checking package integrity"
    "installing" -> "Installing packages"
    "hooks", "running_hooks" -> "Running post-transaction hooks"
    else -> null
}

private fun updateError(error: String): String = when (error) {
    "pre_snapshot_unverified" -> "The required pre-update restore point could not be verified. No upgrade was started."
    "post_snapshot_unverified" -> "Packages were upgraded, but the post-update restore point could not be verified."
    "backup_helper_unavailable" -> "Repair the root-owned System Backup helper before upgrading."
    "upgrade_worker_unavailable" -> "The persistent update service could not be started. Repair System Updates on the server."
    "invalid_prompt_response" -> "The server rejected that package-manager response."
    "update_prompt_changed" -> "The package-manager prompt changed. Refresh before responding."
    "package_manager_busy" -> "Another package-management operation is running."
    "upgrade_busy" -> "An upgrade is already active on this server."
    "insufficient_disk_space" -> "There is insufficient free space for a system upgrade."
    "shutdown_status_unavailable_or_pending" -> "A power operation is pending or server power status could not be verified."
    "maintenance_active" -> "A conflicting server maintenance operation is running."
    "persistent_user_manager_required", "persistent_user_manager_unavailable" ->
        "The Linux account is missing a persistent systemd user manager."
    "pacman_unavailable", "sudo_unavailable", "tmux_unavailable", "systemd_inhibit_unavailable", "systemd_run_unavailable" ->
        "A required update dependency is unavailable on the server."
    "upgrade_account_not_authorized" -> "The paired Linux account has not been enrolled for System Updates."
    "coordination_unavailable" -> "The server could not verify the shared upgrade locks."
    "server_rebooted" -> "The server restarted before the update reported a result."
    "upgrade_command_failed" -> "The full upgrade did not complete. Complete the upgrade before installing other packages."
    "terminal_session_unavailable", "persistent_terminal_unavailable", "shutdown_inhibitor_or_worker_unavailable" ->
        "The server could not open the persistent upgrade terminal."
    else -> "The server could not verify or complete the system upgrade."
}

private fun JSONObject.string(name: String): String? = opt(name) as? String

private fun JSONObject.instant(name: String): Instant? = string(name)?.let {
    runCatching { Instant.parse(it) }.getOrNull()
}

private fun URI.isOfficial(domain: String): Boolean = scheme == "https" && host == domain &&
    rawUserInfo == null && port == -1 && rawQuery == null && rawFragment == null

private val officialAdvisory = Regex("/(?:AVG-[0-9]+|CVE-[0-9]{4}-[0-9]{4,})/?")
private val validCVE = Regex("CVE-[0-9]{4}-[0-9]{4,}")

private fun advisoryUrl(proposed: String?, cves: List<String>): String? {
    val uri = proposed?.let { runCatching { URI(it) }.getOrNull() }
    return proposed?.takeIf {
        uri != null && uri.isOfficial("security.archlinux.org") && officialAdvisory.matches(uri.rawPath.orEmpty())
    } ?: cves.firstOrNull { validCVE.matches(it) }?.let { "https://security.archlinux.org/$it" }
}

private fun JSONArray?.vulnerabilities(): List<UpdateVulnerability> = objects(4096).mapNotNull { item ->
    val name = item.string("package") ?: item.string("name") ?: return@mapNotNull null
    if (name.isBlank() || name.length > 128) return@mapNotNull null
    val cves = item.optJSONArray("cves").strings(50).filter(validCVE::matches)
    UpdateVulnerability(name, item.string("installed_version"), item.string("fixed_version"),
        item.string("severity"), cves, advisoryUrl(item.string("advisory_url"), cves))
}.distinctBy(UpdateVulnerability::name)

private fun JSONObject.number(name: String): Int? = (opt(name) as? Number)?.toInt()

private fun JSONArray?.objects(limit: Int): List<JSONObject> =
    if (this == null) emptyList() else (0 until length().coerceAtMost(limit)).map(::getJSONObject)

private fun JSONArray?.strings(limit: Int): List<String> =
    if (this == null) emptyList() else (0 until length().coerceAtMost(limit)).map(::getString)
