#include "storage_manager.h"
#include <ArduinoJson.h>
#include <LittleFS.h>
#include <Preferences.h>

namespace grs {

static const char* kNvsNs         = "grs_cfg";
static const char* kFileReminders = "/reminders.json";
static const char* kFileOccs      = "/occurrences.json";
static const char* kFileHistory   = "/history.json";
static const char* kFileOutbox    = "/outbox.json";

static constexpr size_t kMaxHistoryItems    = 30;
static constexpr size_t kMaxOccurrenceItems = 240;
static constexpr size_t kMaxOutboxItems     = 120;

bool StorageManager::begin() {
    if (!mutex_) {
        mutex_ = xSemaphoreCreateRecursiveMutex();
    }
    if (!LittleFS.begin(true)) {
        Serial.println("[Storage] LittleFS mount failed!");
        return false;
    }
    lock();
    loadRemindersFromFs();
    loadOccurrencesFromFs();
    loadHistoryFromFs();
    loadOutboxFromFs();
    unlock();
    return true;
}

DeviceConfig StorageManager::loadConfig() {
    lock();
    Preferences prefs;
    prefs.begin(kNvsNs, true);
    DeviceConfig cfg;
    cfg.isPaired        = prefs.getBool("paired", false);
    cfg.wifiSsid        = prefs.getString("ssid", "");
    cfg.wifiPass        = prefs.getString("wpass", "");
    cfg.supabaseUrl     = prefs.getString("url", "");
    cfg.supabaseAnonKey = prefs.getString("anon", "");
    cfg.deviceId        = prefs.getString("dev_id", "");
    cfg.deviceSecret    = prefs.getString("dev_sec", "");
    cfg.accessJwt       = prefs.getString("jwt", "");
    cfg.jwtExpiresAt    = static_cast<time_t>(prefs.getLong64("jwt_exp", 0));
    cfg.lastPulledSeq   = prefs.getLong64("seq", 0);
    cfg.language        = prefs.getUChar("lang", 0) == 1 ? AppLang::EN : AppLang::TH;
    cfg.soundEnabled    = prefs.getBool("snd_on", true);
    cfg.volumePercent   = prefs.getUChar("vol_pct", 75);
    cfg.graceMinutes    = prefs.getUShort("grace_m", 60);
    prefs.end();
    unlock();
    return cfg;
}

void StorageManager::saveConfig(const DeviceConfig& cfg) {
    lock();
    Preferences prefs;
    prefs.begin(kNvsNs, false);
    prefs.putBool("paired", cfg.isPaired);
    prefs.putString("ssid", cfg.wifiSsid);
    prefs.putString("wpass", cfg.wifiPass);
    prefs.putString("url", cfg.supabaseUrl);
    prefs.putString("anon", cfg.supabaseAnonKey);
    prefs.putString("dev_id", cfg.deviceId);
    prefs.putString("dev_sec", cfg.deviceSecret);
    prefs.putString("jwt", cfg.accessJwt);
    prefs.putLong64("jwt_exp", static_cast<int64_t>(cfg.jwtExpiresAt));
    prefs.putLong64("seq", cfg.lastPulledSeq);
    prefs.putUChar("lang", cfg.language == AppLang::EN ? 1 : 0);
    prefs.putBool("snd_on", cfg.soundEnabled);
    prefs.putUChar("vol_pct", cfg.volumePercent);
    prefs.putUShort("grace_m", cfg.graceMinutes);
    prefs.end();
    unlock();
}

void StorageManager::saveAudioSettings(bool soundEnabled, uint8_t volumePercent) {
    lock();
    Preferences prefs;
    prefs.begin(kNvsNs, false);
    prefs.putBool("snd_on", soundEnabled);
    prefs.putUChar("vol_pct", volumePercent > 100 ? 100 : volumePercent);
    prefs.end();
    unlock();
}

void StorageManager::saveLanguage(AppLang lang) {
    lock();
    Preferences prefs;
    prefs.begin(kNvsNs, false);
    prefs.putUChar("lang", lang == AppLang::EN ? 1 : 0);
    prefs.end();
    unlock();
}

void StorageManager::saveJwtToken(const String& jwt, time_t expiresAt) {
    lock();
    Preferences prefs;
    prefs.begin(kNvsNs, false);
    prefs.putString("jwt", jwt);
    prefs.putLong64("jwt_exp", static_cast<int64_t>(expiresAt));
    prefs.end();
    unlock();
}

void StorageManager::saveLastPulledSeq(int64_t seq) {
    lock();
    Preferences prefs;
    prefs.begin(kNvsNs, false);
    prefs.putLong64("seq", seq);
    prefs.end();
    unlock();
}

const ReminderItem* StorageManager::findReminder(const String& id) const {
    for (const auto& r : reminders_) {
        if (r.id == id) return &r;
    }
    return nullptr;
}

OccurrenceRecord* StorageManager::findOccurrenceMutable(const String& occId) {
    for (auto& o : occurrences_) {
        if (o.id == occId) return &o;
    }
    return nullptr;
}

const OccurrenceRecord* StorageManager::findOccurrence(const String& occId) const {
    for (const auto& o : occurrences_) {
        if (o.id == occId) return &o;
    }
    return nullptr;
}

void StorageManager::upsertReminder(const ReminderItem& item) {
    lock();
    for (auto& r : reminders_) {
        if (r.id == item.id) {
            r = item;
            unlock();
            return;
        }
    }
    reminders_.push_back(item);
    unlock();
}

void StorageManager::removeReminder(const String& reminderId) {
    lock();
    for (auto it = reminders_.begin(); it != reminders_.end(); ++it) {
        if (it->id == reminderId) {
            reminders_.erase(it);
            break;
        }
    }
    unlock();
}

void StorageManager::upsertOccurrence(const OccurrenceRecord& rec) {
    lock();
    for (auto& o : occurrences_) {
        if (o.id == rec.id) {
            OccState merged = resolveStateTransition(o.state, rec.state);
            o = rec;
            o.state = merged;
            unlock();
            return;
        }
    }
    if (occurrences_.size() >= kMaxOccurrenceItems) {
        // Evict oldest terminal occurrence if full
        for (auto it = occurrences_.begin(); it != occurrences_.end(); ++it) {
            if (isTerminalState(it->state) || it->state == OccState::MISSED) {
                occurrences_.erase(it);
                break;
            }
        }
    }
    occurrences_.push_back(rec);
    unlock();
}

void StorageManager::upsertHistory(const HistoryRecord& rec) {
    lock();
    for (auto& h : history_) {
        if (rec.occurrenceId.length() > 0 && h.occurrenceId == rec.occurrenceId) {
            h.finalStatus = resolveStateTransition(h.finalStatus, rec.finalStatus);
            h.actedEpoch = rec.actedEpoch;
            h.reminderTitle = rec.reminderTitle;
            unlock();
            return;
        }
    }
    history_.insert(history_.begin(), rec);
    if (history_.size() > kMaxHistoryItems) {
        history_.resize(kMaxHistoryItems);
    }
    unlock();
}

void StorageManager::enqueueAction(const QueuedAction& act) {
    lock();
    if (outbox_.size() >= kMaxOutboxItems) {
        outbox_.erase(outbox_.begin());
    }
    outbox_.push_back(act);
    persistOutbox();
    unlock();
}

void StorageManager::removeOutboxByIdempotencyKey(const String& key) {
    lock();
    for (auto it = outbox_.begin(); it != outbox_.end(); ++it) {
        if (it->idempotencyKey == key) {
            outbox_.erase(it);
            break;
        }
    }
    persistOutbox();
    unlock();
}

void StorageManager::purgeOlderThan60Days(const String& cutoffDateIso) {
    if (cutoffDateIso.length() != 10) return;
    lock();
    bool changedOcc = false;
    for (auto it = occurrences_.begin(); it != occurrences_.end();) {
        if (it->scheduledDate < cutoffDateIso) {
            it = occurrences_.erase(it);
            changedOcc = true;
        } else {
            ++it;
        }
    }
    bool changedHist = false;
    for (auto it = history_.begin(); it != history_.end();) {
        if (it->dateIso < cutoffDateIso) {
            it = history_.erase(it);
            changedHist = true;
        } else {
            ++it;
        }
    }
    if (changedOcc) persistOccurrences();
    if (changedHist) persistHistory();
    unlock();
}

void StorageManager::wipeAllUserDataAndUnpair() {
    lock();
    reminders_.clear();
    occurrences_.clear();
    history_.clear();
    outbox_.clear();
    LittleFS.remove(kFileReminders);
    LittleFS.remove(kFileOccs);
    LittleFS.remove(kFileHistory);
    LittleFS.remove(kFileOutbox);

    DeviceConfig cur = loadConfig();
    DeviceConfig wiped;
    wiped.isPaired = false;
    wiped.language = cur.language;
    wiped.soundEnabled = cur.soundEnabled;
    wiped.volumePercent = cur.volumePercent;
    saveConfig(wiped);
    unlock();
}

bool StorageManager::atomicWriteJsonFile(const char* finalPath, const String& payload) {
    String tmpPath = String(finalPath) + ".tmp";
    File f = LittleFS.open(tmpPath, "w");
    if (!f) return false;
    size_t written = f.print(payload);
    f.flush();
    f.close();
    if (written != payload.length()) {
        LittleFS.remove(tmpPath);
        return false;
    }
    LittleFS.remove(finalPath);
    return LittleFS.rename(tmpPath, finalPath);
}

bool StorageManager::persistReminders() {
    lock();
    JsonDocument doc;
    JsonArray arr = doc.to<JsonArray>();
    for (const auto& r : reminders_) {
        JsonObject o = arr.add<JsonObject>();
        o["id"] = r.id;
        o["tpl"] = r.templateType;
        o["t"] = r.title;
        o["d"] = r.description;
        o["en"] = r.enabled;
        o["ct"] = r.completionTracking;
        o["rp"] = r.repeatEnabled;
        o["ri"] = r.repeatIntervalMin;
        o["rm"] = r.repeatMaxCount;
        o["fq"] = r.frequency;
        o["dm"] = r.daysMask;
        o["iv"] = r.intervalDays;
        o["im"] = r.intervalMinutes;
        o["sd"] = r.startDate;
        o["ed"] = r.endDate;
        JsonArray ta = o["tm"].to<JsonArray>();
        for (const auto& tm : r.times) ta.add(tm);
        JsonArray fa = o["cf"].to<JsonArray>();
        for (const auto& cf : r.customFields) {
            JsonObject fo = fa.add<JsonObject>();
            fo["k"] = cf.key;
            fo["l"] = cf.label;
            fo["v"] = cf.value;
        }
    }
    String out;
    serializeJson(doc, out);
    bool ok = atomicWriteJsonFile(kFileReminders, out);
    unlock();
    return ok;
}

bool StorageManager::loadRemindersFromFs() {
    reminders_.clear();
    if (!LittleFS.exists(kFileReminders)) return true;
    File f = LittleFS.open(kFileReminders, "r");
    if (!f) return false;
    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, f);
    f.close();
    if (err) return false;
    for (JsonObject o : doc.as<JsonArray>()) {
        ReminderItem r;
        r.id = o["id"] | "";
        r.templateType = o["tpl"] | "STANDARD";
        r.title = o["t"] | "";
        r.description = o["d"] | "";
        r.enabled = o["en"] | true;
        r.completionTracking = o["ct"] | true;
        r.repeatEnabled = o["rp"] | false;
        r.repeatIntervalMin = o["ri"] | 5;
        r.repeatMaxCount = o["rm"] | 3;
        r.frequency = o["fq"] | "DAILY";
        r.daysMask = o["dm"] | 0;
        r.intervalDays = o["iv"] | 1;
        r.intervalMinutes = o["im"] | 30;
        r.startDate = o["sd"] | "2026-01-01";
        r.endDate = o["ed"] | "";
        for (JsonVariant tv : o["tm"].as<JsonArray>()) {
            r.times.push_back(tv.as<String>());
        }
        for (JsonObject fo : o["cf"].as<JsonArray>()) {
            CustomFieldItem cf;
            cf.key = fo["k"] | "";
            cf.label = fo["l"] | "";
            cf.value = fo["v"] | "";
            r.customFields.push_back(cf);
        }
        if (r.id.length() > 0) reminders_.push_back(r);
    }
    return true;
}

