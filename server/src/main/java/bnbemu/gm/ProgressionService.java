package bnbemu.gm;

import bnbemu.netty.ClientSocket;
import bnbemu.server.LocalEconomy;
import bnbemu.server.LocalMonster;
import bnbemu.server.LocalMonsterStage;
import bnbemu.server.LocalShop;
import bnbemu.server.LocalShopAccount;
import bnbemu.server.LocalShopStore;
import bnbemu.server.Room;
import bnbemu.server.Slot;
import bnbemu.server.SlotKt;
import bnbemu.server.User;
import kotlin.Pair;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Classic CN PopTag (盛大/盛趣 泡泡堂风格) Level-Up Rewards, Milestone Packs, and Quest System.
 *
 * Persists per-account progress under data/local-accounts/gm-progress/<sha256>.properties,
 * completely isolated from upstream account files so saves stay 100% compatible.
 */
public final class ProgressionService {
    private static final int ITEM_NEEDLE = 10000;
    private static final int ITEM_SHIELD = 10001;
    private static final int ITEM_GINSENG = 10002;
    private static final int ITEM_SPRING = 10005;
    private static final int ITEM_DART = 10010;
    private static final int ITEM_HOLLOW = 10024;
    private static final int ITEM_REMOTE = 60278;
    private static final int ITEM_DRILL = 90177;
    private static final int ITEM_BAG_EXP = LocalShopStore.BAG_EXPANSION_ID;

    private static volatile boolean levelRewardsEnabled = true;
    private static volatile boolean autoClaimMilestones = false;
    private static volatile boolean autoClaimQuests = false;
    private static volatile boolean configLoaded = false;

    private static final Map<String, Queue<String>> PENDING_NOTICES = new ConcurrentHashMap<>();
    private static final Object IO_LOCK = new Object();

    private ProgressionService() {}

    public record RewardItem(int itemId, int count, String label) {}

    public record MilestoneDef(int level, String title, int gold, List<RewardItem> items) {}

    public record QuestDef(
        String id,
        String category,    // "beginner", "daily", "achievement"
        String title,
        String desc,
        String metric,      // "always", "shopBuys", "matches", "monsterStages", "wins", "level", "dailyWins", "dailyMatches", "dailyMonsters", "dailyBoss", "totalMonsters", "totalBoss"
        int target,
        int gold,
        int exp,
        List<RewardItem> items
    ) {}

    private static final List<MilestoneDef> MILESTONES = List.of(
        new MilestoneDef(2,   "新手启航礼", 5_000,   List.of(ri(ITEM_NEEDLE, 5, "针"), ri(ITEM_SPRING, 3, "弹簧"))),
        new MilestoneDef(3,   "泡泡学徒礼", 8_000,   List.of(ri(ITEM_SHIELD, 5, "护盾"), ri(ITEM_DART, 5, "飞镖"))),
        new MilestoneDef(5,   "泡泡新秀礼", 15_000,  List.of(ri(930000001, 1, "星光灿烂泡泡"), ri(ITEM_NEEDLE, 10, "针"))),
        new MilestoneDef(7,   "精灵派对礼", 20_000,  List.of(ri(2045, 1, "花环"), ri(ITEM_GINSENG, 5, "野生山参"))),
        new MilestoneDef(10,  "十级进阶礼", 30_000,  List.of(ri(930000007, 1, "轻盈薄荷泡泡"), ri(ITEM_BAG_EXP, 1, "背包扩容卡"), ri(ITEM_NEEDLE, 15, "针"))),
        new MilestoneDef(15,  "彩虹之星礼", 50_000,  List.of(ri(930000008, 1, "彩虹泡泡"), ri(ITEM_SHIELD, 10, "护盾"))),
        new MilestoneDef(20,  "萌宠角色礼", 80_000,  List.of(ri(2047, 1, "小鸡快跑"), ri(2082, 1, "蓝妹妹使用权"))),
        new MilestoneDef(30,  "水玲珑典藏", 120_000, List.of(ri(930000013, 1, "水玲珑泡泡"), ri(ITEM_REMOTE, 10, "遥控水泡"))),
        new MilestoneDef(50,  "七彩达人礼", 200_000, List.of(ri(930000014, 1, "七彩泡泡"), ri(2044, 1, "生日蛋糕"), ri(ITEM_NEEDLE, 30, "针"))),
        new MilestoneDef(80,  "魔幻双泡礼", 300_000, List.of(ri(930000016, 1, "红色魔幻泡泡"), ri(930000017, 1, "蓝色魔幻泡泡"))),
        new MilestoneDef(100, "百级荣耀礼", 500_000, List.of(ri(2048, 1, "皇冠"), ri(930000018, 1, "超级圣诞泡泡"), ri(ITEM_SHIELD, 30, "护盾"))),
        new MilestoneDef(150, "梦幻城堡礼", 600_000, List.of(ri(930000019, 1, "梦幻城堡泡泡"), ri(2049, 1, "小王子"))),
        new MilestoneDef(200, "地魔觉醒礼", 800_000, List.of(ri(930000015, 1, "地魔泡泡"), ri(ITEM_HOLLOW, 30, "穿透水泡"))),
        new MilestoneDef(300, "金色年华礼", 1_000_000, List.of(ri(930000011, 1, "金色年华泡泡"), ri(ITEM_DRILL, 30, "钻头"))),
        new MilestoneDef(500, "泡泡传奇礼", 1_500_000, List.of(ri(970020100, 1, "宝宝绿围巾"), ri(970020101, 1, "燕尾服"))),
        new MilestoneDef(720, "至尊满级典藏", 2_000_000, List.of(ri(ITEM_NEEDLE, 99, "针"), ri(ITEM_SHIELD, 99, "护盾"), ri(ITEM_SPRING, 99, "弹簧"), ri(ITEM_DART, 99, "飞镖")))
    );

