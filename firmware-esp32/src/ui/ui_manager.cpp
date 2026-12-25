#include "ui_manager.h"
#include "i18n.h"
#include "pixel_art.h"
#include "scene_art.h"
#include "forest_backgrounds.h"
#include <Preferences.h>
#include <time.h>
#include <WiFi.h>

namespace grs {

static constexpr uint32_t kAutoPoseRotateIntervalMs = 2UL * 60UL * 60UL * 1000UL; // 2 hours (7,200,000 ms)

struct AlertBtnCtx {
    UiManager* ui;
    String occurrenceId;
    AlertAction action;
};

struct DetailBtnCtx {
    UiManager* ui;
    String reminderId;
};

static std::vector<AlertBtnCtx*> sAlertBtnContexts;
static std::vector<DetailBtnCtx*> sDetailBtnContexts;

static void clearDynamicContexts() {
    for (auto* p : sAlertBtnContexts) delete p;
    sAlertBtnContexts.clear();
    for (auto* p : sDetailBtnContexts) delete p;
    sDetailBtnContexts.clear();
}

void UiManager::begin(
    StorageManager* storage,
    SchedulerEngine* scheduler,
    CydAudio* audio,
    CydTime* timeMgr,
    std::function<void()> onManualSyncReq,
    std::function<void()> onRepairBleReq
) {
    storage_ = storage;
    scheduler_ = scheduler;
    audio_ = audio;
    timeMgr_ = timeMgr;
    onManualSyncReq_ = onManualSyncReq;
    onRepairBleReq_ = onRepairBleReq;

    DeviceConfig cfg = storage_->loadConfig();
    lang_ = cfg.language;
    Preferences displayPrefs;
    if (displayPrefs.begin("ui-display", true)) {
        backgroundMode_ = displayPrefs.getUChar("forest", 0);
        showArtClock_ = displayPrefs.getBool("clock", true);
        artPose_ = displayPrefs.getUChar("pose", 0) % 4;
        displayPrefs.end();
    }
    if (backgroundMode_ > 5) backgroundMode_ = 0;
    lastPoseChangeMs_ = millis();
    petSlot_.setPoseIndex(artPose_);
    petSlot_.setOnManualPoseChanged([this](uint8_t newPose) {
        artPose_ = newPose & 0x03;
        lastPoseChangeMs_ = millis();
        poseSavePending_ = true;
        poseSaveDueMs_ = lastPoseChangeMs_ + 1200;
    });

    root_ = lv_scr_act();
    lv_obj_set_style_bg_color(root_, lv_color_hex(0x10141D), 0);
    lv_obj_clear_flag(root_, LV_OBJ_FLAG_SCROLLABLE);

    forceRebuild_ = true;
    rebuildScreen();
}

void UiManager::setSyncStatus(SyncUiState state, const String& statusDetail) {
    if (syncState_ != state || syncDetail_ != statusDetail) {
        syncState_ = state;
        syncDetail_ = statusDetail;
        updateTopBarLabels();
        if (activeScreen_ == ScreenId::SETTINGS || activeScreen_ == ScreenId::DASHBOARD) {
            forceRebuild_ = true;
        }
    }
}

void UiManager::navigateTo(ScreenId screen) {
    if (activeScreen_ == ScreenId::FULL_ALERT && screen != ScreenId::FULL_ALERT) {
        // Ignore background nav while alert screen owns focus unless alerts are empty
        if (!scheduler_->getActiveTriggeredOccurrences().empty()) return;
    }
    activeScreen_ = screen;
    forceRebuild_ = true;
}

void UiManager::openReminderDetail(const String& reminderId) {
    selectedReminderId_ = reminderId;
    activeScreen_ = ScreenId::REMINDER_DETAIL;
    forceRebuild_ = true;
}

void UiManager::handleAlertActionClick(const String& occurrenceId, AlertAction action) {
    if (!scheduler_) return;
    scheduler_->applyUserAction(occurrenceId, action);
    if (onManualSyncReq_) onManualSyncReq_();
    forceRebuild_ = true;
}

void UiManager::handleSoundToggle(bool enabled) {
    if (audio_) audio_->setSoundEnabled(enabled);
    if (storage_) storage_->saveAudioSettings(enabled, audio_ ? audio_->volumePercent() : 75);
}

void UiManager::handleVolumeChanged(uint8_t pct, bool playPreview) {
    if (audio_) {
        audio_->setVolumePercent(pct);
        if (playPreview) audio_->playTestBeepOnce();
    }
    if (storage_) storage_->saveAudioSettings(audio_ ? audio_->isSoundEnabled() : true, pct);
}

void UiManager::handleLanguageToggle() {
    lang_ = (lang_ == AppLang::TH) ? AppLang::EN : AppLang::TH;
    if (storage_) storage_->saveLanguage(lang_);
    forceRebuild_ = true;
}

void UiManager::requestManualSync() {
    if (onManualSyncReq_) onManualSyncReq_();
}

void UiManager::requestRepairBle() {
    if (onRepairBleReq_) onRepairBleReq_();
}

void UiManager::tickUi() {
    bool schedChanged = scheduler_ ? scheduler_->consumeUiDirtyFlag() : false;
    std::vector<OccurrenceRecord> activeAlerts =
        scheduler_ ? scheduler_->getActiveTriggeredOccurrences() : std::vector<OccurrenceRecord>();

    if (!activeAlerts.empty() && activeScreen_ != ScreenId::FULL_ALERT) {
        screenBeforeAlert_ = activeScreen_;
        activeScreen_ = ScreenId::FULL_ALERT;
        petSlot_.pause();
        forceRebuild_ = true;
    } else if (activeAlerts.empty() && activeScreen_ == ScreenId::FULL_ALERT) {
        activeScreen_ = screenBeforeAlert_;
        petSlot_.resume();
        forceRebuild_ = true;
    } else if (schedChanged) {
        forceRebuild_ = true;
    }

    if (forceRebuild_) {
        forceRebuild_ = false;
        rebuildScreen();
    }

    uint32_t nowMs = millis();
    if (poseSavePending_ && static_cast<int32_t>(nowMs - poseSaveDueMs_) >= 0) {
        poseSavePending_ = false;
        Preferences prefs;
        if (prefs.begin("ui-display", false)) {
            prefs.putUChar("pose", artPose_);
            prefs.end();
        }
    }
    if (activeScreen_ != ScreenId::FULL_ALERT && (nowMs - lastPoseChangeMs_) >= kAutoPoseRotateIntervalMs) {
        const uint8_t nextPose = (artPose_ + 1) % 4;
        if (activeScreen_ == ScreenId::ART_HOME) {
            startSmoothPoseTransition(nextPose);
        } else {
            artPose_ = nextPose;
            lastPoseChangeMs_ = nowMs;
            poseSavePending_ = true;
            poseSaveDueMs_ = nowMs + 1200;
            if (activeScreen_ == ScreenId::DASHBOARD) {
                petSlot_.transitionToPoseIndex(nextPose);
            } else {
                petSlot_.setPoseIndex(nextPose);
                if (activeScreen_ == ScreenId::SETTINGS) {
                    forceRebuild_ = true;
                }
            }
        }
    }
    if (nowMs - lastClockRefreshMs_ >= 1000) {
        lastClockRefreshMs_ = nowMs;
        updateTopBarLabels();
        if (activeScreen_ == ScreenId::ART_HOME) {
            updateForestBackground();
            updateArtClock();
        }
    }

    lv_timer_handler();
}

void UiManager::rebuildScreen() {
    lv_anim_del(this, nullptr);
    artTransitioning_ = false;
    if (artTimer_) {
        lv_timer_del(artTimer_);
        artTimer_ = nullptr;
    }
    artPrevImage_ = nullptr;
    artImage_ = nullptr;
    forestImage_ = nullptr;
    artClock_ = nullptr;
    for (auto& leaf : leaves_) leaf = nullptr;
    for (auto& fly : fireflies_) fly = nullptr;
    forestScene_ = -1;
    petSlot_.unmount();
    clearDynamicContexts();
    lv_obj_clean(root_);
    lblClock_ = nullptr;
    lblSync_ = nullptr;
    contentBox_ = nullptr;
    navBar_ = nullptr;

    const bool isFullAlert = (activeScreen_ == ScreenId::FULL_ALERT);
    const bool isArtHome = activeScreen_ == ScreenId::ART_HOME;
    if (!isFullAlert && !isArtHome) buildTopBar();
    const lv_coord_t contentHeight = (isFullAlert || isArtHome) ? 320 : (320 - 28 - 40);

    contentBox_ = lv_obj_create(root_);
    lv_obj_set_pos(contentBox_, 0, (isFullAlert || isArtHome) ? 0 : 28);
    lv_obj_set_size(contentBox_, 240, contentHeight);
    lv_obj_set_style_bg_color(contentBox_, lv_color_hex(isFullAlert ? 0x2B0E14 : 0x10141D), 0);
    lv_obj_set_style_border_width(contentBox_, 0, 0);
    lv_obj_set_style_radius(contentBox_, 0, 0);
    lv_obj_set_style_pad_all(contentBox_, 6, 0);
    lv_obj_set_flex_flow(contentBox_, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_style_pad_row(contentBox_, 6, 0);

    switch (activeScreen_) {
        case ScreenId::ART_HOME:
            buildArtHome();
            break;
        case ScreenId::DASHBOARD:
            buildDashboardContent();
            break;
        case ScreenId::REMINDER_LIST:
            buildReminderListContent();
            break;
        case ScreenId::REMINDER_DETAIL:
            buildReminderDetailContent();
            break;
        case ScreenId::FULL_ALERT:
            buildFullAlertContent(scheduler_->getActiveTriggeredOccurrences());
            break;
        case ScreenId::HISTORY:
            buildHistoryContent();
            break;
        case ScreenId::SETTINGS:
            buildSettingsContent();
            break;
    }

    if (!isFullAlert && !isArtHome) {
        buildNavBar();
    }
    updateTopBarLabels();
}

static lv_obj_t* makeAmbientDot(lv_obj_t* parent, int w, int h, uint32_t color) {
    lv_obj_t* dot = lv_obj_create(parent);
    lv_obj_remove_style_all(dot);
    lv_obj_set_size(dot, w, h);
    lv_obj_set_style_bg_color(dot, lv_color_hex(color), 0);
    lv_obj_set_style_bg_opa(dot, LV_OPA_COVER, 0);
    lv_obj_set_style_radius(dot, LV_RADIUS_CIRCLE, 0);
    lv_obj_clear_flag(dot, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_clear_flag(dot, LV_OBJ_FLAG_SCROLLABLE);
    return dot;
}

void UiManager::buildArtHome() {
    lv_obj_set_style_bg_color(contentBox_, lv_color_hex(0x141321), 0);
    lv_obj_set_style_pad_all(contentBox_, 0, 0);
    lv_obj_set_layout(contentBox_, 0);
    lv_obj_clear_flag(contentBox_, LV_OBJ_FLAG_SCROLLABLE);
    forestImage_ = lv_img_create(contentBox_);
    lv_obj_align(forestImage_, LV_ALIGN_TOP_LEFT, 0, 0);
    lv_obj_clear_flag(forestImage_, LV_OBJ_FLAG_CLICKABLE);
    updateForestBackground();
    for (auto& leaf : leaves_) leaf = makeAmbientDot(contentBox_, 6, 3, 0x98B954);
    for (auto& fly : fireflies_) {
        fly = makeAmbientDot(contentBox_, 3, 3, 0xFFF19A);
        lv_obj_set_style_shadow_color(fly, lv_color_hex(0xFFDB59), 0);
        lv_obj_set_style_shadow_width(fly, 7, 0);
        lv_obj_set_style_shadow_opa(fly, LV_OPA_60, 0);
    }
    artClock_ = lv_img_create(contentBox_);
    lv_obj_clear_flag(artClock_, LV_OBJ_FLAG_CLICKABLE);
    updateArtClock();
    lv_obj_align(artClock_, LV_ALIGN_TOP_MID, 0, 16);

    artPrevImage_ = lv_img_create(contentBox_);
    lv_obj_align(artPrevImage_, LV_ALIGN_BOTTOM_MID, 0, -34);
    lv_obj_clear_flag(artPrevImage_, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_add_flag(artPrevImage_, LV_OBJ_FLAG_HIDDEN);

    artImage_ = lv_img_create(contentBox_);
    // Place the exact 2x pixel-art pose centered at the foot of the Bodhi tree.
    lv_obj_align(artImage_, LV_ALIGN_BOTTOM_MID, 0, -34);
    lv_obj_set_ext_click_area(artImage_, 36);
    lv_obj_add_flag(artImage_, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_add_event_cb(artImage_, [](lv_event_t* e) {
        auto* ui = static_cast<UiManager*>(lv_event_get_user_data(e));
        uint32_t now = millis();
        if (now - ui->lastArtTapMs_ < 170) return;
        ui->lastArtTapMs_ = now;
        ui->startSmoothPoseTransition((ui->artPose_ + 1) % 4);
    }, LV_EVENT_PRESSED, this);
    artStep_ = 0;
    ambientStep_ = 0;
    updateArtFrame();
    updateAmbientArt();
    artTimer_ = lv_timer_create([](lv_timer_t* timer) {
        auto* ui = static_cast<UiManager*>(timer->user_data);
        if (ui->artTransitioning_) return; // Dedicate 100% SPI bandwidth to 50 FPS pose transition
        ui->ambientStep_ = (ui->ambientStep_ + 1) % 64;
        ui->updateAmbientArt();
        if (++ui->breathTick_ >= 3) {
            ui->breathTick_ = 0;
            ui->artStep_ = (ui->artStep_ + 1) % 6;
            ui->updateArtFrame();
        }
    }, 150, this);

    lv_obj_t* settings = lv_btn_create(contentBox_);
    lv_obj_remove_style_all(settings);
    lv_obj_set_size(settings, 44, 44);
    lv_obj_align(settings, LV_ALIGN_BOTTOM_LEFT, 4, -4);
    lv_obj_add_event_cb(settings, [](lv_event_t* e) {
        static_cast<UiManager*>(lv_event_get_user_data(e))->navigateTo(ScreenId::SETTINGS);
    }, LV_EVENT_CLICKED, this);
    lv_obj_t* settingsIcon = lv_label_create(settings);
    lv_label_set_text(settingsIcon, LV_SYMBOL_SETTINGS);
    lv_obj_set_style_text_font(settingsIcon, &lv_font_montserrat_14, 0);
    lv_obj_set_style_text_color(settingsIcon, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(settingsIcon);

    lv_obj_t* button = lv_btn_create(contentBox_);
    lv_obj_remove_style_all(button);
    lv_obj_set_size(button, 44, 44);
    lv_obj_align(button, LV_ALIGN_BOTTOM_RIGHT, -4, -4);
    lv_obj_add_event_cb(button, [](lv_event_t* e) {
        static_cast<UiManager*>(lv_event_get_user_data(e))->navigateTo(ScreenId::DASHBOARD);
    }, LV_EVENT_CLICKED, this);
    lv_obj_t* label = lv_label_create(button);
    lv_label_set_text(label, LV_SYMBOL_LIST);
    lv_obj_set_style_text_font(label, &lv_font_montserrat_14, 0);
    lv_obj_set_style_text_color(label, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(label);

    // Exercise LVGL's actual hit search after layout, without firing actions.
    lv_obj_update_layout(contentBox_);
    lv_point_t left = {26, 298}, right = {214, 298}, center = {120, 140};
    Serial.printf("[Home hit test] settings=%s dashboard=%s art=%s\n",
        lv_indev_search_obj(root_, &left) == settings ? "PASS" : "FAIL",
        lv_indev_search_obj(root_, &right) == button ? "PASS" : "FAIL",
        lv_indev_search_obj(root_, &center) == artImage_ ? "PASS" : "FAIL");
}

namespace {

constexpr uint16_t kClkLogW = 51; // 2 + (9+2+9+2+3+2+9+2+9) + 2 = 51 exact centered logical width
constexpr uint16_t kClkLogH = 17; // 2 + 13 + 2 (includes 1px outline + 1px drop shadow)
constexpr uint16_t kClkDispW = kClkLogW * 2; // 102 px (exact 2x2 pixel-art grain)
constexpr uint16_t kClkDispH = kClkLogH * 2; // 34 px

LV_ATTRIBUTE_MEM_ALIGN uint8_t sPixelClockBuf[1024 + (kClkDispW * kClkDispH)];
bool sPixelClockPalInit = false;
char sLastPixelClockText[8] = "";

const lv_img_dsc_t sPixelClockDsc = {
    .header = {
        .cf = LV_IMG_CF_INDEXED_8BIT,
        .always_zero = 0,
        .reserved = 0,
        .w = kClkDispW,
        .h = kClkDispH,
    },
    .data_size = sizeof(sPixelClockBuf),
    .data = sPixelClockBuf,
};

const uint16_t* glyphRows9x13(char ch, uint8_t& outWidth) {
    // 13-row pixel-art glyphs (MSB = leftmost column)
    static const uint16_t kDigits[10][13] = {
        { 0x0FE,0x1FF,0x183,0x183,0x183,0x183,0x183,0x183,0x183,0x183,0x183,0x1FF,0x0FE }, // 0
        { 0x038,0x078,0x0F8,0x018,0x018,0x018,0x018,0x018,0x018,0x018,0x018,0x0FE,0x0FE }, // 1
        { 0x0FE,0x1FF,0x183,0x003,0x003,0x03E,0x0FC,0x1C0,0x180,0x180,0x183,0x1FF,0x1FF }, // 2
        { 0x0FE,0x1FF,0x183,0x003,0x003,0x07E,0x07E,0x003,0x003,0x003,0x183,0x1FF,0x0FE }, // 3
        { 0x01E,0x03E,0x066,0x0C6,0x186,0x186,0x1FF,0x1FF,0x006,0x006,0x006,0x006,0x006 }, // 4
        { 0x1FF,0x1FF,0x180,0x180,0x180,0x1FE,0x1FF,0x003,0x003,0x003,0x183,0x1FF,0x0FE }, // 5
        { 0x0FE,0x1FF,0x183,0x180,0x180,0x1FE,0x1FF,0x183,0x183,0x183,0x183,0x1FF,0x0FE }, // 6
        { 0x1FF,0x1FF,0x183,0x003,0x006,0x00C,0x018,0x018,0x030,0x030,0x030,0x030,0x030 }, // 7
        { 0x0FE,0x1FF,0x183,0x183,0x183,0x0FE,0x0FE,0x183,0x183,0x183,0x183,0x1FF,0x0FE }, // 8
        { 0x0FE,0x1FF,0x183,0x183,0x183,0x1FF,0x0FF,0x003,0x003,0x003,0x183,0x1FF,0x0FE }  // 9
    };
    static const uint16_t kColon[13] = { 0,0,0,0x06,0x06,0,0,0,0x06,0x06,0,0,0 };
    static const uint16_t kDash[13]  = { 0,0,0,0,0,0x0FE,0x0FE,0,0,0,0,0,0 };

    if (ch >= '0' && ch <= '9') {
        outWidth = 9;
        return kDigits[ch - '0'];
    }
    if (ch == ':') {
        outWidth = 3;
        return kColon;
    }
    outWidth = 9;
    return kDash;
}

void renderPixelArtClockBuffer(const char* text) {
    if (!sPixelClockPalInit) {
        memset(sPixelClockBuf, 0, 1024);
        // LVGL 8.3 lv_color32_t little-endian byte order: [Blue, Green, Red, Alpha]
        // 0: transparent (no dark background box!)
        // 1: dark warm-plum pixel-art outline & drop shadow RGB(34, 24, 36)
        sPixelClockBuf[4 * 1 + 0] = 36;  sPixelClockBuf[4 * 1 + 1] = 24;  sPixelClockBuf[4 * 1 + 2] = 34;  sPixelClockBuf[4 * 1 + 3] = 255;
        // 2: top ivory highlight RGB(255, 253, 238)
        sPixelClockBuf[4 * 2 + 0] = 238; sPixelClockBuf[4 * 2 + 1] = 253; sPixelClockBuf[4 * 2 + 2] = 255; sPixelClockBuf[4 * 2 + 3] = 255;
        // 3: mid warm cream-gold RGB(255, 240, 192)
        sPixelClockBuf[4 * 3 + 0] = 192; sPixelClockBuf[4 * 3 + 1] = 240; sPixelClockBuf[4 * 3 + 2] = 255; sPixelClockBuf[4 * 3 + 3] = 255;
        // 4: lower warm golden bevel RGB(248, 204, 124)
        sPixelClockBuf[4 * 4 + 0] = 124; sPixelClockBuf[4 * 4 + 1] = 204; sPixelClockBuf[4 * 4 + 2] = 248; sPixelClockBuf[4 * 4 + 3] = 255;
        sPixelClockPalInit = true;
    }

    uint8_t fg[kClkLogH][kClkLogW] = {};
    uint16_t cx = 2;
    for (size_t i = 0; text[i] != '\0' && i < 5; ++i) {
        uint8_t gw = 0;
        const uint16_t* rows = glyphRows9x13(text[i], gw);
        if (cx + gw >= kClkLogW) break;
        for (uint8_t ry = 0; ry < 13; ++ry) {
            const uint16_t bits = rows[ry];
            const uint8_t shade = (ry < 4) ? 2 : ((ry < 9) ? 3 : 4);
            for (uint8_t rx = 0; rx < gw; ++rx) {
                if ((bits >> (gw - 1 - rx)) & 0x01U) {
                    fg[2 + ry][cx + rx] = shade;
                }
            }
        }
        cx += gw + 2;
    }

    uint8_t* pix = sPixelClockBuf + 1024;
    for (uint16_t ly = 0; ly < kClkLogH; ++ly) {
        for (uint16_t lx = 0; lx < kClkLogW; ++lx) {
            uint8_t idx = fg[ly][lx];
            if (idx == 0) {
                bool outline = false;
                for (int8_t dy = -1; dy <= 1 && !outline; ++dy) {
                    for (int8_t dx = -1; dx <= 1; ++dx) {
                        int16_t ny = static_cast<int16_t>(ly) + dy;
                        int16_t nx = static_cast<int16_t>(lx) + dx;
                        if (ny >= 0 && ny < kClkLogH && nx >= 0 && nx < kClkLogW && fg[ny][nx] > 0) {
                            outline = true;
                            break;
                        }
                    }
                }
                if (!outline && ly >= 2 && fg[ly - 2][lx] > 0) {
                    outline = true; // 1-block bottom pixel-art drop shadow
                }
                if (outline) idx = 1;
            }
            // Write 2x2 display pixels matching scene pixel-art grain
            const uint16_t dy0 = ly * 2;
            const uint16_t dx0 = lx * 2;
            pix[dy0 * kClkDispW + dx0]             = idx;
            pix[dy0 * kClkDispW + dx0 + 1]         = idx;
            pix[(dy0 + 1) * kClkDispW + dx0]       = idx;
            pix[(dy0 + 1) * kClkDispW + dx0 + 1]   = idx;
        }
    }
}

} // namespace

void UiManager::updateArtClock() {
    if (!artClock_) return;
    if (!showArtClock_) {
        lv_obj_add_flag(artClock_, LV_OBJ_FLAG_HIDDEN);
        return;
    }
    char text[8] = "--:--";
    if (timeMgr_ && timeMgr_->isClockValid()) {
        time_t now = time(nullptr);
        struct tm local = {};
        if (localtime_r(&now, &local)) strftime(text, sizeof(text), "%H:%M", &local);
    }
    if (strcmp(text, sLastPixelClockText) != 0) {
        strncpy(sLastPixelClockText, text, sizeof(sLastPixelClockText) - 1);
        sLastPixelClockText[sizeof(sLastPixelClockText) - 1] = '\0';
        renderPixelArtClockBuffer(text);
        lv_img_set_src(artClock_, &sPixelClockDsc);
        lv_obj_invalidate(artClock_);
    } else if (lv_img_get_src(artClock_) != &sPixelClockDsc) {
        lv_img_set_src(artClock_, &sPixelClockDsc);
    }
    lv_obj_clear_flag(artClock_, LV_OBJ_FLAG_HIDDEN);
}

void UiManager::updateForestBackground() {
    if (!forestImage_) return;
    static const lv_img_dsc_t* const scenes[] = {
        &grs_forest_morning, &grs_forest_midday,
        &grs_forest_evening, &grs_forest_night
    };
    if (backgroundMode_ == 1) {
        forestScene_ = -1;
        lv_obj_add_flag(forestImage_, LV_OBJ_FLAG_HIDDEN);
        return;
    }
    unsigned scene = 0;
    if (backgroundMode_ >= 2 && backgroundMode_ <= 5) {
        scene = backgroundMode_ - 2;
    } else {
        time_t now = time(nullptr);
        struct tm local = {};
        if (now >= 1735689600 && localtime_r(&now, &local)) {
            int hour = local.tm_hour;
            scene = hour >= 5 && hour < 10 ? 0 :
                    hour >= 10 && hour < 17 ? 1 :
                    hour >= 17 && hour < 20 ? 2 : 3;
        }
    }
    forestScene_ = static_cast<int>(scene);
    if (lv_img_get_src(forestImage_) != scenes[scene]) lv_img_set_src(forestImage_, scenes[scene]);
    lv_obj_clear_flag(forestImage_, LV_OBJ_FLAG_HIDDEN);
}

static const lv_img_dsc_t* scenePoseBaseSprite(uint8_t pose, uint8_t breathFrame = 0) {
    static const lv_img_dsc_t* const kPoses[4][3] = {
        { &grs_scene_buddha_meditation_0, &grs_scene_buddha_meditation_1, &grs_scene_buddha_meditation_2 },
        { &grs_scene_buddha_stand_0,      &grs_scene_buddha_stand_1,      &grs_scene_buddha_stand_2      },
        { &grs_scene_buddha_blessing_0,   &grs_scene_buddha_blessing_1,   &grs_scene_buddha_blessing_2   },
        { &grs_scene_buddha_sleep_0,      &grs_scene_buddha_sleep_1,      &grs_scene_buddha_sleep_2      }
    };
    return kPoses[pose & 0x03][breathFrame % 3];
}

static int8_t poseElevationRank(uint8_t pose) {
    // Stand (1) is tallest (+1), Meditation (0) & Blessing (2) are seated (0), Sleep (3) is reclining (-1)
    switch (pose & 0x03) {
        case 1: return 1;
        case 3: return -1;
        default: return 0;
    }
}

void UiManager::startSmoothPoseTransition(uint8_t nextPose) {
    nextPose &= 0x03;
    if (nextPose == artPose_ && !artTransitioning_) return;

    lv_anim_del(this, nullptr);

    const uint8_t fromPose = artPose_;
    artPrevPose_ = fromPose;
    artPose_ = nextPose;
    artStep_ = 0;
    breathTick_ = 0;
    lastPoseChangeMs_ = millis();
    petSlot_.setPoseIndex(artPose_);

    // Defer NVS Flash write until 1.2s after tapping stops so animation starts in 0ms without flash stall
    poseSavePending_ = true;
    poseSaveDueMs_ = lastPoseChangeMs_ + 1200;

    if (!artImage_ || !artPrevImage_) return;

    const void* curSrc = lv_img_get_src(artImage_);
    lv_img_set_src(artPrevImage_, curSrc ? curSrc : scenePoseBaseSprite(fromPose, 0));
    lv_img_set_src(artImage_, scenePoseBaseSprite(artPose_, 0));

    const int8_t fromRank = poseElevationRank(fromPose);
    const int8_t toRank = poseElevationRank(artPose_);
    if (toRank > fromRank) {
        // Rising motion (e.g. Meditation -> Stand, or Sleep -> Meditation)
        transOutStartY_ = -34;
        transOutEndY_   = -41;
        transInStartY_  = -26;
        transInEndY_    = -34;
    } else if (toRank < fromRank) {
        // Settling downward motion (e.g. Stand -> Blessing, or Blessing -> Sleep)
        transOutStartY_ = -34;
        transOutEndY_   = -27;
        transInStartY_  = -41;
        transInEndY_    = -34;
    } else {
        // Seated-to-seated mudra morph (Meditation <-> Blessing): keep head, halo & lotus locked in place!
        transOutStartY_ = -34;
        transOutEndY_   = -34;
        transInStartY_  = -33;
        transInEndY_    = -34;
    }

    lv_obj_set_style_img_recolor(artPrevImage_, lv_color_hex(0xFFE082), 0);
    lv_obj_set_style_img_recolor(artImage_, lv_color_hex(0xFFE082), 0);
    lv_obj_clear_flag(artPrevImage_, LV_OBJ_FLAG_HIDDEN);

    artTransitioning_ = true;
    applyPoseTransitionProgress(0);

    lv_anim_t a;
    lv_anim_init(&a);
    lv_anim_set_var(&a, this);
    lv_anim_set_values(&a, 0, 255);
    lv_anim_set_time(&a, 280);
    lv_anim_set_path_cb(&a, lv_anim_path_ease_in_out);
    lv_anim_set_exec_cb(&a, [](void* var, int32_t v) {
        static_cast<UiManager*>(var)->applyPoseTransitionProgress(v);
    });
    lv_anim_set_ready_cb(&a, [](lv_anim_t* anim) {
        static_cast<UiManager*>(anim->var)->finishPoseTransition();
    });
    lv_anim_start(&a);
}

void UiManager::applyPoseTransitionProgress(int32_t p) {
    if (!artImage_ || !artPrevImage_) return;
    if (p < 0) p = 0;
    if (p > 255) p = 255;

    // Overlap-boosted cross-dissolve so the lotus & body core stay solid without background bleed
    const uint8_t inOpa = static_cast<uint8_t>(p);
    int32_t outRaw = ((255 - p) * 310) / 255;
    if (outRaw > 255) outRaw = 255;
    const uint8_t outOpa = static_cast<uint8_t>(outRaw);

    // Subtle warm golden aura veil peaking gently (~26%) at midpoint p=128, settling cleanly to 0
    const int32_t midDist = (p <= 128) ? p : (255 - p);
    const uint8_t goldVeil = static_cast<uint8_t>((midDist * 66) / 128);

    const int16_t outY = static_cast<int16_t>(transOutStartY_ + ((transOutEndY_ - transOutStartY_) * p) / 255);
    const int16_t inY  = static_cast<int16_t>(transInStartY_  + ((transInEndY_  - transInStartY_)  * p) / 255);

    lv_obj_set_style_img_opa(artPrevImage_, outOpa, 0);
    lv_obj_set_style_img_recolor_opa(artPrevImage_, goldVeil, 0);
    lv_obj_align(artPrevImage_, LV_ALIGN_BOTTOM_MID, 0, outY);

    lv_obj_set_style_img_opa(artImage_, inOpa, 0);
    lv_obj_set_style_img_recolor_opa(artImage_, goldVeil, 0);
    lv_obj_align(artImage_, LV_ALIGN_BOTTOM_MID, 0, inY);
}

void UiManager::finishPoseTransition() {
    artTransitioning_ = false;
    if (artPrevImage_) {
        lv_obj_add_flag(artPrevImage_, LV_OBJ_FLAG_HIDDEN);
        lv_obj_set_style_img_opa(artPrevImage_, LV_OPA_COVER, 0);
        lv_obj_set_style_img_recolor_opa(artPrevImage_, LV_OPA_TRANSP, 0);
    }
    if (artImage_) {
        lv_obj_set_style_img_opa(artImage_, LV_OPA_COVER, 0);
        lv_obj_set_style_img_recolor_opa(artImage_, LV_OPA_TRANSP, 0);
        lv_obj_align(artImage_, LV_ALIGN_BOTTOM_MID, 0, -34);
    }
}

void UiManager::updateArtFrame() {
    if (!artImage_ || artTransitioning_) return;
    static constexpr uint8_t breathWave[] = { 0, 1, 2, 2, 1, 0 };
    const lv_img_dsc_t* nextSrc = scenePoseBaseSprite(artPose_ % 4, breathWave[artStep_ % 6]);
    if (lv_img_get_src(artImage_) != nextSrc) {
        lv_img_set_src(artImage_, nextSrc);
        lv_obj_align(artImage_, LV_ALIGN_BOTTOM_MID, 0, -34);
    }
    updateAmbientArt();
}

void UiManager::updateAmbientArt() {
    if (!contentBox_) return;
    // Brightness levels for the background fireflies.
    static constexpr uint8_t pulse[16] = {
        20, 23, 32, 43, 55, 67, 77, 85, 88, 85, 77, 67, 55, 43, 32, 23
    };
    const int width = lv_obj_get_width(contentBox_);
    const int height = lv_obj_get_height(contentBox_);
    for (unsigned i = 0; i < 4; ++i) {
        if (!leaves_[i]) continue;
        if (forestScene_ < 0) {
            lv_obj_add_flag(leaves_[i], LV_OBJ_FLAG_HIDDEN);
            continue;
        }
        lv_obj_clear_flag(leaves_[i], LV_OBJ_FLAG_HIDDEN);
        int phase = (ambientStep_ * (1 + (i % 2)) + i * 16) % 64;
        int x = (24 + i * 55 + phase / 2 + (phase < 32 ? phase : 64 - phase)) % (width > 8 ? width - 7 : 233);
        int y = phase * (height > 8 ? height - 8 : 280) / 64;
        lv_obj_set_pos(leaves_[i], x, y);
        lv_obj_set_size(leaves_[i], phase % 8 < 4 ? 6 : 3, 3);
    }
    for (unsigned i = 0; i < 5; ++i) {
        if (!fireflies_[i]) continue;
        if (forestScene_ != 3) {
            lv_obj_add_flag(fireflies_[i], LV_OBJ_FLAG_HIDDEN);
            continue;
        }
        lv_obj_clear_flag(fireflies_[i], LV_OBJ_FLAG_HIDDEN);
        int phase = (ambientStep_ + i * 11) % 32;
        int x = 20 + i * 47 + (phase < 16 ? phase : 32 - phase);
        int y = 100 + (i * 37 % 130) + (phase < 16 ? phase / 3 : (32 - phase) / 3);
        lv_obj_set_pos(fireflies_[i], x, y);
        uint8_t light = pulse[(phase / 2) % 16];
        lv_obj_set_style_bg_opa(fireflies_[i], light * 2, 0);
        lv_obj_set_style_shadow_opa(fireflies_[i], light * 2, 0);
    }
}

void UiManager::buildTopBar() {
    lv_obj_t* bar = lv_obj_create(root_);
    lv_obj_set_pos(bar, 0, 0);
    lv_obj_set_size(bar, 240, 28);
    lv_obj_set_style_bg_color(bar, lv_color_hex(0x1B2232), 0);
    lv_obj_set_style_border_width(bar, 0, 0);
    lv_obj_set_style_radius(bar, 0, 0);
    lv_obj_set_style_pad_hor(bar, 6, 0);
    lv_obj_set_style_pad_ver(bar, 4, 0);
    lv_obj_clear_flag(bar, LV_OBJ_FLAG_SCROLLABLE);

    lblClock_ = lv_label_create(bar);
    lv_obj_align(lblClock_, LV_ALIGN_LEFT_MID, 0, 0);
    lv_obj_set_style_text_color(lblClock_, lv_color_hex(0xFFFFFF), 0);

    lblSync_ = lv_label_create(bar);
    lv_obj_align(lblSync_, LV_ALIGN_RIGHT_MID, 0, 0);
}

void UiManager::updateTopBarLabels() {
    if (lblClock_) {
        if (timeMgr_ && timeMgr_->isClockValid()) {
            time_t now = time(nullptr);
            String clk = CydTime::formatTime24Short(now) + "  " + CydTime::formatDisplayDate(now);
            lv_label_set_text(lblClock_, clk.c_str());
        } else {
            lv_label_set_text(lblClock_, "--:--  --/--/----");
        }
    }
    if (lblSync_) {
        const auto& s = tr(lang_);
        const char* txt = s.syncOffline;
        uint32_t col = 0x9E9E9E;
        switch (syncState_) {
            case SyncUiState::OFFLINE: txt = s.syncOffline; col = 0xFFB74D; break;
            case SyncUiState::SYNCING: txt = s.syncSyncing; col = 0x64B5F6; break;
            case SyncUiState::SYNCED:  txt = s.syncSynced;  col = 0x81C784; break;
            case SyncUiState::FAILED:  txt = s.syncFailed;  col = 0xE57373; break;
        }
        lv_label_set_text(lblSync_, txt);
        lv_obj_set_style_text_color(lblSync_, lv_color_hex(col), 0);
    }
}

void UiManager::buildNavBar() {
    const auto& s = tr(lang_);
    navBar_ = lv_obj_create(root_);
    lv_obj_set_pos(navBar_, 0, 280);
    lv_obj_set_size(navBar_, 240, 40);
    lv_obj_set_style_bg_color(navBar_, lv_color_hex(0x1B2232), 0);
    lv_obj_set_style_border_width(navBar_, 0, 0);
    lv_obj_set_style_radius(navBar_, 0, 0);
    lv_obj_set_style_pad_all(navBar_, 0, 0);
    lv_obj_set_style_pad_column(navBar_, 0, 0);
    lv_obj_set_flex_flow(navBar_, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(navBar_, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_clear_flag(navBar_, LV_OBJ_FLAG_SCROLLABLE);

    struct NavEntry { ScreenId id; const char* label; };
    const NavEntry tabs[4] = {
        { ScreenId::ART_HOME,      s.navHome },
        { ScreenId::REMINDER_LIST, s.navList },
        { ScreenId::HISTORY,       s.navHistory },
        { ScreenId::SETTINGS,      s.navSettings }
    };

    for (const auto& tab : tabs) {
        lv_obj_t* btn = lv_btn_create(navBar_);
        lv_obj_set_size(btn, 60, 40);
        const bool active = (activeScreen_ == tab.id ||
            (activeScreen_ == ScreenId::DASHBOARD && tab.id == ScreenId::ART_HOME) ||
            (activeScreen_ == ScreenId::REMINDER_DETAIL && tab.id == ScreenId::REMINDER_LIST));
        lv_obj_set_style_bg_color(btn, lv_color_hex(active ? 0x3949AB : 0x283248), 0);
        lv_obj_set_style_pad_all(btn, 2, 0);

        ScreenId target = tab.id;
        lv_obj_add_event_cb(btn, [](lv_event_t* e) {
            auto* ui = static_cast<UiManager*>(lv_event_get_user_data(e));
            auto scr = static_cast<ScreenId>(reinterpret_cast<uintptr_t>(lv_obj_get_user_data(lv_event_get_target(e))));
            ui->navigateTo(scr);
        }, LV_EVENT_CLICKED, this);
        lv_obj_set_user_data(btn, reinterpret_cast<void*>(static_cast<uintptr_t>(target)));

        lv_obj_t* lbl = lv_label_create(btn);
        lv_label_set_text(lbl, tab.label);
        lv_obj_center(lbl);
    }
}

void UiManager::buildDashboardContent() {
    const auto& s = tr(lang_);
    DeviceConfig cfg = storage_->loadConfig();

    // Row 1: 96x128 pet slot and summary card.
    lv_obj_t* heroRow = lv_obj_create(contentBox_);
    lv_obj_set_size(heroRow, 228, 128);
    lv_obj_set_style_bg_opa(heroRow, LV_OPA_TRANSP, 0);
    lv_obj_set_style_border_width(heroRow, 0, 0);
    lv_obj_set_style_pad_all(heroRow, 0, 0);
    lv_obj_set_flex_flow(heroRow, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(heroRow, 6, 0);
    lv_obj_clear_flag(heroRow, LV_OBJ_FLAG_SCROLLABLE);

    petSlot_.mount(heroRow);

    NextUpcomingInfo info = scheduler_->computeDashboardSummary();

    lv_obj_t* statCard = lv_obj_create(heroRow);
    lv_obj_set_size(statCard, 126, 128);
    lv_obj_set_style_bg_color(statCard, lv_color_hex(0x1C2536), 0);
    lv_obj_set_style_border_width(statCard, 0, 0);
    lv_obj_set_style_pad_all(statCard, 5, 0);
    lv_obj_set_flex_flow(statCard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_style_pad_row(statCard, 3, 0);
    lv_obj_clear_flag(statCard, LV_OBJ_FLAG_SCROLLABLE);

    char progBuf[64];
    snprintf(progBuf, sizeof(progBuf), s.todayProgressFmt, info.todayDone, info.todayTotal);
    lv_obj_t* lblProg = lv_label_create(statCard);
    lv_obj_set_width(lblProg, 116);
    lv_label_set_long_mode(lblProg, LV_LABEL_LONG_WRAP);
    lv_label_set_text(lblProg, progBuf);
    lv_obj_set_style_text_color(lblProg, lv_color_hex(0x90CAF9), 0);

    lv_obj_t* lblWifi = lv_label_create(statCard);
    lv_obj_set_width(lblWifi, 116);
    lv_label_set_long_mode(lblWifi, LV_LABEL_LONG_DOT);
    lv_obj_set_height(lblWifi, 36);
    String netInfo = WiFi.status() == WL_CONNECTED
        ? ("Wi-Fi:\n" + WiFi.SSID())
        : (cfg.isPaired ? String("Wi-Fi:\nOffline") : String("BLE:\nGRS-CYD"));
    lv_label_set_text(lblWifi, netInfo.c_str());
    lv_obj_set_style_text_color(lblWifi, lv_color_hex(0xB0BEC5), 0);

    lv_obj_t* lblHint = lv_label_create(statCard);
    lv_obj_set_width(lblHint, 116);
    lv_label_set_long_mode(lblHint, LV_LABEL_LONG_WRAP);
    lv_label_set_text(lblHint, lang_ == AppLang::TH ? "แตะองค์พระ\nสลับครบ 4 ท่า" : "Tap figure:\nCycle 4 poses");
    lv_obj_set_style_text_color(lblHint, lv_color_hex(0xF48FB1), 0);

    // Row 2: Compact Next Upcoming Reminder Banner (fits 240x252 without scrolling)
    lv_obj_t* nextCard = lv_obj_create(contentBox_);
    lv_obj_set_size(nextCard, 228, 54);
    lv_obj_set_style_bg_color(nextCard, lv_color_hex(0x1E293B), 0);
    lv_obj_set_style_border_color(nextCard, lv_color_hex(0x3949AB), 0);
    lv_obj_set_style_border_width(nextCard, 1, 0);
    lv_obj_set_style_pad_all(nextCard, 6, 0);
    lv_obj_clear_flag(nextCard, LV_OBJ_FLAG_SCROLLABLE);

    lv_obj_t* lblNext = lv_label_create(nextCard);
    lv_obj_set_width(lblNext, 214);
    lv_label_set_long_mode(lblNext, LV_LABEL_LONG_WRAP);

    if (!cfg.isPaired && storage_->reminders().empty()) {
        lv_label_set_text(lblNext, s.unpairedNotice);
        lv_obj_set_style_text_color(lblNext, lv_color_hex(0xFFE082), 0);
    } else if (info.valid) {
        String txt = String(s.nextReminderPrefix) + info.timeShort + " · " + info.title +
            "\n(" + info.dateDisplay + ")";
        lv_label_set_text(lblNext, txt.c_str());
        lv_obj_set_style_text_color(lblNext, lv_color_hex(0xFFFFFF), 0);
    } else {
        lv_label_set_text(lblNext, s.noUpcoming);
        lv_obj_set_style_text_color(lblNext, lv_color_hex(0x90A4AE), 0);
    }
}

void UiManager::buildReminderListContent() {
    storage_->lock();
    std::vector<ReminderItem> list = storage_->reminders();
    storage_->unlock();

    if (list.empty()) {
        lv_obj_t* empty = lv_label_create(contentBox_);
        lv_label_set_text(empty, lang_ == AppLang::TH ? "ยังไม่มีรายการแจ้งเตือน" : "No reminders synced yet");
        return;
    }

    for (const auto& r : list) {
        lv_obj_t* card = lv_obj_create(contentBox_);
        lv_obj_set_width(card, 226);
        lv_obj_set_height(card, LV_SIZE_CONTENT);
        lv_obj_set_style_bg_color(card, lv_color_hex(r.enabled ? 0x1E293B : 0x171C26), 0);
        lv_obj_set_style_border_width(card, 0, 0);
        lv_obj_set_style_pad_all(card, 8, 0);
        lv_obj_set_flex_flow(card, LV_FLEX_FLOW_COLUMN);
        lv_obj_add_flag(card, LV_OBJ_FLAG_CLICKABLE);

        auto* ctx = new DetailBtnCtx{ this, r.id };
        sDetailBtnContexts.push_back(ctx);
        lv_obj_add_event_cb(card, [](lv_event_t* e) {
            auto* c = static_cast<DetailBtnCtx*>(lv_event_get_user_data(e));
            c->ui->openReminderDetail(c->reminderId);
        }, LV_EVENT_CLICKED, ctx);

        lv_obj_t* title = lv_label_create(card);
        lv_obj_set_width(title, 208);
        lv_label_set_long_mode(title, LV_LABEL_LONG_WRAP);
        lv_label_set_text(title, r.title.c_str());
        lv_obj_set_style_text_color(title, lv_color_hex(r.enabled ? 0xFFFFFF : 0x78909C), 0);

        String timesLine;
        if (r.frequency == "INTERVAL_MINUTES") {
            String ws = r.times.size() >= 1 ? r.times[0].substring(0, 5) : String("08:00");
            String we = r.times.size() >= 2 ? r.times[1].substring(0, 5) : String("22:00");
            timesLine = (lang_ == AppLang::TH)
                ? ("ทุกๆ " + String(r.intervalMinutes) + "น. (" + ws + "-" + we + ")")
                : ("Every " + String(r.intervalMinutes) + "m (" + ws + "-" + we + ")");
        } else {
            for (size_t i = 0; i < r.times.size(); ++i) {
                if (i > 0) timesLine += ", ";
                timesLine += r.times[i].substring(0, 5);
            }
        }
        String sub = timesLine + " · " + r.templateType + (r.enabled ? "" : " [OFF]");
        lv_obj_t* subLbl = lv_label_create(card);
        lv_obj_set_width(subLbl, 208);
        lv_label_set_long_mode(subLbl, LV_LABEL_LONG_WRAP);
        lv_label_set_text(subLbl, sub.c_str());
        lv_obj_set_style_text_color(subLbl, lv_color_hex(0x90CAF9), 0);
    }
}

void UiManager::buildReminderDetailContent() {
    const auto& s = tr(lang_);

    lv_obj_t* backBtn = lv_btn_create(contentBox_);
    lv_obj_set_size(backBtn, 80, 30);
    lv_obj_add_event_cb(backBtn, [](lv_event_t* e) {
        static_cast<UiManager*>(lv_event_get_user_data(e))->navigateTo(ScreenId::REMINDER_LIST);
    }, LV_EVENT_CLICKED, this);
    lv_obj_t* backLbl = lv_label_create(backBtn);
    lv_label_set_text(backLbl, s.btnBack);
    lv_obj_center(backLbl);

    storage_->lock();
    const ReminderItem* ptr = storage_->findReminder(selectedReminderId_);
    ReminderItem item;
    bool found = false;
    if (ptr) {
        item = *ptr;
        found = true;
    }
    storage_->unlock();

    if (!found) return;

    lv_obj_t* card = lv_obj_create(contentBox_);
    lv_obj_set_width(card, 226);
    lv_obj_set_height(card, LV_SIZE_CONTENT);
    lv_obj_set_style_bg_color(card, lv_color_hex(0x1E293B), 0);
    lv_obj_set_style_border_width(card, 0, 0);
    lv_obj_set_style_pad_all(card, 8, 0);
    lv_obj_set_flex_flow(card, LV_FLEX_FLOW_COLUMN);

    String detailText = item.title + "\n";
    if (item.description.length() > 0) {
        detailText += item.description + "\n";
    }
    detailText += "Template: " + item.templateType + "\n";
    if (item.frequency == "INTERVAL_MINUTES") {
        String ws = item.times.size() >= 1 ? item.times[0].substring(0, 5) : String("08:00");
        String we = item.times.size() >= 2 ? item.times[1].substring(0, 5) : String("22:00");
        detailText += "Freq: Every " + String(item.intervalMinutes) + " min (" + ws + "-" + we + ")";
    } else {
        detailText += "Freq: " + item.frequency + "\nTimes: ";
        for (size_t i = 0; i < item.times.size(); ++i) {
            if (i > 0) detailText += ", ";
            detailText += item.times[i].substring(0, 5);
        }
    }
    detailText += "\nStart: " + CydTime::isoDateToDisplay(item.startDate);
    if (item.endDate.length() == 10) {
        detailText += " -> " + CydTime::isoDateToDisplay(item.endDate);
    }
    for (const auto& cf : item.customFields) {
        if (cf.value.length() > 0) {
            detailText += "\n• " + cf.label + ": " + cf.value;
        }
    }

    lv_obj_t* lbl = lv_label_create(card);
    lv_obj_set_width(lbl, 208);
    lv_label_set_long_mode(lbl, LV_LABEL_LONG_WRAP);
    lv_label_set_text(lbl, detailText.c_str());
}

void UiManager::buildFullAlertContent(const std::vector<OccurrenceRecord>& activeAlerts) {
    const auto& s = tr(lang_);

    char hdrBuf[48];
    snprintf(hdrBuf, sizeof(hdrBuf), s.alertHeaderFmt, static_cast<unsigned>(activeAlerts.size()));
    lv_obj_t* hdr = lv_label_create(contentBox_);
    lv_obj_set_style_text_font(hdr, &grs_font_thai_18, 0);
    lv_obj_set_style_text_color(hdr, lv_color_hex(0xFF8A80), 0);
    lv_label_set_text(hdr, hdrBuf);

    // Render all simultaneous triggered reminders independently on one unified Full-Screen Alert
    for (const auto& occ : activeAlerts) {
        storage_->lock();
        const ReminderItem* remPtr = storage_->findReminder(occ.reminderId);
        ReminderItem rem;
        if (remPtr) rem = *remPtr;
        else rem.title = "Reminder";
        storage_->unlock();

        lv_obj_t* card = lv_obj_create(contentBox_);
        lv_obj_set_width(card, 226);
        lv_obj_set_height(card, LV_SIZE_CONTENT);
        lv_obj_set_style_bg_color(card, lv_color_hex(0x3B1822), 0);
        lv_obj_set_style_border_color(card, lv_color_hex(0xFF5252), 0);
        lv_obj_set_style_border_width(card, 2, 0);
        lv_obj_set_style_pad_all(card, 8, 0);
        lv_obj_set_flex_flow(card, LV_FLEX_FLOW_COLUMN);
        lv_obj_set_style_pad_row(card, 6, 0);
        const lv_img_dsc_t* illustration = nullptr;
        if (rem.templateType == "MEDICATION") illustration = &grs_art_medication;
        else if (rem.templateType == "EXERCISE") illustration = &grs_art_exercise;
        else if (rem.templateType == "WATER") illustration = &grs_art_water;
        else if (rem.templateType == "MEETING") illustration = &grs_art_meeting;
        else if (rem.templateType == "READING") illustration = &grs_art_reading;
        if (illustration) {
            lv_obj_t* art = lv_img_create(card);
            lv_img_set_src(art, illustration);
        }

        String titleLine = occ.scheduledTime.substring(0, 5) + "  " +
            (occ.isLate ? String(s.lateBadge) : String("")) + rem.title;
        lv_obj_t* tLbl = lv_label_create(card);
        lv_obj_set_width(tLbl, 206);
        lv_obj_set_style_text_font(tLbl, &grs_font_thai_18, 0);
        lv_label_set_long_mode(tLbl, LV_LABEL_LONG_WRAP);
        lv_label_set_text(tLbl, titleLine.c_str());
        lv_obj_set_style_text_color(tLbl, lv_color_hex(0xFFFFFF), 0);

        String body;
        if (rem.description.length() > 0) body += rem.description;
        for (const auto& cf : rem.customFields) {
            if (cf.value.length() > 0) {
                if (body.length() > 0) body += " · ";
                body += cf.label + ": " + cf.value;
            }
        }
        if (body.length() > 0) {
            lv_obj_t* bLbl = lv_label_create(card);
            lv_obj_set_width(bLbl, 206);
            lv_label_set_long_mode(bLbl, LV_LABEL_LONG_WRAP);
            lv_label_set_text(bLbl, body.c_str());
            lv_obj_set_style_text_color(bLbl, lv_color_hex(0xFFCCBC), 0);
        }

        // Action Buttons RowWrap (2x2 grid: Completed [only if tracking ON], Snooze, Dismiss, Dismiss Today)
        lv_obj_t* btnWrap = lv_obj_create(card);
        lv_obj_set_width(btnWrap, 208);
        lv_obj_set_height(btnWrap, LV_SIZE_CONTENT);
        lv_obj_set_style_bg_opa(btnWrap, LV_OPA_TRANSP, 0);
        lv_obj_set_style_border_width(btnWrap, 0, 0);
        lv_obj_set_style_pad_all(btnWrap, 0, 0);
        lv_obj_set_flex_flow(btnWrap, LV_FLEX_FLOW_ROW_WRAP);
        lv_obj_set_style_pad_column(btnWrap, 6, 0);
        lv_obj_set_style_pad_row(btnWrap, 6, 0);

        auto addActionBtn = [&](const char* label, AlertAction act, uint32_t hexColor) {
            lv_obj_t* b = lv_btn_create(btnWrap);
            lv_obj_set_size(b, 98, 34);
            lv_obj_set_style_bg_color(b, lv_color_hex(hexColor), 0);

            auto* ctx = new AlertBtnCtx{ this, occ.id, act };
            sAlertBtnContexts.push_back(ctx);
            lv_obj_add_event_cb(b, [](lv_event_t* e) {
                auto* c = static_cast<AlertBtnCtx*>(lv_event_get_user_data(e));
                c->ui->handleAlertActionClick(c->occurrenceId, c->action);
            }, LV_EVENT_CLICKED, ctx);

            lv_obj_t* l = lv_label_create(b);
            lv_label_set_text(l, label);
            lv_obj_center(l);
        };

        if (rem.completionTracking) {
            addActionBtn(s.btnCompleted, AlertAction::COMPLETE, 0x2E7D32);
        }
        addActionBtn(s.btnSnooze, AlertAction::SNOOZE, 0x1565C0);
        addActionBtn(s.btnDismiss, AlertAction::DISMISS, 0x455A64);
        addActionBtn(s.btnDismissToday, AlertAction::DISMISS_FOR_TODAY, 0x6A1B9A);
    }
}

void UiManager::buildHistoryContent() {
    storage_->lock();
    std::vector<HistoryRecord> hist = storage_->history();
    storage_->unlock();

    if (hist.empty()) {
        lv_obj_t* empty = lv_label_create(contentBox_);
        lv_label_set_text(empty, lang_ == AppLang::TH ? "ยังไม่มีประวัติการแจ้งเตือน (30 รายการ)" : "No history (latest 30)");
        return;
    }

    for (const auto& h : hist) {
        lv_obj_t* row = lv_obj_create(contentBox_);
        lv_obj_set_width(row, 226);
        lv_obj_set_height(row, LV_SIZE_CONTENT);
        lv_obj_set_style_bg_color(row, lv_color_hex(0x1C2536), 0);
        lv_obj_set_style_border_width(row, 0, 0);
        lv_obj_set_style_pad_all(row, 6, 0);
        lv_obj_set_flex_flow(row, LV_FLEX_FLOW_COLUMN);

        lv_obj_t* tLbl = lv_label_create(row);
        lv_obj_set_width(tLbl, 210);
        lv_label_set_long_mode(tLbl, LV_LABEL_LONG_WRAP);
        lv_label_set_text(tLbl, h.reminderTitle.c_str());

        String meta = CydTime::isoDateToDisplay(h.dateIso) + " " +
            h.timeIso.substring(0, 5) + " · " + stateLabel(h.finalStatus, lang_);
        lv_obj_t* mLbl = lv_label_create(row);
        lv_label_set_text(mLbl, meta.c_str());
        lv_obj_set_style_text_color(mLbl, lv_color_hex(0x81C784), 0);
    }
}

void UiManager::buildSettingsContent() {
    const auto& s = tr(lang_);
    DeviceConfig cfg = storage_->loadConfig();

    lv_obj_t* poseLabel = lv_label_create(contentBox_);
    lv_label_set_text(poseLabel, lang_ == AppLang::TH ? "ท่าองค์พระ (4 ท่า)" : "Buddha pose (4 poses)");
    lv_obj_t* poseDropdown = lv_dropdown_create(contentBox_);
    lv_obj_set_width(poseDropdown, 226);
    lv_dropdown_set_options(poseDropdown, lang_ == AppLang::TH
        ? "1. นั่งสมาธิ\n2. ท่ายืน\n3. ประทานพร\n4. นอน"
        : "1. Meditation\n2. Stand\n3. Blessing\n4. Sleep");
    lv_dropdown_set_selected(poseDropdown, artPose_ % 4);
    lv_obj_add_event_cb(poseDropdown, [](lv_event_t* e) {
        auto* ui = static_cast<UiManager*>(lv_event_get_user_data(e));
        ui->artPose_ = lv_dropdown_get_selected(lv_event_get_target(e)) % 4;
        ui->lastPoseChangeMs_ = millis();
        ui->petSlot_.setPoseIndex(ui->artPose_);
        Preferences prefs;
        if (prefs.begin("ui-display", false)) {
            prefs.putUChar("pose", ui->artPose_);
            prefs.end();
        }
    }, LV_EVENT_VALUE_CHANGED, this);

    lv_obj_t* backgroundLabel = lv_label_create(contentBox_);
    lv_label_set_text(backgroundLabel, lang_ == AppLang::TH ? "พื้นหลังหน้าหลัก" : "Home background");
    lv_obj_t* background = lv_dropdown_create(contentBox_);
    lv_obj_set_width(background, 226);
    lv_dropdown_set_options(background, lang_ == AppLang::TH
        ? "อัตโนมัติ\nไม่ใช้พื้นหลัง\nเช้า\nกลางวัน\nเย็น\nค่ำ"
        : "Automatic\nNone\nMorning\nMidday\nEvening\nNight");
    lv_dropdown_set_selected(background, backgroundMode_);
    lv_obj_add_event_cb(background, [](lv_event_t* e) {
        auto* ui = static_cast<UiManager*>(lv_event_get_user_data(e));
        ui->backgroundMode_ = lv_dropdown_get_selected(lv_event_get_target(e));
        Preferences prefs;
        if (prefs.begin("ui-display", false)) {
            prefs.putUChar("forest", ui->backgroundMode_);
            prefs.end();
        }
    }, LV_EVENT_VALUE_CHANGED, this);

    lv_obj_t* clockRow = lv_obj_create(contentBox_);
    lv_obj_set_size(clockRow, 226, 40);
    lv_obj_set_style_pad_all(clockRow, 6, 0);
    lv_obj_clear_flag(clockRow, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_t* clockLabel = lv_label_create(clockRow);
    lv_label_set_text(clockLabel, lang_ == AppLang::TH ? "แสดงเวลาหน้าหลัก" : "Show home clock");
    lv_obj_align(clockLabel, LV_ALIGN_LEFT_MID, 0, 0);
    lv_obj_t* clockSwitch = lv_switch_create(clockRow);
    lv_obj_align(clockSwitch, LV_ALIGN_RIGHT_MID, 0, 0);
    if (showArtClock_) lv_obj_add_state(clockSwitch, LV_STATE_CHECKED);
    lv_obj_add_event_cb(clockSwitch, [](lv_event_t* e) {
        auto* ui = static_cast<UiManager*>(lv_event_get_user_data(e));
        ui->showArtClock_ = lv_obj_has_state(lv_event_get_target(e), LV_STATE_CHECKED);
        Preferences prefs;
        if (prefs.begin("ui-display", false)) {
            prefs.putBool("clock", ui->showArtClock_);
            prefs.end();
        }
    }, LV_EVENT_VALUE_CHANGED, this);

    // 1. Sound On/Off Switch
    lv_obj_t* sndRow = lv_obj_create(contentBox_);
    lv_obj_set_size(sndRow, 226, 40);
    lv_obj_set_style_bg_color(sndRow, lv_color_hex(0x1C2536), 0);
    lv_obj_set_style_border_width(sndRow, 0, 0);
    lv_obj_set_style_pad_hor(sndRow, 8, 0);
    lv_obj_clear_flag(sndRow, LV_OBJ_FLAG_SCROLLABLE);

    lv_obj_t* sndLbl = lv_label_create(sndRow);
    lv_label_set_text(sndLbl, s.lblSound);
    lv_obj_align(sndLbl, LV_ALIGN_LEFT_MID, 0, 0);

    lv_obj_t* sw = lv_switch_create(sndRow);
    lv_obj_align(sw, LV_ALIGN_RIGHT_MID, 0, 0);
    if (audio_ && audio_->isSoundEnabled()) lv_obj_add_state(sw, LV_STATE_CHECKED);
    lv_obj_add_event_cb(sw, [](lv_event_t* e) {
        auto* ui = static_cast<UiManager*>(lv_event_get_user_data(e));
        bool on = lv_obj_has_state(lv_event_get_target(e), LV_STATE_CHECKED);
        ui->handleSoundToggle(on);
    }, LV_EVENT_VALUE_CHANGED, this);

    // 2. Software Volume 0..100% Slider
    lv_obj_t* volCard = lv_obj_create(contentBox_);
    lv_obj_set_size(volCard, 226, 62);
    lv_obj_set_style_bg_color(volCard, lv_color_hex(0x1C2536), 0);
    lv_obj_set_style_border_width(volCard, 0, 0);
    lv_obj_set_style_pad_all(volCard, 8, 0);
    lv_obj_clear_flag(volCard, LV_OBJ_FLAG_SCROLLABLE);

    uint8_t curVol = audio_ ? audio_->volumePercent() : cfg.volumePercent;
    lv_obj_t* volLbl = lv_label_create(volCard);
    char vBuf[32];
    snprintf(vBuf, sizeof(vBuf), "%s: %u%%", s.lblVolume, curVol);
    lv_label_set_text(volLbl, vBuf);
    lv_obj_align(volLbl, LV_ALIGN_TOP_LEFT, 0, 0);

    lv_obj_t* slider = lv_slider_create(volCard);
    lv_obj_set_size(slider, 200, 12);
    lv_obj_align(slider, LV_ALIGN_BOTTOM_MID, 0, -2);
    lv_slider_set_range(slider, 0, 100);
    lv_slider_set_value(slider, curVol, LV_ANIM_OFF);
    lv_obj_set_user_data(slider, volLbl);

    lv_obj_add_event_cb(slider, [](lv_event_t* e) {
        auto* ui = static_cast<UiManager*>(lv_event_get_user_data(e));
        lv_obj_t* sl = lv_event_get_target(e);
        auto* lbl = static_cast<lv_obj_t*>(lv_obj_get_user_data(sl));
        int32_t v = lv_slider_get_value(sl);
        char b[32];
        snprintf(b, sizeof(b), "Vol: %d%%", static_cast<int>(v));
        lv_label_set_text(lbl, b);
        bool released = (lv_event_get_code(e) == LV_EVENT_RELEASED);
        ui->handleVolumeChanged(static_cast<uint8_t>(v), released);
    }, LV_EVENT_VALUE_CHANGED, this);

    lv_obj_add_event_cb(slider, [](lv_event_t* e) {
        auto* ui = static_cast<UiManager*>(lv_event_get_user_data(e));
        int32_t v = lv_slider_get_value(lv_event_get_target(e));
        ui->handleVolumeChanged(static_cast<uint8_t>(v), true);
    }, LV_EVENT_RELEASED, this);

    // 3. Language Toggle (Thai / English) & Manual Sync Row
    lv_obj_t* btnLang = lv_btn_create(contentBox_);
    lv_obj_set_size(btnLang, 226, 34);
    lv_obj_set_style_bg_color(btnLang, lv_color_hex(0x283593), 0);
    lv_obj_add_event_cb(btnLang, [](lv_event_t* e) {
        static_cast<UiManager*>(lv_event_get_user_data(e))->handleLanguageToggle();
    }, LV_EVENT_CLICKED, this);
    lv_obj_t* lLang = lv_label_create(btnLang);
    lv_label_set_text(lLang, s.lblLanguage);
    lv_obj_center(lLang);

    lv_obj_t* btnSync = lv_btn_create(contentBox_);
    lv_obj_set_size(btnSync, 226, 34);
    lv_obj_set_style_bg_color(btnSync, lv_color_hex(0x00695C), 0);
    lv_obj_add_event_cb(btnSync, [](lv_event_t* e) {
        static_cast<UiManager*>(lv_event_get_user_data(e))->requestManualSync();
    }, LV_EVENT_CLICKED, this);
    lv_obj_t* lSync = lv_label_create(btnSync);
    lv_label_set_text(lSync, s.btnManualSync);
    lv_obj_center(lSync);

    // 4. Wi-Fi / Account Pair Status + BLE Re-pair
    lv_obj_t* pairLbl = lv_label_create(contentBox_);
    lv_obj_set_width(pairLbl, 226);
    lv_label_set_long_mode(pairLbl, LV_LABEL_LONG_WRAP);
    String statusLine = String(cfg.isPaired ? s.lblPairedOk : s.lblUnpaired) +
        (timeMgr_ && timeMgr_->hasDs3231() ? " · RTC: DS3231" : " · RTC: NTP") +
        (WiFi.status() == WL_CONNECTED ? ("\nIP: " + WiFi.localIP().toString()) : "");
    lv_label_set_text(pairLbl, statusLine.c_str());

    lv_obj_t* btnBle = lv_btn_create(contentBox_);
    lv_obj_set_size(btnBle, 226, 34);
    lv_obj_set_style_bg_color(btnBle, lv_color_hex(0x455A64), 0);
    lv_obj_add_event_cb(btnBle, [](lv_event_t* e) {
        static_cast<UiManager*>(lv_event_get_user_data(e))->requestRepairBle();
    }, LV_EVENT_CLICKED, this);
    lv_obj_t* lBle = lv_label_create(btnBle);
    lv_label_set_text(lBle, s.btnRepairBle);
    lv_obj_center(lBle);
}

} // namespace grs


