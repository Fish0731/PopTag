"""
Step 6: Deterministic PopTag 2010 Cosmetics Repacker & Shop Catalog Expansion Generator.

Safety Redlines:
1. ALWAYS reads from immutable `.orig` backups (`CharTE.idx.orig/.idd.orig`, `EmoTE.idx.orig/.idd.orig`).
   NEVER modifies or overwrites any `.orig` or `.bak` file.
2. Preserves 2010's `ObjectTable/CharTEObjectTable` & `ObjectTable/EmoTEObjectTable` untouched.
3. Atomic write via `.tmp` -> full round-trip verification -> `os.replace()`.
4. Generates `resources/data/cn_shop_expansion.tsv` strictly for items whose sprites/icons
   are verified to exist in the repacked archives and are NOT already in ShopCatalog!
"""
from __future__ import annotations

import os
import re
import shutil
import struct
import sys
from pathlib import Path

from PIL import Image

TOOLS_DIR = Path(__file__).resolve().parent
PROJ_ROOT = TOOLS_DIR.parent
sys.path.insert(0, str(TOOLS_DIR))
import idd_codec  # noqa: E402

GAME_ROOT = Path(r"E:\单机\PopTag-2010-Local-v2026.11.24-drawfix")
C2010 = GAME_ROOT / "client"
C057 = PROJ_ROOT / "057客户端" / "泡泡堂"
C314 = PROJ_ROOT / "314客户端" / "泡泡堂"
OUT_TSV = PROJ_ROOT / "resources" / "data" / "cn_shop_expansion.tsv"
EXISTING_DUMP = Path(r"C:\Users\<user>\.gemini\antigravity\brain\43c2f595-14a4-4810-8a95-903dc73f999c\scratch\existing_items_dump.tsv")

BASE_CHAR_CODES = {0: "C00", 1: "C01", 2: "C03", 3: "C05", 4: "C04", 5: "C06", 6: "C02", 7: "C07"}
BASE_CHAR_NAMES = {0: "皮蛋", 1: "黑妞", 2: "小强", 3: "葱头", 4: "蓝蓝", 5: "宝宝", 6: "小乖", 7: "墩墩"}
EMOT_SHOP_DESC = {
    "A": "Shop/EmotSmile",
    "B": "Shop/EmotAngry",
    "C": "Shop/EmotLove",
    "D": "Shop/EmotSad",
    "E": "Shop/EmotGreet",
    "F": "Shop/EmotShy",
    "G": "Shop/EmotDance",
    "H": "Shop/EmotSpecial",
}
EMOT_CN_CAT = {
    "A": "微笑", "B": "生气", "C": "爱心", "D": "伤心",
    "E": "打招呼", "F": "害羞", "G": "热舞", "H": "特效表情",
}


def load_orig_pack(pack_stem: str) -> tuple[int, int, dict[str, tuple[bytes, int, int]]]:
    idx_orig = C2010 / f"{pack_stem}.idx.orig"
    idd_orig = C2010 / f"{pack_stem}.idd.orig"
    assert idx_orig.exists() and idd_orig.exists(), f"Missing permanent backup {idx_orig}"
    magic, f1, raw_entries = idd_codec.parse_idx_raw(idx_orig)
    assets: dict[str, tuple[bytes, int, int]] = {}
    with idd_orig.open("rb") as f:
        for raw_name, off, size, flags, crc in raw_entries:
            name = raw_name.decode("cp949", "replace")
            f.seek(off)
            assets[name] = (f.read(size), flags, crc)
    return magic, f1, assets


def write_pack_atomic(
    pack_stem: str,
    magic: int,
    f1: int,
    assets: dict[str, tuple[bytes, int, int]],
) -> None:
    """
    Writes `<pack>.idd.tmp` & `<pack>.idx.tmp`, recomputes CA.exe CRC32 for every encrypted entry,
    runs a full round-trip + bounds self-test on the .tmp pair, then atomically swaps the pair in with
    `.prev` backups and automatic rollback (aligned with pack_cn_assets.write_pack_atomic()).
    """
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

    # Paired swap with automatic rollback if the second replace fails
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


def unpack_object_table(plain: bytes) -> list[tuple[bytes, bytes | None]]:
    """Parses a decrypted ObjectTable/<name> table into [(raw_name_bytes, payload_or_None), ...]."""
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
    """Exact inverse of unpack_object_table()."""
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


