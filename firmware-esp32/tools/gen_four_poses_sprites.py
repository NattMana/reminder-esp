#!/usr/bin/env python3
"""
Generates pixel-exact LVGL 8.3 `LV_IMG_CF_INDEXED_8BIT` sprites for all 4 Buddha poses
directly from `firmware-esp32/assets/buddha_four_poses_reference.png` (1152x864 = 4.5x of native 256x192 pixel grid):
  0: meditation (1. นั่งสมาธิ / MEDITATION)
  1: stand      (2. ท่ายืน / STAND)
  2: blessing   (3. ประทานพร / BLESSING)
  3: sleep      (4. นอน / SLEEP)

Animation Design:
  - Smooth inhale / exhale breathing idle across all 4 poses (0px -> +1px -> +2px -> +1px -> 0px on 2x ART_HOME;
    proportional 0px -> +1px -> +1px -> 0px on 1x DASHBOARD PetSlot).
  - Golden halo brightness is 100% CONSTANT and STEADY across every frame (zero halo flicker/pulsing).
  - Pink lotus pedestal (and crossed legs / feet / propped sleeping head) remains 100% anchored.
"""

from collections import deque
from pathlib import Path
import sys
import numpy as np
from PIL import Image, ImageDraw, ImageOps

ROOT = Path(__file__).resolve().parent.parent
REF_PNG = ROOT / "assets" / "buddha_four_poses_reference.png"
FOREST_PNG = ROOT / "assets" / "forest_time_reference.png"
UI_DIR = ROOT / "src" / "ui"

POSE_NAMES = ["meditation", "stand", "blessing", "sleep"]


def extract_native_poses_256x192(ref_path: Path) -> dict[str, np.ndarray]:
    arr = np.array(Image.open(ref_path).convert("RGB"))
    if arr.shape != (864, 1152, 3):
        arr = np.array(
            Image.open(ref_path).convert("RGB").resize((1152, 864), Image.Resampling.NEAREST)
        )

    grid = np.zeros((192, 256, 3), dtype=np.uint8)
    for gy in range(192):
        y0 = int(np.floor(gy * 4.5)) + 1
        y1 = int(np.ceil((gy + 1) * 4.5)) - 1
        for gx in range(256):
            x0 = int(np.floor(gx * 4.5)) + 1
            x1 = int(np.ceil((gx + 1) * 4.5)) - 1
            grid[gy, gx] = np.median(arr[y0:y1, x0:x1].reshape(-1, 3), axis=0).astype(np.uint8)

    dr = grid[:, :, 0].astype(np.float32) - 42.0
    dg = grid[:, :, 1].astype(np.float32) - 47.0
    db = grid[:, :, 2].astype(np.float32) - 51.0
    dist = np.sqrt(dr * dr + dg * dg + db * db)
    is_slate_bg = (dist < 16.5) & ((grid[:, :, 2].astype(np.int16) - grid[:, :, 0].astype(np.int16)) >= 2)
    fg = ~is_slate_bg

    visited = np.zeros((192, 256), dtype=bool)
    comps = []
    for y in range(192):
        for x in range(256):
            if fg[y, x] and not visited[y, x]:
                q = deque([(y, x)])
                visited[y, x] = True
                pts = []
                minx = maxx = x
                miny = maxy = y
                while q:
                    cy, cx = q.popleft()
                    pts.append((cy, cx))
                    minx, maxx = min(minx, cx), max(maxx, cx)
                    miny, maxy = min(miny, cy), max(maxy, cy)
                    for ny, nx in ((cy - 1, cx), (cy + 1, cx), (cy, cx - 1), (cy, cx + 1)):
                        if 0 <= ny < 192 and 0 <= nx < 256 and fg[ny, nx] and not visited[ny, nx]:
                            visited[ny, nx] = True
                            q.append((ny, nx))
                if len(pts) > 500:
                    comps.append((minx, miny, maxx + 1, maxy + 1, pts))

    assert len(comps) == 4, f"Expected 4 pose components, got {len(comps)}"

    def pose_sort_key(c):
        x0, y0, _, _, _ = c
        if y0 < 50 and x0 < 128:
            return 0  # 1. meditation
        if y0 < 50 and x0 >= 128:
            return 1  # 2. stand
        if y0 >= 50 and x0 < 128:
            return 2  # 3. blessing
        return 3      # 4. sleep

    comps.sort(key=pose_sort_key)

    poses: dict[str, np.ndarray] = {}
    for name, (x0, y0, x1, y1, pts) in zip(POSE_NAMES, comps):
        pw, ph = x1 - x0, y1 - y0
        rgba = np.zeros((ph, pw, 4), dtype=np.uint8)
        for cy, cx in pts:
            rgba[cy - y0, cx - x0, :3] = grid[cy, cx]
            rgba[cy - y0, cx - x0, 3] = 255

        # Remove outer halo anti-aliasing blend pixels while keeping 100% of body/robe/lotus outlines
        for _ in range(2):
            to_clear = []
            for py in range(ph):
                for px in range(pw):
                    if rgba[py, px, 3] == 0:
                        continue
                    r, g, b = int(rgba[py, px, 0]), int(rgba[py, px, 1]), int(rgba[py, px, 2])
                    if r >= 175:
                        continue
                    touches_bg = False
                    touches_gold_halo = False
                    touches_non_halo_outline = False
                    for dy in (-1, 0, 1):
                        for dx in (-1, 0, 1):
                            if dy == 0 and dx == 0:
                                continue
                            ny, nx = py + dy, px + dx
                            if not (0 <= ny < ph and 0 <= nx < pw) or rgba[ny, nx, 3] == 0:
                                if abs(dy) + abs(dx) == 1:
                                    touches_bg = True
                            else:
                                nr, ng, nb = int(rgba[ny, nx, 0]), int(rgba[ny, nx, 1]), int(rgba[ny, nx, 2])
                                if nr >= 205 and ng >= 145 and (nr - nb) >= 75:
                                    touches_gold_halo = True
                                elif nr >= 140 and (nb > ng or (nr - ng) > 65):
                                    touches_non_halo_outline = True
                    if touches_bg and touches_gold_halo and not touches_non_halo_outline:
                        to_clear.append((py, px))
            for py, px in to_clear:
                rgba[py, px] = [0, 0, 0, 0]

        ys, xs = np.where(rgba[:, :, 3] > 0)
        rgba = rgba[ys.min() : ys.max() + 1, xs.min() : xs.max() + 1].copy()
        poses[name] = rgba
        print(f"Extracted native 1x pose '{name}': {rgba.shape[1]}x{rgba.shape[0]} px")

    return poses


