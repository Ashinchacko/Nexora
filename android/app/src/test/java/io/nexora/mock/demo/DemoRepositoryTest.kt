package io.nexora.mock.demo

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class DemoRepositoryTest {
    private val time = Instant.parse("2026-12-08T14:50:00Z")
    private fun repo(seed: Long = 5600) = InMemoryDemoRepository(DemoClock { time }, seed)

    @Test fun deterministicSeedHasConsistentRelationshipsAndExplicitMissingAndZero() {
        val a = repo().state.value
        assertEquals(a, repo().state.value)
        assertEquals("Arch Linux", a.host.os)
        assertEquals(6, a.host.cores)
        assertEquals(12, a.host.threads)
        assertEquals(16 * GIB, a.host.ramBytes)
        assertEquals(8 * GIB, a.host.swapBytes)
        assertEquals(3, a.interfaces.size)
        assertEquals(4, a.drives.size)
        assertTrue(a.services.size >= 25)
        assertTrue(a.mounts.size >= 6)
        assertEquals(0.0, a.current.cpuPercent!!, 0.0)
        assertEquals(0L, a.current.swapUsedBytes)
        assertNull(a.interfaces[1].address)
        assertNull(a.filesystems.first { it.partitionId == "sdc1" }.usedBytes)
        a.filesystems.forEach { fs ->
            if (fs.usedBytes != null && fs.availableBytes != null) assertEquals(fs.totalBytes, fs.usedBytes + fs.availableBytes)
            fs.partitionId?.let { assertNotNull(a.partitions.find { p -> p.id == it }) }
        }
        a.drives.forEach { drive -> assertTrue(a.partitions.filter { it.driveId == drive.id }.sumOf { it.sizeBytes } <= drive.capacityBytes) }
        a.mounts.forEach { assertNotNull(a.filesystem(it)) }
        a.services.filter { it.pid != null }.forEach { service -> assertTrue(a.processes.any { it.pid == service.pid && it.serviceId == service.id }) }
        assertTrue(a.backup.lastSuccess!! < a.backup.lastAttempt)
    }

    @Test fun historiesCoverDayAdvanceBoundedlyAndRetainGaps() {
        val repository = repo()
        val initial = repository.state.value
        assertEquals(time.minusSeconds(86400), initial.history.first().at)
        assertEquals(time, initial.history.last().at)
        assertTrue(initial.history.any { it.cpuPercent == null })
        assertTrue(initial.history.all { it.perCorePercent.size == 12 })
        repository.advance(86400)
        repository.advance(86400)
        val state = repository.state.value
        assertEquals(time.plusSeconds(172800), state.now)
        assertTrue(state.history.size <= InMemoryDemoRepository.MAX_HISTORY)
        assertTrue(state.history.first().at >= state.now.minusSeconds(86400))
        assertTrue(state.history.zipWithNext().all { it.first.at < it.second.at })
        state.history.forEach { sample ->
            sample.cpuPercent?.let { assertTrue(it in 0.0..100.0) }
            sample.memoryUsedBytes?.let { assertTrue(it in 0..state.host.ramBytes) }
            sample.swapUsedBytes?.let { assertTrue(it in 0..state.host.swapBytes) }
        }
        val b = repo(); b.advance(86400); b.advance(86400)
        assertEquals(state, b.state.value)
        assertNotEquals(repo(1).state.value.history, repo(2).state.value.history)
    }

    @Test fun serviceTransitionsPropagateAcrossProcessesJournalAndUnit() {
        val repository = repo()
        val id = "nginx.service"
        assertTrue(repository.serviceAction(id, ServiceAction.Stop).success)
        assertFalse(repository.state.value.processes.any { it.serviceId == id })
        assertFalse(repository.serviceAction(id, ServiceAction.Reload).success)
        assertTrue(repository.serviceAction(id, ServiceAction.Start).success)
        assertTrue(repository.state.value.processes.any { it.serviceId == id })
        assertTrue(repository.serviceAction(id, ServiceAction.Restart).success)
        assertEquals(1, repository.state.value.services.first { it.id == id }.restartCount)
        assertTrue(repository.serviceAction(id, ServiceAction.Reload).success)
        assertTrue(repository.serviceAction(id, ServiceAction.Disable).success)
        assertFalse(repository.state.value.services.first { it.id == id }.enabled)
        assertTrue(repository.serviceAction(id, ServiceAction.Mask).success)
        assertFalse(repository.serviceAction(id, ServiceAction.Restart).success)
        assertTrue(repository.serviceAction(id, ServiceAction.Unmask).success)
        assertTrue(repository.serviceAction(id, ServiceAction.Enable).success)
        val beforeInvalid = repository.state.value
        assertFalse(repository.saveUnit(id, "[Unit]\nDescription=No service section").success)
        assertEquals(beforeInvalid, repository.state.value)
        val unit = "[Unit]\nDescription=Edited demo\n[Service]\nExecStart=/demo/never-executed\n"
        assertTrue(repository.saveUnit(id, unit).success)
        assertEquals(unit, repository.state.value.services.first { it.id == id }.unit)
        val pid = repository.state.value.services.first { it.id == id }.pid!!
        assertTrue(repository.stopProcess(pid).success)
        assertEquals(ServiceStatus.Stopped, repository.state.value.services.first { it.id == id }.status)
        assertTrue(repository.state.value.logs(id).size > 5)
        assertTrue(repository.serviceAction("backup.service", ServiceAction.ResetFailed).success)
        assertEquals(ServiceStatus.Stopped, repository.state.value.services.first { it.id == "backup.service" }.status)
    }

    @Test fun containersPowerStorageUpdatesBackupAreSafeSharedTransitions() {
        val repository = repo()
        assertTrue(repository.containerAction("web", ContainerAction.Pause).success)
        assertEquals("Paused", repository.state.value.containers.first().status)
        assertTrue(repository.containerAction("web", ContainerAction.Resume).success)
        assertTrue(repository.containerAction("web", ContainerAction.Restart).success)
        assertEquals(1, repository.state.value.containers.first().restartCount)
        assertTrue(repository.containerAction("web", ContainerAction.Stop).success)
        assertFalse(repository.containerAction("web", ContainerAction.Pause).success)
        assertTrue(repository.containerAction("web", ContainerAction.Start).success)
        val before = repository.state.value
        assertFalse(repository.power(PowerAction.Shutdown).success)
        assertFalse(repository.storageAction("sda", StorageAction.Standby, true).success)
        assertEquals(before, repository.state.value)
        assertTrue(repository.storageAction("sdc", StorageAction.CheckHealth).success)
        assertEquals("Unavailable", repository.state.value.drives.last().health)
        assertTrue(repository.applyUpdates().success)
        assertEquals(0, repository.state.value.updates.available)
        assertFalse(repository.applyUpdates().success)
        assertTrue(repository.runBackup().success)
        assertEquals("Healthy", repository.state.value.backup.status)
        assertEquals(repository.state.value.now, repository.state.value.backup.lastSuccess)
        assertTrue(repository.power(PowerAction.Shutdown, true).success)
        assertTrue(repository.state.value.services.none { it.status == ServiceStatus.Running })
        assertTrue(repository.state.value.processes.isEmpty())
        assertFalse(repository.serviceAction("nginx.service", ServiceAction.Start).success)
        repository.advance()
        assertNull(repository.state.value.current.cpuPercent)
        assertTrue(repository.power(PowerAction.Wake, true).success)
        assertEquals(repository.state.value.now, repository.state.value.host.bootedAt)
        assertTrue(repository.state.value.services.any { it.status == ServiceStatus.Running })
        assertTrue(repository.power(PowerAction.Reboot, true).success)
    }

    @Test fun journalIsBoundedAndUnknownTargetsDoNotMutateState() {
        val repository = repo()
        val before = repository.state.value
        assertFalse(repository.serviceAction("missing", ServiceAction.Start).success)
        assertFalse(repository.stopProcess(-1).success)
        assertFalse(repository.containerAction("missing", ContainerAction.Start).success)
        assertFalse(repository.storageAction("missing", StorageAction.CheckHealth).success)
        assertEquals(before, repository.state.value)
        repeat(510) { repository.serviceAction("nginx.service", ServiceAction.Reload) }
        val logs = repository.state.value.journal
        assertEquals(500, logs.size)
        assertTrue(logs.zipWithNext().all { it.first.id < it.second.id })
    }
}
