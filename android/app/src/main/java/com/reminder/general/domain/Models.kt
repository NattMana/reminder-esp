package com.reminder.general.domain

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class AppLanguage(val code: String) {
    TH("th"),
    EN("en");

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: TH
    }
}

enum class SyncUiStatus {
    SYNCING,
    SYNCED,
    OFFLINE,
    FAILED
}

enum class TemplateType(val labelEn: String, val labelTh: String) {
    STANDARD("General", "ทั่วไป"),
    MEDICATION("Medication", "ทานยา"),
    EXERCISE("Exercise", "ออกกำลังกาย"),
    WATER("Water", "ดื่มน้ำ"),
    MEETING("Meeting", "ประชุม / นัดหมาย"),
    READING("Reading", "อ่านหนังสือ"),
    CUSTOM("Custom", "กำหนดเอง");

    fun label(lang: AppLanguage): String = if (lang == AppLanguage.TH) labelTh else labelEn
}

enum class FrequencyType(val labelEn: String, val labelTh: String) {
    ONCE("Once", "ครั้งเดียว"),
    DAILY("Daily", "ทุกวัน"),
    INTERVAL_MINUTES("Every N Minutes", "ทุกๆ N นาที"),
    WEEKLY("Specific Days", "เลือกวันในสัปดาห์"),
    INTERVAL_DAYS("Every N Days", "ทุกๆ N วัน");

    fun label(lang: AppLanguage): String = if (lang == AppLanguage.TH) labelTh else labelEn
}

enum class ReminderStatus {
    ENABLED,
    DISABLED
}

enum class CustomFieldType {
    TEXT,
    NUMBER,
    UNIT,
    LIST
}

/**
 * Monotonic state lattice matching PostgreSQL `public.occurrence_state_rank()`.
 * Terminal states (rank >= 10) NEVER revert to non-terminal states during offline/online sync.
 */
enum class OccurrenceState(val rank: Int, val isTerminal: Boolean) {
    PENDING(0, false),
    TRIGGERED(1, false),
    SNOOZED(2, false),
    MISSED(2, false),
    DISMISSED(10, true),
    DISMISSED_TODAY(11, true),
    COMPLETED(12, true);

    fun label(lang: AppLanguage): String = when (this) {
        PENDING -> if (lang == AppLanguage.TH) "รอแจ้งเตือน" else "Pending"
        TRIGGERED -> if (lang == AppLanguage.TH) "กำลังแจ้งเตือน" else "Alerting"
        SNOOZED -> if (lang == AppLanguage.TH) "เลื่อนเวลา" else "Snoozed"
        MISSED -> if (lang == AppLanguage.TH) "ไม่ได้รับการตอบสนอง" else "Missed"
        DISMISSED -> if (lang == AppLanguage.TH) "ปิดแจ้งเตือน" else "Dismissed"
        DISMISSED_TODAY -> if (lang == AppLanguage.TH) "ปิดของวันนี้" else "Dismissed Today"
        COMPLETED -> if (lang == AppLanguage.TH) "เสร็จสิ้น" else "Completed"
    }

    companion object {
        /**
         * Resolves incoming vs current state without ever reverting a terminal state.
         */
        fun resolveTransition(current: OccurrenceState?, incoming: OccurrenceState): OccurrenceState {
            if (current == null) return incoming
            if (current.isTerminal) {
                // Terminal state only upgrades to a strictly higher-precedence terminal state (e.g. DISMISSED -> COMPLETED)
                return if (incoming.isTerminal && incoming.rank > current.rank) incoming else current
            }
            // Do not overwrite active SNOOZED with stale MISSED evaluation
            if (current == SNOOZED && incoming == MISSED) return current
            return incoming
        }
    }
}

enum class UserAlertAction {
    SNOOZE,
    COMPLETE,
    DISMISS,
    DISMISS_FOR_TODAY
}

@Serializable
data class TemplateFieldSpec(
    val key: String,
    val labelEn: String,
    val labelTh: String,
    val type: String = "TEXT",
    val placeholder: String = ""
) {
    fun label(lang: AppLanguage): String = if (lang == AppLanguage.TH) labelTh else labelEn
}

object BuiltInTemplates {
    fun fieldsFor(type: TemplateType): List<TemplateFieldSpec> = when (type) {
        TemplateType.STANDARD -> emptyList()
        TemplateType.MEDICATION -> listOf(
            TemplateFieldSpec("med_type", "Medication Type", "ชนิดยา (เม็ด/น้ำ/แคปซูล)", "TEXT", "Tablet"),
            TemplateFieldSpec("dose", "Dose", "ปริมาณ", "NUMBER", "500"),
            TemplateFieldSpec("unit", "Unit", "หน่วย", "UNIT", "mg")
        )
        TemplateType.EXERCISE -> listOf(
            TemplateFieldSpec("activity", "Activity", "กิจกรรม", "TEXT", "Jogging"),
            TemplateFieldSpec("duration_min", "Duration (min)", "ระยะเวลา (นาที)", "NUMBER", "30")
        )
        TemplateType.WATER -> listOf(
            TemplateFieldSpec("volume_ml", "Volume (ml)", "ปริมาณน้ำ (มล.)", "NUMBER", "250")
        )
        TemplateType.MEETING -> listOf(
            TemplateFieldSpec("location", "Location / Link", "สถานที่ / ลิงก์", "TEXT", "Room 3A / Meet"),
            TemplateFieldSpec("attendees", "Attendees", "ผู้เข้าร่วม", "LIST", "Team")
        )
        TemplateType.READING -> listOf(
            TemplateFieldSpec("book_title", "Book", "ชื่อหนังสือ", "TEXT", "Atomic Habits"),
            TemplateFieldSpec("time_goal_min", "Time Goal (min)", "เป้าหมายเวลา (นาที)", "NUMBER", "20")
        )
        TemplateType.CUSTOM -> emptyList()
    }
}

