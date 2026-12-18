package io.nexora.mock.files.data

internal fun filesSeed(): FilesState {
    val directories = listOf("/", "/home", "/home/alex", "/home/alex/Documents", "/home/alex/Pictures", "/home/alex/Downloads", "/home/alex/Scripts", "/etc", "/etc/nginx", "/var", "/var/log", "/srv", "/srv/media", "/srv/backups")
    fun file(path: String, kind: FileKind, size: Long, text: String? = null, metadata: Map<String, String> = emptyMap()) = VirtualFile(path, kind = kind, sizeBytes = text?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: size, text = text, metadata = metadata, owner = if (path.startsWith("/etc") || path.startsWith("/var")) "root" else "alex", mode = if (kind == FileKind.Script) "755" else "644")
    return FilesState(directories.map { VirtualFile(it, directory = true) } + listOf(
        file("/home/alex/Documents/README.md", FileKind.Text, 0, "# Home server\nWelcome to Nexora's offline virtual filesystem.\nAll edits are simulated and stored privately on this device.\n"),
        file("/home/alex/Documents/notes.txt", FileKind.Text, 0, "Maintenance checklist\n- Review backup health\n- Check drive temperatures\n"),
        file("/etc/nginx/nginx.conf", FileKind.Config, 0, "# Demonstration only; never executed\nworker_processes auto;\nevents { worker_connections 1024; }\nhttp { server { listen 80; } }\n"),
        file("/home/alex/Scripts/backup.sh", FileKind.Script, 0, "#!/bin/sh\n# Virtual sample — not executable by Nexora\necho 'Backup demonstration'\n", mapOf("interpreter" to "POSIX shell", "execution" to "Disabled in demo")),
        file("/var/log/system.log", FileKind.Log, 0, "Dec 08 14:45:01 arch-home systemd: Started nginx.service\nDec 08 14:49:10 arch-home backup: Last backup completed\n"),
        file("/home/alex/Pictures/mountain.jpg", FileKind.Image, 2841190, metadata = mapOf("dimensions" to "3840 × 2160", "format" to "JPEG", "color" to "sRGB", "preview" to "Mountain landscape (sample metadata only)")),
        file("/home/alex/Pictures/dashboard.png", FileKind.Image, 418221, metadata = mapOf("dimensions" to "1920 × 1080", "format" to "PNG")),
        file("/srv/backups/home-2026-12-08.tar.gz", FileKind.Archive, 536870912, metadata = mapOf("format" to "gzip / tar", "entries" to "1,248", "contents" to "Documents/, Pictures/, Scripts/")),
        file("/srv/media/evening-session.flac", FileKind.Media, 38122496, metadata = mapOf("duration" to "04:32", "codec" to "FLAC", "sample rate" to "44.1 kHz", "artist" to "Demo collection")),
        file("/srv/media/home-tour.mp4", FileKind.Media, 186122496, metadata = mapOf("duration" to "02:18", "codec" to "H.264", "dimensions" to "1920 × 1080")),
        file("/home/alex/Downloads/firmware.bin", FileKind.Binary, 8388608, metadata = mapOf("format" to "Binary data", "preview" to "No executable bytes; metadata only"))
    ), favorites = setOf("/home/alex/Documents", "/srv/media"), recents = listOf("/home/alex/Documents/README.md", "/etc/nginx/nginx.conf"))
}

internal fun inferredKind(name: String): FileKind = when (name.substringAfterLast('.', "").lowercase()) {
    "txt", "md", "csv" -> FileKind.Text
    "conf", "json", "yaml", "yml", "toml", "ini" -> FileKind.Config
    "sh", "py", "js" -> FileKind.Script
    "log" -> FileKind.Log
    "jpg", "jpeg", "png", "webp", "gif" -> FileKind.Image
    "zip", "gz", "tar", "xz" -> FileKind.Archive
    "mp4", "mp3", "flac", "mkv", "wav" -> FileKind.Media
    else -> FileKind.Binary
}
