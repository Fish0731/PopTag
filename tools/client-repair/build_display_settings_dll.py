#!/usr/bin/env python3
"""Wrapper delegating DisplaySettings.dll build to the 32-bit C++ project in display-settings/."""

from __future__ import annotations

import pathlib
import runpy
import sys


def main() -> int:
    target = pathlib.Path(__file__).resolve().parent / "display-settings" / "build_display_settings.py"
    sys.argv[0] = str(target)
    runpy.run_path(str(target), run_name="__main__")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
