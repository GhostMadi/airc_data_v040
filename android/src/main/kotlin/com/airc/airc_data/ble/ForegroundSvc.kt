package com.airc.airc_data.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder

class ForegroundSvc : Service() {
  override fun onBind(intent: Intent?) = null

  override fun onCreate() {
    super.onCreate()
    val ch = "airc_channel"
    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      nm.createNotificationChannel(NotificationChannel(ch, "Airc Messages", NotificationManager.IMPORTANCE_LOW))
    }
    val n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Notification.Builder(this, ch).setContentTitle("Airc running").setContentText("Bluetooth nearby").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).build()
    } else Notification()
    startForeground(1, n)
  }
}
