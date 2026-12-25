package com.reminder.general.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ReminderDao {

    // ---- Reminders, Schedules & Custom Fields ----
    @Transaction
    @Query("SELECT * FROM reminders WHERE deletedAtEpochMs IS NULL ORDER BY clientUpdatedAtEpochMs DESC")
    fun observeActiveReminders(): Flow<List<ReminderWithDetails>>

    @Transaction
    @Query("SELECT * FROM reminders WHERE deletedAtEpochMs IS NULL")
    suspend fun getAllActiveReminders(): List<ReminderWithDetails>

    @Transaction
    @Query("SELECT * FROM reminders WHERE id = :reminderId LIMIT 1")
    suspend fun getReminderWithDetails(reminderId: String): ReminderWithDetails?

    @Transaction
    @Query("SELECT * FROM reminders WHERE dirtySync = 1")
    suspend fun getDirtyReminders(): List<ReminderWithDetails>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReminder(entity: ReminderEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSchedule(entity: ReminderScheduleEntity)

    @Query("DELETE FROM reminder_custom_fields WHERE reminderId = :reminderId")
    suspend fun deleteCustomFieldsForReminder(reminderId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCustomFields(fields: List<ReminderCustomFieldEntity>)

    @Transaction
    suspend fun saveReminderGraph(
        reminder: ReminderEntity,
        schedule: ReminderScheduleEntity,
        fields: List<ReminderCustomFieldEntity>
    ) {
        upsertReminder(reminder)
        upsertSchedule(schedule)
        deleteCustomFieldsForReminder(reminder.id)
        if (fields.isNotEmpty()) {
            insertCustomFields(fields)
        }
    }

    @Query("UPDATE reminders SET dirtySync = 0, syncSeq = :syncSeq WHERE id = :id AND clientUpdatedAtEpochMs <= :pushedClientTs")
    suspend fun markReminderSynced(id: String, syncSeq: Long, pushedClientTs: Long)

    // ---- Custom Templates ----
    @Query("SELECT * FROM custom_templates WHERE deletedAtEpochMs IS NULL ORDER BY name ASC")
    fun observeCustomTemplates(): Flow<List<CustomTemplateEntity>>

    @Query("SELECT * FROM custom_templates WHERE dirtySync = 1")
    suspend fun getDirtyCustomTemplates(): List<CustomTemplateEntity>

    @Query("SELECT * FROM custom_templates WHERE id = :id LIMIT 1")
    suspend fun getCustomTemplateById(id: String): CustomTemplateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCustomTemplate(entity: CustomTemplateEntity)

    @Query("UPDATE custom_templates SET dirtySync = 0, syncSeq = :syncSeq WHERE id = :id AND clientUpdatedAtEpochMs <= :pushedClientTs")
    suspend fun markCustomTemplateSynced(id: String, syncSeq: Long, pushedClientTs: Long)

    // ---- Occurrences ----
    @Query("SELECT * FROM reminder_occurrences WHERE scheduledDateIso = :dateIso ORDER BY scheduledTimeIso ASC")
    fun observeOccurrencesForDate(dateIso: String): Flow<List<ReminderOccurrenceEntity>>

    @Query("SELECT * FROM reminder_occurrences WHERE state = 'TRIGGERED' ORDER BY effectiveTriggerAtEpochMs ASC")
    fun observeActiveAlertOccurrences(): Flow<List<ReminderOccurrenceEntity>>

    @Query("SELECT * FROM reminder_occurrences WHERE state = 'TRIGGERED' ORDER BY effectiveTriggerAtEpochMs ASC")
    suspend fun getActiveAlertOccurrences(): List<ReminderOccurrenceEntity>

    @Query("SELECT * FROM reminder_occurrences WHERE scheduledDateIso >= :fromDateIso")
    suspend fun getOccurrencesFromDate(fromDateIso: String): List<ReminderOccurrenceEntity>

    @Query("SELECT * FROM reminder_occurrences WHERE id = :id LIMIT 1")
    suspend fun getOccurrenceById(id: String): ReminderOccurrenceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOccurrence(entity: ReminderOccurrenceEntity)

    // ---- Notification History (Latest 30 items cap) ----
    @Query("SELECT * FROM notification_history ORDER BY notificationDateIso DESC, notificationTimeIso DESC, actedAtEpochMs DESC LIMIT 30")
    fun observeHistory(): Flow<List<NotificationHistoryEntity>>

    @Query("SELECT * FROM notification_history WHERE occurrenceId = :occurrenceId LIMIT 1")
    suspend fun getHistoryByOccurrenceId(occurrenceId: String): NotificationHistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHistory(entity: NotificationHistoryEntity)

    @Query(
        """
        DELETE FROM notification_history
        WHERE id NOT IN (
            SELECT id FROM notification_history
            ORDER BY notificationDateIso DESC, notificationTimeIso DESC, actedAtEpochMs DESC
            LIMIT 30
        )
        """
    )
    suspend fun trimHistoryToLatest30()

    // ---- Durable Sync Outbox ----
    @Query("SELECT * FROM outbox_actions ORDER BY createdAtEpochMs ASC")
    suspend fun getPendingOutboxActions(): List<OutboxActionEntity>

    @Query("SELECT COUNT(*) FROM outbox_actions")
    fun observeOutboxCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueueOutboxAction(entity: OutboxActionEntity)

    @Query("DELETE FROM outbox_actions WHERE idempotencyKey IN (:keys)")
    suspend fun deleteOutboxActions(keys: List<String>)

    // ---- 60-Day Retention Cleanup & Sign-Out Reset ----
    @Query("DELETE FROM notification_history WHERE notificationDateIso < :cutoffDateIso")
    suspend fun purgeOldHistory(cutoffDateIso: String)

    @Query("DELETE FROM reminder_occurrences WHERE scheduledDateIso < :cutoffDateIso")
    suspend fun purgeOldOccurrences(cutoffDateIso: String)

    @Query("DELETE FROM reminders WHERE deletedAtEpochMs IS NOT NULL AND deletedAtEpochMs < :cutoffEpochMs")
    suspend fun purgeOldDeletedReminders(cutoffEpochMs: Long)

    @Query("DELETE FROM custom_templates WHERE deletedAtEpochMs IS NOT NULL AND deletedAtEpochMs < :cutoffEpochMs")
    suspend fun purgeOldDeletedTemplates(cutoffEpochMs: Long)

    @Transaction
    suspend fun purgeExpired60Days(cutoffDateIso: String, cutoffEpochMs: Long) {
        trimHistoryToLatest30()
        purgeOldOccurrences(cutoffDateIso)
        purgeOldDeletedReminders(cutoffEpochMs)
        purgeOldDeletedTemplates(cutoffEpochMs)
    }

    @Transaction
    suspend fun clearAllUserData() {
        deleteAllOutbox()
        deleteAllHistory()
        deleteAllOccurrences()
        deleteAllReminders()
        deleteAllTemplates()
    }

    @Query("DELETE FROM outbox_actions")
    suspend fun deleteAllOutbox()

    @Query("DELETE FROM notification_history")
    suspend fun deleteAllHistory()

    @Query("DELETE FROM reminder_occurrences")
    suspend fun deleteAllOccurrences()

    @Query("DELETE FROM reminders")
    suspend fun deleteAllReminders()

    @Query("DELETE FROM custom_templates")
    suspend fun deleteAllTemplates()
}
