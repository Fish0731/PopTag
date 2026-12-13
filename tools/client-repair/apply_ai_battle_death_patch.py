"""Patch EN AI-battle deaths through the verified native C154 sender.

Requires an explicit output path. Existing identical patches are verified and
returned unchanged. Never deploys or launches a client. The two x86 hooks have
been executed by test_ai_death_hook.exe across 160 guard branches and the human
and AI packet branches, including stack/nonvolatile-register checks.
"""
from pathlib import Path
import argparse, struct
import pefile


def build_hooks(va):
    h=bytearray();labels={};fix=[]
    def emit(x):h.extend(bytes.fromhex(x))
    def label(n):labels[n]=len(h)
    def jump(op,target):
        h.extend(bytes.fromhex(op)); pos=len(h);h.extend(b'\0'*4);fix.append((pos,target))
    def call(target):jump('e8',target)
    def branch(op,target):jump('0f '+op,target)
    # Hook covers test eax,eax; je originalSkip; mov ecx,[session].
    emit('85c0');branch('85','human')
    emit('8b0d443c9900 85c9');branch('84','skip')
    emit('83b97005000010');branch('85','skip') # room mode == 16
    emit('8bce');call(0x45fbfa) # isAI boolean (+0x4DC): 1 for AI, 0 for human/remote
    emit('85c0');branch('84','skip')
    emit('8bce');call(0x45fa37) # encrypted slot index (+0x4AC): 0..7
    emit('83f804');branch('8c','skip')
    emit('83f807');branch('8f','skip')
    emit('8b0d443c9900');call(0x68848d) # local map-script controller
    emit('85c0');branch('84','skip')
    jump('e9',0x46db1d) # send C154; do not run the local-human death callback
    label('human');emit('8b0dd43c9900');jump('e9',0x46db10)
    label('skip');jump('e9',0x46db5c)
    label('append_death_cell')
    emit('8bce');call(0x45fbd3)
    emit('85c0');branch('85','send_death')
    # Only the previously validated AI-controller path reaches this sender while
    # m_selfidx is negative. Carry actual death cell, not the last pickup position.
    emit('8bce');call(0x46db71);emit('50 8d4dd4');call(0x78d080)
    emit('8bce');call(0x46db62);emit('50 8d4dd4');call(0x78d080)
    label('send_death');emit('8d4dd4');call(0x64ef18);jump('e9',0x46db50)
    for pos,target in fix:
        dst=va+labels[target] if isinstance(target,str) else target
        struct.pack_into('<i',h,pos,dst-(va+pos+4))
    return bytes(h), labels


def patch_bytes(original):
    data = bytearray(original)
    pe = pefile.PE(data=data)
    base = pe.OPTIONAL_HEADER.ImageBase
    align = lambda n, a: (n+a-1)//a*a
    existing = next((s for s in pe.sections if s.Name.rstrip(b'\0') == b'.aidraft'), None)
    if existing is not None:
        va = base + existing.VirtualAddress
        hooks, labels = build_hooks(va)
        assert len(hooks) <= existing.SizeOfRawData, 'Existing .aidraft section too small'
        guard_off = pe.get_offset_from_rva(0x46db06-base)
        coord_off = pe.get_offset_from_rva(0x46db48-base)
        expected_guard = b'\xe9'+struct.pack('<i',va-0x46db0b)+b'\x90'*5
        expected_coord = b'\xe9'+struct.pack('<i',va+labels['append_death_cell']-0x46db4d)+b'\x90'*3
        if (data[existing.PointerToRawData:existing.PointerToRawData+len(hooks)] == hooks
                and data[guard_off:guard_off+10] == expected_guard
                and data[coord_off:coord_off+8] == expected_coord):
            return original
        orig_guard = bytes.fromhex('85c074528b0dd43c9900')
        orig_coord = bytes.fromhex('8d4dd4e8c8131e00')
        assert data[guard_off:guard_off+10] in (orig_guard, expected_guard), 'AI guard hook mismatch'
        assert (data[coord_off:coord_off+8] == orig_coord
                or (data[coord_off] == 0xe9 and data[coord_off+5:coord_off+8] == b'\x90'*3)), 'AI coordinate hook mismatch'
        data[guard_off:guard_off+10] = expected_guard
        data[coord_off:coord_off+8] = expected_coord
        end = existing.PointerToRawData + existing.SizeOfRawData
        data[existing.PointerToRawData:end] = hooks + b'\0'*(existing.SizeOfRawData - len(hooks))
        struct.pack_into('<I', data, existing.get_file_offset() + 8, len(hooks))
        return bytes(data)
    hdr = pe.sections[-1].get_file_offset()+40
    assert hdr+40 <= pe.OPTIONAL_HEADER.SizeOfHeaders, 'No PE section header space'
    last = pe.sections[-1]
    rva = align(last.VirtualAddress+max(last.Misc_VirtualSize,last.SizeOfRawData),pe.OPTIONAL_HEADER.SectionAlignment)
    va = base+rva
    raw = align(len(data),pe.OPTIONAL_HEADER.FileAlignment)
    hooks, labels = build_hooks(va)
    offset = pe.get_offset_from_rva(0x46db06-base)
    assert data[offset:offset+10] == bytes.fromhex('85c074528b0dd43c9900'), 'Unexpected EN OnDie guard'
    data[offset:offset+10] = b'\xe9'+struct.pack('<i',va-0x46db0b)+b'\x90'*5
    offset = pe.get_offset_from_rva(0x46db48-base)
    assert data[offset:offset+8] == bytes.fromhex('8d4dd4e8c8131e00'), 'Unexpected EN OnDie sender'
    data[offset:offset+8] = b'\xe9'+struct.pack('<i',va+labels['append_death_cell']-0x46db4d)+b'\x90'*3
    rawsize = align(len(hooks),pe.OPTIONAL_HEADER.FileAlignment)
    data[hdr:hdr+40] = struct.pack('<8sIIIIIIHHI',b'.aidraft',len(hooks),rva,rawsize,raw,0,0,0,0,0x60000020)
    struct.pack_into('<H',data,pe.FILE_HEADER.get_field_absolute_offset('NumberOfSections'),pe.FILE_HEADER.NumberOfSections+1)
    struct.pack_into('<I',data,pe.OPTIONAL_HEADER.get_field_absolute_offset('SizeOfImage'),align(rva+len(hooks),pe.OPTIONAL_HEADER.SectionAlignment))
    data.extend(b'\0'*(raw-len(data)))
    data.extend(hooks)
    data.extend(b'\0'*(rawsize-len(hooks)))
    return bytes(data)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('input',type=Path)
    parser.add_argument('output',type=Path,nargs='?')
    parser.add_argument('--check',action='store_true')
    args = parser.parse_args()
    original = args.input.read_bytes()
    patched = patch_bytes(original)
    if args.check:
        assert patched == original, 'AI battle death patch is missing'
    else:
        parser.error('Provide an explicit output path') if args.output is None else None
        args.output.write_bytes(patched)
    print('AI battle death patch verified')
