package com.teledock.app.transport

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.teledock.app.R

/**
 * Foreground service for an active keyboard session: keeps the process (and
 * its Noise session) alive while the keyboard screen is open, with a visible
 * notification.
 */
class KeyboardSessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pcName = intent?.getStringExtra(EXTRA_PC_NAME).orEmpty()
        val notification = buildNotification(pcName)
        // Never crash the app over the keep-alive service: if the platform
        // refuses (missing prerequisite permission, FGS start restrictions),
        // stop quietly.
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.isSuccess
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(pcName: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.keyboard_service_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.keyboard_service_title))
            .setContentText(
                if (pcName.isEmpty()) {
                    getString(R.string.feature_keyboard)
                } else {
                    getString(R.string.keyboard_service_text, pcName)
                }
            )
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "keyboard_session"
        private const val NOTIFICATION_ID = 4711
        private const val EXTRA_PC_NAME = "pc_name"

        fun start(context: Context, pcName: String) {
            val intent = Intent(context, KeyboardSessionService::class.java)
                .putExtra(EXTRA_PC_NAME, pcName)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, KeyboardSessionService::class.java))
            }
        }
    }
}