    private static final List<QuestDef> QUESTS = List.of(
        // Beginner quests (inspired by classic CN PopTag 新手任务)
        new QuestDef("bg_welcome",  "beginner", "熟悉泡泡堂",     "登录进入泡泡堂即可完成新手报到", "always",        1,  3_000,  0,     List.of(ri(ITEM_NEEDLE, 5, "针"))),
        new QuestDef("bg_shop",     "beginner", "商城初体验",     "在商城购买任意 1 件道具",       "shopBuys",      1,  5_000,  1_000, List.of(ri(ITEM_SHIELD, 5, "护盾"))),
        new QuestDef("bg_match3",   "beginner", "激战新秀",       "完成任意模式对局 3 场",         "matches",       3,  10_000, 1_500, List.of(ri(ITEM_NEEDLE, 10, "针"))),
        new QuestDef("bg_monster3", "beginner", "怪物模式初探",   "通关怪物 / Boss 关卡 3 次",     "monsterStages", 3,  15_000, 2_000, List.of(ri(ITEM_SHIELD, 10, "护盾"))),
        new QuestDef("bg_win3",     "beginner", "初露锋芒",       "取得对局胜利 3 场",             "wins",          3,  20_000, 2_000, List.of(ri(2045, 1, "花环"))),
        new QuestDef("bg_lv10",     "beginner", "泡泡堂十级达人", "角色等级达到 Lv.10",            "level",         10, 30_000, 0,     List.of(ri(ITEM_SPRING, 10, "弹簧"), ri(ITEM_DART, 10, "飞镖"))),

        // Daily quests (reset daily yyyy-MM-dd)
        new QuestDef("dy_first_win","daily", "每日首胜",         "今日赢得 1 场对局胜利",          "dailyWins",     1,  15_000, 1_500, List.of(ri(ITEM_NEEDLE, 5, "针"))),
        new QuestDef("dy_play3",    "daily", "每日活跃达人",     "今日完成 3 场对局",              "dailyMatches",  3,  25_000, 2_000, List.of(ri(ITEM_SHIELD, 5, "护盾"))),
        new QuestDef("dy_mon10",    "daily", "每日怪物清道夫",   "今日在怪物模式击败 10 只怪物",    "dailyMonsters", 10, 20_000, 2_000, List.of(ri(ITEM_DART, 5, "飞镖"))),
        new QuestDef("dy_boss1",    "daily", "每日 Boss 讨伐",   "今日通关 1 次 Boss 关卡",        "dailyBoss",     1,  50_000, 3_000, List.of(ri(ITEM_GINSENG, 5, "野生山参"))),

        // PVE / Achievement quests
        new QuestDef("ach_mon50",   "achievement", "怪物猎人",   "累计击败 50 只怪物",             "totalMonsters", 50, 80_000,  5_000,  List.of(ri(ITEM_HOLLOW, 15, "穿透水泡"))),
        new QuestDef("ach_boss5",   "achievement", "Boss 征服者","累计通关 5 次 Boss 关卡",        "totalBoss",     5,  150_000, 10_000, List.of(ri(2048, 1, "皇冠"))),
        new QuestDef("ach_win20",   "achievement", "常胜将军",   "累计赢得 20 场胜利",             "wins",          20, 200_000, 12_000, List.of(ri(930000008, 1, "彩虹泡泡"))),
        new QuestDef("ach_lv100",   "achievement", "百级传奇",   "角色等级达到 Lv.100",            "level",         100,500_000, 0,      List.of(ri(930000018, 1, "超级圣诞泡泡")))
    );

    private static RewardItem ri(int id, int count, String label) {
        return new RewardItem(id, count, label);
    }

    // ==================== Lifecycle Hooks (called by GmBootstrap / GmService) ====================

