"""
生成服务端覆盖客户端 CStringTable 的真汉化词表 `resources/localization/zh-CN.tsv`
(经 FirstInfoInit -> LocalSystemText -> csysstr.ssd 推送至客户端 0x00993e50，生效于所有弹窗与原生任务文本)。

安全规则：
1. 若 `server/classes/localization/zh-CN.tsv.orig` 尚不存在，自动备份原版为 `.orig`。
2. 始终以 `.orig` 为基底保留全部原有词条，保证脚本可重复幂等执行。
3. 扫描 2010 `fx.idd::ClientData/ClientString` 全部英文残留条目，优先用 `057` 其次 `314` 客户端国服翻译（带严格 printf 占位符校验）覆盖。
4. 显式补齐 `EquipIndividualItemNew`、`RecommendLowWinRateChannel` 等 2010 缺键与 `Quest/cWelcomeToBnB` 全部 38 条原生任务台词。
"""
from __future__ import annotations

import pefile
import re
import shutil
import struct
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
PROJ_ROOT = TOOLS_DIR.parent
sys.path.insert(0, str(TOOLS_DIR))
import idd_codec  # noqa: E402

GAME_ROOT = Path(r"E:\单机\PopTag-2010-Local-v2026.11.24-drawfix")
LIVE_TSV = GAME_ROOT / "server" / "classes" / "localization" / "zh-CN.tsv"
ORIG_TSV = GAME_ROOT / "server" / "classes" / "localization" / "zh-CN.tsv.orig"
OUT_TSV = PROJ_ROOT / "resources" / "localization" / "zh-CN.tsv"

C2010_DIR = GAME_ROOT / "client"
C057_DIR = Path(r"E:\单机\泡泡堂\057客户端\泡泡堂")
C314_DIR = Path(r"E:\单机\泡泡堂\314客户端\泡泡堂")

PRINTF_RE = re.compile(
    r"%%|%[-+0 #]*(?P<width>\*|\d+)?(?:\.(?P<prec>\*|\d+))?"
    r"(?P<length>hh|h|ll|l|I64|I32|I|L|z|j|t)?(?P<conv>[diuoxXfFeEgGaAcspn])"
)
CJK_RE = re.compile(r"[\u4e00-\u9fff]")
ASCII_WORD_RE = re.compile(r"[A-Za-z]{3,}")

