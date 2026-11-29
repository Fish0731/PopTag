"""
Deterministic, idempotent PopTag 2010 CN Asset Repacker (Step 5 & Step 7).

Safety Redlines:
1. ALWAYS reads from immutable `.orig` backups (`fx.idx.orig`, `fx.idd.orig`).
   NEVER modifies or overwrites any `.orig` or `.bak` file.
2. Atomic write via `.tmp` -> replace, followed by full round-trip verification
   (idx decode, Attr/BomberAttr decrypt, sprite frame decode, Quest Lua check).
3. Modular flags:
   --step5 : CN UI art, ClientString XML, 480-frame badges, 29 couple rings, CN audio/nm.bik,
             cPCRoomGift + cNovice Lua, 314 playable chars (C14/C15/C16/C17) + C08/C18/C23/C24
             repairs + SelChara21..24/30..31 + Item/Bomber8..31 shop icons + GM portraits.
   --step7 : 057 classic maps (ver=1000) + minimaps + Tile21 + merged ObjectTable & TileInfoList
             + verified 314 missing bonus maps (added in Step 7).
"""
from __future__ import annotations

import argparse
import io
import json
import os
import re
import shutil
import struct
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

TOOLS_DIR = Path(__file__).resolve().parent
PROJ_ROOT = TOOLS_DIR.parent
sys.path.insert(0, str(TOOLS_DIR))
import idd_codec  # noqa: E402
import build_zh_cn_tsv as loc_builder  # noqa: E402

GAME_ROOT = Path(r"E:\单机\PopTag-2010-Local-v2026.11.24-drawfix")
C2010 = GAME_ROOT / "client"
C057 = PROJ_ROOT / "057客户端" / "泡泡堂"
C314 = PROJ_ROOT / "314客户端" / "泡泡堂"
GM_CHARS_DIR = PROJ_ROOT / "resources" / "gm" / "assets" / "chars"

# UI prefixes safe to localize from 057 when frame counts match (plus explicit banner overrides)
UI_LOCALIZE_PREFIXES = (
    "GlobalUI/",
    "Speaker/",
    "Game/",
    "StageClear/",
    "Bonus/",
    "Shop/S_Ico",
    "Lobby/CAStage",
    "Tutorial/",
    "Couple/",
    "NM/",
    "Square/",
    "Dialog/DlgMission",
    "Prepare/",
    "PraticePrepare/",
    "Guild/",
    "Ladder/",
    "Quest/Event_2006_07_01",
)

# Animated text banners where 057 CN naturally has fewer frames than English (e.g. "开始!"=3 vs "START!"=6)
ALLOW_DIFF_FRAME_BANNERS = {
    "Game/Start",
    "Game/HurryUp",
    "Game/Tie",
    "Bonus/BONUSSTAGE!!",
    "StageClear/All",
    "StageClear/Clear",
    "StageClear/ClearAll",
    "StageClear/StageEnd",
    "StageClear/StageStart",
    "StageClear/Start",
}

# Indexed lookup tables whose frame counts MUST NOT shrink
NEVER_OVERWRITE_UI = {
    "Game/ResultImg",
    "Game/Kill_ImageNo",
    "Shop/S_IcoInfo",
    "Bonus/BonusStage",
}

# 057 missing polish assets & CN voiceovers
POLISH_FROM_057 = [
    "Wave/Ntc_GameStart",
    "Wave/Ntc_BonusStageVocal",
    "Item/ResurrectionItem",
    "Item/BonusMapKey",
    "Item/BonusMapReward",
    "Game/TimebombRoulette",
    "Game/TimebombSlot",
    "Game/Result_CaptainFlag",
    "Item/Bomber11",
]

# 314 upgraded assets (pack_stem, key)
UPGRADES_FROM_314 = [
    ("Fx", "Dialog/LayerPopUp_LevelUp"),
    ("Fx", "Dialog/LayerPopUp_Present"),
    ("Fx", "Couple/CC_CoupleRing"),
    ("FxDesktop", "Level/Rotate000"),
    ("FxDesktop", "Level/Twinkle000"),
    ("FxDesktop", "Level/Twinkle001"),
    ("FxDesktop", "Level/Twinkle002"),
    ("FxDesktop", "Level/Twinkle003"),
    ("FxDesktop", "Level/Twinkle004"),
    ("FxDesktop", "Level/Twinkle005"),
    ("FxDesktop", "Level/Twinkle006"),
    ("FxDesktop", "Level/Twinkle007"),
]

# 314 playable characters mapped into 2010 NPC slots 21..24 (preserving 0..20 and 25..31!)
# (slot, code, vals_10_u32_with_type_3)
BOMBER_SLOT_UPDATES = [
    (21, "Character/C14", (3, 6, 9, 3, 9, 3, 7, 10, 100, 9)),  # 海盗船长 Lodumani
    (22, "Character/C15", (3, 5, 9, 2, 9, 2, 8, 10, 100, 9)),  # 圣诞老人 Santa
    (23, "Character/C17", (3, 5, 10, 3, 9, 1, 7, 10, 100, 7)), # 超级葱头 SuperEthi
    (24, "Character/C16", (3, 5, 9, 2, 9, 2, 8, 10, 100, 9)),  # 赤眼武道家 DarkFighter
]

# Characters whose sprites we import/supplement from 314 FxCharacter
CHARS_FROM_314_FULL = ("C14", "C15", "C16", "C17")
CHARS_FROM_314_FILL = ("C08", "C18")
CHARS_NEED_BLINKSMALL = ("C14", "C15", "C16", "C23", "C24")

# 4 ported characters' animation templates copied from `314 Fx.idd::ObjectTable/ObjectTable`
# and appended to the merged 2010 `ObjectTable` (the 2010 table has ZERO entries for C14/C15/C16/C17,
# which makes CGameObjectTemplate::GetAnimCount() 0x0047bf20 throw CSysException on room entry - P0-1).
# Format (CA.exe 0x0047e7e0): u32 cnt + cnt * (u32 labelLen + label + u32 spriteLen + sprite
# + u32 fcnt + fcnt * 8B (u32 frameIdx, u32 duration)). 2010 standard A-template is 76 anims ("00".."75");
# 314 C14/C15/C17_A carry 14 extra 314-only anims, so they are cropped to the first 76 groups.
# (template name, max anims to keep) - order here defines ObjectTable indices 2281..2297.
PORT_CHAR_TEMPLATES: list[tuple[str, int]] = [
    ("Character/C14_A", 76),
    ("Character/C14_Display_A", 76),
    ("Character/C14_Portrait_A", 76),
    ("Character/C15_A", 76),
    ("Character/C15_Display_A", 76),
    ("Character/C15_Portrait_A", 76),
    ("Character/C16_A", 76),
    ("Character/C16_Display_A", 76),
    ("Character/C16_Portrait_A", 76),
    ("Character/C17_A", 76),
    ("Character/C17_B", 76),
    ("Character/C17_C", 76),
    ("Character/C17_Display_A", 76),
    ("Character/C17_Display_B", 76),
    ("Character/C17_Display_C", 76),
    ("Character/C17_Portrait_A", 76),
    ("Character/C17_Portrait_C", 76),
]

# StaticChar/Hedgehog-* sprites referenced bare by template anims 58..75 ("Hedgehog*");
# already present in the 2010 pack, only imported as a guard if a future .orig lacks them.
HEDGEHOG_SPRITE_PREFIX = "StaticChar/Hedgehog"

# Team tint RGB for generating composed preview portraits of C14..C17, C23, C24
CHAR_PREVIEW_TINTS = {
    21: ("C14", (215, 50, 50)),    # 海盗船长红黑
    22: ("C15", (225, 42, 42)),    # 圣诞老人红帽
    23: ("C17", (65, 145, 245)),   # 超级葱头蓝装
    24: ("C16", (220, 60, 40)),    # 赤眼武道家赤焰
    30: ("C23", (145, 95, 60)),    # 布朗熊棕
    31: ("C24", (245, 130, 170)),  # 可妮兔粉白
}

# Ribbon accent tint per unlockable bomberId for Item/Bomber%d shop boxes
UNLOCKABLE_BOMBERS = [8, 9, 10, 11, 12, 14, 15, 16, 17, 18, 19, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31]


def derive_blinksmall_from_blink(raw_blink: bytes) -> bytes:
    """
    Builds a compliant 56x48 ver=2 BlinkSmall_ALayerStatic/Adjust sprite from Blink_A by decoding
    each frame, fitting/cropping the top head+shoulders region cleanly to height <= 48 px, and
    re-encoding every page in strict row-aligned 0xC0 format (matching authentic C00/C12/C25 BlinkSmall_A).
    """
    nf, ver, npg, fl = struct.unpack_from("<4I", raw_blink, 0)
    assert ver == 2, f"Expected ver=2 sprite, got {ver}"
    pages_spec = [struct.unpack_from("<2I", raw_blink, 16 + 8 * p) for p in range(npg)]
    meta_base = 16 + 8 * npg
    metas = [list(struct.unpack_from("<12i", raw_blink, meta_base + 48 * fi)) for fi in range(nf)]
    p_pos = meta_base + 48 * nf
    decoded_pages: list[Image.Image] = []
    for ph, pw in pages_spec:
        plen = struct.unpack_from("<I", raw_blink, p_pos)[0]
        pdat = raw_blink[p_pos + 4 : p_pos + 4 + plen]
        p_pos += 4 + plen
        decoded_pages.append(idd_codec.decode_page(pdat, pw, ph))

    new_pages: list[Image.Image] = []
    new_metas: list[tuple[int, ...]] = []
    for fi, m in enumerate(metas):
        # Authentic ver=2 12-int frame meta layout (verified vs C00-BlinkSmall_A & idd_codec.frame_from_sprite):
        #   (ox, oy, f2, page_idx, x0, y0, x1, y1, canvas_w, canvas_h, tail0, tail1)
        ox, oy, _f2, p_idx, x0, y0, x1, y1, _cw, _ch, _t0, _t1 = m
        page_img = decoded_pages[p_idx]
        src_img = page_img.crop((x0, y0, x1, y1))
        # Crop strictly to max width 56 and max height 48 (head+shoulders from top)
        crop_w = min(src_img.width, 56)
        crop_h = min(src_img.height, 48)
        cropped = src_img.crop((0, 0, crop_w, crop_h))
        new_pages.append(cropped)
        # Authentic BlinkSmall_A convention: page=fi, rect=(0, 0, crop_w, crop_h), canvas=(56, 48), tail=(8, 47)
        new_ox = max(-8, min(ox, 56 - crop_w))
        new_oy = max(0, min(crop_h, 48))
        new_metas.append((new_ox, new_oy, -1, fi, 0, 0, crop_w, crop_h, 56, 48, 8, 47))

    return idd_codec.encode_sprite_ver2(new_pages, new_metas, flags=fl)


