#pragma once

#include <Arduino.h>
#include <vector>

namespace grs {

enum class AppLang : uint8_t {
    TH = 0,
    EN = 1
};

enum class SyncUiState : uint8_t {
    OFFLINE = 0,
    SYNCING = 1,
    SYNCED  = 2,
    FAILED  = 3
};

/**
 * Monotonic Occurrence State Lattice (matches PostgreSQL & Android):
 * Non-terminal (< 10): PENDING=0, TRIGGERED=1, SNOOZED=2, MISSED=2
 * Terminal (>= 10):    DISMISSED=10, DISMISSED_TODAY=11, COMPLETED=12
 */
enum class OccState : uint8_t {
    PENDING         = 0,
    TRIGGERED       = 1,
    SNOOZED         = 2,
    MISSED          = 3,
    DISMISSED       = 10,
    DISMISSED_TODAY = 11,
    COMPLETED       = 12
};

inline int occStateRank(OccState s) {
    switch (s) {
        case OccState::PENDING:         return 0;
        case OccState::TRIGGERED:       return 1;
        case OccState::SNOOZED:         return 2;
        case OccState::MISSED:          return 2;
        case OccState::DISMISSED:       return 10;
        case OccState::DISMISSED_TODAY: return 11;
        case OccState::COMPLETED:       return 12;
    }
    return 0;
}

inline bool isTerminalState(OccState s) {
    return occStateRank(s) >= 10;
}

inline OccState resolveStateTransition(OccState current, OccState incoming) {
    if (isTerminalState(current)) {
        if (isTerminalState(incoming) && occStateRank(incoming) > occStateRank(current)) {
            return incoming;
        }
        return current;
    }
    if (current == OccState::SNOOZED && incoming == OccState::MISSED) {
        return current;
    }
    return incoming;
}

const char* occStateToWire(OccState s);
OccState occStateFromWire(const char* raw);

enum class AlertAction : uint8_t {
    SNOOZE = 0,
    COMPLETE = 1,
    DISMISS = 2,
    DISMISS_FOR_TODAY = 3
};

struct CustomFieldItem {
    String key;
    String label;
    String value;
};

struct ReminderItem {
    String id;
    String templateType;        // STANDARD, MEDICATION, EXERCISE, WATER, MEETING, READING, CUSTOM
    String title;
    String description;
    bool enabled = true;
    bool completionTracking = true;
    bool repeatEnabled = false;
    uint16_t repeatIntervalMin = 5;
    uint8_t repeatMaxCount = 3;

    // Schedule
    String frequency;           // ONCE, DAILY, WEEKLY, INTERVAL_DAYS, INTERVAL_MINUTES
    std::vector<String> times;  // "HH:MM:SS" sorted (or [windowStart, windowEnd] for INTERVAL_MINUTES)
    uint8_t daysMask = 0;       // Bit 1..7 => ISO Mon..Sun
    uint16_t intervalDays = 1;
    uint16_t intervalMinutes = 30;
    String startDate;           // "YYYY-MM-DD"
    String endDate;             // "" or "YYYY-MM-DD"
    std::vector<CustomFieldItem> customFields;

    std::vector<String> effectiveDailyTimes() const {
        if (frequency != "INTERVAL_MINUTES") {
            return times;
        }
        String sStr = times.size() >= 1 ? times[0] : String("08:00:00");
        String eStr = times.size() >= 2 ? times[1] : String("22:00:00");
        int sMin = sStr.substring(0, 2).toInt() * 60 + sStr.substring(3, 5).toInt();
        int eMin = eStr.substring(0, 2).toInt() * 60 + eStr.substring(3, 5).toInt();
        if (eMin < sMin) eMin = 23 * 60 + 59;
        int step = intervalMinutes < 1 ? 1 : (intervalMinutes > 720 ? 720 : intervalMinutes);

        std::vector<String> out;
        char buf[12];
        for (int cur = sMin; cur <= eMin; cur += step) {
            snprintf(buf, sizeof(buf), "%02d:%02d:00", cur / 60, cur % 60);
            out.push_back(String(buf));
        }
        return out;
    }
};

struct OccurrenceRecord {
    String id;                  // Deterministic UUIDv5
    String reminderId;
    String scheduledDate;       // "YYYY-MM-DD"
    String scheduledTime;       // "HH:MM:SS"
    time_t scheduledEpoch = 0;
    time_t effectiveEpoch = 0;
    OccState state = OccState::PENDING;
    uint8_t snoozeCount = 0;
    uint8_t repeatFiredCount = 0;
    bool isLate = false;
    time_t actedEpoch = 0;
};

struct HistoryRecord {
    String occurrenceId;
    String reminderTitle;
    String dateIso;             // "YYYY-MM-DD"
    String timeIso;             // "HH:MM:SS"
    OccState finalStatus = OccState::TRIGGERED;
    time_t actedEpoch = 0;
};

struct QueuedAction {
    String idempotencyKey;      // Random UUIDv4
    String occurrenceId;        // Deterministic UUIDv5
    String reminderId;
    String scheduledDate;
    String scheduledTime;
    String actionWire;          // TRIGGERED, SNOOZE, COMPLETE, DISMISS, DISMISS_FOR_TODAY, MISSED
    uint16_t snoozeMinutes = 10;
    time_t actedEpoch = 0;
};

struct DeviceConfig {
    bool isPaired = false;
    String wifiSsid;
    String wifiPass;
    String supabaseUrl;
    String supabaseAnonKey;
    String deviceId;
    String deviceSecret;
    String accessJwt;
    time_t jwtExpiresAt = 0;
    int64_t lastPulledSeq = 0;
    AppLang language = AppLang::TH;
    bool soundEnabled = true;
    uint8_t volumePercent = 75; // 0..100%
    uint16_t graceMinutes = 60;
};

} // namespace grs
