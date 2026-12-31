package com.websafe.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class CameraStatusService : Service() {
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel("websafe_recording", "Запись WEBsafe", NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification: Notification = NotificationCompat.Builder(this, "websafe_recording")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("WEBsafe — запись активна")
            .setContentText("Камера работает. Откройте приложение для управления.")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
        startForeground(41, notification)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
