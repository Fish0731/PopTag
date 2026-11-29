"""
从本地 057 国服 / 2010 客户端导出原版局内道具像素图与经典按钮图标到 resources/gm/assets/ui/，
供登录器界面与悬浮条零 Emoji 展示使用。
"""
from __future__ import annotations

import sys
from pathlib import Path
from PIL import Image

TOOLS_DIR = Path(__file__).resolve().parent
PROJ_ROOT = TOOLS_DIR.parent
sys.path.insert(0, str(TOOLS_DIR))
import idd_codec  # noqa: E402

C057 = Path(r"E:\单机\泡泡堂\057客户端\泡泡堂")
C2010 = Path(r"E:\单机\PopTag-2010-Local-v2026.11.24-drawfix\client")
OUT_UI = PROJ_ROOT / "resources" / "gm" / "assets" / "ui"


def load_idx(client_dir: Path, idx_name: str):
    p = client_dir / idx_name
    return (p.stem, idd_codec.parse_idx(p)) if p.exists() else (None, {})


def extract_sprite(sources: list[tuple[Path, str, dict, str]], frame_idx: int = 0) -> Image.Image | None:
    for cdir, stem, idx, key in sources:
        if key not in idx:
            continue
        raw = idd_codec.read_asset(stem, idx[key], cdir)
        if not raw:
            continue
        try:
            res = idd_codec.frame_from_sprite(raw, frame_idx)
            im = res[0] if isinstance(res, tuple) else res
            if im is not None:
                return im
        except Exception:
            continue
    return None


def main() -> int:
    OUT_UI.mkdir(parents=True, exist_ok=True)
    s057, idx057 = load_idx(C057, "Fx.idx")
    s2010, idx2010 = load_idx(C2010, "fx.idx")

    # (out_filename, key_in_idx, prefer_057, frame_idx)
    specs = [
        # Drop items (10 authentic ItemAttr icons)
        ("item_bomb.png",      "Item/Bomb",          True, 0),
        ("item_potion.png",    "Item/Potion",        True, 0),
        ("item_roller.png",    "Item/Roller",        True, 0),
        ("item_shoe.png",      "Item/Shoe",          True, 0),
        ("item_glove.png",     "Item/Punch",         True, 0),
        ("item_maxpower.png",  "Item/MaxPower",      True, 0),
        ("item_superman.png",  "Item/SuperMan",      True, 0),
        ("item_ufo.png",       "Item/Airship",       True, 0),
        ("item_tank.png",      "Item/Tank",          True, 0),
        ("item_gold5000.png",  "Item/CoinPocketGold", True, 0),

        # Status / tool icons
        ("item_needle.png",    "Item/Niddle",        True, 0),
        ("item_shield.png",    "Item/Shield",        True, 0),
        ("item_hollow.png",    "Item/Hollow",        True, 0),
        ("item_devil.png",     "Item/RedDevil",      True, 0),
        ("item_dart.png",      "Item/Dart",          True, 0),
        ("item_spring.png",    "Item/Spring",        True, 0),
        ("item_luccibag.png",  "Item/LucciBag",      True, 0),
        ("item_bag.png",       "Item/ItemBag2",      True, 0),
        ("item_monster.png",   "Item/Octopus0",      True, 0),
        ("item_timestop.png",  "Item/ItemTimeStop",  True, 0),
        ("item_level.png",     "Item/LevelIcon001",  True, 0),
        ("item_gift.png",      "Item/Present",       True, 0),

        # Authentic GlobalUI / Shop buttons (from 057 first)
        ("bt_shop.png",        "GlobalUI/BtShop",    True, 0),
        ("bt_quest.png",       "GlobalUI/BtQuest",   True, 0),
        ("bt_myitem.png",      "GlobalUI/BtMyitem",  True, 0),
        ("bt_myinfo.png",      "GlobalUI/BtMyInfo",  True, 0),
        ("bt_lobby.png",       "GlobalUI/BtLobby",   True, 0),
        ("bt_exit.png",        "GlobalUI/BtExit",    True, 0),
        ("bt_buy.png",         "Shop/S_BtBuy",       True, 0),
        ("bt_logok.png",       "LoginStage/LO_BtLogOk", True, 0),
    ]

    extracted = 0
    for fname, key, prefer_057, frame_idx in specs:
        order = (
            [(C057, s057, idx057, key), (C2010, s2010, idx2010, key)]
            if prefer_057
            else [(C2010, s2010, idx2010, key), (C057, s057, idx057, key)]
        )
        im = extract_sprite(order, frame_idx)
        assert im is not None, f"Failed to extract {fname} ({key})"
        out_p = OUT_UI / fname
        im.save(out_p, format="PNG")
        extracted += 1

    print(f"Extracted {extracted} UI/item sprites -> {OUT_UI}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
