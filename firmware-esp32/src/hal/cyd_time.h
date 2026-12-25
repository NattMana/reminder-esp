#pragma once

#include <Arduino.h>
#include <time.h>

namespace grs {

/**
 * Timekeeping manager for ESP32-2432S028R:
 * - Configures default timezone `Asia/Bangkok` (UTC+7).
 * - Auto-detects optional external DS3231 RTC on header CN1 (`SDA=IO27, SCL=IO22` — avoiding IO21 backlight!).
 * - Syncs via SNTP whenever Wi-Fi connects and updates DS3231 if present.
 */
class CydTime {
public:
    void begin();
    void startNtpSync();
    void seedEpochIfInvalid(time_t epochUtc);
    void syncSystemClockToRtcIfPresent();

    bool hasDs3231() const { return hasDs3231_; }
    bool isClockValid() const;

    // Formatting helpers: DD/MM/YYYY and 24-hour HH:MM / HH:MM:SS in Asia/Bangkok
    static String formatDisplayDate(time_t epoch);     // "DD/MM/YYYY"
    static String formatIsoDate(time_t epoch);         // "YYYY-MM-DD"
    static String formatTime24Short(time_t epoch);     // "HH:MM"
    static String formatIsoTime24(time_t epoch);       // "HH:MM:SS"
    static String isoDateToDisplay(const String& iso); // "YYYY-MM-DD" -> "DD/MM/YYYY"
    static time_t makeBangkokEpoch(const String& dateIso, const String& timeIso);
    static int isoDayOfWeek(time_t epoch);             // 1=Mon .. 7=Sun
    static int daysBetweenIsoDates(const String& startIso, const String& targetIso);

private:
    bool hasDs3231_ = false;
    bool readDs3231Utc(time_t& outEpoch);
    void writeDs3231Utc(time_t epochUtc);
};

} // namespace grs
