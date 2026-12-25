#!/usr/bin/env python3
"""
Generates LVGL 8.3 2-bpp anti-aliased C bitmap fonts (`grs_font_thai_14.c` & `grs_font_thai_18.c`)
from Windows `LeelawUI.ttf` covering ASCII (0x20..0x7E), middle-dot/degree (0xB0, 0xB7),
and the complete Thai Unicode block (0x0E01..0x0E5B) with proper zero-advance combining offsets
for Thai above/below vowels and tone marks.
"""

from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

FONT_PATH = Path("C:/Windows/Fonts/LeelawUI.ttf")
OUT_DIR = Path(__file__).resolve().parent.parent / "src" / "fonts"

# Thai combining characters (above/below vowels & tone marks) have 0 horizontal advance
THAI_COMBINING = (
    {0x0E31}
    | set(range(0x0E34, 0x0E3B))
    | set(range(0x0E47, 0x0E4F))
)


def pack_2bpp(gray_bytes: bytes) -> list[int]:
    """Packs 8-bit alpha values into 2-bpp MSB-first bytes (4 pixels per byte) as expected by LVGL."""
    out: list[int] = []
    cur = 0
    shift = 6
    for val in gray_bytes:
        q = (val * 3 + 127) // 255  # 0..3
        cur |= (q & 0x03) << shift
        if shift == 0:
            out.append(cur)
            cur = 0
            shift = 6
        else:
            shift -= 2
    if shift != 6:
        out.append(cur)
    return out