def make_breathing_frame_2x(rgba_1x: np.ndarray, pose: str, lift_px: int) -> np.ndarray:
    """
    2x integer pixel-art sprite for 240x320 ART_HOME with 2px top headroom for `lift_px` in {0, 1, 2}.
    - Halo brightness stays 100% steady and constant across all frames.
    - Lotus pedestal (and lower legs/feet or propped sleeping head/halo) stays 100% anchored.
    """
    h1, w1, _ = rgba_1x.shape
    up = np.asarray(
        Image.fromarray(rgba_1x, "RGBA").resize((w1 * 2, h1 * 2), Image.Resampling.NEAREST)
    )
    pad_top = 2
    H = h1 * 2 + pad_top
    W = w1 * 2
    base = np.zeros((H, W, 4), dtype=np.uint8)
    base[pad_top:, :, :] = up

    if lift_px <= 0:
        return base

    out = base.copy()
    if pose in ("meditation", "stand", "blessing"):
        seam_1x = {
            "meditation": 46,  # straight torso/arms above Dhyana hands (y=51..55)
            "stand": 68,       # straight lower robe below both hands & above ankles/lotus
            "blessing": 50,    # straight torso below raised right elbow & above lap left hand
        }[pose]
        seam_y = pad_top + seam_1x * 2
        out[pad_top - lift_px : seam_y - lift_px, :, :] = base[pad_top:seam_y, :, :]
        for fill_y in range(seam_y - lift_px, seam_y):
            out[fill_y, :, :] = base[seam_y - 1, :, :]
    else:
        # Pose 4: 'sleep' (reclining horizontally on right side)
        # x_1x = 0..33 contains the propped head, face, hair, ear, and entire steady golden halo -> untouched!
        # x_1x = 34..76 contains the saffron robe shoulder, chest, ribcage, and resting left arm -> rises & falls!
        seam_y = pad_top + 37 * 2  # right above golden lotus cushion (y_1x = 38)
        for x in range(W):
            x1 = x // 2
            if 37 <= x1 <= 70:
                col_lift = lift_px
            elif (34 <= x1 <= 36) or (71 <= x1 <= 75):
                if lift_px == 2:
                    col_lift = 1
                else:
                    col_lift = 1 if (x1 in (36, 71, 72)) else 0
            else:
                col_lift = 0

            if col_lift > 0:
                # Top of saffron robe torso in x_1x >= 34 (halo ends at x_1x = 34, y_1x = 18)
                out[pad_top - col_lift : seam_y - col_lift, x, :] = base[pad_top:seam_y, x, :]
                for fill_y in range(seam_y - col_lift, seam_y):
                    out[fill_y, x, :] = base[seam_y - 1, x, :]

    return out


