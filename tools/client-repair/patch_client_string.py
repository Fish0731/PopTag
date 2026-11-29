"""
补全并汉化 PopTag 客户端 zh-CN-ClientString.bin（优先 057 客户端，其次 314 客户端）。

安全规则：
1. 读取原始 zh-CN-ClientString.bin（u32 LE XML 字节长度 + gb18030 XML）。
2. 从 057 客户端 (Fx.idx -> ClientData/ClientString) 与 314 客户端 (FxDesktop.idx -> ClientData/ClientString) 提取词条。
3. 仅补全 CUR 缺失且 CA.exe .rdata 引用到的词条，及经过 printf 占位符序列严格校验的纯英文词条。
4. 先输出到 workspace build/zh-CN-ClientString.bin；仅当 --deploy 且 CA.exe 未运行时，备份 .bak 后覆写客户端文件。
"""
from __future__ import annotations

import argparse
import ctypes
import os
import re
import shutil
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from xml.sax.saxutils import escape

import pefile

TOOLS_DIR = Path(__file__).resolve().parent
PROJ_ROOT = TOOLS_DIR.parent
sys.path.insert(0, str(TOOLS_DIR))
import idd_codec  # noqa: E402

DEFAULT_CUR_BIN = Path(r"E:\单机\PopTag-2010-Local-v2026.11.24-drawfix\client\localization\zh-CN-ClientString.bin")
DEFAULT_CA_BAK = Path(r"E:\单机\PopTag-2010-Local-v2026.11.24-drawfix\CA.exe.bak")
DEFAULT_057_DIR = Path(r"E:\单机\泡泡堂\057客户端\泡泡堂")
DEFAULT_314_DIR = Path(r"E:\单机\泡泡堂\314客户端\泡泡堂")
DEFAULT_OUT_BIN = PROJ_ROOT / "build" / "zh-CN-ClientString.bin"

PRINTF_RE = re.compile(r"%%|%(?:[-+0 #]*\d*(?:\.\d+)?[hlL]*([diuoxXfFeEgGaAcspn]))")
CJK_RE = re.compile(r"[\u4e00-\u9fff]")
ASCII_WORD_RE = re.compile(r"[A-Za-z]{3,}")

# 2010 年端有而 057/314 老表尚未收录、经 CA.exe 反汇编核实 printf 占位符数量后手工补齐的中文词条
CURATED_KEYS: dict[str, tuple[str, list[str]]] = {
    "EquipIndividualItemNew": ("已装备新道具：%s", ["s"]),
    "EquipQuestItemNew": ("已装备任务道具：%s", ["s"]),
    "EquipQuestItemInstead": ("已将 [%s] 替换为 [%s]", ["s", "s"]),
    "InvalidLevelCreate": ("等级不符合要求，无法创建该模式房间。", []),
    "AIBattleQuestAlreadyComplete": ("您已完成该激战任务！", []),
    "AIBattleQuestCantHaveMoreGarlic": ("无法携带更多大蒜。", []),
    "AIBattleQuestRewardExpMsg": ("获得激战任务奖励经验 +%d", ["d"]),
    "AIBattleQuestRewardItemMsg": ("获得激战任务奖励道具：%s", ["s"]),
    "AIBattleQuestRewardLucciMsg": ("获得激战任务奖励金币 +%d", ["d"]),
}


def printf_signature(text: str) -> list[str]:
    sig: list[str] = []
    for m in PRINTF_RE.finditer(text):
        conv = m.group(1)
        if conv is not None:
            sig.append(conv)
    return sig


def load_xml_bin(raw: bytes) -> list[tuple[str, str, str]]:
    if len(raw) >= 4 and struct.unpack_from("<I", raw, 0)[0] == len(raw) - 4 and raw[4:5] == b"<":
        xml_bytes = raw[4:]
    else:
        lt = raw.find(b"<")
        xml_bytes = raw[lt:] if lt >= 0 else raw
    root = ET.fromstring(xml_bytes.decode("gb18030", "replace"))
    rows: list[tuple[str, str, str]] = []
    for el in root.findall("Elem"):
        lang = el.findtext("LangID") or "1033"
        k = el.findtext("key")
        s = el.findtext("string") or ""
        if k is not None:
            rows.append((lang, k, s))
    return rows


def load_idx_client_string(client_dir: Path, idx_name: str) -> dict[str, str]:
    idx = idd_codec.parse_idx(client_dir / idx_name)
    entry = idx.get("ClientData/ClientString")
    if entry is None:
        raise FileNotFoundError(f"ClientData/ClientString not found in {client_dir / idx_name}")
    raw = idd_codec.read_asset(Path(idx_name).stem, entry, client_dir)
    return {k: s for _, k, s in load_xml_bin(raw)}


def extract_ca_rdata_strings(ca_path: Path) -> set[str]:
    pe = pefile.PE(str(ca_path), fast_load=True)
    rdata_sec = None
    for s in pe.sections:
        name = s.Name.decode("ascii", "ignore").strip("\x00")
        if name == ".rdata":
            rdata_sec = s
            break
    if rdata_sec is None:
        return set()
    rdata = pe.get_data(rdata_sec.VirtualAddress, rdata_sec.SizeOfRawData)
    return {m.group(0).decode("ascii") for m in re.finditer(rb"[A-Za-z0-9_/\-\.]{4,80}(?=\x00)", rdata)}


def is_ca_running(ca_exe: Path) -> bool:
    if not ca_exe.exists():
        return False
    try:
        with ca_exe.open("r+b"):
            return False
    except OSError:
        return True