bool StorageManager::persistOccurrences() {
    lock();
    JsonDocument doc;
    JsonArray arr = doc.to<JsonArray>();
    for (const auto& oc : occurrences_) {
        JsonObject o = arr.add<JsonObject>();
        o["id"] = oc.id;
        o["rid"] = oc.reminderId;
        o["sd"] = oc.scheduledDate;
        o["st"] = oc.scheduledTime;
        o["se"] = static_cast<int64_t>(oc.scheduledEpoch);
        o["ee"] = static_cast<int64_t>(oc.effectiveEpoch);
        o["s"] = occStateToWire(oc.state);
        o["sc"] = oc.snoozeCount;
        o["rc"] = oc.repeatFiredCount;
        o["lt"] = oc.isLate;
        o["ae"] = static_cast<int64_t>(oc.actedEpoch);
    }
    String out;
    serializeJson(doc, out);
    bool ok = atomicWriteJsonFile(kFileOccs, out);
    unlock();
    return ok;
}

bool StorageManager::loadOccurrencesFromFs() {
    occurrences_.clear();
    if (!LittleFS.exists(kFileOccs)) return true;
    File f = LittleFS.open(kFileOccs, "r");
    if (!f) return false;
    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, f);
    f.close();
    if (err) return false;
    for (JsonObject o : doc.as<JsonArray>()) {
        OccurrenceRecord oc;
        oc.id = o["id"] | "";
        oc.reminderId = o["rid"] | "";
        oc.scheduledDate = o["sd"] | "";
        oc.scheduledTime = o["st"] | "";
        oc.scheduledEpoch = static_cast<time_t>(o["se"].as<int64_t>());
        oc.effectiveEpoch = static_cast<time_t>(o["ee"].as<int64_t>());
        oc.state = occStateFromWire(o["s"] | "PENDING");
        oc.snoozeCount = o["sc"] | 0;
        oc.repeatFiredCount = o["rc"] | 0;
        oc.isLate = o["lt"] | false;
        oc.actedEpoch = static_cast<time_t>(o["ae"].as<int64_t>());
        if (oc.id.length() > 0) occurrences_.push_back(oc);
    }
    return true;
}

