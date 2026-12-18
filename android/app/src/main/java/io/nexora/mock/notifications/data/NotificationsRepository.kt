package io.nexora.mock.notifications.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class NotificationState(
    val history: List<ServerEvent> = emptyList(),
    val demoSent: Boolean = false,
    val enabled: Boolean = true,
    val categories: Map<NotificationCategory, Boolean> = emptyMap(),
) {
    fun isCategoryEnabled(category: NotificationCategory) = categories[category] != false
}

enum class NotificationResult(val message: String) {
    POSTED("Demo notification sent"),
    DUPLICATE("This notification has already been sent"),
    DISABLED("Enable server and disk and storage alerts to send the demo notification"),
    BLOCKED("Allow notifications and enable the Critical alerts channel in Android Settings"),
    AUTH_REQUIRED("Sign in as an administrator to send notifications"),
    FAILED("Could not send the notification. Try again."),
}

interface NotificationPublisher {
    fun hasAccess(): Boolean = true
    fun canPost(event: ServerEvent): Boolean
    fun post(event: ServerEvent): NotificationResult
    fun isPosted(event: ServerEvent): Boolean = false
}

interface NotificationStore {
    fun load(): String?
    fun save(snapshot: String): Boolean
}

internal data class NotificationLedger(
    val state: NotificationState = NotificationState(),
    val delivered: List<String> = emptyList(),
    val ongoing: Map<String, ServerEventType> = emptyMap(),
    val pending: ServerEvent? = null,
) {
    val visibleState get() = state.copy(demoSent = state.demoSent || pending?.demo == true)
}

