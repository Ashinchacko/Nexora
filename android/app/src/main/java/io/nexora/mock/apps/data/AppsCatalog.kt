package io.nexora.mock.apps.data

import io.nexora.mock.apps.data.AppCategory.*

data class CatalogApp(
    val id: String,
    val name: String,
    val summary: String,
    val description: String,
    val category: AppCategory,
    val website: String,
    val license: String,
    val iconKey: String,
    val kind: AppKind = AppKind.ServerApp,
    val modes: Set<AppMode> = emptySet(),
    val templateVersion: String? = null,
    val defaultPort: Int? = null,
    val services: List<String> = emptyList(),
    val releaseNote: String = ""
) {
    /** Only advanced installs require a supported demo template. */
    val installable: Boolean get() = templateVersion != null && modes.isNotEmpty()
    val officialUrl: String get() = website
}

object AppsCatalog {
    const val SCHEMA_VERSION = 2

    val entries: List<CatalogApp> = listOf(
        CatalogApp(
            "immich", "Immich", "Back up and browse photos and videos",
            "Keep your photos and videos in one library. Browse a timeline, search for memories, and share albums with others.",
            PhotosMedia, "https://immich.app", "AGPL-3.0", "immich",
            modes = setOf(AppMode.Podman), templateVersion = "demo-immich-v1", defaultPort = 2283,
            services = listOf("immich-server", "immich-machine-learning", "redis", "database"),
            releaseNote = "Versioned simulation fixture based on the v1.132.3 service layout; not a current release or deployment compatibility guarantee. Real deployments must use release-matched upstream compose and migration guidance."
        ),
        CatalogApp(
            "jellyfin", "Jellyfin", "Stream your movies, shows, and music",
            "Organize your media library and play it on your favorite devices. Pick up where you left off when you switch screens.",
            PhotosMedia, "https://jellyfin.org", "GPL-2.0", "jellyfin"
        ),
        CatalogApp(
            "photoprism", "PhotoPrism", "Organize and rediscover your photos",
            "Browse your photo collection by date, location, or subject. Find favorite pictures again and group them into albums.",
            PhotosMedia, "https://www.photoprism.app", "AGPL-3.0", "photoprism"
        ),
        CatalogApp(
            "navidrome", "Navidrome", "Stream your personal music collection",
            "Listen to the music you own from a browser or compatible music player. Browse albums, create playlists, and mark favorites.",
            PhotosMedia, "https://www.navidrome.org", "GPL-3.0", "navidrome"
        ),
        CatalogApp(
            "audiobookshelf", "Audiobookshelf", "Listen to audiobooks and podcasts",
            "Organize audiobooks and podcasts in one library. Sync your listening position so you can pick up on another device.",
            PhotosMedia, "https://www.audiobookshelf.org", "GPL-3.0", "audiobookshelf"
        ),
        CatalogApp(
            "syncthing", "Syncthing", "Keep folders in sync across devices",
            "Choose which folders to share between your devices. Changes are copied directly between them without a central cloud account.",
            FileSyncCloud, "https://syncthing.net", "MPL-2.0", "syncthing",
            modes = setOf(AppMode.Podman, AppMode.Native), templateVersion = "demo-syncthing-v1", defaultPort = 8384,
            services = listOf("syncthing"),
            releaseNote = "Versioned simulation fixture v1; GUI port only. Real sync ports, permissions and authentication require separate configuration."
        ),
        CatalogApp(
            "nextcloud", "Nextcloud", "Store, sync, and share your files",
            "Keep your files available across devices and share selected folders or documents. Bring calendars and contacts together with your files.",
            FileSyncCloud, "https://nextcloud.com", "AGPL-3.0", "nextcloud"
        ),
        CatalogApp(
            "filebrowser", "File Browser", "Manage files from your browser",
            "Browse folders, upload and download files, and rename or move items without leaving your browser.",
            FileSyncCloud, "https://filebrowser.org", "Apache-2.0", "filebrowser"
        ),
        CatalogApp(
            "seafile", "Seafile", "Sync and share file libraries",
            "Group your files into libraries, then sync them to your devices or share them with a team. File history lets you recover earlier versions.",
            FileSyncCloud, "https://www.seafile.com", "AGPL-3.0", "seafile"
        ),
        CatalogApp(
            "paperless", "Paperless-ngx", "Turn paperwork into searchable documents",
            "Collect your receipts, letters, and scans in a digital archive. Search for words inside a document or find it by tag.",
            Productivity, "https://docs.paperless-ngx.com", "GPL-3.0", "paperless"
        ),
        CatalogApp(
            "vikunja", "Vikunja", "Plan tasks, projects, and deadlines",
            "Break work into tasks, set due dates, and share projects. Choose a list, calendar, or board to see what comes next.",
            Productivity, "https://vikunja.io", "AGPL-3.0", "vikunja"
        ),
        CatalogApp(
            "bookstack", "BookStack", "Write and organize a team knowledge base",
            "Arrange guides and notes into books, chapters, and pages. Edit them together and search for answers when you need them.",
            Productivity, "https://www.bookstackapp.com", "MIT", "bookstack"
        ),
        CatalogApp(
            "joplinserver", "Joplin Server", "Sync and share your Joplin notebooks",
            "Keep notes and notebooks up to date across your Joplin devices. Share notebooks with other Joplin users to work together.",
            Productivity, "https://joplinapp.org", "AGPL-3.0", "joplinserver"
        ),
        CatalogApp(
            "homeassistant", "Home Assistant", "Control your smart home in one place",
            "Bring lights, sensors, and other devices together on a single dashboard. Create routines that respond to the time of day or changes at home.",
            SmartHome, "https://www.home-assistant.io", "Apache-2.0", "homeassistant"
        ),
        CatalogApp(
            "nodered", "Node-RED", "Build automations by connecting blocks",
            "Connect devices, services, and apps in a visual editor. Draw a flow that turns an event, like a sensor reading, into an action.",
            SmartHome, "https://nodered.org", "Apache-2.0", "nodered"
        ),
        CatalogApp(
            "mosquitto", "Eclipse Mosquitto", "Pass messages between smart devices",
            "Let sensors, switches, and apps exchange messages. Devices can listen for the updates they care about, such as a door opening.",
            SmartHome, "https://mosquitto.org", "EPL-2.0", "mosquitto"
        ),
        CatalogApp(
            "vaultwarden", "Vaultwarden", "Manage a Bitwarden-compatible password vault",
            "Use Bitwarden apps to store and sync logins, notes, and other sensitive items. Vaultwarden is an independent project, not an official Bitwarden product.",
            Security, "https://github.com/dani-garcia/vaultwarden", "AGPL-3.0", "vaultwarden"
        ),
        CatalogApp(
            "adguard", "AdGuard Home", "Block ads and trackers across your network",
            "Filter requests from devices on your network to block many ads and trackers. Adjust the filters and see what was blocked in one dashboard.",
            Security, "https://adguard.com/en/adguard-home/overview.html", "GPL-3.0", "adguard"
        ),
        CatalogApp(
            "pihole", "Pi-hole", "Filter unwanted domains across your network",
            "Block many ads and trackers for devices on your network without adding a browser extension to each one. Review blocked requests and manage exceptions.",
            Security, "https://pi-hole.net", "GPL-2.0", "pihole"
        ),
        CatalogApp(
            "uptimekuma", "Uptime Kuma", "Check whether sites and services are online",
            "Check whether your sites and services respond and get notified when one goes offline. Share a status page with others.",
            Monitoring, "https://uptime.kuma.pet", "MIT", "uptimekuma"
        ),
        CatalogApp(
            "grafana", "Grafana", "Turn metrics and logs into dashboards",
            "Bring data from multiple sources together in charts and dashboards. Set alerts so you can catch important changes.",
            Monitoring, "https://grafana.com", "AGPL-3.0", "grafana"
        ),
        CatalogApp(
            "netdata", "Netdata", "See system performance as it changes",
            "Watch live charts for processor, memory, disk, and network use. See when performance changes and which resources are under strain.",
            Monitoring, "https://www.netdata.cloud", "GPL-3.0", "netdata"
        ),
        CatalogApp(
            "gitea", "Gitea", "Host Git projects and review code together",
            "Keep code, issues, and pull requests in one workspace. Track changes and review contributions with your team.",
            DeveloperTools, "https://about.gitea.com", "MIT", "gitea"
        ),
        CatalogApp(
            "forgejo", "Forgejo", "Collaborate on code and track issues",
            "Host Git projects in a community-developed workspace. Plan work with issues, review pull requests, and publish releases.",
            DeveloperTools, "https://forgejo.org", "GPL-3.0", "forgejo"
        ),
        CatalogApp(
            "codeserver", "code-server", "Use VS Code from your browser",
            "Open your coding workspace in a browser. Edit files, use extensions, and run development commands without installing the desktop editor on each device.",
            DeveloperTools, "https://coder.com/docs/code-server", "MIT", "codeserver"
        ),
        CatalogApp(
            "homepage", "Homepage", "Bring your favorite tools into one dashboard",
            "Give your frequently used apps and links a single home. Add widgets to see useful information without opening each app.",
            Utilities, "https://gethomepage.dev", "GPL-3.0", "homepage"
        ),
        CatalogApp(
            "homebox", "Homebox", "Keep track of what you own and where it is",
            "Record household items and group them by room or location. Keep details such as purchase dates and warranties next to each item.",
            Utilities, "https://homebox.software", "MIT", "homebox"
        ),
        CatalogApp(
            "stirlingpdf", "Stirling PDF", "Merge, split, and convert PDF files",
            "Use a set of browser tools to rearrange pages, combine documents, or convert files to and from PDF.",
            Utilities, "https://www.stirlingpdf.com", "MIT", "stirlingpdf"
        ),
        CatalogApp(
            "freshrss", "FreshRSS", "Read your favorite feeds in one place",
            "Follow blogs and news sites through their RSS feeds. Sort subscriptions into categories and keep track of what you've read.",
            Utilities, "https://freshrss.org", "AGPL-3.0", "freshrss"
        )
    )

    val byCategory: Map<AppCategory, List<CatalogApp>> = entries.groupBy { it.category }
    private val byId = entries.associateBy { it.id }

    fun find(id: String): CatalogApp? = byId[id]
    fun categories(): List<AppCategory> = AppCategory.entries
}
