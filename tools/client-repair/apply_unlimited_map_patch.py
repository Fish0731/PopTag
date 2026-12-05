"""Enable the shipped theme 250 in the EN monster-map classifier.

0x53149b filters concrete random candidates through 0x53148b -> 0x530241
-> 0x52f6d8 -> 0x6bdea7. The last function explicitly skips theme 250.
The virtual subtype-6 row survives, but its concrete boards do not, so
0x531a09 returns error 2 before sending StartGameReq.
Only change the theme-250 branch destination; preserve all other themes.
"""
import argparse
from pathlib import Path
import pefile

VA = 0x6BDEBE
BEFORE = bytes.fromhex('7e0b')
AFTER = bytes.fromhex('7e07')

def patch_bytes(data: bytes) -> bytes:
    pe = pefile.PE(data=data, fast_load=True)
    offset = pe.get_offset_from_rva(VA - pe.OPTIONAL_HEADER.ImageBase)
    assert data[offset-5:offset] == bytes.fromhex('3dfa000000'), 'Unexpected monster classifier'
    assert data[offset:offset+2] in (BEFORE, AFTER), 'Unexpected branch at theme 250'
    return data[:offset] + AFTER + data[offset+2:]

if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('client', type=Path)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    original = args.client.read_bytes()
    patched = patch_bytes(original)
    if args.check:
        assert original == patched, 'Unlimited classifier patch is missing'
    elif original != patched:
        backup = args.client.with_name(args.client.name + '.pre-unlimited-classifier.bak')
        if not backup.exists(): backup.write_bytes(original)
        args.client.write_bytes(patched)
    print('Unlimited theme classifier patch verified')
