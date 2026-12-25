#pragma once

#include <Arduino.h>

namespace grs {

/**
 * Drives CYD onboard SC8002B mono speaker amplifier on GPIO 26 (DAC2).
 * - Software volume 0..100% scaled within linear non-clipping DAC swing.
 * - Sound On/Off persisted in NVS.
 * - Beeps every 5 seconds while an alert is unhandled (within 2-minute active acoustic burst,
 *   re-armed automatically on Repeat Notification follow-ups).
 */
class CydAudio {
public:
    void begin(bool soundEnabled, uint8_t volumePercent);
    void setSoundEnabled(bool enabled);
    void setVolumePercent(uint8_t pct);

    bool isSoundEnabled() const { return soundEnabled_; }
    uint8_t volumePercent() const { return volumePercent_; }

    void startAlertAcousticWindow();
    void stopAlertAcousticWindow();
    void playTestBeepOnce();

    // Called periodically from Core 1 SchedulerTask (every ~50ms)
    void tick();

private:
    volatile bool soundEnabled_ = true;
    volatile uint8_t volumePercent_ = 75;
    volatile bool acousticActive_ = false;
    uint32_t windowStartMs_ = 0;
    uint32_t lastBeepMs_ = 0;

    void playChimeBlockingShort();
    void playToneDac(uint16_t freqHz, uint16_t durationMs);
};

} // namespace grs
