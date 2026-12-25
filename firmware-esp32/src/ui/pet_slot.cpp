#include "pet_slot.h"
#include "pet_sprites.h"
#include <esp_system.h>

namespace grs {

static constexpr uint32_t kSleepIdleAfterMs = 180000;

static uint32_t randomRange(uint32_t minVal, uint32_t maxVal) {
    if (maxVal <= minVal) return minVal;
    return minVal + (esp_random() % (maxVal - minVal + 1));
}

static int8_t petElevationRank(PetSlot::AnimState st) {
    switch (st) {
        case PetSlot::AnimState::STANDING: return 1;
        case PetSlot::AnimState::SLEEPING: return -1;
        default: return 0;
    }
}

static void onPetPressedCb(lv_event_t* e) {
    auto* self = static_cast<PetSlot*>(lv_event_get_user_data(e));
    if (self) {
        self->onTapped();
    }
}

static void onPetTimerCb(lv_timer_t* t) {
    auto* self = static_cast<PetSlot*>(t->user_data);
    if (self) {
        self->tickAnimation();
    }
}

const lv_img_dsc_t* PetSlot::spriteForState(AnimState st, uint8_t breathIdx) const {
    static const lv_img_dsc_t* const kTable[4][3] = {
        { &grs_pet_meditation_0, &grs_pet_meditation_1, &grs_pet_meditation_2 },
        { &grs_pet_stand_0,      &grs_pet_stand_1,      &grs_pet_stand_2      },
        { &grs_pet_blessing_0,   &grs_pet_blessing_1,   &grs_pet_blessing_2   },
        { &grs_pet_sleep_0,      &grs_pet_sleep_1,      &grs_pet_sleep_2      }
    };
    const uint8_t p = static_cast<uint8_t>(st) & 0x03;
    const uint8_t f = breathIdx % 3;
    return kTable[p][f];
}

void PetSlot::mount(lv_obj_t* parent) {
    unmount();

    box_ = lv_obj_create(parent);
    lv_obj_set_size(box_, 96, 128);
    lv_obj_set_style_bg_color(box_, lv_color_hex(0x141321), 0);
    lv_obj_set_style_border_color(box_, lv_color_hex(0x6E4260), 0);
    lv_obj_set_style_border_width(box_, 1, 0);
    lv_obj_set_style_radius(box_, 8, 0);
    lv_obj_set_style_pad_all(box_, 0, 0);
    lv_obj_clear_flag(box_, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_flag(box_, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_add_event_cb(box_, onPetPressedCb, LV_EVENT_PRESSED, this);

    prevImg_ = lv_img_create(box_);
    lv_obj_clear_flag(prevImg_, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_add_flag(prevImg_, LV_OBJ_FLAG_HIDDEN);

    img_ = lv_img_create(box_);
    lv_obj_clear_flag(img_, LV_OBJ_FLAG_CLICKABLE);

    uint32_t nowMs = millis();
    lastStepMs_ = nowMs;
    if (lastInteractionMs_ == 0) {
        lastInteractionMs_ = nowMs;
    }

    currentSrc_ = nullptr;
    applySprite(spriteForState(state_, 0));

    timer_ = lv_timer_create(onPetTimerCb, 50, this);
    if (paused_) {
        lv_timer_pause(timer_);
    }
}

void PetSlot::unmount() {
    lv_anim_del(this, nullptr);
    transitioning_ = false;
    if (timer_) {
        lv_timer_del(timer_);
        timer_ = nullptr;
    }
    box_ = nullptr;
    prevImg_ = nullptr;
    img_ = nullptr;
    currentSrc_ = nullptr;
}

void PetSlot::pause() {
    paused_ = true;
    if (timer_) {
        lv_timer_pause(timer_);
    }
}

void PetSlot::resume() {
    paused_ = false;
    if (timer_) {
        lv_timer_resume(timer_);
    }
}

void PetSlot::setPoseIndex(uint8_t poseIdx) {
    lv_anim_del(this, nullptr);
    transitioning_ = false;
    state_ = static_cast<AnimState>(poseIdx % 4);
    breathPhase_ = 0;
    lastStepMs_ = millis();
    lastInteractionMs_ = lastStepMs_;
    if (prevImg_) lv_obj_add_flag(prevImg_, LV_OBJ_FLAG_HIDDEN);
    if (img_) {
        lv_obj_set_style_img_opa(img_, LV_OPA_COVER, 0);
        lv_obj_set_style_img_recolor_opa(img_, LV_OPA_TRANSP, 0);
    }
    currentSrc_ = nullptr;
    applySprite(spriteForState(state_, 0));
}

void PetSlot::transitionToPoseIndex(uint8_t poseIdx) {
    AnimState target = static_cast<AnimState>(poseIdx % 4);
    if (!img_ || !prevImg_) {
        setPoseIndex(poseIdx);
        return;
    }
    if (target == state_ && !transitioning_) return;
    transitionTo(target);
}

void PetSlot::onTapped() {
    if (paused_) return;
    uint32_t nowMs = millis();
    if (nowMs - lastTapMs_ < 170) return;
    lastTapMs_ = nowMs;
    lastInteractionMs_ = nowMs;

    uint8_t nextPose = (static_cast<uint8_t>(state_) + 1) % 4;
    transitionTo(static_cast<AnimState>(nextPose));
    if (onManualPoseChanged_) {
        onManualPoseChanged_(nextPose);
    }
}

void PetSlot::transitionTo(AnimState nextState) {
    if (!img_ || !prevImg_) {
        state_ = nextState;
        return;
    }
    lv_anim_del(this, nullptr);

    const AnimState fromState = state_;
    state_ = nextState;
    breathPhase_ = 0;
    lastStepMs_ = millis();

    const lv_img_dsc_t* fromSrc = currentSrc_ ? currentSrc_ : spriteForState(fromState, 0);
    const lv_img_dsc_t* toSrc = spriteForState(state_, 0);
    currentSrc_ = toSrc;

    lv_img_set_src(prevImg_, fromSrc);
    lv_img_set_src(img_, toSrc);

    const int8_t fromRank = petElevationRank(fromState);
    const int8_t toRank = petElevationRank(state_);
    if (toRank > fromRank) {
        outEndY_ = -5;
        inStartY_ = 5;
    } else if (toRank < fromRank) {
        outEndY_ = 5;
        inStartY_ = -5;
    } else {
        outEndY_ = 0;
        inStartY_ = 0;
    }

    lv_obj_set_style_img_recolor(prevImg_, lv_color_hex(0xFFE082), 0);
    lv_obj_set_style_img_recolor(img_, lv_color_hex(0xFFE082), 0);
    lv_obj_clear_flag(prevImg_, LV_OBJ_FLAG_HIDDEN);

    transitioning_ = true;
    applyTransitionProgress(0);

    lv_anim_t a;
    lv_anim_init(&a);
    lv_anim_set_var(&a, this);
    lv_anim_set_values(&a, 0, 255);
    lv_anim_set_time(&a, 260);
    lv_anim_set_path_cb(&a, lv_anim_path_ease_in_out);
    lv_anim_set_exec_cb(&a, [](void* var, int32_t v) {
        static_cast<PetSlot*>(var)->applyTransitionProgress(v);
    });
    lv_anim_set_ready_cb(&a, [](lv_anim_t* anim) {
        static_cast<PetSlot*>(anim->var)->finishTransition();
    });
    lv_anim_start(&a);
}

void PetSlot::applyTransitionProgress(int32_t p) {
    if (!img_ || !prevImg_) return;
    if (p < 0) p = 0;
    if (p > 255) p = 255;

    const uint8_t inOpa = static_cast<uint8_t>(p);
    int32_t outRaw = ((255 - p) * 310) / 255;
    if (outRaw > 255) outRaw = 255;
    const uint8_t outOpa = static_cast<uint8_t>(outRaw);

    const int32_t midDist = (p <= 128) ? p : (255 - p);
    const uint8_t goldVeil = static_cast<uint8_t>((midDist * 64) / 128);

    const int16_t outY = static_cast<int16_t>((outEndY_ * p) / 255);
    const int16_t inY  = static_cast<int16_t>((inStartY_ * (255 - p)) / 255);

    lv_obj_set_style_img_opa(prevImg_, outOpa, 0);
    lv_obj_set_style_img_recolor_opa(prevImg_, goldVeil, 0);
    lv_obj_align(prevImg_, LV_ALIGN_CENTER, 0, outY);

    lv_obj_set_style_img_opa(img_, inOpa, 0);
    lv_obj_set_style_img_recolor_opa(img_, goldVeil, 0);
    lv_obj_align(img_, LV_ALIGN_CENTER, 0, inY);
}

void PetSlot::finishTransition() {
    transitioning_ = false;
    if (prevImg_) {
        lv_obj_add_flag(prevImg_, LV_OBJ_FLAG_HIDDEN);
        lv_obj_set_style_img_opa(prevImg_, LV_OPA_COVER, 0);
        lv_obj_set_style_img_recolor_opa(prevImg_, LV_OPA_TRANSP, 0);
    }
    if (img_) {
        lv_obj_set_style_img_opa(img_, LV_OPA_COVER, 0);
        lv_obj_set_style_img_recolor_opa(img_, LV_OPA_TRANSP, 0);
        lv_obj_center(img_);
    }
}

void PetSlot::tickAnimation() {
    if (paused_ || transitioning_ || !img_) return;
    const uint32_t nowMs = millis();

    if (nowMs - lastStepMs_ >= nextBreathIntervalMs_) {
        lastStepMs_ = nowMs;
        breathPhase_ = (breathPhase_ + 1) % 6;
        nextBreathIntervalMs_ = (state_ == AnimState::SLEEPING)
            ? randomRange(550, 700)
            : randomRange(430, 540);

        static constexpr uint8_t kBreathWave[6] = { 0, 1, 2, 2, 1, 0 };
        applySprite(spriteForState(state_, kBreathWave[breathPhase_]));
    }
}

void PetSlot::applySprite(const lv_img_dsc_t* src) {
    if (!img_ || !src || src == currentSrc_) return;
    currentSrc_ = src;
    lv_img_set_src(img_, src);
    lv_obj_center(img_);
}

} // namespace grs