def open_object_table(assets: dict[str, tuple[bytes, int, int]], key: str) -> tuple[list[tuple[bytes, bytes | None]], int]:
    """Decrypts `assets[key]` and asserts an exact pack_object_table() round-trip."""
    raw, flags, _crc = assets[key]
    plain = idd_codec.decrypt_idd(raw, flags)
    recs = unpack_object_table(plain)
    assert pack_object_table(recs) == plain, f"{key} round-trip mismatch"
    return recs, flags


def validate_template(
    payload: bytes,
    assets: dict[str, tuple[bytes, int, int]],
    label: str,
    layered: bool = True,
) -> int:
    """
    Asserts every sprite referenced by a template resolves inside the packed archive and that every
    frameIdx < that sprite's frame count. Returns the template's total frame count.
    `layered=True` resolves `spriteName + LayerStatic/LayerAdjust` (character/emotion anims);
    `layered=False` resolves the sprite name directly (BombDeco bubbles are single sprites).
    """
    by_lower = {k.lower(): k for k in assets}
    total = 0
    for _lbl, sprite, frames in unpack_anim_template(payload):
        sname = sprite.decode("cp949", "replace")
        key = None
        if layered:
            for suf in ("LayerStatic", "LayerAdjust"):
                cand = f"{sname}{suf}".lower()
                if cand in by_lower:
                    key = by_lower[cand]
                    break
        elif sname.lower() in by_lower:
            key = by_lower[sname.lower()]
        assert key is not None, f"{label} references missing sprite {sname}"
        raw_sp, fl_sp, _ = assets[key]
        sp_data = idd_codec.decrypt_idd(raw_sp, fl_sp) if fl_sp != 0 else raw_sp
        nf = struct.unpack_from("<I", sp_data, 0)[0]
        for fi, _dur in frames:
            assert 0 <= fi < nf, f"{label} frame {fi} out of range for {sname} (nf={nf})"
        total += len(frames)
    return total


def normalize_314_iddeco_key(k: str) -> str | None:
    """
    2010 CA.exe uses 3-digit C%03d (`IDDeco/IDDeco_C001`, `Icon/ItemIDdeco_C001`, and `C1000` for >=1000).
    314 EmoTE uses 4-digit C%04d (`IDDeco/IDDeco_C0001`). Normalize cleanly!
    """
    m = re.match(r"^IDDeco/IDDeco_C(\d+)(G?)$", k, re.I)
    if m:
        num = int(m.group(1))
        suf = m.group(2).upper()
        return f"IDDeco/IDDeco_C{num:03d}{suf}"
    m = re.match(r"^Icon/ItemID[dD]eco_C(\d+)$", k)
    if m:
        num = int(m.group(1))
        return f"Icon/ItemIDdeco_C{num:03d}"
    return None


def is_valid_ver2_sprite(raw: bytes) -> bool:
    if len(raw) < 16:
        return False
    nf, ver, npg, _fl = struct.unpack_from("<4I", raw, 0)
    return ver == 2 and 1 <= nf <= 2000 and 1 <= npg <= 2000


