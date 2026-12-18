package io.nexora.mock.extras

import io.nexora.mock.demo.*
import org.junit.Assert.*
import org.junit.Test

class DemoExtrasTest {
    @Test fun terminalGrammarIsClosedAndRejectsShellSyntax() {
        assertEquals(DemoVerb.Status, parseDemoVerb("  status  "))
        assertEquals(DemoVerb.Preview("/srv/compose.yaml"), parseDemoVerb("cat /srv/compose.yaml"))
        assertEquals(DemoVerb.Tick(30), parseDemoVerb("tick 30"))
        listOf("", "ssh host", "sh", "sudo reboot", "status; reboot", "status && files", "cat /etc/passwd | more", "cat /srv/../etc/shadow", "tick -1", "tick 0", "tick 3601", "tick 99999999999999999999", "help extra", "$(reboot)", "`id`", "status\nfiles").forEach { assertNull("Rejected: $it", parseDemoVerb(it)) }
    }

    @Test fun terminalReadsOnlyBundledStateAndAdvancesOnlyExplicitSimulationTime() {
        val repo = InMemoryDemoRepository()
        val before = repo.state.value
        listOf(DemoVerb.Help, DemoVerb.Status, DemoVerb.Services, DemoVerb.Processes, DemoVerb.Containers, DemoVerb.Journal, DemoVerb.Files, DemoVerb.Preview("/srv/compose.yaml"), DemoVerb.Preview("/etc/passwd")).forEach { assertTrue(runDemoVerb(repo, it).isNotBlank()) }
        assertEquals(before, repo.state.value)
        assertEquals("No demo text file at this path", runDemoVerb(repo, DemoVerb.Preview("/etc/passwd")))
        runDemoVerb(repo, DemoVerb.Tick(30))
        assertEquals(before.now.plusSeconds(30), repo.state.value.now)
        val after = repo.state.value
        runDemoVerb(repo, DemoVerb.Tick(-1))
        assertEquals(after, repo.state.value)
    }

    @Test fun browserResolvesSyntheticParentsWithoutPhysicalFilesystem() {
        val files = InMemoryDemoRepository().state.value.files
        val roots = demoChildren(files, "/")
        assertEquals(listOf("/home", "/srv", "/var"), roots.map { it.path })
        assertTrue(roots.all { it.directory })
        assertEquals("/var/log", demoChildren(files, "/var").single().path)
        val file = demoChildren(files, "/var/log").single()
        assertEquals("/var/log/demo.log", file.path)
        assertFalse(file.directory)
        assertNotNull(file.file?.preview)
        assertTrue(demoChildren(files, "/does-not-exist").isEmpty())
    }

    @Test fun enrichedTelemetryBalancesMemoryAndPreservesUnknownReadings() {
        val repo = InMemoryDemoRepository()
        val state = repo.state.value
        state.history.forEach { sample ->
            if (sample.memoryUsedBytes == null) {
                assertNull(sample.memoryCacheBytes); assertNull(sample.memoryBuffersBytes); assertNull(sample.memoryFreeBytes); assertNull(sample.cpuFrequencyMhz); assertNull(sample.loadAverage)
            } else {
                assertEquals(state.host.ramBytes, sample.memoryUsedBytes + sample.memoryCacheBytes!! + sample.memoryBuffersBytes!! + sample.memoryFreeBytes!!)
                assertTrue(sample.memoryFreeBytes >= 0)
                assertTrue(sample.cpuFrequencyMhz!! in 2900.0..3700.0)
                val load = sample.loadAverage!!
                assertTrue(load.oneMinute in 0.0..12.0)
                assertTrue(load.fiveMinutes in 0.0..12.0)
                assertTrue(load.fifteenMinutes in 0.0..12.0)
            }
        }
        // A zero-utilization instant can still retain averaged runnable-task demand.
        assertEquals(0.0, state.current.cpuPercent!!, 0.0)
        assertTrue(state.current.loadAverage!!.oneMinute > 0)
        repo.power(PowerAction.Shutdown, confirmed = true)
        repo.advance()
        assertNull(repo.state.value.current.loadAverage)
        assertNull(repo.state.value.current.memoryCacheBytes)
        assertNull(repo.state.value.current.cpuFrequencyMhz)
    }
}
