package com.reminder.general.data.repository

import com.reminder.general.alarm.AlarmScheduler
import com.reminder.general.alarm.NotificationHelper
import com.reminder.general.data.local.CustomTemplateEntity
import com.reminder.general.data.local.NotificationHistoryEntity
import com.reminder.general.data.local.OutboxActionEntity
import com.reminder.general.data.local.ReminderCustomFieldEntity
import com.reminder.general.data.local.ReminderDao
import com.reminder.general.data.local.ReminderEntity
import com.reminder.general.data.local.ReminderOccurrenceEntity
import com.reminder.general.data.local.ReminderScheduleEntity
import com.reminder.general.data.prefs.AppPreferences
import com.reminder.general.domain.AppLanguage
import com.reminder.general.domain.DateTimeFormats
import com.reminder.general.domain.GraceEvaluationResult
import com.reminder.general.domain.OccurrenceState
import com.reminder.general.domain.ReminderDomainModel
import com.reminder.general.domain.ReminderStatus
import com.reminder.general.domain.ScheduleCalculator
import com.reminder.general.domain.TemplateFieldSpec
import com.reminder.general.domain.UserAlertAction
import com.reminder.general.domain.UuidV5
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

class ReminderRepository(
    private val dao: ReminderDao,
    private val prefs: AppPreferences,
    private val alarmScheduler: AlarmScheduler,
    private val notificationHelper: NotificationHelper
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun observeReminders(): Flow<List<ReminderDomainModel>> =
        dao.observeActiveReminders().map { list -> list.map { it.toDomainModel() } }

    fun observeTodayOccurrences(): Flow<List<ReminderOccurrenceEntity>> {
        val todayIso = LocalDate.now(DateTimeFormats.DEFAULT_ZONE).format(DateTimeFormats.ISO_DATE)
        return dao.observeOccurrencesForDate(todayIso)
    }

    fun observeActiveAlerts(): Flow<List<ReminderOccurrenceEntity>> =
        dao.observeActiveAlertOccurrences()

    fun observeHistory(): Flow<List<NotificationHistoryEntity>> =
        dao.observeHistory()

    fun observeCustomTemplates(): Flow<List<CustomTemplateEntity>> =
        dao.observeCustomTemplates()

    fun observeOutboxCount(): Flow<Int> =
        dao.observeOutboxCount()

    suspend fun getReminder(id: String): ReminderDomainModel? =
        dao.getReminderWithDetails(id)?.takeIf { it.reminder.deletedAtEpochMs == null }?.toDomainModel()

    suspend fun saveReminder(model: ReminderDomainModel) {
        val now = System.currentTimeMillis()
        val reminderEntity = ReminderEntity(
            id = model.id,
            templateType = model.templateType.name,
            customTemplateId = model.customTemplateId,
            title = model.title.trim(),
            description = model.description.trim(),
            status = model.status.name,
            completionTracking = model.completionTracking,
            repeatNotifEnabled = model.repeatNotifEnabled,
            repeatIntervalMin = model.repeatIntervalMin.coerceIn(1, 120),
            repeatMaxCount = model.repeatMaxCount.coerceIn(1, 20),
            clientUpdatedAtEpochMs = now,
            deletedAtEpochMs = null,
            dirtySync = true
        )

        val scheduleEntity = ReminderScheduleEntity(
            reminderId = model.id,
            frequency = model.schedule.frequency.name,
            timesCsv = model.schedule.times
                .map { it.withNano(0).format(DateTimeFormats.ISO_TIME_24H) }
                .distinct()
                .sorted()
                .joinToString(","),
            daysOfWeekCsv = model.schedule.daysOfWeek.sorted().joinToString(","),
            intervalDays = model.schedule.intervalDays.coerceAtLeast(1),
            intervalMinutes = model.schedule.intervalMinutes.coerceIn(1, 720),
            startDateIso = model.schedule.startDate.format(DateTimeFormats.ISO_DATE),
            endDateIso = model.schedule.endDate?.format(DateTimeFormats.ISO_DATE),
            timezone = model.schedule.timezone
        )

        val fieldEntities = model.customFields.mapIndexed { idx, f ->
            ReminderCustomFieldEntity(
                reminderId = model.id,
                fieldKey = f.key,
                fieldLabel = f.label,
                fieldType = f.type.name,
                fieldValue = f.value,
                sortOrder = idx
            )
        }

        dao.saveReminderGraph(reminderEntity, scheduleEntity, fieldEntities)
        rescheduleSingleReminder(model.id)
    }

    suspend fun toggleReminderEnabled(reminderId: String, enabled: Boolean) {
        val existing = dao.getReminderWithDetails(reminderId) ?: return
        val now = System.currentTimeMillis()
        dao.upsertReminder(
            existing.reminder.copy(
                status = if (enabled) ReminderStatus.ENABLED.name else ReminderStatus.DISABLED.name,
                clientUpdatedAtEpochMs = now,
                dirtySync = true
            )
        )
        if (enabled) {
            rescheduleSingleReminder(reminderId)
        } else {
            alarmScheduler.cancelAlarmsForReminder(reminderId)
        }
    }

    suspend fun duplicateReminder(reminderId: String): String? {
        val existing = getReminder(reminderId) ?: return null
        val newId = UUID.randomUUID().toString()
        val copySuffix = if (prefs.language.value == AppLanguage.TH) " (สำเนา)" else " (Copy)"
        val copyTitle = (existing.title + copySuffix).take(120)
        saveReminder(
            existing.copy(
                id = newId,
                title = copyTitle,
                clientUpdatedAtEpochMs = System.currentTimeMillis()
            )
        )
        return newId
    }

    suspend fun deleteReminder(reminderId: String) {
        val existing = dao.getReminderWithDetails(reminderId) ?: return
        val now = System.currentTimeMillis()
        dao.upsertReminder(
            existing.reminder.copy(
                status = ReminderStatus.DISABLED.name,
                deletedAtEpochMs = now,
                clientUpdatedAtEpochMs = now,
                dirtySync = true
            )
        )
        alarmScheduler.cancelAlarmsForReminder(reminderId)
    }

    suspend fun saveCustomTemplate(
        id: String = UUID.randomUUID().toString(),
        name: String,
        fields: List<TemplateFieldSpec>
    ) {
        val now = System.currentTimeMillis()
        dao.upsertCustomTemplate(
            CustomTemplateEntity(
                id = id,
                name = name.trim().take(80),
                iconKey = "custom",
                fieldSchemaJson = json.encodeToString(fields),
                clientUpdatedAtEpochMs = now,
                deletedAtEpochMs = null,
                dirtySync = true
            )
        )
    }

    suspend fun deleteCustomTemplate(templateId: String) {
        val existing = dao.getCustomTemplateById(templateId) ?: return
        val now = System.currentTimeMillis()
        dao.upsertCustomTemplate(
            existing.copy(
                deletedAtEpochMs = now,
                clientUpdatedAtEpochMs = now,
                dirtySync = true
            )
        )
    }

    fun parseTemplateFields(entity: CustomTemplateEntity): List<TemplateFieldSpec> =
        runCatching { json.decodeFromString<List<TemplateFieldSpec>>(entity.fieldSchemaJson) }
            .getOrDefault(emptyList())

    /**
     * Invoked when an AlarmManager trigger fires for [occurrenceId].
     */
    suspend fun onAlarmFired(
        occurrenceId: String,
        reminderId: String,
        scheduledDateIso: String,
        scheduledTimeIso: String,
        isRepeatFollowUp: Boolean
    ) {
        val details = dao.getReminderWithDetails(reminderId) ?: return
        if (details.reminder.deletedAtEpochMs != null) return
        val model = details.toDomainModel()
        if (model.status != ReminderStatus.ENABLED) return

        val date = LocalDate.parse(scheduledDateIso, DateTimeFormats.ISO_DATE)
        val time = LocalTime.parse(scheduledTimeIso, DateTimeFormats.ISO_TIME_24H)
        val zone = ScheduleCalculator.zoneOf(model.schedule.timezone)
        val schedMs = ScheduleCalculator.scheduledEpochMillis(date, time, zone)
        val now = System.currentTimeMillis()

        val existing = dao.getOccurrenceById(occurrenceId)
        val curState = existing?.let { runCatching { OccurrenceState.valueOf(it.state) }.getOrNull() }
        if (curState?.isTerminal == true) {
            // Already handled on ESP32 or another Android device! Cancel local banner & schedule next.
            notificationHelper.cancelOccurrenceNotification(occurrenceId)
            rescheduleSingleReminder(reminderId)
            return
        }

        val overdueMs = (now - (existing?.effectiveTriggerAtEpochMs ?: schedMs)).coerceAtLeast(0L)
        val graceMs = Duration.ofMinutes(prefs.graceMinutes.toLong()).toMillis()

        if (!isRepeatFollowUp && overdueMs > graceMs) {
            // Exceeded 1-hour Grace Period -> mark MISSED silently without ringing
            recordOccurrenceAndHistory(
                occurrenceId = occurrenceId,
                model = model,
                dateIso = scheduledDateIso,
                timeIso = scheduledTimeIso,
                schedMs = schedMs,
                effMs = existing?.effectiveTriggerAtEpochMs ?: schedMs,
                targetState = OccurrenceState.MISSED,
                snoozeCount = existing?.snoozeCount ?: 0,
                repeatFiredCount = existing?.repeatFiredCount ?: 0,
                actedAtMs = now,
                isLate = false,
                enqueueAction = "MISSED"
            )
            rescheduleSingleReminder(reminderId)
            return
        }

        val isLate = !isRepeatFollowUp && overdueMs >= 60_000L
        val nextRepeatCount = if (isRepeatFollowUp) (existing?.repeatFiredCount ?: 0) + 1 else (existing?.repeatFiredCount ?: 0)

        val updatedEntity = ReminderOccurrenceEntity(
            id = occurrenceId,
            reminderId = reminderId,
            scheduledDateIso = scheduledDateIso,
            scheduledTimeIso = scheduledTimeIso,
            scheduledAtEpochMs = schedMs,
            effectiveTriggerAtEpochMs = existing?.effectiveTriggerAtEpochMs ?: schedMs,
            state = OccurrenceState.TRIGGERED.name,
            snoozeCount = existing?.snoozeCount ?: 0,
            repeatFiredCount = nextRepeatCount,
            actedAtEpochMs = now,
            isLate = isLate || (existing?.isLate == true),
            syncSeq = existing?.syncSeq ?: 0L
        )
        dao.upsertOccurrence(updatedEntity)

        upsertHistorySnapshot(
            occurrenceId = occurrenceId,
            reminderId = reminderId,
            reminderTitle = model.title,
            dateIso = scheduledDateIso,
            timeIso = scheduledTimeIso,
            finalStatus = OccurrenceState.TRIGGERED.name,
            actedAtMs = now
        )

        if (!isRepeatFollowUp) {
            dao.enqueueOutboxAction(
                OutboxActionEntity(
                    idempotencyKey = UUID.randomUUID().toString(),
                    occurrenceId = occurrenceId,
                    reminderId = reminderId,
                    scheduledDateIso = scheduledDateIso,
                    scheduledTimeIso = scheduledTimeIso,
                    action = "TRIGGERED",
                    actedAtEpochMs = now
                )
            )
        }

        notificationHelper.showReminderNotification(
            reminder = model,
            occurrence = updatedEntity,
            language = prefs.language.value
        )

        rescheduleSingleReminder(reminderId)
    }

    /**
     * Applies user action (`Snooze +10m`, `Completed`, `Dismiss`, `Dismiss for Today`) offline-first
     * and queues an idempotent outbox action for Supabase + ESP32 convergence.
     */
    suspend fun applyUserAction(
        occurrenceId: String,
        reminderId: String,
        scheduledDateIso: String,
        scheduledTimeIso: String,
        action: UserAlertAction,
        snoozeMinutes: Int = 10
    ) {
        val details = dao.getReminderWithDetails(reminderId)
        val model = details?.toDomainModel()
        val titleSnapshot = model?.title ?: details?.reminder?.title ?: "Reminder"

        val date = LocalDate.parse(scheduledDateIso, DateTimeFormats.ISO_DATE)
        val time = LocalTime.parse(scheduledTimeIso, DateTimeFormats.ISO_TIME_24H)
        val zone = ScheduleCalculator.zoneOf(model?.schedule?.timezone ?: "Asia/Bangkok")
        val schedMs = ScheduleCalculator.scheduledEpochMillis(date, time, zone)
        val now = System.currentTimeMillis()

        val existing = dao.getOccurrenceById(occurrenceId)
        val currentState = existing?.let { runCatching { OccurrenceState.valueOf(it.state) }.getOrNull() }

        val desiredState = when (action) {
            UserAlertAction.SNOOZE -> OccurrenceState.SNOOZED
            UserAlertAction.COMPLETE ->
                if (model?.completionTracking != false) OccurrenceState.COMPLETED else OccurrenceState.DISMISSED
            UserAlertAction.DISMISS -> OccurrenceState.DISMISSED
            UserAlertAction.DISMISS_FOR_TODAY -> OccurrenceState.DISMISSED_TODAY
        }

        val resolvedState = OccurrenceState.resolveTransition(currentState, desiredState)
        val effMs = if (resolvedState == OccurrenceState.SNOOZED && currentState?.isTerminal != true) {
            now + Duration.ofMinutes(snoozeMinutes.toLong()).toMillis()
        } else {
            existing?.effectiveTriggerAtEpochMs ?: schedMs
        }

        val actionWireName = when (action) {
            UserAlertAction.SNOOZE -> "SNOOZE"
            UserAlertAction.COMPLETE -> "COMPLETE"
            UserAlertAction.DISMISS -> "DISMISS"
            UserAlertAction.DISMISS_FOR_TODAY -> "DISMISS_FOR_TODAY"
        }

        val newEntity = ReminderOccurrenceEntity(
            id = occurrenceId,
            reminderId = reminderId,
            scheduledDateIso = scheduledDateIso,
            scheduledTimeIso = scheduledTimeIso,
            scheduledAtEpochMs = schedMs,
            effectiveTriggerAtEpochMs = effMs,
            state = resolvedState.name,
            snoozeCount = if (resolvedState == OccurrenceState.SNOOZED && currentState?.isTerminal != true) {
                (existing?.snoozeCount ?: 0) + 1
            } else {
                existing?.snoozeCount ?: 0
            },
            repeatFiredCount = if (resolvedState == OccurrenceState.SNOOZED) 0 else (existing?.repeatFiredCount ?: 0),
            actedAtEpochMs = now,
            isLate = existing?.isLate ?: false,
            syncSeq = existing?.syncSeq ?: 0L
        )
        dao.upsertOccurrence(newEntity)

        upsertHistorySnapshot(
            occurrenceId = occurrenceId,
            reminderId = reminderId,
            reminderTitle = titleSnapshot,
            dateIso = scheduledDateIso,
            timeIso = scheduledTimeIso,
            finalStatus = resolvedState.name,
            actedAtMs = now
        )

        dao.enqueueOutboxAction(
            OutboxActionEntity(
                idempotencyKey = UUID.randomUUID().toString(),
                occurrenceId = occurrenceId,
                reminderId = reminderId,
                scheduledDateIso = scheduledDateIso,
                scheduledTimeIso = scheduledTimeIso,
                action = actionWireName,
                snoozeMinutes = snoozeMinutes,
                actedAtEpochMs = now
            )
        )

        // Expand DISMISS_FOR_TODAY locally across remaining times on scheduledDate
        if (resolvedState == OccurrenceState.DISMISSED_TODAY && model != null) {
            val remaining = ScheduleCalculator.remainingTimesForToday(model, date, time)
            for (sibTime in remaining) {
                val sibTimeIso = sibTime.format(DateTimeFormats.ISO_TIME_24H)
                val sibOccId = UuidV5.occurrenceId(reminderId, date, sibTime)
                val sibSchedMs = ScheduleCalculator.scheduledEpochMillis(date, sibTime, zone)
                val sibExisting = dao.getOccurrenceById(sibOccId)
                val sibCurState = sibExisting?.let { runCatching { OccurrenceState.valueOf(it.state) }.getOrNull() }
                val sibNext = OccurrenceState.resolveTransition(sibCurState, OccurrenceState.DISMISSED_TODAY)

                dao.upsertOccurrence(
                    ReminderOccurrenceEntity(
                        id = sibOccId,
                        reminderId = reminderId,
                        scheduledDateIso = scheduledDateIso,
                        scheduledTimeIso = sibTimeIso,
                        scheduledAtEpochMs = sibSchedMs,
                        effectiveTriggerAtEpochMs = sibSchedMs,
                        state = sibNext.name,
                        snoozeCount = sibExisting?.snoozeCount ?: 0,
                        repeatFiredCount = 0,
                        actedAtEpochMs = now,
                        syncSeq = sibExisting?.syncSeq ?: 0L
                    )
                )
                upsertHistorySnapshot(
                    occurrenceId = sibOccId,
                    reminderId = reminderId,
                    reminderTitle = titleSnapshot,
                    dateIso = scheduledDateIso,
                    timeIso = sibTimeIso,
                    finalStatus = sibNext.name,
                    actedAtMs = now
                )
                notificationHelper.cancelOccurrenceNotification(sibOccId)
            }
        }

        notificationHelper.cancelOccurrenceNotification(occurrenceId)
        rescheduleSingleReminder(reminderId)
    }

    /**
     * Runs on startup, boot, timezone/clock change, and post-sync:
     * 1. Purges >60-day history & tombstones.
     * 2. Evaluates overdue occurrences against the 60-minute Grace Period.
     * 3. Schedules exact AlarmManager triggers for every active reminder.
     */
    suspend fun evaluateGracePeriodAndRescheduleAll() {
        val now = System.currentTimeMillis()
        val today = LocalDate.now(DateTimeFormats.DEFAULT_ZONE)
        val cutoffDateIso = today.minusDays(60).format(DateTimeFormats.ISO_DATE)
        val cutoffEpochMs = now - Duration.ofDays(60).toMillis()
        dao.purgeExpired60Days(cutoffDateIso, cutoffEpochMs)

        val lookbackIso = today.minusDays(3).format(DateTimeFormats.ISO_DATE)
        val occMap = dao.getOccurrencesFromDate(lookbackIso)
            .associate { it.id to it.toSnapshot() }
            .toMutableMap()

        val activeReminders = dao.getAllActiveReminders().map { it.toDomainModel() }
        for (reminder in activeReminders) {
            if (reminder.status != ReminderStatus.ENABLED) {
                alarmScheduler.cancelAlarmsForReminder(reminder.id)
                continue
            }

            val overdueResults = ScheduleCalculator.evaluateOverdueOccurrences(
                reminder = reminder,
                knownOccurrencesById = occMap,
                nowEpochMs = now,
                graceMinutes = prefs.graceMinutes.toLong()
            )

            for (res in overdueResults) {
                when (res) {
                    is GraceEvaluationResult.FireRetroactive -> {
                        val c = res.candidate
                        val dateIso = c.scheduledDate.format(DateTimeFormats.ISO_DATE)
                        val timeIso = c.scheduledTime.format(DateTimeFormats.ISO_TIME_24H)
                        val entity = recordOccurrenceAndHistory(
                            occurrenceId = c.occurrenceId,
                            model = reminder,
                            dateIso = dateIso,
                            timeIso = timeIso,
                            schedMs = c.scheduledAtEpochMs,
                            effMs = c.scheduledAtEpochMs,
                            targetState = OccurrenceState.TRIGGERED,
                            snoozeCount = 0,
                            repeatFiredCount = 0,
                            actedAtMs = now,
                            isLate = true,
                            enqueueAction = "TRIGGERED"
                        )
                        occMap[c.occurrenceId] = entity.toSnapshot()
                        notificationHelper.showReminderNotification(
                            reminder = reminder,
                            occurrence = entity,
                            language = prefs.language.value
                        )
                    }
                    is GraceEvaluationResult.MarkMissedSilently -> {
                        val dateIso = res.scheduledDate.format(DateTimeFormats.ISO_DATE)
                        val timeIso = res.scheduledTime.format(DateTimeFormats.ISO_TIME_24H)
                        val entity = recordOccurrenceAndHistory(
                            occurrenceId = res.occurrenceId,
                            model = reminder,
                            dateIso = dateIso,
                            timeIso = timeIso,
                            schedMs = res.scheduledAtEpochMs,
                            effMs = res.scheduledAtEpochMs,
                            targetState = OccurrenceState.MISSED,
                            snoozeCount = 0,
                            repeatFiredCount = 0,
                            actedAtMs = now,
                            isLate = false,
                            enqueueAction = "MISSED"
                        )
                        occMap[res.occurrenceId] = entity.toSnapshot()
                    }
                }
            }

            val next = ScheduleCalculator.computeNextTrigger(
                reminder = reminder,
                knownOccurrencesById = occMap,
                nowEpochMs = now
            )
            if (next != null) {
                alarmScheduler.scheduleExactTrigger(next)
            } else {
                alarmScheduler.cancelAlarmsForReminder(reminder.id)
            }
        }
    }

    suspend fun rescheduleSingleReminder(reminderId: String) {
        val model = getReminder(reminderId)
        if (model == null || model.status != ReminderStatus.ENABLED) {
            alarmScheduler.cancelAlarmsForReminder(reminderId)
            return
        }
        val today = LocalDate.now(DateTimeFormats.DEFAULT_ZONE)
        val occMap = dao.getOccurrencesFromDate(today.minusDays(2).format(DateTimeFormats.ISO_DATE))
            .filter { it.reminderId == reminderId }
            .associate { it.id to it.toSnapshot() }

        val next = ScheduleCalculator.computeNextTrigger(
            reminder = model,
            knownOccurrencesById = occMap,
            nowEpochMs = System.currentTimeMillis()
        )
        if (next != null) {
            alarmScheduler.scheduleExactTrigger(next)
        } else {
            alarmScheduler.cancelAlarmsForReminder(reminderId)
        }
    }

    private suspend fun recordOccurrenceAndHistory(
        occurrenceId: String,
        model: ReminderDomainModel,
        dateIso: String,
        timeIso: String,
        schedMs: Long,
        effMs: Long,
        targetState: OccurrenceState,
        snoozeCount: Int,
        repeatFiredCount: Int,
        actedAtMs: Long,
        isLate: Boolean,
        enqueueAction: String?
    ): ReminderOccurrenceEntity {
        val entity = ReminderOccurrenceEntity(
            id = occurrenceId,
            reminderId = model.id,
            scheduledDateIso = dateIso,
            scheduledTimeIso = timeIso,
            scheduledAtEpochMs = schedMs,
            effectiveTriggerAtEpochMs = effMs,
            state = targetState.name,
            snoozeCount = snoozeCount,
            repeatFiredCount = repeatFiredCount,
            actedAtEpochMs = actedAtMs,
            isLate = isLate
        )
        dao.upsertOccurrence(entity)
        upsertHistorySnapshot(
            occurrenceId = occurrenceId,
            reminderId = model.id,
            reminderTitle = model.title,
            dateIso = dateIso,
            timeIso = timeIso,
            finalStatus = targetState.name,
            actedAtMs = actedAtMs
        )
        if (enqueueAction != null) {
            dao.enqueueOutboxAction(
                OutboxActionEntity(
                    idempotencyKey = UUID.randomUUID().toString(),
                    occurrenceId = occurrenceId,
                    reminderId = model.id,
                    scheduledDateIso = dateIso,
                    scheduledTimeIso = timeIso,
                    action = enqueueAction,
                    actedAtEpochMs = actedAtMs
                )
            )
        }
        return entity
    }

    private suspend fun upsertHistorySnapshot(
        occurrenceId: String,
        reminderId: String,
        reminderTitle: String,
        dateIso: String,
        timeIso: String,
        finalStatus: String,
        actedAtMs: Long
    ) {
        val existing = dao.getHistoryByOccurrenceId(occurrenceId)
        dao.upsertHistory(
            NotificationHistoryEntity(
                id = existing?.id ?: UUID.randomUUID().toString(),
                occurrenceId = occurrenceId,
                reminderId = reminderId,
                reminderTitle = reminderTitle,
                notificationDateIso = dateIso,
                notificationTimeIso = timeIso,
                finalStatus = finalStatus,
                actedAtEpochMs = actedAtMs,
                syncSeq = existing?.syncSeq ?: 0L
            )
        )
        dao.trimHistoryToLatest30()
    }
}
