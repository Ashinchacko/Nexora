package io.nexora.mock.notifications.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class NotificationsRepositoryTest {
    private class Store : NotificationStore {
        var snapshot: String? = null
        var remainingWrites = Int.MAX_VALUE

        override fun load() = snapshot

        override fun save(snapshot: String): Boolean {
            if (remainingWrites == 0) return false
            remainingWrites--
            this.snapshot = snapshot
            return true
        }
    }

    private class Dispatcher : NotificationPublisher {
        val posted = mutableListOf<ServerEvent>()
        var authorized = true
        var available = true
        var result = NotificationResult.POSTED

        override fun hasAccess() = authorized

        override fun canPost(event: ServerEvent) = available

        override fun post(event: ServerEvent): NotificationResult {
            if (result == NotificationResult.POSTED) posted += event
            return result
        }

        override fun isPosted(event: ServerEvent) = posted.any { it.id == event.id }
    }

    @Test fun unauthorizedDeliveryLeavesHistoryAndManualLatchUntouched() {
        val store = Store()
        val dispatcher = Dispatcher().apply { authorized = false }
        val repository = PersistentNotificationsRepository(store, dispatcher)
        val offline = ServerEventTemplates.create(
            "offline", "profile", "arch-home", ServerEventType.SERVER_OFFLINE, 100,
        )

        assertEquals(NotificationResult.AUTH_REQUIRED, repository.sendDemo("profile"))
        assertEquals(NotificationResult.AUTH_REQUIRED, repository.accept(offline))
        assertFalse(repository.state.value.demoSent)
        assertTrue(repository.state.value.history.isEmpty())
        assertTrue(dispatcher.posted.isEmpty())
        assertEquals(null, store.snapshot)

        dispatcher.authorized = true
        dispatcher.result = NotificationResult.AUTH_REQUIRED
        assertEquals(NotificationResult.AUTH_REQUIRED, repository.sendDemo("profile"))
        assertFalse(repository.state.value.demoSent)
        assertTrue(repository.state.value.history.isEmpty())

        dispatcher.result = NotificationResult.POSTED
        assertEquals(NotificationResult.POSTED, repository.sendDemo("profile"))
        dispatcher.authorized = false
        assertEquals(NotificationResult.AUTH_REQUIRED, repository.sendDemo("profile"))
        assertEquals(1, dispatcher.posted.size)
    }

    @Test fun manualDemoHasExactCopyAndLatchSurvivesRecreationAndHistoryClear() {
        val store = Store()
        val dispatcher = Dispatcher()
        val repository = PersistentNotificationsRepository(store, dispatcher) { 100L }
        assertEquals(NotificationResult.POSTED, repository.sendDemo("profile"))
        val demo = dispatcher.posted.single()
        assertEquals("profile", demo.serverId)
        assertEquals("arch-home", demo.serverName)
        assertEquals("Disk failure detected", demo.title)
        assertEquals("arch-home — Seagate IronWolf /dev/sdb has failed. Media RAID 1 is degraded.", demo.message)
        assertEquals("View storage", demo.actionLabel)
        assertEquals(NotificationDestination.STORAGE, demo.destination)
        assertEquals(NexoraNotificationChannel.CRITICAL, demo.notificationChannel())
        assertEquals(listOf(demo), repository.state.value.history)
        assertTrue(demo.demo)

        val reopened = PersistentNotificationsRepository(store, dispatcher) { 200L }
        assertTrue(reopened.state.value.demoSent)
        assertEquals(NotificationResult.DUPLICATE, reopened.sendDemo("profile"))
        assertTrue(reopened.clearHistory())
        assertTrue(reopened.state.value.history.isEmpty())
        assertTrue(reopened.state.value.demoSent)

        val cleared = PersistentNotificationsRepository(store, dispatcher) { 300L }
        assertEquals(NotificationResult.DUPLICATE, cleared.sendDemo("profile"))
        assertTrue(cleared.resetDemo())
        assertEquals(1, dispatcher.posted.size)
        assertEquals(NotificationResult.POSTED, cleared.sendDemo("profile"))
        assertEquals(2, dispatcher.posted.size)
        assertEquals(1, cleared.state.value.history.size)
        assertNotEquals(demo.id, cleared.state.value.history.single().id)
    }

    @Test fun simulatesPermissionDenialAndPreferencesWithoutConsumingDemo() {
        val store = Store()
        val dispatcher = Dispatcher()
        val repository = PersistentNotificationsRepository(store, dispatcher)
        assertTrue(repository.setEnabled(false))
        assertEquals(NotificationResult.DISABLED, repository.sendDemo("profile"))
        assertTrue(repository.setEnabled(true))
        assertTrue(repository.setCategoryEnabled(NotificationCategory.STORAGE, false))

        val reopened = PersistentNotificationsRepository(store, dispatcher)
        assertFalse(reopened.state.value.isCategoryEnabled(NotificationCategory.STORAGE))
        assertTrue(reopened.state.value.isCategoryEnabled(NotificationCategory.SERVER))
        assertEquals(NotificationResult.DISABLED, reopened.sendDemo("profile"))
        assertTrue(reopened.setCategoryEnabled(NotificationCategory.STORAGE, true))

        dispatcher.available = false
        assertEquals(NotificationResult.BLOCKED, reopened.sendDemo("profile"))
        dispatcher.available = true
        dispatcher.result = NotificationResult.BLOCKED
        assertEquals(NotificationResult.BLOCKED, reopened.sendDemo("profile"))
        assertFalse(reopened.state.value.demoSent)
        assertTrue(reopened.state.value.history.isEmpty())
        assertTrue(dispatcher.posted.isEmpty())

        dispatcher.result = NotificationResult.POSTED
        assertEquals(NotificationResult.POSTED, reopened.sendDemo("profile"))
    }

    @Test fun persistsReadStatusAndDeduplicationIndependentlyOfHistory() {
        val store = Store()
        val dispatcher = Dispatcher()
        val repository = PersistentNotificationsRepository(store, dispatcher)
        val offline = ServerEventTemplates.create(
            "offline-1", "profile", "arch-home", ServerEventType.SERVER_OFFLINE, 100, ongoingKey = "offline",
        )
        val later = offline.copy(id = "offline-2", timestamp = 200)
        assertEquals(NotificationResult.POSTED, repository.accept(offline))
        assertEquals(NotificationResult.DUPLICATE, repository.accept(later))
        assertEquals(NotificationResult.POSTED, repository.accept(later.copy(serverId = "other")))
        assertTrue(repository.markRead(offline.id))

        val reopened = PersistentNotificationsRepository(store, dispatcher)
        assertEquals(listOf(false, true), reopened.state.value.history.map { it.read })
        assertTrue(reopened.markAllRead())
        assertTrue(reopened.state.value.history.all { it.read })
        assertTrue(reopened.clearHistory())
        assertEquals(NotificationResult.DUPLICATE, reopened.accept(offline))
        assertEquals(NotificationResult.DUPLICATE, reopened.accept(later))
        assertTrue(reopened.resolveOngoing("profile", "offline"))
        assertEquals(NotificationResult.POSTED, reopened.accept(later))
    }

    @Test fun concurrentManualActionsPostOnce() {
        val store = Store()
        val dispatcher = Dispatcher()
        val repository = PersistentNotificationsRepository(store, dispatcher)
        val workers = Executors.newFixedThreadPool(4)
        try {
            val results = (1..12).map { workers.submit<NotificationResult> { repository.sendDemo("profile") } }
                .map { it.get() }
            assertEquals(1, results.count { it == NotificationResult.POSTED })
            assertEquals(11, results.count { it == NotificationResult.DUPLICATE })
            assertEquals(1, dispatcher.posted.size)
            assertEquals(1, repository.state.value.history.size)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun restartRecoversDeliveredJournalWithoutPostingAgain() {
        val store = Store().apply { remainingWrites = 1 }
        val dispatcher = Dispatcher()
        val repository = PersistentNotificationsRepository(store, dispatcher)
        assertEquals(NotificationResult.FAILED, repository.sendDemo("profile"))
        assertTrue(repository.state.value.demoSent)
        assertTrue(repository.state.value.history.isEmpty())

        store.remainingWrites = 10
        val reopened = PersistentNotificationsRepository(store, dispatcher)
        assertEquals(dispatcher.posted.single(), reopened.state.value.history.single())
        assertEquals(NotificationResult.DUPLICATE, reopened.sendDemo("profile"))
        assertEquals(1, dispatcher.posted.size)
    }
}
