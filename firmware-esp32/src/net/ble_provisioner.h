#pragma once

#include "../core/storage_manager.h"
#include "../hal/cyd_time.h"
#include <Arduino.h>

namespace grs {

/**
 * NimBLE GATT Provisioning Server (used strictly for initial Wi-Fi SSID/Password provisioning
 * + one-time pairing_token exchange; completely unloaded from DRAM during normal operation).
 *
 * Service UUID:        6e400001-b5a3-f393-e0a9-e50e24dcca9e
 * Command Write UUID:  6e400002-b5a3-f393-e0a9-e50e24dcca9e
 * Status Notify UUID:  6e400003-b5a3-f393-e0a9-e50e24dcca9e
 */
class BleProvisioner {
public:
    void begin(StorageManager* storage, CydTime* timeMgr);
    void poll();
    bool isActive() const { return active_; }

    // Called from NimBLE write callback
    void onChunkReceived(const std::string& chunk);

private:
    StorageManager* storage_ = nullptr;
    CydTime* timeMgr_ = nullptr;
    bool active_ = false;
    String rxBuffer_;
    volatile bool hasCompleteCommand_ = false;

    void processProvisionCommand(const String& jsonLine);
    void notifyStep(const char* step, const char* deviceId = nullptr, const char* err = nullptr);
};

} // namespace grs
