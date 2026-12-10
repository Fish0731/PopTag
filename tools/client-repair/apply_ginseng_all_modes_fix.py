#!/usr/bin/env python3
"""Extend the non-trapped stale-death guard at 0x00B95B00 to all game modes.

Background:
  Using Wild Ginseng (Item/ItemWildGinseng, ID 10002) sets [esi+0x2AC4] = 500
  via 0x45E8AF. When that timer reaches 0 at 0x468995, the original 2010 client
  calls vtable[0x1E0] (0x46DAE4 = CGOGameBomber::OnDie), which kills the player
  and sends C154 action=5 to the server.

  The earlier cave at 0x00B95B00 (prepare_practice_stale_death_fix.py) guarded
  only modes 14..15 (Monster / Free Practice). In Battle Mode (16) and Classic
  Mode (0), the mode check jumped straight to `original`, causing Wild Ginseng
  expiration to trigger OnDie -> immediate defeat.

  Because [esi+0x2AC4] is only armed by ActivateGinseng (0x45E8AF) and the cave
  still delegates to `original` whenever IsTrapped() (0x45BD64) is non-zero,
  removing the 14..15 mode gate fixes Battle (16) and Classic (0) while keeping
  normal trapped bubble-pop deaths untouched.

Usage:
  python apply_ginseng_all_modes_fix.py <path/to/CA.exe> [--check]
"""
from __future__ import annotations

import argparse
import pathlib
import struct
import sys

HOOK_VA = 0x00B95B00
HOOK_FO = 0x006E1B00
SLOT_SIZE = 0x100

OLD_GUARD_14_15 = bytes.fromhex(
    "9c60"
    "a1443c9900"
    "83b8700500000e"
    "0f8c30000000"
    "83b8700500000f"
    "0f8f23000000"
    "8bce"
    "e83c628cff"
    "85c0"
    "0f8514000000"
    "6a00"
    "8d8ec42a0000"
    "e894598bff"
    "619d"
    "e9612e8dff"
    "619d"
    "8b068bceff90e0010000"
    "e9502e8dff"
).ljust(SLOT_SIZE, b"\x00")


def build_all_modes_guard(va: int = HOOK_VA) -> bytes:
    buf = bytearray()
    fixups: list[tuple[int, str]] = []
    labels: dict[str, int] = {}

    def emit(hx: str) -> None:
        buf.extend(bytes.fromhex(hx))

    def call(target: int) -> None:
        buf.append(0xE8)
        buf.extend(struct.pack("<i", target - (va + len(buf) + 4)))

    def jump(target: int) -> None:
        buf.append(0xE9)
        buf.extend(struct.pack("<i", target - (va + len(buf) + 4)))

    def jnz(label: str) -> None:
        buf.extend(b"\x0f\x85")
        fixups.append((len(buf), label))
        buf.extend(b"\x00" * 4)

    emit("9c60")                  # pushfd; pushad
    emit("8bce")                  # mov ecx, esi
    call(0x0045BD64)              # CGOGameBomber::IsTrapped()
    emit("85c0")                  # test eax, eax
    jnz("original")               # still trapped -> run original OnDie
    emit("6a00")                  # push 0
    emit("8d8ec42a0000")          # lea ecx, [esi+0x2AC4]
    call(0x0044B4D1)              # clear stale timer
    emit("619d")                  # popad; popfd
    jump(0x004689A5)              # skip OnDie

    labels["original"] = len(buf)
    emit("619d")                  # popad; popfd
    emit("8b068bceff90e0010000")  # mov eax, [esi]; mov ecx, esi; call [eax+0x1E0]
    jump(0x004689A5)

    for pos, name in fixups:
        struct.pack_into("<i", buf, pos, labels[name] - (pos + 4))

    assert len(buf) <= SLOT_SIZE
    return bytes(buf).ljust(SLOT_SIZE, b"\x00")


def patch_file(path: pathlib.Path, check_only: bool = False) -> None:
    data = bytearray(path.read_bytes())
    jmp_site = 0x0006899B  # VA 0x0046899B -> jmp 0x00B95B00
    expected_jmp = b"\xe9" + struct.pack("<i", HOOK_VA - (0x0046899B + 5))
    assert data[jmp_site : jmp_site + 5] == expected_jmp, "Unexpected jump at 0x46899B"

    cur = bytes(data[HOOK_FO : HOOK_FO + SLOT_SIZE])
    new = build_all_modes_guard()
    if cur == new:
        print(f"[OK] All-modes Ginseng stale-death guard already applied: {path}")
        return
    if cur != OLD_GUARD_14_15:
        raise RuntimeError(
            f"Unexpected bytes at 0x{HOOK_FO:X} (got {cur[:24].hex()})"
        )
    if check_only:
        raise SystemExit(1)
    data[HOOK_FO : HOOK_FO + SLOT_SIZE] = new
    path.write_bytes(bytes(data))
    print(f"[PATCHED] Applied all-modes Ginseng stale-death guard at 0x{HOOK_VA:X}: {path}")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("ca_exe", type=pathlib.Path)
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args()
    patch_file(args.ca_exe, check_only=args.check)


if __name__ == "__main__":
    main()