def build_xml_bytes(rows: list[tuple[str, str, str]]) -> bytes:
    parts = ["<DocumentElement>\r\n"]
    for lang, key, val in rows:
        parts.append("  <Elem>\r\n")
        parts.append(f"    <LangID>{escape(lang)}</LangID>\r\n")
        parts.append(f"    <key>{escape(key)}</key>\r\n")
        parts.append(f"    <string>{escape(val)}</string>\r\n")
        parts.append("  </Elem>\r\n")
    parts.append("</DocumentElement>\r\n")
    xml_text = "".join(parts)
    # 校验 XML 合法性与 gb18030 编码无损
    ET.fromstring(xml_text)
    return xml_text.encode("gb18030", "replace")


def merge_strings(
    cur_rows: list[tuple[str, str, str]],
    d057: dict[str, str],
    d314: dict[str, str],
    ca_keys: set[str],
) -> tuple[list[tuple[str, str, str]], dict[str, int]]:
    out_rows: list[tuple[str, str, str]] = []
    cur_map = {k: v for _, k, v in cur_rows}
    stats = {
        "orig_count": len(cur_rows),
        "translated_057": 0,
        "translated_314": 0,
        "skipped_printf": 0,
        "added_057": 0,
        "added_314": 0,
        "added_curated": 0,
    }

    # 1. 原表保留顺序：仅对纯英文条目用 057 -> 314 中文翻译覆盖（严格校验 printf 占位符）
    for lang, key, val in cur_rows:
        new_val = val
        if val.strip() and not CJK_RE.search(val) and ASCII_WORD_RE.search(val):
            orig_sig = printf_signature(val)
            cand = None
            src_tag = None
            if key in d057 and CJK_RE.search(d057[key]):
                cand = d057[key]
                src_tag = "057"
            elif key in d314 and CJK_RE.search(d314[key]):
                cand = d314[key]
                src_tag = "314"
            if cand is not None:
                if printf_signature(cand) == orig_sig:
                    new_val = cand
                    if src_tag == "057":
                        stats["translated_057"] += 1
                    else:
                        stats["translated_314"] += 1
                else:
                    stats["skipped_printf"] += 1
                    print(f"[SKIP printf mismatch] {key}: CUR={orig_sig} vs {src_tag}={printf_signature(cand)}")
        out_rows.append((lang, key, new_val))

    seen = {k for _, k, _ in out_rows}

    # 2. 补充 CA.exe .rdata 中引用到但 CUR 缺失的键（优先 057，其次 314）
    for k in sorted(ca_keys):
        if k in seen:
            continue
        if k in d057 and d057[k]:
            out_rows.append(("1033", k, d057[k]))
            seen.add(k)
            stats["added_057"] += 1
        elif k in d314 and d314[k]:
            out_rows.append(("1033", k, d314[k]))
            seen.add(k)
            stats["added_314"] += 1

    # 3. 补充经 CA.exe 核实过参数签名的 2010 缺失核心键
    for k, (txt, expected_sig) in CURATED_KEYS.items():
        if k in seen:
            continue
        assert printf_signature(txt) == expected_sig, f"Curated key signature error: {k}"
        out_rows.append(("1033", k, txt))
        seen.add(k)
        stats["added_curated"] += 1

    stats["final_count"] = len(out_rows)
    return out_rows, stats


def main() -> int:
    parser = argparse.ArgumentParser(description="Patch zh-CN-ClientString.bin using 057/314 assets")
    parser.add_argument("--cur", type=Path, default=DEFAULT_CUR_BIN)
    parser.add_argument("--ca-bak", type=Path, default=DEFAULT_CA_BAK)
    parser.add_argument("--dir057", type=Path, default=DEFAULT_057_DIR)
    parser.add_argument("--dir314", type=Path, default=DEFAULT_314_DIR)
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT_BIN)
    parser.add_argument("--deploy", action="store_true", help="Copy staged output to client dir if CA.exe is not running")
    args = parser.parse_args()

    cur_rows = load_xml_bin(args.cur.read_bytes())
    d057 = load_idx_client_string(args.dir057, "Fx.idx")
    d314 = load_idx_client_string(args.dir314, "FxDesktop.idx")
    ca_keys = extract_ca_rdata_strings(args.ca_bak)

    merged_rows, stats = merge_strings(cur_rows, d057, d314, ca_keys)
    xml_bytes = build_xml_bytes(merged_rows)
    out_bytes = struct.pack("<I", len(xml_bytes)) + xml_bytes

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_bytes(out_bytes)

    # 回读验证
    verify_raw = args.out.read_bytes()
    hdr_len = struct.unpack_from("<I", verify_raw, 0)[0]
    assert hdr_len == len(verify_raw) - 4, f"Header len mismatch: {hdr_len} vs {len(verify_raw) - 4}"
    verified_rows = load_xml_bin(verify_raw)
    assert len(verified_rows) == stats["final_count"], f"Row count mismatch: {len(verified_rows)} vs {stats['final_count']}"

    print("Merged zh-CN-ClientString.bin ->", args.out)
    for k, v in stats.items():
        print(f"  {k}: {v}")

    if args.deploy:
        if is_ca_running(args.cur.parent.parent / "CA.exe"):
            print("[WARN] CA.exe is running; skipped live deploy. Re-run with --deploy after closing CA.exe.")
            return 0
        bak = args.cur.with_name(args.cur.name + ".bak")
        if not bak.exists():
            shutil.copy2(args.cur, bak)
            print("Backed up original ->", bak)
        shutil.copy2(args.out, args.cur)
        print("Deployed ->", args.cur)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
