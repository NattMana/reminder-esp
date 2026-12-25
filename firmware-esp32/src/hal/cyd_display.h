#pragma once

#include <Arduino.h>
#include <lvgl.h>

namespace grs {

/**
 * ESP32-2432S028R ("CYD") Display (ILI9341/ST7789 on HSPI) & Touch (XPT2046 on dedicated VSPI)
 * with 240x20 partial SRAM buffer (9.6 KB — zero PSRAM required).
 */
class CydDisplay {
public:
    void begin();
    void setBacklightPercent(uint8_t pct);
};

} // namespace grs
