package com.reminder.general.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

data class ScheduledTriggerCandidate(
    val occurrenceId: String,
    val reminder: ReminderDomainModel,
    val scheduledDate: LocalDate,
    val scheduledTime: LocalTime,
    val scheduledAtEpochMs: Long,
    val triggerAtEpochMs: Long,
    val isSnoozedTrigger: Boolean = false,
    val isRepeatFollowUp: Boolean = false,
    val isRetroactiveLate: Boolean = false
)

sealed interface GraceEvaluationResult {
    data class FireRetroactive(val candidate: ScheduledTriggerCandidate) : GraceEvaluationResult
    data class MarkMissedSilently(
        val occurrenceId: String,
        val reminder: ReminderDomainModel,
        val scheduledDate: LocalDate,
        val scheduledTime: LocalTime,
        val scheduledAtEpochMs: Long
    ) : GraceEvaluationResult
}

/**
 * Pure offline scheduling & grace-period engine shared conceptually between Android & ESP32.
 */
object ScheduleCalculator {
    const val DEFAULT_SNOOZE_MINUTES: Long = 10L
    const val DEFAULT_GRACE_MINUTES: Long = 60L

    fun zoneOf(timezone: String): ZoneId =
        runCatching { ZoneId.of(timezone) }.getOrDefault(DateTimeFormats.DEFAULT_ZONE)

    /**
     * Checks whether [schedule] occurs on [date].
     */
    fun matchesDate(schedule: ReminderScheduleModel, date: LocalDate): Boolean {
        if (date.isBefore(schedule.startDate)) return false
        if (schedule.endDate != null && date.isAfter(schedule.endDate)) return false

        return when (schedule.frequency) {
            FrequencyType.ONCE -> date == schedule.startDate
            FrequencyType.DAILY -> true
            FrequencyType.INTERVAL_MINUTES -> true
            FrequencyType.WEEKLY -> {
                val isoDow = date.dayOfWeek.value // 1=Mon .. 7=Sun
                if (schedule.daysOfWeek.isEmpty()) true else isoDow in schedule.daysOfWeek
            }
            FrequencyType.INTERVAL_DAYS -> {
                val step = schedule.intervalDays.coerceAtLeast(1)
                val diff = ChronoUnit.DAYS.between(schedule.startDate, date)
                diff >= 0 && (diff % step == 0L)
            }
        }
    }

    fun scheduledEpochMillis(
        date: LocalDate,
        time: LocalTime,
        zone: ZoneId
    ): Long = date.atTime(time.withNano(0)).atZone(zone).toInstant().toEpochMilli()

    /**
     * Finds all remaining scheduled times for [reminder] strictly after [afterTime] on [date]
     * so `Dismiss for Today` deterministically cancels the rest of today's occurrences.
     */
    fun remainingTimesForToday(
        reminder: ReminderDomainModel,
        date: LocalDate,
        afterTime: LocalTime
    ): List<LocalTime> {
        if (!matchesDate(reminder.schedule, date)) return emptyList()
        return reminder.schedule.effectiveDailyTimes()
            .filter { it.isAfter(afterTime.withNano(0)) }
    }

