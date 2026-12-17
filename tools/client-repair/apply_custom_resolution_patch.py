#!/usr/bin/env python3
"""
Apply custom resolution & in-client Settings button loader patch to PopTag EN CA.exe (v17+).

Patches applied (idempotent, verifies expected bytes before patching):
  1. 0x00B95F80 (.local cave, <=128B): Loads localization/display-settings/DisplaySettings.dll
     and calls OnMainWindowCreated(hwnd) once the main game window is created, preserving
     the cmp eax, esi flags expected by 0x00691155.
  2. 0x00691150: Replaces `cmp eax, esi; mov [edi+0x10], eax` (5B) with `call 0x00B95F80`.

Also provides --dgvoodoo to set KeepWindowAspectRatio = false in client/dgVoodoo.conf
so 16:9 stretch mode is not overridden by dgVoodoo2.

Usage:
  python apply_custom_resolution_patch.py <path/to/CA.exe> [--check]
"""

from __future__ import annotations

import argparse
import pathlib
import struct


LOADER_VA = 0x00B95F80
LOADER_OFF = 0x006E1F80  # .local raw=0x6E1000, va=0x795000+0x400000=0xB95000 -> +0xF80
CALL_SITE_VA = 0x00691150
CALL_SITE_OFF = 0x00291150  # .text raw=0x1000, va=0x401000

IAT_LOAD_LIBRARY_A = 0x008892B4
IAT_GET_PROC_ADDRESS = 0x008892B8

DLL_REL_PATH = b"localization\\display-settings\\DisplaySettings.dll\x00"
EXPORT_NAME = b"OnMainWindowCreated\x00"


def p32(val: int) -> bytes:
    return struct.pack("<i", val)


def u32(val: int) -> bytes:
    return struct.pack("<I", val & 0xFFFFFFFF)


def build_loader_cave() -> bytes:
    # Reserve fixed string offsets at the end of code
    # Code size is ~49 bytes, so place strings at +0x38
    str_off = 0x38
    dll_va = LOADER_VA + str_off
    fn_va = dll_va + len(DLL_REL_PATH)

    c = bytearray()
    c += bytes([0x89, 0x47, 0x10])                    # mov [edi+0x10], eax
    c += bytes([0x3B, 0xC6])                          # cmp eax, esi
    jz_done1 = len(c)
    c += bytes([0x74, 0x00])                          # jz done
    c += bytes([0x60])                                # pushad
    c += bytes([0x68]) + u32(dll_va)                  # push dll_va
    c += bytes([0xFF, 0x15]) + u32(IAT_LOAD_LIBRARY_A)# call [LoadLibraryA]
    c += bytes([0x85, 0xC0])                          # test eax, eax
    jz_skip1 = len(c)
    c += bytes([0x74, 0x00])                          # jz skip
    c += bytes([0x68]) + u32(fn_va)                   # push fn_va
    c += bytes([0x50])                                # push eax
    c += bytes([0xFF, 0x15]) + u32(IAT_GET_PROC_ADDRESS)  # call [GetProcAddress]
    c += bytes([0x85, 0xC0])                          # test eax, eax
    jz_skip2 = len(c)
    c += bytes([0x74, 0x00])                          # jz skip
    c += bytes([0xFF, 0x74, 0x24, 0x1C])              # push [esp+0x1C] (saved hwnd)
    c += bytes([0xFF, 0xD0])                          # call eax (stdcall)
    skip = len(c)
    c += bytes([0x61])                                # popad
    c += bytes([0x3B, 0xC6])                          # cmp eax, esi (restore ZF for 0x691155)
    done = len(c)
    c += bytes([0xC3])                                # ret

    c[jz_done1 + 1] = (done - (jz_done1 + 2)) & 0xFF
    c[jz_skip1 + 1] = (skip - (jz_skip1 + 2)) & 0xFF
    c[jz_skip2 + 1] = (skip - (jz_skip2 + 2)) & 0xFF

    assert len(c) <= str_off, f"Loader code too big: {len(c)}"
    c += bytes(str_off - len(c))
    c += DLL_REL_PATH
    c += EXPORT_NAME
    assert len(c) <= 128, f"Cave exceeded 128B limit in .local: {len(c)}"
    return bytes(c)


