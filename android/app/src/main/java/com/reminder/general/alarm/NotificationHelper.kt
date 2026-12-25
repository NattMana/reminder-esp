package com.reminder.general.alarm

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.reminder.general.data.local.ReminderOccurrenceEntity
import com.reminder.general.domain.AppLanguage
import com.reminder.general.domain.ReminderDomainModel
import com.reminder.general.domain.UserAlertAction
import com.reminder.general.ui.AlertActivity

class NotificationHelper(private val context: Context) {

    init {
        ensureChannels()
    }

    private fun ensureChannels() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val channel = NotificationChannel(
            CHANNEL_REMINDERS_HIGH,
            "General Reminders",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Scheduled reminder alerts with lock-screen & quick action support"
            enableVibration(true)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            setSound(soundUri, audioAttrs)
        }
        nm.createNotificationChannel(channel)
    }

    fun showReminderNotification(
        reminder: ReminderDomainModel,
        occurrence: ReminderOccurrenceEntity,
        language: AppLanguage
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val timeShort = occurrence.scheduledTimeIso.take(5)
        val latePrefix = if (occurrence.isLate) {
            if (language == AppLanguage.TH) "[ย้อนหลัง] " else "[Late] "
        } else {
            ""
        }

        val fieldSummary = reminder.customFields
            .filter { it.value.isNotBlank() }
            .joinToString(" · ") { "${it.label}: ${it.value}" }

        val bodyText = buildString {
            append(timeShort)
            if (reminder.description.isNotBlank()) {
                append(" — ")
                append(reminder.description)
            }
            if (fieldSummary.isNotBlank()) {
                append("\n")
                append(fieldSummary)
            }
        }

        val openAlertSheetIntent = Intent(context, AlertActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_FOCUS_OCCURRENCE_ID, occurrence.id)
        }
        val contentPi = PendingIntent.getActivity(
            context,
            occurrence.id.hashCode(),
            openAlertSheetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val lblSnooze = if (language == AppLanguage.TH) "เลื่อน +10น." else "Snooze +10m"
        val lblComplete = if (language == AppLanguage.TH) "เสร็จสิ้น" else "Completed"
        val lblDismiss = if (language == AppLanguage.TH) "ปิด" else "Dismiss"
        val lblDismissToday = if (language == AppLanguage.TH) "ปิดวันนี้" else "Dismiss Today"

        val builder = NotificationCompat.Builder(context, CHANNEL_REMINDERS_HIGH)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("$latePrefix${reminder.title}")
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(false)
            .setOngoing(true)
            .setGroup(GROUP_REMINDERS)
            .setContentIntent(contentPi)
            .setFullScreenIntent(contentPi, true)

        // Approved Decision #6: Banner displays max 3 OS actions; AlertActivity exposes all 4.
        // Furthermore, `Completed` is ONLY shown when `reminder.completionTracking == true`.
        if (reminder.completionTracking) {
            builder.addAction(
                0,
                lblComplete,
                buildActionPendingIntent(occurrence, UserAlertAction.COMPLETE, 1)
            )
            builder.addAction(
                0,
                lblSnooze,
                buildActionPendingIntent(occurrence, UserAlertAction.SNOOZE, 2)
            )
            builder.addAction(
                0,
                lblDismiss,
                buildActionPendingIntent(occurrence, UserAlertAction.DISMISS, 3)
            )
        } else {
            builder.addAction(
                0,
                lblSnooze,
                buildActionPendingIntent(occurrence, UserAlertAction.SNOOZE, 2)
            )
            builder.addAction(
                0,
                lblDismiss,
                buildActionPendingIntent(occurrence, UserAlertAction.DISMISS, 3)
            )
            builder.addAction(
                0,
                lblDismissToday,
                buildActionPendingIntent(occurrence, UserAlertAction.DISMISS_FOR_TODAY, 4)
            )
        }

        NotificationManagerCompat.from(context).notify(notificationId(occurrence.id), builder.build())
    }

    fun cancelOccurrenceNotification(occurrenceId: String) {
        NotificationManagerCompat.from(context).cancel(notificationId(occurrenceId))
    }

    private fun buildActionPendingIntent(
        occurrence: ReminderOccurrenceEntity,
        action: UserAlertAction,
        salt: Int
    ): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            this.action = NotificationActionReceiver.ACTION_HANDLE_NOTIFICATION_BUTTON
            putExtra(AlarmScheduler.EXTRA_OCCURRENCE_ID, occurrence.id)
            putExtra(AlarmScheduler.EXTRA_REMINDER_ID, occurrence.reminderId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_DATE, occurrence.scheduledDateIso)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME, occurrence.scheduledTimeIso)
            putExtra(NotificationActionReceiver.EXTRA_USER_ACTION, action.name)
        }
        val reqCode = ((occurrence.id.hashCode() * 31) + salt) and 0x7FFFFFFF
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun notificationId(occurrenceId: String): Int =
        (occurrenceId.hashCode() and 0x7FFFFFFF).coerceAtLeast(100)

    companion object {
        const val CHANNEL_REMINDERS_HIGH = "grs_reminders_high"
        const val GROUP_REMINDERS = "com.reminder.general.ACTIVE_ALERTS"
        const val EXTRA_FOCUS_OCCURRENCE_ID = "extra_focus_occurrence_id"
    }
}
