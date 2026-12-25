#pragma once

#include <Arduino.h>
#include <functional>
#include <lvgl.h>

namespace grs {

/**
 * Virtual Character Animator — Exact 4-Pose 16-bit Pixel Art with 50 FPS Smooth Cross-Dissolve:
 *   0: MEDITATION (1. นั่งสมาธิ)
 *   1: STANDING   (2. ท่ายืน)
 *   2: BLESSING   (3. ประทานพร)
 *   3: SLEEPING   (4. นอน)
 */
class PetSlot {
public:
    enum class AnimState : uint8_t {
        MEDITATION = 0,
        STANDING   = 1,
        BLESSING   = 2,
        SLEEPING   = 3
    };

    void mount(lv_obj_t* parent);
    void unmount();
    void pause();
    void resume();
    void onTapped();
    void setPoseIndex(uint8_t poseIdx);
    void transitionToPoseIndex(uint8_t poseIdx);
    void setOnManualPoseChanged(std::function<void(uint8_t)> cb) { onManualPoseChanged_ = cb; }
    uint8_t poseIndex() const { return static_cast<uint8_t>(state_); }

    void tickAnimation();
    void applyTransitionProgress(int32_t p);
    void finishTransition();

    AnimState state() const { return state_; }

private:
    lv_obj_t* box_ = nullptr;
    lv_obj_t* prevImg_ = nullptr;
    lv_obj_t* img_ = nullptr;
    lv_timer_t* timer_ = nullptr;
    const lv_img_dsc_t* currentSrc_ = nullptr;

    AnimState state_ = AnimState::MEDITATION;
    bool paused_ = false;
    bool transitioning_ = false;
    int16_t outEndY_ = 0;
    int16_t inStartY_ = 0;

    uint8_t breathPhase_ = 0;
    uint32_t lastStepMs_ = 0;
    uint32_t nextBreathIntervalMs_ = 500;
    uint32_t lastInteractionMs_ = 0;
    uint32_t lastTapMs_ = 0;
    std::function<void(uint8_t)> onManualPoseChanged_;

    const lv_img_dsc_t* spriteForState(AnimState st, uint8_t breathIdx) const;
    void applySprite(const lv_img_dsc_t* src);
    void transitionTo(AnimState nextState);
};

} // namespace grs
