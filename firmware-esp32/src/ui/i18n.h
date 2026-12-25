#pragma once

#include "../core/models.h"

namespace grs {

struct UiStrings {
    const char* navHome;
    const char* navList;
    const char* navHistory;
    const char* navSettings;

    const char* syncOffline;
    const char* syncSyncing;
    const char* syncSynced;
    const char* syncFailed;

    const char* todayProgressFmt;
    const char* nextReminderPrefix;
    const char* noUpcoming;
    const char* unpairedNotice;

    const char* btnBack;
    const char* btnCompleted;
    const char* btnSnooze;
    const char* btnDismiss;
    const char* btnDismissToday;

    const char* alertHeaderFmt;
    const char* lateBadge;

    const char* lblSound;
    const char* lblVolume;
    const char* lblLanguage;
    const char* btnManualSync;
    const char* btnRepairBle;
    const char* lblPairedOk;
    const char* lblUnpaired;
};

inline const UiStrings& tr(AppLang lang) {
    static const UiStrings kTh = {
        "หน้าหลัก", "รายการ", "ประวัติ", "ตั้งค่า",
        "ออฟไลน์", "กำลังซิงก์", "ซิงก์แล้ว", "ล้มเหลว",
        "วันนี้: เสร็จ %u / %u รายการ",
        "ถัดไป: ",
        "ไม่มีรายการแจ้งเตือนถัดไป",
        "โหมดจับคู่ BLE: เปิดแอป Android เพื่อตั้งค่า Wi-Fi",
        "< กลับ", "เสร็จสิ้น", "เลื่อน+10น.", "ปิด", "ปิดวันนี้",
        "แจ้งเตือน (%u รายการ)", "[ย้อนหลัง] ",
        "เสียงแจ้งเตือน", "ระดับเสียง", "ภาษา: ไทย",
        "ซิงก์ข้อมูลทันที", "ตั้งค่า Wi-Fi / จับคู่ BLE",
        "สถานะ: จับคู่แล้ว", "สถานะ: รอจับคู่ BLE"
    };

    static const UiStrings kEn = {
        "Home", "List", "History", "Settings",
        "Offline", "Syncing", "Synced", "Failed",
        "Today: %u / %u Done",
        "Next: ",
        "No upcoming reminders",
        "BLE Pairing Mode: Use Android app to setup Wi-Fi",
        "< Back", "Completed", "Snooze+10m", "Dismiss", "Skip Today",
        "ACTIVE ALERTS (%u)", "[LATE] ",
        "Alert Sound", "Volume", "Language: EN",
        "Sync Now", "Wi-Fi / Re-pair BLE",
        "Status: Paired", "Status: Unpaired (BLE)"
    };

    return (lang == AppLang::TH) ? kTh : kEn;
}

inline const char* stateLabel(OccState s, AppLang lang) {
    const bool th = (lang == AppLang::TH);
    switch (s) {
        case OccState::PENDING:         return th ? "รอเตือน" : "Pending";
        case OccState::TRIGGERED:       return th ? "กำลังเตือน" : "Alerting";
        case OccState::SNOOZED:         return th ? "เลื่อนเวลา" : "Snoozed";
        case OccState::MISSED:          return th ? "พลาดเตือน" : "Missed";
        case OccState::DISMISSED:       return th ? "ปิดเตือน" : "Dismissed";
        case OccState::DISMISSED_TODAY: return th ? "ปิดวันนี้" : "Skipped Today";
        case OccState::COMPLETED:       return th ? "เสร็จสิ้น" : "Completed";
    }
    return "";
}

} // namespace grs
