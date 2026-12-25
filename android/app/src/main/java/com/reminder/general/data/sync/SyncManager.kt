package com.reminder.general.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.reminder.general.alarm.NotificationHelper
import com.reminder.general.data.local.CustomTemplateEntity
import com.reminder.general.data.local.NotificationHistoryEntity
import com.reminder.general.data.local.ReminderCustomFieldEntity
import com.reminder.general.data.local.ReminderDao
import com.reminder.general.data.local.ReminderEntity
import com.reminder.general.data.local.ReminderOccurrenceEntity
import com.reminder.general.data.local.ReminderScheduleEntity
import com.reminder.general.data.prefs.AppPreferences
import com.reminder.general.data.remote.SupabaseApiClient
import com.reminder.general.data.repository.ReminderRepository
import com.reminder.general.domain.AppLanguage
import com.reminder.general.domain.OccurrenceState
import com.reminder.general.domain.SyncUiStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.OffsetDateTime

/**
 * Coordinates offline-first Outbox Push + Incremental Cursor Pull without ever corrupting local Room data.
 */
class SyncManager(
    private val context: Context,
    private val dao: ReminderDao,
    private val prefs: AppPreferences,
    private val api: SupabaseApiClient,
    private val repository: ReminderRepository,
    private val notificationHelper: NotificationHelper
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    fun triggerImmediateSyncAsync() {
        scope.launch {
            syncNow()
        }
    }

    suspend fun syncNow(): Boolean = syncMutex.withLock {
        val session = prefs.authSession.value
        if (!session.isSignedIn) {
            prefs.setSyncStatus(SyncUiStatus.OFFLINE)
            return false
        }
        if (!isNetworkConnected()) {
            prefs.setSyncStatus(SyncUiStatus.OFFLINE)
            return false
        }

        prefs.setSyncStatus(SyncUiStatus.SYNCING)
        return try {
            var deviceId = session.registeredDeviceId
            if (deviceId.isNullOrBlank()) {
                deviceId = api.registerAndroidDevice()
                prefs.saveSession(session.copy(registeredDeviceId = deviceId))
            }

            // 1. Push local dirty profile, custom templates, reminders, and queued occurrence actions
            pushLocalChanges(deviceId)

            // 2. Pull incremental deltas (or full auto-restore on new device login when lastPulledSeq == 0)
            pullRemoteDeltas(deviceId)

            // 3. Reconcile exact alarms & grace period
            repository.evaluateGracePeriodAndRescheduleAll()

            prefs.setSyncStatus(SyncUiStatus.SYNCED, null)
            true
        } catch (e: Exception) {
            // Sync failures must NEVER corrupt local Room data; simply report FAILED or OFFLINE
            val status = if (!isNetworkConnected()) SyncUiStatus.OFFLINE else SyncUiStatus.FAILED
            prefs.setSyncStatus(status, e.message?.take(160))
            false
        }
    }

    private suspend fun pushLocalChanges(deviceId: String) {
        val profileDirty = prefs.isProfileDirty
        val dirtyTemplates = dao.getDirtyCustomTemplates()
        val dirtyReminders = dao.getDirtyReminders()
        val pendingOutbox = dao.getPendingOutboxActions()

        if (!profileDirty && dirtyTemplates.isEmpty() && dirtyReminders.isEmpty() && pendingOutbox.isEmpty()) {
            return
        }

        val profilePatch = if (profileDirty) {
            buildJsonObject {
                put("language", prefs.language.value.code)
                put("grace_minutes", prefs.graceMinutes)
                put("client_updated_at", Instant.ofEpochMilli(prefs.profileUpdatedAtMs).toString())
            }
        } else {
            null
        }

        val templatesPayload = buildJsonArray {
            dirtyTemplates.forEach { ct ->
                add(buildJsonObject {
                    put("id", ct.id)
                    put("name", ct.name)
                    put("icon_key", ct.iconKey)
                    put("field_schema", api.json.parseToJsonElement(ct.fieldSchemaJson))
                    put("client_updated_at", Instant.ofEpochMilli(ct.clientUpdatedAtEpochMs).toString())
                    if (ct.deletedAtEpochMs != null) {
                        put("deleted_at", Instant.ofEpochMilli(ct.deletedAtEpochMs).toString())
                    } else {
                        put("deleted_at", JsonNull)
                    }
                })
            }
        }

        val remindersPayload = buildJsonArray {
            dirtyReminders.forEach { details ->
                val r = details.reminder
                val s = details.schedule
                add(buildJsonObject {
                    put("id", r.id)
                    put("template_type", r.templateType)
                    if (!r.customTemplateId.isNullOrBlank()) put("custom_template_id", r.customTemplateId)
                    put("title", r.title)
                    put("description", r.description)
                    put("status", r.status)
                    put("completion_tracking", r.completionTracking)
                    put("repeat_notif_enabled", r.repeatNotifEnabled)
                    put("repeat_interval_min", r.repeatIntervalMin)
                    put("repeat_max_count", r.repeatMaxCount)
                    put("client_updated_at", Instant.ofEpochMilli(r.clientUpdatedAtEpochMs).toString())
                    if (r.deletedAtEpochMs != null) {
                        put("deleted_at", Instant.ofEpochMilli(r.deletedAtEpochMs).toString())
                    } else {
                        put("deleted_at", JsonNull)
                    }

                    if (s != null) {
                        put("schedule", buildJsonObject {
                            put("frequency", s.frequency)
                            put("times", JsonArray(
                                s.timesCsv.split(",").filter { it.isNotBlank() }.map { JsonPrimitive(it.trim()) }
                            ))
                            put("days_of_week", JsonArray(
                                s.daysOfWeekCsv.split(",").mapNotNull { it.trim().toIntOrNull() }.map { JsonPrimitive(it) }
                            ))
                            put("interval_days", s.intervalDays)
                            put("interval_minutes", s.intervalMinutes)
                            put("start_date", s.startDateIso)
                            if (!s.endDateIso.isNullOrBlank()) put("end_date", s.endDateIso) else put("end_date", JsonNull)
                            put("timezone", s.timezone)
                        })
                    }

                    put("custom_fields", buildJsonArray {
                        details.customFields.sortedBy { it.sortOrder }.forEach { cf ->
                            add(buildJsonObject {
                                put("field_key", cf.fieldKey)
                                put("field_label", cf.fieldLabel)
                                put("field_type", cf.fieldType)
                                put("field_value", cf.fieldValue)
                                put("sort_order", cf.sortOrder)
                            })
                        }
                    })
                })
            }
        }

        val actionsPayload = buildJsonArray {
            pendingOutbox.forEach { act ->
                add(buildJsonObject {
                    put("idempotency_key", act.idempotencyKey)
                    put("occurrence_id", act.occurrenceId)
                    put("reminder_id", act.reminderId)
                    put("scheduled_date", act.scheduledDateIso)
                    put("scheduled_time", act.scheduledTimeIso)
                    put("action", act.action)
                    put("snooze_minutes", act.snoozeMinutes)
                    put("acted_at", Instant.ofEpochMilli(act.actedAtEpochMs).toString())
                })
            }
        }

        val res = api.syncPush(
            deviceId = deviceId,
            profilePatch = profilePatch,
            customTemplates = templatesPayload,
            reminders = remindersPayload,
            occurrenceActions = actionsPayload
        )

        if (profileDirty) {
            prefs.isProfileDirty = false
        }

        val tplTimestampById = dirtyTemplates.associate { it.id to it.clientUpdatedAtEpochMs }
        res["template_results"]?.jsonArray?.forEach { elem ->
            val obj = elem.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val seq = obj["sync_seq"]?.jsonPrimitive?.longOrNull ?: 0L
            dao.markCustomTemplateSynced(id, seq, tplTimestampById[id] ?: Long.MAX_VALUE)
        }

        val remTimestampById = dirtyReminders.associate { it.reminder.id to it.reminder.clientUpdatedAtEpochMs }
        res["reminders_results"]?.jsonArray?.forEach { elem ->
            val obj = elem.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val seq = obj["sync_seq"]?.jsonPrimitive?.longOrNull ?: 0L
            dao.markReminderSynced(id, seq, remTimestampById[id] ?: Long.MAX_VALUE)
        }

        if (pendingOutbox.isNotEmpty()) {
            dao.deleteOutboxActions(pendingOutbox.map { it.idempotencyKey })
        }
    }

    private suspend fun pullRemoteDeltas(deviceId: String) {
        var cursor = prefs.lastPulledSeq
        var loops = 0
        do {
            val response = api.syncPull(sinceSeq = cursor, deviceId = deviceId, limit = 100)
            val nextSeq = response["next_since_seq"]?.jsonPrimitive?.longOrNull ?: cursor
            val hasMore = response["has_more"]?.jsonPrimitive?.booleanOrNull ?: false
            val changes = response["changes"]?.jsonObject ?: break

            // 1. Profile
            val prof = changes["profile"]?.takeIf { it !is JsonNull }?.jsonObject
            if (prof != null && !prefs.isProfileDirty) {
                val langCode = prof["language"]?.jsonPrimitive?.contentOrNull
                if (!langCode.isNullOrBlank()) {
                    prefs.setLanguage(AppLanguage.fromCode(langCode), markDirty = false)
                }
                prof["grace_minutes"]?.jsonPrimitive?.intOrNull?.let { prefs.graceMinutes = it }
            }

            // 2. Custom Templates
            changes["custom_templates"]?.jsonArray?.forEach { elem ->
                val obj = elem.jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val remoteUpdatedMs = parseIsoTimestampMs(obj["client_updated_at"]?.jsonPrimitive?.contentOrNull)
                val local = dao.getCustomTemplateById(id)
                if (local != null && local.dirtySync && local.clientUpdatedAtEpochMs > remoteUpdatedMs) {
                    return@forEach
                }
                val deletedMs = obj["deleted_at"]?.jsonPrimitive?.contentOrNull?.let { parseIsoTimestampMs(it) }
                dao.upsertCustomTemplate(
                    CustomTemplateEntity(
                        id = id,
                        name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "Custom",
                        iconKey = obj["icon_key"]?.jsonPrimitive?.contentOrNull ?: "custom",
                        fieldSchemaJson = obj["field_schema"]?.toString() ?: "[]",
                        clientUpdatedAtEpochMs = remoteUpdatedMs,
                        deletedAtEpochMs = deletedMs,
                        dirtySync = false,
                        syncSeq = obj["sync_seq"]?.jsonPrimitive?.longOrNull ?: 0L
                    )
                )
            }

            // 3. Reminders + Schedules + Custom Fields
            changes["reminders"]?.jsonArray?.forEach { elem ->
                val obj = elem.jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val remoteUpdatedMs = parseIsoTimestampMs(obj["client_updated_at"]?.jsonPrimitive?.contentOrNull)
                val local = dao.getReminderWithDetails(id)
                if (local != null && local.reminder.dirtySync && local.reminder.clientUpdatedAtEpochMs > remoteUpdatedMs) {
                    return@forEach
                }
                val deletedMs = obj["deleted_at"]?.jsonPrimitive?.contentOrNull?.let { parseIsoTimestampMs(it) }
                val remEntity = ReminderEntity(
                    id = id,
                    templateType = obj["template_type"]?.jsonPrimitive?.contentOrNull ?: "STANDARD",
                    customTemplateId = obj["custom_template_id"]?.jsonPrimitive?.contentOrNull,
                    title = obj["title"]?.jsonPrimitive?.contentOrNull ?: "Reminder",
                    description = obj["description"]?.jsonPrimitive?.contentOrNull ?: "",
                    status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "ENABLED",
                    completionTracking = obj["completion_tracking"]?.jsonPrimitive?.booleanOrNull ?: true,
                    repeatNotifEnabled = obj["repeat_notif_enabled"]?.jsonPrimitive?.booleanOrNull ?: false,
                    repeatIntervalMin = obj["repeat_interval_min"]?.jsonPrimitive?.intOrNull ?: 5,
                    repeatMaxCount = obj["repeat_max_count"]?.jsonPrimitive?.intOrNull ?: 3,
                    clientUpdatedAtEpochMs = remoteUpdatedMs,
                    deletedAtEpochMs = deletedMs,
                    dirtySync = false,
                    syncSeq = obj["sync_seq"]?.jsonPrimitive?.longOrNull ?: 0L
                )

                val schedObj = obj["schedule"]?.takeIf { it !is JsonNull }?.jsonObject
                val schedEntity = ReminderScheduleEntity(
                    reminderId = id,
                    frequency = schedObj?.get("frequency")?.jsonPrimitive?.contentOrNull ?: "DAILY",
                    timesCsv = schedObj?.get("times")?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?.joinToString(",")
                        .orEmpty()
                        .ifEmpty { "08:00:00" },
                    daysOfWeekCsv = schedObj?.get("days_of_week")?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.intOrNull }
                        ?.joinToString(",")
                        .orEmpty(),
                    intervalDays = schedObj?.get("interval_days")?.jsonPrimitive?.intOrNull ?: 1,
                    intervalMinutes = schedObj?.get("interval_minutes")?.jsonPrimitive?.intOrNull ?: 30,
                    startDateIso = schedObj?.get("start_date")?.jsonPrimitive?.contentOrNull ?: "2026-01-01",
                    endDateIso = schedObj?.get("end_date")?.jsonPrimitive?.contentOrNull,
                    timezone = schedObj?.get("timezone")?.jsonPrimitive?.contentOrNull ?: "Asia/Bangkok"
                )

                val fieldEntities = obj["custom_fields"]?.jsonArray?.mapIndexedNotNull { idx, fElem ->
                    val fo = fElem.jsonObject
                    val key = fo["field_key"]?.jsonPrimitive?.contentOrNull ?: return@mapIndexedNotNull null
                    ReminderCustomFieldEntity(
                        reminderId = id,
                        fieldKey = key,
                        fieldLabel = fo["field_label"]?.jsonPrimitive?.contentOrNull ?: key,
                        fieldType = fo["field_type"]?.jsonPrimitive?.contentOrNull ?: "TEXT",
                        fieldValue = fo["field_value"]?.jsonPrimitive?.contentOrNull ?: "",
                        sortOrder = fo["sort_order"]?.jsonPrimitive?.intOrNull ?: idx
                    )
                }.orEmpty()

                dao.saveReminderGraph(remEntity, schedEntity, fieldEntities)
            }

            // 4. Occurrences (Monotonic State Lattice Merge — Terminal States Never Revert!)
            changes["occurrences"]?.jsonArray?.forEach { elem ->
                val obj = elem.jsonObject
                val occId = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val remId = obj["reminder_id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val remoteStateRaw = obj["state"]?.jsonPrimitive?.contentOrNull ?: "PENDING"
                val remoteState = runCatching { OccurrenceState.valueOf(remoteStateRaw) }
                    .getOrDefault(OccurrenceState.PENDING)

                val localOcc = dao.getOccurrenceById(occId)
                val localState = localOcc?.let { runCatching { OccurrenceState.valueOf(it.state) }.getOrNull() }
                val mergedState = OccurrenceState.resolveTransition(localState, remoteState)

                val schedMs = parseIsoTimestampMs(obj["scheduled_at"]?.jsonPrimitive?.contentOrNull)
                val effMs = parseIsoTimestampMs(obj["effective_trigger_at"]?.jsonPrimitive?.contentOrNull)
                    .takeIf { it > 0L } ?: schedMs

                dao.upsertOccurrence(
                    ReminderOccurrenceEntity(
                        id = occId,
                        reminderId = remId,
                        scheduledDateIso = obj["scheduled_date"]?.jsonPrimitive?.contentOrNull ?: "2026-01-01",
                        scheduledTimeIso = obj["scheduled_time"]?.jsonPrimitive?.contentOrNull ?: "08:00:00",
                        scheduledAtEpochMs = schedMs,
                        effectiveTriggerAtEpochMs = if (mergedState == OccurrenceState.SNOOZED) effMs else (localOcc?.effectiveTriggerAtEpochMs ?: effMs),
                        state = mergedState.name,
                        snoozeCount = maxOf(
                            localOcc?.snoozeCount ?: 0,
                            obj["snooze_count"]?.jsonPrimitive?.intOrNull ?: 0
                        ),
                        repeatFiredCount = localOcc?.repeatFiredCount ?: 0,
                        actedAtEpochMs = obj["acted_at"]?.jsonPrimitive?.contentOrNull?.let { parseIsoTimestampMs(it) }
                            ?: localOcc?.actedAtEpochMs,
                        isLate = localOcc?.isLate ?: false,
                        syncSeq = obj["sync_seq"]?.jsonPrimitive?.longOrNull ?: 0L
                    )
                )

                // If ESP32 or another Android phone completed/dismissed/snoozed this alert, silence local banner!
                if (mergedState.isTerminal || mergedState == OccurrenceState.SNOOZED) {
                    notificationHelper.cancelOccurrenceNotification(occId)
                }
            }

            // 5. Notification History
            changes["history"]?.jsonArray?.forEach { elem ->
                val obj = elem.jsonObject
                val histId = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val occId = obj["occurrence_id"]?.jsonPrimitive?.contentOrNull
                val existingByOcc = occId?.let { dao.getHistoryByOccurrenceId(it) }
                val localRank = existingByOcc?.let {
                    runCatching { OccurrenceState.valueOf(it.finalStatus).rank }.getOrDefault(-1)
                } ?: -1
                val remoteStatus = obj["final_status"]?.jsonPrimitive?.contentOrNull ?: "TRIGGERED"
                val remoteRank = runCatching { OccurrenceState.valueOf(remoteStatus).rank }.getOrDefault(0)
                val winningStatus = if (localRank >= 10 && localRank > remoteRank) {
                    existingByOcc!!.finalStatus
                } else {
                    remoteStatus
                }

                dao.upsertHistory(
                    NotificationHistoryEntity(
                        id = existingByOcc?.id ?: histId,
                        occurrenceId = occId,
                        reminderId = obj["reminder_id"]?.jsonPrimitive?.contentOrNull,
                        reminderTitle = obj["reminder_title"]?.jsonPrimitive?.contentOrNull ?: "Reminder",
                        notificationDateIso = obj["notification_date"]?.jsonPrimitive?.contentOrNull ?: "2026-01-01",
                        notificationTimeIso = obj["notification_time"]?.jsonPrimitive?.contentOrNull ?: "08:00:00",
                        finalStatus = winningStatus,
                        actedAtEpochMs = parseIsoTimestampMs(obj["acted_at"]?.jsonPrimitive?.contentOrNull),
                        syncSeq = obj["sync_seq"]?.jsonPrimitive?.longOrNull ?: 0L
                    )
                )
            }

            cursor = maxOf(cursor, nextSeq)
            prefs.lastPulledSeq = cursor
            dao.trimHistoryToLatest30()
            loops++
        } while (hasMore && loops < 50)
    }

    private fun parseIsoTimestampMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return System.currentTimeMillis()
        return runCatching { Instant.parse(raw).toEpochMilli() }
            .recoverCatching { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }
            .getOrDefault(System.currentTimeMillis())
    }

    private fun isNetworkConnected(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