def make_breathing_frame_pet(rgba_1x: np.ndarray, pose: str, frame_idx: int) -> np.ndarray:
    """
    Compact sprite for 96x128 DASHBOARD PetSlot (3 frames: 0=rest, 1=mid-breath, 2=full-inhale).
    Uses proportional breathing lift with 100% steady bright halo.
    """
    # Derive directly from the 2x breathing frames so proportions & steady halo match 100%
    h1, w1, _ = rgba_1x.shape
    if w1 <= 90 and h1 <= 122:
        # 1x native grid + 1px top headroom
        pad_top = 1
        H = h1 + pad_top
        W = w1
        base = np.zeros((H, W, 4), dtype=np.uint8)
        base[pad_top:, :, :] = rgba_1x
        if frame_idx == 0:
            return base
        out = base.copy()
        if pose in ("meditation", "stand", "blessing"):
            seam_1x = {"meditation": 46, "stand": 68, "blessing": 50}[pose]
            seam_y = pad_top + seam_1x
            # Frame 1: subtle upper chest lift; Frame 2: full 1px upper-body inhale
            start_y = (pad_top + 27) if frame_idx == 1 else pad_top
            out[start_y - 1 : seam_y - 1, :, :] = base[start_y:seam_y, :, :]
            out[seam_y - 1, :, :] = base[seam_y - 1, :, :]
        return out
    else:
        # Horizontal 'sleep' pose: take 2x breathing frame (0, 1, 2) and downsample cleanly to width 90
        fr_2x = make_breathing_frame_2x(rgba_1x, pose, lift_px=frame_idx)
        h2, w2, _ = fr_2x.shape
        nw = 90
        nh = int(round(h2 * (90.0 / w2)))
        return np.asarray(
            Image.fromarray(fr_2x, "RGBA").resize((nw, nh), Image.Resampling.NEAREST)
        )


def quantize_rgba_frames(frames: list[tuple[str, np.ndarray]]) -> tuple[np.ndarray, np.ndarray, dict[str, tuple[int, int, np.ndarray]]]:
    fg_pixels = []
    for _, fr in frames:
        mask = fr[:, :, 3] > 0
        fg_pixels.append(fr[mask, :3])
    all_fg = np.concatenate(fg_pixels, axis=0)
    unique_colors = np.unique(all_fg, axis=0)
    print(f"Unique foreground RGB colors: {len(unique_colors)}")

    palette_bgra = np.zeros((256, 4), dtype=np.uint8)
    palette_bgra[0] = [0, 0, 0, 0]

    if len(unique_colors) <= 255:
        palette_rgb = unique_colors
    else:
        sample_img = Image.fromarray(all_fg.reshape(1, -1, 3), mode="RGB")
        q_img = sample_img.quantize(colors=255, method=Image.Quantize.MEDIANCUT)
        raw_pal = q_img.getpalette()[: 255 * 3]
        palette_rgb = np.array(raw_pal, dtype=np.uint8).reshape(-1, 3)

    for idx in range(len(palette_rgb)):
        r, g, b = palette_rgb[idx]
        palette_bgra[idx + 1] = [b, g, r, 255]

    pal_f = palette_rgb.astype(np.int32)
    indexed: dict[str, tuple[int, int, np.ndarray]] = {}
    for name, fr in frames:
        h, w, _ = fr.shape
        idx_arr = np.zeros((h, w), dtype=np.uint8)
        mask = fr[:, :, 3] > 0
        pts = fr[mask, :3].astype(np.int32)
        dists = ((pts[:, None, :] - pal_f[None, :, :]) ** 2).sum(axis=2)
        idx_arr[mask] = np.argmin(dists, axis=1).astype(np.uint8) + 1
        indexed[name] = (w, h, idx_arr)

    return palette_bgra, palette_rgb, indexed


def write_lvgl_c_and_h(
    h_path: Path,
    c_path: Path,
    symbol_prefix: str,
    palette_bgra: np.ndarray,
    frame_names: list[str],
    indexed: dict[str, tuple[int, int, np.ndarray]],
) -> int:
    pal_bytes = palette_bgra.reshape(-1).tolist()
    h_lines = [
        "#pragma once",
        "#include <lvgl.h>",
        "",
        "#ifdef __cplusplus",
        'extern "C" {',
        "#endif",
        "",
    ]
    for name in frame_names:
        h_lines.append(f"extern const lv_img_dsc_t {symbol_prefix}_{name};")
    h_lines += ["", "#ifdef __cplusplus", "}", "#endif", ""]
    h_path.write_text("\n".join(h_lines), encoding="utf-8")

    c_lines = [
        f'#include "{h_path.name}"',
        "",
        "/* Auto-generated 4-pose pixel-art sprites with breathing idle & steady halo (.rodata Flash) */",
        "",
    ]
    total_bytes = 0
    for name in frame_names:
        w, h, idx_arr = indexed[name]
        combined = pal_bytes + idx_arr.reshape(-1).tolist()
        total_bytes += len(combined)
        c_lines.append(
            f"static const LV_ATTRIBUTE_MEM_ALIGN LV_ATTRIBUTE_LARGE_CONST uint8_t {symbol_prefix}_{name}_map[] = {{"
        )
        for i in range(0, len(combined), 32):
            c_lines.append("    " + ",".join(f"0x{b:02x}" for b in combined[i : i + 32]) + ",")
        c_lines.append("};\n")
        c_lines.append(f"const lv_img_dsc_t {symbol_prefix}_{name} = {{")
        c_lines.append("    .header.cf = LV_IMG_CF_INDEXED_8BIT,")
        c_lines.append("    .header.always_zero = 0,")
        c_lines.append("    .header.reserved = 0,")
        c_lines.append(f"    .header.w = {w},")
        c_lines.append(f"    .header.h = {h},")
        c_lines.append(f"    .data_size = sizeof({symbol_prefix}_{name}_map),")
        c_lines.append(f"    .data = {symbol_prefix}_{name}_map,")
        c_lines.append("};\n")

    c_path.write_text("\n".join(c_lines), encoding="utf-8")
    print(f"Wrote {c_path.name}: {len(frame_names)} sprites, {total_bytes:,} bytes ({total_bytes/1024:.1f} KB)")
    return total_bytes


