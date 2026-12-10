#!/usr/bin/env python3
"""Enable IMAGE_FILE_LARGE_ADDRESS_AWARE (0x0020) on PopTag 2010 CA.exe.

Background:
  CA.exe maps fx.idd (~198.7 MB), CharTE.idd (~365.0 MB), and EmoTE.idd
  (~282.0 MB) contiguously via MapViewOfFile (~845.7 MB total) during startup.
  As a 32-bit PE without IMAGE_FILE_LARGE_ADDRESS_AWARE (Characteristics =
  0x0103), Windows limits the process to a 2 GB user-mode address space. On
  modern 64-bit Windows, ASLR frequently places system DLLs (e.g. D3D9.dll /
  InputHost.dll) in the middle of that 2 GB range, fragmenting the largest
  contiguous free block below 282 MB so MapViewOfFile fails on EmoTE.idd and
  triggers a Microsoft Visual C++ Runtime Library 'Runtime Error!' dialog.

  Setting IMAGE_FILE_LARGE_ADDRESS_AWARE (0x0103 -> 0x0123) expands the
  user-mode virtual address space on 64-bit Windows from 2 GB to 4 GB,
  exposing a clean ~2 GB contiguous upper range for MapViewOfFile. All four
  MapViewOfFile call sites in CA.exe (0x6c4f54, 0x6f1182, 0x7670f0, 0x7c0523)
  have been verified to test strictly against NULL (zero/non-zero).

Usage:
  python apply_large_address_aware_patch.py <path/to/CA.exe> [--check]
"""
from __future__ import annotations

import argparse
import pathlib
import struct

IMAGE_FILE_LARGE_ADDRESS_AWARE = 0x0020


def patch_file(path: pathlib.Path, check_only: bool = False) -> None:
    data = bytearray(path.read_bytes())
    if data[:2] != b"MZ":
        raise RuntimeError(f"Not a valid PE file (missing MZ): {path}")
    pe_off = struct.unpack_from("<I", data, 0x3C)[0]
    if data[pe_off : pe_off + 4] != b"PE\x00\x00":
        raise RuntimeError(f"Not a valid PE file (missing PE signature): {path}")
    magic = struct.unpack_from("<H", data, pe_off + 24)[0]
    if magic != 0x010B:
        raise RuntimeError(f"Expected PE32 (0x010B), got 0x{magic:04X}: {path}")

    chars_off = pe_off + 22
    chars = struct.unpack_from("<H", data, chars_off)[0]
    if chars & IMAGE_FILE_LARGE_ADDRESS_AWARE:
        print(f"[OK] IMAGE_FILE_LARGE_ADDRESS_AWARE already set (0x{chars:04X}): {path}")
        return
    if check_only:
        raise SystemExit(1)

    new_chars = chars | IMAGE_FILE_LARGE_ADDRESS_AWARE
    struct.pack_into("<H", data, chars_off, new_chars)
    path.write_bytes(bytes(data))
    print(
        f"[PATCHED] Characteristics 0x{chars:04X} -> 0x{new_chars:04X} "
        f"at offset 0x{chars_off:X}: {path}"
    )


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("ca_exe", type=pathlib.Path)
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args()
    patch_file(args.ca_exe, check_only=args.check)


if __name__ == "__main__":
    main()
