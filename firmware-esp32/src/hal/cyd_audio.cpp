#include "cyd_audio.h"
#include <driver/dac.h>
#include <math.h>

namespace grs {

static constexpr uint32_t kBeepIntervalMs        = 5000;   // Beep every 5 seconds while unhandled
static constexpr uint32_t kAcousticBurstWindowMs = 120000; // 2-minute active burst per trigger/repeat

// Precomputed 32-step sine table (-127..+127) for clean DAC synthesis
static const int8_t kSine32[32] = {
      0,  25,  49,  71,  90, 106, 117, 125,
    127, 125, 117, 106,  90,  71,  49,  25,
      0, -25, -49, -71, -90,-106,-117,-125,
   -127,-125,-117,-106, -90, -71, -49, -25
};

void CydAudio::begin(bool soundEnabled, uint8_t volumePercent) {
    soundEnabled_ = soundEnabled;
    volumePercent_ = volumePercent > 100 ? 100 : volumePercent;
    // Keep GPIO 26 quiet low at idle to eliminate SC8002B quiescent hiss
    dac_output_disable(DAC_CHANNEL_2);
    pinMode(CYD_SPEAKER_DAC_PIN, OUTPUT);
    digitalWrite(CYD_SPEAKER_DAC_PIN, LOW);
}

void CydAudio::setSoundEnabled(bool enabled) {
    soundEnabled_ = enabled;
    if (!enabled) {
        dac_output_disable(DAC_CHANNEL_2);
        digitalWrite(CYD_SPEAKER_DAC_PIN, LOW);
    }
}

void CydAudio::setVolumePercent(uint8_t pct) {
    volumePercent_ = pct > 100 ? 100 : pct;
}

void CydAudio::startAlertAcousticWindow() {
    uint32_t now = millis();
    acousticActive_ = true;
    windowStartMs_ = now;
    lastBeepMs_ = now - kBeepIntervalMs; // Fire initial chime immediately on next tick
}

void CydAudio::stopAlertAcousticWindow() {
    acousticActive_ = false;
    dac_output_disable(DAC_CHANNEL_2);
    digitalWrite(CYD_SPEAKER_DAC_PIN, LOW);
}

void CydAudio::playTestBeepOnce() {
    if (!soundEnabled_ || volumePercent_ == 0) return;
    playChimeBlockingShort();
}

void CydAudio::tick() {
    if (!acousticActive_) return;
    uint32_t now = millis();
    if (now - windowStartMs_ >= kAcousticBurstWindowMs) {
        acousticActive_ = false;
        return;
    }
    if (now - lastBeepMs_ >= kBeepIntervalMs) {
        lastBeepMs_ = now;
        if (soundEnabled_ && volumePercent_ > 0) {
            playChimeBlockingShort();
        }
    }
}

void CydAudio::playChimeBlockingShort() {
    // Two-note pleasant alert chime (A5 880Hz 85ms + D6 1175Hz 110ms)
    dac_output_enable(DAC_CHANNEL_2);
    playToneDac(880, 85);
    vTaskDelay(pdMS_TO_TICKS(25));
    playToneDac(1175, 110);
    // Ramp cleanly back to 0 and disable DAC to avoid pop/hiss
    dac_output_voltage(DAC_CHANNEL_2, 0);
    dac_output_disable(DAC_CHANNEL_2);
    pinMode(CYD_SPEAKER_DAC_PIN, OUTPUT);
    digitalWrite(CYD_SPEAKER_DAC_PIN, LOW);
}

void CydAudio::playToneDac(uint16_t freqHz, uint16_t durationMs) {
    if (freqHz == 0 || volumePercent_ == 0) return;
    // Cap peak swing to 72/127 (~1.85Vpp) because stock CYD SC8002B lacks an input divider
    const int32_t maxAmplitude = (72 * static_cast<int32_t>(volumePercent_)) / 100;
    if (maxAmplitude <= 0) return;

    const uint32_t stepPeriodUs = 1000000UL / (static_cast<uint32_t>(freqHz) * 32UL);
    const uint32_t endUs = micros() + (static_cast<uint32_t>(durationMs) * 1000UL);
    uint8_t idx = 0;

    while (static_cast<int32_t>(endUs - micros()) > 0) {
        int32_t sample = 128 + ((static_cast<int32_t>(kSine32[idx]) * maxAmplitude) / 127);
        if (sample < 0) sample = 0;
        if (sample > 255) sample = 255;
        dac_output_voltage(DAC_CHANNEL_2, static_cast<uint8_t>(sample));
        idx = (idx + 1) & 0x1F;
        delayMicroseconds(stepPeriodUs);
    }
}

} // namespace grs
