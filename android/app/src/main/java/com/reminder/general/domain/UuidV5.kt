package com.reminder.general.domain

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * Deterministic RFC 4122 Version 5 (SHA-1) UUID generator.
 * Produces byte-for-byte identical occurrence UUIDs across PostgreSQL, Android, and ESP32 offline.
 *
 * Canonical Test Vector:
 *   occurrenceId("8e5f2c1a-4b7d-4e9a-9c12-3f6a8b2d1e04", 2026-12-25, 08:00:00)
 *   == "6050eb9b-7321-5aa1-96e0-e3cb7f847c83"
 */
object UuidV5 {
    val OCCURRENCE_NAMESPACE: UUID = UUID.fromString("f47ac10b-58cc-4372-a567-0e02b2c3d479")

    private val ISO_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
    private val ISO_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    fun fromNamespaceAndName(namespace: UUID, name: String): UUID {
        val nsBytes = ByteBuffer.allocate(16)
            .putLong(namespace.mostSignificantBits)
            .putLong(namespace.leastSignificantBits)
            .array()

        val md = MessageDigest.getInstance("SHA-1")
        md.update(nsBytes)
        md.update(name.toByteArray(Charsets.UTF_8))
        val hash = md.digest()

        // Set version to 5 (0101)
        hash[6] = ((hash[6].toInt() and 0x0F) or 0x50).toByte()
        // Set IETF RFC 4122 variant (10xx)
        hash[8] = ((hash[8].toInt() and 0x3F) or 0x80).toByte()

        val buf = ByteBuffer.wrap(hash)
        val msb = buf.long
        val lsb = buf.long
        return UUID(msb, lsb)
    }

    fun occurrenceId(
        reminderId: String,
        scheduledDate: LocalDate,
        scheduledTime: LocalTime
    ): String {
        val canonicalKey = "${reminderId.trim().lowercase(Locale.US)}:" +
            "${scheduledDate.format(ISO_DATE_FMT)}:" +
            scheduledTime.withNano(0).format(ISO_TIME_FMT)
        return fromNamespaceAndName(OCCURRENCE_NAMESPACE, canonicalKey).toString()
    }
}