    public static void onGameResultSent(ClientSocket client) {
        if (client == null) return;
        int mode = Room.INSTANCE.getLocalGameMode();
        if (mode == 15) return; // Solo practice gives no progression
        boolean isMonster = (mode == 14);
        boolean isBossStage = isMonster && currentStageHasBoss();

        // Determine if human side won (in monster mode, check all alive or gameResult win; fallback check alive humans)
        boolean humanWon = false;
        for (Slot s : Room.INSTANCE.getSlots()) {
            if (s.getUser() != null && SlotKt.isAlive(s)) {
                humanWon = true;
                break;
            }
        }
        if (isMonster && Boolean.TRUE.equals(GmService.readRoomFlag("monsterTransitionPending"))) {
            humanWon = true;
        }

        Set<String> seen = new HashSet<>();
        for (User u : client.getUsers()) {
            if (u == null) continue;
            String key = u.getAccountKey();
            if (!seen.add(key.toLowerCase(Locale.ROOT))) continue;
            try {
                recordMatchResult(key, client, humanWon, isMonster, isBossStage);
            } catch (Throwable t) {
                System.err.println("[GM-Prog] onGameResultSent error: " + t.getMessage());
            }
        }
    }

    public static void onShopPurchased(ClientSocket client) {
        onShopPurchased(client, 0);
    }

    /** P1-8: attribute a purchase to the real shopPlayerIndex that sent C267, not always 1P. */
    public static void onShopPurchased(ClientSocket client, int playerSlot) {
        if (client == null || client.getUsers().isEmpty()) return;
        int idx = (playerSlot >= 0 && playerSlot < client.getUsers().size()) ? playerSlot : 0;
        User u = client.getUsers().get(idx);
        if (u == null) return;
        try {
            String key = u.getAccountKey();
            synchronized (IO_LOCK) {
                ensureConfigLoaded();
                PlayerProgress p = loadProgress(key, currentLevel(key));
                p.totalShopBuys++;
                saveProgress(key, p);
                checkAutoClaimsAndLevel(key, client, p, true);
            }
        } catch (Throwable t) {
            System.err.println("[GM-Prog] onShopPurchased error: " + t.getMessage());
        }
    }

    public static void onMonsterDestroyed(ClientSocket client) {
        if (client == null || client.getUsers().isEmpty()) return;
        onMonstersKilled(client, 1);
    }

    public static void onMonstersKilled(ClientSocket client, int count) {
        if (client == null || count <= 0) return;
        Set<String> seen = new HashSet<>();
        for (User u : client.getUsers()) {
            if (u == null) continue;
            String key = u.getAccountKey();
            if (!seen.add(key.toLowerCase(Locale.ROOT))) continue;
            try {
                synchronized (IO_LOCK) {
                    ensureConfigLoaded();
                    PlayerProgress p = loadProgress(key, currentLevel(key));
                    p.totalMonstersKilled += count;
                    p.dailyMonstersKilled += count;
                    saveProgress(key, p);
                    checkAutoClaimsAndLevel(key, client, p, false);
                }
            } catch (Throwable ignored) {}
        }
    }

