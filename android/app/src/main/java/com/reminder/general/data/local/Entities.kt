package com.reminder.general.data.local

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import com.reminder.general.domain.CustomFieldType
import com.reminder.general.domain.CustomFieldValue
import com.reminder.general.domain.DateTimeFormats
import com.reminder.general.domain.FrequencyType
import com.reminder.general.domain.OccurrenceSnapshot
import com.reminder.general.domain.OccurrenceState
import com.reminder.general.domain.ReminderDomainModel
import com.reminder.general.domain.ReminderScheduleModel
import com.reminder.general.domain.ReminderStatus
import com.reminder.general.domain.TemplateType
import java.time.LocalDate
import java.time.LocalTime

@Entity(
    tableName = "reminders",
    indices = [Index("status"), Index("dirtySync"), Index("deletedAtEpochMs")]
)
data class ReminderEntity(
    @PrimaryKey val id: String,
    val templateType: String,
    val customTemplateId: String? = null,
    val title: String,
    val description: String = "",
    val status: String = "ENABLED",
    val completionTracking: Boolean = true,
    val repeatNotifEnabled: Boolean = false,
    val repeatIntervalMin: Int = 5,
    val repeatMaxCount: Int = 3,
    val clientUpdatedAtEpochMs: Long,
    val deletedAtEpochMs: Long? = null,
    val dirtySync: Boolean = true,
    val syncSeq: Long = 0L
)

