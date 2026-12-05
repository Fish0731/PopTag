"""Fill missing zombie UI translations in the installed Chinese string table."""
import argparse
from pathlib import Path
import re
import struct
import sys

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("client", type=Path)
parser.add_argument("backup", type=Path)
parser.add_argument("--codec-dir", type=Path, required=True)
parser.add_argument("--install", action="store_true")
args = parser.parse_args()
sys.path.insert(0, str(args.codec_dir))
from idd_codec import parse_idx, parse_idx_raw, read_asset, write_idx

index_file = args.client / "fx.idx"
archive = args.client / "fx.idd"
asset = "ClientData/ClientString"
entry = parse_idx(index_file)[asset]
raw = read_asset("fx", entry, args.client)
assert entry["flags"] == 0 and struct.unpack_from("<I", raw)[0] == len(raw) - 4
translations = {
    "MissionZombieModeStartMsg": "人类坚持到时间结束，僵尸感染所有人类！",
    "ResultTeamHuman": "人类",
    "ResultTeamZombie": "僵尸",
    "ZombieModeQuitMsg": "确定要退出本局吗？",
    "ZombieRandom": "随机选择一张僵尸危机地图。",
}
pattern = re.compile(rb"<Elem>\s*<LangID>1033</LangID>\s*<key>([^<]+)</key>")
xml = raw[4:]
assert xml.count(b"</DocumentElement>") == 1
added = []
for key, value in translations.items():
    key_bytes = key.encode("ascii")
    entries = list(pattern.finditer(xml))
    if any(match[1] == key_bytes for match in entries):
        continue
    row = (
        f"<Elem>\r\n    <LangID>1033</LangID>\r\n    <key>{key}</key>\r\n"
        f"    <string>{value}</string>\r\n  </Elem>\r\n  "
    ).encode("gbk")
    position = next((m.start() for m in entries if m[1] > key_bytes), xml.index(b"</DocumentElement>"))
    xml = xml[:position] + row + xml[position:]
    added.append(key)

if added and args.install:
    args.backup.mkdir(parents=True, exist_ok=True)
    before = args.backup / "fx.idx.before"
    with before.open("xb") as f:
        f.write(index_file.read_bytes())
    magic, flag, rows = parse_idx_raw(index_file)
    offset = archive.stat().st_size
    payload = struct.pack("<I", len(xml)) + xml
    updated = [(name, offset, len(payload), flags, crc) if name == asset.encode()
               else (name, off, length, flags, crc) for name, off, length, flags, crc in rows]
    index_bytes = write_idx(updated, magic, flag)
    with archive.open("ab") as f:
        f.write(payload)
    index_file.write_bytes(index_bytes)
    assert read_asset("fx", parse_idx(index_file)[asset], args.client) == payload
print("Missing translations:", added)
