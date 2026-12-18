package io.nexora.mock.demo

import java.time.Instant
import kotlin.math.sin
import kotlin.math.cos

// Steady-state exponential moving average of a synthetic 1.8 + 1.2*sin(t/120)
// runnable-task queue, with Linux-style 1/5/15 minute time constants.
private fun runnableAverage(at: Instant, seed: Long, tau: Double): Double {
    val phase = (at.epochSecond.toDouble() + seed) / 120
    val ratio = tau / 120
    return 1.8 + 1.2 * (sin(phase) - ratio * cos(phase)) / (1 + ratio * ratio)
}

internal fun metric(at: Instant, seed: Long, origin: Instant): MetricSample {
    val tick = (at.epochSecond - origin.epochSecond) / 5
    val wave = sin((tick + seed % 1000).toDouble() / 13)
    val gap = tick != 0L && Math.floorMod(tick, 97L) == 0L
    val cpu = if (tick == 0L) 0.0 else (23 + wave * 14)
    return MetricSample(at, if (gap) null else cpu,
        if (gap) null else (6.2 * GIB + wave * .3 * GIB).toLong(),
        if (gap) null else 43 + wave * 7, if (gap) null else 0,
        List(12) { if (gap && it % 3 == 0) null else if (tick == 0L) 0.0 else (cpu + sin(it.toDouble() + tick / 7.0) * 4).coerceIn(0.0, 100.0) },
        mapOf("enp3s0" to Rate(if (gap) null else (120000 + 40000 * wave).toLong(), if (gap) null else 32000), "wlp4s0" to Rate(0, 0), "docker0" to Rate(1800, 2400)),
        mapOf("nvme0n1" to Rate(if (gap) null else (600000 + wave * 200000).toLong(), if (gap) null else 128000), "sda" to Rate(24000, 8000), "sdb" to Rate(0, 0), "sdc" to Rate(null, null)),
        memoryCacheBytes = if (gap) null else (2.4 * GIB + wave * .15 * GIB).toLong(),
        memoryBuffersBytes = if (gap) null else GIB / 4,
        memoryFreeBytes = if (gap) null else 16 * GIB - (6.2 * GIB + wave * .3 * GIB).toLong() - (2.4 * GIB + wave * .15 * GIB).toLong() - GIB / 4,
        cpuFrequencyMhz = if (gap) null else 3300 + wave * 400,
        loadAverage = if (gap) null else LoadAverage(runnableAverage(at, seed, 60.0), runnableAverage(at, seed, 300.0), runnableAverage(at, seed, 900.0)))
}

