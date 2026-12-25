#include "cloud_sync.h"
#include <ArduinoJson.h>
#include <HTTPClient.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>

namespace grs {

static constexpr uint32_t kPollIntervalMs = 45000; // 45s adaptive delta poll (zero persistent WebSockets)

void CloudSync::begin(
    StorageManager* storage,
    SchedulerEngine* scheduler,
    CydAudio* audio,
    CydTime* timeMgr,
    UiManager* ui
) {
    storage_ = storage;
    scheduler_ = scheduler;
    audio_ = audio;
    timeMgr_ = timeMgr;
    ui_ = ui;
}

void CloudSync::triggerImmediateSync() {
    syncRequested_ = true;
}

void CloudSync::taskLoop() {
    for (;;) {
        DeviceConfig cfg = storage_->loadConfig();
        if (!cfg.isPaired) {
            if (ui_) ui_->setSyncStatus(SyncUiState::OFFLINE);
            vTaskDelay(pdMS_TO_TICKS(2000));
            continue;
        }

        uint32_t nowMs = millis();
        bool due = syncRequested_ || (nowMs - lastAutoSyncMs_ >= kPollIntervalMs) || !storage_->outbox().empty();
        if (!due) {
            vTaskDelay(pdMS_TO_TICKS(400));
            continue;
        }

        syncRequested_ = false;
        lastAutoSyncMs_ = nowMs;

        if (!ensureWifiConnected(cfg)) {
            if (ui_) ui_->setSyncStatus(SyncUiState::OFFLINE);
            vTaskDelay(pdMS_TO_TICKS(3000));
            continue;
        }

        if (ui_) ui_->setSyncStatus(SyncUiState::SYNCING);

        bool ok = ensureValidJwt(cfg);
        if (ok) ok = flushOutboxActions(cfg);
        if (ok) ok = pullIncrementalChanges(cfg);

        if (ui_) {
            ui_->setSyncStatus(ok ? SyncUiState::SYNCED : SyncUiState::FAILED);
        }

        vTaskDelay(pdMS_TO_TICKS(500));
    }
}

bool CloudSync::ensureWifiConnected(const DeviceConfig& cfg) {
    if (WiFi.status() == WL_CONNECTED) {
        if (!ntpStarted_ && timeMgr_) {
            timeMgr_->startNtpSync();
            ntpStarted_ = true;
        }
        return true;
    }

    if (cfg.wifiSsid.length() == 0) return false;

    WiFi.mode(WIFI_STA);
    WiFi.begin(cfg.wifiSsid.c_str(), cfg.wifiPass.c_str());

    uint32_t start = millis();
    while (WiFi.status() != WL_CONNECTED && (millis() - start) < 10000) {
        vTaskDelay(pdMS_TO_TICKS(250));
    }

    if (WiFi.status() == WL_CONNECTED) {
        if (timeMgr_) {
            timeMgr_->startNtpSync();
            ntpStarted_ = true;
            vTaskDelay(pdMS_TO_TICKS(800));
            timeMgr_->syncSystemClockToRtcIfPresent();
        }
        return true;
    }
    return false;
}

bool CloudSync::ensureValidJwt(DeviceConfig& cfg) {
    time_t now = time(nullptr);
    if (cfg.accessJwt.length() > 20 && timeMgr_->isClockValid() && cfg.jwtExpiresAt > (now + 3600)) {
        return true;
    }
    if (cfg.accessJwt.length() > 20 && !timeMgr_->isClockValid()) {
        return true;
    }

    WiFiClientSecure tls;
    tls.setInsecure();
    HTTPClient http;
    if (!http.begin(tls, cfg.supabaseUrl + "/functions/v1/device-token-refresh")) {
        return false;
    }
    http.addHeader("Content-Type", "application/json");
    http.addHeader("apikey", cfg.supabaseAnonKey);

    JsonDocument reqDoc;
    reqDoc["device_id"] = cfg.deviceId;
    reqDoc["device_secret"] = cfg.deviceSecret;
    reqDoc["firmware_version"] = "1.0.0";
    String body;
    serializeJson(reqDoc, body);

    int code = http.POST(body);
    String resp = http.getString();
    http.end();

    if (code == 401) {
        // Unpaired/revoked by account owner -> wipe local reminders and reboot into BLE pairing mode
        JsonDocument errDoc;
        if (!deserializeJson(errDoc, resp) && (errDoc["wipe_local_data"] | false)) {
            storage_->wipeAllUserDataAndUnpair();
            delay(300);
            ESP.restart();
        }
        return false;
    }
    if (code != 200) return false;

    JsonDocument respDoc;
    if (deserializeJson(respDoc, resp)) return false;

    cfg.accessJwt = respDoc["access_jwt"] | "";
    cfg.jwtExpiresAt = static_cast<time_t>(respDoc["expires_at"].as<int64_t>());
    storage_->saveJwtToken(cfg.accessJwt, cfg.jwtExpiresAt);
    return cfg.accessJwt.length() > 20;
}

bool CloudSync::flushOutboxActions(const DeviceConfig& cfg) {
    storage_->lock();
    std::vector<QueuedAction> pending = storage_->outbox();
    storage_->unlock();

    if (pending.empty()) return true;

    WiFiClientSecure tls;
    tls.setInsecure();

    for (const auto& act : pending) {
        HTTPClient http;
        if (!http.begin(tls, cfg.supabaseUrl + "/rest/v1/rpc/occurrence_action")) {
            return false;
        }
        http.addHeader("Content-Type", "application/json");
        http.addHeader("apikey", cfg.supabaseAnonKey);
        http.addHeader("Authorization", "Bearer " + cfg.accessJwt);

        JsonDocument doc;
        doc["p_idempotency_key"] = act.idempotencyKey;
        doc["p_device_id"] = cfg.deviceId;
        doc["p_occurrence_id"] = act.occurrenceId;
        doc["p_reminder_id"] = act.reminderId;
        doc["p_scheduled_date"] = act.scheduledDate;
        doc["p_scheduled_time"] = act.scheduledTime;
        doc["p_action"] = act.actionWire;
        doc["p_snooze_minutes"] = act.snoozeMinutes;

        String payload;
        serializeJson(doc, payload);

        int code = http.POST(payload);
        http.end();

        if (code == 200) {
            storage_->removeOutboxByIdempotencyKey(act.idempotencyKey);
        } else if (code >= 400 && code < 500 && code != 401 && code != 429) {
            // Permanent client error (e.g. parent reminder deleted): drop unrecoverable outbox item so queue doesn't stall
            storage_->removeOutboxByIdempotencyKey(act.idempotencyKey);
        } else {
            return false;
        }
    }
    return true;
}

bool CloudSync::pullIncrementalChanges(DeviceConfig& cfg) {
    int64_t cursor = cfg.lastPulledSeq;
    bool hasMore = false;
    int pages = 0;

    WiFiClientSecure tls;
    tls.setInsecure();

    do {
        HTTPClient http;
        if (!http.begin(tls, cfg.supabaseUrl + "/rest/v1/rpc/sync_pull")) {
            return false;
        }
        http.addHeader("Content-Type", "application/json");
        http.addHeader("apikey", cfg.supabaseAnonKey);
        http.addHeader("Authorization", "Bearer " + cfg.accessJwt);

        JsonDocument reqDoc;
        reqDoc["p_since_seq"] = cursor;
        reqDoc["p_device_id"] = cfg.deviceId;
        reqDoc["p_limit"] = 20; // Compact page size tailored for 520KB SRAM
        reqDoc["p_include_history"] = true;
        String reqBody;
        serializeJson(reqDoc, reqBody);

        int code = http.POST(reqBody);
        String respBody = http.getString();
        http.end();

        if (code != 200) return false;

        JsonDocument doc;
        if (deserializeJson(doc, respBody)) return false;

        int64_t nextSeq = doc["next_since_seq"] | cursor;
        hasMore = doc["has_more"] | false;
        JsonObject changes = doc["changes"].as<JsonObject>();

        bool remChanged = false;
        bool occChanged = false;
        bool histChanged = false;

        storage_->lock();

        // 1. Profile language / grace_minutes
        if (!changes["profile"].isNull()) {
            JsonObject prof = changes["profile"].as<JsonObject>();
            const char* langStr = prof["language"] | nullptr;
            if (langStr) {
                storage_->saveLanguage(strcmp(langStr, "en") == 0 ? AppLang::EN : AppLang::TH);
            }
        }

        // 2. Reminders
        for (JsonObject ro : changes["reminders"].as<JsonArray>()) {
            String id = ro["id"] | "";
            if (id.length() == 0) continue;
            if (!ro["deleted_at"].isNull()) {
                storage_->removeReminder(id);
                remChanged = true;
                continue;
            }

            ReminderItem item;
            item.id = id;
            item.templateType = ro["template_type"] | "STANDARD";
            item.title = ro["title"] | "Reminder";
            item.description = ro["description"] | "";
            String st = ro["status"] | "ENABLED";
            item.enabled = (st == "ENABLED");
            item.completionTracking = ro["completion_tracking"] | true;
            item.repeatEnabled = ro["repeat_notif_enabled"] | false;
            item.repeatIntervalMin = ro["repeat_interval_min"] | 5;
            item.repeatMaxCount = ro["repeat_max_count"] | 3;

            JsonObject sc = ro["schedule"].as<JsonObject>();
            item.frequency = sc["frequency"] | "DAILY";
            item.intervalDays = sc["interval_days"] | 1;
            item.intervalMinutes = sc["interval_minutes"] | 30;
            item.startDate = sc["start_date"] | "2026-01-01";
            item.endDate = sc["end_date"].isNull() ? "" : (sc["end_date"] | "");

            item.daysMask = 0;
            for (JsonVariant dv : sc["days_of_week"].as<JsonArray>()) {
                int dow = dv.as<int>();
                if (dow >= 1 && dow <= 7) item.daysMask |= (1 << dow);
            }
            for (JsonVariant tv : sc["times"].as<JsonArray>()) {
                item.times.push_back(tv.as<String>());
            }
            for (JsonObject cfObj : ro["custom_fields"].as<JsonArray>()) {
                CustomFieldItem cf;
                cf.key = cfObj["field_key"] | "";
                cf.label = cfObj["field_label"] | "";
                cf.value = cfObj["field_value"] | "";
                item.customFields.push_back(cf);
            }

            storage_->upsertReminder(item);
            remChanged = true;
        }

        // 3. Occurrences (Monotonic State Lattice — terminal states from Android immediately dismiss ESP32 alert!)
        for (JsonObject oo : changes["occurrences"].as<JsonArray>()) {
            String oid = oo["id"] | "";
            if (oid.length() == 0) continue;

            OccurrenceRecord rec;
            const OccurrenceRecord* prev = storage_->findOccurrence(oid);
            if (prev) rec = *prev;

            rec.id = oid;
            rec.reminderId = oo["reminder_id"] | "";
            rec.scheduledDate = oo["scheduled_date"] | "";
            rec.scheduledTime = oo["scheduled_time"] | "";
            rec.scheduledEpoch = CydTime::makeBangkokEpoch(rec.scheduledDate, rec.scheduledTime);

            OccState remoteSt = occStateFromWire(oo["state"] | "PENDING");
            rec.state = prev ? resolveStateTransition(prev->state, remoteSt) : remoteSt;
            uint8_t remSnooze = oo["snooze_count"] | 0;
            if (remSnooze > rec.snoozeCount) rec.snoozeCount = remSnooze;
            if (rec.state == OccState::SNOOZED && rec.effectiveEpoch <= rec.scheduledEpoch) {
                rec.effectiveEpoch = time(nullptr) + 600L;
            } else if (rec.effectiveEpoch == 0) {
                rec.effectiveEpoch = rec.scheduledEpoch;
            }

            storage_->upsertOccurrence(rec);
            occChanged = true;
        }

        // 4. History
        for (JsonObject ho : changes["history"].as<JsonArray>()) {
            HistoryRecord hr;
            hr.occurrenceId = ho["occurrence_id"] | "";
            hr.reminderTitle = ho["reminder_title"] | "Reminder";
            hr.dateIso = ho["notification_date"] | "";
            hr.timeIso = ho["notification_time"] | "";
            hr.finalStatus = occStateFromWire(ho["final_status"] | "TRIGGERED");
            hr.actedEpoch = time(nullptr);
            storage_->upsertHistory(hr);
            histChanged = true;
        }

        if (remChanged) storage_->persistReminders();
        if (occChanged) storage_->persistOccurrences();
        if (histChanged) storage_->persistHistory();

        bool anyStillAlerting = false;
        for (const auto& o : storage_->occurrences()) {
            if (o.state == OccState::TRIGGERED) {
                anyStillAlerting = true;
                break;
            }
        }
        storage_->unlock();

        if (!anyStillAlerting && audio_) {
            audio_->stopAlertAcousticWindow();
        }

        if (nextSeq > cursor) {
            cursor = nextSeq;
            cfg.lastPulledSeq = cursor;
            storage_->saveLastPulledSeq(cursor);
        }
        pages++;
    } while (hasMore && pages < 25);

    return true;
}

} // namespace grs
