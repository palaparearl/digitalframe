package com.example.pcloudframe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder

class ScreenOffService : Service() {
    companion object {
        const val ACTION_START_SLIDESHOW =
            "com.example.pcloudframe.action.START_SLIDESHOW"
        private const val SERVICE_CHANNEL_ID = "pcloud_frame_service"
        private const val SCREEN_OFF_CHANNEL_ID = "pcloud_frame_screen_off"
        private const val SERVICE_NOTIFICATION_ID = 1001
        private const val SCREEN_OFF_NOTIFICATION_ID = 1002
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                launchSlideshow()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                screenOffReceiver,
                filter,
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(screenOffReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            SERVICE_NOTIFICATION_ID,
            buildServiceNotification()
        )
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterReceiver(screenOffReceiver)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(
                SERVICE_CHANNEL_ID,
                "Digital frame background service",
                NotificationManager.IMPORTANCE_LOW
            )
        )
        notificationManager.createNotificationChannel(
            NotificationChannel(
                SCREEN_OFF_CHANNEL_ID,
                "Digital frame screen wake",
                NotificationManager.IMPORTANCE_HIGH
            )
        )
    }

    private fun buildServiceNotification(): Notification {
        return Notification.Builder(this, SERVICE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("pCloud Photo Frame")
            .setContentText("Waiting for the screen to turn off")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun launchSlideshow() {
        val activityIntent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_START_SLIDESHOW
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            activityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, SCREEN_OFF_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("pCloud Photo Frame")
            .setContentText("Starting slideshow")
            .setPriority(Notification.PRIORITY_HIGH)
            .setCategory(Notification.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setFullScreenIntent(pendingIntent, true)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(SCREEN_OFF_NOTIFICATION_ID, notification)
    }
}
