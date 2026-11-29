package bnbemu.gm;

import bnbemu.netty.ClientSocket;
import bnbemu.netty.PKT;
import bnbemu.netty.PKTKt;
import bnbemu.netty.SendPacketBase;
import bnbemu.packet.QuestConfigEntry;
import bnbemu.packet.QuestConfigTableKt;
import bnbemu.packet.SessionListKt;
import bnbemu.server.LocalEconomy;
import bnbemu.server.LocalShop;
import bnbemu.server.LocalShopAccount;
import bnbemu.server.Room;
import bnbemu.server.User;
import io.netty.buffer.ByteBuf;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native Client Quest & Localization Engine (S67 + S78 + S244 + S245 + C43 + C302 + C363).
 *
 * - S67 (0x43): Pushes compressed SSD dictionary (`qstr.ssd`) into CA.exe CQuestStringMan (0x0099b814)
 *   so all UseDBString=1 native quests display full Simplified Chinese text instead of raw keys.
 * - S78 (0x4E): Registers active `.luc` quest scripts:
 *     1. `WelcomeToBnB.luc` (id=1): 5-stage classic animated tutorial quest (`Quest/cWelcomeToBnB`)
 *     2. `pcroomgift2.luc`  (id=2): Repeating 10-min online gift box (`Quest/cPCRoomGift`, auto-enabled when packed in fx.idd)
 *     3. `Novice.luc`       (id=3): 9-stage classic novice challenge (`Quest/cNovice`, auto-enabled when packed in fx.idd)
 * - S244/S245 + C43/C302/C363: Full stateful progression + real Lucci & item rewards.
 */
public final class NativeQuestService {
    public static final int QUEST_ID_WELCOME = 1;
    public static final int QUEST_ID_PCROOM  = 2;
    public static final int QUEST_ID_NOVICE  = 3;

    public static final int PCROOM_REQUIRED_MINUTES = 10;

    private static final int ITEM_NEEDLE  = 10000;
    private static final int ITEM_SHIELD  = 10001;
    private static final int ITEM_GINSENG = 10002;
    private static final int ITEM_SPRING  = 10005;
    private static final int ITEM_DART    = 10010;
    private static final int ITEM_HOLLOW  = 10024;
    private static final int ITEM_REMOTE  = 60278;
    private static final int ITEM_DRILL   = 90177;

    private static final Charset GBK = Charset.forName("GBK");

    private static volatile boolean nativeQuestEnabled = true;
    private static volatile Boolean cachedHasPcRoomScript = null;
    private static volatile Boolean cachedHasNoviceScript = null;

    private static final Object QUEST_IO_LOCK = new Object();
    private static final AtomicInteger CNT_S67_SENT = new AtomicInteger(0);
    private static final AtomicInteger CNT_S78_SENT = new AtomicInteger(0);
    private static final AtomicInteger CNT_S244_SENT = new AtomicInteger(0);
    private static final AtomicInteger CNT_S245_SENT = new AtomicInteger(0);
    private static final AtomicInteger CNT_C302 = new AtomicInteger(0);
    private static final AtomicInteger CNT_C43 = new AtomicInteger(0);
    private static final AtomicInteger CNT_C363 = new AtomicInteger(0);
    private static final AtomicInteger CNT_EVENT = new AtomicInteger(0);
    private static final Deque<String> RECENT_EVENTS = new ConcurrentLinkedDeque<>();

    private static final Map<String, Integer> PCROOM_SESSION_START = new ConcurrentHashMap<>();
    private static final Map<String, Integer> PCROOM_GIFT_INDEX    = new ConcurrentHashMap<>();
    private static final Map<String, Integer> PCROOM_CLAIMED_COUNT = new ConcurrentHashMap<>();

    private static final Set<Integer> REWARD_STATES = Set.of(13, 21, 26, 30, 34);

    private record SwitchMeta(String name, String zhTitle, String note, boolean offlineReady) {}

    private static final List<SwitchMeta> SWITCH_META = List.of(
        new SwitchMeta("quest",      "任务系统",   "大厅右下角任务按钮与新手任务线", true),
        new SwitchMeta("mypage",     "我的资料",   "战绩与个人资料分页", true),
        new SwitchMeta("shop",       "游戏商城",   "本地金币商城与角色解锁卡", true),
        new SwitchMeta("basket",     "购物车",     "商城多件勾选结算", true),
        new SwitchMeta("square",     "广场入口",   "仅界面入口（需联机服）", false),
        new SwitchMeta("market",     "自由市场",   "仅界面入口（需联机服）", false),
        new SwitchMeta("coupon",     "礼券兑换",   "仅界面入口（需联机服）", false),
        new SwitchMeta("tournament", "锦标赛",     "仅界面入口（需联机服）", false)
    );

    /**
     * Full Simplified Chinese dictionary pushed via S67 (0x43) into CA.exe CQuestStringMan (qstr.ssd).
     * Keys are lowercased to match CA.exe 0x006c3bd9 -> 0x0075c7e0 lookup normalization.
     */
    private static final Map<String, String> QUEST_STRINGS = buildQuestStrings();

