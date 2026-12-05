"""Enable native zombie feature 18 in the English configuration only.

English CNewConfig::InitFeatures registers feature 99 twice. Replace its second
registration with 18; the first registration preserves feature 99. This enables
the native zombie component, map constraints and UI together, without changing
the nation or any protocol-dependent unrelated feature. Restore the temporary
avatar-visibility workaround: native zombie initialization now owns that state.
"""
import argparse
from pathlib import Path
import struct
import pefile


def patch(data):
    result = bytearray(data)
    pe = pefile.PE(data=data)
    base = pe.OPTIONAL_HEADER.ImageBase
    off = lambda va: pe.get_offset_from_rva(va-base)
    first, second = off(0x6c0ba9), off(0x6c0bdf)
    assert data[first:first+4] == bytes.fromhex("6a638bce")
    assert data[second:second+4] in (bytes.fromhex("6a638bce"),bytes.fromhex("6a128bce"))
    assert data[second+4] == 0xe8
    assert 0x6c0be8 + struct.unpack_from("<i",data,second+5)[0] == 0x6c083b
    result[second+1] = 0x12
    avatar = off(0x5b6ae5)
    assert data[avatar:avatar+7] in (bytes.fromhex("538d8e742b0000"),bytes.fromhex("578d8e742b0000"))
    result[avatar] = 0x53
    assert {i for i,(a,b) in enumerate(zip(data,result)) if a != b} <= {second+1, avatar}
    return bytes(result)


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("client",type=Path)
    parser.add_argument("--check",action="store_true")
    args=parser.parse_args()
    old=args.client.read_bytes(); new=patch(old)
    if args.check:
        if old!=new:raise SystemExit("Native zombie feature patch is missing")
        print("Native zombie feature 18 enabled; avatar constructor restored")
    elif old==new:
        print("Already patched")
    else:
        args.client.write_bytes(new)
        print("Enabled native zombie component and removed temporary visibility workaround")