@Entity(
    tableName = "reminder_schedules",
    foreignKeys = [
        ForeignKey(
            entity = ReminderEntity::class,
            parentColumns = ["id"],
            childColumns = ["reminderId"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class ReminderScheduleEntity(
    @PrimaryKey val reminderId: String,
    val frequency: String,
    val timesCsv: String,       // e.g., "08:00:00,13:00:00,20:00:00" (or "08:00:00,22:00:00" for INTERVAL_MINUTES window)
    val daysOfWeekCsv: String,  // e.g., "1,3,5"
    val intervalDays: Int = 1,
    val intervalMinutes: Int = 30,
    val startDateIso: String,   // YYYY-MM-DD
    val endDateIso: String? = null,
    val timezone: String = "Asia/Bangkok"
)

@Entity(
    tableName = "reminder_custom_fields",
    primaryKeys = ["reminderId", "fieldKey"],
    foreignKeys = [
        ForeignKey(
            entity = ReminderEntity::class,
            parentColumns = ["id"],
            childColumns = ["reminderId"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class ReminderCustomFieldEntity(
    val reminderId: String,
    val fieldKey: String,
    val fieldLabel: String,
    val fieldType: String = "TEXT",
    val fieldValue: String,
    val sortOrder: Int = 0
)

@Entity(
    tableName = "custom_templates",
    indices = [Index("dirtySync"), Index("deletedAtEpochMs")]
)
data class CustomTemplateEntity(
    @PrimaryKey val id: String,
    val name: String,
    val iconKey: String = "custom",
    val fieldSchemaJson: String = "[]",
    val clientUpdatedAtEpochMs: Long,
    val deletedAtEpochMs: Long? = null,
    val dirtySync: Boolean = true,
    val syncSeq: Long = 0L
)

@Entity(
    tableName = "reminder_occurrences",
    indices = [
        Index(value = ["reminderId", "scheduledDateIso", "scheduledTimeIso"], unique = true),
        Index("scheduledDateIso"),
        Index("state")
    ]
)
data class ReminderOccurrenceEntity(
    @PrimaryKey val id: String, // Deterministic UUIDv5
    val reminderId: String,
    val scheduledDateIso: String,
    val scheduledTimeIso: String,
    val scheduledAtEpochMs: Long,
    val effectiveTriggerAtEpochMs: Long,
    val state: String,
    val snoozeCount: Int = 0,
    val repeatFiredCount: Int = 0,
    val actedAtEpochMs: Long? = null,
    val isLate: Boolean = false,
    val syncSeq: Long = 0L
) {
    fun toSnapshot(): OccurrenceSnapshot = OccurrenceSnapshot(
        id = id,
        reminderId = reminderId,
        scheduledDate = LocalDate.parse(scheduledDateIso, DateTimeFormats.ISO_DATE),
        scheduledTime = LocalTime.parse(scheduledTimeIso, DateTimeFormats.ISO_TIME_24H),
        scheduledAtEpochMs = scheduledAtEpochMs,
        effectiveTriggerAtEpochMs = effectiveTriggerAtEpochMs,
        state = runCatching { OccurrenceState.valueOf(state) }.getOrDefault(OccurrenceState.PENDING),
        snoozeCount = snoozeCount,
        repeatFiredCount = repeatFiredCount
    )
}

@Entity(
    tableName = "notification_history",
    indices = [
        Index(value = ["occurrenceId"], unique = true),
        Index("notificationDateIso")
    ]
)
data class NotificationHistoryEntity(
    @PrimaryKey val id: String,
    val occurrenceId: String?,
    val reminderId: String?,
    val reminderTitle: String,
    val notificationDateIso: String,
    val notificationTimeIso: String,
    val finalStatus: String,
    val actedAtEpochMs: Long,
    val syncSeq: Long = 0L
)

@Entity(
    tableName = "outbox_actions",
    indices = [Index("createdAtEpochMs")]
)
data class OutboxActionEntity(
    @PrimaryKey val idempotencyKey: String,
    val occurrenceId: String,
    val reminderId: String,
    val scheduledDateIso: String,
    val scheduledTimeIso: String,
    val action: String,
    val snoozeMinutes: Int = 10,
    val actedAtEpochMs: Long,
    val createdAtEpochMs: Long = System.currentTimeMillis()
)

data class ReminderWithDetails(
    @Embedded val reminder: ReminderEntity,
    @Relation(parentColumn = "id", entityColumn = "reminderId")
    val schedule: ReminderScheduleEntity?,
    @Relation(parentColumn = "id", entityColumn = "reminderId")
    val customFields: List<ReminderCustomFieldEntity>
) {
    fun toDomainModel(): ReminderDomainModel {
        val sched = schedule
        val parsedTimes = sched?.timesCsv
            ?.split(",")
            ?.mapNotNull { DateTimeFormats.parseTime24(it) }
            ?.ifEmpty { listOf(LocalTime.of(8, 0)) }
            ?: listOf(LocalTime.of(8, 0))

        val parsedDays = sched?.daysOfWeekCsv
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.toSet()
            ?: emptySet()

        return ReminderDomainModel(
            id = reminder.id,
            templateType = runCatching { TemplateType.valueOf(reminder.templateType) }.getOrDefault(TemplateType.STANDARD),
            customTemplateId = reminder.customTemplateId,
            title = reminder.title,
            description = reminder.description,
            status = runCatching { ReminderStatus.valueOf(reminder.status) }.getOrDefault(ReminderStatus.ENABLED),
            completionTracking = reminder.completionTracking,
            repeatNotifEnabled = reminder.repeatNotifEnabled,
            repeatIntervalMin = reminder.repeatIntervalMin,
            repeatMaxCount = reminder.repeatMaxCount,
            schedule = ReminderScheduleModel(
                frequency = runCatching { FrequencyType.valueOf(sched?.frequency ?: "DAILY") }.getOrDefault(FrequencyType.DAILY),
                times = parsedTimes.sorted(),
                daysOfWeek = parsedDays,
                intervalDays = sched?.intervalDays ?: 1,
                intervalMinutes = sched?.intervalMinutes ?: 30,
                startDate = sched?.startDateIso?.let { DateTimeFormats.parseDisplayOrIsoDate(it) }
                    ?: LocalDate.now(DateTimeFormats.DEFAULT_ZONE),
                endDate = sched?.endDateIso?.takeIf { it.isNotBlank() }?.let { DateTimeFormats.parseDisplayOrIsoDate(it) },
                timezone = sched?.timezone ?: "Asia/Bangkok"
            ),
            customFields = customFields
                .sortedBy { it.sortOrder }
                .map {
                    CustomFieldValue(
                        key = it.fieldKey,
                        label = it.fieldLabel,
                        type = runCatching { CustomFieldType.valueOf(it.fieldType) }.getOrDefault(CustomFieldType.TEXT),
                        value = it.fieldValue,
                        sortOrder = it.sortOrder
                    )
                },
            clientUpdatedAtEpochMs = reminder.clientUpdatedAtEpochMs
        )
    }
}