CURATED_OVERRIDES: dict[str, str] = {
    # 角色名校正（修复原版 zh-CN.tsv.orig 中 Ch17=豪华小乖、SuperUni=豪华宝宝、LuxuryKephi=豪华胖墩 等错位）
    "Ch14": "皮蛋超人",
    "Ch17": "超级小强",
    "Ch18": "超级黑妞",
    "LuxuryMarid": "蓝妹妹",
    "LuxuryKephi": "墩小爷",
    "SuperUni": "超级小乖",
    "Ch08": "月野兔",
    "Ch09": "小忽",
    "Ch15": "超级月野兔",
    "Ch16": "洋葱妹妹",
    "Ch19": "雷",
    "Ch21": "海盗船长",
    "Ch22": "圣诞老人",
    "Ch23": "超级葱头",
    "Ch24": "赤眼武道家",
    "Ch25": "超级小忽",
    "Ch26": "露西",
    "Ch27": "超级雷",
    "Ch28": "超级露西",
    "Ch29": "超级洋葱妹妹",
    "Ch30": "布朗熊",
    "Ch31": "可妮兔",

    # 2010 缺失弹窗 & 大厅顶栏跑马灯 & 选图界面
    "PRERANK": "最佳纪录",
    "EquipIndividualItemNew": "已装备新道具：%s",
    "EquipQuestItemNew": "已装备任务道具：%s",
    "EquipQuestItemInstead": "已将 [%s] 替换为 [%s]",
    "InvalidLevelCreate": "等级不符合要求，无法创建该模式房间。",
    "RecommendLowWinRateChannel": "欢迎来到经典国服泡泡堂！",
    "CannotQuestInShop": "商店界面中无法进行任务。",
    "QuestRewardTitle": "任务奖励",
    "AIBattleQuestAlreadyComplete": "您已完成该激战任务！",
    "AIBattleQuestCantHaveMoreGarlic": "无法携带更多大蒜。",
    "AIBattleQuestRewardExpMsg": "获得激战任务奖励经验 +%d",
    "AIBattleQuestRewardItemMsg": "获得激战任务奖励道具：%s",
    "AIBattleQuestRewardLucciMsg": "获得激战任务奖励金币 +%d",

    # Quest/cWelcomeToBnB (熟悉泡泡堂 5 阶段经典新手任务，38 条全覆盖)
    "WelcomeToBnB_QuestName": "熟悉泡泡堂",
    "WelcomeToBnB_InfoMsg00": "欢迎来到泡泡堂！我是你的新手向导。点击右下角「下一步」开启新手教学任务吧。",
    "WelcomeToBnB_InfoMsg01": "在这里我会一步步带你熟悉游戏里的经典操作、商店道具与各种对战模式，还有丰厚奖励等你拿！",
    "WelcomeToBnB_InfoMsg02": "咦？海盗船长好像又在搞破坏了！先别慌，让我们一起做好准备。",
    "WelcomeToBnB_InfoMsg03": "想在泡泡堂里大显身手，熟练掌握道具和模式可是必修课哦。",
    "WelcomeToBnB_InfoMsg04": "首先来完成第 1 阶段的小热身：看到画面右上方的红色章鱼信箱了吗？",
    "WelcomeToBnB_MissionMsg01_1": "【第1阶段】请点击画面中的信箱按钮，查看新手指南！",
    "WelcomeToBnB_InfoMsg06": "太棒了！你已经学会查看新手情报了。",
    "WelcomeToBnB_InfoMsg07": "记住哦：平时大厅右下角的「任务」按钮点开就能随时查看进度。",
    "WelcomeToBnB_InfoMsg08": "每完成一个小目标，都能直接在这里领取金币和实用道具奖励。",
    "WelcomeToBnB_InfoMsg09": "如果卡在某一步，也可以仔细看画面中的指引图标。",
    "WelcomeToBnB_InfoMsg10": "准备好了吗？让我们继续往下看看第 1 阶段的奖励吧！",
    "WelcomeToBnB_InfoMsg11": "第一份见面礼已经为你准备好啦。",
    "WelcomeToBnB_InfoMsg12": "点击「下一步」即可领取第 1 阶段的新手奖励！",
    "WelcomeToBnB_InfoMsg13": "【第1阶段完成】恭喜获得见面礼：金币 +10,000！",
    "WelcomeToBnB_InfoMsg14": "接下来进入第 2 阶段：被水泡困住的时候怎么办？",
    "WelcomeToBnB_InfoMsg15": "只要在「我的道具」里装备上【针】，关键时刻按数字键就能扎破水泡自救！",
    "WelcomeToBnB_InfoMsg16": "装备好【针】之后，进一局游戏试试看吧。",
    "WelcomeToBnB_InfoMsg17": "被敌人或自己的水泡困住时，按下快捷栏对应的数字键就能使用【针】脱困！",
    "WelcomeToBnB_InfoMsg18": "记得看准时机，在泡泡爆开救出自己的一瞬间反击对手！",
    "WelcomeToBnB_InfoMsg19": "去对局里亲身体验一次使用道具的感觉吧！",
    "WelcomeToBnB_MissionMsg02_1": "【第2阶段】在对局中使用 1 次【针】或任意消耗品道具！（点击下一步可直接验证）",
    "WelcomeToBnB_InfoMsg21": "【第2阶段完成】干得漂亮！奖励你：金币 +15,000、针 x5！",
    "WelcomeToBnB_InfoMsg22": "道具用完了怎么办？没关系，大厅下方随时可以打开「商店」！",
    "WelcomeToBnB_InfoMsg23": "本地单机版商店已全面开放金币购买，角色卡和局内道具都可以随意挑选。",
    "WelcomeToBnB_InfoMsg24": "现在去「商店」买一件自己喜欢的道具或者角色解锁卡吧！",
    "WelcomeToBnB_MissionMsg03_1": "【第3阶段】前往商店购买任意 1 件道具或角色解锁卡！",
    "WelcomeToBnB_InfoMsg26": "【第3阶段完成】购物达人！奖励你：金币 +20,000、护盾 x5！",
    "WelcomeToBnB_InfoMsg27": "接下来试试最刺激的【怪物模式】！",
    "WelcomeToBnB_InfoMsg28": "帝企鹅、章鱼岛、海皇等经典关卡都在怪物模式等你挑战！",
    "WelcomeToBnB_MissionMsg04_1": "【第4阶段】通关或完成怪物模式对局 3 场！（下方数字为剩余场次）",
    "WelcomeToBnB_InfoMsg30": "【第4阶段完成】怪物克星！奖励你：金币 +30,000、针 x10！",
    "WelcomeToBnB_InfoMsg31": "最后一步，去体验经典的竞技对抗吧！",
    "WelcomeToBnB_InfoMsg32": "无论是人机激战还是普通自由模式，只要完成 3 场对局就大功告成！",
    "WelcomeToBnB_MissionMsg05_1": "【第5阶段】完成任意普通 / 激战模式对局 3 场！（下方数字为剩余场次）",
    "WelcomeToBnB_InfoMsg34": "【第5阶段完成】恭喜毕业！获得终极大奖：金币 +50,000、针 x20、护盾 x10！",
    "WelcomeToBnB_InfoMsg35": "恭喜你已全部通关《熟悉泡泡堂》新手任务！尽情畅游经典国服泡泡堂吧！",

    # Quest/cNovice (新兵进阶 9 阶挑战任务，与 NativeQuestService S67 qstr.ssd 键名完全对齐)
    "Novice_QuestName": "新手9阶指南",
    "Novice_S1_L1": "【1/9 新人报到】欢迎来到经典国服泡泡堂！",
    "Novice_S1_L2": "点击下方按钮即可领取首份护盾见面礼。",
    "Novice_S1_L3": "奖励：护盾 x5 + 金币 5,000",
    "Novice_S2_L1": "【2/9 逛逛商城】在游戏内商店购买任意 1 件商品。",
    "Novice_S2_L2": "购买后回来点下方按钮即可领奖！",
    "Novice_S2_L3": "奖励：针 x10 + 金币 10,000",
    "Novice_S3_L1": "【3/9 初试身手】完成任意模式对局 1 场。",
    "Novice_S3_L2": "普通模式、激战模式或怪物模式均可计数！",
    "Novice_S3_L3": "奖励：弹簧 x10 + 金币 15,000",
    "Novice_S4_L1": "【4/9 初尝胜果】在任意对局中取得 1 场胜利。",
    "Novice_S4_L2": "用好水泡连锁与道具就能轻松取胜！",
    "Novice_S4_L3": "奖励：飞镖 x10 + 金币 20,000",
    "Novice_S5_L1": "【5/9 怪物初探】击败 3 只怪物或通关 1 次怪物关。",
    "Novice_S5_L2": "章鱼岛、海豹冰原、机器人工厂任你挑！",
    "Novice_S5_L3": "奖励：野生山参 x5 + 金币 25,000",
    "Novice_S6_L1": "【6/9 实力进阶】累计完成 3 场对局。",
    "Novice_S6_L2": "越战越勇，掌握走位与卡泡技巧！",
    "Novice_S6_L3": "奖励：遥控水泡 x10 + 金币 30,000",
    "Novice_S7_L1": "【7/9 勇闯首领】通关 1 次 Boss 关或累计 5 场对局。",
    "Novice_S7_L2": "挑战巨型海盗章鱼、海皇与帝企鹅王！",
    "Novice_S7_L3": "奖励：穿透水泡 x15 + 金币 50,000",
    "Novice_S8_L1": "【8/9 收集达人】商城累计购买 3 件道具或解锁新角色。",
    "Novice_S8_L2": "商店海量炫酷水泡、装扮与角色卡等你收集！",
    "Novice_S8_L3": "奖励：钻头 x15 + 金币 80,000",
    "Novice_S9_L1": "【9/9 毕业大礼】角色达到 Lv.5 或累计取得 5 场胜利。",
    "Novice_S9_L2": "达成后即可领取典藏水泡与十万金币毕业礼！",
    "Novice_S9_L3": "奖励：彩虹泡泡 + 金币 100,000",
    "Novice_Done_L1": "恭喜！你已完成全部 9 阶段新手指南挑战！",
    "Novice_Done_L2": "所有阶梯奖励均已发放到你的背包与钱包。",
    "Novice_Done_L3": "祝你在经典泡泡堂玩得开心！",
}


