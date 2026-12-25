package com.reminder.general.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.reminder.general.ReminderApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AlarmScheduler.ACTION_FIRE_REMINDER) return

        val occurrenceId = intent.getStringExtra(AlarmScheduler.EXTRA_OCCURRENCE_ID) ?: return
        val reminderId = intent.getStringExtra(AlarmScheduler.EXTRA_REMINDER_ID) ?: return
        val scheduledDate = intent.getStringExtra(AlarmScheduler.EXTRA_SCHEDULED_DATE) ?: return
        val scheduledTime = intent.getStringExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME) ?: return
        val isRepeat = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_REPEAT, false)

        val pendingResult = goAsync()
        val app = context.applicationContext as ReminderApp
        CoroutineScope(Dispatchers.IO).launch {
            try {
                app.container.reminderRepository.onAlarmFired(
                    occurrenceId = occurrenceId,
                    reminderId = reminderId,
                    scheduledDateIso = scheduledDate,
                    scheduledTimeIso = scheduledTime,
                    isRepeatFollowUp = isRepeat
                )
                app.container.syncManager.triggerImmediateSyncAsync()
            } finally {
                pendingResult.finish()
            }
        }
    }
}
