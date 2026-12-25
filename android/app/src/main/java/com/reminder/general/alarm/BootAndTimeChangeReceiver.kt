package com.reminder.general.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.reminder.general.ReminderApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootAndTimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        if (
            act != Intent.ACTION_BOOT_COMPLETED &&
            act != "android.intent.action.QUICKBOOT_POWERON" &&
            act != Intent.ACTION_MY_PACKAGE_REPLACED &&
            act != Intent.ACTION_TIME_CHANGED &&
            act != Intent.ACTION_TIMEZONE_CHANGED
        ) {
            return
        }

        val pendingResult = goAsync()
        val app = context.applicationContext as ReminderApp
        CoroutineScope(Dispatchers.IO).launch {
            try {
                app.container.reminderRepository.evaluateGracePeriodAndRescheduleAll()
                app.container.syncManager.triggerImmediateSyncAsync()
            } finally {
                pendingResult.finish()
            }
        }
    }
}
