"""Export conservative medicine positions from the installed map and collision data."""
import argparse
from pathlib import Path
import struct
import sys
import xml.etree.ElementTree as ET

p = argparse.ArgumentParser(description=__doc__)
p.add_argument('client', type=Path)
p.add_argument('output', type=Path)
p.add_argument('--codec-dir', type=Path, required=True)
a = p.parse_args()
sys.path.append(str(a.codec_dir))
from idd_codec import parse_idx, read_asset, decrypt_idd
idx = parse_idx(a.client / 'fx.idx')


def plain(name):
    e = idx[name]
    raw = read_asset('fx', e, a.client)
    return decrypt_idd(raw, e['flags']) if e['flags'] else raw


b = plain('ObjectTable/ObjectTable')
names, pos = [], 4
for _ in range(struct.unpack_from('<I', b)[0]):
    size = struct.unpack_from('<I', b, pos)[0]
    pos += 4
    names.append(b[pos:pos + size].decode('cp949'))
    pos += size + 4
rules = {row.attrib['Name']: struct.unpack('<13i', bytes.fromhex(row.attrib['Data']))
         for row in ET.fromstring(plain('TileInfo/TileInfoList')[4:])}
lines = []
for number in range(1, 7):
    name = f'Zombie{number:02d}'
    data = plain('Map/' + name)
    width, height, capacity = struct.unpack_from('<III', data, 12)
    assert (width, height) == (15, 13)
    offset = 0x4c + capacity * 8
    grid = offset + 4 + struct.unpack_from('<I', data, offset)[0] * 16
    cells = list(struct.iter_unpack('<II', data[grid:grid + width * height * 8]))
    blocked = set()
    for cell, (_, obstacle) in enumerate(cells):
        if obstacle == 0xffffffff:
            continue
        y, x = divmod(cell, width)
        rule = rules[names[obstacle]]
        # Static props may occupy multiple cells; boxes occupy one cell.
        w, h = rule[1:3] if rule[0] == 1 else (1, 1)
        assert 1 <= w <= 4 and 1 <= h <= 4
        blocked.update((x + dx, y + dy) for dx in range(w) for dy in range(h))
    safe = []
    for cell, (floor, _) in enumerate(cells):
        y, x = divmod(cell, width)
        if (floor != 0xffffffff and (x, y) not in blocked and
                0 < x < width - 1 and 0 < y < height - 1 and
                names[floor].startswith('Tile21_Ground/') and rules[names[floor]][0] == 0):
            safe.append(f'{x},{y}')
    assert safe, name
    lines.append(name + '\t' + ';'.join(safe))
    print(name, len(safe), 'empty interior floor cells')
a.output.parent.mkdir(parents=True, exist_ok=True)
a.output.write_text('\n'.join(lines) + '\n', encoding='utf-8')
