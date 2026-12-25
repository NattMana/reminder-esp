#pragma once

#include "models.h"
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>

namespace grs {

/**
 * Thread-safe persistent storage on ESP32 LittleFS + NVS.
 * Uses atomic temp-file write + rename so power loss or network/sync errors never corrupt local files.
 */
class StorageManager {
public:
    bool begin();

    // ---- NVS Config ----
    DeviceConfig loadConfig();
    void saveConfig(const DeviceConfig& cfg);
    void saveAudioSettings(bool soundEnabled, uint8_t volumePercent);
    void saveLanguage(AppLang lang);
    void saveJwtToken(const String& jwt, time_t expiresAt);
    void saveLastPulledSeq(int64_t seq);

    // ---- Thread-safe In-Memory + LittleFS State ----
    void lock()   { xSemaphoreTakeRecursive(mutex_, portMAX_DELAY); }
    void unlock() { xSemaphoreGiveRecursive(mutex_); }

    const std::vector<ReminderItem>& reminders() const { return reminders_; }
    const std::vector<OccurrenceRecord>& occurrences() const { return occurrences_; }
    const std::vector<HistoryRecord>& history() const { return history_; }
    const std::vector<QueuedAction>& outbox() const { return outbox_; }

    const ReminderItem* findReminder(const String& id) const;
    OccurrenceRecord* findOccurrenceMutable(const String& occId);
    const OccurrenceRecord* findOccurrence(const String& occId) const;

    void upsertReminder(const ReminderItem& item);
    void removeReminder(const String& reminderId);
    bool persistReminders();

    void upsertOccurrence(const OccurrenceRecord& rec);
    bool persistOccurrences();

    void upsertHistory(const HistoryRecord& rec);
    bool persistHistory();

    void enqueueAction(const QueuedAction& act);
    void removeOutboxByIdempotencyKey(const String& key);
    bool persistOutbox();

    void purgeOlderThan60Days(const String& cutoffDateIso);
    void wipeAllUserDataAndUnpair();

private:
    SemaphoreHandle_t mutex_ = nullptr;
    std::vector<ReminderItem> reminders_;
    std::vector<OccurrenceRecord> occurrences_;
    std::vector<HistoryRecord> history_;
    std::vector<QueuedAction> outbox_;

    bool loadRemindersFromFs();
    bool loadOccurrencesFromFs();
    bool loadHistoryFromFs();
    bool loadOutboxFromFs();
    bool atomicWriteJsonFile(const char* finalPath, const String& payload);
};

} // namespace grs
