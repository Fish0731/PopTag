"""
Reusable PopTag 2010 client archive (.idx / .idd) & sprite/table codec.
Verified against local client: E:\单机\PopTag-2010-Local-v2026.11.24-drawfix\client
Supports:
  - fx.idx / CharTE.idx / EmoTE.idx 4-byte XOR-CBC index parsing
  - decrypt_idd_file() for Attr/*, Map/*, ObjectTable/* (0x9c6c95ce polynomial CBC)
  - RGB565 RLE, 0xc0 24-bit BGR RLE, and 0xc1 BGR24 + RLE alpha sprite decoding
"""
from __future__ import annotations
import pathlib, struct
import numpy as np
from PIL import Image

DEFAULT_CLIENT = pathlib.Path(r'E:\单机\PopTag-2010-Local-v2026.11.24-drawfix\client')


def parse_idx_raw(idx_path: pathlib.Path) -> tuple[int, int, list[tuple[bytes, int, int, int, int]]]:
    """Lossless parser returning (magic, f1, [(raw_name_bytes, off, size, flags, crc), ...])."""
    b = idx_path.read_bytes()
    magic, f1, count1, f3 = struct.unpack_from('<4I', b, 0)
    true_count = count1 ^ f1
    nlen = true_count ^ f3
    entries: list[tuple[bytes, int, int, int, int]] = []
    pos = 16
    prev = struct.pack('<I', nlen)
    for i in range(true_count):
        if nlen <= 0 or nlen > 512 or pos + nlen + 16 > len(b):
            raise ValueError(
                f"Truncated or corrupt idx {idx_path.name} at entry {i}/{true_count}: "
                f"nlen={nlen}, pos={pos}, size={len(b)}"
            )
        raw_name = b[pos:pos + nlen]
        pos += nlen
        pl_name = bytearray(nlen)
        for j in range(nlen):
            pl_name[j] = raw_name[j] ^ (prev[j] if j < 4 else pl_name[j - 4])
        prev = bytes(pl_name[-4:]) if nlen >= 4 else (prev[nlen:] + bytes(pl_name))
        vals = []
        for _ in range(4):
            chunk = b[pos:pos + 4]
            pos += 4
            pl = bytes(chunk[j] ^ prev[j] for j in range(4))
            vals.append(struct.unpack('<I', pl)[0])
            prev = pl
        entries.append((bytes(pl_name), vals[0], vals[1], vals[2], vals[3]))
        if i + 1 < true_count:
            if pos + 4 > len(b):
                raise ValueError(
                    f"Truncated idx {idx_path.name} reading next nlen after entry {i}/{true_count}"
                )
            chunk = b[pos:pos + 4]
            pos += 4
            pl = bytes(chunk[j] ^ prev[j] for j in range(4))
            nlen = struct.unpack('<I', pl)[0]
            prev = pl
    if len(entries) != true_count:
        raise ValueError(f"idx {idx_path.name} entry count mismatch: got {len(entries)}, expected {true_count}")
    return magic, f1, entries


def parse_idx(idx_path: pathlib.Path) -> dict[str, dict]:
    _magic, _f1, raw_entries = parse_idx_raw(idx_path)
    entries: dict[str, dict] = {}
    for raw_name, off, size, flags, crc in raw_entries:
        name = raw_name.decode('cp949', 'replace')
        entries[name] = {'off': off, 'size': size, 'flags': flags, 'crc': crc}
    return entries


def write_idx(entries: list[tuple[bytes | str, int, int, int, int]], magic: int, f1: int = 15) -> bytes:
    """Exact inverse of CA.exe 0x007686c0 .idx reader (byte-for-byte verified on fx/CharTE/EmoTE)."""
    norm: list[tuple[bytes, int, int, int, int]] = []
    for name, off, size, flags, crc in entries:
        nb = name if isinstance(name, (bytes, bytearray)) else name.encode('cp949')
        if len(nb) == 0 or len(nb) >= 128:
            raise ValueError(f'Invalid idx name length {len(nb)}: {nb!r}')
        norm.append((bytes(nb), off, size, flags, crc))
    # Sort case-insensitively (matches CA.exe original ordering)
    norm.sort(key=lambda r: r[0].lower())
    n = len(norm)
    nlen0 = len(norm[0][0])
    out = bytearray(struct.pack('<4I', magic & 0xffffffff, f1 & 0xffffffff, (n ^ f1) & 0xffffffff, (n ^ nlen0) & 0xffffffff))
    prev = struct.pack('<I', nlen0)
    for i, (nb, off, size, flags, crc) in enumerate(norm):
        nlen = len(nb)
        enc = bytearray(nlen)
        for j in range(nlen):
            enc[j] = nb[j] ^ (prev[j] if j < 4 else nb[j - 4])
        out.extend(enc)
        prev = nb[-4:] if nlen >= 4 else (prev[nlen:] + nb)
        for v in (off, size, flags, crc):
            pl = struct.pack('<I', v & 0xffffffff)
            out.extend(bytes(pl[j] ^ prev[j] for j in range(4)))
            prev = pl
        if i + 1 < n:
            nxt = struct.pack('<I', len(norm[i + 1][0]))
            out.extend(bytes(nxt[j] ^ prev[j] for j in range(4)))
            prev = nxt
    return bytes(out)


