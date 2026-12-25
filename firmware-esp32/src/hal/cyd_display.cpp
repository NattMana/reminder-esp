#include "cyd_display.h"
#include <SPI.h>
#include <TFT_eSPI.h>
#include <algorithm>

namespace grs {

static constexpr uint16_t kScreenWidth  = 240;
static constexpr uint16_t kScreenHeight = 320;
static constexpr uint16_t kBufLines     = 20;

// Portrait rotation 0. Raw X is the 0xD1 channel and runs right-to-left.
// Adjust these bounds after measuring the four corners on the actual panel.
static constexpr int32_t kRawXLeft = 3750, kRawXRight = 220;
static constexpr int32_t kRawYTop = 280, kRawYBottom = 3850;

static TFT_eSPI sTft = TFT_eSPI(kScreenWidth, kScreenHeight);
static SPIClass sTouchSpi = SPIClass(VSPI);
static const SPISettings kXpt2046SpiSettings(2500000, MSBFIRST, SPI_MODE0);

static lv_disp_draw_buf_t sDrawBuf;
static lv_color_t sBuf1[kScreenWidth * kBufLines]; // 9,600 bytes static internal DRAM

static uint16_t xpt2046Transfer12(uint8_t cmd) {
    sTouchSpi.transfer(cmd);
    uint8_t hi = sTouchSpi.transfer(0x00);
    uint8_t lo = sTouchSpi.transfer(0x00);
    return ((static_cast<uint16_t>(hi) << 8) | lo) >> 3;
}

static uint16_t median3(uint16_t a, uint16_t b, uint16_t c) {
    if (a > b) std::swap(a, b);
    if (b > c) std::swap(b, c);
    if (a > b) std::swap(a, b);
    return b;
}

static bool readXpt2046Raw(uint16_t& outX, uint16_t& outY) {
    // CYD XPT2046 PENIRQ on GPIO 36 is active LOW when pressed
    if (digitalRead(CYD_TOUCH_IRQ) != LOW) {
        return false;
    }

    sTouchSpi.beginTransaction(kXpt2046SpiSettings);
    digitalWrite(CYD_TOUCH_CS, LOW);

    uint16_t z1 = xpt2046Transfer12(0xB1);
    uint16_t z2 = xpt2046Transfer12(0xC1);
    int32_t pressure = static_cast<int32_t>(z1) + 4095 - static_cast<int32_t>(z2);

    uint16_t xs[3], ys[3];
    for (int i = 0; i < 3; ++i) {
        xs[i] = xpt2046Transfer12(0xD1);
        ys[i] = xpt2046Transfer12(0x91);
    }
    // Power down ADC & re-enable PENIRQ before releasing CS
    xpt2046Transfer12(0x90);

    digitalWrite(CYD_TOUCH_CS, HIGH);
    sTouchSpi.endTransaction();

    if (pressure < 350) {
        return false;
    }
    outX = median3(xs[0], xs[1], xs[2]);
    outY = median3(ys[0], ys[1], ys[2]);
    return (outX > 100 && outX < 4000 && outY > 100 && outY < 4000);
}

static void lvglFlushCb(lv_disp_drv_t* disp, const lv_area_t* area, lv_color_t* color_p) {
    uint32_t w = (area->x2 - area->x1 + 1);
    uint32_t h = (area->y2 - area->y1 + 1);

    sTft.startWrite();
    sTft.setAddrWindow(area->x1, area->y1, w, h);
    // Native LVGL RGB565 words, swapped once by TFT_eSPI. This is a
    // synchronous SPI transfer; the buffer is free after endWrite().
    sTft.pushColors(reinterpret_cast<uint16_t*>(&color_p->full), w * h, true);
    sTft.endWrite();

    lv_disp_flush_ready(disp);
}

static void lvglTouchReadCb(lv_indev_drv_t* indev_drv, lv_indev_data_t* data) {
    (void)indev_drv;
    static bool pressed = false;
    static uint8_t downSamples = 0, upSamples = 0;
    static lv_point_t lastPoint = {0, 0};
    uint16_t rawX = 0, rawY = 0;
    if (readXpt2046Raw(rawX, rawY)) {
        int32_t x = map(rawX, kRawXLeft, kRawXRight, 0, kScreenWidth - 1);
        int32_t y = map(rawY, kRawYTop, kRawYBottom, 0, kScreenHeight - 1);
        lastPoint.x = constrain(x, 0, kScreenWidth - 1);
        lastPoint.y = constrain(y, 0, kScreenHeight - 1);
        upSamples = 0;
        if (downSamples < 2) ++downSamples;
        if (downSamples >= 2) pressed = true;
#if defined(CYD_TOUCH_DEBUG) && CYD_TOUCH_DEBUG
        static uint32_t lastLogMs = 0;
        if (millis() - lastLogMs >= 200) {
            lastLogMs = millis();
            Serial.printf("[Touch] (%u,%u) -> (%d,%d)\n", rawX, rawY, lastPoint.x, lastPoint.y);
        }
#endif
    } else {
        downSamples = 0;
        if (upSamples < 2) ++upSamples;
        if (upSamples >= 2) pressed = false;
    }
    data->point = lastPoint;
    data->state = pressed ? LV_INDEV_STATE_PR : LV_INDEV_STATE_REL;
}

void CydDisplay::begin() {
    // Backlight PWM on GPIO 21 (Channel 0, 5kHz, 8-bit)
    ledcSetup(0, 5000, 8);
    ledcAttachPin(TFT_BL, 0);
    setBacklightPercent(85);

    sTft.begin();
    sTft.setRotation(0); // Portrait 240x320
    sTft.invertDisplay(CYD_INVERT_DISPLAY != 0);
    sTft.fillScreen(TFT_BLACK);

    // Initialize dedicated VSPI bus for CYD XPT2046 touch controller
    pinMode(CYD_TOUCH_IRQ, INPUT); // GPIO 36 input-only with board pullup
    pinMode(CYD_TOUCH_CS, OUTPUT);
    digitalWrite(CYD_TOUCH_CS, HIGH);
    sTouchSpi.begin(CYD_TOUCH_CLK, CYD_TOUCH_MISO, CYD_TOUCH_MOSI, CYD_TOUCH_CS);

    lv_init();
    lv_disp_draw_buf_init(&sDrawBuf, sBuf1, nullptr, kScreenWidth * kBufLines);

    static lv_disp_drv_t dispDrv;
    lv_disp_drv_init(&dispDrv);
    dispDrv.hor_res = kScreenWidth;
    dispDrv.ver_res = kScreenHeight;
    dispDrv.flush_cb = lvglFlushCb;
    dispDrv.draw_buf = &sDrawBuf;
    lv_disp_drv_register(&dispDrv);

#if defined(CYD_COLOR_BARS) && CYD_COLOR_BARS
    // Diagnostic overlay goes through LVGL and the normal flush path.
    lv_obj_t* bars = lv_obj_create(lv_layer_top());
    lv_obj_remove_style_all(bars);
    lv_obj_set_size(bars, kScreenWidth, kScreenHeight);
    lv_obj_clear_flag(bars, LV_OBJ_FLAG_CLICKABLE | LV_OBJ_FLAG_SCROLLABLE);
    const uint32_t colors[] = {0xFF0000, 0x00FF00, 0x0000FF, 0xFFFFFF, 0x000000};
    for (unsigned i = 0; i < 5; ++i) {
        lv_obj_t* bar = lv_obj_create(bars);
        lv_obj_remove_style_all(bar);
        lv_obj_set_pos(bar, 0, i * 64);
        lv_obj_set_size(bar, kScreenWidth, 64);
        lv_obj_set_style_bg_color(bar, lv_color_hex(colors[i]), 0);
        lv_obj_set_style_bg_opa(bar, LV_OPA_COVER, 0);
        lv_obj_clear_flag(bar, LV_OBJ_FLAG_CLICKABLE | LV_OBJ_FLAG_SCROLLABLE);
    }
    lv_timer_t* hideBars = lv_timer_create([](lv_timer_t* timer) {
        lv_obj_del(static_cast<lv_obj_t*>(timer->user_data));
        lv_timer_del(timer);
    }, 4000, bars);
    (void)hideBars;
#endif

    static lv_indev_drv_t indevDrv;
    lv_indev_drv_init(&indevDrv);
    indevDrv.type = LV_INDEV_TYPE_POINTER;
    indevDrv.read_cb = lvglTouchReadCb;
    lv_indev_drv_register(&indevDrv);
}

void CydDisplay::setBacklightPercent(uint8_t pct) {
    uint8_t clamped = pct > 100 ? 100 : pct;
    uint32_t duty = (clamped * 255U) / 100U;
    ledcWrite(0, duty);
}

} // namespace grs
