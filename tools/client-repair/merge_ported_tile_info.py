"""Merge only missing tile rules required by the ported maps from CN057."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import struct
import sys
import xml.etree.ElementTree as ET


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("client", type=Path)
    parser.add_argument("national", type=Path)
    parser.add_argument("map_manifest", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--codec-dir", required=True, type=Path)
    parser.add_argument("--install", action="store_true")
    args = parser.parse_args()
    sys.path.append(str(args.codec_dir))
    from idd_codec import parse_idx_raw, parse_idx, read_asset, write_idx

    asset = "TileInfo/TileInfoList"
    magic, flags, rows = parse_idx_raw(args.client / "fx.idx")
    index = parse_idx(args.client / "fx.idx")
    national = parse_idx(args.national / "fx.idx")
    assert index[asset]["flags"] == national[asset]["flags"] == 0
    old = read_asset("fx", index[asset], args.client)
    original = read_asset("fx", national[asset], args.national)
    for data in (old, original):
        assert struct.unpack_from("<I", data)[0] == len(data)-4
    old_tree = ET.fromstring(old[4:])
    source_tree = ET.fromstring(original[4:])
    existing = {row.attrib["Name"]: row.attrib["Data"] for row in old_tree}
    source = {row.attrib["Name"]: row.attrib["Data"] for row in source_tree}
    needed = {name for board in json.loads(args.map_manifest.read_text("utf-8"))["maps"]
              for name in board["dependencies"]}
    assert needed <= source.keys(), "Official tile rule missing; investigate before porting"
    missing = sorted(needed-existing.keys())
    if not missing:
        print("All ported-map tile rules already installed")
        return
    assert all(len(source[name]) == 104 for name in missing), "Expected native 13-DWORD rule"
    # Keep every original row byte-for-byte, including its ordering and values.
    extra = b"".join(('    <Tile Name="'+name+'" Data="'+source[name]+'" />\r\n').encode("ascii")
                     for name in missing)
    xml = old[4:]
    assert xml.count(b"</TileInfo>") == 1
    merged_xml = xml.replace(b"</TileInfo>", extra+b"</TileInfo>")
    merged = struct.pack("<I", len(merged_xml)) + merged_xml
    check = {row.attrib["Name"]: row.attrib["Data"] for row in ET.fromstring(merged_xml)}
    assert all(check[name] == value for name,value in existing.items())
    assert all(check[name] == source[name] for name in needed-existing.keys())
    args.output.mkdir(parents=True, exist_ok=True)
    (args.output / "TileInfoList.bin").write_bytes(merged)
    manifest = dict(asset=asset, added=missing, oldCount=len(existing), newCount=len(check),
                    sha256=hashlib.sha256(merged).hexdigest(), runtimeVerified=False)
    if args.install:
        backup = args.output / "fx.idx.before"
        if backup.exists():
            raise ValueError("Backup exists; use a fresh output directory")
        backup.write_bytes((args.client / "fx.idx").read_bytes())
        (args.output / "TileInfoList.before.bin").write_bytes(old)
        archive = args.client / "fx.idd"
        offset = archive.stat().st_size
        with archive.open("ab") as f:
            f.write(merged)
        rows = [(name, offset, len(merged), fl, crc) if name == asset.encode() else
                (name, off, size, fl, crc) for name,off,size,fl,crc in rows]
        (args.client / "fx.idx").write_bytes(write_idx(rows, magic, flags))
        manifest.update(offset=offset, installed=True)
    (args.output / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    print(f"Merged {len(missing)} official tile rules; existing {len(existing)} rules preserved")


if __name__ == "__main__":
    main()
