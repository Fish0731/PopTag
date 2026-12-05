"""Install native zombie and medicine effect models without renumbering map objects."""
import argparse
import json
import re
import struct
import sys
from pathlib import Path


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('client', type=Path)
    p.add_argument('national', type=Path)
    p.add_argument('output', type=Path)
    p.add_argument('--codec-dir', action='append', type=Path, required=True)
    p.add_argument('--install', action='store_true')
    a = p.parse_args()
    sys.path.extend(str(x) for x in a.codec_dir)
    from idd_codec import parse_idx, parse_idx_raw, read_asset, decrypt_idd, encrypt_idd, compute_idd_crc, write_idx
    from legacy_sprite_codec import convert_sprite

    indexes = [parse_idx(root / 'fx.idx') for root in (a.client, a.national)]

    def plain(which, name):
        root = (a.client, a.national)[which]
        e = indexes[which][name]
        b = read_asset('fx', e, root)
        return decrypt_idd(b, e['flags']) if e['flags'] else b

    def models(data):
        count = struct.unpack_from('<I', data)[0]
        pos, rows = 4, []
        for _ in range(count):
            size = struct.unpack_from('<I', data, pos)[0]
            pos += 4
            name = data[pos:pos + size]
            pos += size
            offset = struct.unpack_from('<I', data, pos)[0]
            pos += 4
            rows.append((name, offset))
        offsets = sorted({off for _, off in rows if off != 0xffffffff})
        ends = dict(zip(offsets, offsets[1:] + [len(data)]))
        return {name: None if off == 0xffffffff else data[off:ends[off]] for name, off in rows}

    old = models(plain(0, 'ObjectTable/ObjectTable'))
    official = models(plain(1, 'ObjectTable/ObjectTable'))
    names = [b'Game/ZBoosterEffect', b'Game/ZInfectionEffect', b'Game/ZSeedEffect',
             b'Item/LiquidMedicine']
    merged = dict(old)
    dependencies = set()
    for name in names:
        payload = official[name]
        assert payload
        if name in old:
            # The final payload includes the encrypted table's 0..3 byte
            # alignment padding when it is decoded on a subsequent run.
            actual = old[name]
            assert actual == payload or (actual.startswith(payload) and
                len(actual) - len(payload) <= 3 and not any(actual[len(payload):])), \
                'Refuse to replace an unexpected existing model: ' + name.decode()
        else:
            merged[name] = payload
        dependencies.update(x.decode('ascii') for x in re.findall(rb'(?:Game|Item)/[A-Za-z0-9_/-]+', payload))
    payloads = {}
    for name in sorted(dependencies):
        assert name in indexes[1], name
        converted = convert_sprite(plain(1, name))[0]
        if name not in indexes[0] or plain(0, name) != converted:
            payloads[name] = converted
    assert list(merged)[:len(old)] == list(old)
    if len(merged) != len(old):
        head_size = 4 + sum(8 + len(name) for name in merged)
        head = bytearray(struct.pack('<I', len(merged)))
        body = bytearray()
        for name, payload in merged.items():
            head += struct.pack('<I', len(name)) + name
            head += struct.pack('<I', 0xffffffff if payload is None else head_size + len(body))
            if payload is not None:
                body += payload
        payloads['ObjectTable/ObjectTable'] = bytes(head + body)
        assert models(payloads['ObjectTable/ObjectTable']) == merged
    a.output.mkdir(parents=True, exist_ok=True)
    report = dict(addedModels=[n.decode() for n in names if n not in old],
                  dependencies=sorted(dependencies), changedAssets=list(payloads), runtimeVerified=False)
    if a.install and payloads:
        backup = a.output / 'fx.idx.before'
        assert not backup.exists(), 'Use a fresh backup directory'
        backup.write_bytes((a.client / 'fx.idx').read_bytes())
        magic, flag, raw = parse_idx_raw(a.client / 'fx.idx')
        start = (a.client / 'fx.idd').stat().st_size
        append, changes = bytearray(), {}
        for name, payload in payloads.items():
            e = dict(indexes[0].get(name) or indexes[1][name])
            if e['flags']:
                payload += bytes((-len(payload)) % 4)
                e['crc'] = compute_idd_crc(e['flags'], payload)
                encoded = encrypt_idd(payload, e['flags'])
                assert decrypt_idd(encoded, e['flags']) == payload
            else:
                encoded = payload
            e.update(off=start + len(append), size=len(encoded))
            changes[name] = e
            append += encoded
        entries = []
        for name, off, size, flags, crc in raw:
            e = changes.pop(name.decode('cp949'), None)
            entries.append((name, e['off'], e['size'], e['flags'], e['crc']) if e else (name, off, size, flags, crc))
        entries.extend((name, e['off'], e['size'], e['flags'], e['crc']) for name, e in changes.items())
        with (a.client / 'fx.idd').open('ab') as f:
            f.write(append)
        (a.client / 'fx.idx').write_bytes(write_idx(entries, magic, flag))
        report.update(originalIddSize=start, appendedBytes=len(append))
    (a.output / 'manifest.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
    print(json.dumps(report))


if __name__ == '__main__':
    main()