    public static void onLevelChangedExternally(String accountKey, int newLevel) {
        if (accountKey == null || accountKey.isBlank()) return;
        try {
            synchronized (IO_LOCK) {
                ensureConfigLoaded();
                PlayerProgress p = loadProgress(accountKey, newLevel);
                if (newLevel > p.lastRewardedLevel && levelRewardsEnabled) {
                    // Don't flood 700 levels of per-level gifts if user jumped to Lv.720 via GM;
                    // just update lastRewardedLevel so milestones remain cleanly claimable!
                    if (newLevel - p.lastRewardedLevel > 10) {
                        p.lastRewardedLevel = newLevel;
                        saveProgress(accountKey, p);
                        return;
                    }
                    checkAutoClaimsAndLevel(accountKey, null, p, true);
                } else {
                    p.lastRewardedLevel = Math.min(p.lastRewardedLevel, newLevel);
                    saveProgress(accountKey, p);
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void flushPendingNotices(ClientSocket client) {
        if (client == null || client.getUsers().isEmpty()) return;
        for (User u : client.getUsers()) {
            if (u == null) continue;
            Queue<String> q = PENDING_NOTICES.get(norm(u.getAccountKey()));
            if (q == null || q.isEmpty()) continue;
            StringBuilder merged = new StringBuilder();
            String msg;
            int cnt = 0;
            while ((msg = q.poll()) != null && cnt < 3) {
                if (merged.length() > 0) merged.append(" | ");
                merged.append(msg);
                cnt++;
            }
            if (merged.length() > 0) {
                GmService.safeSendStageNotice(client, merged.toString());
            }
        }
    }

    // ==================== Core Progression Engine ====================

    private static void recordMatchResult(String accountKey, ClientSocket client, boolean won, boolean isMonster, boolean isBossStage) throws Exception {
        synchronized (IO_LOCK) {
            ensureConfigLoaded();
            int curLv = currentLevel(accountKey);
            PlayerProgress p = loadProgress(accountKey, curLv);
            p.totalMatches++;
            p.dailyMatches++;
            if (won) {
                p.totalWins++;
                p.dailyWins++;
                if (isMonster) {
                    p.totalMonsterStages++;
                    if (isBossStage) {
                        p.totalBossClears++;
                        p.dailyBossClears++;
                    }
                }
            }
            saveProgress(accountKey, p);
            checkAutoClaimsAndLevel(accountKey, client, p, false);
        }
    }

    private static void checkAutoClaimsAndLevel(String accountKey, ClientSocket client, PlayerProgress p, boolean allowImmediateNotice) throws Exception {
        int curLv = currentLevel(accountKey);
        int prevRewarded = p.lastRewardedLevel;
        List<String> notices = new ArrayList<>();

        // 1. Auto level-up rewards for every level gained organically (1..10 levels at once)
        if (levelRewardsEnabled && curLv > p.lastRewardedLevel) {
            int startLv = p.lastRewardedLevel + 1;
            int gainedLevels = Math.min(curLv - p.lastRewardedLevel, 10);
            int totalGold = 0;
            int totalNeedle = 0;
            int totalShield = 0;
            for (int lv = startLv; lv < startLv + gainedLevels; lv++) {
                totalGold += Math.min(50_000, 1_500 + lv * 200);
                totalNeedle += 2;
                totalShield += 1;
            }
            List<RewardItem> levelItems = List.of(
                ri(ITEM_NEEDLE, totalNeedle, "针"),
                ri(ITEM_SHIELD, totalShield, "护盾")
            );
            grantBundle(accountKey, "prog-lv-" + curLv, totalGold, 0, levelItems, null);
            p.lastRewardedLevel = curLv;
            notices.add("[升级奖励] 恭喜升至 Lv." + curLv + "！获赠 +" + totalGold + "金币、针x" + totalNeedle + "、护盾x" + totalShield);
            GmService.log("发放升级奖励 account=" + accountKey + " Lv." + curLv + " gold=" + totalGold);
        } else if (curLv > p.lastRewardedLevel) {
            p.lastRewardedLevel = curLv;
        }

        // 2. Auto-claim milestone packs if enabled (only newly crossed milestones, never spam historical ones)
        if (autoClaimMilestones && curLv > prevRewarded) {
            for (MilestoneDef m : MILESTONES) {
                if (m.level > prevRewarded && m.level <= curLv && !p.claimedMilestones.contains(m.level)) {
                    String summary = grantBundle(accountKey, "prog-ms-" + m.level, m.gold, 0, m.items, null);
                    p.claimedMilestones.add(m.level);
                    notices.add("[等级礼包] Lv." + m.level + " " + m.title + " 已发放(" + summary + ")");
                    GmService.log("自动发放等级礼包 account=" + accountKey + " Lv." + m.level + " " + m.title);
                }
            }
        }

        // 3. Auto-claim quests if enabled
        if (autoClaimQuests) {
            for (QuestDef q : QUESTS) {
                if (isQuestClaimed(p, q)) continue;
                if (metricValue(p, curLv, q.metric) >= q.target) {
                    String summary = grantBundle(accountKey, "prog-q-" + q.id, q.gold, q.exp, q.items, null);
                    markQuestClaimed(p, q);
                    notices.add("[任务完成] " + q.title + " 奖励已发放(" + summary + ")");
                    GmService.log("自动完成任务 account=" + accountKey + " quest=" + q.id);
                }
            }
        }

        saveProgress(accountKey, p);

        if (!notices.isEmpty()) {
            String combined = String.join(" | ", notices);
            if (allowImmediateNotice && client != null && !GmService.isMatchRunning()) {
                GmService.safeSendStageNotice(client, combined);
            } else {
                PENDING_NOTICES.computeIfAbsent(norm(accountKey), __ -> new ConcurrentLinkedQueue<>()).add(combined);
            }
        }
    }

    // ==================== Public GM / UI API ====================

    public static Map<String, Object> getConfig() {
        ensureConfigLoaded();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("levelRewardsEnabled", levelRewardsEnabled);
        m.put("autoClaimMilestones", autoClaimMilestones);
        m.put("autoClaimQuests", autoClaimQuests);
        return m;
    }

    public static Map<String, Object> updateConfig(boolean levelRewards, boolean autoMilestones, boolean autoQuests) {
        synchronized (IO_LOCK) {
            levelRewardsEnabled = levelRewards;
            autoClaimMilestones = autoMilestones;
            autoClaimQuests = autoQuests;
            configLoaded = true;
            saveConfig();
        }
        GmService.log("更新成长系统开关: 升级奖励=" + levelRewards + " 自动领等级礼包=" + autoMilestones + " 自动领任务=" + autoQuests);
        return getConfig();
    }

    public static Map<String, Object> getOverview(String accountKey) throws Exception {
        if (accountKey == null || accountKey.isBlank()) throw new IllegalArgumentException("账号名不能为空");
        synchronized (IO_LOCK) {
            ensureConfigLoaded();
            LocalShopAccount acc = LocalShop.INSTANCE.getStore().account(accountKey);
            Pair<Integer, Integer> prog = LocalEconomy.INSTANCE.progress(acc.getTotalExperience());
            int curLv = prog.getFirst();
            PlayerProgress p = loadProgress(accountKey, curLv);

            List<Map<String, Object>> questsOut = new ArrayList<>();
            int claimableQuests = 0;
            for (QuestDef q : QUESTS) {
                int val = metricValue(p, curLv, q.metric);
                boolean claimed = isQuestClaimed(p, q);
                boolean ready = !claimed && val >= q.target;
                if (ready) claimableQuests++;
                Map<String, Object> qm = new LinkedHashMap<>();
                qm.put("id", q.id);
                qm.put("category", q.category);
                qm.put("title", q.title);
                qm.put("desc", q.desc);
                qm.put("current", Math.min(val, q.target));
                qm.put("target", q.target);
                qm.put("gold", q.gold);
                qm.put("exp", q.exp);
                qm.put("items", serializeItems(q.items));
                qm.put("claimed", claimed);
                qm.put("claimable", ready);
                questsOut.add(qm);
            }

            List<Map<String, Object>> milestonesOut = new ArrayList<>();
            int claimableMilestones = 0;
            for (MilestoneDef ms : MILESTONES) {
                boolean claimed = p.claimedMilestones.contains(ms.level);
                boolean unlocked = curLv >= ms.level;
                boolean ready = unlocked && !claimed;
                if (ready) claimableMilestones++;
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("level", ms.level);
                mm.put("title", ms.title);
                mm.put("gold", ms.gold);
                mm.put("items", serializeItems(ms.items));
                mm.put("unlocked", unlocked);
                mm.put("claimed", claimed);
                mm.put("claimable", ready);
                milestonesOut.add(mm);
            }

            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("totalMatches", p.totalMatches);
            stats.put("totalWins", p.totalWins);
            stats.put("totalMonsterStages", p.totalMonsterStages);
            stats.put("totalBossClears", p.totalBossClears);
            stats.put("totalMonstersKilled", p.totalMonstersKilled);
            stats.put("totalShopBuys", p.totalShopBuys);
            stats.put("dailyDate", p.dailyDate);
            stats.put("dailyMatches", p.dailyMatches);
            stats.put("dailyWins", p.dailyWins);
            stats.put("dailyMonstersKilled", p.dailyMonstersKilled);
            stats.put("dailyBossClears", p.dailyBossClears);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("accountKey", accountKey);
            out.put("level", curLv);
            out.put("lucci", acc.getLucci());
            out.put("claimableQuests", claimableQuests);
            out.put("claimableMilestones", claimableMilestones);
            out.put("claimableTotal", claimableQuests + claimableMilestones);
            out.put("config", getConfig());
            out.put("stats", stats);
            out.put("quests", questsOut);
            out.put("milestones", milestonesOut);
            return out;
        }
    }

    public static Map<String, Object> claimReward(String accountKey, String type, String id) throws Exception {
        if (accountKey == null || accountKey.isBlank()) throw new IllegalArgumentException("账号名不能为空");
        synchronized (IO_LOCK) {
            ensureConfigLoaded();
            int curLv = currentLevel(accountKey);
            PlayerProgress p = loadProgress(accountKey, curLv);
            List<String> summaries = new ArrayList<>();

            if ("all".equalsIgnoreCase(type)) {
                for (MilestoneDef ms : MILESTONES) {
                    if (curLv >= ms.level && !p.claimedMilestones.contains(ms.level)) {
                        String sum = grantBundle(accountKey, "prog-ms-" + ms.level, ms.gold, 0, ms.items, null);
                        p.claimedMilestones.add(ms.level);
                        summaries.add("Lv." + ms.level + " " + ms.title + "(" + sum + ")");
                    }
                }
                for (QuestDef q : QUESTS) {
                    if (!isQuestClaimed(p, q) && metricValue(p, curLv, q.metric) >= q.target) {
                        String sum = grantBundle(accountKey, "prog-q-" + q.id, q.gold, q.exp, q.items, null);
                        markQuestClaimed(p, q);
                        summaries.add(q.title + "(" + sum + ")");
                    }
                }
                if (summaries.isEmpty()) {
                    throw new IllegalStateException("当前没有可领取的任务或等级礼包");
                }
                saveProgress(accountKey, p);
                String notice = "[成长奖励] 已一键领取 " + summaries.size() + " 项奖励！";
                GmService.broadcastAccountNotice(accountKey, notice);
                GmService.log("一键领取奖励 account=" + accountKey + " count=" + summaries.size());
            } else if ("milestone".equalsIgnoreCase(type)) {
                int lv = Integer.parseInt(id);
                MilestoneDef target = null;
                for (MilestoneDef ms : MILESTONES) {
                    if (ms.level == lv) { target = ms; break; }
                }
                if (target == null) throw new IllegalArgumentException("未找到 Lv." + lv + " 升级礼包");
                if (curLv < lv) throw new IllegalStateException("等级不足，需要达到 Lv." + lv + " 才能领取");
                if (p.claimedMilestones.contains(lv)) throw new IllegalStateException("Lv." + lv + " 礼包已经领取过了");
                String sum = grantBundle(accountKey, "prog-ms-" + lv, target.gold, 0, target.items, "[等级礼包] 已领取 Lv." + lv + " " + target.title);
                p.claimedMilestones.add(lv);
                saveProgress(accountKey, p);
                summaries.add(sum);
                GmService.log("领取升级礼包 account=" + accountKey + " Lv." + lv + " -> " + sum);
            } else if ("quest".equalsIgnoreCase(type)) {
                QuestDef target = null;
                for (QuestDef q : QUESTS) {
                    if (q.id.equals(id)) { target = q; break; }
                }
                if (target == null) throw new IllegalArgumentException("未找到任务: " + id);
                if (isQuestClaimed(p, target)) throw new IllegalStateException("该任务奖励已经领取过了");
                int val = metricValue(p, curLv, target.metric);
                if (val < target.target) throw new IllegalStateException("任务尚未完成 (" + val + "/" + target.target + ")");
                String sum = grantBundle(accountKey, "prog-q-" + target.id, target.gold, target.exp, target.items, "[任务奖励] 已完成《" + target.title + "》");
                markQuestClaimed(p, target);
                saveProgress(accountKey, p);
                summaries.add(sum);
                GmService.log("领取任务奖励 account=" + accountKey + " quest=" + target.id + " -> " + sum);
            } else {
                throw new IllegalArgumentException("不支持的领取类型: " + type);
            }

            Map<String, Object> out = getOverview(accountKey);
            out.put("claimedSummary", String.join("；", summaries));
            return out;
        }
    }

    // ==================== Reward Granting & Storage ====================

    private static String grantBundle(String accountKey, String receipt, int gold, int exp, List<RewardItem> items, String notice) throws Exception {
        Map<Integer, Integer> newlyAdded = new LinkedHashMap<>();
        final int[] convertedGold = {0};
        final boolean[] alreadyGranted = {false};
        final String safeReceipt = sanitizeReceipt(receipt);

        LocalShopAccount next = GmService.mutateAccountPublic(accountKey, old -> {
            // P0-4: the receipt is written in the SAME transaction as the payout, so a crash between
            // granting and saving progress can never pay the same bundle twice on the next claim.
            if (safeReceipt != null && old.getRewardReceipts().contains(safeReceipt)) {
                alreadyGranted[0] = true;
                return old;
            }
            Map<Integer, Integer> bag = new LinkedHashMap<>(old.getItems());
            int cap = old.getBagCapacity();

            for (RewardItem ri : items) {
                int itemId = ri.itemId;
                int qty = ri.count;
                boolean existed = bag.containsKey(itemId);
                boolean consumable = isConsumableItem(itemId);

                if (existed && !consumable) {
                    // Already owns this permanent cosmetic/bubble -> convert to bonus gold!
                    convertedGold[0] += 30_000;
                    continue;
                }
                if (!existed && bag.size() >= cap) {
                    if (!bag.containsKey(ITEM_BAG_EXP)) {
                        bag.put(ITEM_BAG_EXP, 1);
                        newlyAdded.put(ITEM_BAG_EXP, 1);
                        cap = LocalShopStore.CAPACITY + 50;
                    }
                    if (bag.size() >= cap) {
                        convertedGold[0] += 20_000;
                        continue;
                    }
                }
                int finalQty = consumable ? Math.min(65535, bag.getOrDefault(itemId, 0) + qty) : Math.max(1, qty);
                bag.put(itemId, finalQty);
                if (!existed) {
                    newlyAdded.put(itemId, finalQty);
                }
            }

            long totalGold = (long) old.getLucci() + Math.max(0, gold) + convertedGold[0];
            int clampedGold = (int) Math.min(9_999_999L, Math.max(0L, totalGold));
            long totalExp = (long) old.getTotalExperience() + Math.max(0, exp);
            int clampedExp = (int) Math.min(LocalEconomy.INSTANCE.getMaxExperience(), Math.max(0L, totalExp));
            List<String> receipts = new ArrayList<>(old.getRewardReceipts());
            if (safeReceipt != null && !receipts.contains(safeReceipt)) {
                receipts.add(safeReceipt);
                while (receipts.size() > 128) receipts.remove(0);
            }
            return new LocalShopAccount(
                clampedGold, bag, old.getEquipment(), clampedExp, Collections.unmodifiableList(receipts));
        });

        List<String> parts = new ArrayList<>();
        int effGold = gold + convertedGold[0];
        if (effGold > 0) parts.add("+" + effGold + "金币");
        if (exp > 0) parts.add("+" + exp + "经验");
        for (RewardItem ri : items) {
            parts.add(ri.label + (ri.count > 1 ? ("x" + ri.count) : ""));
        }
        String summary = String.join(" ", parts);
        if (alreadyGranted[0]) {
            return summary.isBlank() ? "已发放" : summary;
        }

        GmService.syncAccountPublic(accountKey, next, gold > 0 || convertedGold[0] > 0, exp > 0 || !newlyAdded.isEmpty(), newlyAdded, !newlyAdded.isEmpty(), notice);
        return summary;
    }

    /** Reward receipts must stay [A-Za-z0-9-]{1,80} so they survive every storage path. */
    private static String sanitizeReceipt(String receipt) {
        if (receipt == null || receipt.isBlank()) return null;
        String cleaned = receipt.trim().replaceAll("[^A-Za-z0-9-]", "-");
        if (cleaned.length() > 80) cleaned = cleaned.substring(0, 80);
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static boolean isConsumableItem(int itemId) {
        return itemId == ITEM_NEEDLE || itemId == ITEM_SHIELD || itemId == ITEM_GINSENG
            || itemId == ITEM_SPRING || itemId == ITEM_DART || itemId == ITEM_HOLLOW
            || itemId == ITEM_REMOTE || itemId == ITEM_DRILL || (itemId >= 74 && itemId <= 78);
    }

    private static int currentLevel(String accountKey) {
        LocalShopAccount acc = LocalShop.INSTANCE.getStore().account(accountKey);
        return LocalEconomy.INSTANCE.progress(acc.getTotalExperience()).getFirst();
    }

    private static boolean currentStageHasBoss() {
        try {
            Method m = Room.class.getDeclaredMethod("loadedMonsterStage");
            m.setAccessible(true);
            LocalMonsterStage stage = (LocalMonsterStage) m.invoke(Room.INSTANCE);
            if (stage == null) return false;
            for (LocalMonster mon : stage.getMonsters().values()) {
                if (mon.getBoss()) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static List<Map<String, Object>> serializeItems(List<RewardItem> items) {
        List<Map<String, Object>> out = new ArrayList<>(items.size());
        for (RewardItem ri : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("itemId", ri.itemId);
            m.put("count", ri.count);
            m.put("label", ri.label);
            out.add(m);
        }
        return out;
    }

    private static int metricValue(PlayerProgress p, int level, String metric) {
        return switch (metric) {
            case "always" -> 1;
            case "shopBuys" -> p.totalShopBuys;
            case "matches" -> p.totalMatches;
            case "monsterStages" -> p.totalMonsterStages;
            case "wins" -> p.totalWins;
            case "level" -> level;
            case "dailyWins" -> p.dailyWins;
            case "dailyMatches" -> p.dailyMatches;
            case "dailyMonsters" -> p.dailyMonstersKilled;
            case "dailyBoss" -> p.dailyBossClears;
            case "totalMonsters" -> p.totalMonstersKilled;
            case "totalBoss" -> p.totalBossClears;
            default -> 0;
        };
    }

    private static boolean isQuestClaimed(PlayerProgress p, QuestDef q) {
        return "daily".equals(q.category) ? p.dailyClaimed.contains(q.id) : p.claimedQuests.contains(q.id);
    }

    private static void markQuestClaimed(PlayerProgress p, QuestDef q) {
        if ("daily".equals(q.category)) p.dailyClaimed.add(q.id);
        else p.claimedQuests.add(q.id);
    }

    private static Path progressDir() {
        return Path.of(System.getProperty("bnbemu.accountsDir", "data/local-accounts")).resolve("gm-progress");
    }

    private static void ensureConfigLoaded() {
        if (configLoaded) return;
        Path cfg = progressDir().resolve("_config.properties");
        if (Files.exists(cfg)) {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(cfg)) {
                props.load(in);
                levelRewardsEnabled = !"false".equalsIgnoreCase(props.getProperty("levelRewardsEnabled", "true"));
                autoClaimMilestones = "true".equalsIgnoreCase(props.getProperty("autoClaimMilestones", "false"));
                autoClaimQuests = "true".equalsIgnoreCase(props.getProperty("autoClaimQuests", "false"));
            } catch (Throwable ignored) {}
        }
        configLoaded = true;
    }

    private static void saveConfig() {
        try {
            Path dir = progressDir();
            Files.createDirectories(dir);
            Properties props = new Properties();
            props.setProperty("levelRewardsEnabled", String.valueOf(levelRewardsEnabled));
            props.setProperty("autoClaimMilestones", String.valueOf(autoClaimMilestones));
            props.setProperty("autoClaimQuests", String.valueOf(autoClaimQuests));
            Path file = dir.resolve("_config.properties");
            Path tmp = Files.createTempFile(dir, "config-", ".tmp");
            try {
                try (OutputStream out = Files.newOutputStream(tmp)) {
                    props.store(out, "PopTag GM Progression Settings");
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                try { Files.deleteIfExists(tmp); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static PlayerProgress loadProgress(String accountKey, int currentLevel) throws Exception {
        Path file = progressDir().resolve(sha256Hex(norm(accountKey)) + ".properties");
        String today = LocalDate.now().toString();
        PlayerProgress p = new PlayerProgress();
        p.lastRewardedLevel = Math.max(1, currentLevel);
        p.dailyDate = today;

        if (Files.exists(file)) {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(file)) {
                props.load(in);
            }
            p.lastRewardedLevel = parseInt(props.getProperty("lastRewardedLevel"), currentLevel);
            p.totalMatches = parseInt(props.getProperty("totalMatches"), 0);
            p.totalWins = parseInt(props.getProperty("totalWins"), 0);
            p.totalMonsterStages = parseInt(props.getProperty("totalMonsterStages"), 0);
            p.totalBossClears = parseInt(props.getProperty("totalBossClears"), 0);
            p.totalMonstersKilled = parseInt(props.getProperty("totalMonstersKilled"), 0);
            p.totalShopBuys = parseInt(props.getProperty("totalShopBuys"), 0);
            for (String s : splitCsv(props.getProperty("claimedMilestones", ""))) {
                try { p.claimedMilestones.add(Integer.parseInt(s)); } catch (NumberFormatException ignored) {}
            }
            p.claimedQuests.addAll(splitCsv(props.getProperty("claimedQuests", "")));
            String savedDay = props.getProperty("dailyDate", "");
            if (today.equals(savedDay)) {
                p.dailyMatches = parseInt(props.getProperty("dailyMatches"), 0);
                p.dailyWins = parseInt(props.getProperty("dailyWins"), 0);
                p.dailyMonstersKilled = parseInt(props.getProperty("dailyMonstersKilled"), 0);
                p.dailyBossClears = parseInt(props.getProperty("dailyBossClears"), 0);
                p.dailyClaimed.addAll(splitCsv(props.getProperty("dailyClaimed", "")));
            }
        }
        return p;
    }

    private static void saveProgress(String accountKey, PlayerProgress p) throws Exception {
        Path dir = progressDir();
        Files.createDirectories(dir);
        Path file = dir.resolve(sha256Hex(norm(accountKey)) + ".properties");
        Properties props = new Properties();
        props.setProperty("lastRewardedLevel", String.valueOf(p.lastRewardedLevel));
        props.setProperty("totalMatches", String.valueOf(p.totalMatches));
        props.setProperty("totalWins", String.valueOf(p.totalWins));
        props.setProperty("totalMonsterStages", String.valueOf(p.totalMonsterStages));
        props.setProperty("totalBossClears", String.valueOf(p.totalBossClears));
        props.setProperty("totalMonstersKilled", String.valueOf(p.totalMonstersKilled));
        props.setProperty("totalShopBuys", String.valueOf(p.totalShopBuys));
        props.setProperty("claimedMilestones", joinInts(p.claimedMilestones));
        props.setProperty("claimedQuests", String.join(",", p.claimedQuests));
        props.setProperty("dailyDate", p.dailyDate);
        props.setProperty("dailyMatches", String.valueOf(p.dailyMatches));
        props.setProperty("dailyWins", String.valueOf(p.dailyWins));
        props.setProperty("dailyMonstersKilled", String.valueOf(p.dailyMonstersKilled));
        props.setProperty("dailyBossClears", String.valueOf(p.dailyBossClears));
        props.setProperty("dailyClaimed", String.join(",", p.dailyClaimed));
        // P0-4: write a sibling .tmp and atomically swap it in, never truncate the live progress file.
        Path tmp = Files.createTempFile(dir, "progress-", ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(tmp)) {
                props.store(out, "PopTag GM Account Progression");
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try { Files.deleteIfExists(tmp); } catch (Throwable ignored) {}
        }
    }

    /**
     * P2-2: builds and validates the gm-progress directory before the network listener starts, so a
     * broken/unwritable accounts dir fails loudly at boot instead of mid-match during a reward claim.
     */
    public static void prewarm() {
        try {
            Path dir = progressDir();
            Files.createDirectories(dir);
            ensureConfigLoaded();
            System.out.println("[GM-Prog] 成长进度目录已就绪: " + dir.toAbsolutePath());
        } catch (Throwable t) {
            System.err.println("[GM-Prog] 成长进度目录初始化失败: " + t);
        }
    }

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String t = part.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static String joinInts(Set<Integer> set) {
        List<Integer> sorted = new ArrayList<>(set);
        Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(sorted.get(i));
        }
        return sb.toString();
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.isBlank()) return def;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    private static String sha256Hex(String input) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    private static final class PlayerProgress {
        int lastRewardedLevel = 1;
        int totalMatches = 0;
        int totalWins = 0;
        int totalMonsterStages = 0;
        int totalBossClears = 0;
        int totalMonstersKilled = 0;
        int totalShopBuys = 0;
        final Set<Integer> claimedMilestones = new TreeSet<>();
        final Set<String> claimedQuests = new LinkedHashSet<>();
        String dailyDate = "";
        int dailyMatches = 0;
        int dailyWins = 0;
        int dailyMonstersKilled = 0;
        int dailyBossClears = 0;
        final Set<String> dailyClaimed = new LinkedHashSet<>();
    }
}
