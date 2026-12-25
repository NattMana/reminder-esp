#include "cyd_time.h"
#include <Wire.h>
#include <sys/time.h>

namespace grs {

static constexpr uint8_t kDs3231Addr = 0x68;
static constexpr time_t  kMinValidEpoch = 1735689600; // 2025-01-01T00:00:00Z
static constexpr int32_t kBangkokOffsetSec = 7 * 3600;

static uint8_t bcdToDec(uint8_t val) { return (val >> 4) * 10 + (val & 0x0F); }
static uint8_t decToBcd(uint8_t val) { return ((val / 10) << 4) | (val % 10); }

void CydTime::begin() {
    // POSIX TZ for Asia/Bangkok (UTC+7): note POSIX sign convention is inverted ("ICT-7")
    setenv("TZ", "ICT-7", 1);
    tzset();

    // CRITICAL: CYD uses GPIO 21 for TFT Backlight! Always remap I2C to CN1 (SDA=27, SCL=22).
    Wire.begin(CYD_I2C_SDA_PIN, CYD_I2C_SCL_PIN, 100000);
    Wire.beginTransmission(kDs3231Addr);
    hasDs3231_ = (Wire.endTransmission() == 0);

    if (hasDs3231_) {
        time_t rtcEpoch = 0;
        if (readDs3231Utc(rtcEpoch) && rtcEpoch >= kMinValidEpoch) {
            struct timeval tv = { .tv_sec = rtcEpoch, .tv_usec = 0 };
            settimeofday(&tv, nullptr);
            Serial.println("[Time] Seeded system clock from DS3231 RTC on CN1");
        }
    }
}

void CydTime::startNtpSync() {
    configTzTime("ICT-7", "pool.ntp.org", "time.google.com", "time.nist.gov");
}

void CydTime::seedEpochIfInvalid(time_t epochUtc) {
    if (epochUtc < kMinValidEpoch) return;
    if (!isClockValid()) {
        struct timeval tv = { .tv_sec = epochUtc, .tv_usec = 0 };
        settimeofday(&tv, nullptr);
        if (hasDs3231_) {
            writeDs3231Utc(epochUtc);
        }
    }
}

void CydTime::syncSystemClockToRtcIfPresent() {
    if (!hasDs3231_ || !isClockValid()) return;
    writeDs3231Utc(time(nullptr));
}

bool CydTime::isClockValid() const {
    return time(nullptr) >= kMinValidEpoch;
}

bool CydTime::readDs3231Utc(time_t& outEpoch) {
    Wire.beginTransmission(kDs3231Addr);
    Wire.write(0x00);
    if (Wire.endTransmission(false) != 0) return false;
    if (Wire.requestFrom(kDs3231Addr, static_cast<uint8_t>(7)) != 7) return false;

    uint8_t sec  = bcdToDec(Wire.read() & 0x7F);
    uint8_t min  = bcdToDec(Wire.read() & 0x7F);
    uint8_t hour = bcdToDec(Wire.read() & 0x3F);
    Wire.read(); // dow
    uint8_t day  = bcdToDec(Wire.read() & 0x3F);
    uint8_t mon  = bcdToDec(Wire.read() & 0x1F);
    uint16_t yr  = 2000 + bcdToDec(Wire.read());

    if (yr < 2025 || mon < 1 || mon > 12 || day < 1 || day > 31) return false;

    // Convert UTC broken-down date to epoch without local TZ interference
    struct tm t = {};
    t.tm_year = yr - 1900;
    t.tm_mon  = mon - 1;
    t.tm_mday = day;
    t.tm_hour = hour;
    t.tm_min  = min;
    t.tm_sec  = sec;
    // mktime interprets struct tm in local TZ (ICT-7 => UTC+7), so add +7h back to obtain UTC epoch
    outEpoch = mktime(&t) + kBangkokOffsetSec;
    return true;
}

void CydTime::writeDs3231Utc(time_t epochUtc) {
    struct tm utcTm = {};
    gmtime_r(&epochUtc, &utcTm);

    Wire.beginTransmission(kDs3231Addr);
    Wire.write(0x00);
    Wire.write(decToBcd(utcTm.tm_sec));
    Wire.write(decToBcd(utcTm.tm_min));
    Wire.write(decToBcd(utcTm.tm_hour)); // 24h mode
    Wire.write(decToBcd(utcTm.tm_wday == 0 ? 7 : utcTm.tm_wday));
    Wire.write(decToBcd(utcTm.tm_mday));
    Wire.write(decToBcd(utcTm.tm_mon + 1));
    Wire.write(decToBcd((utcTm.tm_year + 1900) % 100));
    Wire.endTransmission();
}

String CydTime::formatDisplayDate(time_t epoch) {
    struct tm lt = {};
    localtime_r(&epoch, &lt);
    char buf[16];
    snprintf(buf, sizeof(buf), "%02d/%02d/%04d", lt.tm_mday, lt.tm_mon + 1, lt.tm_year + 1900);
    return String(buf);
}

String CydTime::formatIsoDate(time_t epoch) {
    struct tm lt = {};
    localtime_r(&epoch, &lt);
    char buf[16];
    snprintf(buf, sizeof(buf), "%04d-%02d-%02d", lt.tm_year + 1900, lt.tm_mon + 1, lt.tm_mday);
    return String(buf);
}

String CydTime::formatTime24Short(time_t epoch) {
    struct tm lt = {};
    localtime_r(&epoch, &lt);
    char buf[8];
    snprintf(buf, sizeof(buf), "%02d:%02d", lt.tm_hour, lt.tm_min);
    return String(buf);
}

String CydTime::formatIsoTime24(time_t epoch) {
    struct tm lt = {};
    localtime_r(&epoch, &lt);
    char buf[12];
    snprintf(buf, sizeof(buf), "%02d:%02d:%02d", lt.tm_hour, lt.tm_min, lt.tm_sec);
    return String(buf);
}

String CydTime::isoDateToDisplay(const String& iso) {
    if (iso.length() < 10) return iso;
    return iso.substring(8, 10) + "/" + iso.substring(5, 7) + "/" + iso.substring(0, 4);
}

time_t CydTime::makeBangkokEpoch(const String& dateIso, const String& timeIso) {
    if (dateIso.length() < 10 || timeIso.length() < 5) return 0;
    struct tm lt = {};
    lt.tm_year = dateIso.substring(0, 4).toInt() - 1900;
    lt.tm_mon  = dateIso.substring(5, 7).toInt() - 1;
    lt.tm_mday = dateIso.substring(8, 10).toInt();
    lt.tm_hour = timeIso.substring(0, 2).toInt();
    lt.tm_min  = timeIso.substring(3, 5).toInt();
    lt.tm_sec  = timeIso.length() >= 8 ? timeIso.substring(6, 8).toInt() : 0;
    return mktime(&lt);
}

int CydTime::isoDayOfWeek(time_t epoch) {
    struct tm lt = {};
    localtime_r(&epoch, &lt);
    return lt.tm_wday == 0 ? 7 : lt.tm_wday; // 1=Mon .. 7=Sun
}

int CydTime::daysBetweenIsoDates(const String& startIso, const String& targetIso) {
    time_t s = makeBangkokEpoch(startIso, "00:00:00");
    time_t t = makeBangkokEpoch(targetIso, "00:00:00");
    return static_cast<int>((t - s) / 86400L);
}

} // namespace grs