def decrypt_idd(cipher: bytes, key: int) -> bytes:
    """Exact mirror of CA.exe 0x00766fe3 including trailing 1..3 bytes XORed with last plaintext dword."""
    n = len(cipher) // 4
    rem = len(cipher) % 4
    out = bytearray(len(cipher))
    if n > 0:
        p0 = (struct.unpack_from('<I', cipher, 0)[0] ^ key ^ 0x9c6c95ce) & 0xffffffff
        struct.pack_into('<I', out, 0, p0)
        prev = p0
        for i in range(1, n):
            ci = struct.unpack_from('<I', cipher, i * 4)[0]
            esi = (i + 0x3c6) & 0xffffffff
            ebp = (((((esi + 0x41e) & 0xffffffff) * esi) & 0xffffffff) * i & 0xffffffff) * i & 0xffffffff
            ebp = (ebp ^ ci ^ prev ^ 0x9c6c95ce) & 0xffffffff
            struct.pack_into('<I', out, i * 4, ebp)
            prev = ebp
    else:
        prev = key
    for k in range(rem):
        out[n * 4 + k] = cipher[n * 4 + k] ^ ((prev >> (8 * k)) & 0xff)
    return bytes(out)


def _build_idd_crc_table() -> tuple[int, ...]:
    poly = 0x04C11DB7
    tbl = []
    for i in range(256):
        c = i << 24
        for _ in range(8):
            c = (((c << 1) ^ poly) & 0xFFFFFFFF) if (c & 0x80000000) else ((c << 1) & 0xFFFFFFFF)
        tbl.append(c)
    return tuple(tbl)


_IDD_CRC_TABLE = _build_idd_crc_table()


def compute_idd_crc(key: int, plain: bytes) -> int:
    """Exact mirror of CA.exe 0x0075d3a0 / 0x0075d440 (MSB-first CRC32 poly 0x04C11DB7 seeded with entry.flags)."""
    crc = key & 0xFFFFFFFF
    tbl = _IDD_CRC_TABLE
    for b in plain:
        crc = (((crc << 8) & 0xFFFFFFFF) ^ tbl[((crc >> 24) ^ b) & 0xFF]) & 0xFFFFFFFF
    return crc


def encrypt_idd(plain: bytes, key: int) -> bytes:
    """Exact inverse of decrypt_idd() including trailing 1..3 bytes."""
    n = len(plain) // 4
    rem = len(plain) % 4
    out = bytearray(len(plain))
    if n > 0:
        p0 = struct.unpack_from('<I', plain, 0)[0]
        c0 = (p0 ^ key ^ 0x9c6c95ce) & 0xffffffff
        struct.pack_into('<I', out, 0, c0)
        prev = p0
        for i in range(1, n):
            pi = struct.unpack_from('<I', plain, i * 4)[0]
            esi = (i + 0x3c6) & 0xffffffff
            ebp = (((((esi + 0x41e) & 0xffffffff) * esi) & 0xffffffff) * i & 0xffffffff) * i & 0xffffffff
            ci = (pi ^ ebp ^ prev ^ 0x9c6c95ce) & 0xffffffff
            struct.pack_into('<I', out, i * 4, ci)
            prev = pi
    else:
        prev = key
    for k in range(rem):
        out[n * 4 + k] = plain[n * 4 + k] ^ ((prev >> (8 * k)) & 0xff)
    return bytes(out)


