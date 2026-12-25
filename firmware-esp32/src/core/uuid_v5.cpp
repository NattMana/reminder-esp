#include "uuid_v5.h"
#include "models.h"
#include <esp_system.h>
#include <mbedtls/sha1.h>

namespace grs {

// Namespace UUID: f47ac10b-58cc-4372-a567-0e02b2c3d479
static const uint8_t kOccurrenceNamespace[16] = {
    0xf4, 0x7a, 0xc1, 0x0b,
    0x58, 0xcc,
    0x43, 0x72,
    0xa5, 0x67,
    0x0e, 0x02, 0xb2, 0xc3, 0xd4, 0x79
};

static String formatUuidBytes(const uint8_t b[16]) {
    char buf[37];
    snprintf(
        buf, sizeof(buf),
        "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
        b[0], b[1], b[2], b[3],
        b[4], b[5],
        b[6], b[7],
        b[8], b[9],
        b[10], b[11], b[12], b[13], b[14], b[15]
    );
    return String(buf);
}

String computeOccurrenceUuidV5(
    const String& reminderId,
    const String& scheduledDateIso,
    const String& scheduledTimeIso
) {
    String lowerRem = reminderId;
    lowerRem.trim();
    lowerRem.toLowerCase();

    String timeNorm = scheduledTimeIso;
    timeNorm.trim();
    if (timeNorm.length() == 5) {
        timeNorm += ":00";
    }

    String canonical = lowerRem + ":" + scheduledDateIso + ":" + timeNorm;

    uint8_t digest[20];
    mbedtls_sha1_context ctx;
    mbedtls_sha1_init(&ctx);
    mbedtls_sha1_starts_ret(&ctx);
    mbedtls_sha1_update_ret(&ctx, kOccurrenceNamespace, 16);
    mbedtls_sha1_update_ret(&ctx, reinterpret_cast<const unsigned char*>(canonical.c_str()), canonical.length());
    mbedtls_sha1_finish_ret(&ctx, digest);
    mbedtls_sha1_free(&ctx);

    digest[6] = (digest[6] & 0x0F) | 0x50; // Version 5
    digest[8] = (digest[8] & 0x3F) | 0x80; // RFC 4122 Variant

    return formatUuidBytes(digest);
}

String generateUuidV4() {
    uint8_t b[16];
    for (int i = 0; i < 16; i += 4) {
        uint32_t r = esp_random();
        b[i]     = (r >> 24) & 0xFF;
        b[i + 1] = (r >> 16) & 0xFF;
        b[i + 2] = (r >> 8) & 0xFF;
        b[i + 3] = r & 0xFF;
    }
    b[6] = (b[6] & 0x0F) | 0x40; // Version 4
    b[8] = (b[8] & 0x3F) | 0x80; // Variant
    return formatUuidBytes(b);
}

const char* occStateToWire(OccState s) {
    switch (s) {
        case OccState::PENDING:         return "PENDING";
        case OccState::TRIGGERED:       return "TRIGGERED";
        case OccState::SNOOZED:         return "SNOOZED";
        case OccState::MISSED:          return "MISSED";
        case OccState::DISMISSED:       return "DISMISSED";
        case OccState::DISMISSED_TODAY: return "DISMISSED_TODAY";
        case OccState::COMPLETED:       return "COMPLETED";
    }
    return "PENDING";
}

OccState occStateFromWire(const char* raw) {
    if (!raw) return OccState::PENDING;
    if (strcmp(raw, "COMPLETED") == 0)       return OccState::COMPLETED;
    if (strcmp(raw, "DISMISSED_TODAY") == 0) return OccState::DISMISSED_TODAY;
    if (strcmp(raw, "DISMISSED") == 0)       return OccState::DISMISSED;
    if (strcmp(raw, "SNOOZED") == 0)         return OccState::SNOOZED;
    if (strcmp(raw, "MISSED") == 0)          return OccState::MISSED;
    if (strcmp(raw, "TRIGGERED") == 0)       return OccState::TRIGGERED;
    return OccState::PENDING;
}

} // namespace grs