object DateTimeFormats {
    val DEFAULT_ZONE: ZoneId = ZoneId.of("Asia/Bangkok")
    val DISPLAY_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.US)
    val ISO_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
    val DISPLAY_TIME_24H: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    val ISO_TIME_24H: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    fun formatDisplayDate(date: LocalDate): String = date.format(DISPLAY_DATE)
    fun parseDisplayOrIsoDate(raw: String): LocalDate? = runCatching {
        if (raw.contains("/")) LocalDate.parse(raw.trim(), DISPLAY_DATE)
        else LocalDate.parse(raw.trim(), ISO_DATE)
    }.getOrNull()

    fun formatTime24(time: LocalTime): String = time.format(DISPLAY_TIME_24H)
    fun parseTime24(raw: String): LocalTime? = runCatching {
        val trimmed = raw.trim()
        if (trimmed.count { it == ':' } == 1) LocalTime.parse(trimmed, DISPLAY_TIME_24H)
        else LocalTime.parse(trimmed, ISO_TIME_24H)
    }.getOrNull()

    fun formatEpochTime24(epochMillis: Long, zone: ZoneId = DEFAULT_ZONE): String =
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalTime().format(DISPLAY_TIME_24H)
}

data class CustomFieldValue(
    val key: String,
    val label: String,
    val type: CustomFieldType = CustomFieldType.TEXT,
    val value: String,
    val sortOrder: Int = 0
)

data class ReminderScheduleModel(
    val frequency: FrequencyType = FrequencyType.DAILY,
    val times: List<LocalTime> = listOf(LocalTime.of(8, 0)),
    val daysOfWeek: Set<Int> = emptySet(), // ISO 1=Mon .. 7=Sun
    val intervalDays: Int = 1,
    val intervalMinutes: Int = 30,
    val startDate: LocalDate = LocalDate.now(DateTimeFormats.DEFAULT_ZONE),
    val endDate: LocalDate? = null,
    val timezone: String = "Asia/Bangkok"
) {
    /**
     * Expands daily occurrence times:
     * - For `INTERVAL_MINUTES`: generates slots every [intervalMinutes] from `times[0]` (start of window)
     *   through `times[1]` (end of window, defaulting to 22:00).
     * - For all other frequencies: returns sorted distinct [times].
     */
    fun effectiveDailyTimes(): List<LocalTime> {
        if (frequency != FrequencyType.INTERVAL_MINUTES) {
            return times.map { it.withNano(0) }.distinct().sorted()
        }
        val windowStart = (times.getOrNull(0) ?: LocalTime.of(8, 0)).withSecond(0).withNano(0)
        val rawEnd = (times.getOrNull(1) ?: LocalTime.of(22, 0)).withSecond(0).withNano(0)
        val windowEnd = if (rawEnd.isBefore(windowStart)) LocalTime.of(23, 59) else rawEnd
        val step = intervalMinutes.coerceIn(1, 720)

        val startMin = windowStart.hour * 60 + windowStart.minute
        val endMin = windowEnd.hour * 60 + windowEnd.minute
        val out = ArrayList<LocalTime>((endMin - startMin) / step + 1)
        var cur = startMin
        while (cur <= endMin) {
            out.add(LocalTime.of(cur / 60, cur % 60))
            cur += step
        }
        return out
    }

    fun formatSummary(lang: AppLanguage): String {
        val isTh = (lang == AppLanguage.TH)
        return if (frequency == FrequencyType.INTERVAL_MINUTES) {
            val s = DateTimeFormats.formatTime24(times.getOrNull(0) ?: LocalTime.of(8, 0))
            val e = DateTimeFormats.formatTime24(times.getOrNull(1) ?: LocalTime.of(22, 0))
            if (isTh) "ทุกๆ $intervalMinutes นาที ($s–$e)"
            else "Every ${intervalMinutes}m ($s–$e)"
        } else {
            "${frequency.label(lang)} · " + times.joinToString(", ") { DateTimeFormats.formatTime24(it) }
        }
    }
}

data class ReminderDomainModel(
    val id: String,
    val templateType: TemplateType = TemplateType.STANDARD,
    val customTemplateId: String? = null,
    val title: String,
    val description: String = "",
    val status: ReminderStatus = ReminderStatus.ENABLED,
    val completionTracking: Boolean = true,
    val repeatNotifEnabled: Boolean = false,
    val repeatIntervalMin: Int = 5,
    val repeatMaxCount: Int = 3,
    val schedule: ReminderScheduleModel,
    val customFields: List<CustomFieldValue> = emptyList(),
    val clientUpdatedAtEpochMs: Long = System.currentTimeMillis()
)

data class OccurrenceSnapshot(
    val id: String,
    val reminderId: String,
    val scheduledDate: LocalDate,
    val scheduledTime: LocalTime,
    val scheduledAtEpochMs: Long,
    val effectiveTriggerAtEpochMs: Long,
    val state: OccurrenceState,
    val snoozeCount: Int = 0,
    val repeatFiredCount: Int = 0
)