def _encode_rle_alpha(alpha_bytes: bytes) -> bytes:
    out = bytearray()
    n = len(alpha_bytes)
    i = 0
    while i < n:
        v = alpha_bytes[i]
        if v == 0:
            j = i + 1
            while j < n and alpha_bytes[j] == 0 and (j - i) < 63:
                j += 1
            out.append(0x80 | (j - i))
            i = j
        else:
            j = i + 1
            while j < n and alpha_bytes[j] == v and (j - i) < 63:
                j += 1
            if j - i >= 3:
                out.append(0x40 | (j - i))
                out.append(v)
                i = j
            else:
                # literal run
                lit_start = i
                i += 1
                while i < n and (i - lit_start) < 63:
                    if alpha_bytes[i] == 0:
                        break
                    if i + 2 < n and alpha_bytes[i] == alpha_bytes[i + 1] == alpha_bytes[i + 2]:
                        break
                    i += 1
                cnt = i - lit_start
                out.append(cnt)
                out.extend(alpha_bytes[lit_start:i])
    return bytes(out)


def encode_page_c1(img: Image.Image) -> bytes:
    """Encodes an RGBA PIL image as 0xC1 (BGR24 RLE + Alpha RLE) page compatible with CA.exe & decode_page()."""
    rgba = np.asarray(img.convert('RGBA'), dtype=np.uint8)
    h, w, _ = rgba.shape
    flat = rgba.reshape((-1, 4))
    rgb_body = bytearray()
    n = flat.shape[0]
    i = 0
    while i < n:
        if flat[i, 3] == 0:
            j = i + 1
            while j < n and flat[j, 3] == 0 and (j - i) < 63:
                j += 1
            rgb_body.append(0x80 | (j - i))
            i = j
        else:
            r, g, b = int(flat[i, 0]), int(flat[i, 1]), int(flat[i, 2])
            j = i + 1
            while j < n and flat[j, 3] != 0 and flat[j, 0] == r and flat[j, 1] == g and flat[j, 2] == b and (j - i) < 63:
                j += 1
            if j - i >= 2:
                rgb_body.append(0x40 | (j - i))
                rgb_body.extend((b, g, r))
                i = j
            else:
                lit_start = i
                i += 1
                while i < n and (i - lit_start) < 63:
                    if flat[i, 3] == 0:
                        break
                    if i + 1 < n and flat[i + 1, 3] != 0 and flat[i, 0] == flat[i + 1, 0] and flat[i, 1] == flat[i + 1, 1] and flat[i, 2] == flat[i + 1, 2]:
                        break
                    i += 1
                cnt = i - lit_start
                rgb_body.append(cnt)
                for k in range(lit_start, i):
                    rgb_body.extend((int(flat[k, 2]), int(flat[k, 1]), int(flat[k, 0])))
    alpha_body = _encode_rle_alpha(flat[:, 3].tobytes())
    aoff = 5 + len(rgb_body)
    return b'\xc1' + struct.pack('<I', aoff) + bytes(rgb_body) + alpha_body


def encode_page_c0(img: Image.Image) -> bytes:
    """
    Encodes an RGBA PIL image as CA.exe-native 0xC0 (BGR24 RLE with 1-bit transparency via 0x80|n skip).
    Matches CA.exe 0x0076c433..0x0076c59b strictly:
      - 1-byte header (0xC0), NO 4-byte alpha offset.
      - Every RLE run stops at scanline boundary `w` (CA.exe checks exact `x == w` to advance `y`).
    """
    rgba = np.asarray(img.convert('RGBA'), dtype=np.uint8)
    h, w, _ = rgba.shape
    out = bytearray(b'\xc0')
    for y in range(h):
        row = rgba[y]
        x = 0
        while x < w:
            rem = w - x
            if row[x, 3] < 128:
                run = 1
                max_run = min(rem, 63)
                while run < max_run and row[x + run, 3] < 128:
                    run += 1
                out.append(0x80 | run)
                x += run
            else:
                r, g, b = int(row[x, 0]), int(row[x, 1]), int(row[x, 2])
                run = 1
                max_run = min(rem, 63)
                while (
                    run < max_run
                    and row[x + run, 3] >= 128
                    and row[x + run, 0] == r
                    and row[x + run, 1] == g
                    and row[x + run, 2] == b
                ):
                    run += 1
                if run >= 2:
                    out.append(0x40 | run)
                    out.extend((b, g, r))
                    x += run
                else:
                    lit_start = x
                    x += 1
                    limit = min(w, lit_start + 63)
                    while x < limit:
                        if row[x, 3] < 128:
                            break
                        if (
                            x + 1 < limit
                            and row[x + 1, 3] >= 128
                            and row[x, 0] == row[x + 1, 0]
                            and row[x, 1] == row[x + 1, 1]
                            and row[x, 2] == row[x + 1, 2]
                        ):
                            break
                        x += 1
                    cnt = x - lit_start
                    out.append(cnt)
                    for k in range(lit_start, x):
                        out.extend((int(row[k, 2]), int(row[k, 1]), int(row[k, 0])))
    return bytes(out)