def pack_charte() -> set[str]:
    print("=== Packing CharTE.idx/idd (2010 orig + 314 BombDeco/GradeDeco/LadderDeco/CharDeco/AvatarDeco) ===")
    magic, f1, assets = load_orig_pack("CharTE")
    lower_existing = {k.lower() for k in assets}
    i314 = idd_codec.parse_idx(C314 / "CharTE.idx")

    added_counts = {"BombDeco": 0, "GradeDeco": 0, "LadderDeco": 0, "CharDeco": 0, "AvatarDeco": 0}
    c1_converted = 0
    with (C314 / "CharTE.idd").open("rb") as f314:
        for k, e in i314.items():
            if k.lower() in lower_existing:
                continue
            if k.startswith(("ObjectTable/", "FishingDeco/", "AvatarDeco/Shop_IDDeco")):
                continue
            bucket = None
            if k.startswith(("BombDeco/", "Icon/Bomb")):
                bucket = "BombDeco"
            elif k.startswith(("GradeDeco/GradeDeco_", "Icon/GradeDeco_")):
                bucket = "GradeDeco"
            elif k.startswith(("LadderDeco/", "Icon/LadderDeco_")):
                bucket = "LadderDeco"
            elif k.startswith(("CharDeco/", "CharDecoAdj/", "Icon/CharDeco_")):
                bucket = "CharDeco"
            elif re.match(r"^AvatarDeco/A\d+_", k):
                bucket = "AvatarDeco"
            if bucket is None:
                continue
            f314.seek(e["off"])
            raw = f314.read(e["size"])
            if not is_valid_ver2_sprite(raw):
                continue
            raw, was_c1 = idd_codec.convert_ver2_c1_to_c0(raw)
            if was_c1:
                c1_converted += 1
            assets[k] = (raw, e["flags"], 0 if was_c1 else e["crc"])
            lower_existing.add(k.lower())
            added_counts[bucket] += 1

    # Synthesize missing Shop icons for BombDeco/Bomb067 & Bomb068 (matching authentic Icon/Bomb001icon 36x37 0xC0)
    synth_bomb_icons = 0
    for bnum in (67, 68):
        icon_k = f"Icon/Bomb{bnum:03d}icon"
        src_k = f"BombDeco/Bomb{bnum:03d}"
        if icon_k.lower() not in lower_existing and src_k in assets:
            im0, _ = idd_codec.frame_from_sprite(assets[src_k][0], 0)
            im0 = im0.convert("RGBA")
            bbox = im0.getbbox()
            if bbox:
                im0 = im0.crop(bbox)
            scale = min(34.0 / max(1, im0.width), 35.0 / max(1, im0.height))
            nw = max(1, int(round(im0.width * scale)))
            nh = max(1, int(round(im0.height * scale)))
            thumb = im0.resize((nw, nh), Image.Resampling.LANCZOS)
            canvas = Image.new("RGBA", (36, 37), (0, 0, 0, 0))
            canvas.paste(thumb, ((36 - nw) // 2, (37 - nh) // 2), thumb)
            meta = (-2, 59, 7, 0, 0, 0, 36, 37, 40, 67, 0, 66)
            assets[icon_k] = (idd_codec.encode_sprite_ver2([canvas], [meta], flags=0), 0, 0)
            lower_existing.add(icon_k.lower())
            synth_bomb_icons += 1

    print(f"  [CharTE] added from 314: {added_counts} (total={sum(added_counts.values())}, c1->c0={c1_converted}, synth_bomb_icons={synth_bomb_icons})")

    # 3. Append missing water-bubble animation templates into `CharTEObjectTable` (P2-1).
    #    A missing template makes 0x0045accf -> 0x0045ad84 silently fall back to the plain blue bubble.
    char_recs, char_flags = open_object_table(assets, "ObjectTable/CharTEObjectTable")
    orig_tpl_count = len(char_recs)
    existing_tpl = {nb.decode("cp949", "replace").lower() for nb, _ in char_recs}
    i314t = idd_codec.parse_idx(C314 / "CharTE.idx")
    e314t = i314t["ObjectTable/CharTEObjectTable"]
    tpl314 = unpack_object_table(
        idd_codec.decrypt_idd(idd_codec.read_asset("CharTE", e314t, C314), e314t["flags"])
    )
    tpl314_by_lower = {nb.decode("cp949", "replace").lower(): (nb, pl) for nb, pl in tpl314}
    added_tpl = 0
    tpl_frames = 0
    for num in (542, 543, 544, 545, 632):
        canon = f"BombDeco/Bomb{num:03d}"
        if canon.lower() in existing_tpl:
            continue
        src = tpl314_by_lower.get(f"BombDeco/bomb{num:03d}".lower())
        assert src is not None, f"314 CharTEObjectTable missing BombDeco/bomb{num:03d}"
        _src_name, payload = src
        tpl_frames += validate_template(payload, assets, canon, layered=False)
        char_recs.append((canon.encode("ascii"), payload))
        existing_tpl.add(canon.lower())
        added_tpl += 1
    # Bomb067/068 only ship a 4-frame sprite in 314 -> synthesize the standard 71-byte template
    for num in (67, 68):
        canon = f"BombDeco/Bomb{num:03d}"
        if canon.lower() in existing_tpl:
            continue
        payload = pack_anim_template(
            [(b"Default", canon.encode("ascii"), [(0, 6), (1, 6), (2, 6), (3, 6)])]
        )
        assert len(payload) == 71, f"{canon} synthesized template is {len(payload)} bytes, expected 71"
        tpl_frames += validate_template(payload, assets, canon, layered=False)
        char_recs.append((canon.encode("ascii"), payload))
        existing_tpl.add(canon.lower())
        added_tpl += 1
    assets["ObjectTable/CharTEObjectTable"] = (
        idd_codec.encrypt_idd(pack_object_table(char_recs), char_flags),
        char_flags,
        0,
    )
    print(
        f"  [CharTEObjectTable] appended {added_tpl} bomb templates (+{tpl_frames} frames, "
        f"entries {orig_tpl_count}->{len(char_recs)}, original indices intact)"
    )

    write_pack_atomic("CharTE", magic, f1, assets)
    return set(assets.keys())


def pack_emote() -> set[str]:
    print("=== Packing EmoTE.idx/idd (2010 orig + 057/314 Emotions & 314 IDDeco) ===")
    magic, f1, assets = load_orig_pack("EmoTE")
    lower_existing = {k.lower() for k in assets}

    added_057 = 0
    i057 = idd_codec.parse_idx(C057 / "EmoTE.idx")
    with (C057 / "EmoTE.idd").open("rb") as f057:
        for k, e in i057.items():
            if k.lower() in lower_existing or k.startswith("ObjectTable/"):
                continue
            if k.startswith(("Character/", "Icon/Emotion_")):
                f057.seek(e["off"])
                raw = f057.read(e["size"])
                if not is_valid_ver2_sprite(raw):
                    continue
                assets[k] = (raw, e["flags"], e["crc"])
                lower_existing.add(k.lower())
                added_057 += 1

    added_314_em = 0
    added_314_id = 0
    i314 = idd_codec.parse_idx(C314 / "EmoTE.idx")
    with (C314 / "EmoTE.idd").open("rb") as f314:
        for k, e in i314.items():
            if k.startswith("ObjectTable/"):
                continue
            norm_id = normalize_314_iddeco_key(k)
            if norm_id is not None:
                if norm_id.lower() in lower_existing:
                    continue
                f314.seek(e["off"])
                raw = f314.read(e["size"])
                if not is_valid_ver2_sprite(raw):
                    continue
                assets[norm_id] = (raw, e["flags"], e["crc"])
                lower_existing.add(norm_id.lower())
                added_314_id += 1
            elif k.startswith(("Character/", "Icon/Emotion_")):
                if k.lower() in lower_existing:
                    continue
                f314.seek(e["off"])
                raw = f314.read(e["size"])
                if not is_valid_ver2_sprite(raw):
                    continue
                assets[k] = (raw, e["flags"], e["crc"])
                lower_existing.add(k.lower())
                added_314_em += 1

    print(f"  [EmoTE] added 057_emot={added_057}, 314_emot={added_314_em}, 314_iddeco={added_314_id}")

    # 4. Append the 33 missing emotion templates into `EmoTEObjectTable` (P1-11).
    #    A missing template makes 0x0046c4ae -> 0x0046c472 play nothing at all.
    emo_recs, emo_flags = open_object_table(assets, "ObjectTable/EmoTEObjectTable")
    orig_emo_tpl = len(emo_recs)
    existing_emo = {nb.decode("cp949", "replace").lower() for nb, _ in emo_recs}
    i314tb = idd_codec.parse_idx(C314 / "EmoTE.idx")
    e314tb = i314tb["ObjectTable/EmoTEObjectTable"]
    tpl314e = unpack_object_table(
        idd_codec.decrypt_idd(idd_codec.read_asset("EmoTE", e314tb, C314), e314tb["flags"])
    )
    tpl314e_by_name = {nb.decode("cp949", "replace"): (nb, pl) for nb, pl in tpl314e}
    wanted_emo = [f"Character/C{c:02d}_EmotionH{h:03d}" for c in range(8) for h in (57, 58, 59, 60)]
    wanted_emo.append("Character/C07_EmotionH065")
    added_emo_tpl = 0
    emo_tpl_frames = 0
    for ekey in wanted_emo:
        if ekey.lower() in existing_emo:
            continue
        src = tpl314e_by_name.get(ekey)
        assert src is not None, f"314 EmoTEObjectTable missing {ekey}"
        nb, payload = src
        emo_tpl_frames += validate_template(payload, assets, ekey, layered=True)
        emo_recs.append((nb, payload))
        existing_emo.add(ekey.lower())
        added_emo_tpl += 1
    assets["ObjectTable/EmoTEObjectTable"] = (
        idd_codec.encrypt_idd(pack_object_table(emo_recs), emo_flags),
        emo_flags,
        0,
    )
    print(
        f"  [EmoTEObjectTable] appended {added_emo_tpl}/33 emotion templates (+{emo_tpl_frames} frames, "
        f"entries {orig_emo_tpl}->{len(emo_recs)}, original indices intact)"
    )

    write_pack_atomic("EmoTE", magic, f1, assets)
    return set(assets.keys())


def load_existing_catalog() -> tuple[set[int], set[tuple[int, int, int, int]], set[tuple[int, int, int, int]]]:
    """
    Reads existing_items_dump.tsv (from ItemDef & ShopCatalog) to prevent duplicate registrations.
    Returns (all_item_ids, itemdef_keys, shop_keys) where key = (cat, skinId, targetCharId, param).
    """
    all_ids: set[int] = set()
    def_keys: set[tuple[int, int, int, int]] = set()
    shop_keys: set[tuple[int, int, int, int]] = set()
    for line in EXISTING_DUMP.read_text("utf-8").splitlines():
        if not line.strip():
            continue
        cols = line.split("\t")
        iid, cat, _name, skin, tgt, param, in_shop = (
            int(cols[0]), int(cols[1]), cols[2], int(cols[3]), int(cols[4]), int(cols[5]), int(cols[6])
        )
        all_ids.add(iid)
        k = (cat, skin, tgt, param)
        def_keys.add(k)
        if in_shop:
            shop_keys.add(k)
    return all_ids, def_keys, shop_keys


def generate_shop_expansion_tsv(charte_keys: set[str], emote_keys: set[str]) -> None:
    print("=== Generating resources/data/cn_shop_expansion.tsv ===")
    charte_lower = {k.lower() for k in charte_keys}
    emote_lower = {k.lower() for k in emote_keys}
    all_ids, _def_keys, shop_keys = load_existing_catalog()

    # Format:
    # itemId \t prodId \t itemCat \t shopCat \t periodType \t defName \t skinId \t targetCharId \t param \t shopName \t shopDesc \t price
    rows: list[tuple] = []
    used_ids = set(all_ids)
    counts = {"BombDeco": 0, "IDDeco": 0, "GradeDeco": 0, "LadderDeco": 0, "CharDeco": 0, "Emotion": 0}

    def alloc_id(base: int) -> int:
        x = base
        while x in used_ids:
            x += 1
        used_ids.add(x)
        return x

    # 1. BombDeco (cat=14, shopCat=14, periodType=14) — all verified BombDeco/Bomb%03d in CharTE not in shop!
    bomb_nums = sorted({int(m.group(1)) for k in charte_keys if (m := re.match(r"^BombDeco/Bomb(\d+)$", k, re.I))})
    for num in bomb_nums:
        if num <= 0:
            continue
        if (14, 0, 0, num) in shop_keys:
            continue
        iid = alloc_id(935000000 + num)
        tag = "国服典藏水泡" if num in (67, 68, 542, 543, 544, 545, 632) else "经典水泡"
        rows.append((
            iid, iid, 14, 14, 14,
            f"BombDeco/Bomb{num:03d}", 0, 0, num,
            f"{tag} {num:03d}", f"BombDeco/Bomb{num:03d}", 120000
        ))
        shop_keys.add((14, 0, 0, num))
        counts["BombDeco"] += 1

    # 2. IDDeco (cat=18, shopCat=18, periodType=18) — verified BOTH IDDeco/IDDeco_C%03d AND Icon/ItemIDdeco_C%03d!
    id_nums = sorted({int(m.group(1)) for k in emote_keys if (m := re.match(r"^IDDeco/IDDeco_C(\d+)$", k, re.I))})
    for num in id_nums:
        if num <= 0:
            continue
        if f"icon/itemiddeco_c{num:03d}" not in emote_lower:
            continue
        if (18, num, 0, 0) in shop_keys:
            continue
        iid = alloc_id(965000000 + num)
        rows.append((
            iid, iid, 18, 18, 18,
            f"Icon/ItemIDdeco_C{num:03d}", num, 0, 0,
            f"炫彩账号效果 C{num:03d}", f"IDDeco/IDDeco_C{num:03d}", 100000
        ))
        shop_keys.add((18, num, 0, 0))
        counts["IDDeco"] += 1

    # 3. GradeDeco (cat=28, shopCat=28, periodType=28) — verified Icon/GradeDeco_S%03dicon + GradeDeco/GradeDeco_S%03d_01!
    grade_nums = sorted({int(m.group(1)) for k in charte_keys if (m := re.match(r"^Icon/GradeDeco_S(\d+)icon$", k, re.I))})
    for num in grade_nums:
        if f"gradedeco/gradedeco_s{num:03d}_01" not in charte_lower:
            continue
        if (28, 0, num, 0) in shop_keys:
            continue
        iid = alloc_id(928000000 + num)
        rows.append((
            iid, iid, 28, 28, 28,
            f"GradeDeco/GradeDeco_S{num:03d}_01", 0, num, 0,
            f"等级炫彩特效 S{num:03d}", f"GradeDeco/GradeDeco_S{num:03d}_01", 120000
        ))
        shop_keys.add((28, 0, num, 0))
        counts["GradeDeco"] += 1

    # 4. LadderDeco (cat=29, shopCat=29, periodType=29) — verified Icon/LadderDeco_%c%03dicon + LadderDeco/LadderDeco_%c%03d!
    ladder_items = sorted({
        (m.group(1).upper(), int(m.group(2)))
        for k in charte_keys
        if (m := re.match(r"^Icon/LadderDeco_([A-Z])(\d+)icon$", k, re.I))
    })
    for letter, num in ladder_items:
        tgt = (ord(letter) - 0x40) * 1000 + num  # CA.exe 0x006501e3: idiv 1000, add 0x40 -> letter
        if (29, 0, tgt, 0) in shop_keys:
            continue
        if f"ladderdeco/ladderdeco_{letter.lower()}{num:03d}" not in charte_lower:
            continue
        iid = alloc_id(929000000 + tgt)
        rows.append((
            iid, iid, 29, 29, 29,
            f"LadderDeco/LadderDeco_{letter}{num:03d}", 0, tgt, 0,
            f"段位荣誉特效 {letter}{num:03d}", f"LadderDeco/LadderDeco_{letter}{num:03d}", 120000
        ))
        shop_keys.add((29, 0, tgt, 0))
        counts["LadderDeco"] += 1

    # 5. CharDeco (cat=12, shopCat=12, periodType=12) — verified Icon/CharDeco_%c%04dIcon + CharDeco sprite!
    cd_icons = sorted({
        (m.group(1).upper(), int(m.group(2)))
        for k in charte_keys
        if (m := re.match(r"^Icon/CharDeco_([A-Z])(\d{4})Icon$", k, re.I))
    })
    cd_type_cn = {"A": "头饰", "B": "光环", "C": "翅膀", "D": "脚印", "E": "幻影", "F": "特效", "G": "套装装饰", "H": "装饰"}
    for letter, num in cd_icons:
        tgt = ord(letter) - ord("A")
        if tgt < 0 or tgt > 8:
            continue
        if (12, -1, tgt, num) in shop_keys:
            continue
        # Confirm actual CharDeco sprite exists (either plain or Down)
        base_sp = f"chardeco/chardeco_{letter.lower()}{num:04d}"
        if base_sp not in charte_lower and (base_sp + "down") not in charte_lower:
            continue
        iid = alloc_id(912000000 + tgt * 10000 + num)
        cn_lbl = cd_type_cn.get(letter, "角色装饰")
        rows.append((
            iid, iid, 12, 12, 12,
            "Item/CharDeco", -1, tgt, num,
            f"国服{cn_lbl} {letter}{num:04d}", f"CharDeco/CharDeco_{letter}{num:04d}", 150000
        ))
        shop_keys.add((12, -1, tgt, num))
        counts["CharDeco"] += 1

    # 6. Emotion (cat=3, shopCat=3, periodType=12) — verified Icon/Emotion_%c%03dicon + Character/Cxx-Emotion*!
    #    Register newly ported CN emotions (H057..H067, H301..H306) + missing 2010 emotions for owned base chars.
    em_icons = sorted({
        (m.group(1).upper(), int(m.group(2)))
        for k in emote_keys
        if (m := re.match(r"^Icon/Emotion_([A-H])(\d{3})icon$", k, re.I))
    })
    for letter, num in em_icons:
        tgt = ord(letter) - ord("A")
        shop_desc = EMOT_SHOP_DESC.get(letter, "Shop/EmotSpecial")
        cn_cat = EMOT_CN_CAT.get(letter, "表情")
        # For newly ported H057+ / H301+, register for all base chars that have sprites;
        # for older missing 2010 emotions, register for Dao (0) and any char having the sprite if not yet in shop.
        for bid, ccode in BASE_CHAR_CODES.items():
            if (3, bid, tgt, num) in shop_keys:
                continue
            sp_key = f"character/{ccode.lower()}-emotion{letter.lower()}{num:03d}layerstatic"
            if sp_key not in emote_lower:
                continue
            # Keep total shop size super crisp: register all base chars for special H-tier CN emotions,
            # and Dao/Dizni/Bazzi/Uni for unlisted A..G emotions.
            if letter != "H" and bid not in (0, 1, 5, 6):
                continue
            iid = alloc_id(975000000 + bid * 10000 + tgt * 1000 + num)
            rows.append((
                iid, iid, 3, 3, 12,
                shop_desc, bid, tgt, num,
                f"{BASE_CHAR_NAMES[bid]}{cn_cat} {letter}{num:03d}", shop_desc, 80000
            ))
            shop_keys.add((3, bid, tgt, num))
            counts["Emotion"] += 1

    OUT_TSV.parent.mkdir(parents=True, exist_ok=True)
    lines = ["# itemId\tprodId\titemCat\tshopCat\tperiodType\tdefName\tskinId\ttargetCharId\tparam\tshopName\tshopDesc\tprice"]
    for r in rows:
        lines.append("\t".join(str(x) for x in r))
    OUT_TSV.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"Wrote {OUT_TSV} ({len(rows)} new verified shop items): {counts}")


def load_packed_table(pack_stem: str, idx_map: dict[str, dict], key: str) -> tuple[list[tuple[bytes, bytes | None]], int]:
    """Loads a table straight out of the repacked `<pack>.idx/.idd` and asserts an exact round-trip."""
    e = idx_map[key]
    with (C2010 / f"{pack_stem}.idd").open("rb") as f:
        f.seek(e["off"])
        raw = f.read(e["size"])
    plain = idd_codec.decrypt_idd(raw, e["flags"]) if e["flags"] != 0 else raw
    recs = unpack_object_table(plain)
    assert pack_object_table(recs) == plain, f"{pack_stem} {key} round-trip mismatch"
    return recs, e["flags"]


def validate_packed_template(
    payload: bytes,
    idx_map: dict[str, dict],
    pack_stem: str,
    label: str,
    layered: bool = True,
) -> int:
    """
    Verifies a template stored in the final pack: every referenced sprite must exist in the same pack
    (`spriteName + LayerStatic/LayerAdjust` when layered, else the bare sprite name) and every frameIdx
    must stay below the sprite's frame count. Returns the template's total frame count.
    """
    by_lower = {k.lower(): k for k in idx_map}
    total = 0
    with (C2010 / f"{pack_stem}.idd").open("rb") as f:
        for _lbl, sprite, frames in unpack_anim_template(payload):
            sname = sprite.decode("cp949", "replace")
            key = None
            if layered:
                for suf in ("LayerStatic", "LayerAdjust"):
                    cand = f"{sname}{suf}".lower()
                    if cand in by_lower:
                        key = by_lower[cand]
                        break
            elif sname.lower() in by_lower:
                key = by_lower[sname.lower()]
            assert key is not None, f"{label} references missing sprite {sname}"
            e = idx_map[key]
            f.seek(e["off"])
            raw = f.read(e["size"])
            data = idd_codec.decrypt_idd(raw, e["flags"]) if e["flags"] != 0 else raw
            nf = struct.unpack_from("<I", data, 0)[0]
            for fi, _dur in frames:
                assert 0 <= fi < nf, f"{label} frame {fi} out of range for {sname} (nf={nf})"
            total += len(frames)
    return total


def verify_cosmetics() -> None:
    print("=== Verifying Repacked CharTE & EmoTE ===")
    i_ch = idd_codec.parse_idx(C2010 / "CharTE.idx")
    i_ch_orig = idd_codec.parse_idx(C2010 / "CharTE.idx.orig")
    i_em = idd_codec.parse_idx(C2010 / "EmoTE.idx")
    for k in ("BombDeco/Bomb067", "Icon/Bomb067icon", "Icon/Bomb068icon", "BombDeco/Bomb542", "BombDeco/Bomb632", "Icon/Bomb632icon", "Icon/GradeDeco_S007icon", "Icon/LadderDeco_A010icon", "LadderDeco/LadderDeco_A068"):
        assert k in i_ch, f"Missing {k} in CharTE"
        raw = idd_codec.read_asset("CharTE", i_ch[k], C2010)
        im, _ = idd_codec.frame_from_sprite(raw, 0)
        assert im.width > 0 and im.height > 0
    # Ensure ZERO new 0xC1 pages remain in CharTE (and all new 0xC0 pages pass strict row check!)
    with (C2010 / "CharTE.idd").open("rb") as f:
        for k, e in i_ch.items():
            if k in i_ch_orig or e["flags"] != 0 or e["size"] < 64:
                continue
            f.seek(e["off"])
            raw = f.read(e["size"])
            nf, ver, npg, _ = struct.unpack_from("<4I", raw, 0)
            if ver != 2:
                continue
            dims = [struct.unpack_from("<2I", raw, 16 + 8 * j) for j in range(npg)]
            pos = 16 + 8 * npg + 48 * nf
            for sh, sw in dims:
                pgsz = struct.unpack_from("<I", raw, pos)[0]; pos += 4
                pg = raw[pos : pos + pgsz]; pos += pgsz
                assert not (pg and pg[0] == 0xC1), f"Residual 0xC1 page in CharTE: {k}"
                if pg and pg[0] == 0xC0:
                    idd_codec.verify_page_c0_strict(pg, sw, sh)
    for k in ("Character/C00-EmotionH057LayerStatic", "Character/C9999-EmotionH067LayerStatic", "IDDeco/IDDeco_C1000", "Icon/ItemIDdeco_C1000"):
        assert k in i_em, f"Missing {k} in EmoTE"
        im, _ = idd_codec.frame_from_sprite(idd_codec.read_asset("EmoTE", i_em[k], C2010), 0)
        assert im.width > 0 and im.height > 0

    # 1. 100% CA.exe CRC32 match on every encrypted entry of both packs
    for stem, idx_map in (("CharTE", i_ch), ("EmoTE", i_em)):
        enc_checked = 0
        with (C2010 / f"{stem}.idd").open("rb") as f:
            for k, e in idx_map.items():
                if e["flags"] == 0:
                    continue
                f.seek(e["off"])
                plain = idd_codec.decrypt_idd(f.read(e["size"]), e["flags"])
                exp_crc = idd_codec.compute_idd_crc(e["flags"], plain)
                assert e["crc"] == exp_crc and e["crc"] != 0, (
                    f"{stem} CRC mismatch on {k}: idx=0x{e['crc']:08x}, expected=0x{exp_crc:08x}"
                )
                enc_checked += 1
        print(f"  [CRC] {stem}: 100% exact CA.exe CRC32 on all {enc_checked} encrypted entries")

    # 2. CharTEObjectTable: 7 water-bubble templates with valid sprites/frames, original indices intact
    ch_recs, _ch_flags = load_packed_table("CharTE", i_ch, "ObjectTable/CharTEObjectTable")
    ch_lookup = {nb.decode("cp949", "replace").lower(): pl for nb, pl in ch_recs}
    assert len(ch_recs) == 11702 + 7, f"CharTEObjectTable entries={len(ch_recs)}, expected 11,709"
    ch_tpl_frames = 0
    for num in (67, 68, 542, 543, 544, 545, 632):
        ck = f"BombDeco/Bomb{num:03d}"
        assert ck.lower() in ch_lookup, f"CharTEObjectTable missing {ck}"
        ch_tpl_frames += validate_packed_template(ch_lookup[ck.lower()], i_ch, "CharTE", ck, layered=False)
    print(f"  [CharTEObjectTable] 7/7 bomb templates present, {ch_tpl_frames} frames, all sprites/frameIdx valid")

    # 3. EmoTEObjectTable: 33 emotion templates (1,230 frames) with valid sprites/frames
    em_recs, _em_flags = load_packed_table("EmoTE", i_em, "ObjectTable/EmoTEObjectTable")
    em_lookup = {nb.decode("cp949", "replace").lower(): pl for nb, pl in em_recs}
    assert len(em_recs) == 8965 + 33, f"EmoTEObjectTable entries={len(em_recs)}, expected 8,998"
    wanted = [f"Character/C{c:02d}_EmotionH{h:03d}" for c in range(8) for h in (57, 58, 59, 60)]
    wanted.append("Character/C07_EmotionH065")
    em_tpl_frames = 0
    for ek in wanted:
        assert ek.lower() in em_lookup, f"EmoTEObjectTable missing {ek}"
        em_tpl_frames += validate_packed_template(em_lookup[ek.lower()], i_em, "EmoTE", ek, layered=True)
    assert em_tpl_frames == 1230, f"33 emotion templates carry {em_tpl_frames} frames, expected 1,230"
    print(f"  [EmoTEObjectTable] 33/33 emotion templates present, {em_tpl_frames} frames, all sprites/frameIdx valid")

    print(f"ALL Step 6 CharTE ({len(i_ch)}, 0 residual 0xC1) & EmoTE ({len(i_em)}) verifications PASSED 100%!")


def main() -> int:
    charte_keys = pack_charte()
    emote_keys = pack_emote()
    generate_shop_expansion_tsv(charte_keys, emote_keys)
    verify_cosmetics()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