internal fun demoSeed(now: Instant, seed: Long): DemoState {
    val names = listOf("sshd", "nginx", "systemd-journald", "backup", "cups", "NetworkManager", "docker", "containerd", "postgresql", "redis", "cronie", "dbus", "systemd-logind", "systemd-udevd", "systemd-timesyncd", "systemd-resolved", "polkit", "avahi-daemon", "smartd", "fstrim", "prometheus", "node-exporter", "grafana", "nftables", "bluetooth", "getty@tty1", "systemd-tmpfiles-clean", "paccache", "syncthing", "libvirtd")
    val services = names.mapIndexed { index, name ->
        val status = when (index) { 3 -> ServiceStatus.Failed; 4, 19, 24, 27, 29 -> ServiceStatus.Stopped; else -> ServiceStatus.Running }
        DemoService("$name.service", when (name) { "backup" -> "Nightly home-server backup"; "sshd" -> "OpenSSH daemon (simulated)"; "nginx" -> "Web server and reverse proxy"; else -> "$name system service" }, status, index !in listOf(4, 24, 29), canReload = name in listOf("nginx", "sshd", "nftables"), pid = if (status == ServiceStatus.Running) 400 + index else null, memoryBytes = if (status == ServiceStatus.Running) (8 + index) * 1048576L else 0, cpuPercent = if (status == ServiceStatus.Running) index / 10.0 else 0.0, since = now.minusSeconds(3600), user = if (name == "postgresql") "postgres" else "root", unit = "[Unit]\nDescription=$name demo service\nAfter=network.target\n\n[Service]\nType=simple\nExecStart=/demo/$name\n\n[Install]\nWantedBy=multi-user.target\n", lastExitCode = if (index == 3) 1 else 0)
    }
    val drives = listOf(Drive("nvme0n1", "Samsung SSD 970 EVO Plus", "NVMe SSD", 500_000_000_000L, 39.0, "Healthy"), Drive("sda", "WD Red Plus 4 TB", "SATA HDD", 4_000_000_000_000L, 33.0, "Healthy"), Drive("sdb", "Crucial MX500", "SATA SSD", 1_000_000_000_000L, 31.0, "Healthy"), Drive("sdc", "USB Archive", "USB HDD", 2_000_000_000_000L, null, "Unavailable"))
    val partitions = listOf(Partition("nvme0n1p1", "nvme0n1", GIB, "EFI"), Partition("nvme0n1p2", "nvme0n1", 100 * GIB, "root"), Partition("nvme0n1p3", "nvme0n1", 360 * GIB, "home"), Partition("sda1", "sda", 3700 * GIB, "data"), Partition("sdb1", "sdb", 930 * GIB, "backups"), Partition("sdc1", "sdc", 1860 * GIB, "archive"))
    val fs = partitions.mapIndexed { i, p -> Filesystem("fs-$i", p.id, if (i == 0) "vfat" else if (i == 3) "xfs" else "ext4", p.sizeBytes, if (i == 5) null else p.sizeBytes / 3, if (i == 5) null else p.sizeBytes - p.sizeBytes / 3) } + Filesystem("tmpfs", null, "tmpfs", 8 * GIB, 0, 8 * GIB)
    val paths = listOf("/boot", "/", "/home", "/srv", "/backup", "/mnt/archive", "/run")
    return DemoState(now, Host(bootedAt = now.minusSeconds(3 * 86400)),
        (0..1440).map { metric(now.minusSeconds((1440L - it) * 60), seed, now) },
        listOf(NetworkInterface("enp3s0", "enp3s0", "Ethernet", "192.0.2.10/24", 1000, true, 14 * GIB, 3 * GIB), NetworkInterface("wlp4s0", "wlp4s0", "Wi-Fi", null, null, false), NetworkInterface("docker0", "docker0", "Bridge", "198.51.100.1/24", 10000, true, GIB, GIB)), drives, partitions, fs,
        paths.mapIndexed { i, path -> Mount(path, fs[i].id, partitions.getOrNull(i)?.let { "/dev/${it.id}" } ?: "tmpfs") }, services,
        services.mapIndexed { i, service -> JournalEntry(i.toLong(), now.minusSeconds(120L - i), service.id, if (service.status == ServiceStatus.Failed) "Error" else "Info", if (service.status == ServiceStatus.Failed) "Simulated backup destination unavailable" else "Demo ${service.status.name.lowercase()}") },
        services.filter { it.pid != null }.map { DemoProcess(it.pid!!, it.id.removeSuffix(".service"), it.user, it.cpuPercent, it.memoryBytes, it.id) } + DemoProcess(1900, "demo-worker", "nexora", 0.0, 0),
        listOf(DemoContainer("web", "nexora-web", "nginx:stable", "Running", "8080 → 80", 64 * 1048576L, 0.4), DemoContainer("db", "postgres", "postgres:17", "Running", "5432 (internal)", 256 * 1048576L, 1.2), DemoContainer("cache", "redis", "redis:7", "Stopped", "6379 (internal)", 0, 0.0)),
        listOf(DemoFile("/srv", true, null, now.minusSeconds(7200), "drwxr-xr-x", "root"), DemoFile("/srv/compose.yaml", false, 420, now.minusSeconds(7200), "-rw-r--r--", "nexora", "# Offline demo preview\nservices:\n  web:\n    image: nginx:stable"), DemoFile("/var/log/demo.log", false, 1024, now, "-rw-r-----", "root", "Nexora offline simulation; no host files are read."), DemoFile("/home/nexora", true, null, now, "drwxr-xr-x", "nexora")),
        listOf(Hardware("CPU", "AMD Ryzen 5 5600G", "6 cores / 12 threads · 3.9 GHz"), Hardware("Memory", "DDR4-3200", "2 × 8 GiB · 16 GiB total"), Hardware("GPU", "AMD Radeon Graphics", "Integrated Vega 7"), Hardware("Board", "ASRock B550M Pro4", "UEFI · demo inventory")),
        Updates(7, 2, listOf("linux-lts", "openssl", "curl", "systemd", "nginx", "git", "tzdata"), now.minusSeconds(1800)),
        BackupHealth("Failed", now.minusSeconds(3600), now.minusSeconds(90000), 120 * GIB, "/backup", "Last scheduled backup failed; previous restore point available"))
}