def compose_character_preview(
    code: str,
    tint_rgb: tuple[int, int, int],
    assets_map: dict[str, tuple[bytes, int, int]],
) -> Image.Image:
    """Composes WalkDown (including _B body layer + _A face layer when present) into an upright RGBA image."""
    for anim in ("WalkDown", "Portrait", "Blink", "Start"):
        layer_specs = [
            (f"Character/{code}-{anim}_BLayerAdjust", True),
            (f"Character/{code}-{anim}_BLayerStatic", False),
            (f"Character/{code}-{anim}_ALayerAdjust", True),
            (f"Character/{code}-{anim}_ALayerStatic", False),
        ]
        layers = []
        for k, is_adj in layer_specs:
            if k not in assets_map:
                continue
            raw = assets_map[k][0]
            try:
                im, meta = idd_codec.frame_from_sprite(raw, 0)
            except Exception:
                continue
            if im.width == 0 or im.height == 0:
                continue
            if is_adj:
                im = idd_codec.tint_adjust(im, tint_rgb)
            layers.append((im, meta))
        if not layers:
            continue
        canvas = Image.new("RGBA", (160, 160), (0, 0, 0, 0))
        cx, cy = 80, 120
        for im, meta in layers:
            px = max(0, min(160 - im.width, cx - meta[0]))
            py = max(0, min(160 - im.height, cy - meta[1]))
            canvas.alpha_composite(im, (px, py))
        bbox = canvas.getbbox()
        if bbox:
            cropped = canvas.crop(bbox)
            if cropped.width >= 20 and cropped.height >= 20:
                return cropped
    raise RuntimeError(f"Could not compose character preview for {code}")


