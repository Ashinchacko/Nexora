package io.nexora.mock.apps.data

object AppsSeed {
    fun resources(a: ManagedApp): List<AppResource> {
        if (a.mode == AppMode.Native) return emptyList()
        val prefix = a.id
        val services = AppsCatalog.find(a.catalogId)?.services?.ifEmpty { listOf(a.catalogId) } ?: listOf(a.catalogId)
        val network = AppResource("$prefix-network", prefix, "${a.name} network", ResourceKind.Network)
        val volume = AppResource("$prefix-volume", prefix, "${a.name} data", ResourceKind.Volume, sizeBytes = 2_147_483_648)
        val pod = AppResource("$prefix-pod", prefix, "${a.name} pod", ResourceKind.Pod, a.status, listOf(network.id))
        val images = services.map { AppResource("$prefix-image-$it", prefix, "$it demo image", ResourceKind.Image, image = "$it:${if (a.catalogId == "immich") "v1.132.3-demo" else "demo-v1"}", sizeBytes = 268435456) }
        val containers = services.mapIndexed { i, service ->
            val peers = if (a.catalogId == "immich" && service == "immich-server") listOf("$prefix-container-database", "$prefix-container-redis") else emptyList()
            AppResource("$prefix-container-$service", prefix, service, ResourceKind.Container, a.status, listOf(images[i].id, volume.id, pod.id) + peers, images[i].image)
        }
        return listOf(network, volume, pod) + images + containers
    }
    fun state(): AppsState {
        val seeds = listOf(
            Triple("immich", 2283, "demo-immich-v1"),
            Triple("syncthing", 8384, "demo-syncthing-v1"),
            Triple("jellyfin", 8096, "seed-snapshot"),
            Triple("nextcloud", 8080, "seed-snapshot"),
            Triple("vaultwarden", 8222, "seed-snapshot")
        )
        val updates = mapOf("immich" to "demo-immich-v2", "syncthing" to "demo-syncthing-v2")
        val apps = seeds.mapIndexed { i, (id, port, version) ->
            val catalog = checkNotNull(AppsCatalog.find(id))
            ManagedApp(
                id = "app-seed-$id",
                catalogId = id,
                name = catalog.name,
                mode = if (id == "syncthing") AppMode.Native else AppMode.Podman,
                version = version,
                port = port,
                volumeId = "array-data",
                storagePath = "/mnt/data/apps/$id",
                status = AppStatus.Running,
                pinned = false,
                cpuPercent = 0.4 + i * 0.3,
                memoryBytes = (128L + i * 64) * 1_048_576,
                environment = if (id == "immich") mapOf("DB_PASSWORD" to "••••••••") else emptyMap(),
                availableVersion = updates[id],
                kind = catalog.kind,
                iconKey = catalog.iconKey,
                progress = 100
            )
        }
        return AppsState(apps = apps, resources = apps.flatMap(::resources), logs = apps.map { AppLog(1797000000000, it.id, "Seeded demo health check passed; not a real installation") }, order = apps.map { it.id }).also(AppsCodec::validate)
    }
}