def generate_lvgl_font(font_name: str, px_size: int, out_file: Path) -> None:
    font = ImageFont.truetype(str(FONT_PATH), px_size)
    ascent, descent = font.getmetrics()
    line_height = ascent + descent + 2
    base_line = descent + 1

    ranges = [
        (0x0020, 0x007E),
        (0x00B7, 0x00B7),  # middle dot '·'
        (0x0E01, 0x0E5B),  # Thai block
    ]

    bitmap_bytes: list[int] = []
    glyph_dscs: list[tuple[int, int, int, int, int, int, str]] = []
    # index 0 reserved by LVGL for missing glyph
    glyph_dscs.append((0, 0, 0, 0, 0, 0, "RESERVED"))

    cmap_entries: list[tuple[int, int, int]] = []
    cur_glyph_id = 1

    canvas_w, canvas_h = px_size * 4, px_size * 4
    origin_x, origin_y = px_size, px_size

    for start_cp, end_cp in ranges:
        range_first_glyph_id = cur_glyph_id
        for cp in range(start_cp, end_cp + 1):
            ch = chr(cp)
            adv_px = round(font.getlength(ch))
            if cp in THAI_COMBINING:
                adv_px = 0

            img = Image.new("L", (canvas_w, canvas_h), 0)
            draw = ImageDraw.Draw(img)

            if cp in THAI_COMBINING:
                # Render with dotted-circle / consonant anchor then subtract base to preserve exact mark offset!
                anchor = "\u0e2d"  # Thai 'อ'
                anchor_w = round(font.getlength(anchor))
                img_pair = Image.new("L", (canvas_w, canvas_h), 0)
                img_base = Image.new("L", (canvas_w, canvas_h), 0)
                ImageDraw.Draw(img_pair).text((origin_x, origin_y), anchor + ch, fill=255, font=font)
                ImageDraw.Draw(img_base).text((origin_x, origin_y), anchor, fill=255, font=font)

                p_bytes = bytearray(img_pair.tobytes())
                b_bytes = img_base.tobytes()
                for i in range(len(p_bytes)):
                    diff = p_bytes[i] - b_bytes[i]
                    p_bytes[i] = diff if diff > 24 else 0
                diff_img = Image.frombytes("L", (canvas_w, canvas_h), bytes(p_bytes))
                bbox = diff_img.getbbox()
                if bbox:
                    crop = diff_img.crop(bbox)
                    box_w, box_h = crop.size
                    # Offset relative to the PREVIOUS consonant's cursor position (shifted left by anchor_w)
                    ofs_x = (bbox[0] - origin_x) - anchor_w
                    ofs_y = (origin_y + ascent) - bbox[3]
                    bmp_idx = len(bitmap_bytes)
                    bitmap_bytes.extend(pack_2bpp(crop.tobytes()))
                else:
                    box_w = box_h = ofs_x = ofs_y = 0
                    bmp_idx = len(bitmap_bytes)
            else:
                draw.text((origin_x, origin_y), ch, fill=255, font=font)
                bbox = img.getbbox()
                if bbox:
                    crop = img.crop(bbox)
                    box_w, box_h = crop.size
                    ofs_x = bbox[0] - origin_x
                    ofs_y = (origin_y + ascent) - bbox[3]
                    bmp_idx = len(bitmap_bytes)
                    bitmap_bytes.extend(pack_2bpp(crop.tobytes()))
                else:
                    box_w = box_h = ofs_x = ofs_y = 0
                    bmp_idx = len(bitmap_bytes)

            adv_w_fp4 = max(0, adv_px * 16)
            glyph_dscs.append((bmp_idx, adv_w_fp4, box_w, box_h, ofs_x, ofs_y, f"U+{cp:04X}"))
            cur_glyph_id += 1

        cmap_entries.append((start_cp, end_cp - start_cp + 1, range_first_glyph_id))

    lines: list[str] = [
        '#include "lvgl.h"',
        "",
        f"/* Auto-generated LVGL 8.3 2-bpp Thai+ASCII font ({px_size}px Leelawadee UI) */",
        "static LV_ATTRIBUTE_LARGE_CONST const uint8_t glyph_bitmap[] = {",
    ]

    for i in range(0, len(bitmap_bytes), 16):
        chunk = ", ".join(f"0x{b:02x}" for b in bitmap_bytes[i : i + 16])
        lines.append(f"    {chunk},")
    lines.append("};\n")

    lines.append("static const lv_font_fmt_txt_glyph_dsc_t glyph_dsc[] = {")
    for idx, (b_idx, adv, bw, bh, ox, oy, comment) in enumerate(glyph_dscs):
        lines.append(
            f"    {{.bitmap_index = {b_idx}, .adv_w = {adv}, .box_w = {bw}, .box_h = {bh}, .ofs_x = {ox}, .ofs_y = {oy}}}, /* {idx}: {comment} */"
        )
    lines.append("};\n")

    lines.append("static const lv_font_fmt_txt_cmap_t cmaps[] = {")
    for start_cp, length, first_gid in cmap_entries:
        lines.append("    {")
        lines.append(f"        .range_start = {start_cp}, .range_length = {length}, .glyph_id_start = {first_gid},")
        lines.append("        .unicode_list = NULL, .glyph_id_ofs_list = NULL, .list_length = 0, .type = LV_FONT_FMT_TXT_CMAP_FORMAT0_TINY")
        lines.append("    },")
    lines.append("};\n")

    lines.append("static lv_font_fmt_txt_glyph_cache_t cache;")
    lines.append("static const lv_font_fmt_txt_dsc_t font_dsc = {")
    lines.append("    .glyph_bitmap = glyph_bitmap,")
    lines.append("    .glyph_dsc = glyph_dsc,")
    lines.append("    .cmaps = cmaps,")
    lines.append("    .kern_dsc = NULL,")
    lines.append("    .kern_scale = 0,")
    lines.append(f"    .cmap_num = {len(cmap_entries)},")
    lines.append("    .bpp = 2,")
    lines.append("    .kern_classes = 0,")
    lines.append("    .bitmap_format = 0,")
    lines.append("    .cache = &cache")
    lines.append("};\n")

    lines.append(f"const lv_font_t {font_name} = {{")
    lines.append("    .get_glyph_dsc = lv_font_get_glyph_dsc_fmt_txt,")
    lines.append("    .get_glyph_bitmap = lv_font_get_bitmap_fmt_txt,")
    lines.append(f"    .line_height = {line_height},")
    lines.append(f"    .base_line = {base_line},")
    lines.append("    .subpx = LV_FONT_SUBPX_NONE,")
    lines.append("    .underline_position = -1,")
    lines.append("    .underline_thickness = 1,")
    lines.append("    .dsc = &font_dsc,")
    lines.append("    .fallback = NULL,")
    lines.append("    .user_data = NULL")
    lines.append("};\n")

    out_file.parent.mkdir(parents=True, exist_ok=True)
    out_file.write_text("\n".join(lines), encoding="utf-8")
    print(f"Generated {out_file.name}: {len(glyph_dscs)} glyphs, {len(bitmap_bytes)} bitmap bytes")


if __name__ == "__main__":
    generate_lvgl_font("grs_font_thai_14", 14, OUT_DIR / "grs_font_thai_14.c")
    generate_lvgl_font("grs_font_thai_18", 18, OUT_DIR / "grs_font_thai_18.c")
