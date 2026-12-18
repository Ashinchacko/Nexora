package io.nexora.mock.notifications.data

import kotlinx.coroutines.flow.Flow

data class ServerEventPage(val events: List<ServerEvent>, val nextCursor: String?)

fun interface ServerEventApi {
    suspend fun fetch(serverId: String, afterCursor: String?): ServerEventPage
}

fun interface ServerEventStream {
    fun events(serverId: String): Flow<ServerEvent>
}

fun interface ServerEventSync {
    suspend fun synchronize(serverId: String)
}

fun interface ServerEventPushReceiver {
    suspend fun receive(event: ServerEvent): NotificationResult
}
