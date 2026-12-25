#pragma once

#include "../core/scheduler_engine.h"
#include "../core/storage_manager.h"
#include "../hal/cyd_audio.h"
#include "../hal/cyd_time.h"
#include "../ui/ui_manager.h"
#include <Arduino.h>

namespace grs {

/**
 * Core 0 Wi-Fi & HTTPS PostgREST RPC Sync Engine.
 * - Serializes all TLS requests through one task so heap usage stays bounded (<50 KB transient).
 * - Refreshes 24h device JWT via `/functions/v1/device-token-refresh`.
 * - Wipes user data cleanly if server returns 401 `DEVICE_REVOKED`.
 * - Flushes `/outbox.json` via `occurrence_action` and pulls deltas via `sync_pull` (batch limit 20).
 */
class CloudSync {
public:
    void begin(
        StorageManager* storage,
        SchedulerEngine* scheduler,
        CydAudio* audio,
        CydTime* timeMgr,
        UiManager* ui
    );

    void triggerImmediateSync();

    // Runs inside dedicated Core 0 FreeRTOS task
    void taskLoop();

private:
    StorageManager* storage_ = nullptr;
    SchedulerEngine* scheduler_ = nullptr;
    CydAudio* audio_ = nullptr;
    CydTime* timeMgr_ = nullptr;
    UiManager* ui_ = nullptr;

    volatile bool syncRequested_ = true;
    uint32_t lastAutoSyncMs_ = 0;
    bool ntpStarted_ = false;

    bool ensureWifiConnected(const DeviceConfig& cfg);
    bool ensureValidJwt(DeviceConfig& cfg);
    bool flushOutboxActions(const DeviceConfig& cfg);
    bool pullIncrementalChanges(DeviceConfig& cfg);
};

} // namespace grs
