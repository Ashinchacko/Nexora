package io.nexora.mock.files.live

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import io.nexora.mock.R

/** Keeps an existing user-started transfer visible. A service start never creates a session or opens a socket. */
internal class PhoneTransferService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "File transfers", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_server_notification)
            .setContentTitle("Nexora file transfers")
            .setContentText("Open Transfers in Files to check progress or pause.")
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOnlyAlertOnce(true).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, io.nexora.mock.MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        try {
            startForeground(STATUS_ID, notification)
            if (owner?.active != true) stopSelf(startId)
        } catch (_: RuntimeException) {
            // Android may refuse a late foreground start. The private checkpoints remain resumable.
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        owner?.timeout()
        stopSelf(startId)
    }

    companion object {
        private const val CHANNEL = "nexora.files.transfer"
        private const val STATUS_ID = 47512
        private const val RESULT_ID = 47513

        fun report(context: Context, id: String, title: String, message: String, kind: String) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java)
                if (!manager.areNotificationsEnabled()) return
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "File transfers", NotificationManager.IMPORTANCE_LOW))
                if (kind != "waiting") manager.cancel("$id:waiting", RESULT_ID)
                val notification = Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_server_notification)
                    .setContentTitle(title)
                    .setContentText(message)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(true)
                    .setContentIntent(PendingIntent.getActivity(context, 0,
                        Intent(context, io.nexora.mock.MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                    .build()
                manager.notify("$id:$kind", RESULT_ID, notification)
            }
        }
        @Volatile private var owner: PhoneTransferQueue? = null

        fun start(context: Context, queue: PhoneTransferQueue) {
            owner = queue
            try {
                context.startForegroundService(Intent(context, PhoneTransferService::class.java))
            } catch (_: RuntimeException) {
                // Android can restrict starts after a provider returns while the activity is backgrounded.
            }
        }

        fun stop(context: Context, queue: PhoneTransferQueue) {
            if (owner === queue) {
                owner = null
                context.stopService(Intent(context, PhoneTransferService::class.java))
            }
        }
    }
}