def printf_signature(text: str) -> list[str]:
    """
    Full printf argument-type signature: width/precision `*` each contribute an extra 'int*' slot,
    then the conversion char itself (e.g. "%*d" -> ['int*', 'd'], "%.*s" -> ['int*', 's'],
    "%lld" -> ['lld'], "%I64u" -> ['I64u'], "%hhx" -> ['hhx']).
    """
    sig: list[str] = []
    for m in PRINTF_RE.finditer(text):
        conv = m.group("conv")
        if conv is None:  # literal "%%"
            continue
        if m.group("width") == "*":
            sig.append("int*")
        if m.group("prec") == "*":
            sig.append("int*")
        sig.append(f"{m.group('length') or ''}{conv}")
    return sig


def load_xml_client_string(cdir: Path, idx_name: str, pack_stem: str) -> dict[str, str]:
    idx = idd_codec.parse_idx(cdir / idx_name)
    entry = idx.get("ClientData/ClientString")
    if not entry:
        return {}
    raw = idd_codec.read_asset(pack_stem, entry, cdir)
    if len(raw) >= 4 and struct.unpack_from("<I", raw, 0)[0] == len(raw) - 4 and raw[4:5] == b"<":
        xml_bytes = raw[4:]
    else:
        lt = raw.find(b"<")
        xml_bytes = raw[lt:] if lt >= 0 else raw
    root = ET.fromstring(xml_bytes.decode("gb18030", "replace"))
    out: dict[str, str] = {}
    for el in root.findall("Elem"):
        k = (el.findtext("key") or "").strip()
        s = el.findtext("string") or ""
        if k:
            out[k] = s
    return out


