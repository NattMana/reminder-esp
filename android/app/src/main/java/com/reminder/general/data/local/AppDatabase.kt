package com.reminder.general.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ReminderEntity::class,
        ReminderScheduleEntity::class,
        ReminderCustomFieldEntity::class,
        CustomTemplateEntity::class,
        ReminderOccurrenceEntity::class,
        NotificationHistoryEntity::class,
        OutboxActionEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun reminderDao(): ReminderDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE reminder_schedules ADD COLUMN intervalMinutes INTEGER NOT NULL DEFAULT 30"
                )
                // Trim local history to latest 30 items immediately on upgrade
                db.execSQL(
                    """
                    DELETE FROM notification_history
                    WHERE id NOT IN (
                        SELECT id FROM notification_history
                        ORDER BY notificationDateIso DESC, notificationTimeIso DESC, actedAtEpochMs DESC
                        LIMIT 30
                    )
                    """.trimIndent()
                )
            }
        }

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "general_reminder_v1.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
