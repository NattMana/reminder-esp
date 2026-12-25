#include <Arduino.h>
#include <esp_bt.h>
#include "core/scheduler_engine.h"
#include "core/storage_manager.h"
#include "core/uuid_v5.h"
#include "hal/cyd_audio.h"
#include "hal/cyd_display.h"
#include "hal/cyd_time.h"
#include "net/ble_provisioner.h"
#include "net/cloud_sync.h"
#include "ui/ui_manager.h"

namespace {

grs::CydDisplay      gDisplay;
grs::CydAudio        gAudio;
grs::CydTime         gTime;
grs::StorageManager  gStorage;
grs::SchedulerEngine gScheduler;
grs::UiManager       gUi;
grs::BleProvisioner  gBle;
grs::CloudSync       gCloudSync;

volatile bool gEnterBleModeRequested = false;

// Core 1 High-Priority Task: Deterministic 1 Hz Schedule Evaluator + 5s Audio Chime Ticker
void schedulerTaskFn(void* /*param*/) {
    uint32_t last1HzMs = 0;
    for (;;) {
        uint32_t nowMs = millis();
        if (nowMs - last1HzMs >= 1000) {
            last1HzMs = nowMs;
            gScheduler.tick1Hz();
        }
        gAudio.tick();
        vTaskDelay(pdMS_TO_TICKS(50));
    }
}

// Core 0 Background Task: Wi-Fi + HTTPS PostgREST RPC Delta Sync (Active only when paired)
void cloudSyncTaskFn(void* /*param*/) {
    gCloudSync.taskLoop();
}

} // namespace

void setup() {
    Serial.begin(115200);
    delay(100);
    Serial.println("\n=== General Reminder System V1 (ESP32-2432S028R CYD) ===");

    // 1. Self-test deterministic UUIDv5 cross-platform parity vector
    String testVec = grs::computeOccurrenceUuidV5(
        "8e5f2c1a-4b7d-4e9a-9c12-3f6a8b2d1e04",
        "2026-12-25",
        "08:00:00"
    );
    Serial.printf("[SelfTest] UUIDv5 = %s (expect 6050eb9b-7321-5aa1-96e0-e3cb7f847c83)\n", testVec.c_str());

    // 2. Mount LittleFS + load NVS configuration
    gStorage.begin();
    grs::DeviceConfig cfg = gStorage.loadConfig();

    // 3. Memory optimization: if already paired, release Classic BT + BLE controller RAM (~65KB DRAM)
    if (cfg.isPaired) {
        esp_bt_controller_mem_release(ESP_BT_MODE_BTDM);
        Serial.printf("[Mem] Released BT/BLE RAM; free DRAM heap = %u bytes\n", ESP.getFreeHeap());
    } else {
        esp_bt_controller_mem_release(ESP_BT_MODE_CLASSIC_BT);
    }

    // 4. Initialize Time (Asia/Bangkok + optional DS3231 on CN1 SDA=27, SCL=22), Audio (GPIO 26), Display & Touch
    gTime.begin();
    gAudio.begin(cfg.soundEnabled, cfg.volumePercent);
    gDisplay.begin();

    // 5. Initialize Core 1 Scheduler & 6-Screen LVGL UI
    gScheduler.begin(&gStorage, &gAudio, &gTime);
    gCloudSync.begin(&gStorage, &gScheduler, &gAudio, &gTime, &gUi);

    gUi.begin(
        &gStorage,
        &gScheduler,
        &gAudio,
        &gTime,
        /*onManualSyncReq=*/[]() { gCloudSync.triggerImmediateSync(); },
        /*onRepairBleReq=*/[]() { gEnterBleModeRequested = true; }
    );

    // 6. Start Core 1 Deterministic Scheduler Task (Priority 4 > UI Priority 1)
    xTaskCreatePinnedToCore(
        schedulerTaskFn,
        "SchedulerTask",
        6144,
        nullptr,
        4,
        nullptr,
        1
    );

    // 7. Start either BLE Provisioning Mode (when unpaired) or Core 0 Wi-Fi Cloud Sync Task (when paired)
    if (!cfg.isPaired) {
        gBle.begin(&gStorage, &gTime);
    } else {
        xTaskCreatePinnedToCore(
            cloudSyncTaskFn,
            "CloudSyncTask",
            10240,
            nullptr,
            2,
            nullptr,
            0
        );
    }

    Serial.printf("[Boot] Setup complete. Free heap = %u bytes, largest block = %u bytes\n",
                  ESP.getFreeHeap(), ESP.getMaxAllocHeap());
}

void loop() {
    if (gEnterBleModeRequested) {
        gEnterBleModeRequested = false;
        // Mark unpaired for Wi-Fi/BLE re-provisioning while preserving local reminders until re-bound,
        // and reboot cleanly so NimBLE initializes with fresh controller memory.
        grs::DeviceConfig cfg = gStorage.loadConfig();
        cfg.isPaired = false;
        gStorage.saveConfig(cfg);
        delay(150);
        ESP.restart();
    }

    if (gBle.isActive()) {
        gBle.poll();
    }

    gUi.tickUi();
    vTaskDelay(pdMS_TO_TICKS(10));
}