bool StorageManager::persistHistory() {
    lock();
    JsonDocument doc;
    JsonArray arr = doc.to<JsonArray>();
    for (const auto& h : history_) {
        JsonObject o = arr.add<JsonObject>();
        o["oid"] = h.occurrenceId;
        o["t"] = h.reminderTitle;
        o["d"] = h.dateIso;
        o["tm"] = h.timeIso;
        o["s"] = occStateToWire(h.finalStatus);
        o["ae"] = static_cast<int64_t>(h.actedEpoch);
    }
    String out;
    serializeJson(doc, out);
    bool ok = atomicWriteJsonFile(kFileHistory, out);
    unlock();
    return ok;
}

bool StorageManager::loadHistoryFromFs() {
    history_.clear();
    if (!LittleFS.exists(kFileHistory)) return true;
    File f = LittleFS.open(kFileHistory, "r");
    if (!f) return false;
    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, f);
    f.close();
    if (err) return false;
    for (JsonObject o : doc.as<JsonArray>()) {
        HistoryRecord h;
        h.occurrenceId = o["oid"] | "";
        h.reminderTitle = o["t"] | "";
        h.dateIso = o["d"] | "";
        h.timeIso = o["tm"] | "";
        h.finalStatus = occStateFromWire(o["s"] | "TRIGGERED");
        h.actedEpoch = static_cast<time_t>(o["ae"].as<int64_t>());
        if (history_.size() < kMaxHistoryItems) {
            history_.push_back(h);
        }
    }
    return true;
}

