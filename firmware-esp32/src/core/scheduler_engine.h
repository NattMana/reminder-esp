#pragma once

#include "models.h"
#include "storage_manager.h"
#include "../hal/cyd_audio.h"
#include "../hal/cyd_time.h"

namespace grs {

struct NextUpcomingInfo {
    bool valid = false;
    String title;
    String timeShort; // "HH:MM"
    String dateDisplay;
    uint16_t todayTotal = 0;
    uint16_t todayDone = 0;
};

/**
 * Deterministic Core 1 Offline Reminder Scheduler.
 * Completely decoupled from LVGL rendering and Phase 2 Virtual Pet animations so UI work
 * never delays alert firing or the 5-second audio chime cadence.
 */
class SchedulerEngine {
public:
    void begin(StorageManager* storage, CydAudio* audio, CydTime* timeMgr);

    // Invoked every 1 second from high-priority Core 1 SchedulerTask
    void tick1Hz();

    // User action from Full-Screen Alert (thread-safe; enqueues outbox action & wakes CloudSync)
    void applyUserAction(const String& occurrenceId, AlertAction action);

    // Returns true if UI needs to refresh or mount/unmount Full-Screen Alert
    bool consumeUiDirtyFlag();

    std::vector<OccurrenceRecord> getActiveTriggeredOccurrences();
    NextUpcomingInfo computeDashboardSummary();

    static bool reminderMatchesDate(const ReminderItem& r, const String& dateIso, time_t dayEpoch);

private:
    StorageManager* storage_ = nullptr;
    CydAudio* audio_ = nullptr;
    CydTime* timeMgr_ = nullptr;
    volatile bool uiDirty_ = true;
    String lastPurgeDateIso_;

    void evaluateDayOccurrences(
        const ReminderItem& r,
        const String& dateIso,
        time_t nowEpoch,
        uint16_t graceMin,
        bool& anyNewlyTriggered
    );
};

} // namespace grs