/** Single app-scoped ingress for local notifications. Nothing subscribes or calls it in the background. */
class PersistentNotificationsRepository(
    private val store: NotificationStore,
    private val dispatcher: NotificationPublisher,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var ledger = NotificationCodec.decode(store.load())
    private val mutableState = MutableStateFlow(ledger.visibleState)
    val state: StateFlow<NotificationState> = mutableState.asStateFlow()

    init {
        ledger.pending?.let { event ->
            val recovered = if (dispatcher.isPosted(event)) completed(event) else {
                // Once the app asked Android to deliver, a dismissed notification may no longer
                // be observable. Keep the manual latch until an explicit reset in that case.
                ledger.copy(pending = null, state = ledger.visibleState)
            }
            save(recovered)
        }
    }

    @Synchronized
    fun sendDemo(profileId: String): NotificationResult {
        if (!dispatcher.hasAccess()) return NotificationResult.AUTH_REQUIRED
        if (ledger.visibleState.demoSent) return NotificationResult.DUPLICATE
        val event = ServerEventTemplates.demoDiskFailure(profileId, now()).copy(id = UUID.randomUUID().toString())
        return deliver(event)
    }

    /** Future API, WebSocket or push adapters can supply validated structured events here. */
    @Synchronized
    fun accept(event: ServerEvent): NotificationResult {
        if (!dispatcher.hasAccess()) return NotificationResult.AUTH_REQUIRED
        if (event.demo || !event.valid() || ledger.pending != null) return NotificationResult.FAILED
        val ongoingKey = event.ongoingKey?.let { scopedKey(event.serverId, it) }
        if (scopedKey(event.serverId, event.id) in ledger.delivered ||
            (ongoingKey != null && ledger.ongoing[ongoingKey] == event.type)
        ) return NotificationResult.DUPLICATE
        val incoming = event.copy(read = false)
        val result = when {
            !ledger.state.enabled || !ledger.state.isCategoryEnabled(incoming.category) -> NotificationResult.DISABLED
            !dispatcher.canPost(incoming) -> NotificationResult.BLOCKED
            else -> return deliver(incoming)
        }
        // Android delivery settings apply to the notification shade. The inbox still records the event.
        return if (save(completed(incoming))) result else NotificationResult.FAILED
    }

    @Synchronized
    fun resolveOngoing(serverId: String, ongoingKey: String): Boolean =
        save(ledger.copy(ongoing = ledger.ongoing - scopedKey(serverId, ongoingKey)))

    @Synchronized
    fun resetDemo(): Boolean = save(ledger.copy(
        state = ledger.state.copy(demoSent = false),
        pending = ledger.pending?.takeUnless { it.demo },
    ))

    @Synchronized
    fun clearHistory(): Boolean = save(ledger.copy(state = ledger.state.copy(history = emptyList())))

    @Synchronized
    fun markRead(eventId: String): Boolean = updateHistory { event ->
        if (event.id == eventId) event.copy(read = true) else event
    }

    @Synchronized
    fun markAllRead(): Boolean = updateHistory { it.copy(read = true) }

    @Synchronized
    fun setEnabled(enabled: Boolean): Boolean = save(ledger.copy(state = ledger.state.copy(enabled = enabled)))

    @Synchronized
    fun setCategoryEnabled(category: NotificationCategory, enabled: Boolean): Boolean = save(ledger.copy(
        state = ledger.state.copy(categories = ledger.state.categories + (category to enabled)),
    ))

    private fun updateHistory(transform: (ServerEvent) -> ServerEvent): Boolean =
        save(ledger.copy(state = ledger.state.copy(history = ledger.state.history.map(transform))))

    private fun deliver(event: ServerEvent): NotificationResult {
        if (ledger.pending != null || !event.valid()) return NotificationResult.FAILED
        if (!ledger.state.enabled || !ledger.state.isCategoryEnabled(event.category)) return NotificationResult.DISABLED
        if (!dispatcher.canPost(event)) return NotificationResult.BLOCKED

        val previous = ledger
        if (!save(previous.copy(pending = event), publish = false)) return NotificationResult.FAILED
        val result = dispatcher.post(event)
        if (!save(if (result == NotificationResult.POSTED) completed(event) else previous)) {
            mutableState.value = ledger.visibleState
            return NotificationResult.FAILED
        }
        return result
    }

    private fun completed(event: ServerEvent): NotificationLedger {
        val history = (listOf(event) + ledger.state.history).sortedByDescending { it.timestamp }.take(HISTORY_LIMIT)
        val completed = ledger.copy(
            state = ledger.state.copy(history = history, demoSent = ledger.state.demoSent || event.demo),
            pending = null,
        )
        if (event.demo) return completed

        val ongoingKey = event.ongoingKey?.let { scopedKey(event.serverId, it) }
        val ongoing = if (ongoingKey == null) ledger.ongoing else {
            val updated = ledger.ongoing - ongoingKey + (ongoingKey to event.type)
            updated.entries.toList().takeLast(RECEIPT_LIMIT).associate { it.toPair() }
        }
        return completed.copy(
            delivered = (ledger.delivered + scopedKey(event.serverId, event.id)).takeLast(RECEIPT_LIMIT),
            ongoing = ongoing,
        )
    }

    private fun save(next: NotificationLedger, publish: Boolean = true): Boolean {
        if (next != ledger && !store.save(NotificationCodec.encode(next))) return false
        ledger = next
        if (publish) mutableState.value = next.visibleState
        return true
    }

    private fun scopedKey(serverId: String, key: String) = "${serverId.length}:$serverId$key"

    private fun ServerEvent.valid() = id.isNotBlank() && id.length <= 256 &&
        serverId.isNotBlank() && serverId.length <= 256 && serverName.isNotBlank() && serverName.length <= 256 &&
        message.isNotBlank() && message.length <= 1024 && timestamp >= 0 &&
        (resourceId?.length ?: 0) <= 256 && (ongoingKey == null || ongoingKey.isNotBlank() && ongoingKey.length <= 256)

    private companion object {
        const val HISTORY_LIMIT = 100
        const val RECEIPT_LIMIT = 512
    }
}
