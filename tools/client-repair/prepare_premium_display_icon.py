"""Center the existing premium item artwork inside the native 60x54 cell.

The gameplay sprite is foot-anchored. Premium slots draw at the cell origin
without the inventory renderer's anchor compensation, so use a display alias.
Only --install writes the client archive; close CA.exe before installing.
"""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("client", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--codec-dir", required=True, type=Path, action="append")
    parser.add_argument("--install", action="store_true")
    args = parser.parse_args()
    sys.path.extend(str(folder) for folder in args.codec_dir)
    from idd_codec import parse_idx_raw, read_asset, compute_idd_crc, write_idx
    from legacy_sprite_codec import frame_from_sprite, encode_legacy
    from PIL import Image

    index = args.client / "fx.idx"
    magic, flags, rows = parse_idx_raw(index)
    entries = {name.decode("cp949"): dict(off=off, size=size, flags=fl, crc=crc)
               for name, off, size, fl, crc in rows}
    source = read_asset("fx", entries["Item/AdvMotionBlur"], args.client)
    art = frame_from_sprite(source)
    assert art.size == (36, 38), "Unexpected source artwork; recheck native geometry"
    canvas = Image.new("RGBA", (60, 54))
    canvas.paste(art, ((60-art.width)//2, (54-art.height)//2))
    page = encode_legacy(canvas)
    payload = (struct.pack("<4I", 1, 2, 1, 0) + struct.pack("<2I", 54, 60)
               + struct.pack("<12i", 0, 0, 7, 0, 0, 0, 60, 54, 60, 54, 0, 0)
               + struct.pack("<I", len(page)) + page)
    decoded = frame_from_sprite(payload).crop((12, 8, 48, 46))
    for before, after in zip(art.getdata(), decoded.getdata()):
        assert before[3] == after[3]
        if before[3]:
            assert all(abs(a-b) <= 7 for a,b in zip(before[:3], after[:3]))
    alias = b"Item/AdvMotionBlurPremium"
    args.output.mkdir(parents=True, exist_ok=True)
    (args.output / "AdvMotionBlurPremium.sprite").write_bytes(payload)
    manifest = dict(asset=alias.decode(), source="Item/AdvMotionBlur", canvas=[60,54],
                    anchor=[0,0], artworkOffset=[12,8], sha256=hashlib.sha256(payload).hexdigest())
    if args.install:
        old = entries.get(alias.decode())
        if old and read_asset("fx", old, args.client) == payload:
            print("Premium display icon already installed")
            return
        if old:
            raise ValueError("Existing display alias differs; preserve and review it")
        backup = args.output / "fx.idx.before"
        if backup.exists():
            raise ValueError("Backup already exists; choose a fresh output directory")
        backup.write_bytes(index.read_bytes())
        archive = args.client / "fx.idd"
        offset = archive.stat().st_size
        with archive.open("ab") as f:
            f.write(payload)
        rows.append((alias, offset, len(payload), 0, compute_idd_crc(0, payload)))
        index.write_bytes(write_idx(rows, magic, flags))
        manifest.update(offset=offset, installed=True)
    (args.output / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    print(json.dumps(manifest))


if __name__ == "__main__":
    main()