def build_selchara_sprite(
    portrait_img: Image.Image,
    template_sel00_raw: bytes,
) -> bytes:
    """
    Synthesizes an authentic 8-frame Etc/SelCharaXX ver=2 sprite matching SelChara00 geometry:
      page 0: 92x366 (6 stacked 92x61 states: normal, hover, down, disabled, selected, highlight)
      page 1: 98x65 (frame 3 selected glow)
    Uses SelChara00's real blue glossy background & border mask so it blends seamlessly in room UI!
    """
    # Extract border/background template from SelChara00 f0 (92x61) and f3 (98x65)
    tpl_f0, _ = idd_codec.frame_from_sprite(template_sel00_raw, 0)  # 92x61
    tpl_f3, _ = idd_codec.frame_from_sprite(template_sel00_raw, 3)  # 98x65

    def make_card(base_w: int, base_h: int, bg_top, bg_bot, border_col, bright: float = 1.0, gray: bool = False) -> Image.Image:
        card = Image.new("RGBA", (base_w, base_h), (0, 0, 0, 0))
        # Vertical gradient interior
        arr = np.zeros((base_h, base_w, 4), dtype=np.uint8)
        for y in range(base_h):
            t = y / max(1, base_h - 1)
            r = int(bg_top[0] * (1 - t) + bg_bot[0] * t)
            g = int(bg_top[1] * (1 - t) + bg_bot[1] * t)
            b = int(bg_top[2] * (1 - t) + bg_bot[2] * t)
            arr[y, :, 0] = r
            arr[y, :, 1] = g
            arr[y, :, 2] = b
            arr[y, :, 3] = 255
        # Rounded corner alpha mask (radius 6)
        mask = Image.new("L", (base_w, base_h), 0)
        md = ImageDraw.Draw(mask)
        md.rounded_rectangle([0, 0, base_w - 1, base_h - 1], radius=7, fill=255)
        card = Image.fromarray(arr, "RGBA")
        card.putalpha(mask)

        # Paste character portrait centered & slightly zoomed on upper body/head
        p = portrait_img.convert("RGBA")
        scale = min((base_w - 12) / max(1, p.width), (base_h - 4) / max(1, p.height))
        scale = max(scale, (base_h * 0.92) / max(1, p.height))
        nw = max(1, int(round(p.width * scale)))
        nh = max(1, int(round(p.height * scale)))
        p_res = p.resize((nw, nh), Image.Resampling.NEAREST)
        if gray:
            pa = np.asarray(p_res).astype(np.float32)
            lum = 0.299 * pa[:, :, 0] + 0.587 * pa[:, :, 1] + 0.114 * pa[:, :, 2]
            pa[:, :, 0] = lum * 0.72
            pa[:, :, 1] = lum * 0.76
            pa[:, :, 2] = lum * 0.84
            p_res = Image.fromarray(np.clip(pa, 0, 255).astype(np.uint8), "RGBA")
        elif bright != 1.0:
            pa = np.asarray(p_res).astype(np.float32)
            pa[:, :, :3] = np.clip(pa[:, :, :3] * bright, 0, 255)
            p_res = Image.fromarray(pa.astype(np.uint8), "RGBA")

        px = (base_w - nw) // 2
        py = max(2, (base_h - nh) // 2)
        layer = Image.new("RGBA", (base_w, base_h), (0, 0, 0, 0))
        layer.paste(p_res, (px, py), p_res)
        # Clip character inside rounded interior
        inner_mask = Image.new("L", (base_w, base_h), 0)
        ImageDraw.Draw(inner_mask).rounded_rectangle([2, 2, base_w - 3, base_h - 3], radius=5, fill=255)
        la = np.asarray(layer).copy()
        la[:, :, 3] = np.minimum(la[:, :, 3], np.asarray(inner_mask))
        card.alpha_composite(Image.fromarray(la, "RGBA"))

        # Crisp 2px border
        bd = ImageDraw.Draw(card)
        bd.rounded_rectangle([0, 0, base_w - 1, base_h - 1], radius=7, outline=border_col, width=2)
        bd.rounded_rectangle([2, 2, base_w - 3, base_h - 3], radius=5, outline=(255, 255, 255, 90), width=1)
        return card

    # Build 6 stacked 92x61 cards on page0 (92x366)
    page0 = Image.new("RGBA", (92, 366), (0, 0, 0, 0))
    states = [
        ((72, 175, 250), (22, 108, 215), (12, 68, 152, 255), 1.00, False),  # y=0   f0/f2 normal
        ((105, 205, 255), (38, 138, 240), (255, 220, 70, 255), 1.12, False), # y=61  f1 hover
        ((85, 110, 140), (50, 68, 95), (35, 50, 75, 255), 0.90, True),      # y=122 f4 locked/dim
        ((72, 175, 250), (22, 108, 215), (12, 68, 152, 255), 1.00, False),  # y=183 f5 alt
        ((95, 198, 255), (30, 132, 238), (255, 232, 100, 255), 1.15, False), # y=244 f6 active
        ((115, 212, 255), (45, 148, 248), (255, 205, 45, 255), 1.18, False), # y=305 f7 focus
    ]
    for idx_s, (c1, c2, bc, br, gr) in enumerate(states):
        c_im = make_card(92, 61, c1, c2, bc, br, gr)
        page0.paste(c_im, (0, idx_s * 61))

    # Page 1: 98x65 selected glow card
    page1 = make_card(98, 65, (115, 212, 255), (35, 142, 245), (255, 224, 55, 255), 1.15, False)

    # Exact SelChara00 frame metadata
    metas = [
        (-3, -2, -1, 0, 0, 0,   92, 61,  98, 65, 0, 0),
        (-3, -2, -1, 0, 0, 61,  92, 122, 98, 65, 0, 0),
        (-3, -2, -1, 0, 0, 0,   92, 61,  98, 65, 0, 0),
        (0,  0,  -1, 1, 0, 0,   98, 65,  98, 65, 0, 0),
        (-3, -2, -1, 0, 0, 122, 92, 183, 98, 65, 0, 0),
        (-3, -2, -1, 0, 0, 183, 92, 244, 98, 65, 0, 0),
        (-3, -2, -1, 0, 0, 244, 92, 305, 98, 65, 0, 0),
        (-3, -2, -1, 0, 0, 305, 92, 366, 98, 65, 0, 0),
    ]
    return idd_codec.encode_sprite_ver2([page0, page1], metas, flags=2)


def build_bomber_shop_icon(
    selchara_raw: bytes,
    bomber10_tpl_raw: bytes,
) -> bytes:
    """
    Synthesizes an authentic 40x34 golden character box icon (`Item/Bomber%d`) for CA.exe's
    Official Shop & MyPage (loaded by CA.exe 0x006769a0 -> sprintf("Item/Bomber%d", skinId)).
    """
    tpl_im, tpl_meta = idd_codec.frame_from_sprite(bomber10_tpl_raw, 0)  # 40x34
    sc_im, _ = idd_codec.frame_from_sprite(selchara_raw, 0)              # 92x61

    # Crop central character face from 92x61 SelChara portrait (avoiding outer blue border)
    crop = sc_im.crop((14, 5, 78, 57)).convert("RGBA")
    face = crop.resize((26, 22), Image.Resampling.LANCZOS)

    # Start with clean 40x34 golden box base derived from Bomber10's exact silhouette
    box = tpl_im.convert("RGBA").copy()
    arr = np.asarray(box).copy()
    # Replace the inner face area (y=10..31, x=7..33) while preserving the outer golden box & corner ribbon
    # First paint warm gold backdrop inside the box center so transparent/edge pixels look native
    inner = Image.new("RGBA", (40, 34), (0, 0, 0, 0))
    idraw = ImageDraw.Draw(inner)
    idraw.rounded_rectangle([6, 10, 33, 32], radius=4, fill=(255, 205, 45, 255), outline=(215, 110, 10, 255), width=1)
    # Mask face cleanly to rounded box interior
    fmask = Image.new("L", (26, 22), 0)
    ImageDraw.Draw(fmask).rounded_rectangle([0, 0, 25, 21], radius=4, fill=255)
    inner.paste(face, (7, 10), fmask)
    # Composite inner face onto box, then restore top-right diagonal ribbon highlight from tpl_im
    box.alpha_composite(inner)
    # Restore top lid (y < 10) and outer 2px edges from original golden box silhouette
    b_arr = np.asarray(box).copy()
    t_arr = np.asarray(tpl_im.convert("RGBA"))
    b_arr[:9, :, :] = t_arr[:9, :, :]
    b_arr[:, :4, :] = t_arr[:, :4, :]
    b_arr[:, 36:, :] = t_arr[:, 36:, :]
    # Keep original outer alpha silhouette
    b_arr[:, :, 3] = t_arr[:, :, 3]
    out_im = Image.fromarray(b_arr, "RGBA")

    return idd_codec.encode_sprite_ver2([out_im], [tpl_meta], flags=0)


def build_updated_client_string_xml(raw_2010: bytes) -> bytes:
    """
    Patches ClientData/ClientString XML inside fx.idd:
    - Keeps exact 4-byte LE length prefix + <DocumentElement> LangID=1033 GB18030 XML.
    - Fixes residual English entries via 057/314 (strict printf-format parity).
    - Adds CA.exe-referenced CN keys missing from 2010 ClientString.
    - Applies curated character name fixes & EquipIndividualItemNew.
    """
    if len(raw_2010) >= 4 and struct.unpack_from("<I", raw_2010, 0)[0] == len(raw_2010) - 4:
        xml_bytes = raw_2010[4:]
    else:
        xml_bytes = raw_2010
    root = ET.fromstring(xml_bytes.decode("gb18030", "replace"))
    d057 = loc_builder.load_xml_client_string(C057, "Fx.idx", "Fx")
    d314 = loc_builder.load_xml_client_string(C314, "FxDesktop.idx", "FxDesktop")

    elem_by_lower: dict[str, ET.Element] = {}
    for el in root.findall("Elem"):
        k = (el.findtext("key") or "").strip()
        if k:
            elem_by_lower[k.lower()] = el

    fixed_en = 0
    for el in root.findall("Elem"):
        k = (el.findtext("key") or "").strip()
        s_el = el.find("string")
        if not k or s_el is None:
            continue
        val = s_el.text or ""
        if not val.strip() or loc_builder.CJK_RE.search(val) or not loc_builder.ASCII_WORD_RE.search(val):
            continue
        orig_sig = loc_builder.printf_signature(val)
        cand = None
        if k in d057 and loc_builder.CJK_RE.search(d057[k]):
            cand = d057[k]
        elif k in d314 and loc_builder.CJK_RE.search(d314[k]):
            cand = d314[k]
        if cand is not None and loc_builder.printf_signature(cand) == orig_sig:
            s_el.text = cand
            fixed_en += 1

    # Add CA.exe-referenced CN keys missing in 2010
    import pefile
    pe = pefile.PE(str(GAME_ROOT / "CA.exe.bak"), fast_load=True)
    rdata_secs = [s for s in pe.sections if s.Name.decode("ascii", "ignore").strip("\x00") == ".rdata"]
    added_ca = 0
    if rdata_secs:
        rdata = rdata_secs[0]
        rbytes = pe.get_data(rdata.VirtualAddress, rdata.SizeOfRawData)
        ca_keys = {m.group(0).decode("ascii") for m in re.finditer(rb"[A-Za-z0-9_/\-\.]{4,80}(?=\x00)", rbytes)}
        for k in sorted(ca_keys):
            if k.lower() in elem_by_lower:
                continue
            cand = None
            if k in d057 and loc_builder.CJK_RE.search(d057[k]):
                cand = d057[k]
            elif k in d314 and loc_builder.CJK_RE.search(d314[k]):
                cand = d314[k]
            if cand is None:
                continue
            el = ET.SubElement(root, "Elem")
            ET.SubElement(el, "LangID").text = "1033"
            ET.SubElement(el, "key").text = k
            ET.SubElement(el, "string").text = cand
            elem_by_lower[k.lower()] = el
            added_ca += 1

    # Apply curated character names & UI keys (skip quest-only keys which go via S67)
    curated_n = 0
    for k, v in loc_builder.CURATED_OVERRIDES.items():
        if k.startswith(("WelcomeToBnB_", "Novice_")):
            continue
        el = elem_by_lower.get(k.lower())
        if el is not None:
            s_el = el.find("string")
            if s_el is None:
                s_el = ET.SubElement(el, "string")
            s_el.text = v
        else:
            el = ET.SubElement(root, "Elem")
            ET.SubElement(el, "LangID").text = "1033"
            ET.SubElement(el, "key").text = k
            ET.SubElement(el, "string").text = v
            elem_by_lower[k.lower()] = el
        curated_n += 1

    ET.indent(root, space="  ")
    out_xml = ET.tostring(root, encoding="unicode").encode("gb18030", "replace")
    print(f"  [ClientString] fixed_en={fixed_en}, added_ca={added_ca}, curated={curated_n}, total_elems={len(elem_by_lower)}")
    return struct.pack("<I", len(out_xml)) + out_xml


def build_pcroom_lua_cn() -> bytes:
    """Localized Simplified Chinese (GBK) Quest/cPCRoomGift matching NativeQuestService (10-min cycle)."""
    lua = r'''-- NumberData.Log1 : user sn (1)
-- NumberData.Log2 : gift index (0..6)
-- NumberData.Log3 : session start epoch
-- NumberData.Log4 : total claimed gifts
-- NumberData.Log5 : elapsed minutes
-- NumberData.Log6 : reserved

NumberData = {}
StringData = {}

CurrentTime = os.time()
ConnectingTime_25 = 10
ConnectingTime_10 = 5

function OnShowQuest()
	NumberData.IsSystemQuest = 1
	StringData.QuestName = "在线计时礼包"

	NumberData.Back_Visible = 1
	StringData.Back_Path = "Quest/Event_2006_07_01"

	NumberData.QuestBtn_Visible = 1
	StringData.QuestBtn_Path = "Quest/Event_2006_07_01_List"

	NumberData.DoneBtn_Count = 2
	NumberData.DoneBtn00_Visible = 0
	StringData.DoneBtn00_Path = "Quest/Event_2006_07_01_Bt02"
	NumberData.DoneBtn00_PosX = 212 + 17
	NumberData.DoneBtn00_PosY = 233 + 10

	NumberData.DoneBtn01_Visible = 0
	StringData.DoneBtn01_Path = "Quest/Event_2006_07_01_Bt02"
	NumberData.DoneBtn01_PosX = 212 + 17
	NumberData.DoneBtn01_PosY = 300 + 10

	local main_text_color = 6750208
	local white_text = 16777215
	local item_text_color = 16765303

	NumberData.Msg_Count = 4
	NumberData.Msg00_Style = 0
	NumberData.Msg00_TextColor = main_text_color
	NumberData.Msg00_OutlineColor = 0
	NumberData.Msg00_PosX = 127 + 17
	NumberData.Msg00_PosY = 159 + 10

	NumberData.Msg01_Style = 0
	NumberData.Msg01_TextColor = main_text_color
	NumberData.Msg01_OutlineColor = 0
	NumberData.Msg01_PosX = NumberData.Msg00_PosX
	NumberData.Msg01_PosY = NumberData.Msg00_PosY + 16

	NumberData.Msg02_Style = 0
	NumberData.Msg02_TextColor = main_text_color
	NumberData.Msg02_OutlineColor = 0
	NumberData.Msg02_PosX = NumberData.Msg01_PosX
	NumberData.Msg02_PosY = NumberData.Msg01_PosY + 16

	NumberData.Msg03_Style = 0
	NumberData.Msg03_TextColor = white_text
	NumberData.Msg03_OutlineColor = 0
	NumberData.Msg03_PosX = 51 + 17
	NumberData.Msg03_PosY = 329 + 10

	NumberData.Img_Count = 5
	NumberData.Img00_Frame = 0
	NumberData.Img00_PosX = 29 + 17
	NumberData.Img00_PosY = 224 + 10

	NumberData.Img01_Frame = 0
	NumberData.Img01_PosX = 29 + 17
	NumberData.Img01_PosY = 291 + 10

	StringData.Img02_Path = "Quest/Event_2006_07_01_Count"
	NumberData.Img02_Frame = 0
	NumberData.Img02_PosX = 134 + 17
	NumberData.Img02_PosY = 239 + 10

	StringData.Img03_Path = "Quest/Event_2006_07_01_Count"
	NumberData.Img03_Frame = 0
	NumberData.Img03_PosX = 165 + 17
	NumberData.Img03_PosY = 239 + 10

	StringData.Img04_Path = "Quest/Event_2006_07_01_Item"
	NumberData.Img04_Frame = 0
	NumberData.Img04_PosX = 143 + 17
	NumberData.Img04_PosY = 301 + 10

	local GiftArray = {}
	for i = 0, 6 do GiftArray[i] = {} end
	GiftArray[0]["ItemName"] = "自救针 10个 + 1万金"
	GiftArray[0]["Frame"] = 1
	GiftArray[1]["ItemName"] = "自救针 10个 + 1万金"
	GiftArray[1]["Frame"] = 1
	GiftArray[2]["ItemName"] = "护盾 10个 + 1万金"
	GiftArray[2]["Frame"] = 2
	GiftArray[3]["ItemName"] = "自救针 10个 + 1万金"
	GiftArray[3]["Frame"] = 1
	GiftArray[4]["ItemName"] = "飞镖 10个 + 1万金"
	GiftArray[4]["Frame"] = 3
	GiftArray[5]["ItemName"] = "自救针 10个 + 1万金"
	GiftArray[5]["Frame"] = 1
	GiftArray[6]["ItemName"] = "弹簧 10个 + 1万金"
	GiftArray[6]["Frame"] = 0

	local elapseMinutes = NumberData.Log5 or 0
	local remainMinutes = ConnectingTime_25 - elapseMinutes
	if remainMinutes > ConnectingTime_25 then remainMinutes = ConnectingTime_25 end
	if remainMinutes < 0 then remainMinutes = 0 end

	NumberData.Img03_Frame = remainMinutes - math.floor(remainMinutes / 10) * 10
	NumberData.Img02_Frame = math.floor(remainMinutes / 10) - math.floor(math.floor(remainMinutes / 10) / 10) * 10

	local giftIdx = (NumberData.Log2 or 0) % 7
	if elapseMinutes >= ConnectingTime_25 then
		NumberData.Img02_Frame = 0
		NumberData.Img03_Frame = 0
		NumberData.Img04_Frame = GiftArray[giftIdx]["Frame"]
		StringData.Msg00_Content = "在线满 10 分钟啦！"
		StringData.Msg01_Content = "点击下方按钮领取好礼吧~"
		StringData.Msg02_Content = "领完后自动开启下一轮计时"
		NumberData.Msg03_TextColor = item_text_color
		StringData.Msg03_Content = GiftArray[giftIdx]["ItemName"]
		NumberData.DoneBtn01_Visible = 1
	elseif elapseMinutes >= ConnectingTime_10 then
		StringData.Img01_Path = "Quest/Event_2006_07_01_Bar01"
		NumberData.Img04_Frame = GiftArray[giftIdx]["Frame"] + 4
		StringData.Msg00_Content = "距离下次领奖还剩 "..remainMinutes.." 分钟"
		StringData.Msg01_Content = "继续在泡泡堂畅玩即可累计时间"
		StringData.Msg02_Content = "本轮已领次数: "..(NumberData.Log4 or 0)
		StringData.Msg03_Content = GiftArray[giftIdx]["ItemName"]
	else
		StringData.Img01_Path = "Quest/Event_2006_07_01_Bar01"
		NumberData.Img04_Frame = GiftArray[giftIdx]["Frame"] + 4
		if (NumberData.Log4 or 0) == 0 then
			StringData.Msg00_Content = "欢迎来到经典泡泡堂！"
			StringData.Msg01_Content = "每在线满 "..ConnectingTime_25.." 分钟即可免费"
			StringData.Msg02_Content = "领取实用道具与金币礼包！"
		else
			StringData.Msg00_Content = "已领取 "..(NumberData.Log4 or 0).." 份在线礼包！"
			StringData.Msg01_Content = "再在线 "..remainMinutes.." 分钟即可"
			StringData.Msg02_Content = "继续领取下一轮丰厚好礼~"
		end
		StringData.Msg03_Content = GiftArray[giftIdx]["ItemName"]
	end
end

function OnNaviButtonClicked()
	return 0
end
'''
    return lua.encode("gbk")


def build_novice_lua_cn() -> bytes:
    """
    Quest/cNovice using 2010's native KBNB_Novice_2008_12_10_* sprites + S67 UseDBString=1 keys!
    Matches NativeQuestService.buildNoviceRow():
      Log1 = ready (1/0), Log2 = stage (1..10, 10=done), Log3 = progress, Log4 = target.
    """
    lua = r'''-- Classic 9-Stage Novice Challenge Quest (linked with NativeQuestService & S67 qstr.ssd)
-- Log1: ready (1=claimable, 0=in progress)
-- Log2: stage (1..9, 10=completed)
-- Log3: current progress
-- Log4: stage target

NumberData = {}
StringData = {}

function OnShowQuest()
	NumberData.UseDBString = 1
	NumberData.IsSystemQuest = 1
	StringData.QuestName = "Novice_QuestName"

	NumberData.Back_Visible = 1
	StringData.Back_Path = "Quest/KBNB_Novice_2008_12_10_Back01"

	NumberData.QuestBtn_Visible = 1
	StringData.QuestBtn_Path = "Quest/KBNB_Novice_2008_12_10_List"

	local stage = NumberData.Log2 or 1
	if stage < 1 then stage = 1 end
	if stage > 10 then stage = 10 end
	local ready = NumberData.Log1 or 0
	local prog = NumberData.Log3 or 0
	local target = NumberData.Log4 or 1

	-- Stage illustration banner (202x126 JPEG)
	local imgPaths = {
		[1] = "Quest/KBNB_Novice_2008_12_10_Quest01_1",
		[2] = "Quest/KBNB_Novice_2008_12_10_Quest02",
		[3] = "Quest/KBNB_Novice_2008_12_10_Quest03",
		[4] = "Quest/KBNB_Novice_2008_12_10_Quest04",
		[5] = "Quest/KBNB_Novice_2008_12_10_Quest05",
		[6] = "Quest/KBNB_Novice_2008_12_10_Quest06",
		[7] = "Quest/KBNB_Novice_2008_12_10_Quest07",
		[8] = "Quest/KBNB_Novice_2008_12_10_Quest08",
		[9] = "Quest/KBNB_Novice_2008_12_10_Quest09",
	}
	local btnPaths = {
		[1] = "Quest/KBNB_Novice_2008_12_10_bt01",
		[2] = "Quest/KBNB_Novice_2008_12_10_bt02",
		[3] = "Quest/KBNB_Novice_2008_12_10_bt03",
		[4] = "Quest/KBNB_Novice_2008_12_10_bt04",
		[5] = "Quest/KBNB_Novice_2008_12_10_bt05",
		[6] = "Quest/KBNB_Novice_2008_12_10_bt06",
		[7] = "Quest/KBNB_Novice_2008_12_10_bt07",
		[8] = "Quest/KBNB_Novice_2008_12_10_bt08",
		[9] = "Quest/KBNB_Novice_2008_12_10_bt09",
	}

	local picIdx = stage
	if picIdx > 9 then picIdx = 9 end
	NumberData.Img_Count = 1
	StringData.Img00_Path = imgPaths[picIdx]
	NumberData.Img00_Frame = 0
	NumberData.Img00_PosX = 62
	NumberData.Img00_PosY = 44

	local titleColor = 10567680
	local bodyColor = 3355443
	local rewardColor = 13382400

	NumberData.Msg_Count = 3
	NumberData.Msg00_Style = 0
	NumberData.Msg00_TextColor = titleColor
	NumberData.Msg00_OutlineColor = 0
	NumberData.Msg00_PosX = 32
	NumberData.Msg00_PosY = 182

	NumberData.Msg01_Style = 0
	NumberData.Msg01_TextColor = bodyColor
	NumberData.Msg01_OutlineColor = 0
	NumberData.Msg01_PosX = 32
	NumberData.Msg01_PosY = 202

	NumberData.Msg02_Style = 0
	NumberData.Msg02_TextColor = rewardColor
	NumberData.Msg02_OutlineColor = 0
	NumberData.Msg02_PosX = 32
	NumberData.Msg02_PosY = 222

	if stage >= 10 then
		StringData.Msg00_Content = "Novice_Done_L1"
		StringData.Msg01_Content = "Novice_Done_L2"
		StringData.Msg02_Content = "Novice_Done_L3"
		NumberData.DoneBtn_Count = 0
	else
		StringData.Msg00_Content = "Novice_S"..stage.."_L1"
		StringData.Msg01_Content = "Novice_S"..stage.."_L2"
		StringData.Msg02_Content = "Novice_S"..stage.."_L3"
		NumberData.DoneBtn_Count = 1
		if ready == 1 then
			NumberData.DoneBtn00_Visible = 1
		else
			NumberData.DoneBtn00_Visible = 0
		end
		StringData.DoneBtn00_Path = btnPaths[stage]
		NumberData.DoneBtn00_PosX = 86
		NumberData.DoneBtn00_PosY = 246
	end

	return 0
end

function OnNaviButtonClicked()
	return 0
end
'''
    return lua.encode("gbk")


def patch_bomber_attr(raw_2010: bytes, flags: int) -> bytes:
    """Rewrites NPC slots 21..24 inside 2010 Attr/BomberAttr (32 x 57B) with C14/C15/C17/C16."""
    plain = bytearray(idd_codec.decrypt_idd(raw_2010, flags))
    assert len(plain) == 32 * 57, f"Unexpected BomberAttr size: {len(plain)}"
    for slot, path_str, vals in BOMBER_SLOT_UPDATES:
        pb = path_str.encode("ascii")
        assert len(pb) == 13, f"Path must be 13 bytes: {path_str}"
        rec = struct.pack("<I", 13) + pb + struct.pack("<10I", *vals)
        assert len(rec) == 57
        plain[slot * 57 : (slot + 1) * 57] = rec
    return idd_codec.encrypt_idd(bytes(plain), flags)


def load_orig_pack(pack_stem: str) -> tuple[int, int, dict[str, tuple[bytes, int, int]]]:
    """Loads all entries from `<pack>.idx.orig` + `<pack>.idd.orig`."""
    idx_orig = C2010 / f"{pack_stem}.idx.orig"
    idd_orig = C2010 / f"{pack_stem}.idd.orig"
    assert idx_orig.exists() and idd_orig.exists(), f"Missing permanent backup {idx_orig} / {idd_orig}"
    magic, f1, raw_entries = idd_codec.parse_idx_raw(idx_orig)
    assets: dict[str, tuple[bytes, int, int]] = {}
    with idd_orig.open("rb") as f:
        for raw_name, off, size, flags, crc in raw_entries:
            name = raw_name.decode("cp949", "replace")
            f.seek(off)
            data = f.read(size)
            assets[name] = (data, flags, crc)
    return magic, f1, assets


def write_pack_atomic(
    pack_stem: str,
    magic: int,
    f1: int,
    assets: dict[str, tuple[bytes, int, int]],
) -> None:
    """Writes `<pack>.idd.tmp` & `<pack>.idx.tmp`, verifies round-trip + CRC32, then atomically swaps pair with rollback."""
    idd_tmp = C2010 / f"{pack_stem}.idd.tmp"
    idx_tmp = C2010 / f"{pack_stem}.idx.tmp"
    idd_dst = C2010 / f"{pack_stem}.idd"
    idx_dst = C2010 / f"{pack_stem}.idx"
    idd_prev = C2010 / f"{pack_stem}.idd.prev"
    idx_prev = C2010 / f"{pack_stem}.idx.prev"

    sorted_keys = sorted(assets.keys(), key=lambda s: s.lower())
    idx_records: list[tuple[str, int, int, int, int]] = []
    with idd_tmp.open("wb") as f:
        for k in sorted_keys:
            data, flags, crc = assets[k]
            if flags != 0:
                plain = idd_codec.decrypt_idd(data, flags)
                crc = idd_codec.compute_idd_crc(flags, plain)
            off = f.tell()
            f.write(data)
            idx_records.append((k, off, len(data), flags, crc))

    idx_bytes = idd_codec.write_idx(idx_records, magic, f1)
    idx_tmp.write_bytes(idx_bytes)

    # Round-trip + bounds + CRC self-test on candidate .tmp BEFORE touching live files!
    m2, f2, recs2 = idd_codec.parse_idx_raw(idx_tmp)
    assert m2 == magic and f2 == f1 and len(recs2) == len(idx_records), "idx self-test count mismatch"
    idd_size = idd_tmp.stat().st_size
    with idd_tmp.open("rb") as f_chk:
        for raw_nb, off, sz, fl, cr in recs2:
            assert off + sz <= idd_size, f"idx offset out of bounds for {raw_nb!r}"
            if fl != 0:
                f_chk.seek(off)
                plain = idd_codec.decrypt_idd(f_chk.read(sz), fl)
                exp_crc = idd_codec.compute_idd_crc(fl, plain)
                assert cr == exp_crc and cr != 0, f"candidate CRC mismatch on {raw_nb!r}"

    # Paired swap with automatic rollback if second replace fails
    had_prev = idd_dst.exists() and idx_dst.exists()
    if had_prev:
        if idd_prev.exists():
            idd_prev.unlink()
        if idx_prev.exists():
            idx_prev.unlink()
        shutil.copy2(idd_dst, idd_prev)
        shutil.copy2(idx_dst, idx_prev)
    try:
        os.replace(idd_tmp, idd_dst)
        os.replace(idx_tmp, idx_dst)
    except Exception:
        if had_prev and idd_prev.exists() and idx_prev.exists():
            try:
                os.replace(idd_prev, idd_dst)
                os.replace(idx_prev, idx_dst)
            except Exception:
                pass
        raise
    else:
        for p in (idd_prev, idx_prev):
            if p.exists():
                try:
                    p.unlink()
                except Exception:
                    pass
    print(f"Wrote {idx_dst.name} ({len(recs2)} entries) + {idd_dst.name} ({idd_size / (1024*1024):.1f} MB) [VERIFIED]")


def apply_step5(assets: dict[str, tuple[bytes, int, int]]) -> None:
    print("=== Applying Step 5: CN UI/Audio/ClientString/Quests/30-Char Pack ===")
    idx057 = idd_codec.parse_idx(C057 / "Fx.idx")
    idx314_by_pack = {
        stem: idd_codec.parse_idx(C314 / f"{stem}.idx")
        for stem in ("Fx", "FxDesktop", "FxCharacter", "FxContents")
    }

    # 1. Localize residual English UI art from 057
    ui_replaced = 0
    for k in list(assets.keys()):
        if not k.startswith(UI_LOCALIZE_PREFIXES) or k in NEVER_OVERWRITE_UI:
            continue
        if k not in idx057:
            continue
        r10 = assets[k][0]
        r57 = idd_codec.read_asset("Fx", idx057[k], C057)
        if r10 == r57:
            continue
        if r10[:2] == b"\xff\xd8" and r57[:2] == b"\xff\xd8":
            assets[k] = (r57, idx057[k]["flags"], idx057[k]["crc"])
            ui_replaced += 1
        elif len(r10) >= 16 and len(r57) >= 16:
            nf10, v10 = struct.unpack_from("<2I", r10, 0)
            nf57, v57 = struct.unpack_from("<2I", r57, 0)
            if v10 == 2 and v57 == 2 and (nf10 == nf57 or k in ALLOW_DIFF_FRAME_BANNERS):
                assets[k] = (r57, idx057[k]["flags"], idx057[k]["crc"])
                ui_replaced += 1
    print(f"  [UI-057] localized {ui_replaced} sprites/JPEGs")

    # 2. Polish assets & CN voiceovers from 057
    pol_n = 0
    for k in POLISH_FROM_057:
        if k in idx057:
            r57 = idd_codec.read_asset("Fx", idx057[k], C057)
            assets[k] = (r57, idx057[k]["flags"], idx057[k]["crc"])
            pol_n += 1
    print(f"  [Polish-057] packed {pol_n} voiceovers/HUD/item sprites")

    # 3. 314 UI & badge & couple ring upgrades
    upg_n = 0
    for stem, k in UPGRADES_FROM_314:
        idx314 = idx314_by_pack[stem]
        if k in idx314:
            r314 = idd_codec.read_asset(stem, idx314[k], C314)
            assets[k] = (r314, idx314[k]["flags"], idx314[k]["crc"])
            upg_n += 1
    print(f"  [Upgrades-314] packed {upg_n} sprites (LevelUp/Present/480f Rotate000/Twinkle/29f CoupleRing)")

    # 4. Copy 057 nm.bik opening movie (nm.bik.orig already backed up permanently!)
    assert (C2010 / "nm.bik.orig").exists(), "Missing nm.bik.orig backup!"
    shutil.copy2(C057 / "nm.bik", C2010 / "nm.bik")
    print(f"  [Video] deployed 057 CN nm.bik ({(C2010 / 'nm.bik').stat().st_size} bytes)")

    # 5. Upgrade ClientData/ClientString XML inside fx.idd
    cs_raw, cs_fl, cs_crc = assets["ClientData/ClientString"]
    assets["ClientData/ClientString"] = (build_updated_client_string_xml(cs_raw), cs_fl, 0)

    # 6. Pack Multi-Native Quest Lua scripts (cPCRoomGift + cNovice)
    assets["Quest/cPCRoomGift"] = (build_pcroom_lua_cn(), 0, 0)
    assets["Quest/cNovice"] = (build_novice_lua_cn(), 0, 0)
    print("  [Quests] packed Quest/cPCRoomGift (CN 10-min) & Quest/cNovice (S67 9-stage)")

    # 7. Import 314 characters C14/C15/C16/C17 + fill missing C08/C18 frames
    idx314c = idx314_by_pack["FxCharacter"]
    char_added = 0
    for code in CHARS_FROM_314_FULL:
        pfx = f"Character/{code}-"
        for k, e in idx314c.items():
            if k.startswith(pfx):
                assets[k] = (idd_codec.read_asset("FxCharacter", e, C314), e["flags"], e["crc"])
                char_added += 1
    fill_added = 0
    for code in CHARS_FROM_314_FILL:
        pfx = f"Character/{code}-"
        for k, e in idx314c.items():
            if k.startswith(pfx) and k not in assets:
                assets[k] = (idd_codec.read_asset("FxCharacter", e, C314), e["flags"], e["crc"])
                fill_added += 1
    print(f"  [Chars-314] imported C14/C15/C16/C17 ({char_added} sprites), filled C08/C18 (+{fill_added} sprites)")

    # 8. Synthesize missing BlinkSmall_A for C14/C15/C16/C23/C24
    bs_added = 0
    for code in CHARS_NEED_BLINKSMALL:
        for layer in ("Static", "Adjust"):
            k_dst = f"Character/{code}-BlinkSmall_ALayer{layer}"
            k_src = f"Character/{code}-Blink_ALayer{layer}"
            if k_dst not in assets and k_src in assets:
                src_raw, src_fl, _ = assets[k_src]
                assets[k_dst] = (derive_blinksmall_from_blink(src_raw), src_fl, 0)
                bs_added += 1
    print(f"  [Chars-Fix] synthesized {bs_added} BlinkSmall_A sprites for C14/C15/C16/C23/C24")

    # 9. Rewrite Attr/BomberAttr slots 21..24 (32 x 57B, re-encrypted)
    ba_raw, ba_fl, ba_crc = assets["Attr/BomberAttr"]
    assets["Attr/BomberAttr"] = (patch_bomber_attr(ba_raw, ba_fl), ba_fl, ba_crc)
    print("  [BomberAttr] mapped slots 21=C14, 22=C15, 23=C17, 24=C16 (32 x 57B intact)")

    # 10. Synthesize Etc/SelChara21..24 & 30..31 + export GM portraits char_21..24/30..31.png
    tpl_sel00 = assets["Etc/SelChara00"][0]
    GM_CHARS_DIR.mkdir(parents=True, exist_ok=True)
    for slot, (code, tint) in CHAR_PREVIEW_TINTS.items():
        preview = compose_character_preview(code, tint, assets)
        # Save clean square 64x64 GM portrait
        sq = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
        p_copy = preview.copy()
        p_copy.thumbnail((58, 58), Image.Resampling.NEAREST)
        sq.paste(p_copy, ((64 - p_copy.width) // 2, (64 - p_copy.height) // 2), p_copy)
        sq.save(GM_CHARS_DIR / f"char_{slot:02d}.png")
        # Build 8-frame SelChara sprite for client waiting room / selection UI
        sc_raw = build_selchara_sprite(preview, tpl_sel00)
        assets[f"Etc/SelChara{slot:02d}"] = (sc_raw, 0, 0)
    print("  [SelChara] synthesized Etc/SelChara21..24 & 30..31 + exported GM char portraits")

    # 11. Build Item/Bomber%d shop card icons for all 22 unlockable characters!
    tpl_bm10 = assets["Item/Bomber10"][0]
    bm_synth = 0
    for bid in UNLOCKABLE_BOMBERS:
        k_bm = f"Item/Bomber{bid}"
        if k_bm in assets:
            continue  # Keep authentic Item/Bomber10 (2010) and Item/Bomber11 (057)
        k_sc = f"Etc/SelChara{bid:02d}"
        assert k_sc in assets, f"Missing {k_sc} for {k_bm}"
        assets[k_bm] = (build_bomber_shop_icon(assets[k_sc][0], tpl_bm10), 0, 0)
        bm_synth += 1
    print(f"  [ShopIcons] synthesized {bm_synth} Item/Bomber%d golden-box shop icons (22/22 complete!)")


def unpack_object_table(plain: bytes) -> list[tuple[bytes, bytes | None]]:
    """Parses decrypted ObjectTable/ObjectTable into [(raw_name_bytes, payload_or_None), ...]."""
    cnt = struct.unpack_from("<I", plain, 0)[0]
    pos = 4
    meta: list[tuple[bytes, int]] = []
    for _ in range(cnt):
        slen = struct.unpack_from("<I", plain, pos)[0]
        pos += 4
        nb = plain[pos : pos + slen]
        pos += slen
        off = struct.unpack_from("<i", plain, pos)[0]
        pos += 4
        meta.append((nb, off))
    valid_offs = sorted({off for _, off in meta if off >= 0})
    off_to_end = {
        o: (valid_offs[i + 1] if i + 1 < len(valid_offs) else len(plain))
        for i, o in enumerate(valid_offs)
    }
    return [(nb, None if off < 0 else plain[off : off_to_end[off]]) for nb, off in meta]


def pack_object_table(records: list[tuple[bytes, bytes | None]]) -> bytes:
    """Packs [(raw_name_bytes, payload_or_None), ...] back into exact ObjectTable binary format."""
    hdr_sz = 4 + sum(4 + len(nb) + 4 for nb, _ in records)
    out_hdr = bytearray(struct.pack("<I", len(records)))
    out_body = bytearray()
    for nb, payload in records:
        out_hdr.extend(struct.pack("<I", len(nb)))
        out_hdr.extend(nb)
        if payload is None:
            out_hdr.extend(struct.pack("<i", -1))
        else:
            out_hdr.extend(struct.pack("<i", hdr_sz + len(out_body)))
            out_body.extend(payload)
    return bytes(out_hdr) + bytes(out_body)


def unpack_anim_template(payload: bytes) -> list[tuple[bytes, bytes, list[tuple[int, int]]]]:
    """Parses one ObjectTable animation template (exact CA.exe 0x0047e7e0 layout)."""
    cnt = struct.unpack_from("<I", payload, 0)[0]
    pos = 4
    anims: list[tuple[bytes, bytes, list[tuple[int, int]]]] = []
    for _ in range(cnt):
        label_len = struct.unpack_from("<I", payload, pos)[0]
        pos += 4
        label = payload[pos : pos + label_len]
        pos += label_len
        sprite_len = struct.unpack_from("<I", payload, pos)[0]
        pos += 4
        sprite = payload[pos : pos + sprite_len]
        pos += sprite_len
        frame_cnt = struct.unpack_from("<I", payload, pos)[0]
        pos += 4
        frames = [struct.unpack_from("<2i", payload, pos + 8 * k) for k in range(frame_cnt)]
        pos += 8 * frame_cnt
        anims.append((label, sprite, frames))
    assert pos == len(payload), f"Template parse leftover {len(payload) - pos} bytes (cnt={cnt})"
    return anims


def pack_anim_template(anims: list[tuple[bytes, bytes, list[tuple[int, int]]]]) -> bytes:
    """Exact inverse of unpack_anim_template()."""
    out = bytearray(struct.pack("<I", len(anims)))
    for label, sprite, frames in anims:
        out.extend(struct.pack("<I", len(label)))
        out.extend(label)
        out.extend(struct.pack("<I", len(sprite)))
        out.extend(sprite)
        out.extend(struct.pack("<I", len(frames)))
        for fi, dur in frames:
            out.extend(struct.pack("<2i", fi, dur))
    return bytes(out)


def crop_anim_template(payload: bytes, max_anims: int = 76) -> bytes:
    """Keeps the first min(animCount, max_anims) groups, preserving original English labels/sprites/frames."""
    anims = unpack_anim_template(payload)
    return pack_anim_template(anims[:max_anims])


def expected_merged_ot_baseline() -> list[tuple[bytes, bytes | None]]:
    """
    Independently replays the 057 `Tile*` merge on the immutable 2010 `fx.idd.orig` to rebuild the
    2,281-entry baseline (0..2280), so the repacked table can be compared record-for-record.
    """
    idx10 = idd_codec.parse_idx(C2010 / "fx.idx.orig")
    e10 = idx10["ObjectTable/ObjectTable"]
    with (C2010 / "fx.idd.orig").open("rb") as f:
        f.seek(e10["off"])
        raw10 = f.read(e10["size"])
    recs10 = unpack_object_table(idd_codec.decrypt_idd(raw10, e10["flags"]))
    idx57 = idd_codec.parse_idx(C057 / "Fx.idx")
    e57 = idx57["ObjectTable/ObjectTable"]
    recs57 = unpack_object_table(
        idd_codec.decrypt_idd(idd_codec.read_asset("Fx", e57, C057), e57["flags"])
    )
    seen = {nb.decode("cp949", "replace").lower() for nb, _ in recs10}
    out = list(recs10)
    for nb, payload in recs57:
        nm = nb.decode("cp949", "replace")
        if nm.lower() in seen or not nm.startswith("Tile"):
            continue
        seen.add(nm.lower())
        out.append((nb, payload))
    return out


def load_object_table_from_orig(pack_stem: str, key: str) -> tuple[list[tuple[bytes, bytes | None]], int]:
    """Loads `<pack>.idx.orig`::key, decrypts it and asserts an exact pack_object_table() round-trip."""
    idx = idd_codec.parse_idx(C2010 / f"{pack_stem}.idx.orig")
    e = idx[key]
    with (C2010 / f"{pack_stem}.idd.orig").open("rb") as f:
        f.seek(e["off"])
        raw = f.read(e["size"])
    plain = idd_codec.decrypt_idd(raw, e["flags"])
    recs = unpack_object_table(plain)
    assert pack_object_table(recs) == plain, f"{pack_stem} {key} round-trip mismatch"
    return recs, e["flags"]


def remap_057_map_plain(
    plain: bytes,
    ot57_names: list[str],
    name_to_merged_idx: dict[str, int],
) -> tuple[bytes, int, int]:
    """
    Remaps all (groundObjId, blockObjId) ObjectTable indices inside a ver=1000 057 map
    from 057's ObjectTable index space into our merged 2010 ObjectTable index space.
    Returns (remapped_plain_bytes, w, h).
    """
    ver, _max_p, _rounds, w, h, n_spawns, _f6 = struct.unpack_from("<7I", plain, 0)
    assert ver == 1000, f"Unsupported map ver={ver}"
    pre_off = 76 + n_spawns * 8
    pre_val = struct.unpack_from("<I", plain, pre_off)[0]
    assert pre_val == 0, f"Unexpected pre_val={pre_val}"
    grid_start = pre_off + 4
    grid_end = grid_start + w * h * 8
    assert grid_end <= len(plain), f"Map grid_end={grid_end} > len={len(plain)}"

    buf = bytearray(plain)
    for off in range(grid_start, grid_end, 4):
        oid = struct.unpack_from("<i", buf, off)[0]
        if oid <= 0:
            continue
        assert oid < len(ot57_names), f"Map oid={oid} out of 057 ObjectTable range"
        nm = ot57_names[oid]
        new_id = name_to_merged_idx.get(nm.lower())
        assert new_id is not None, f"Unmapped 057 ObjectTable tile: {nm!r}"
        struct.pack_into("<i", buf, off, new_id)
    return bytes(buf), w, h


# Prefix -> (theme_id, group, stage, tail_type, cn_label) for classic PvP 057 maps
PVP_MAP_THEME_RULES = [
    ("ExVillage",  (240, "Village",  "Village",  1, "经典加长小区")),
    ("ExPatrit",   (220, "Patrit",   "Patrit",   1, "经典加长海盗")),
    ("ExFactory",  (150, "Factory",  "Factory",  1, "经典加长工厂")),
    ("ExCamp",     (120, "Camp",     "Camp",     1, "经典加长营地")),
    ("ExBula",     (110, "Bula",     "Bula",     1, "经典加长海岛")),
    ("ExTomb",     (130, "Cemetery", "Cemetery", 1, "经典加长古墓")),
    ("Village",    (240, "Village",  "Village",  1, "经典小区")),
    ("Patrit",     (220, "Patrit",   "Patrit",   1, "经典海盗")),
    ("Factory",    (150, "Factory",  "Factory",  1, "经典工厂")),
    ("Forest",     (160, "Forest",   "Forest",   1, "经典森林")),
    ("Ocean",      (210, "Ocean",    "Ocean",    1, "经典海洋")),
    ("Camp",       (120, "Camp",     "Camp",     1, "经典营地")),
    ("Cemetery",   (130, "Cemetery", "Cemetery", 1, "经典墓地")),
    ("Zombie",     (130, "Cemetery", "Cemetery", 1, "经典僵尸村")),
    ("Desert",     (140, "Desert",   "Desert",   1, "经典沙漠")),
    ("Ice",        (170, "Ice",      "Ice",      1, "经典冰川")),
    ("Xmas",       (170, "Ice",      "Ice",      1, "经典圣诞")),
    ("Bula",       (110, "Bula",     "Bula",     1, "经典布拉")),
    ("PangLand",   (100, "PangLand", "PangLand", 1, "经典游乐园")),
    ("Kart",       (100, "PangLand", "PangLand", 1, "经典卡丁赛车")),
    ("Mine",       (150, "Factory",  "Factory",  1, "经典矿山")),
    ("Hidden",     (100, "PangLand", "PangLand", 1, "隐藏经典图")),
    ("Kfg",        (100, "PangLand", "PangLand", 1, "经典功夫")),
    ("Ladder",     (100, "PangLand", "PangLand", 1, "经典天梯")),
    ("Tournament", (100, "PangLand", "PangLand", 1, "经典争霸赛")),
]

# PvE / system prefixes that we pack into fx.idd (for native map completeness) but do NOT add as PvP rooms
SKIP_PVP_REGISTER_PREFIXES = ("Monster", "MonPen", "MonSeal", "EBS", "Bonus", "Tutorial", "Event", "Square")


def apply_step7_maps(assets: dict[str, tuple[bytes, int, int]]) -> None:
    print("=== Applying Step 7: 349 Classic 057 Maps + Tile21 + ObjectTable Remap ===")
    idx057 = idd_codec.parse_idx(C057 / "Fx.idx")

    # 1. Copy missing Tile* sprites from 057 (Tile21 105 + Tile18 3 + Tile20 1)
    tile_added = 0
    for k, e in idx057.items():
        if k.startswith("Tile") and not k.startswith("TileInfo/") and k not in assets:
            assets[k] = (idd_codec.read_asset("Fx", e, C057), e["flags"], e["crc"])
            tile_added += 1
    print(f"  [Tiles-057] imported {tile_added} missing Tile* sprites (incl. Tile21)")

    # 2. Merge missing Tile* entries from 057 ObjectTable into 2010 ObjectTable (preserving 0..2169 untouched!)
    ot10_raw, ot10_fl, ot10_crc = assets["ObjectTable/ObjectTable"]
    ot10_plain = idd_codec.decrypt_idd(ot10_raw, ot10_fl)
    ot10_recs = unpack_object_table(ot10_plain)
    assert pack_object_table(ot10_recs) == ot10_plain, "2010 ObjectTable roundtrip check failed!"

    ot57_e = idx057["ObjectTable/ObjectTable"]
    ot57_plain = idd_codec.decrypt_idd(idd_codec.read_asset("Fx", ot57_e, C057), ot57_e["flags"])
    ot57_recs = unpack_object_table(ot57_plain)
    ot57_names = [nb.decode("cp949", "replace") for nb, _ in ot57_recs]

    name_to_merged: dict[str, int] = {
        nb.decode("cp949", "replace").lower(): idx for idx, (nb, _) in enumerate(ot10_recs)
    }
    merged_ot_recs = list(ot10_recs)
    ot_added = 0
    for nb, payload in ot57_recs:
        nm = nb.decode("cp949", "replace")
        if nm.lower() in name_to_merged:
            continue
        if nm.startswith("Tile"):
            name_to_merged[nm.lower()] = len(merged_ot_recs)
            merged_ot_recs.append((nb, payload))
            ot_added += 1

    # 2b. Append the 4 ported characters' 17 animation templates from the 314 Fx ObjectTable.
    #     Without them CGameObjectTemplate::GetAnimCount() (0x0047bf20) throws CSysException -> process dies
    #     the moment C14/C15/C16/C17 enters a room (P0-1). 0..2280 indices/payloads stay byte-identical.
    baseline_recs = list(merged_ot_recs)
    idx314f = idd_codec.parse_idx(C314 / "Fx.idx")
    ot314_e = idx314f["ObjectTable/ObjectTable"]
    ot314_plain = idd_codec.decrypt_idd(idd_codec.read_asset("Fx", ot314_e, C314), ot314_e["flags"])
    ot314_by_name = {
        nb.decode("cp949", "replace"): (nb, payload) for nb, payload in unpack_object_table(ot314_plain)
    }
    tpl_frames = 0
    for tname, max_anims in PORT_CHAR_TEMPLATES:
        assert tname in ot314_by_name, f"Missing 314 ObjectTable template {tname}"
        raw_name, payload = ot314_by_name[tname]
        cropped = crop_anim_template(payload, max_anims)
        tpl_frames += sum(len(frames) for _lbl, _sp, frames in unpack_anim_template(cropped))
        merged_ot_recs.append((raw_name, cropped))
    assert len(merged_ot_recs) == 2298, f"Expected 2,298 ObjectTable entries, got {len(merged_ot_recs)}"
    assert merged_ot_recs[: len(baseline_recs)] == baseline_recs, "ObjectTable 0..2280 was modified!"
    print(
        f"  [CharTemplates] appended {len(PORT_CHAR_TEMPLATES)} 314 templates "
        f"(indices {len(baseline_recs)}..{len(merged_ot_recs)-1}, frames={tpl_frames}, "
        f"0..{len(baseline_recs)-1} byte-identical)"
    )

    # 2c. StaticChar/Hedgehog-* (single-layer, referenced bare by template anims 58..75) is present in the
    #     2010 pack already; import from 314 FxDesktop only as a guard if a future .orig lacks them.
    idx314d = idd_codec.parse_idx(C314 / "FxDesktop.idx")
    hh_added = 0
    for hk, he in idx314d.items():
        if hk.startswith(HEDGEHOG_SPRITE_PREFIX) and hk not in assets:
            assets[hk] = (idd_codec.read_asset("FxDesktop", he, C314), he["flags"], he["crc"])
            hh_added += 1
    print(f"  [Hedgehog] imported {hh_added} StaticChar/Hedgehog* sprites from 314 FxDesktop")

    merged_ot_plain = pack_object_table(merged_ot_recs)
    assets["ObjectTable/ObjectTable"] = (idd_codec.encrypt_idd(merged_ot_plain, ot10_fl), ot10_fl, 0)
    print(
        f"  [ObjectTable] merged +{ot_added} 057 Tile* entries "
        f"(total={len(merged_ot_recs)}, 0..{len(ot10_recs)-1} preserved)"
    )

    # Golden self-test: remap 057 Map/Village00 & Map/Monster01 and verify 100% cell-by-cell match vs 2010!
    for test_mk in ("Map/Village00", "Map/Monster01"):
        r10_t, fl10_t, _ = assets[test_mk]
        p10_t = idd_codec.decrypt_idd(r10_t, fl10_t)
        e57_t = idx057[test_mk]
        p57_t = idd_codec.decrypt_idd(idd_codec.read_asset("Fx", e57_t, C057), e57_t["flags"])
        remapped_t, tw, th = remap_057_map_plain(p57_t, ot57_names, name_to_merged)
        ns = struct.unpack_from("<I", p10_t, 20)[0]
        gs = 76 + ns * 8 + 4
        ge = gs + tw * th * 8
        assert remapped_t[gs:ge] == p10_t[gs:ge], f"Golden grid remap mismatch on {test_mk}!"
    print("  [Self-Test] Map/Village00 & Map/Monster01 grid remap matched 2010 100.00% cell-for-cell!")

    # 3. Merge missing <Tile .../> lines from 057 TileInfo/TileInfoList into 2010 TileInfo/TileInfoList
    ti10_raw, ti10_fl, _ = assets["TileInfo/TileInfoList"]
    ti10_txt = ti10_raw[4:].decode("gb18030", "replace")
    ti57_raw = idd_codec.read_asset("Fx", idx057["TileInfo/TileInfoList"], C057)
    ti57_txt = ti57_raw[4:].decode("gb18030", "replace")
    existing_tile_names = set(re.findall(r'Name="([^"]+)"', ti10_txt))
    new_ti_lines = []
    for line in ti57_txt.splitlines():
        m = re.search(r'Name="([^"]+)"', line)
        if m and m.group(1) not in existing_tile_names:
            new_ti_lines.append(line)
            existing_tile_names.add(m.group(1))
    if new_ti_lines:
        close_tag = "</TileInfo>"
        idx_close = ti10_txt.rfind(close_tag)
        assert idx_close > 0, "Missing </TileInfo> in 2010 TileInfoList"
        merged_ti_txt = ti10_txt[:idx_close] + "\r\n".join(new_ti_lines) + "\r\n" + ti10_txt[idx_close:]
        merged_ti_bytes = merged_ti_txt.encode("gb18030", "replace")
        assets["TileInfo/TileInfoList"] = (struct.pack("<I", len(merged_ti_bytes)) + merged_ti_bytes, ti10_fl, 0)
    print(f"  [TileInfoList] merged +{len(new_ti_lines)} 057 tile definitions")

    # 4. Import all 349 missing 057 maps (remapped to merged 2010 ObjectTable!) + their Etc/*_mm minimaps
    existing_maps_lower = {k.lower() for k in assets if k.startswith("Map/")}
    new57_maps = sorted(k for k in idx057 if k.startswith("Map/") and k.lower() not in existing_maps_lower)
    ported_dims: dict[str, tuple[int, int]] = {}
    mm_added = 0
    for mk in new57_maps:
        e = idx057[mk]
        p57 = idd_codec.decrypt_idd(idd_codec.read_asset("Fx", e, C057), e["flags"])
        remapped, w, h = remap_057_map_plain(p57, ot57_names, name_to_merged)
        enc = idd_codec.encrypt_idd(remapped, e["flags"])
        assets[mk] = (enc, e["flags"], 0)
        mname = mk.split("/", 1)[1]
        ported_dims[mname] = (w, h)
        mm_key = f"Etc/{mname}_mm"
        if mm_key in idx057 and mm_key not in assets:
            me = idx057[mm_key]
            assets[mm_key] = (idd_codec.read_asset("Fx", me, C057), me["flags"], me["crc"])
            mm_added += 1
    print(f"  [Maps-057] imported & remapped {len(ported_dims)} classic maps + {mm_added} minimaps")

    # 5. Register newly ported classic PvP maps into resources/data/local-map-expansion.json & local-map-dimensions.tsv
    update_server_map_tables(ported_dims)


def update_server_map_tables(ported_dims: dict[str, tuple[int, int]]) -> None:
    """
    Keeps local-map-expansion.json untouched at 109 orig records (FxdynMapInfo asserts size==109 & latin1),
    writes classic 057 PvP maps to cn_classic_maps.tsv for ClassicMapRegistry runtime injection,
    and updates local-map-dimensions.tsv with all ported map bounds.
    """
    exp_orig = GAME_ROOT / "server" / "classes" / "data" / "local-map-expansion.json.orig"
    exp_out = PROJ_ROOT / "resources" / "data" / "local-map-expansion.json"
    classic_out = PROJ_ROOT / "resources" / "data" / "cn_classic_maps.tsv"
    fxdyn_path = GAME_ROOT / "server" / "classes" / "data" / "fxdynmapinfo.json"

    # Always keep resources/data/local-map-expansion.json identical to .orig (109 verified records)
    shutil.copy2(exp_orig, exp_out)

    base_exp = json.loads(exp_orig.read_text("utf-8"))
    fxdyn_recs = json.loads(fxdyn_path.read_text("utf-8"))["records"]
    orig_records = list(base_exp["records"])

    existing_names = {r["name"].lower() for r in fxdyn_recs} | {r["name"].lower() for r in orig_records}
    next_id = max(max(r["id"] for r in fxdyn_recs), max(r["id"] for r in orig_records)) + 1
    next_sort = max(r.get("sort_order", 0) for r in orig_records) + 1

    tsv_lines = ["# id\tname\tdisplay\ttheme_id\tgroup\tstage\tsort_order\ttail_type"]
    added_pvp = 0
    for mname in sorted(ported_dims.keys()):
        if mname.lower() in existing_names:
            continue
        if any(mname.lower().startswith(p.lower()) for p in SKIP_PVP_REGISTER_PREFIXES):
            continue
        matched = None
        for pfx, meta in PVP_MAP_THEME_RULES:
            if mname.lower().startswith(pfx.lower()):
                matched = (pfx, meta)
                break
        if matched is None:
            continue
        pfx, (theme_id, grp, stage, tail_type, cn_label) = matched
        suffix = mname[len(pfx):].lstrip("_")
        display = f"{cn_label} {suffix}" if suffix else cn_label
        tsv_lines.append(
            f"{next_id}\t{mname}\t{display}\t{theme_id}\t{grp}\t{stage}\t{next_sort}\t{tail_type}"
        )
        existing_names.add(mname.lower())
        next_id += 1
        next_sort += 1
        added_pvp += 1

    classic_out.write_text("\n".join(tsv_lines) + "\n", encoding="utf-8")
    print(f"  [MapRegistry] preserved local-map-expansion.json ({len(orig_records)} orig) + wrote {classic_out.name}: +{added_pvp} classic 057 maps")

    # Update local-map-dimensions.tsv (back up live file as .orig once if not present)
    dim_live = GAME_ROOT / "server" / "classes" / "data" / "local-map-dimensions.tsv"
    dim_orig = GAME_ROOT / "server" / "classes" / "data" / "local-map-dimensions.tsv.orig"
    if dim_live.exists() and not dim_orig.exists():
        shutil.copy2(dim_live, dim_orig)
    dim_map: dict[str, tuple[int, int]] = {}
    for line in dim_orig.read_text("utf-8").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) >= 3:
            dim_map[parts[0]] = (int(parts[1]), int(parts[2]))
    dim_added = 0
    for mname, (w, h) in sorted(ported_dims.items()):
        if mname not in dim_map:
            dim_map[mname] = (w, h)
            dim_added += 1
    dim_out = PROJ_ROOT / "resources" / "data" / "local-map-dimensions.tsv"
    dim_out.write_text(
        "\n".join(f"{k}\t{w}\t{h}" for k, (w, h) in sorted(dim_map.items())) + "\n",
        encoding="utf-8",
    )
    print(f"  [MapBounds] wrote {dim_out.name}: +{dim_added} bounds (total={len(dim_map)}, incl. BonusBig01 24x24)")


def verify_fx_output(expect_step7: bool = False) -> None:
    print("=== Verifying Repacked fx.idx + fx.idd ===")
    idx = idd_codec.parse_idx(C2010 / "fx.idx")
    assert len(idx) >= 6111, f"Entry count too low: {len(idx)}"
    # 1. Check ALL encrypted entries (flags != 0) have 100% matching CA.exe CRC32 (0x0075d440)!
    enc_checked = 0
    with (C2010 / "fx.idd").open("rb") as f_idd:
        for k, e in idx.items():
            if e["flags"] != 0:
                f_idd.seek(e["off"])
                raw = f_idd.read(e["size"])
                plain = idd_codec.decrypt_idd(raw, e["flags"])
                exp_crc = idd_codec.compute_idd_crc(e["flags"], plain)
                assert e["crc"] == exp_crc and e["crc"] != 0, (
                    f"CRC mismatch on {k}: idx=0x{e['crc']:08x}, expected=0x{exp_crc:08x}"
                )
                enc_checked += 1
    print(f"  [CRC] verified 100% exact CA.exe CRC32 on all {enc_checked} encrypted entries!")
    # 1b. Check BomberAttr decrypt & slots
    e_ba = idx["Attr/BomberAttr"]
    ba_plain = idd_codec.decrypt_idd(idd_codec.read_asset("fx", e_ba, C2010), e_ba["flags"])
    assert len(ba_plain) == 32 * 57
    for slot, expected_code in [(0, "Character/C00"), (20, "Character/N01"), (21, "Character/C14"),
                                (22, "Character/C15"), (23, "Character/C17"), (24, "Character/C16"),
                                (30, "Character/C23"), (31, "Character/C24")]:
        rec = ba_plain[slot * 57 : (slot + 1) * 57]
        slen = struct.unpack_from("<I", rec, 0)[0]
        got = rec[4 : 4 + slen].decode("ascii")
        assert got == expected_code, f"Slot {slot}: expected {expected_code}, got {got}"
    # 2. Check all 22 Item/Bomber%d, SelChara21..24/30..31, BlinkSmall_A decode cleanly AND pass strict CA.exe 0xC0 row check!
    for bid in UNLOCKABLE_BOMBERS:
        raw = idd_codec.read_asset("fx", idx[f"Item/Bomber{bid}"], C2010)
        nf_b, ver_b, npg_b, _ = struct.unpack_from("<4I", raw, 0)
        bh, bw = struct.unpack_from("<2I", raw, 16)
        ppos = 16 + 8 * npg_b + 48 * nf_b
        pgsz = struct.unpack_from("<I", raw, ppos)[0]
        idd_codec.verify_page_c0_strict(raw[ppos + 4 : ppos + 4 + pgsz], bw, bh)
        im, _ = idd_codec.frame_from_sprite(raw, 0)
        assert im.size == (40, 34), f"Item/Bomber{bid} bad size {im.size}"
    for slot in (21, 22, 23, 24, 30, 31):
        raw = idd_codec.read_asset("fx", idx[f"Etc/SelChara{slot:02d}"], C2010)
        nf_s, ver_s, npg_s, _ = struct.unpack_from("<4I", raw, 0)
        dims_s = [struct.unpack_from("<2I", raw, 16 + 8 * j) for j in range(npg_s)]
        ppos = 16 + 8 * npg_s + 48 * nf_s
        for sh, sw in dims_s:
            pgsz = struct.unpack_from("<I", raw, ppos)[0]; ppos += 4
            idd_codec.verify_page_c0_strict(raw[ppos : ppos + pgsz], sw, sh)
            ppos += pgsz
        im0, _ = idd_codec.frame_from_sprite(raw, 0)
        im3, _ = idd_codec.frame_from_sprite(raw, 3)
        assert im0.size == (92, 61) and im3.size == (98, 65), f"SelChara{slot} bad size {im0.size}/{im3.size}"
    for code in ("C14", "C15", "C16", "C17", "C23", "C24"):
        for layer in ("Static", "Adjust"):
            raw = idd_codec.read_asset("fx", idx[f"Character/{code}-BlinkSmall_ALayer{layer}"], C2010)
            im, _ = idd_codec.frame_from_sprite(raw, 0)
            assert im.width > 0 and im.height > 0
    # 3. Check Quests, Level/Rotate000, CoupleRing, ClientString XML
    for qk in ("Quest/cWelcomeToBnB", "Quest/cPCRoomGift", "Quest/cNovice"):
        assert qk in idx, f"Missing {qk}"
        qtxt = idd_codec.read_asset("fx", idx[qk], C2010).decode("gbk", "replace")
        assert "OnShowQuest" in qtxt, f"Invalid Lua {qk}"
    r_rot = idd_codec.read_asset("fx", idx["Level/Rotate000"], C2010)
    assert struct.unpack_from("<I", r_rot, 0)[0] == 480
    r_ring = idd_codec.read_asset("fx", idx["Couple/CC_CoupleRing"], C2010)
    assert struct.unpack_from("<I", r_ring, 0)[0] == 29
    r_cs = idd_codec.read_asset("fx", idx["ClientData/ClientString"], C2010)
    assert struct.unpack_from("<I", r_cs, 0)[0] == len(r_cs) - 4
    ET.fromstring(r_cs[4:].decode("gb18030"))
    # 4. Step 7 Map + ObjectTable + TileInfoList + Tile21 verification
    if expect_step7:
        e_ot = idx["ObjectTable/ObjectTable"]
        ot_plain = idd_codec.decrypt_idd(idd_codec.read_asset("fx", e_ot, C2010), e_ot["flags"])
        ot_recs = unpack_object_table(ot_plain)
        ot_count = len(ot_recs)
        assert ot_count == 2298, f"Expected exactly 2,298 ObjectTable entries, got {ot_count}"
        # 0..2280 must be byte-identical to the independently replayed 057-Tile-merged baseline
        base_ot = expected_merged_ot_baseline()
        assert len(base_ot) == 2281, f"Baseline replay produced {len(base_ot)} entries, expected 2,281"
        assert ot_recs[:2281] == base_ot, "ObjectTable 0..2280 differs from the 057-Tile-merged baseline!"
        # 2,281..2,297 must be the exact cropped 314 templates, with every sprite/frame resolvable
        ot_lookup = {nb.decode("cp949", "replace"): payload for nb, payload in ot_recs}
        t314f = idd_codec.parse_idx(C314 / "Fx.idx")
        e314t = t314f["ObjectTable/ObjectTable"]
        p314t = idd_codec.decrypt_idd(idd_codec.read_asset("Fx", e314t, C314), e314t["flags"])
        by314 = {nb.decode("cp949", "replace"): payload for nb, payload in unpack_object_table(p314t)}
        lower_idx = {k.lower(): k for k in idx}
        tpl_anim_total = 0
        tpl_frame_total = 0
        for tname, max_anims in PORT_CHAR_TEMPLATES:
            assert tname in ot_lookup, f"Missing appended template {tname}"
            assert ot_lookup[tname] == crop_anim_template(by314[tname], max_anims), f"Template payload mismatch {tname}"
            for _lbl, sprite, frames in unpack_anim_template(ot_lookup[tname]):
                sname = sprite.decode("cp949", "replace")
                # Layered character sprites resolve as <name>LayerStatic/LayerAdjust;
                # single-layer ones (e.g. StaticChar/Hedgehog-*) are stored under the bare name.
                hit = (
                    lower_idx.get(f"{sname}LayerStatic".lower())
                    or lower_idx.get(f"{sname}LayerAdjust".lower())
                    or lower_idx.get(sname.lower())
                )
                assert hit is not None, f"Template {tname} references missing sprite {sname}"
                nf_sp = struct.unpack_from("<I", idd_codec.read_asset("fx", idx[hit], C2010), 0)[0]
                for fi, _dur in frames:
                    assert 0 <= fi < nf_sp, f"{tname} frame {fi} out of range for {sname} (nf={nf_sp})"
                tpl_anim_total += 1
                tpl_frame_total += len(frames)
        assert tpl_anim_total == 475, f"Port templates carry {tpl_anim_total} anims, expected 475"
        assert tpl_frame_total == 2968, f"Port templates carry {tpl_frame_total} frames, expected 2,968"
        print(
            f"  [CharTemplates] 17 templates verified: {tpl_anim_total} anims / {tpl_frame_total} frames, "
            f"0 missing sprites, 0 out-of-range frames, 0..2280 unchanged"
        )
        # 10 BlinkSmall_A sprites must use x0==0 / y0==0 and C14 static layer frames must differ
        bs_checked = 0
        for code in CHARS_NEED_BLINKSMALL:
            for layer in ("Static", "Adjust"):
                k_bs = f"Character/{code}-BlinkSmall_ALayer{layer}"
                raw_bs = idd_codec.read_asset("fx", idx[k_bs], C2010)
                nf_bs, ver_bs, npg_bs, _fl_bs = struct.unpack_from("<4I", raw_bs, 0)
                assert ver_bs == 2, f"{k_bs} unexpected ver={ver_bs}"
                for fi in range(nf_bs):
                    mt = struct.unpack_from("<12i", raw_bs, 16 + 8 * npg_bs + 48 * fi)
                    assert mt[4] == 0 and mt[5] == 0, f"{k_bs} frame {fi} has x0/y0=({mt[4]},{mt[5]})"
                bs_checked += 1
        assert bs_checked == 10, f"Checked {bs_checked} BlinkSmall_A sprites, expected 10"
        raw_c14bs = idd_codec.read_asset("fx", idx["Character/C14-BlinkSmall_ALayerStatic"], C2010)
        c14_pix = [idd_codec.frame_from_sprite(raw_c14bs, fi)[0].tobytes() for fi in range(3)]
        assert len(set(c14_pix)) > 1, "C14 BlinkSmall static frames 0..2 are pixel-identical"
        print("  [BlinkSmall] 10 sprites verified x0==0/y0==0; C14 static 3 frames differ")
        ti_raw = idd_codec.read_asset("fx", idx["TileInfo/TileInfoList"], C2010)
        assert struct.unpack_from("<I", ti_raw, 0)[0] == len(ti_raw) - 4
        assert b"Tile21_Box/Z_Block01" in ti_raw
        map_keys = [k for k in idx if k.startswith("Map/")]
        assert len(map_keys) == 623, f"Expected 623 maps (274+349), got {len(map_keys)}"
        # Verify sample ported maps decrypt cleanly and all grid oids are valid in merged ObjectTable!
        for mk in ("Map/Village05", "Map/BonusBig01", "Map/Zombie01", "Map/Kart01", "Map/Mine01", "Map/Monster37"):
            em = idx[mk]
            mp = idd_codec.decrypt_idd(idd_codec.read_asset("fx", em, C2010), em["flags"])
            ver, _, _, w, h, ns, _ = struct.unpack_from("<7I", mp, 0)
            assert ver == 1000
            gs = 76 + ns * 8 + 4
            for off in range(gs, gs + w * h * 8, 4):
                oid = struct.unpack_from("<i", mp, off)[0]
                assert oid < ot_count, f"{mk} oid {oid} >= {ot_count}"
            mname = mk.split("/", 1)[1]
            assert f"Etc/{mname}_mm" in idx, f"Missing minimap for {mk}"
        im_t21, _ = idd_codec.frame_from_sprite(idd_codec.read_asset("fx", idx["Tile21/Z_Block01"], C2010), 0)
        assert im_t21.width > 0 and im_t21.height > 0
        print(f"Step 7 maps verified: {len(map_keys)} maps, ObjectTable={ot_count}, Tile21 OK!")
    print("ALL fx.idx/idd verifications PASSED 100%!")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--step5", action="store_true", help="Pack Step 5 CN UI/Audio/Quests/Characters")
    ap.add_argument("--step7", action="store_true", help="Pack Step 7 Classic 057 Maps + Tile21 + ObjectTable")
    ap.add_argument("--all", action="store_true", help="Pack both Step 5 and Step 7 cleanly from .orig")
    ap.add_argument(
        "--unsafe-partial",
        action="store_true",
        help="Allow running only one of --step5 / --step7 (the other half is dropped from the repacked fx!)",
    )
    ap.add_argument("--verify-only", action="store_true")
    args = ap.parse_args()
    if args.verify_only:
        verify_fx_output(expect_step7=args.step7 or args.all or not (args.step5 or args.step7))
        return 0
    partial_only = (args.step5 or args.step7) and not args.all
    if partial_only and not args.unsafe_partial:
        print(
            "[Safe-Default] 单独运行 --step5 / --step7 会把另一半资源从重打包的 fx 中洗掉，"
            "已自动改为全量 Step 5 + Step 7。\n"
            "              如确实只想跑其中一半，请显式追加 --unsafe-partial。"
        )
        do5 = do7 = True
    else:
        do5 = args.step5 or args.all or not (args.step5 or args.step7)
        do7 = args.step7 or args.all or not (args.step5 or args.step7)
    magic, f1, assets = load_orig_pack("fx")
    print(f"Loaded fx.idx.orig ({len(assets)} entries, magic=0x{magic:08x}, f1={f1})")
    print(f"Plan: Step 5={'ON' if do5 else 'OFF'}, Step 7={'ON' if do7 else 'OFF'}")
    if do5:
        apply_step5(assets)
    if do7:
        apply_step7_maps(assets)
    write_pack_atomic("fx", magic, f1, assets)
    verify_fx_output(expect_step7=do7)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