def verify_page_c0_strict(raw: bytes, w: int, h: int) -> None:
    """Exact simulator of CA.exe 0x0076c450..0x0076c59b verifying 0xC0 header & strict scanline alignment."""
    assert raw and raw[0] == 0xc0, f'Expected 0xC0 header, got {raw[:1]!r}'
    p = 1
    x = 0
    y = 0
    nbytes = len(raw)
    while y < h:
        assert p < nbytes, f'Unexpected EOF at y={y}/{h}, x={x}/{w}'
        op = raw[p]; p += 1
        cnt = op & 0x3f
        assert cnt > 0, f'Zero-length RLE op 0x{op:02x} at y={y}, x={x}'
        if op & 0x80:
            x += cnt
        elif op & 0x40:
            p += 3
            assert p <= nbytes, f'Truncated repeat BGR at y={y}, x={x}'
            x += cnt
        else:
            p += cnt * 3
            assert p <= nbytes, f'Truncated literal BGR at y={y}, x={x}'
            x += cnt
        assert x <= w, f'RLE run crossed scanline width: y={y}, x={x} > w={w}'
        if x == w:
            y += 1
            x = 0
    assert p == nbytes and x == 0 and y == h, f'Trailing bytes or mismatch: p={p}/{nbytes}, y={y}/{h}, x={x}'


def convert_ver2_c1_to_c0(raw: bytes) -> tuple[bytes, bool]:
    """Converts any 0xC1 alpha pages inside a ver=2 sprite to CA.exe-safe row-aligned 0xC0 pages."""
    if len(raw) < 16:
        return raw, False
    nf, ver, npg, fl = struct.unpack_from('<4I', raw, 0)
    if ver != 2 or not (1 <= nf <= 2000 and 1 <= npg <= 2000):
        return raw, False
    dims = [struct.unpack_from('<2I', raw, 16 + 8 * j) for j in range(npg)]
    meta_start = 16 + 8 * npg
    meta_end = meta_start + 48 * nf
    pos = meta_end
    pages_raw: list[bytes] = []
    has_c1 = False
    for j in range(npg):
        if pos + 4 > len(raw):
            return raw, False
        pgsz = struct.unpack_from('<I', raw, pos)[0]; pos += 4
        pg = raw[pos:pos + pgsz]; pos += pgsz
        if pg and pg[0] == 0xc1:
            has_c1 = True
        pages_raw.append(pg)
    if not has_c1:
        return raw, False
    out = bytearray(struct.pack('<4I', nf, 2, npg, 0))
    for h, w in dims:
        out.extend(struct.pack('<2I', h, w))
    out.extend(raw[meta_start:meta_end])
    for (h, w), pg in zip(dims, pages_raw):
        if pg and pg[0] == 0xc1:
            im = decode_page(pg, w, h)
            pg_c0 = encode_page_c0(im)
            verify_page_c0_strict(pg_c0, w, h)
            out.extend(struct.pack('<I', len(pg_c0)))
            out.extend(pg_c0)
        else:
            out.extend(struct.pack('<I', len(pg)))
            out.extend(pg)
    return bytes(out), True


def encode_sprite_ver2(
    pages: list[Image.Image],
    metas: list[tuple[int, ...]],
    flags: int = 0,
) -> bytes:
    """Encodes a ver=2 multi-frame sprite using CA.exe-native row-aligned 0xC0 pages."""
    nf = len(metas)
    npg = len(pages)
    out = bytearray(struct.pack('<4I', nf, 2, npg, flags))
    for im in pages:
        w, h = im.size
        out.extend(struct.pack('<2I', h, w))
    for meta in metas:
        assert len(meta) == 12
        out.extend(struct.pack('<12i', *meta))
    for im in pages:
        w, h = im.size
        pg = encode_page_c0(im)
        verify_page_c0_strict(pg, w, h)
        out.extend(struct.pack('<I', len(pg)))
        out.extend(pg)
    return bytes(out)


