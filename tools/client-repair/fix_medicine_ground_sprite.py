"""Encode the installed medicine sprite in the format used by ground items."""
import argparse
from pathlib import Path
import struct
import sys


def encode_page(pixels):
    """C0 color runs hold BGR pixels. Transparent runs have no color bytes."""
    result = bytearray(b"\xc0")
    start = 0
    while start < len(pixels):
        visible = pixels[start][3] != 0
        end = start + 1
        while end < min(len(pixels), start + 63) and (pixels[end][3] != 0) == visible:
            end += 1
        result.append(end - start if visible else 0x80 | (end - start))
        if visible:
            for r, g, b, _ in pixels[start:end]:
                result.extend((b, g, r))
        start = end
    return bytes(result)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("client", type=Path)
    p.add_argument("backup", type=Path)
    p.add_argument("--codec-dir", type=Path, action="append", required=True)
    p.add_argument("--install", action="store_true")
    a = p.parse_args()
    sys.path[:0] = [str(directory) for directory in a.codec_dir]
    from idd_codec import parse_idx, parse_idx_raw, read_asset, write_idx
    from decode_idd_preview import decode_page

    name = "Item/LiquidMedicine"
    index_file = a.client / "fx.idx"
    entry = parse_idx(index_file)[name]
    assert entry["flags"] == entry["crc"] == 0
    original = read_asset("fx", entry, a.client)
    frames, version, pages, flags = struct.unpack_from("<4I", original)
    assert (frames, version, pages) == (6, 2, 2)
    assert flags in (0, 0x7c7d1879)
    position = 16 + pages * 8 + frames * 48
    converted = bytearray(original[:position])
    struct.pack_into("<I", converted, 12, 0)
    for page in range(pages):
        height, width = struct.unpack_from("<2I", original, 16 + page * 8)
        size = struct.unpack_from("<I", original, position)[0]
        position += 4
        raw = original[position:position + size]
        position += size
        image = decode_page(raw, width, height)
        encoded = raw if raw[0] == 0xc0 else encode_page(list(image.getdata()))
        assert decode_page(encoded, width, height).tobytes() == image.tobytes()
        converted += struct.pack("<I", len(encoded)) + encoded
    assert position == len(original)
    if converted == original:
        print("Ground medicine already uses the native ground-item format")
        return
    if a.install:
        a.backup.mkdir(parents=True, exist_ok=True)
        archive = a.client / "fx.idd"
        start = archive.stat().st_size
        with (a.backup / "fx.idx.before").open("xb") as backup:
            backup.write(index_file.read_bytes())
        magic, flag, rows = parse_idx_raw(index_file)
        updated = [(key, start, len(converted), attr, crc) if key == name.encode()
                   else (key, offset, size, attr, crc) for key, offset, size, attr, crc in rows]
        updated_index = write_idx(updated, magic, flag)
        with archive.open("ab") as file:
            file.write(converted)
        index_file.write_bytes(updated_index)
        assert read_asset("fx", parse_idx(index_file)[name], a.client) == converted
    print(f"Verified {pages} pages and preserved all {frames} frames")


if __name__ == "__main__":
    main()