    /**
     * Computes the next future alarm trigger for [reminder] relative to [nowEpochMs],
     * accounting for active snoozes, repeat-notification follow-ups, and already-completed/dismissed occurrences.
     */
    fun computeNextTrigger(
        reminder: ReminderDomainModel,
        knownOccurrencesById: Map<String, OccurrenceSnapshot>,
        nowEpochMs: Long,
        lookaheadDays: Int = 366
    ): ScheduledTriggerCandidate? {
        if (reminder.status != ReminderStatus.ENABLED) return null
        val schedule = reminder.schedule
        val sortedTimes = schedule.effectiveDailyTimes()
        if (sortedTimes.isEmpty()) return null

        val zone = zoneOf(schedule.timezone)
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()

        var earliest: ScheduledTriggerCandidate? = null

        fun consider(candidate: ScheduledTriggerCandidate) {
            if (earliest == null || candidate.triggerAtEpochMs < earliest!!.triggerAtEpochMs) {
                earliest = candidate
            }
        }

        // 1. Check active SNOOZED or REPEAT follow-up occurrences from yesterday/today
        for (occ in knownOccurrencesById.values) {
            if (occ.reminderId != reminder.id || occ.state.isTerminal) continue
            if (occ.state == OccurrenceState.SNOOZED && occ.effectiveTriggerAtEpochMs > nowEpochMs) {
                consider(
                    ScheduledTriggerCandidate(
                        occurrenceId = occ.id,
                        reminder = reminder,
                        scheduledDate = occ.scheduledDate,
                        scheduledTime = occ.scheduledTime,
                        scheduledAtEpochMs = occ.scheduledAtEpochMs,
                        triggerAtEpochMs = occ.effectiveTriggerAtEpochMs,
                        isSnoozedTrigger = true
                    )
                )
            } else if (
                occ.state == OccurrenceState.TRIGGERED &&
                reminder.repeatNotifEnabled &&
                occ.repeatFiredCount < reminder.repeatMaxCount
            ) {
                val baseTs = maxOf(occ.scheduledAtEpochMs, occ.effectiveTriggerAtEpochMs)
                val nextRepeatTs = baseTs +
                    Duration.ofMinutes(reminder.repeatIntervalMin.toLong() * (occ.repeatFiredCount + 1)).toMillis()
                if (nextRepeatTs > nowEpochMs) {
                    consider(
                        ScheduledTriggerCandidate(
                            occurrenceId = occ.id,
                            reminder = reminder,
                            scheduledDate = occ.scheduledDate,
                            scheduledTime = occ.scheduledTime,
                            scheduledAtEpochMs = occ.scheduledAtEpochMs,
                            triggerAtEpochMs = nextRepeatTs,
                            isRepeatFollowUp = true
                        )
                    )
                }
            }
        }

        // 2. Scan upcoming calendar occurrences starting from today
        val startScanDate = maxOf(today, schedule.startDate)
        for (offset in 0..lookaheadDays) {
            val date = startScanDate.plusDays(offset.toLong())
            if (schedule.endDate != null && date.isAfter(schedule.endDate)) break
            if (!matchesDate(schedule, date)) continue

            for (time in sortedTimes) {
                val schedMs = scheduledEpochMillis(date, time, zone)
                if (schedMs <= nowEpochMs) continue

                val occId = UuidV5.occurrenceId(reminder.id, date, time)
                val existing = knownOccurrencesById[occId]
                if (existing != null && existing.state.isTerminal) continue

                consider(
                    ScheduledTriggerCandidate(
                        occurrenceId = occId,
                        reminder = reminder,
                        scheduledDate = date,
                        scheduledTime = time,
                        scheduledAtEpochMs = schedMs,
                        triggerAtEpochMs = schedMs
                    )
                )
                // First valid future occurrence on this date+time is guaranteed <= later dates
                return earliest
            }
        }

        return earliest
    }

    /**
     * Evaluates overdue occurrences when the app/device wakes up after being off or in deep sleep.
     * - Overdue <= [graceMinutes] (default 60m) and still PENDING -> FireRetroactive (`isRetroactiveLate = true`)
     * - Overdue > [graceMinutes] and still PENDING -> MarkMissedSilently (`MISSED`)
     */
    fun evaluateOverdueOccurrences(
        reminder: ReminderDomainModel,
        knownOccurrencesById: Map<String, OccurrenceSnapshot>,
        nowEpochMs: Long,
        graceMinutes: Long = DEFAULT_GRACE_MINUTES,
        lookbackDays: Int = 2
    ): List<GraceEvaluationResult> {
        if (reminder.status != ReminderStatus.ENABLED) return emptyList()
        val schedule = reminder.schedule
        val zone = zoneOf(schedule.timezone)
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
        val graceMs = Duration.ofMinutes(graceMinutes).toMillis()
        val sortedTimes = schedule.effectiveDailyTimes()
        val results = mutableListOf<GraceEvaluationResult>()

        for (back in lookbackDays downTo 0) {
            val date = today.minusDays(back.toLong())
            if (!matchesDate(schedule, date)) continue

            for (time in sortedTimes) {
                val schedMs = scheduledEpochMillis(date, time, zone)
                if (schedMs > nowEpochMs) continue
                // Ignore occurrences created before the reminder was even last created/enabled if older than lookback
                val occId = UuidV5.occurrenceId(reminder.id, date, time)
                val existing = knownOccurrencesById[occId]

                // Only evaluate occurrences that haven't fired or reached terminal/missed/snoozed states
                if (existing != null && existing.state != OccurrenceState.PENDING) continue

                val overdueMs = nowEpochMs - schedMs
                if (overdueMs <= graceMs) {
                    results += GraceEvaluationResult.FireRetroactive(
                        ScheduledTriggerCandidate(
                            occurrenceId = occId,
                            reminder = reminder,
                            scheduledDate = date,
                            scheduledTime = time,
                            scheduledAtEpochMs = schedMs,
                            triggerAtEpochMs = nowEpochMs,
                            isRetroactiveLate = overdueMs >= 60_000L
                        )
                    )
                } else {
                    results += GraceEvaluationResult.MarkMissedSilently(
                        occurrenceId = occId,
                        reminder = reminder,
                        scheduledDate = date,
                        scheduledTime = time,
                        scheduledAtEpochMs = schedMs
                    )
                }
            }
        }
        return results
    }
}
