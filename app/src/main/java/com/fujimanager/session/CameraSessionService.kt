package com.fujimanager.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.fujimanager.MainActivity
import com.fujimanager.R

/**
 * Foreground Service `connectedDevice` per mantenere attiva la sessione Wi-Fi / USB-C
 * e mostrare lo stato del trasferimento batch.
 */
class CameraSessionService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val title = intent?.getStringExtra(EXTRA_TITLE) ?: getString(R.string.app_name)
        val subtitle = intent?.getStringExtra(EXTRA_SUBTITLE) ?: "Connessione fotocamera attiva"
        val current = intent?.getIntExtra(EXTRA_PROGRESS_CURRENT, 0) ?: 0
        val max = intent?.getIntExtra(EXTRA_PROGRESS_MAX, 0) ?: 0
        val indeterminate = intent?.getBooleanExtra(EXTRA_INDETERMINATE, false) ?: false

        val notification = buildNotification(
            title = title,
            subtitle = subtitle,
            progressCurrent = current,
            progressMax = max,
            indeterminate = indeterminate
        )

        runCatching {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        }

        return START_NOT_STICKY
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sessione Fujifilm X-T5",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Stato connessione e trasferimento foto da fotocamera Fujifilm"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(
        title: String,
        subtitle: String,
        progressCurrent: Int,
        progressMax: Int,
        indeterminate: Boolean
    ): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (indeterminate || progressMax > 0) {
                    setProgress(progressMax, progressCurrent, indeterminate)
                }
            }
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "fujimanager_session"
        private const val NOTIFICATION_ID = 1001

        private const val ACTION_UPDATE = "com.fujimanager.session.ACTION_UPDATE"
        private const val ACTION_STOP = "com.fujimanager.session.ACTION_STOP"

        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_SUBTITLE = "extra_subtitle"
        private const val EXTRA_PROGRESS_CURRENT = "extra_progress_current"
        private const val EXTRA_PROGRESS_MAX = "extra_progress_max"
        private const val EXTRA_INDETERMINATE = "extra_indeterminate"

        fun startOrUpdate(
            context: Context,
            title: String,
            subtitle: String,
            progressCurrent: Int = 0,
            progressMax: Int = 0,
            indeterminate: Boolean = false
        ) {
            val intent = Intent(context, CameraSessionService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SUBTITLE, subtitle)
                putExtra(EXTRA_PROGRESS_CURRENT, progressCurrent)
                putExtra(EXTRA_PROGRESS_MAX, progressMax)
                putExtra(EXTRA_INDETERMINATE, indeterminate)
            }
            runCatching {
                context.startForegroundService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CameraSessionService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.stopService(intent)
            }
        }
    }
}