def apply_patch(buf: bytearray, name: str, offset: int, expected: bytes, replacement: bytes, check_only: bool) -> bool:
    cur = bytes(buf[offset : offset + len(replacement)])
    if cur == replacement:
        print(f"  [OK] {name} already applied")
        return False
    orig = bytes(buf[offset : offset + len(expected)])
    if orig != expected:
        raise RuntimeError(
            f"{name}: unexpected bytes at 0x{offset:X} (got {orig.hex()}, expected {expected.hex()})"
        )
    if not check_only:
        buf[offset : offset + len(replacement)] = replacement
        print(f"  [PATCHED] {name} @ 0x{offset:X} ({len(replacement)}B)")
    else:
        print(f"  [READY] {name} @ 0x{offset:X}")
    return True


def ensure_local_section_vsize(buf: bytearray, check_only: bool) -> bool:
    pe = struct.unpack_from("<I", buf, 0x3C)[0]
    nsec = struct.unpack_from("<H", buf, pe + 6)[0]
    optsz = struct.unpack_from("<H", buf, pe + 20)[0]
    for i in range(nsec):
        off = pe + 24 + optsz + i * 40
        name = bytes(buf[off : off + 8]).rstrip(b"\x00")
        if name == b".local":
            vsz, va, rsz, rptr = struct.unpack_from("<IIII", buf, off + 8)
            if vsz >= 0x1000:
                print(f"  [OK] .local VirtualSize (0x{vsz:X}) already covers loader cave")
                return False
            if rsz < 0x1000:
                raise RuntimeError(f".local SizeOfRawData too small: 0x{rsz:X}")
            if not check_only:
                struct.pack_into("<I", buf, off + 8, 0x1000)
                print(f"  [PATCHED] .local VirtualSize 0x{vsz:X} -> 0x1000")
            else:
                print(f"  [READY] .local VirtualSize 0x{vsz:X} -> 0x1000")
            return True
    raise RuntimeError(".local section not found in CA.exe")


def patch_ca_exe(path: pathlib.Path, check_only: bool = False) -> None:
    data = bytearray(path.read_bytes())
    cave = build_loader_cave()
    orig_call = bytes([0x3B, 0xC6, 0x89, 0x47, 0x10])
    rep_call = b"\xE8" + p32(LOADER_VA - (CALL_SITE_VA + 5))

    changed = False
    changed |= ensure_local_section_vsize(data, check_only)
    changed |= apply_patch(data, "DisplaySettingsLoader (0x00B95F80)", LOADER_OFF, bytes(len(cave)), cave, check_only)
    changed |= apply_patch(data, "MainWindowCreatedCall (0x00691150)", CALL_SITE_OFF, orig_call, rep_call, check_only)

    if not check_only and changed:
        path.write_bytes(bytes(data))
        print(f"Successfully wrote patched client: {path}")
    elif check_only:
        print("Check completed cleanly.")
    else:
        print("All patches were already applied; no changes written.")


def patch_dgvoodoo_conf(conf_path: pathlib.Path, check_only: bool = False) -> None:
    if not conf_path.exists():
        return
    text = conf_path.read_text(encoding="utf-8", errors="ignore")
    lines = text.splitlines(keepends=True)
    changed = False
    for idx, line in enumerate(lines):
        stripped = line.lstrip()
        if stripped.startswith("KeepWindowAspectRatio") and "= true" in line.lower():
            lines[idx] = line.replace("true", "false").replace("TRUE", "false")
            changed = True
        elif stripped.startswith("Resampling") and "=" in line:
            key, val = line.split("=", 1)
            if val.strip().lower() != "pointsampled":
                nl = "\r\n" if line.endswith("\r\n") else ("\n" if line.endswith("\n") else "")
                lines[idx] = f"{key}= pointsampled{nl}"
                changed = True
    if changed and not check_only:
        conf_path.write_text("".join(lines), encoding="utf-8")
        print(f"  [UPDATED] {conf_path}: KeepWindowAspectRatio = false, Resampling = pointsampled")
    elif changed:
        print(f"  [READY] {conf_path}: KeepWindowAspectRatio=false & Resampling=pointsampled")
    else:
        print(f"  [OK] {conf_path}: KeepWindowAspectRatio=false, Resampling=pointsampled")


def main() -> int:
    parser = argparse.ArgumentParser(description="Apply custom resolution loader patch to CA.exe.")
    parser.add_argument("ca_exe", type=pathlib.Path, help="Path to client/CA.exe")
    parser.add_argument("--check", action="store_true", help="Verify patch sites without modifying files")
    args = parser.parse_args()
    patch_ca_exe(args.ca_exe, check_only=args.check)
    patch_dgvoodoo_conf(args.ca_exe.parent / "dgVoodoo.conf", check_only=args.check)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
