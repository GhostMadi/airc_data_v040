package com.airc.airc_data.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.airc.airc_data.ble.ForegroundSvc

class BootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
      context.startForegroundService(Intent(context, ForegroundSvc::class.java))
    }
  }
}