bool StorageManager::persistOutbox() {
    lock();
    JsonDocument doc;
    JsonArray arr = doc.to<JsonArray>();
    for (const auto& a : outbox_) {
        JsonObject o = arr.add<JsonObject>();
        o["ik"] = a.idempotencyKey;
        o["oid"] = a.occurrenceId;
        o["rid"] = a.reminderId;
        o["sd"] = a.scheduledDate;
        o["st"] = a.scheduledTime;
        o["act"] = a.actionWire;
        o["sm"] = a.snoozeMinutes;
        o["ae"] = static_cast<int64_t>(a.actedEpoch);
    }
    String out;
    serializeJson(doc, out);
    bool ok = atomicWriteJsonFile(kFileOutbox, out);
    unlock();
    return ok;
}

bool StorageManager::loadOutboxFromFs() {
    outbox_.clear();
    if (!LittleFS.exists(kFileOutbox)) return true;
    File f = LittleFS.open(kFileOutbox, "r");
    if (!f) return false;
    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, f);
    f.close();
    if (err) return false;
    for (JsonObject o : doc.as<JsonArray>()) {
        QueuedAction a;
        a.idempotencyKey = o["ik"] | "";
        a.occurrenceId = o["oid"] | "";
        a.reminderId = o["rid"] | "";
        a.scheduledDate = o["sd"] | "";
        a.scheduledTime = o["st"] | "";
        a.actionWire = o["act"] | "";
        a.snoozeMinutes = o["sm"] | 10;
        a.actedEpoch = static_cast<time_t>(o["ae"].as<int64_t>());
        if (a.idempotencyKey.length() > 0) outbox_.push_back(a);
    }
    return true;
}

} // namespace grs
