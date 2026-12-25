package com.reminder.general.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.reminder.general.ReminderApp
import com.reminder.general.domain.UserAlertAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_HANDLE_NOTIFICATION_BUTTON) return

        val occurrenceId = intent.getStringExtra(AlarmScheduler.EXTRA_OCCURRENCE_ID) ?: return
        val reminderId = intent.getStringExtra(AlarmScheduler.EXTRA_REMINDER_ID) ?: return
        val scheduledDate = intent.getStringExtra(AlarmScheduler.EXTRA_SCHEDULED_DATE) ?: return
        val scheduledTime = intent.getStringExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME) ?: return
        val actionRaw = intent.getStringExtra(EXTRA_USER_ACTION) ?: return
        val userAction = runCatching { UserAlertAction.valueOf(actionRaw) }.getOrNull() ?: return

        val pendingResult = goAsync()
        val app = context.applicationContext as ReminderApp
        CoroutineScope(Dispatchers.IO).launch {
            try {
                app.container.reminderRepository.applyUserAction(
                    occurrenceId = occurrenceId,
                    reminderId = reminderId,
                    scheduledDateIso = scheduledDate,
                    scheduledTimeIso = scheduledTime,
                    action = userAction
                )
                app.container.syncManager.triggerImmediateSyncAsync()
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_HANDLE_NOTIFICATION_BUTTON = "com.reminder.general.ACTION_NOTIFICATION_BUTTON"
        const val EXTRA_USER_ACTION = "extra_user_action"
    }
}
