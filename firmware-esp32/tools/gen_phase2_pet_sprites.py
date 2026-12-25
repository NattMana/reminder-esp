#!/usr/bin/env python3
"""
Phase 2 Virtual Character Sprite Compiler for ESP32-2432S028R (LVGL 8.3/8.4, NO PSRAM)
Source Reference: `assets/image_016a49.jpg` (1024x768 @ exact 8x8 pixel-art grid = 128x96 logical canvas).

Extracts the authentic Sitting Meditation and Standing figures on pink lotus pedestals with glowing halos
into a shared 50x86 logical pixel grid (resized to 72x124 within the 96x128 slot),
quantizes into a shared 256-color palette (`LV_IMG_CF_INDEXED_8BIT` with index 0 transparent),
and synthesizes 14 crisp pixel-art animation frames stored 100% in SPI Flash `.rodata`:
  - SITTING_MEDITATION idle: base, inhale+halo shimmer, serene soft-gaze/blink, warm halo pulse (4f)
  - STANDING idle:           base, inhale+robe sway, serene soft-gaze/blink, warm halo pulse (4f)
  - SLEEPING quiet idle:     peaceful night-ambient rest + dimmed warm amber halo, slow deep inhale (2f)
  - TRANSITION (Stand<->Sit): 4 crisp pixel-art posture & lotus keyframes (played fwd & rev) (4f)
"""

import math
import sys
from pathlib import Path
import numpy as np
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent.parent
REF_IMAGE = ROOT / "assets" / "image_016a49.jpg"
OUT_C_PATH = ROOT / "firmware-esp32" / "src" / "ui" / "pet_sprites.c"
OUT_H_PATH = ROOT / "firmware-esp32" / "src" / "ui" / "pet_sprites.h"

LOGICAL_W = 50
LOGICAL_H = 86
OUT_W = 72
OUT_H = 124


def extract_logical_canvas(img_path: Path) -> tuple[np.ndarray, np.ndarray]:
    arr = np.array(Image.open(img_path).convert("RGB"), dtype=np.uint8)
    if arr.shape[0] != 768 or arr.shape[1] != 1024:
        arr = np.array(
            Image.open(img_path).convert("RGB").resize((1024, 768), Image.Resampling.NEAREST),
            dtype=np.uint8,
        )

    # Sample median of center 4x4 inside each 8x8 pixel block to eliminate all JPEG edge ringing
    grid = np.zeros((96, 128, 3), dtype=np.uint8)
    for y in range(96):
        for x in range(128):
            patch = arr[y * 8 + 2 : y * 8 + 6, x * 8 + 2 : x * 8 + 6].reshape(-1, 3)
            grid[y, x] = np.median(patch, axis=0).astype(np.uint8)

    bg = np.median(grid[:4, :4].reshape(-1, 3), axis=0).astype(np.float32)
    fg_mask = np.linalg.norm(grid.astype(np.float32) - bg, axis=2) > 21.0

    rgba = np.zeros((96, 128, 4), dtype=np.uint8)
    rgba[:, :, :3] = grid
    rgba[:, :, 3] = np.where(fg_mask, 255, 0).astype(np.uint8)
    rgba[~fg_mask, :3] = 0
    return rgba, bg


def is_halo_ring_pixel(rgb: np.ndarray, x: int, y: int, halo_cx: float, halo_cy: float) -> bool:
    """Matches ONLY the golden halo ring outside the head/hair silhouette (never face/chin skin)."""
    if 18 <= x <= 31 and (halo_cy - 3.0) <= y <= (halo_cy + 11.5):
        return False
    dist = math.hypot(x - halo_cx, y - halo_cy)
    if dist < 6.4 or dist > 14.2:
        return False
    r, g, b = int(rgb[0]), int(rgb[1]), int(rgb[2])
    return r > 195 and g > 135 and (r - b) > 50


