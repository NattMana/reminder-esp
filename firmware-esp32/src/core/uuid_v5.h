#pragma once

#include <Arduino.h>

namespace grs {

/**
 * Computes deterministic RFC 4122 UUIDv5 matching PostgreSQL `public.compute_occurrence_id`
 * and Android `UuidV5.occurrenceId` byte-for-byte.
 *
 * Test Vector:
 *   computeOccurrenceUuidV5("8e5f2c1a-4b7d-4e9a-9c12-3f6a8b2d1e04", "2026-12-25", "08:00:00")
 *   == "6050eb9b-7321-5aa1-96e0-e3cb7f847c83"
 */
String computeOccurrenceUuidV5(
    const String& reminderId,
    const String& scheduledDateIso,
    const String& scheduledTimeIso
);

/**
 * Generates an RFC 4122 random UUIDv4 using the ESP32 hardware RNG (`esp_random()`).
 */
String generateUuidV4();

} // namespace grs
