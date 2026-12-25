package com.reminder.general.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.reminder.general.domain.DateTimeFormats
import com.reminder.general.domain.ScheduledTriggerCandidate

class AlarmScheduler(private val context: Context) {

    private val alarmManager: AlarmManager? =
        context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    fun scheduleExactTrigger(candidate: ScheduledTriggerCandidate) {
        val am = alarmManager ?: return
        val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
            action = ACTION_FIRE_REMINDER
            putExtra(EXTRA_OCCURRENCE_ID, candidate.occurrenceId)
            putExtra(EXTRA_REMINDER_ID, candidate.reminder.id)
            putExtra(EXTRA_SCHEDULED_DATE, candidate.scheduledDate.format(DateTimeFormats.ISO_DATE))
            putExtra(EXTRA_SCHEDULED_TIME, candidate.scheduledTime.format(DateTimeFormats.ISO_TIME_24H))
            putExtra(EXTRA_IS_REPEAT, candidate.isRepeatFollowUp)
        }

        val pi = PendingIntent.getBroadcast(
            context,
            requestCodeForReminder(candidate.reminder.id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }

        if (canExact) {
            am.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                candidate.triggerAtEpochMs,
                pi
            )
        } else {
            am.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                candidate.triggerAtEpochMs,
                pi
            )
        }
    }

    fun cancelAlarmsForReminder(reminderId: String) {
        val am = alarmManager ?: return
        val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
            action = ACTION_FIRE_REMINDER
        }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCodeForReminder(reminderId),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            am.cancel(pi)
            pi.cancel()
        }
    }

    private fun requestCodeForReminder(reminderId: String): Int =
        (reminderId.hashCode() and 0x7FFFFFFF).coerceAtLeast(1)

    companion object {
        const val ACTION_FIRE_REMINDER = "com.reminder.general.ACTION_FIRE_REMINDER"
        const val EXTRA_OCCURRENCE_ID = "extra_occurrence_id"
        const val EXTRA_REMINDER_ID = "extra_reminder_id"
        const val EXTRA_SCHEDULED_DATE = "extra_scheduled_date"
        const val EXTRA_SCHEDULED_TIME = "extra_scheduled_time"
        const val EXTRA_IS_REPEAT = "extra_is_repeat"
    }
}