def escape_tsv_val(v: str) -> str:
    return v.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\\n").replace("\t", " ")


def main() -> int:
    if not ORIG_TSV.exists():
        assert LIVE_TSV.exists(), f"Missing {LIVE_TSV}"
        shutil.copy2(LIVE_TSV, ORIG_TSV)
        print("Backed up original zh-CN.tsv ->", ORIG_TSV)

    entries: dict[str, str] = {}
    orig_count = 0
    for line in ORIG_TSV.read_text("utf-8").splitlines():
        if not line or line.lstrip().startswith("#") or "\t" not in line:
            continue
        k, v = line.split("\t", 1)
        k_norm = k.lstrip("\ufeff").strip()
        if k_norm:
            entries[k_norm] = v
            orig_count += 1

    lower_seen = {k.lower(): k for k in entries}

    d2010 = load_xml_client_string(C2010_DIR, "fx.idx", "fx")
    d057 = load_xml_client_string(C057_DIR, "Fx.idx", "Fx")
    d314 = load_xml_client_string(C314_DIR, "FxDesktop.idx", "FxDesktop")

    from_057 = 0
    from_314 = 0
    skipped_printf = 0
    for key, val in d2010.items():
        if key.lower() in lower_seen:
            continue
        if not val.strip() or CJK_RE.search(val) or not ASCII_WORD_RE.search(val):
            continue
        orig_sig = printf_signature(val)
        cand = None
        src = None
        if key in d057 and CJK_RE.search(d057[key]):
            cand = d057[key]
            src = "057"
        elif key in d314 and CJK_RE.search(d314[key]):
            cand = d314[key]
            src = "314"
        if cand is None:
            continue
        if printf_signature(cand) != orig_sig:
            skipped_printf += 1
            continue
        entries[key] = escape_tsv_val(cand)
        lower_seen[key.lower()] = key
        if src == "057":
            from_057 += 1
        else:
            from_314 += 1

    # 导入 CA.exe .rdata 中引用但 2010 fx.idd 缺失的词条（优先 057，其次 314）
    pe = pefile.PE(str(GAME_ROOT / "CA.exe.bak"), fast_load=True)
    rdata_secs = [s for s in pe.sections if s.Name.decode("ascii", "ignore").strip("\x00") == ".rdata"]
    added_missing_057 = 0
    added_missing_314 = 0
    if rdata_secs:
        rdata = rdata_secs[0]
        rbytes = pe.get_data(rdata.VirtualAddress, rdata.SizeOfRawData)
        ca_keys = {m.group(0).decode("ascii") for m in re.finditer(rb"[A-Za-z0-9_/\-\.]{4,80}(?=\x00)", rbytes)}
        for key in sorted(ca_keys):
            if key in d2010 or key.lower() in lower_seen:
                continue
            cand = None
            src = None
            if key in d057 and CJK_RE.search(d057[key]):
                cand = d057[key]
                src = "057"
            elif key in d314 and CJK_RE.search(d314[key]):
                cand = d314[key]
                src = "314"
            if cand is None:
                continue
            entries[key] = escape_tsv_val(cand)
            lower_seen[key.lower()] = key
            if src == "057":
                added_missing_057 += 1
            else:
                added_missing_314 += 1

    # Also apply any CURATED_OVERRIDES (always takes precedence, normalizing case if key existed)
    curated_applied = 0
    for k, v in CURATED_OVERRIDES.items():
        existing_key = lower_seen.get(k.lower())
        target_key = existing_key if existing_key else k
        entries[target_key] = escape_tsv_val(v)
        lower_seen[target_key.lower()] = target_key
        curated_applied += 1

    OUT_TSV.parent.mkdir(parents=True, exist_ok=True)
    lines = [f"{k}\t{v}" for k, v in entries.items()]
    OUT_TSV.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(
        f"Built {OUT_TSV}: orig={orig_count}, from_057={from_057}, from_314={from_314}, "
        f"missing_057={added_missing_057}, missing_314={added_missing_314}, "
        f"skipped_printf={skipped_printf}, curated={curated_applied}, total={len(entries)}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
