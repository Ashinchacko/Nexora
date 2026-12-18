package io.nexora.mock.extras

import io.nexora.mock.demo.*

/** Closed grammar. Input is never passed to a shell, process, socket or filesystem. */
sealed interface DemoVerb {
    data object Help : DemoVerb
    data object Status : DemoVerb
    data object Services : DemoVerb
    data object Processes : DemoVerb
    data object Containers : DemoVerb
    data object Journal : DemoVerb
    data object Files : DemoVerb
    data class Preview(val path: String) : DemoVerb
    data class Tick(val seconds: Long) : DemoVerb
}
fun parseDemoVerb(input: String): DemoVerb? {
    val words = input.trim().split(Regex("\\s+"))
    return when (words.firstOrNull()) {
        "help" -> if (words.size == 1) DemoVerb.Help else null
        "status" -> if (words.size == 1) DemoVerb.Status else null
        "services" -> if (words.size == 1) DemoVerb.Services else null
        "processes" -> if (words.size == 1) DemoVerb.Processes else null
        "containers" -> if (words.size == 1) DemoVerb.Containers else null
        "journal" -> if (words.size == 1) DemoVerb.Journal else null
        "files" -> if (words.size == 1) DemoVerb.Files else null
        "cat" -> words.getOrNull(1)?.takeIf { words.size == 2 && it.startsWith('/') && !it.contains("..") && it.matches(Regex("/[A-Za-z0-9_./-]+")) }?.let { DemoVerb.Preview(it) }
        "tick" -> if (words.size == 2) words[1].toLongOrNull()?.takeIf { it in 1..3600 }?.let { DemoVerb.Tick(it) } else null
        else -> null
    }
}
fun runDemoVerb(repository: DemoRepository, verb: DemoVerb): String {
    val state = repository.state.value
    return when (verb) {
        DemoVerb.Help -> "Local demo verbs only:\nhelp · status · services · processes · containers · journal · files\ncat /srv/compose.yaml\ntick <1–3600 seconds>\nNo shell, SSH, network or real host access."
        DemoVerb.Status -> "${state.host.name} · ${state.host.os}\n${state.powerState} · ${state.now}\n${state.host.cpu} · ${state.host.cores}c/${state.host.threads}t\nCPU ${state.current.cpuPercent?.let { "%.1f%%".format(it) } ?: "Unavailable"}"
        DemoVerb.Services -> state.services.joinToString("\n") { "${it.status}  ${it.id}" }
        DemoVerb.Processes -> state.processes.filter { it.running }.joinToString("\n") { "${it.pid}  ${it.user}  ${it.name}" }.ifEmpty { "No running demo processes" }
        DemoVerb.Containers -> state.containers.joinToString("\n") { "${it.name}  ${it.status}  ${it.image}" }
        DemoVerb.Journal -> state.journal.takeLast(30).joinToString("\n") { "${it.at} ${it.priority} ${it.unitId ?: "host"}: ${it.message}" }
        DemoVerb.Files -> state.files.joinToString("\n") { "${it.mode} ${it.owner} ${it.path}" }
        is DemoVerb.Preview -> state.files.find { it.path == verb.path && !it.directory }?.preview ?: "No demo text file at this path"
        is DemoVerb.Tick -> { if (verb.seconds !in 1..3600) "Tick must be between 1 and 3600 seconds" else { repository.advance(verb.seconds); "Simulation time: ${repository.state.value.now}" } }
    }
}

data class BrowserEntry(val path: String, val directory: Boolean, val file: DemoFile?)
/** Synthesizes parent directory entries from the bundled demo records, never the actual filesystem. */
fun demoChildren(files: List<DemoFile>, directory: String): List<BrowserEntry> {
    val prefix = if (directory == "/") "/" else directory.trimEnd('/') + "/"
    return files.filter { it.path.startsWith(prefix) && it.path != directory }.map { file ->
        val child = file.path.removePrefix(prefix).substringBefore('/')
        val path = prefix + child
        val exact = files.find { it.path == path }
        BrowserEntry(path, exact?.directory ?: true, exact)
    }.distinctBy { it.path }.sortedWith(compareByDescending<BrowserEntry> { it.directory }.thenBy { it.path })
}
