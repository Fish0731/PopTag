"""Let registered medicine use the ordinary ground-item draw calls."""
import argparse
from pathlib import Path
import pefile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("client", type=Path)
    parser.add_argument("backup", type=Path)
    parser.add_argument("--install", action="store_true")
    args = parser.parse_args()
    original = args.client.read_bytes()
    image = pefile.PE(data=original, fast_load=True)
    assert image.OPTIONAL_HEADER.ImageBase == 0x400000
    patched = bytearray(original)
    # These gates depend on the old zombie-specific spawn's cached coordinates.
    # Medicine placed by the normal item handler already obeys the shared draw,
    # animation and pickup state, including removal once consumed.
    for address, before, branch in (
        (0x561da0, "3d8a000000750f8d8e3cab1f00e8de99eeff85c0740b", 20),
        (0x561f03, "3d8a000000750f8d8e3cab1f00e87b98eeff85c0740e", 20),
    ):
        offset = image.get_offset_from_rva(address - image.OPTIONAL_HEADER.ImageBase)
        expected = bytes.fromhex(before)
        replacement = expected[:branch] + b"\x90\x90"
        assert original[offset:offset + len(expected)] in (expected, replacement), hex(address)
        patched[offset:offset + len(expected)] = replacement
    if args.install and patched != original:
        args.backup.parent.mkdir(parents=True, exist_ok=True)
        with args.backup.open("xb") as backup:
            backup.write(original)
        args.client.write_bytes(patched)
        assert args.client.read_bytes() == patched
    print("Medicine draw gates verified:", "patch needed" if original != patched and not args.install else "ready")


if __name__ == "__main__":
    main()
