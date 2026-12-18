#!/usr/bin/env python3
"""Build localization/display-settings/DisplaySettings.dll (32-bit C++ Win32 PE DLL) using Zig / MinGW."""

from __future__ import annotations

import argparse
import os
import pathlib
import shutil
import struct
import subprocess
import sys


SRC_DIR = pathlib.Path(__file__).resolve().parent
SOURCES = [
    SRC_DIR / "DisplaySettings.cpp",
    SRC_DIR / "D3D9Pipeline.cpp",
    SRC_DIR / "PopTagUI.cpp",
]
DEF_FILE = SRC_DIR / "DisplaySettings.def"


def find_compiler() -> tuple[str, list[str]]:
    zig = shutil.which("zig")
    if not zig:
        local_app = os.environ.get("LOCALAPPDATA", "")
        if local_app:
            pkg_root = pathlib.Path(local_app) / "Microsoft" / "WinGet" / "Packages"
            for cand in pkg_root.glob("zig*/*/zig.exe"):
                zig = str(cand)
                break
    if zig:
        return "zig", [zig, "c++", "-target", "x86-windows-gnu"]

    mingw = shutil.which("i686-w64-mingw32-g++")
    if mingw:
        return "mingw", [mingw]

    raise RuntimeError("No 32-bit C++ compiler found (install `zig` via `winget install zig.zig` or i686-w64-mingw32-g++).")


def verify_pe_imports_exports(dll_path: pathlib.Path) -> None:
    b = dll_path.read_bytes()
    pe = struct.unpack_from("<I", b, 0x3C)[0]
    machine, nsec = struct.unpack_from("<HH", b, pe + 4)
    if machine != 0x014C:
        raise RuntimeError(f"Expected x86-32 DLL (0x014C), got 0x{machine:04X}")
    optsz = struct.unpack_from("<H", b, pe + 20)[0]
    exp_rva = struct.unpack_from("<I", b, pe + 24 + 96)[0]
    imp_rva = struct.unpack_from("<I", b, pe + 24 + 96 + 8)[0]
    secs = [struct.unpack_from("<IIII", b, pe + 24 + optsz + i * 40 + 8) for i in range(nsec)]

    def r2o(rva: int) -> int:
        for vsz, va, rsz, rp in secs:
            if va <= rva < va + max(vsz, rsz):
                return rp + (rva - va)
        raise RuntimeError(f"Unmapped RVA 0x{rva:X}")

    imports = []
    if imp_rva:
        o = r2o(imp_rva)
        while True:
            oft, ts, fwd, nr, ft = struct.unpack_from("<IIIII", b, o)
            if not nr:
                break
            no = r2o(nr)
            imports.append(b[no : b.find(b"\x00", no)].decode("ascii", "ignore"))
            o += 20

    exports = []
    if exp_rva:
        eo = r2o(exp_rva)
        n_names, eat, enpt = struct.unpack_from("<III", b, eo + 24)
        for r in struct.unpack_from(f"<{n_names}I", b, r2o(enpt)):
            no = r2o(r)
            exports.append(b[no : b.find(b"\x00", no)].decode("ascii", "ignore"))

    forbidden = [d for d in imports if "libgcc" in d.lower() or "libstdc++" in d.lower() or "winpthread" in d.lower()]
    if forbidden:
        raise RuntimeError(f"Unexpected external MinGW runtime dependency: {forbidden}")

    required = {"OnMainWindowCreated", "OpenSettingsDialog", "ApplyDisplayGeometry", "CalcViewport", "MapClientToLogical"}
    missing = required - set(exports)
    if missing:
        raise RuntimeError(f"Missing required exports: {sorted(missing)}")

    print(f"Verified PE32 DLL: {dll_path} ({len(b)} bytes)")
    print(f"  Imports: {imports}")
    print(f"  Exports: {[e for e in exports if '@' not in e]}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Build 32-bit C++ DisplaySettings.dll")
    parser.add_argument("out", type=pathlib.Path, help="Output DLL path")
    args = parser.parse_args()

    kind, base_cmd = find_compiler()
    args.out.parent.mkdir(parents=True, exist_ok=True)

    cmd = [
        *base_cmd,
        "-shared",
        "-std=c++17",
        "-O2",
        "-s",
        "-fno-exceptions",
        "-fno-rtti",
        "-Wall",
        "-Wextra",
        *[str(s) for s in SOURCES],
        str(DEF_FILE),
        "-o",
        str(args.out),
        "-luser32",
        "-lgdi32",
        "-lkernel32",
    ]
    if kind == "mingw":
        cmd.extend(["-static-libgcc", "-static-libstdc++"])

    print("Running:", " ".join(cmd))
    res = subprocess.run(cmd, check=False)
    if res.returncode != 0:
        return res.returncode

    verify_pe_imports_exports(args.out)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