    private static Map<String, String> buildQuestStrings() {
        Map<String, String> m = new LinkedHashMap<>();
        // === 1. WelcomeToBnB.luc (熟悉泡泡堂 5 阶段原版动画任务, 38 条) ===
        putQ(m, "WelcomeToBnB_QuestName", "熟悉泡泡堂");
        putQ(m, "WelcomeToBnB_InfoMsg00", "欢迎来到泡泡堂！我是你的新手向导。点击右下角「下一步」开启新手教学任务吧。");
        putQ(m, "WelcomeToBnB_InfoMsg01", "在这里我会一步步带你熟悉经典操作、商店道具与各种对战模式，还有丰厚奖励等你拿！");
        putQ(m, "WelcomeToBnB_InfoMsg02", "咦？海盗船长好像又在搞破坏了！先别慌，让我们一起做好准备。");
        putQ(m, "WelcomeToBnB_InfoMsg03", "想在泡泡堂里大显身手，熟练掌握道具和模式可是必修课哦。");
        putQ(m, "WelcomeToBnB_InfoMsg04", "首先来完成第 1 阶段热身：看到画面右侧敲鼓的章鱼信箱了吗？");
        putQ(m, "WelcomeToBnB_MissionMsg01_1", "【第1阶段】请点击画面右侧敲鼓的红色章鱼信箱按钮！");
        putQ(m, "WelcomeToBnB_InfoMsg06", "太棒了！你已经学会查看新手情报了。");
        putQ(m, "WelcomeToBnB_InfoMsg07", "记住哦：平时大厅右下角的「任务」按钮点开就能随时查看全部任务进度。");
        putQ(m, "WelcomeToBnB_InfoMsg08", "每完成一个小目标，都能直接在这里领取金币和实用道具奖励。");
        putQ(m, "WelcomeToBnB_InfoMsg09", "如果卡在某一步，也可以仔细看画面中闪烁的指引按钮。");
        putQ(m, "WelcomeToBnB_InfoMsg10", "准备好了吗？让我们继续往下领取第 1 阶段的奖励吧！");
        putQ(m, "WelcomeToBnB_InfoMsg11", "第一份见面礼已经为你准备好啦。");
        putQ(m, "WelcomeToBnB_InfoMsg12", "点击右下角「下一步」即可领取第 1 阶段的新手奖励！");
        putQ(m, "WelcomeToBnB_InfoMsg13", "【第1阶段完成】点击「下一步」领取见面礼：金币 +10,000！");
        putQ(m, "WelcomeToBnB_InfoMsg14", "接下来进入第 2 阶段：被水泡困住的时候怎么办？");
        putQ(m, "WelcomeToBnB_InfoMsg15", "只要在「我的道具」里装备上【针】，关键时刻按数字键就能扎破水泡自救！");
        putQ(m, "WelcomeToBnB_InfoMsg16", "装备好【针】之后，进一局游戏试试看吧。");
        putQ(m, "WelcomeToBnB_InfoMsg17", "被敌人或自己的水泡困住时，按下快捷栏数字键就能使用【针】脱困！");
        putQ(m, "WelcomeToBnB_InfoMsg18", "记得看准时机，在泡泡爆开救出自己的一瞬间反击对手！");
        putQ(m, "WelcomeToBnB_InfoMsg19", "去对局里亲身体验一次使用道具或完成练习局吧！");
        putQ(m, "WelcomeToBnB_MissionMsg02_1", "【第2阶段】点左侧水泡进练习局，或在任意对局用 1 次道具 / 完成 1 局即可达成！");
        putQ(m, "WelcomeToBnB_InfoMsg21", "【第2阶段完成】点击「下一步」领奖：金币 +15,000、针 x5！");
        putQ(m, "WelcomeToBnB_InfoMsg22", "道具用完了怎么办？没关系，大厅下方随时可以打开「商店」！");
        putQ(m, "WelcomeToBnB_InfoMsg23", "单机版商店已开放全量道具、装饰与角色解锁卡，均可直接用金币购买。");
        putQ(m, "WelcomeToBnB_InfoMsg24", "现在点击画面上方「商店」图标，再去商店买一件喜欢的道具吧！");
        putQ(m, "WelcomeToBnB_MissionMsg03_1", "【第3阶段】前往游戏内「商店」购买任意 1 件道具或角色卡后，再打开任务窗领奖！");
        putQ(m, "WelcomeToBnB_InfoMsg26", "【第3阶段完成】点击「下一步」领奖：金币 +20,000、护盾 x5！");
        putQ(m, "WelcomeToBnB_InfoMsg27", "接下来试试最刺激的【怪物模式】！请点击画面左上方的怪物模式图标。");
        putQ(m, "WelcomeToBnB_InfoMsg28", "帝企鹅、章鱼岛、海皇等经典关卡都在怪物模式等你挑战！");
        putQ(m, "WelcomeToBnB_InfoMsg29", "【第4阶段】完成怪物模式对局 3 场！");
        putQ(m, "WelcomeToBnB_MissionMsg04_1", "【第4阶段】游玩怪物模式 3 场即可达成！（下方数字为剩余场次）");
        putQ(m, "WelcomeToBnB_InfoMsg30", "【第4阶段完成】点击「下一步」领奖：金币 +30,000、针 x10！");
        putQ(m, "WelcomeToBnB_InfoMsg31", "最后一步，去体验经典的竞技对抗吧！");
        putQ(m, "WelcomeToBnB_InfoMsg32", "点击画面中央的对战图标，完成 3 场普通或人机激战模式就大功告成！");
        putQ(m, "WelcomeToBnB_MissionMsg05_1", "【第5阶段】完成任意普通 / 激战模式对局 3 场！（下方数字为剩余场次）");
        putQ(m, "WelcomeToBnB_InfoMsg34", "【第5阶段完成】点击「下一步」领取终极大奖：金币 +50,000、针 x20、护盾 x10！");
        putQ(m, "WelcomeToBnB_InfoMsg35", "恭喜你已全部通关《熟悉泡泡堂》新手任务！尽情畅游经典国服泡泡堂吧！");

        // === 2. Novice.luc (经典新手 9 阶挑战任务) ===
        putQ(m, "Novice_QuestName", "新手9阶指南");
        putQ(m, "Novice_S1_L1", "【1/9 新人报到】欢迎来到经典国服泡泡堂！");
        putQ(m, "Novice_S1_L2", "点击下方按钮即可领取首份护盾见面礼。");
        putQ(m, "Novice_S1_L3", "奖励：护盾 x5 + 金币 5,000");

        putQ(m, "Novice_S2_L1", "【2/9 逛逛商城】在游戏内商店购买任意 1 件商品。");
        putQ(m, "Novice_S2_L2", "购买后回来点下方按钮即可领奖！");
        putQ(m, "Novice_S2_L3", "奖励：针 x10 + 金币 10,000");

        putQ(m, "Novice_S3_L1", "【3/9 初试身手】完成任意模式对局 1 场。");
        putQ(m, "Novice_S3_L2", "普通模式、激战模式或怪物模式均可计数！");
        putQ(m, "Novice_S3_L3", "奖励：弹簧 x10 + 金币 15,000");

        putQ(m, "Novice_S4_L1", "【4/9 初尝胜果】在任意对局中取得 1 场胜利。");
        putQ(m, "Novice_S4_L2", "用好水泡连锁与道具就能轻松取胜！");
        putQ(m, "Novice_S4_L3", "奖励：飞镖 x10 + 金币 20,000");

        putQ(m, "Novice_S5_L1", "【5/9 怪物初探】击败 3 只怪物或通关 1 次怪物关。");
        putQ(m, "Novice_S5_L2", "章鱼岛、海豹冰原、机器人工厂任你挑！");
        putQ(m, "Novice_S5_L3", "奖励：野生山参 x5 + 金币 25,000");

        putQ(m, "Novice_S6_L1", "【6/9 实力进阶】累计完成 3 场对局。");
        putQ(m, "Novice_S6_L2", "越战越勇，掌握走位与卡泡技巧！");
        putQ(m, "Novice_S6_L3", "奖励：遥控水泡 x10 + 金币 30,000");

        putQ(m, "Novice_S7_L1", "【7/9 勇闯首领】通关 1 次 Boss 关或累计 5 场对局。");
        putQ(m, "Novice_S7_L2", "挑战巨型海盗章鱼、海皇与帝企鹅王！");
        putQ(m, "Novice_S7_L3", "奖励：穿透水泡 x15 + 金币 50,000");

        putQ(m, "Novice_S8_L1", "【8/9 收集达人】商城累计购买 3 件道具或解锁新角色。");
        putQ(m, "Novice_S8_L2", "商店海量炫酷水泡、装扮与角色卡等你收集！");
        putQ(m, "Novice_S8_L3", "奖励：钻头 x15 + 金币 80,000");

        putQ(m, "Novice_S9_L1", "【9/9 毕业大礼】角色达到 Lv.5 或累计取得 5 场胜利。");
        putQ(m, "Novice_S9_L2", "达成后即可领取典藏水泡与十万金币毕业礼！");
        putQ(m, "Novice_S9_L3", "奖励：彩虹泡泡 + 金币 100,000");

        putQ(m, "Novice_Done_L1", "恭喜！你已完成全部 9 阶段新手指南挑战！");
        putQ(m, "Novice_Done_L2", "所有阶梯奖励均已发放到你的背包与钱包。");
        putQ(m, "Novice_Done_L3", "祝你在经典泡泡堂玩得开心！");

        return Collections.unmodifiableMap(m);
    }

    private static void putQ(Map<String, String> m, String key, String val) {
        m.put(key.toLowerCase(Locale.ROOT), val);
    }

    public static final class QuestStateData {
        public int questId = QUEST_ID_WELCOME;
        public int log1 = 0; // rewards claimed count (0..5)
        public int log2 = 0; // cWelcomeToBnB Lua state (0..35)
        public int log3 = 0; // match counter for stages 4 & 5 (0..3)
        public int log4 = 0; // needle used / bought flags (1=in stage2, 2=used, 10=in stage3, 20=bought)
        public int log5 = 0; // start epoch sec
        public int log6 = 0; // last reward epoch sec
        public int noviceStage = 1; // Novice.luc stage (1..10, 10=completed)
        public Set<Integer> claimedRewardStates = new HashSet<>();
    }

    private NativeQuestService() {}

    public static boolean isNativeQuestEnabled() {
        return nativeQuestEnabled;
    }

    public static void invalidateScriptCache() {
        cachedHasPcRoomScript = null;
        cachedHasNoviceScript = null;
    }

