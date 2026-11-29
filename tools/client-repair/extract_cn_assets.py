"""
按「优先 057 国服 -> 2010 客户端 -> 314 国服补缺」提取经典国服角色立绘、314 独占角色预览图与原生 UI 徽章到 resources/gm/assets/。
"""
from __future__ import annotations

import json
import sys
from pathlib import Path
from PIL import Image

TOOLS_DIR = Path(__file__).resolve().parent
PROJ_ROOT = TOOLS_DIR.parent
sys.path.insert(0, str(TOOLS_DIR))
import idd_codec  # noqa: E402

C057 = Path(r"E:\单机\泡泡堂\057客户端\泡泡堂")
C2010 = Path(r"E:\单机\PopTag-2010-Local-v2026.11.24-drawfix\client")
C314 = Path(r"E:\单机\泡泡堂\314客户端\泡泡堂")

OUT_CHARS = PROJ_ROOT / "resources" / "gm" / "assets" / "chars"
OUT_ASSETS = PROJ_ROOT / "resources" / "gm" / "assets"

CHAR_IDS = [
    0, 1, 2, 3, 4, 5, 6, 7,
    8, 9, 10, 11, 12, 14, 15, 16,
    17, 18, 19, 25, 26, 27, 28, 29, 30, 31,
]


def load_idx(client_dir: Path, idx_name: str):
    p = client_dir / idx_name
    return (p.stem, idd_codec.parse_idx(p)) if p.exists() else (None, {})


def decode_entry_image(client_dir: Path, pack_stem: str, entry: dict) -> Image.Image | None:
    raw = idd_codec.read_asset(pack_stem, entry, client_dir)
    if not raw:
        return None
    try:
        res = idd_codec.frame_from_sprite(raw, 0)
        return res[0] if isinstance(res, tuple) else res
    except Exception:
        return None


def save_icon_from_sources(sources: list[tuple[str, Path, str, dict, str]], dst: Path) -> str | None:
    for src_tag, cdir, stem, idx, key in sources:
        if key in idx:
            img = decode_entry_image(cdir, stem, idx[key])
            if img is not None:
                dst.parent.mkdir(parents=True, exist_ok=True)
                img.save(dst, format="PNG")
                return f"{src_tag}:{key}"
    return None


def main() -> int:
    OUT_CHARS.mkdir(parents=True, exist_ok=True)

    s057_fx, idx057_fx = load_idx(C057, "Fx.idx")
    s057_ct, idx057_ct = load_idx(C057, "CharTE.idx")
    s2010_fx, idx2010_fx = load_idx(C2010, "fx.idx")
    s2010_ct, idx2010_ct = load_idx(C2010, "CharTE.idx")
    s314_dt, idx314_dt = load_idx(C314, "FxDesktop.idx")
    s314_ch, idx314_ch = load_idx(C314, "FxCharacter.idx")
    s314_ct, idx314_ct = load_idx(C314, "CharTE.idx")

    manifest: dict[str, dict] = {}
    for cid in CHAR_IDS:
        sel_key = f"Etc/SelChara{cid:02d}"
        candidates: list[tuple[str, Path, str, dict, str]] = [
            ("057", C057, s057_fx, idx057_fx, sel_key),
            ("2010", C2010, s2010_fx, idx2010_fx, sel_key),
            ("314", C314, s314_dt, idx314_dt, sel_key),
        ]
        # 没有 SelChara30/31（布朗熊 C23 / 可妮兔 C24），优先取游戏内头像或走路正面图
        if cid == 30:
            candidates.extend([
                ("2010", C2010, s2010_fx, idx2010_fx, "Character/C23-Portrait_ALayerStatic"),
                ("2010", C2010, s2010_fx, idx2010_fx, "Character/C23-WalkDown_ALayerStatic"),
                ("314", C314, s314_ch, idx314_ch, "Character/C23-Portrait_ALayerStatic"),
            ])
        elif cid == 31:
            candidates.extend([
                ("2010", C2010, s2010_fx, idx2010_fx, "Character/C24-Portrait_ALayerStatic"),
                ("2010", C2010, s2010_fx, idx2010_fx, "Character/C24-WalkDown_ALayerStatic"),
                ("314", C314, s314_ch, idx314_ch, "Character/C24-Portrait_ALayerStatic"),
            ])

        out_path = OUT_CHARS / f"char_{cid:02d}.png"
        used = save_icon_from_sources(candidates, out_path)
        assert used is not None, f"Failed to extract portrait for char {cid}"
        manifest[f"{cid:02d}"] = {"file": out_path.name, "source": used, "bytes": out_path.stat().st_size}

    # 提取 314 客户端经典独占角色（海盗船长 C14 / 圣诞老人 C15）供角色馆对比展示
    for name, ccode in [("char_pirate_314.png", "C14"), ("char_santa_314.png", "C15")]:
        cands = [
            ("314", C314, s314_ch, idx314_ch, f"Character/{ccode}-Portrait_ALayerStatic"),
            ("314", C314, s314_ch, idx314_ch, f"Character/{ccode}-WalkDown_ALayerStatic"),
        ]
        out_path = OUT_CHARS / name
        used = save_icon_from_sources(cands, out_path)
        assert used is not None, f"Failed to extract 314 showcase {name}"
        manifest[name] = {"file": name, "source": used, "bytes": out_path.stat().st_size}

    # 额外提取 057 怀旧任务/商城徽章图标到 resources/gm/assets/
    extras = [
        ("bt_quest.png", [("057", C057, s057_fx, idx057_fx, "GlobalUI/BtQuest"), ("2010", C2010, s2010_fx, idx2010_fx, "GlobalUI/BtQuest")]),
        ("super_icon_dao.png", [("057", C057, s057_ct, idx057_ct, "Icon/SuperDao"), ("2010", C2010, s2010_ct, idx2010_ct, "Icon/SuperDao")]),
        ("super_icon_dizni.png", [("057", C057, s057_ct, idx057_ct, "Icon/SuperDizni"), ("2010", C2010, s2010_ct, idx2010_ct, "Icon/SuperDizni")]),
        ("super_icon_uni.png", [("057", C057, s057_ct, idx057_ct, "Icon/SuperUni"), ("2010", C2010, s2010_ct, idx2010_ct, "Icon/SuperUni")]),
    ]
    for fname, cands in extras:
        out_p = OUT_ASSETS / fname
        used = save_icon_from_sources(cands, out_p)
        if used:
            manifest[fname] = {"file": fname, "source": used, "bytes": out_p.stat().st_size}

    (OUT_CHARS / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Extracted {len(CHAR_IDS)} playable characters + 2 showcase + UI badges -> {OUT_CHARS}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