def tint_halo(
    frame: np.ndarray,
    halo_cy: float,
    brightness_mul: float,
    warm_shift: int = 0,
    halo_cx: float = 24.5,
) -> np.ndarray:
    out = frame.copy()
    y_min = max(0, int(halo_cy - 15))
    y_max = min(LOGICAL_H, int(halo_cy + 15))
    for y in range(y_min, y_max):
        for x in range(LOGICAL_W):
            if out[y, x, 3] == 0:
                continue
            rgb = out[y, x, :3]
            if is_halo_ring_pixel(rgb, x, y, halo_cx, halo_cy):
                r = np.clip(int(rgb[0] * brightness_mul) + warm_shift, 0, 255)
                g = np.clip(int(rgb[1] * brightness_mul) + (warm_shift // 2), 0, 255)
                b = np.clip(int(rgb[2] * brightness_mul), 0, 255)
                out[y, x, :3] = [r, g, b]
    return out


def tint_ambient(frame: np.ndarray, mul_r: float, mul_g: float, mul_b: float) -> np.ndarray:
    out = frame.copy()
    mask = out[:, :, 3] > 0
    out[mask, 0] = np.clip(out[mask, 0].astype(np.float32) * mul_r, 0, 255).astype(np.uint8)
    out[mask, 1] = np.clip(out[mask, 1].astype(np.float32) * mul_g, 0, 255).astype(np.uint8)
    out[mask, 2] = np.clip(out[mask, 2].astype(np.float32) * mul_b, 0, 255).astype(np.uint8)
    return out


def close_eyes(frame: np.ndarray, eye_y: int) -> np.ndarray:
    """Replace the open eyes with gently curved closed eyelids."""
    out = frame.copy()
    for left in (21, 26):
        for x in range(left, left + 3):
            for y in range(eye_y - 1, eye_y + 2):
                out[y, x] = frame[eye_y + 2, x]
        for x, y in ((left, eye_y - 1), (left + 1, eye_y), (left + 2, eye_y - 1)):
            out[y, x] = [112, 65, 43, 255]
    return out


def close_mouth(frame: np.ndarray, mouth_y: int) -> np.ndarray:
    """Use a small closed lip line in every pose and animation frame."""
    out = frame.copy()
    skin = frame[mouth_y - 2, 21].copy()
    out[mouth_y - 1:mouth_y + 2, 21:29] = skin
    out[mouth_y, 23:27] = [132, 73, 46, 255]
    return out


def make_sit_frames(sit_base: np.ndarray) -> list[tuple[str, np.ndarray]]:
    # Sitting halo center is around (24.5, 25.5)
    f0 = sit_base.copy()

    # 1: Gentle breath inhale (upper body + head + halo + mudra hands y=13..59 shift up 1 logical px; lotus anchored)
    f1 = sit_base.copy()
    f1[12:59, :, :] = sit_base[13:60, :, :]
    f1 = tint_halo(f1, halo_cy=24.5, brightness_mul=1.06, warm_shift=8)

    # 2: Peaceful soft-open meditative gaze / blink subtle variation (rows y=28..29 eye region)
    f2 = sit_base.copy()

    # 3: Golden halo shimmer pulse (warm radiance breathing while body is serene)
    f3 = tint_halo(sit_base, halo_cy=25.5, brightness_mul=1.10, warm_shift=14)

    return [
        ("sit_idle_0", f0),
        ("sit_idle_1", f1),
        ("sit_idle_2", f2),
        ("sit_idle_3", f3),
    ]


def make_stand_frames(std_base: np.ndarray) -> list[tuple[str, np.ndarray]]:
    # Standing halo center is around (24.5, 12.5)
    f0 = std_base.copy()

    # 1: Gentle breath inhale + subtle lower robe drape sway (head/torso/hand y=1..54 rise 1px; feet/lotus y=70..85 anchored)
    f1 = std_base.copy()
    f1[0:54, :, :] = std_base[1:55, :, :]
    for y in range(56, 66):
        for x in range(18, 34):
            if std_base[y, x, 3] > 0 and std_base[y, x - 1, 3] > 0:
                f1[y, x] = std_base[y, x - 1]
    f1 = tint_halo(f1, halo_cy=11.5, brightness_mul=1.06, warm_shift=8)

    # 2: Peaceful soft-open gaze / blink frame (standing eyes sit at y=16, x=22 & 27)
    f2 = std_base.copy()

    # 3: Golden halo radiance shimmer
    f3 = tint_halo(std_base, halo_cy=12.5, brightness_mul=1.10, warm_shift=14)

    return [
        ("std_idle_0", f0),
        ("std_idle_1", f1),
        ("std_idle_2", f2),
        ("std_idle_3", f3),
    ]


def make_sleep_frames(sit_base: np.ndarray) -> list[tuple[str, np.ndarray]]:
    # Sleeping / quiet-night serenity: uniform cozy evening ambient tint (0.86x warm) + dimmed amber halo ring
    # with head/halo gently bowed +1px down in restful meditation (preserving natural face skin!)
    bowed = sit_base.copy()
    bowed[14:37, :, :] = 0
    bowed[15:38, :, :] = sit_base[14:37, :, :]

    slp0 = tint_ambient(bowed, mul_r=0.88, mul_g=0.84, mul_b=0.86)
    slp0 = tint_halo(slp0, halo_cy=26.5, brightness_mul=0.68, warm_shift=-4)

    # Slow deep sleep breath inhale (chest/shoulders y=38..58 swell 1px up while head stays bowed & lotus stays anchored)
    slp1_body = bowed.copy()
    slp1_body[37:58, :, :] = bowed[38:59, :, :]
    slp1 = tint_ambient(slp1_body, mul_r=0.90, mul_g=0.86, mul_b=0.88)
    slp1 = tint_halo(slp1, halo_cy=26.5, brightness_mul=0.76, warm_shift=4)

    return [
        ("slp_idle_0", slp0),
        ("slp_idle_1", slp1),
    ]


def make_transition_frames(std_base: np.ndarray, sit_base: np.ndarray) -> list[tuple[str, np.ndarray]]:
    """
    4 crisp pixel-art transition keyframes between Standing (head top y=1) and Sitting Meditation (head top y=14)
    using complete intact lotus pedestals and clean robe/posture descent (zero clipped petals or gap lines).
    """
    frames: list[tuple[str, np.ndarray]] = []

    # Keyframe 0 (25% Sit): Standing figure lowers 3px into soft knee bend on complete standing pink lotus
    t0 = np.zeros((LOGICAL_H, LOGICAL_W, 4), dtype=np.uint8)
    t0[3:72, :, :] = std_base[0:69, :, :]
    t0[71:LOGICAL_H, :, :] = std_base[71:LOGICAL_H, :, :]
    t0 = tint_halo(t0, halo_cy=15.5, brightness_mul=1.06, warm_shift=8)
    frames.append(("trans_0", t0))

    # Keyframe 1 (50% Sit): Mid-descent (lowered 7px), robe folds begin widening at knees above standing lotus
    t1 = np.zeros((LOGICAL_H, LOGICAL_W, 4), dtype=np.uint8)
    t1[7:72, :, :] = std_base[0:65, :, :]
    for y in range(64, 72):
        for x in range(13, 37):
            if t1[y, x, 3] == 0 and sit_base[y, x, 3] > 0:
                t1[y, x] = sit_base[y, x]
    t1[71:LOGICAL_H, :, :] = std_base[71:LOGICAL_H, :, :]
    t1 = tint_halo(t1, halo_cy=19.5, brightness_mul=1.09, warm_shift=12)
    frames.append(("trans_1", t1))

    # Keyframe 2 (75% Sit): Settling into lotus posture (2px above seated rest) on full wide pink lotus pedestal
    t2 = sit_base.copy()
    t2[12:70, :, :] = sit_base[14:72, :, :]
    # Bridge the 2-row cushion/hem seam cleanly using lower saffron robe pixels (row 69 without dark bottom outline)
    t2[70, :, :] = sit_base[69, :, :]
    t2[71, :, :] = sit_base[71, :, :]
    t2[72:LOGICAL_H, :, :] = sit_base[72:LOGICAL_H, :, :]
    t2 = tint_halo(t2, halo_cy=23.5, brightness_mul=1.09, warm_shift=12)
    frames.append(("trans_2", t2))

    # Keyframe 3 (90% Sit): Gentle 1px cushion settle into final seated meditation on full wide pink lotus
    t3 = sit_base.copy()
    t3[13:71, :, :] = sit_base[14:72, :, :]
    t3[71:LOGICAL_H, :, :] = sit_base[71:LOGICAL_H, :, :]
    t3 = tint_halo(t3, halo_cy=24.5, brightness_mul=1.05, warm_shift=6)
    frames.append(("trans_3", t3))

    return frames


def resize_nearest(logical_rgba: np.ndarray) -> np.ndarray:
    return np.asarray(Image.fromarray(logical_rgba, mode="RGBA").resize(
        (OUT_W, OUT_H), Image.Resampling.NEAREST
    ))


def build_shared_palette_and_indices(
    frames_rgba: list[tuple[str, np.ndarray]]
) -> tuple[np.ndarray, np.ndarray, dict[str, np.ndarray]]:
    fg_pixels = []
    for _, fr in frames_rgba:
        mask = fr[:, :, 3] > 0
        fg_pixels.append(fr[mask, :3])
    all_fg = np.concatenate(fg_pixels, axis=0)

    unique_colors = np.unique(all_fg, axis=0)
    print(f"Total unique foreground RGB colors across all 14 frames: {len(unique_colors)}")

    palette_bgra = np.zeros((256, 4), dtype=np.uint8)
    palette_bgra[0] = [0, 0, 0, 0]  # Index 0: completely transparent

    if len(unique_colors) <= 255:
        palette_rgb = unique_colors
    else:
        sample_img = Image.fromarray(all_fg.reshape(1, -1, 3), mode="RGB")
        q_img = sample_img.quantize(colors=255, method=Image.Quantize.MEDIANCUT)
        raw_pal = q_img.getpalette()[: 255 * 3]
        palette_rgb = np.array(raw_pal, dtype=np.uint8).reshape(-1, 3)

    for idx in range(len(palette_rgb)):
        r, g, b = palette_rgb[idx]
        # LVGL lv_color32_t little-endian byte order: [blue, green, red, alpha]
        palette_bgra[idx + 1] = [b, g, r, 255]

    pal_f = palette_rgb.astype(np.int32)
    indexed_by_name: dict[str, np.ndarray] = {}

    for name, fr in frames_rgba:
        up = resize_nearest(fr)
        h, w, _ = up.shape
        idx_arr = np.zeros((h, w), dtype=np.uint8)
        mask = up[:, :, 3] > 0
        pts = up[mask, :3].astype(np.int32)
        dists = ((pts[:, None, :] - pal_f[None, :, :]) ** 2).sum(axis=2)
        best = np.argmin(dists, axis=1).astype(np.uint8) + 1
        idx_arr[mask] = best
        indexed_by_name[name] = idx_arr

    return palette_bgra, palette_rgb, indexed_by_name


def emit_c_and_h(
    palette_bgra: np.ndarray,
    frames_order: list[str],
    indexed_by_name: dict[str, np.ndarray],
) -> None:
    pal_bytes = palette_bgra.reshape(-1).tolist()

    h_lines = [
        "#pragma once",
        "#include <lvgl.h>",
        "",
        "/* Auto-generated Phase 2 16-bit Pixel Art Sprites from assets/image_016a49.jpg */",
        f"#define GRS_PET_SPRITE_W {OUT_W}",
        f"#define GRS_PET_SPRITE_H {OUT_H}",
        "",
        "#ifdef __cplusplus",
        'extern "C" {',
        "#endif",
        "",
    ]
    for name in frames_order:
        h_lines.append(f"extern const lv_img_dsc_t grs_pet_{name};")
    h_lines += [
        "",
        "#ifdef __cplusplus",
        "}",
        "#endif",
        "",
    ]
    OUT_H_PATH.write_text("\n".join(h_lines), encoding="utf-8")

    c_lines = [
        '#include "pet_sprites.h"',
        "",
        "/* Stored 100% in SPI Flash (.rodata) as LV_IMG_CF_INDEXED_8BIT (0 bytes SRAM framebuffer) */",
        "",
    ]

    total_flash_bytes = 0
    for name in frames_order:
        pix_bytes = indexed_by_name[name].reshape(-1).tolist()
        combined = pal_bytes + pix_bytes
        total_flash_bytes += len(combined)

        c_lines.append(
            f"static const LV_ATTRIBUTE_MEM_ALIGN LV_ATTRIBUTE_LARGE_CONST uint8_t grs_pet_{name}_map[] = {{"
        )
        for i in range(0, len(combined), 24):
            chunk = ",".join(f"0x{b:02x}" for b in combined[i : i + 24])
            c_lines.append(f"    {chunk},")
        c_lines.append("};\n")

        c_lines.append(f"const lv_img_dsc_t grs_pet_{name} = {{")
        c_lines.append("    .header.cf = LV_IMG_CF_INDEXED_8BIT,")
        c_lines.append("    .header.always_zero = 0,")
        c_lines.append("    .header.reserved = 0,")
        c_lines.append(f"    .header.w = {OUT_W},")
        c_lines.append(f"    .header.h = {OUT_H},")
        c_lines.append(f"    .data_size = sizeof(grs_pet_{name}_map),")
        c_lines.append(f"    .data = grs_pet_{name}_map,")
        c_lines.append("};\n")

    OUT_C_PATH.write_text("\n".join(c_lines), encoding="utf-8")
    print(
        f"Generated {OUT_C_PATH.name}: {len(frames_order)} frames ({OUT_W}x{OUT_H}), "
        f"total Flash = {total_flash_bytes:,} bytes ({total_flash_bytes/1024:.1f} KB)"
    )


def save_quantized_contact_sheet_preview(
    frames_order: list[str],
    palette_rgb: np.ndarray,
    indexed_by_name: dict[str, np.ndarray],
    out_png: Path,
) -> None:
    """Renders the preview directly from the final quantized 8-bit indexed LVGL buffers."""
    cols = 7
    rows = 2
    cell_w = OUT_W + 16
    cell_h = OUT_H + 28
    bg_rgb = np.array([20, 19, 33], dtype=np.uint8)
    sheet = Image.new("RGB", (cols * cell_w + 16, rows * cell_h + 16), tuple(int(x) for x in bg_rgb))
    draw = ImageDraw.Draw(sheet)

    lut = np.zeros((256, 3), dtype=np.uint8)
    lut[0] = bg_rgb
    lut[1 : 1 + len(palette_rgb)] = palette_rgb

    for idx, name in enumerate(frames_order):
        r = idx // cols
        c = idx % cols
        ox = 12 + c * cell_w
        oy = 10 + r * cell_h
        idx_buf = indexed_by_name[name]
        rgb_img = Image.fromarray(lut[idx_buf], mode="RGB")
        sheet.paste(rgb_img, (ox, oy))
        draw.rectangle([ox - 1, oy - 1, ox + OUT_W, oy + OUT_H], outline=(70, 62, 96), width=1)
        draw.text((ox + 4, oy + OUT_H + 4), name, fill=(232, 180, 210))

    out_png.parent.mkdir(parents=True, exist_ok=True)
    sheet.save(out_png)
    print(f"Saved quantized LVGL contact sheet preview: {out_png}")


def main() -> None:
    rgba_canvas, _ = extract_logical_canvas(REF_IMAGE)
    sit_base = close_mouth(close_eyes(rgba_canvas[5:91, 10:60].copy(), 29), 34)
    std_base = close_mouth(close_eyes(rgba_canvas[5:91, 69:119].copy(), 16), 21)

    all_frames: list[tuple[str, np.ndarray]] = []
    all_frames.extend(make_sit_frames(sit_base))
    all_frames.extend(make_stand_frames(std_base))
    all_frames.extend(make_sleep_frames(sit_base))
    all_frames.extend(make_transition_frames(std_base, sit_base))

    palette_bgra, palette_rgb, indexed_by_name = build_shared_palette_and_indices(all_frames)
    frames_order = [name for name, _ in all_frames]
    emit_c_and_h(palette_bgra, frames_order, indexed_by_name)

    if len(sys.argv) > 1:
        save_quantized_contact_sheet_preview(frames_order, palette_rgb, indexed_by_name, Path(sys.argv[1]))


if __name__ == "__main__":
    main()