    private static boolean hasClientQuestScript(String scriptEntryName) {
        try {
            String cdir = System.getProperty("bnbemu.clientDir", "../client");
            Path idxPath = Path.of(cdir, "fx.idx").normalize().toAbsolutePath();
            if (!Files.exists(idxPath)) return false;
            byte[] b = Files.readAllBytes(idxPath);
            if (b.length < 16) return false;
            // Parse XOR-CBC fx.idx quickly to check if entry exists
            int f1 = le32(b, 4), count1 = le32(b, 8), f3 = le32(b, 12);
            int trueCount = count1 ^ f1;
            int nlen = trueCount ^ f3;
            int pos = 16;
            byte[] prev = new byte[]{(byte) nlen, (byte) (nlen >>> 8), (byte) (nlen >>> 16), (byte) (nlen >>> 24)};
            for (int i = 0; i < trueCount; i++) {
                if (nlen <= 0 || nlen >= 128 || pos + nlen + 16 > b.length) break;
                byte[] pl = new byte[nlen];
                for (int j = 0; j < nlen; j++) {
                    pl[j] = (byte) (b[pos + j] ^ (j < 4 ? prev[j] : pl[j - 4]));
                }
                pos += nlen;
                String name = new String(pl, StandardCharsets.ISO_8859_1);
                if (name.equalsIgnoreCase(scriptEntryName)) return true;
                byte[] nextPrev = new byte[4];
                if (nlen >= 4) {
                    System.arraycopy(pl, nlen - 4, nextPrev, 0, 4);
                } else {
                    System.arraycopy(prev, nlen, nextPrev, 0, 4 - nlen);
                    System.arraycopy(pl, 0, nextPrev, 4 - nlen, nlen);
                }
                prev = nextPrev;
                for (int k = 0; k < 4; k++) {
                    byte[] dec = new byte[4];
                    for (int j = 0; j < 4; j++) dec[j] = (byte) (b[pos + j] ^ prev[j]);
                    pos += 4;
                    prev = dec;
                }
                if (i + 1 < trueCount) {
                    if (pos + 4 > b.length) break;
                    byte[] dec = new byte[4];
                    for (int j = 0; j < 4; j++) dec[j] = (byte) (b[pos + j] ^ prev[j]);
                    pos += 4;
                    nlen = le32(dec, 0);
                    prev = dec;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    public static boolean isPcRoomQuestAvailable() {
        Boolean v = cachedHasPcRoomScript;
        if (v == null) {
            v = hasClientQuestScript("Quest/cPCRoomGift");
            cachedHasPcRoomScript = v;
        }
        return v;
    }

    public static boolean isNoviceQuestAvailable() {
        Boolean v = cachedHasNoviceScript;
        if (v == null) {
            v = hasClientQuestScript("Quest/cNovice");
            cachedHasNoviceScript = v;
        }
        return v;
    }

    /** Builds S67 (0x43) QuestStringTable packet (`qstr.ssd`) for CA.exe CQuestStringMan (0x0099b814). */
    public static PKT buildQuestStringTable67() {
        CNT_S67_SENT.incrementAndGet();
        recordEvent("S67 下发原生任务中文词表 qstr.ssd (" + QUEST_STRINGS.size() + " 条)");
        return new QuestStringTable67Pkt(QUEST_STRINGS);
    }

    public static PKT buildQuestTable() {
        CNT_S78_SENT.incrementAndGet();
        List<QuestConfigEntry> entries = new ArrayList<>();
        entries.add(new QuestConfigEntry(QUEST_ID_WELCOME, "WelcomeToBnB.luc", 1));
        if (isPcRoomQuestAvailable()) {
            entries.add(new QuestConfigEntry(QUEST_ID_PCROOM, "pcroomgift2.luc", 1));
        }
        if (isNoviceQuestAvailable()) {
            entries.add(new QuestConfigEntry(QUEST_ID_NOVICE, "Novice.luc", 1));
        }
        recordEvent("S78 下发原生任务列表 (" + entries.size() + " 项: WelcomeToBnB"
            + (isPcRoomQuestAvailable() ? " + pcroomgift2" : "")
            + (isNoviceQuestAvailable() ? " + Novice" : "") + ")");
        return QuestConfigTableKt.QuestConfigTable(entries);
    }

    public static PKT buildQuestSync244(ClientSocket client) {
        String key = firstAccountKey(client);
        QuestStateData q = loadQuestState(key);
        autoReconcileWelcome(key, q);
        List<QuestLogRow> rows = buildAllQuestRows(key, q);
        CNT_S244_SENT.incrementAndGet();
        recordEvent("S244 同步全部原生任务 (" + rows.size() + " 条, Welcome=" + q.log2 + ", Novice=" + q.noviceStage + ")");
        return new QuestSync244Pkt(rows);
    }

    public static PKT buildQuestSync245ForRow(QuestLogRow row) {
        return buildQuestSync245ForRow(row, 0);
    }

    /** P1-8: S245 must be tagged with the REAL player slot (0/1), not a hard-coded 0. */
    public static PKT buildQuestSync245ForRow(QuestLogRow row, int playerSlot) {
        CNT_S245_SENT.incrementAndGet();
        return new QuestSync245Pkt(row, playerSlot);
    }

    private static List<QuestLogRow> buildAllQuestRows(String accountKey, QuestStateData q) {
        List<QuestLogRow> rows = new ArrayList<>();
        rows.add(toWelcomeRow(q));
        if (isPcRoomQuestAvailable()) {
            rows.add(buildPcRoomRow(accountKey));
        }
        if (isNoviceQuestAvailable()) {
            rows.add(buildNoviceRow(accountKey, q));
        }
        return rows;
    }

    private static QuestLogRow toWelcomeRow(QuestStateData q) {
        return new QuestLogRow(QUEST_ID_WELCOME, q.log1, q.log2, q.log3, q.log4, q.log5, q.log6);
    }

    private static QuestLogRow buildPcRoomRow(String accountKey) {
        String nk = normKey(accountKey);
        int nowSec = (int) (System.currentTimeMillis() / 1000L);
        int startSec = PCROOM_SESSION_START.computeIfAbsent(nk, k -> nowSec);
        int giftIdx = PCROOM_GIFT_INDEX.getOrDefault(nk, 0) % 7;
        int claimed = PCROOM_CLAIMED_COUNT.getOrDefault(nk, 0);
        int elapsedMin = Math.max(0, (nowSec - startSec) / 60);
        return new QuestLogRow(QUEST_ID_PCROOM, 1, giftIdx, startSec, claimed, elapsedMin, 0);
    }

    private static QuestLogRow buildNoviceRow(String accountKey, QuestStateData q) {
        int stage = Math.max(1, Math.min(10, q.noviceStage));
        boolean ready = stage <= 9 && isNoviceStageReady(accountKey, stage);
        int progress = stage <= 9 ? noviceStageProgress(accountKey, stage) : 1;
        int target = stage <= 9 ? noviceStageTarget(stage) : 1;
        // Log1 = ready (1/0), Log2 = stage (1..10), Log3 = progress, Log4 = target
        return new QuestLogRow(QUEST_ID_NOVICE, ready ? 1 : 0, stage, progress, target, q.log5, q.log6);
    }

    public static boolean onQuestQuery302(ByteBuf buf, ClientSocket client) {
        int val = -1;
        int saved = buf.readerIndex();
        try {
            if (buf.readableBytes() >= 1) val = PKTKt.getDecode1(buf);
        } catch (Throwable ignored) {}
        buf.readerIndex(saved);

        CNT_C302.incrementAndGet();
        recordEvent("收到 C302 任务面板请求 (arg=" + val + ")");
        if (nativeQuestEnabled && client != null && client.ch != null && client.ch.isActive()) {
            String key = firstAccountKey(client);
            QuestStateData q = loadQuestState(key);
            autoReconcileWelcome(key, q);
            List<QuestLogRow> rows = buildAllQuestRows(key, q);
            client.ch.eventLoop().execute(() -> {
                if (client.ch.isActive()) {
                    CNT_S244_SENT.incrementAndGet();
                    client.send(new QuestSync244Pkt(rows));
                }
            });
        }
        return false; // Let default Unk_302 handler consume & echo cleanly
    }

    /**
     * Handles C43 (0x2B) sent when clicking DoneBtn00/01 / Next / Mailbox / Claim inside CA.exe Quest UI.
     * Wire layout verified from CA.exe 0x005f1db9: E1(slotIndex) + E4(questId) + E4(btnIndex).
     */
    public static boolean onQuestStep43(ByteBuf buf, ClientSocket client) {
        if (buf.readableBytes() < 9) {
            buf.skipBytes(buf.readableBytes());
            return true;
        }
        int slot = PKTKt.getDecode1(buf);
        int questId = PKTKt.getDecode4(buf);
        int btnIdx = PKTKt.getDecode4(buf);
        if (buf.readableBytes() > 0) buf.skipBytes(buf.readableBytes());

        CNT_C43.incrementAndGet();
        String accountKey = slotAccountKey(client, slot);
        if (accountKey.isEmpty()) return true;

        QuestLogRow updatedRow = null;
        if (questId == QUEST_ID_WELCOME) {
            QuestStateData next = advanceOnButtonClick(accountKey, client);
            updatedRow = toWelcomeRow(next);
            recordEvent("收到 C43 《熟悉泡泡堂》点击 (btn=" + btnIdx + " -> state=" + next.log2 + ")");
        } else if (questId == QUEST_ID_PCROOM) {
            updatedRow = claimPcRoomGift(accountKey, client);
            recordEvent("收到 C43 《在线计时礼包》领取 (btn=" + btnIdx + " -> giftIdx=" + updatedRow.log2 + ", claimed=" + updatedRow.log4 + ")");
        } else if (questId == QUEST_ID_NOVICE) {
            updatedRow = claimNoviceStage(accountKey, client);
            recordEvent("收到 C43 《新手9阶指南》点击 (btn=" + btnIdx + " -> stage=" + updatedRow.log2 + ")");
        }

        if (updatedRow != null && client != null && client.ch != null && client.ch.isActive()) {
            QuestLogRow finalRow = updatedRow;
            client.ch.eventLoop().execute(() -> {
                if (client.ch.isActive()) {
                    // P1-8: tag the update with the slot the C43 packet actually came from.
                    client.send(buildQuestSync245ForRow(finalRow, slot));
                }
            });
        }
        return true;
    }

    public static boolean onQuestAction363(ByteBuf buf, ClientSocket client) {
        int flag = -1;
        String scriptName = "";
        int saved = buf.readerIndex();
        try {
            if (buf.readableBytes() >= 1) flag = PKTKt.getDecode1(buf);
            if (buf.readableBytes() >= 2) {
                int len = PKTKt.getDecode2(buf);
                if (len > 0 && len <= buf.readableBytes() && len <= 128) {
                    byte[] raw = new byte[len];
                    buf.readBytes(raw);
                    String s = SessionListKt.decodeName(raw);
                    if (s != null) scriptName = s;
                }
            }
            buf.skipBytes(buf.readableBytes());
        } catch (Throwable ignored) {
            buf.readerIndex(saved);
            return false;
        }

        CNT_C363.incrementAndGet();
        recordEvent("收到 C363 任务交互 flag=" + flag + (scriptName.isEmpty() ? "" : (" script=" + scriptName)));
        String accountKey = firstAccountKey(client);
        if (!accountKey.isEmpty() && client != null && client.ch != null && client.ch.isActive()) {
            QuestStateData q = loadQuestState(accountKey);
            autoReconcileWelcome(accountKey, q);
            List<QuestLogRow> rows = buildAllQuestRows(accountKey, q);
            client.ch.eventLoop().execute(() -> {
                if (client.ch.isActive()) {
                    CNT_S244_SENT.incrementAndGet();
                    client.send(new QuestSync244Pkt(rows));
                }
            });
        }
        return true;
    }

    public static void onSupplyUsed(ClientSocket client) {
        String key = firstAccountKey(client);
        if (key.isEmpty()) return;
        synchronized (QUEST_IO_LOCK) {
            QuestStateData q = loadQuestState(key);
            if (q.log2 == 20) {
                q.log4 = Math.max(q.log4, 2);
                q.log2 = 21;
                saveQuestState(key, q);
                recordEvent("对局使用道具推进任务 -> 21 (可领第2阶段奖励)");
                push245(client, toWelcomeRow(q));
            }
        }
    }

    public static void onShopPurchased(ClientSocket client) {
        onShopPurchased(client, 0);
    }

    /**
     * P1-8: C267 carries a real shopPlayerIndex - advance the quest of THAT player's account and tag
     * the outgoing S245 with its real slot instead of silently crediting everything to 1P.
     */
    public static void onShopPurchased(ClientSocket client, int playerSlot) {
        String key = slotAccountKey(client, playerSlot);
        if (key.isEmpty()) return;
        synchronized (QUEST_IO_LOCK) {
            QuestStateData q = loadQuestState(key);
            if (q.log2 >= 22 && q.log2 <= 25) {
                q.log4 = Math.max(q.log4, 20);
                q.log2 = 26;
                saveQuestState(key, q);
                recordEvent("商城购买道具推进任务 -> 26 (可领第3阶段奖励) slot=" + playerSlot);
                push245(client, toWelcomeRow(q), playerSlot);
            }
            if (isNoviceQuestAvailable() && q.noviceStage <= 9) {
                push245(client, buildNoviceRow(key, q), playerSlot);
            }
        }
    }

    public static void onGameResultSent(ClientSocket client) {
        String key = firstAccountKey(client);
        if (key.isEmpty()) return;
        int mode = Room.INSTANCE.getLocalGameMode();
        boolean isMonster = (mode == 14);
        synchronized (QUEST_IO_LOCK) {
            QuestStateData q = loadQuestState(key);
            boolean changed = false;
            // Stage 2 (state 20): finishing ANY match (including practice mode 15) completes Stage 2 smoothly
            if (q.log2 == 20) {
                q.log4 = Math.max(q.log4, 2);
                q.log2 = 21;
                recordEvent("完成对局推进第2阶段 -> 21 (可领奖励)");
                changed = true;
            } else if (mode != 15 && isMonster && q.log2 == 29) {
                q.log3 = Math.min(3, q.log3 + 1);
                if (q.log3 >= 3) {
                    q.log2 = 30;
                    q.log3 = 0;
                    recordEvent("完成第4阶段怪物模式3场 -> 30 (可领奖励)");
                } else {
                    recordEvent("怪物模式任务计数: " + q.log3 + "/3");
                }
                changed = true;
            } else if (mode != 15 && !isMonster && q.log2 == 33) {
                q.log3 = Math.min(3, q.log3 + 1);
                if (q.log3 >= 3) {
                    q.log2 = 34;
                    q.log3 = 0;
                    recordEvent("完成第5阶段普通模式3场 -> 34 (可领奖励)");
                } else {
                    recordEvent("普通模式任务计数: " + q.log3 + "/3");
                }
                changed = true;
            }
            if (changed) {
                saveQuestState(key, q);
                push245(client, toWelcomeRow(q));
            }
            if (isNoviceQuestAvailable() && q.noviceStage <= 9) {
                push245(client, buildNoviceRow(key, q));
            }
        }
    }

    public static void onGameEventPacket(int op, ClientSocket client) {
        CNT_EVENT.incrementAndGet();
        if (CNT_EVENT.get() <= 5 || (CNT_EVENT.get() % 20 == 0)) {
            recordEvent("对局原生事件包 op=" + op + " (累计 " + CNT_EVENT.get() + ")");
        }
    }

    private static void autoReconcileWelcome(String accountKey, QuestStateData q) {
        if (accountKey == null || accountKey.isBlank()) return;
        boolean changed = false;
        if (q.log2 == 25 && (q.log4 >= 20 || hasBoughtInShop(accountKey))) {
            q.log4 = 20;
            q.log2 = 26;
            changed = true;
        } else if ((q.log2 == 29 || q.log2 == 33) && q.log3 >= 3) {
            q.log2 = q.log2 + 1;
            q.log3 = 0;
            changed = true;
        }
        if (changed) saveQuestState(accountKey, q);
    }

    public static QuestStateData advanceOnButtonClick(String accountKey, ClientSocket client) {
        synchronized (QUEST_IO_LOCK) {
            QuestStateData q = loadQuestState(accountKey);
            int cur = q.log2;
            int nowSec = (int) (System.currentTimeMillis() / 1000L);
            if (q.log5 == 0) q.log5 = nowSec;

            if (cur >= 35) {
                return q;
            } else if (cur == 5) {
                q.log2 = 6;
            } else if (cur == 20) {
                q.log4 = Math.max(q.log4, 2);
                q.log2 = 21;
            } else if (cur == 25) {
                if (q.log4 >= 20 || hasBoughtInShop(accountKey)) {
                    q.log4 = 20;
                    q.log2 = 26;
                }
            } else if (cur == 29 || cur == 33) {
                if (q.log3 >= 3) {
                    q.log2 = cur + 1;
                    q.log3 = 0;
                }
            } else if (REWARD_STATES.contains(cur)) {
                if (!q.claimedRewardStates.contains(cur)) {
                    // P0-4: if the payout cannot be written (e.g. bag full) keep the stage untouched so
                    // the player can clean the bag and claim again - never advance past an unpaid reward.
                    if (!grantWelcomeStageReward(accountKey, cur)) {
                        saveQuestState(accountKey, q);
                        notifyGrantBlocked(client, "《熟悉泡泡堂》第 " + cur + " 阶段");
                        return q;
                    }
                    q.claimedRewardStates.add(cur);
                    q.log1 = Math.min(5, q.log1 + 1);
                }
                q.log6 = nowSec;
                q.log3 = 0;
                q.log2 = Math.min(35, cur + 1);
                if (q.log2 == 20) q.log4 = 1;
                if (q.log2 == 25) q.log4 = 10;
            } else {
                q.log2 = Math.min(35, cur + 1);
                if (q.log2 == 20) q.log4 = 1;
                if (q.log2 == 25) q.log4 = 10;
            }
            saveQuestState(accountKey, q);
            return q;
        }
    }

    private static QuestLogRow claimPcRoomGift(String accountKey, ClientSocket client) {
        String nk = normKey(accountKey);
        int nowSec = (int) (System.currentTimeMillis() / 1000L);
        int startSec = PCROOM_SESSION_START.computeIfAbsent(nk, k -> nowSec);
        int elapsedMin = Math.max(0, (nowSec - startSec) / 60);
        int giftIdx = PCROOM_GIFT_INDEX.getOrDefault(nk, 0) % 7;
        int claimed = PCROOM_CLAIMED_COUNT.getOrDefault(nk, 0);

        if (elapsedMin >= PCROOM_REQUIRED_MINUTES) {
            int itemId;
            String itemLabel;
            switch (giftIdx) {
                case 2 -> { itemId = ITEM_SHIELD; itemLabel = "护盾"; }
                case 4 -> { itemId = ITEM_DART;   itemLabel = "飞镖"; }
                case 6 -> { itemId = ITEM_SPRING; itemLabel = "弹簧"; }
                default -> { itemId = ITEM_NEEDLE; itemLabel = "针"; }
            }
            if (!grantItemsAndGold(accountKey, "quest-pcroom-" + (claimed + 1), 10_000, Map.of(itemId, 10),
                    "[在线计时礼包] 领取第 " + (claimed + 1) + " 份好礼：金币+10,000、" + itemLabel + "x10")) {
                notifyGrantBlocked(client, "《在线计时礼包》");
                return new QuestLogRow(QUEST_ID_PCROOM, 1, giftIdx, startSec, claimed, elapsedMin, 0);
            }
            giftIdx = (giftIdx + 1) % 7;
            claimed++;
            PCROOM_GIFT_INDEX.put(nk, giftIdx);
            PCROOM_CLAIMED_COUNT.put(nk, claimed);
            PCROOM_SESSION_START.put(nk, nowSec);
            elapsedMin = 0;
        }
        return new QuestLogRow(QUEST_ID_PCROOM, 1, giftIdx, PCROOM_SESSION_START.get(nk), claimed, elapsedMin, 0);
    }

    private static QuestLogRow claimNoviceStage(String accountKey, ClientSocket client) {
        synchronized (QUEST_IO_LOCK) {
            QuestStateData q = loadQuestState(accountKey);
            int stage = Math.max(1, Math.min(10, q.noviceStage));
            if (stage <= 9 && isNoviceStageReady(accountKey, stage)) {
                int gold;
                Map<Integer, Integer> items = new LinkedHashMap<>();
                String label;
                switch (stage) {
                    case 1 -> { gold = 5_000;   items.put(ITEM_SHIELD, 5);    label = "护盾x5"; }
                    case 2 -> { gold = 10_000;  items.put(ITEM_NEEDLE, 10);   label = "针x10"; }
                    case 3 -> { gold = 15_000;  items.put(ITEM_SPRING, 10);   label = "弹簧x10"; }
                    case 4 -> { gold = 20_000;  items.put(ITEM_DART, 10);     label = "飞镖x10"; }
                    case 5 -> { gold = 25_000;  items.put(ITEM_GINSENG, 5);   label = "野生山参x5"; }
                    case 6 -> { gold = 30_000;  items.put(ITEM_REMOTE, 10);   label = "遥控水泡x10"; }
                    case 7 -> { gold = 50_000;  items.put(ITEM_HOLLOW, 15);   label = "穿透水泡x15"; }
                    case 8 -> { gold = 80_000;  items.put(ITEM_DRILL, 15);    label = "钻头x15"; }
                    case 9 -> { gold = 100_000; items.put(930000008, 1);      label = "彩虹泡泡"; }
                    default -> { gold = 0; label = ""; }
                }
                if (!grantItemsAndGold(accountKey, "quest-novice-" + stage, gold, items,
                        "[新手9阶指南] 完成第 " + stage + " 阶段：金币+" + gold + "、" + label)) {
                    saveQuestState(accountKey, q);
                    notifyGrantBlocked(client, "《新手9阶指南》第 " + stage + " 阶段");
                    return buildNoviceRow(accountKey, q);
                }
                q.noviceStage = stage + 1;                q.log6 = (int) (System.currentTimeMillis() / 1000L);
                saveQuestState(accountKey, q);
            }
            return buildNoviceRow(accountKey, q);
        }
    }

    private static int noviceStageTarget(int stage) {
        return switch (stage) {
            case 1, 2, 3, 4, 7 -> 1;
            case 5, 6, 8 -> 3;
            case 9 -> 5;
            default -> 1;
        };
    }

    @SuppressWarnings("unchecked")
    private static int noviceStageProgress(String accountKey, int stage) {
        if (stage == 1) return 1;
        try {
            Map<String, Object> ov = ProgressionService.getOverview(accountKey);
            Map<String, Object> st = (Map<String, Object>) ov.get("stats");
            int lv = ((Number) ov.getOrDefault("level", 1)).intValue();
            int shopBuys = st != null ? ((Number) st.getOrDefault("totalShopBuys", 0)).intValue() : 0;
            int matches = st != null ? ((Number) st.getOrDefault("totalMatches", 0)).intValue() : 0;
            int wins = st != null ? ((Number) st.getOrDefault("totalWins", 0)).intValue() : 0;
            int monKills = st != null ? ((Number) st.getOrDefault("totalMonstersKilled", 0)).intValue() : 0;
            int monStages = st != null ? ((Number) st.getOrDefault("totalMonsterStages", 0)).intValue() : 0;
            int bossClears = st != null ? ((Number) st.getOrDefault("totalBossClears", 0)).intValue() : 0;
            return switch (stage) {
                case 2 -> Math.min(1, shopBuys);
                case 3 -> Math.min(1, matches);
                case 4 -> Math.min(1, wins);
                case 5 -> monStages >= 1 ? 3 : Math.min(3, monKills);
                case 6 -> Math.min(3, matches);
                case 7 -> (bossClears >= 1 || matches >= 5) ? 1 : 0;
                case 8 -> Math.min(3, shopBuys + countUnlockedPaidChars(accountKey) * 3);
                case 9 -> lv >= 5 ? 5 : Math.min(5, wins);
                default -> 0;
            };
        } catch (Throwable ignored) {}
        return 0;
    }

    private static boolean isNoviceStageReady(String accountKey, int stage) {
        return noviceStageProgress(accountKey, stage) >= noviceStageTarget(stage);
    }

    private static int countUnlockedPaidChars(String accountKey) {
        int n = 0;
        for (CharacterRegistry.CharDef c : CharacterRegistry.CHARACTERS) {
            if (c.cardItemId() > 0 && !c.experimental() && CharacterRegistry.ownsCharacter(accountKey, c.bomberId())) {
                n++;
            }
        }
        return n;
    }

    private static boolean hasBoughtInShop(String accountKey) {
        try {
            Map<String, Object> ov = ProgressionService.getOverview(accountKey);
            @SuppressWarnings("unchecked")
            Map<String, Object> st = (Map<String, Object>) ov.get("stats");
            if (st != null && ((Number) st.getOrDefault("totalShopBuys", 0)).intValue() > 0) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean grantWelcomeStageReward(String accountKey, int rewardState) {
        int gold = switch (rewardState) {
            case 13 -> 10_000;
            case 21 -> 15_000;
            case 26 -> 20_000;
            case 30 -> 30_000;
            case 34 -> 50_000;
            default -> 0;
        };
        Map<Integer, Integer> items = new LinkedHashMap<>();
        int needles = switch (rewardState) {
            case 21 -> 5;
            case 30 -> 10;
            case 34 -> 20;
            default -> 0;
        };
        int shields = switch (rewardState) {
            case 26 -> 5;
            case 34 -> 10;
            default -> 0;
        };
        if (needles > 0) items.put(ITEM_NEEDLE, needles);
        if (shields > 0) items.put(ITEM_SHIELD, shields);
        String msg = "[原生任务] 领取《熟悉泡泡堂》阶段奖励: 金币+" + gold
            + (needles > 0 ? (" 针x" + needles) : "")
            + (shields > 0 ? (" 护盾x" + shields) : "");
        return grantItemsAndGold(accountKey, "quest-welcome-" + rewardState, gold, items, msg);
    }

    /**
     * P0-4: grants gold + items in ONE mutateAccount transaction that also records an idempotent
     * reward receipt, so a retried claim can never pay out twice. The bag is checked up-front and the
     * grant fails cleanly (no receipt, no state change) instead of writing an unreadable save.
     *
     * @return true when the reward is granted now OR was already granted earlier (safe to advance state)
     */
    private static boolean grantItemsAndGold(String accountKey, String receipt, int gold, Map<Integer, Integer> items, String noticeMsg) {
        if (accountKey == null || accountKey.isBlank()) return false;
        String safeReceipt = sanitizeReceipt(receipt);
        final boolean[] alreadyGranted = {false};
        try {
            Map<Integer, Integer> added = new LinkedHashMap<>();
            LocalShopAccount next = GmService.mutateAccountPublic(accountKey, old -> {
                if (safeReceipt != null && old.getRewardReceipts().contains(safeReceipt)) {
                    alreadyGranted[0] = true;
                    return old;
                }
                Map<Integer, Integer> bag = new LinkedHashMap<>(old.getItems());
                int cap = GmService.bagCapacityFor(bag.keySet());
                int neededNewStacks = 0;
                for (int id : items.keySet()) {
                    if (!bag.containsKey(id)) neededNewStacks++;
                }
                if (bag.size() + neededNewStacks > cap) {
                    throw new IllegalStateException(
                        "背包已满（上限 " + cap + " 格），请先清理背包后重新领取");
                }
                for (Map.Entry<Integer, Integer> e : items.entrySet()) {
                    int id = e.getKey();
                    int cnt = e.getValue();
                    boolean existed = bag.containsKey(id);
                    int nextQty = (id >= 900000000) ? 1 : Math.min(999, bag.getOrDefault(id, 0) + cnt);
                    bag.put(id, nextQty);
                    if (!existed || id < 900000000) {
                        added.put(id, nextQty);
                    }
                }
                List<String> receipts = new ArrayList<>(old.getRewardReceipts());
                if (safeReceipt != null && !receipts.contains(safeReceipt)) {
                    receipts.add(safeReceipt);
                    while (receipts.size() > 128) receipts.remove(0);
                }
                long totalGold = (long) old.getLucci() + Math.max(0, gold);
                int clampedGold = (int) Math.min(9_999_999L, Math.max(0L, totalGold));
                return old.copy(
                    clampedGold,
                    Collections.unmodifiableMap(bag),
                    old.getEquipment(),
                    old.getTotalExperience(),
                    Collections.unmodifiableList(receipts)
                );
            });
            if (alreadyGranted[0]) {
                return true;
            }
            GmService.syncAccountPublic(accountKey, next, gold > 0, false, added, false, noticeMsg);
            GmService.log(noticeMsg + " account=" + accountKey + " receipt=" + safeReceipt);
            return true;
        } catch (Throwable t) {
            String reason = t.getMessage() != null ? t.getMessage() : t.toString();
            System.err.println("[GM-Quest] 发奖未写入(保持可重试): " + reason);
            recordEvent("发奖未写入(保持可重试): " + reason);
            return false;
        }
    }

    /** Reward receipts must stay [A-Za-z0-9-]{1,80} so they survive every storage path. */
    private static String sanitizeReceipt(String receipt) {
        if (receipt == null || receipt.isBlank()) return null;
        String cleaned = receipt.trim().replaceAll("[^A-Za-z0-9-]", "-");
        if (cleaned.length() > 80) cleaned = cleaned.substring(0, 80);
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static void notifyGrantBlocked(ClientSocket client, String what) {
        String msg = "[领奖失败] " + what + "奖励未能入包（背包已满），请清理背包后再次点击领取";
        recordEvent(msg);
        if (client != null && client.ch != null && client.ch.isActive()) {
            client.ch.eventLoop().execute(() -> {
                if (client.ch != null && client.ch.isActive()) {
                    GmService.safeSendStageNotice(client, msg);
                }
            });
        }
    }

    private static void push245(ClientSocket client, QuestLogRow row) {
        push245(client, row, 0);
    }

    private static void push245(ClientSocket client, QuestLogRow row, int playerSlot) {
        if (client != null && client.ch != null && client.ch.isActive()) {
            client.ch.eventLoop().execute(() -> {
                if (client.ch.isActive()) client.send(buildQuestSync245ForRow(row, playerSlot));
            });
        }
    }

    private static String firstAccountKey(ClientSocket client) {
        return slotAccountKey(client, 0);
    }

    private static String slotAccountKey(ClientSocket client, int slot) {
        if (client == null || client.getUsers().isEmpty()) return "";
        int idx = (slot >= 0 && slot < client.getUsers().size()) ? slot : 0;
        User u = client.getUsers().get(idx);
        return (u != null && u.getAccountKey() != null) ? u.getAccountKey() : "";
    }

    private static String normKey(String accountKey) {
        return accountKey == null ? "default" : accountKey.trim().toLowerCase(Locale.ROOT);
    }

    // ==================== Quest State Persistence ====================

    private static Path questStatePath(String accountKey) {
        String norm = normKey(accountKey);
        String hash;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(norm.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", digest[i]));
            hash = sb.toString();
        } catch (Throwable t) {
            hash = Integer.toHexString(norm.hashCode());
        }
        return Path.of(System.getProperty("bnbemu.accountsDir", "data/local-accounts"))
            .resolve("gm-progress").resolve(hash + ".quest.properties");
    }

    public static QuestStateData loadQuestState(String accountKey) {
        QuestStateData q = new QuestStateData();
        if (accountKey == null || accountKey.isBlank()) return q;
        Path file = questStatePath(accountKey);
        if (!Files.exists(file)) {
            q.log5 = (int) (System.currentTimeMillis() / 1000L);
            return q;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
            q.questId = parseInt(p.getProperty("questId"), QUEST_ID_WELCOME);
            q.log1 = parseInt(p.getProperty("log1"), 0);
            q.log2 = Math.max(0, Math.min(35, parseInt(p.getProperty("log2"), 0)));
            q.log3 = Math.max(0, parseInt(p.getProperty("log3"), 0));
            q.log4 = Math.max(0, parseInt(p.getProperty("log4"), 0));
            q.log5 = parseInt(p.getProperty("log5"), (int) (System.currentTimeMillis() / 1000L));
            q.log6 = parseInt(p.getProperty("log6"), 0);
            q.noviceStage = Math.max(1, Math.min(10, parseInt(p.getProperty("noviceStage"), 1)));
            String claimed = p.getProperty("claimed", "");
            for (String s : claimed.split(",")) {
                if (!s.isBlank()) q.claimedRewardStates.add(parseInt(s.trim(), -1));
            }
        } catch (Throwable ignored) {}
        return q;
    }

    public static void saveQuestState(String accountKey, QuestStateData q) {
        if (accountKey == null || accountKey.isBlank()) return;
        Path tmp = null;
        try {
            Path file = questStatePath(accountKey);
            Files.createDirectories(file.getParent());
            Properties p = new Properties();
            p.setProperty("questId", String.valueOf(q.questId));
            p.setProperty("log1", String.valueOf(q.log1));
            p.setProperty("log2", String.valueOf(q.log2));
            p.setProperty("log3", String.valueOf(q.log3));
            p.setProperty("log4", String.valueOf(q.log4));
            p.setProperty("log5", String.valueOf(q.log5));
            p.setProperty("log6", String.valueOf(q.log6));
            p.setProperty("noviceStage", String.valueOf(q.noviceStage));
            StringBuilder sb = new StringBuilder();
            for (Integer st : q.claimedRewardStates) {
                if (st > 0) {
                    if (sb.length() > 0) sb.append(",");
                    sb.append(st);
                }
            }
            p.setProperty("claimed", sb.toString());
            // P0-4: write to a sibling .tmp first, then atomically swap it in, so a crash mid-write can
            // never leave a truncated/partially flushed quest file behind.
            tmp = Files.createTempFile(file.getParent(), "quest-", ".tmp");
            try (OutputStream out = Files.newOutputStream(tmp)) {
                p.store(out, "PopTag Native Quest state");
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
        } catch (Throwable t) {
            System.err.println("[GM-Quest] saveQuestState error: " + t.getMessage());
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (Throwable ignored) {}
            }
        }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable ignored) { return def; }
    }

    // ==================== Debug Overview & Init.xml Switches ====================

    private static void recordEvent(String msg) {
        String ts = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
        RECENT_EVENTS.addFirst(ts + " " + msg);
        while (RECENT_EVENTS.size() > 25) RECENT_EVENTS.removeLast();
    }

    /**
     * P2-2: builds and validates the gm-progress directory before the network listener starts, so the
     * quest engine is fully ready (and any permission problem surfaces at boot, not mid-claim).
     */
    public static void prewarm() {
        try {
            Path dir = Path.of(System.getProperty("bnbemu.accountsDir", "data/local-accounts")).resolve("gm-progress");
            Files.createDirectories(dir);
            System.out.println("[GM-Quest] 原生任务进度目录已就绪: " + dir.toAbsolutePath());
        } catch (Throwable t) {
            System.err.println("[GM-Quest] 原生任务进度目录初始化失败: " + t);
        }
    }

    public static Path resolveInitXmlPath() {        String cdir = System.getProperty("bnbemu.clientDir", "../client");
        return Path.of(cdir, "xml", "init", "Init.xml").normalize().toAbsolutePath();
    }

    public static Map<String, Object> getSystemsOverview(String accountKey) {
        Map<String, Boolean> rawFlags = readInitXmlFlags(resolveInitXmlPath());
        List<Map<String, Object>> switches = new ArrayList<>();
        for (SwitchMeta sm : SWITCH_META) {
            boolean enabled = rawFlags.getOrDefault(sm.name, true);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", sm.name);
            row.put("zhTitle", sm.zhTitle);
            row.put("note", sm.note);
            row.put("offlineReady", sm.offlineReady);
            row.put("enabled", enabled);
            switches.add(row);
        }

        QuestStateData q = loadQuestState(accountKey);
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("s67Sent", CNT_S67_SENT.get());
        stats.put("s78Sent", CNT_S78_SENT.get());
        stats.put("s244Sent", CNT_S244_SENT.get());
        stats.put("s245Sent", CNT_S245_SENT.get());
        stats.put("c43Recv", CNT_C43.get());
        stats.put("c302Recv", CNT_C302.get());
        stats.put("c363Recv", CNT_C363.get());
        stats.put("gameEvents", CNT_EVENT.get());
        stats.put("questStageState", q.log2);
        stats.put("questRewardsClaimed", q.log1);
        stats.put("noviceStage", q.noviceStage);
        stats.put("pcRoomEnabled", isPcRoomQuestAvailable());
        stats.put("noviceEnabled", isNoviceQuestAvailable());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("nativeQuestEnabled", nativeQuestEnabled);
        out.put("initXmlPath", resolveInitXmlPath().toString());
        out.put("switches", switches);
        out.put("stats", stats);
        out.put("recentEvents", new ArrayList<>(RECENT_EVENTS));
        return out;
    }

    public static synchronized Map<String, Object> updateSystems(Map<String, Object> body) throws Exception {
        if (body.containsKey("nativeQuestEnabled")) {
            nativeQuestEnabled = GmJson.boolVal(body, "nativeQuestEnabled", nativeQuestEnabled);
            GmService.log("更新原生任务配置下发开关 nativeQuestEnabled=" + nativeQuestEnabled);
        }
        String questAction = GmJson.str(body, "questAction", "").trim();
        String acc = GmJson.str(body, "accountKey", "").trim();
        if (!questAction.isEmpty() && !acc.isEmpty()) {
            synchronized (QUEST_IO_LOCK) {
                QuestStateData q = loadQuestState(acc);
                if ("reset".equals(questAction)) {
                    q = new QuestStateData();
                    q.log5 = (int) (System.currentTimeMillis() / 1000L);
                } else if ("advance".equals(questAction)) {
                    q = advanceOnButtonClick(acc, null);
                } else if ("pcroom_ready".equals(questAction)) {
                    int nowSec = (int) (System.currentTimeMillis() / 1000L);
                    PCROOM_SESSION_START.put(normKey(acc), nowSec - PCROOM_REQUIRED_MINUTES * 60 - 5);
                }
                saveQuestState(acc, q);
            }
            for (ClientSocket cs : GmBootstrap.ACTIVE_SOCKETS) {
                if (cs != null && cs.ch != null && cs.ch.isActive() && acc.equalsIgnoreCase(firstAccountKey(cs))) {
                    QuestStateData q2 = loadQuestState(acc);
                    List<QuestLogRow> rows = buildAllQuestRows(acc, q2);
                    cs.ch.eventLoop().execute(() -> {
                        if (cs.ch.isActive()) cs.send(new QuestSync244Pkt(rows));
                    });
                }
            }
        }
        String swName = GmJson.str(body, "switchName", "").trim();
        if (!swName.isEmpty()) {
            boolean swVal = GmJson.boolVal(body, "switchEnabled", true);
            writeInitXmlFlag(resolveInitXmlPath(), swName, swVal);
            GmService.log("更新客户端 Init.xml 开关 " + swName + "=" + (swVal ? "1" : "0") + "（重开客户端生效）");
        }
        return getSystemsOverview(acc);
    }

    private static Map<String, Boolean> readInitXmlFlags(Path xmlPath) {
        Map<String, Boolean> map = new LinkedHashMap<>();
        if (!Files.exists(xmlPath)) return map;
        try {
            String xml = Files.readString(xmlPath, StandardCharsets.UTF_8);
            Pattern p = Pattern.compile("<info\\s+name=\"([^\"]+)\"\\s+attr0=\"([01])\"\\s*/>");
            Matcher m = p.matcher(xml);
            while (m.find()) {
                map.put(m.group(1), "1".equals(m.group(2)));
            }
        } catch (Throwable ignored) {}
        return map;
    }

    private static void writeInitXmlFlag(Path xmlPath, String name, boolean enabled) throws Exception {
        if (!Files.exists(xmlPath)) throw new IllegalStateException("找不到客户端配置: " + xmlPath);
        boolean valid = SWITCH_META.stream().anyMatch(s -> s.name.equals(name));
        if (!valid) throw new IllegalArgumentException("不支持的开关名称: " + name);

        Path bak = xmlPath.resolveSibling("Init.xml.bak");
        if (!Files.exists(bak)) {
            Files.copy(xmlPath, bak);
        }
        String xml = Files.readString(xmlPath, StandardCharsets.UTF_8);
        String targetAttr = enabled ? "1" : "0";
        Pattern p = Pattern.compile("(<info\\s+name=\"" + Pattern.quote(name) + "\"\\s+attr0=\")([01])(\"\\s*/>)");
        Matcher m = p.matcher(xml);
        String updated;
        if (m.find()) {
            updated = m.replaceFirst("$1" + targetAttr + "$3");
        } else {
            updated = xml.replace("</init>", "\t<info name=\"" + name + "\" attr0=\"" + targetAttr + "\"/>\r\n</init>");
        }
        Files.writeString(xmlPath, updated, StandardCharsets.UTF_8);
    }

    // ==================== Wire Packets: S67 (qstr.ssd), S244 & S245 ====================

    public record QuestLogRow(int questId, int log1, int log2, int log3, int log4, int log5, int log6) {}

    /**
     * S->C 67 (0x43): QuestStringTable (`qstr.ssd`) for CA.exe CQuestStringMan (0x004f8ae7 -> 0x006c3cad -> 0x006c3b5a).
     * Exact same SSD envelope & XOR transform as LocalSystemText (`csysstr.ssd`).
     */
    public static final class QuestStringTable67Pkt implements PKT {
        private final byte[] encodedBlob;

        public QuestStringTable67Pkt(Map<String, String> entries) {
            this.encodedBlob = buildSsdStringTableBlob(entries);
        }

        public byte[] getEncodedBlob() {
            return encodedBlob;
        }

        @Override
        public void encode(SendPacketBase out) {
            out.Encode1Bool(true);
            out.Encode4(encodedBlob.length);
            out.EncodeBuffer(encodedBlob);
        }
    }

    public static byte[] buildSsdStringTableBlob(Map<String, String> entries) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeLe(body, entries.size(), 2);
        for (Map.Entry<String, String> e : entries.entrySet()) {
            byte[] kb = e.getKey().getBytes(GBK);
            byte[] vb = e.getValue().getBytes(GBK);
            writeLe(body, kb.length, 4);
            body.write(kb, 0, kb.length);
            writeLe(body, vb.length, 4);
            body.write(vb, 0, vb.length);
        }
        byte[] rawBody = body.toByteArray();
        int len = rawBody.length + 1;
        byte[] envelope = new byte[6 + rawBody.length];
        envelope[0] = 0x18;
        envelope[1] = (byte) (len & 0xFF);
        envelope[2] = (byte) ((len >>> 8) & 0xFF);
        envelope[3] = (byte) ((len >>> 16) & 0xFF);
        envelope[4] = 0;
        envelope[5] = 0;
        System.arraycopy(rawBody, 0, envelope, 6, rawBody.length);
        return transformSsd(envelope, false);
    }

    private static void writeLe(ByteArrayOutputStream out, int value, int bytes) {
        for (int i = 0; i < bytes; i++) {
            out.write((value >>> (i * 8)) & 0xFF);
        }
    }

    private static byte[] transformSsd(byte[] bytes, boolean decode) {
        byte[] result = Arrays.copyOf(bytes, bytes.length);
        int offset = 0;
        while (offset + 4 <= bytes.length) {
            int val = 0;
            for (int i = 0; i < 4; i++) {
                int idx = decode ? i : (3 - i);
                val = (val << 8) | (bytes[offset + idx] & 0xFF);
            }
            val ^= 0x96ca5395;
            for (int i = 0; i < 4; i++) {
                int shift = decode ? (i * 8) : ((3 - i) * 8);
                result[offset + i] = (byte) ((val >>> shift) & 0xFF);
            }
            offset += 4;
        }
        if (offset + 2 <= bytes.length) {
            int val = 0;
            for (int i = 0; i < 2; i++) {
                int idx = decode ? i : (1 - i);
                val = (val << 8) | (bytes[offset + idx] & 0xFF);
            }
            val ^= 0xa569;
            for (int i = 0; i < 2; i++) {
                int shift = decode ? (i * 8) : ((1 - i) * 8);
                result[offset + i] = (byte) ((val >>> shift) & 0xFF);
            }
            offset += 2;
        }
        if (offset < bytes.length) {
            result[offset] = (byte) ((bytes[offset] & 0xFF) ^ 0x5a);
        }
        return result;
    }

    private static void encodeUserQuestLog40(SendPacketBase out, QuestLogRow q) {
        out.Encode4(q.questId); // +0x00 questId
        out.Encode4(q.log1);    // +0x04 Log1
        out.Encode4(q.log2);    // +0x08 Log2
        out.Encode4(q.log3);    // +0x0c Log3
        out.Encode4(q.log4);    // +0x10 Log4
        out.Encode4(q.log5);    // +0x14 Log5
        out.Encode4(q.log6);    // +0x18 Log6
        out.Encode4(0);         // +0x1c category/type (0=clickable active)
        out.Encode4(1);         // +0x20 QuestState
        out.Encode4(0);         // +0x24 finishedFlag (0=visible in quest list)
    }

    /** S->C 244 (0xF4): Full CUserQuestLogMan sync (verified at CA.exe 0x005f2b26 -> 0x006ad684). */
    public static final class QuestSync244Pkt implements PKT {
        private final List<QuestLogRow> rows;
        private final int playerSlot;
        public QuestSync244Pkt(List<QuestLogRow> rows) {
            this(rows, 0);
        }
        public QuestSync244Pkt(List<QuestLogRow> rows, int playerSlot) {
            this.rows = rows;
            this.playerSlot = Math.max(0, Math.min(playerSlot, 1));
        }
        @Override
        public void encode(SendPacketBase out) {
            int nowSec = (int) (System.currentTimeMillis() / 1000L);
            out.Encode1(playerSlot);  // slotIndex = real 1P/2P slot
            out.Encode4(nowSec);     // timestamp
            out.Encode4(rows.size());// quest count
            for (QuestLogRow r : rows) {
                encodeUserQuestLog40(out, r);
            }
            out.Encode4(0);          // repeat/daily string entries
            out.Encode4(0);          // complete list 1 entries
            out.Encode4(0);          // complete list 2 entries
            out.Encode1(0);          // guild quest flag = 0
        }
    }

    /** S->C 245 (0xF5): Single CUserQuestLog update (verified at CA.exe 0x005f2ad9 -> 0x006ac362). */
    public static final class QuestSync245Pkt implements PKT {
        private final QuestLogRow row;
        private final int playerSlot;
        public QuestSync245Pkt(QuestLogRow row) {
            this(row, 0);
        }
        public QuestSync245Pkt(QuestLogRow row, int playerSlot) {
            this.row = row;
            this.playerSlot = Math.max(0, Math.min(playerSlot, 1));
        }
        @Override
        public void encode(SendPacketBase out) {
            int nowSec = (int) (System.currentTimeMillis() / 1000L);
            out.Encode1(playerSlot);  // slotIndex = real 1P/2P slot
            out.Encode4(nowSec);  // timestamp
            encodeUserQuestLog40(out, row);
        }
    }
}
