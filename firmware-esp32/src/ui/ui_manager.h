#pragma once

#include "../core/models.h"
#include "../core/scheduler_engine.h"
#include "../core/storage_manager.h"
#include "../hal/cyd_audio.h"
#include "../hal/cyd_time.h"
#include "pet_slot.h"
#include <functional>
#include <lvgl.h>

namespace grs {

enum class ScreenId : uint8_t {
    DASHBOARD = 0,
    REMINDER_LIST = 1,
    REMINDER_DETAIL = 2,
    FULL_ALERT = 3,
    HISTORY = 4,
    SETTINGS = 5,
    ART_HOME = 6
};

/**
 * Implements all 6 V1 ESP32 Screens on 240x320 Portrait LVGL:
 * 1. Dashboard (today's reminders, status, next reminder, online/sync status + Phase 2 Pet Slot)
 * 2. Reminder List
 * 3. Reminder Detail
 * 4. Full Screen Alert (handles multiple simultaneous reminders independently on one screen)
 * 5. History (60-day rolling feed)
 * 6. Settings (Sound on/off, software volume 0-100%, Language TH/EN, Manual Sync, Wi-Fi/Pair status)
 */
class UiManager {
public:
    void begin(
        StorageManager* storage,
        SchedulerEngine* scheduler,
        CydAudio* audio,
        CydTime* timeMgr,
        std::function<void()> onManualSyncReq,
        std::function<void()> onRepairBleReq
    );

    void setSyncStatus(SyncUiState state, const String& statusDetail = "");
    void tickUi();

    // Internal callbacks used by LVGL event handlers
    void navigateTo(ScreenId screen);
    void openReminderDetail(const String& reminderId);
    void handleAlertActionClick(const String& occurrenceId, AlertAction action);
    void handleSoundToggle(bool enabled);
    void handleVolumeChanged(uint8_t pct, bool playPreview);
    void handleLanguageToggle();
    void requestManualSync();
    void requestRepairBle();

private:
    StorageManager* storage_ = nullptr;
    SchedulerEngine* scheduler_ = nullptr;
    CydAudio* audio_ = nullptr;
    CydTime* timeMgr_ = nullptr;
    std::function<void()> onManualSyncReq_;
    std::function<void()> onRepairBleReq_;

    AppLang lang_ = AppLang::TH;
    SyncUiState syncState_ = SyncUiState::OFFLINE;
    String syncDetail_;

    ScreenId activeScreen_ = ScreenId::ART_HOME;
    ScreenId screenBeforeAlert_ = ScreenId::ART_HOME;
    String selectedReminderId_;
    uint32_t lastClockRefreshMs_ = 0;
    bool forceRebuild_ = true;

    lv_obj_t* root_ = nullptr;
    lv_obj_t* lblClock_ = nullptr;
    lv_obj_t* lblSync_ = nullptr;
    lv_obj_t* contentBox_ = nullptr;
    lv_obj_t* navBar_ = nullptr;
    PetSlot petSlot_;
    lv_timer_t* artTimer_ = nullptr;
    lv_obj_t* artPrevImage_ = nullptr;
    lv_obj_t* artImage_ = nullptr;
    lv_obj_t* forestImage_ = nullptr;
    lv_obj_t* artClock_ = nullptr;
    lv_obj_t* leaves_[4] = {};
    lv_obj_t* fireflies_[5] = {};
    int forestScene_ = -1;
    uint8_t ambientStep_ = 0;
    bool showArtClock_ = true;
    uint8_t backgroundMode_ = 0;
    uint8_t artPose_ = 0;     // 0=Meditation, 1=Stand, 2=Blessing, 3=Sleep
    uint8_t artPrevPose_ = 0;
    bool artTransitioning_ = false;
    int16_t transOutStartY_ = -34;
    int16_t transOutEndY_ = -34;
    int16_t transInStartY_ = -34;
    int16_t transInEndY_ = -34;
    uint32_t lastArtTapMs_ = 0;
    uint32_t lastPoseChangeMs_ = 0;
    bool poseSavePending_ = false;
    uint32_t poseSaveDueMs_ = 0;
    uint8_t artStep_ = 0;
    uint8_t breathTick_ = 0;

    void startSmoothPoseTransition(uint8_t nextPose);
    void applyPoseTransitionProgress(int32_t progress255);
    void finishPoseTransition();

    void rebuildScreen();
    void buildTopBar();
    void buildNavBar();
    void buildDashboardContent();
    void buildArtHome();
    void updateArtFrame();
    void updateAmbientArt();
    void updateForestBackground();
    void updateArtClock();
    void buildReminderListContent();
    void buildReminderDetailContent();
    void buildFullAlertContent(const std::vector<OccurrenceRecord>& activeAlerts);
    void buildHistoryContent();
    void buildSettingsContent();
    void updateTopBarLabels();
};

} // namespace grs
