package com.reminder.general.domain

import com.reminder.general.data.prefs.AppPreferences
import com.reminder.general.data.remote.SupabaseApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class DomainEngineTest {

    @Test
    fun `UUIDv5 matches canonical PostgreSQL and ESP32 test vector byte-for-byte`() {
        val actual = UuidV5.occurrenceId(
            reminderId = "8e5f2c1a-4b7d-4e9a-9c12-3f6a8b2d1e04",
            scheduledDate = LocalDate.of(2026, 12, 25),
            scheduledTime = LocalTime.of(8, 0, 0)
        )
        assertEquals("6050eb9b-7321-5aa1-96e0-e3cb7f847c83", actual)
    }

    @Test
    fun `Monotonic occurrence state lattice never reverts terminal COMPLETED or DISMISSED`() {
        // COMPLETED (rank 12) must never revert to SNOOZED, TRIGGERED, MISSED, or DISMISSED
        assertEquals(
            OccurrenceState.COMPLETED,
            OccurrenceState.resolveTransition(OccurrenceState.COMPLETED, OccurrenceState.SNOOZED)
        )
        assertEquals(
            OccurrenceState.COMPLETED,
            OccurrenceState.resolveTransition(OccurrenceState.COMPLETED, OccurrenceState.DISMISSED)
        )

        // Offline dual-device tie-breaker: DISMISSED on ESP32 upgrades to COMPLETED from Android
        assertEquals(
            OccurrenceState.COMPLETED,
            OccurrenceState.resolveTransition(OccurrenceState.DISMISSED, OccurrenceState.COMPLETED)
        )

        // Active SNOOZED is not overwritten by stale MISSED check
        assertEquals(
            OccurrenceState.SNOOZED,
            OccurrenceState.resolveTransition(OccurrenceState.SNOOZED, OccurrenceState.MISSED)
        )
    }

    @Test
    fun `Grace period fires retroactive alert within 60 minutes and marks MISSED beyond 60 minutes`() {
        val zone = DateTimeFormats.DEFAULT_ZONE
        val today = LocalDate.of(2026, 12, 25)
        val reminder = ReminderDomainModel(
            id = "8e5f2c1a-4b7d-4e9a-9c12-3f6a8b2d1e04",
            title = "Morning Water",
            schedule = ReminderScheduleModel(
                frequency = FrequencyType.DAILY,
                times = listOf(LocalTime.of(8, 0), LocalTime.of(10, 0)),
                startDate = today
            )
        )

        // Current time: 10:30 Bangkok -> 08:00 is 150 min overdue (>60m => MISSED), 10:00 is 30 min overdue (<=60m => Retroactive)
        val now1030 = today.atTime(10, 30).atZone(zone).toInstant().toEpochMilli()

        val results = ScheduleCalculator.evaluateOverdueOccurrences(
            reminder = reminder,
            knownOccurrencesById = emptyMap(),
            nowEpochMs = now1030,
            graceMinutes = 60L,
            lookbackDays = 0
        )

        assertEquals(2, results.size)
        val first = results[0]
        val second = results[1]
        assertTrue(first is GraceEvaluationResult.MarkMissedSilently)
        assertEquals(
            LocalTime.of(8, 0),
            (first as GraceEvaluationResult.MarkMissedSilently).scheduledTime
        )

        assertTrue(second is GraceEvaluationResult.FireRetroactive)
        val retro = (second as GraceEvaluationResult.FireRetroactive).candidate
        assertEquals(LocalTime.of(10, 0), retro.scheduledTime)
        assertTrue(retro.isRetroactiveLate)
    }

    @Test
    fun `Dismiss for Today finds strictly remaining daily occurrences and next trigger skips to tomorrow`() {
        val zone = DateTimeFormats.DEFAULT_ZONE
        val today = LocalDate.of(2026, 12, 25)
        val reminder = ReminderDomainModel(
            id = "8e5f2c1a-4b7d-4e9a-9c12-3f6a8b2d1e04",
            title = "Metformin",
            schedule = ReminderScheduleModel(
                frequency = FrequencyType.DAILY,
                times = listOf(LocalTime.of(8, 0), LocalTime.of(13, 0), LocalTime.of(20, 0)),
                startDate = today
            )
        )

        val remainingAfter1300 = ScheduleCalculator.remainingTimesForToday(
            reminder = reminder,
            date = today,
            afterTime = LocalTime.of(13, 0)
        )
        assertEquals(listOf(LocalTime.of(20, 0)), remainingAfter1300)

        // Mark 08:00 COMPLETED, 13:00 and 20:00 DISMISSED_TODAY -> next trigger at 13:05 must be tomorrow 08:00!
        val known = listOf(
            LocalTime.of(8, 0) to OccurrenceState.COMPLETED,
            LocalTime.of(13, 0) to OccurrenceState.DISMISSED_TODAY,
            LocalTime.of(20, 0) to OccurrenceState.DISMISSED_TODAY
        ).associate { (t, st) ->
            val id = UuidV5.occurrenceId(reminder.id, today, t)
            val ms = ScheduleCalculator.scheduledEpochMillis(today, t, zone)
            id to OccurrenceSnapshot(id, reminder.id, today, t, ms, ms, st)
        }

        val now1305 = today.atTime(13, 5).atZone(zone).toInstant().toEpochMilli()
        val next = ScheduleCalculator.computeNextTrigger(
            reminder = reminder,
            knownOccurrencesById = known,
            nowEpochMs = now1305
        )

        assertNotNull(next)
        assertEquals(today.plusDays(1), next!!.scheduledDate)
        assertEquals(LocalTime.of(8, 0), next.scheduledTime)
    }

    @Test
    fun `Supabase URL sanitizer strips legacy your-project-ref placeholder and normalizes real URLs`() {
        assertEquals("", AppPreferences.sanitizeSupabaseUrl("https://your-project-ref.supabase.co"))
        assertEquals("", AppPreferences.sanitizeSupabaseAnonKey("public-anon-key-placeholder"))
        assertFalse(
            AppPreferences.isValidSupabaseEndpoint(
                "https://your-project-ref.supabase.co",
                "public-anon-key-placeholder"
            )
        )

        val normalized = AppPreferences.sanitizeSupabaseUrl("  abcdefghijk.supabase.co/auth/v1/callback  ")
        assertEquals("https://abcdefghijk.supabase.co", normalized)
        assertTrue(
            AppPreferences.isValidSupabaseEndpoint(
                normalized,
                "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.valid_anon_key_payload"
            )
        )
    }

    @Test
    fun `Username maps deterministically to internal Supabase email`() {
        assertEquals("somchai@grs.local", SupabaseApiClient.toInternalEmail("  Somchai "))
        assertEquals("real@example.com", SupabaseApiClient.toInternalEmail("real@example.com"))
    }

    @Test
    fun `INTERVAL_MINUTES expands daily slots and computes next minute-interval trigger`() {
        val zone = DateTimeFormats.DEFAULT_ZONE
        val today = LocalDate.of(2026, 12, 25)
        val sched = ReminderScheduleModel(
            frequency = FrequencyType.INTERVAL_MINUTES,
            times = listOf(LocalTime.of(8, 0), LocalTime.of(9, 0)),
            intervalMinutes = 20,
            startDate = today
        )
        assertEquals(
            listOf(
                LocalTime.of(8, 0),
                LocalTime.of(8, 20),
                LocalTime.of(8, 40),
                LocalTime.of(9, 0)
            ),
            sched.effectiveDailyTimes()
        )

        val reminder = ReminderDomainModel(
            id = "8e5f2c1a-4b7d-4e9a-9c12-3f6a8b2d1e04",
            title = "Stretch Break",
            schedule = sched
        )
        val now0825 = today.atTime(8, 25).atZone(zone).toInstant().toEpochMilli()
        val next = ScheduleCalculator.computeNextTrigger(
            reminder = reminder,
            knownOccurrencesById = emptyMap(),
            nowEpochMs = now0825
        )
        assertNotNull(next)
        assertEquals(LocalTime.of(8, 40), next!!.scheduledTime)
    }
}