def read_asset(pack: str, entry: dict, client_dir: pathlib.Path = DEFAULT_CLIENT) -> bytes:
    with (client_dir / f'{pack}.idd').open('rb') as f:
        f.seek(entry['off'])
        return f.read(entry['size'])


def _alpha_page(raw: bytes, count: int) -> bytes:
    pos = 0
    out = bytearray()
    while len(out) < count and pos < len(raw):
        op = raw[pos]; pos += 1
        n = max(op & 63, 1)
        if op & 128:
            out.extend(bytes(n))
        elif op & 64:
            val = raw[pos]; pos += 1
            out.extend(bytes([val]) * n)
        else:
            out.extend(raw[pos:pos + n]); pos += n
    return bytes(out[:count])


def decode_page(raw: bytes, w: int, h: int) -> Image.Image:
    total = w * h
    rgba = np.zeros((total, 4), dtype=np.uint8)
    if raw and raw[0] == 0xc1:
        aoff = struct.unpack_from('<I', raw, 1)[0]
        img = decode_page(b'\xc0' + raw[5:aoff], w, h)
        img.putalpha(Image.frombytes('L', (w, h), _alpha_page(raw[aoff:], total)))
        return img
    is_bgr24 = bool(raw and raw[0] == 0xc0)
    data = raw[1:] if is_bgr24 else raw
    pos = 0
    out_i = 0
    while out_i < total and pos < len(data):
        op = data[pos]; pos += 1
        n = (op & 63) or 1
        if op & 128:
            out_i += n
        elif op & 64:
            end = min(out_i + n, total)
            if is_bgr24:
                b, g, r = data[pos], data[pos + 1], data[pos + 2]; pos += 3
            else:
                val = struct.unpack_from('<H', data, pos)[0]; pos += 2
                r = ((val >> 11) & 31) * 255 // 31
                g = ((val >> 5) & 63) * 255 // 63
                b = (val & 31) * 255 // 31
            rgba[out_i:end] = (r, g, b, 255)
            out_i = end
        else:
            end = min(out_i + n, total)
            cnt = end - out_i
            if is_bgr24:
                arr = np.frombuffer(data, dtype=np.uint8, count=cnt * 3, offset=pos).reshape((cnt, 3))
                pos += n * 3
                rgba[out_i:end, 0] = arr[:, 2]
                rgba[out_i:end, 1] = arr[:, 1]
                rgba[out_i:end, 2] = arr[:, 0]
                rgba[out_i:end, 3] = 255
            else:
                pix = np.frombuffer(data, dtype='<u2', count=cnt, offset=pos)
                pos += n * 2
                rgba[out_i:end, 0] = ((pix >> 11) & 31) * 255 // 31
                rgba[out_i:end, 1] = ((pix >> 5) & 63) * 255 // 63
                rgba[out_i:end, 2] = (pix & 31) * 255 // 31
                rgba[out_i:end, 3] = 255
            out_i = end
    return Image.fromarray(rgba.reshape((h, w, 4)), 'RGBA')


def frame_from_sprite(raw: bytes, frame: int = 0) -> tuple[Image.Image, tuple[int, ...]]:
    nf, _ver, npages, _flags = struct.unpack_from('<4I', raw)
    dims = [struct.unpack_from('<2I', raw, 16 + 8 * j) for j in range(npages)]
    meta = struct.unpack_from('<12i', raw, 16 + 8 * npages + 48 * min(frame, nf - 1))
    pos = 16 + 8 * npages + 48 * nf
    for j, (h, w) in enumerate(dims):
        size = struct.unpack_from('<I', raw, pos)[0]; pos += 4
        if j == meta[3]:
            return decode_page(raw[pos:pos + size], w, h).crop(meta[4:8]), meta
        pos += size
    raise ValueError('Sprite frame page missing')


def tint_adjust(im: Image.Image, target_rgb: tuple[int, int, int] = (235, 58, 52)) -> Image.Image:
    arr = np.asarray(im).astype(np.float32)
    lum = (0.299 * arr[:, :, 0] + 0.587 * arr[:, :, 1] + 0.114 * arr[:, :, 2]) / 255.0
    out = arr.copy()
    for c in range(3):
        out[:, :, c] = np.clip(lum * target_rgb[c] * 1.45, 0, 255)
    return Image.fromarray(out.astype(np.uint8), 'RGBA')
