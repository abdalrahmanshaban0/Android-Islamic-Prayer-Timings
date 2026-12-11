package com.example.islamicprayertimings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Alarms and foreground services don't survive a reboot or an app update; this brings them back. */
class BootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val action = intent.action
    if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
      // Only start if the user has already set the app up (there is data to show).
      if (PrayerRepository.get(context).schedule() != null) {
        NextPrayService.start(context)
      }
    }
  }
}
