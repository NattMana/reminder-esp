#include "ble_provisioner.h"
#include <ArduinoJson.h>
#include <HTTPClient.h>
#include <NimBLEDevice.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>

namespace grs {

static const char* kServiceUuid    = "6e400001-b5a3-f393-e0a9-e50e24dcca9e";
static const char* kCharCmdUuid    = "6e400002-b5a3-f393-e0a9-e50e24dcca9e";
static const char* kCharStatusUuid = "6e400003-b5a3-f393-e0a9-e50e24dcca9e";

static NimBLECharacteristic* sStatusChar = nullptr;

class CmdCharCallbacks : public NimBLECharacteristicCallbacks {
public:
    explicit CmdCharCallbacks(BleProvisioner* owner) : owner_(owner) {}

    void onWrite(NimBLECharacteristic* pCharacteristic) override {
        owner_->onChunkReceived(pCharacteristic->getValue());
    }

private:
    BleProvisioner* owner_;
};

void BleProvisioner::begin(StorageManager* storage, CydTime* timeMgr) {
    storage_ = storage;
    timeMgr_ = timeMgr;
    if (active_) return;

    uint64_t chipId = ESP.getEfuseMac();
    char advName[24];
    snprintf(advName, sizeof(advName), "GRS-CYD-%04X", static_cast<unsigned>(chipId & 0xFFFF));

    NimBLEDevice::init(advName);
    NimBLEDevice::setMTU(256);

    NimBLEServer* server = NimBLEDevice::createServer();
    NimBLEService* svc = server->createService(kServiceUuid);

    NimBLECharacteristic* cmdChar = svc->createCharacteristic(
        kCharCmdUuid,
        NIMBLE_PROPERTY::WRITE
    );
    cmdChar->setCallbacks(new CmdCharCallbacks(this));

    sStatusChar = svc->createCharacteristic(
        kCharStatusUuid,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY
    );
    sStatusChar->setValue("{\"step\":\"IDLE\"}");

    svc->start();

    NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
    adv->addServiceUUID(kServiceUuid);
    adv->setScanResponse(true);
    adv->start();

    active_ = true;
    Serial.printf("[BLE] Provisioning active as %s (free heap=%u)\n", advName, ESP.getFreeHeap());
}

void BleProvisioner::onChunkReceived(const std::string& chunk) {
    if (hasCompleteCommand_) return;
    rxBuffer_ += String(chunk.c_str());
    if (rxBuffer_.indexOf('\n') >= 0) {
        hasCompleteCommand_ = true;
    } else if (rxBuffer_.length() > 2048) {
        rxBuffer_ = "";
    }
}

void BleProvisioner::poll() {
    if (!active_ || !hasCompleteCommand_) return;
    String cmd = rxBuffer_;
    rxBuffer_ = "";
    hasCompleteCommand_ = false;
    cmd.trim();
    if (cmd.length() > 0) {
        processProvisionCommand(cmd);
    }
}

void BleProvisioner::notifyStep(const char* step, const char* deviceId, const char* err) {
    if (!sStatusChar) return;
    JsonDocument doc;
    doc["step"] = step;
    if (deviceId) doc["device_id"] = deviceId;
    if (err) doc["err"] = err;
    String payload;
    serializeJson(doc, payload);
    sStatusChar->setValue(std::string(payload.c_str()));
    sStatusChar->notify();
}

void BleProvisioner::processProvisionCommand(const String& jsonLine) {
    JsonDocument doc;
    if (deserializeJson(doc, jsonLine)) {
        notifyStep("PAIR_FAIL", nullptr, "INVALID_JSON");
        return;
    }

    String ssid     = doc["ssid"] | "";
    String pass     = doc["pass"] | "";
    String pairTok  = doc["pair_tok"] | "";
    String apiUrl   = doc["api_url"] | "";
    String anonKey  = doc["anon_key"] | "";
    int64_t epoch   = doc["epoch"] | 0;
    String langCode = doc["lang"] | "th";

    if (ssid.length() == 0 || pairTok.length() == 0 || apiUrl.length() == 0 || anonKey.length() == 0) {
        notifyStep("PAIR_FAIL", nullptr, "MISSING_FIELDS");
        return;
    }

    if (timeMgr_ && epoch > 1735689600) {
        timeMgr_->seedEpochIfInvalid(static_cast<time_t>(epoch));
    }

    // 1. Connect to 2.4GHz Wi-Fi
    notifyStep("WIFI_CONNECTING");
    WiFi.mode(WIFI_STA);
    WiFi.disconnect(true);
    delay(100);
    WiFi.begin(ssid.c_str(), pass.c_str());

    uint32_t startMs = millis();
    while (WiFi.status() != WL_CONNECTED && (millis() - startMs) < 18000) {
        delay(250);
    }

    if (WiFi.status() != WL_CONNECTED) {
        notifyStep("WIFI_FAIL", nullptr, "WIFI_CONNECT_TIMEOUT");
        return;
    }

    if (timeMgr_) {
        timeMgr_->startNtpSync();
    }

    // 2. Exchange one-time pairing_token for revocable device_secret + 24h access_jwt
    notifyStep("PAIRING_CLOUD");

    String cleanUrl = apiUrl;
    if (cleanUrl.endsWith("/")) cleanUrl.remove(cleanUrl.length() - 1);

    char hwUid[24];
    snprintf(hwUid, sizeof(hwUid), "CYD-%012llX", static_cast<unsigned long long>(ESP.getEfuseMac()));

    JsonDocument reqDoc;
    reqDoc["pairing_token"] = pairTok;
    reqDoc["hardware_uid"] = hwUid;
    reqDoc["device_name"] = "ESP32-2432S028R";
    reqDoc["firmware_version"] = "1.0.0";
    String reqBody;
    serializeJson(reqDoc, reqBody);

    WiFiClientSecure tlsClient;
    tlsClient.setInsecure(); // Provisioning bootstrap; ongoing sync runs over HTTPS endpoint bound to user account
    HTTPClient http;
    if (!http.begin(tlsClient, cleanUrl + "/functions/v1/device-pair-complete")) {
        notifyStep("PAIR_FAIL", nullptr, "HTTP_BEGIN_FAILED");
        return;
    }
    http.addHeader("Content-Type", "application/json");
    http.addHeader("apikey", anonKey);

    int code = http.POST(reqBody);
    String respBody = http.getString();
    http.end();

    if (code != 200) {
        notifyStep("PAIR_FAIL", nullptr, ("HTTP_" + String(code)).c_str());
        return;
    }

    JsonDocument respDoc;
    if (deserializeJson(respDoc, respBody)) {
        notifyStep("PAIR_FAIL", nullptr, "BAD_PAIR_RESPONSE");
        return;
    }

    DeviceConfig cfg = storage_->loadConfig();
    cfg.isPaired        = true;
    cfg.wifiSsid        = ssid;
    cfg.wifiPass        = pass;
    cfg.supabaseUrl     = cleanUrl;
    cfg.supabaseAnonKey = anonKey;
    cfg.deviceId        = respDoc["device_id"] | "";
    cfg.deviceSecret    = respDoc["device_secret"] | "";
    cfg.accessJwt       = respDoc["access_jwt"] | "";
    cfg.jwtExpiresAt    = static_cast<time_t>(respDoc["expires_at"].as<int64_t>());
    cfg.lastPulledSeq   = 0;
    cfg.language        = (langCode == "en") ? AppLang::EN : AppLang::TH;

    storage_->saveConfig(cfg);
    notifyStep("PAIRED_OK", cfg.deviceId.c_str(), nullptr);

    // Give BLE stack 1.2s to flush PAIRED_OK GATT notification to Android, then reboot cleanly
    // into pure Wi-Fi mode (releasing ~65KB of BT controller DRAM permanently!).
    delay(1200);
    NimBLEDevice::deinit(true);
    ESP.restart();
}

} // namespace grs