def decode_indexed_to_rgba(w: int, h: int, idx_arr: np.ndarray, palette_rgb: np.ndarray) -> Image.Image:
    rgba = np.zeros((h, w, 4), dtype=np.uint8)
    mask = idx_arr > 0
    rgba[mask, :3] = palette_rgb[idx_arr[mask] - 1]
    rgba[mask, 3] = 255
    return Image.fromarray(rgba, "RGBA")


def render_verification_preview(
    scene_pal_rgb: np.ndarray,
    scene_idx: dict[str, tuple[int, int, np.ndarray]],
    out_png: Path,
) -> None:
    sheet = Image.new("RGB", (760, 770), (22, 26, 34))
    draw = ImageDraw.Draw(sheet)
    y_cursor = 10
    for pose in POSE_NAMES:
        x_cursor = 14
        max_h = 0
        for f_idx in (0, 1, 2):
            w, h, idx_arr = scene_idx[f"{pose}_{f_idx}"]
            sp = decode_indexed_to_rgba(w, h, idx_arr, scene_pal_rgb)
            card = Image.new("RGBA", (w + 16, h + 22), (40, 56, 46, 255))
            card.alpha_composite(sp, (8, 16))
            cd = ImageDraw.Draw(card)
            cd.text((6, 2), f"{pose}_{f_idx}", fill=(255, 240, 180))
            sheet.paste(card.convert("RGB"), (x_cursor, y_cursor))
            x_cursor += card.width + 12
            max_h = max(max_h, card.height)
        y_cursor += max_h + 10

    out_png.parent.mkdir(parents=True, exist_ok=True)
    sheet.save(out_png)
    print(f"Saved breathing verification preview: {out_png}")


def main() -> None:
    native_poses = extract_native_poses_256x192(REF_PNG)

    # 1. ART_HOME 2x sprites (3 breathing keyframes: 0=exhale, 1=mid-breath +1px, 2=full-inhale +2px)
    scene_frames: list[tuple[str, np.ndarray]] = []
    for pose in POSE_NAMES:
        base_1x = native_poses[pose]
        for lift_px in (0, 1, 2):
            scene_frames.append((f"{pose}_{lift_px}", make_breathing_frame_2x(base_1x, pose, lift_px)))

    scene_pal_bgra, scene_pal_rgb, scene_idx = quantize_rgba_frames(scene_frames)
    write_lvgl_c_and_h(
        UI_DIR / "scene_art.h",
        UI_DIR / "scene_art.c",
        "grs_scene_buddha",
        scene_pal_bgra,
        [n for n, _ in scene_frames],
        scene_idx,
    )

    # 2. DASHBOARD PetSlot sprites (3 proportional breathing keyframes, steady halo)
    pet_frames: list[tuple[str, np.ndarray]] = []
    for pose in POSE_NAMES:
        base_1x = native_poses[pose]
        for f_idx in (0, 1, 2):
            pet_frames.append((f"{pose}_{f_idx}", make_breathing_frame_pet(base_1x, pose, f_idx)))

    pet_pal_bgra, _, pet_idx = quantize_rgba_frames(pet_frames)
    write_lvgl_c_and_h(
        UI_DIR / "pet_sprites.h",
        UI_DIR / "pet_sprites.c",
        "grs_pet",
        pet_pal_bgra,
        [n for n, _ in pet_frames],
        pet_idx,
    )

    preview_out = (
        Path(sys.argv[1])
        if len(sys.argv) > 1
        else ROOT / "previews" / "breathing_steady_halo_check.png"
    )
    render_verification_preview(scene_pal_rgb, scene_idx, preview_out)


if __name__ == "__main__":
    main()
