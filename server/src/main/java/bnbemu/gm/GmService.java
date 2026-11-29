package bnbemu.gm;

import bnbemu.data.FxdynMapInfo;
import bnbemu.data.FxdynRecord;
import bnbemu.data.LocalChineseNames;
import bnbemu.handler.room.SelectMapReqKt;
import bnbemu.handler.room.StartGameReqKt;
import bnbemu.netty.ClientSocket;
import bnbemu.netty.PKT;
import bnbemu.packet.ChannelsExtraInfoKt;
import bnbemu.packet.ItemDef;
import bnbemu.packet.ItemDefEntry;
import bnbemu.packet.SessionListKt;
import bnbemu.packet.ShopCatalog;
import bnbemu.packet.ShopItemEntry;
import bnbemu.packet.ShopItemTail;
import bnbemu.packet.StageNoticeKt;
import bnbemu.packet.UserDynamicInfoKt;
import bnbemu.packet.UserItemUpdateKt;
import bnbemu.packet.UserMapEntry;
import bnbemu.packet.UserMapInfoKt;
import bnbemu.packet.room.ReturnToRoomKt;
import bnbemu.packet.room.SelectMapKt;
import bnbemu.packet.room.SetBombStateKt;
import bnbemu.packet.room.SetBomberEventKt;
import bnbemu.server.LocalEconomy;
import bnbemu.server.LocalMapBounds;
import bnbemu.server.LocalMonster;
import bnbemu.server.LocalMonsterStage;
import bnbemu.server.LocalPlayerHistory;
import bnbemu.server.LocalPlayerRecord;
import bnbemu.server.LocalPlayers;
import bnbemu.server.LocalRoomSnapshotKt;
import bnbemu.server.LocalShop;
import bnbemu.server.LocalShopAccount;
import bnbemu.server.LocalShopStore;
import bnbemu.server.Room;
import bnbemu.server.Slot;
import bnbemu.server.SlotKt;
import bnbemu.server.User;
import io.netty.channel.EventLoop;
import kotlin.Lazy;
import kotlin.Pair;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Core real-time GM engine directly integrated with the running PopTag JVM.
 */
public final class GmService {
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter FILE_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Deque<String> GM_LOGS = new ConcurrentLinkedDeque<>();
    private static final int MAX_GM_LOGS = 200;

    private static volatile List<ItemView> cachedItems;
    private static volatile Map<Integer, ItemView> cachedItemsById;
    private static volatile List<MapView> cachedMaps;

    private static final AtomicBoolean ONE_GOLD_SHOP = new AtomicBoolean(false);
    private static volatile List<ShopItemEntry> originalShopCatalog = null;
    private static volatile byte[] originalShopBlob = null;
    private static volatile Integer originalShopHash = null;

    // Live match timer override (synced to BOTH client PracticeBoard op 136 AND server deadlines)
    private static final AtomicBoolean UNLIMITED_TIME = new AtomicBoolean(false);
    private static volatile Integer customAiBattleSec = null;
    private static volatile Integer customMonsterSec = null;

    // Live in-match bomber modifiers (synced to GMT2 client via "GMST" op 136)
    private static volatile int godMask = 0;            // bit0=1P, bit1=2P
    private static volatile int auraMask = 0;           // SuperMan rainbow aura
    private static volatile int antiDevilMask = 0;      // block Reverse/Slow/MoonWalk/AutoDrop
    private static volatile int passMask = 0;           // Pass-Box + Hollow
    private static volatile boolean autoMaxOnStart = false;
    private static final AtomicBoolean INFINITE_SUPPLIES = new AtomicBoolean(false);
    private static final AtomicBoolean MONSTER_DROPS_ENABLED = new AtomicBoolean(true);
    private static volatile String defaultKillMode = "animated"; // "animated" | "bomb"

    private static final AtomicInteger NEXT_DROP_SEQ = new AtomicInteger(5200);
    private static final AtomicInteger NEXT_GM_BOMB_ID = new AtomicInteger(0x5800);

    /** P1-10: unique id of this GM server process, generated once on startup. */
    public static final String INSTANCE_ID = "pt-" + ProcessHandle.current().pid() + "-"
        + Long.toHexString(System.currentTimeMillis());

    private static volatile String installRootCache = null;

    /**
     * P1-10: normalized absolute path of this game installation (the folder that contains client\
     * and server\). The launcher compares it with its own root before connecting to
     * 127.0.0.1:48080, so a GM console running from another install is never mistaken for ours.
     */
    public static String resolveInstallRoot() {
        String cached = installRootCache;
        if (cached != null) return cached;
        String root = null;
        try {
            Path ca = ClientPatcher.resolveCaPath();
            Path dir = ca.getParent();
            if (dir != null && dir.getParent() != null) {
                root = dir.getParent().toAbsolutePath().normalize().toString();
            }
        } catch (Throwable ignored) {}
        if (root == null || root.isBlank()) {
            root = Path.of("..").toAbsolutePath().normalize().toString();
        }
        installRootCache = root;
        return root;
    }

    /**
     * P1-6: monotonic room/match generation. Bumped whenever a room is created/entered, the match ends,
     * or a GM forces a return/reload. Every delayed GM task captures it and silently drops itself when the
     * generation moved on, so a stale timer can never fire into the next match.
     */
    private static final AtomicLong matchGeneration = new AtomicLong(0);

    /**
     * P1-5: CA.exe registers a dedicated non-bomber bomb owner right after the 8 player owners
     * (CBombOwnerNotBomber, 0x00532a68..0x00532a8a, 0x72 = 114 independent bomb entity slots).
     * GM clear-box waves must always use it so a player's CBombBag is never occupied.
     */
    private static final int BOMB_OWNER_NOT_BOMBER = 9;
    private static final int BOMB_OWNER_NOT_BOMBER_SLOTS = 114;
    private static final AtomicBoolean CLEAR_BOX_IN_FLIGHT = new AtomicBoolean(false);

    private static final Map<Integer, String> SUPPLY_ZH_NAMES = Map.ofEntries(
        Map.entry(74, "扳手"),
        Map.entry(75, "易拉罐"),
        Map.entry(76, "涡轮马达"),
        Map.entry(77, "能量药水"),
        Map.entry(78, "扫描仪"),
        Map.entry(10000, "针"),
        Map.entry(10001, "护盾"),
        Map.entry(10002, "野生山参"),
        Map.entry(10003, "野生山参(体验)"),
        Map.entry(10004, "护盾(体验)"),
        Map.entry(10005, "弹簧"),
        Map.entry(10008, "小喇叭"),
        Map.entry(10010, "飞镖"),
        Map.entry(10024, "穿透水泡"),
        Map.entry(20243, "探测仪"),
        Map.entry(60278, "遥控水泡"),
        Map.entry(90177, "钻头")
    );

    private static final String[] ECONOMY_KEYS = {
        "starting.gold", "wallet.limit",
        "battle.win.gold", "battle.win.exp",
        "battle.loss.gold", "battle.loss.exp",
        "monster.stage.gold", "monster.stage.exp",
        "monster.boss.gold", "monster.boss.exp",
        "monster.loss.gold", "monster.loss.exp"
    };

    private GmService() {}

    public static void log(String msg) {
        String line = "[" + LocalDateTime.now().format(TS_FMT) + "] " + msg;
        GM_LOGS.addFirst(line);
        while (GM_LOGS.size() > MAX_GM_LOGS) GM_LOGS.pollLast();
        System.out.println("[GM] " + msg);
    }

    public static boolean isInfiniteSupplies() {
        return INFINITE_SUPPLIES.get();
    }

    public static boolean isMonsterDropsEnabled() {
        return MONSTER_DROPS_ENABLED.get();
    }

    public static boolean isMatchRunning() {
        return Boolean.TRUE.equals(readStaticField(Room.class, "matchRunning"));
    }

    /** P1-6: current room/match generation (monotonic). */
    public static long currentMatchGeneration() {
        return matchGeneration.get();
    }

    /** P1-6: invalidate every delayed task that was scheduled for the previous room/match. */
    public static long bumpMatchGeneration(String reason) {
        long gen = matchGeneration.incrementAndGet();
        if (reason != null) GmService.log("房间/对局代次更新 -> " + gen + " (" + reason + ")");
        return gen;
    }

    /** P1-6: true while the captured generation is still the live one. */
    public static boolean isMatchGenerationCurrent(long expected) {
        return expected < 0L || expected == matchGeneration.get();
    }

    public static Object readRoomFlag(String name) {
        return readStaticField(Room.class, name);
    }

    // ==================== Live Socket & Account Discovery ====================

    public static List<ClientSocket> activeSockets() {
        try {
            for (Slot s : Room.INSTANCE.getSlots()) {
                User u = s.getUser();
                if (u != null && u.getC() != null) {
                    GmBootstrap.trackSocket(u.getC());
                }
            }
        } catch (Throwable ignored) {}
        List<ClientSocket> list = new ArrayList<>();
        for (ClientSocket cs : GmBootstrap.ACTIVE_SOCKETS) {
            try {
                if (cs.ch != null && cs.ch.isActive()) {
                    list.add(cs);
                } else {
                    GmBootstrap.ACTIVE_SOCKETS.remove(cs);
                }
            } catch (Throwable ignored) {
                GmBootstrap.ACTIVE_SOCKETS.remove(cs);
            }
        }
        return list;
    }

    /** Called by GmBootstrap outbound Netty handler whenever PracticeBoard (op 136) is sent. */
    public static Integer resolveOutboundBoardTimeLimitSec() {
        int mode = Room.INSTANCE.getLocalGameMode();
        if (mode == 15) return null;
        boolean patched = ClientPatcher.isTimerPatchEnabled();
        if (UNLIMITED_TIME.get()) {
            return patched ? 0x7FFFFFFF : 5999;
        }
        if (mode == 14 && customMonsterSec != null) {
            return patched ? (0x40000000 | customMonsterSec) : customMonsterSec;
        }
        if ((mode == 16 || mode == 0) && customAiBattleSec != null) {
            return patched ? (0x40000000 | customAiBattleSec) : customAiBattleSec;
        }
        return null;
    }

    /** Called when PracticeBoard (op 136) is sent so persistent GMT2 mods & Auto-Max apply cleanly after bombers spawn. */
    public static void onMatchBoardStarting(ClientSocket client) {
        if (!ClientPatcher.isStatPatchEnabled()) return;
        EventLoop loop = (EventLoop) readStaticField(Room.class, "executor");
        if (loop == null) return;
        final long gen = matchGeneration.get();
        loop.schedule(() -> {
            // P1-6: a new room/match (or a finished one) invalidates this delayed auto-max push
            if (!isMatchGenerationCurrent(gen)) return;
            if (!isMatchRunning()) return;
            pushPersistentModsToRoom(godMask, auraMask, antiDevilMask, passMask);
            if (autoMaxOnStart) {
                int mask = humanSlotMask();
                if (mask != 0) {
                    Room.INSTANCE.BC(new GmBootstrap.GmStatSyncPkt(mask, 4, 0, 0, 0));
                    log("开局自动满属性已生效 (slotMask=0x" + Integer.toHexString(mask) + ")");
                }
            }
        }, 700L, TimeUnit.MILLISECONDS);
    }

    private static Map<String, List<OnlineBinding>> onlineBindingsByKey() {
        Map<String, List<OnlineBinding>> map = new LinkedHashMap<>();
        for (ClientSocket cs : activeSockets()) {
            List<User> users = cs.getUsers();
            for (int i = 0; i < users.size(); i++) {
                User u = users.get(i);
                if (u == null) continue;
                String k = normalizeKey(u.getAccountKey());
                map.computeIfAbsent(k, __ -> new ArrayList<>()).add(new OnlineBinding(cs, u, i));
            }
        }
        return map;
    }

    private static String normalizeKey(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    private static List<LocalPlayerRecord> historyRecords() {
        try {
            Field f = LocalPlayers.class.getDeclaredField("history");
            f.setAccessible(true);
            LocalPlayerHistory history = (LocalPlayerHistory) f.get(null);
            return history.list();
        } catch (Throwable e) {
            return Collections.emptyList();
        }
    }

    public static Map<String, Object> getStatus() {
        List<ClientSocket> sockets = activeSockets();
        int onlineUsers = 0;
        for (ClientSocket cs : sockets) onlineUsers += cs.getUsers().size();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("gmPort", GmBootstrap.getGmPort());
        res.put("installRoot", resolveInstallRoot());
        res.put("instanceId", INSTANCE_ID);
        res.put("activeConnections", sockets.size());
        res.put("onlineUsers", onlineUsers);
        res.put("oneGoldShop", ONE_GOLD_SHOP.get());
        res.put("room", getRoomState());
        res.put("playerMods", getPlayerMods());
        res.put("laa", checkClientLaa());
        res.put("timerPatch", checkClientTimerPatch());
        res.put("itemCount", loadItems().size());
        res.put("mapCount", loadMaps().size());
        // mapCount only counts player-selectable maps (flag == 0); mapRecords is the full merged
        // classic-map record count (expected 728) and is what the deployment check reads.
        int mapRecords = 0;
        try {
            mapRecords = FxdynMapInfo.INSTANCE.getLocalizedRecords().size();
        } catch (Throwable ignored) {}
        res.put("mapRecords", mapRecords);
        return res;
    }

    public static String resolveDefaultAccountKey() {
        Map<String, List<OnlineBinding>> online = onlineBindingsByKey();
        for (List<OnlineBinding> list : online.values()) {
            if (!list.isEmpty() && list.get(0).user != null) {
                String k = list.get(0).user.getAccountKey();
                if (k != null && !k.isBlank()) return k;
            }
        }
        for (LocalPlayerRecord r : historyRecords()) {
            if (r.getAccountKey() != null && !r.getAccountKey().isBlank()) {
                return r.getAccountKey();
            }
        }
        return "";
    }

    public static List<Map<String, Object>> listAccounts() {
        Map<String, List<OnlineBinding>> online = onlineBindingsByKey();
        Map<String, String> displayKeyByNorm = new LinkedHashMap<>();
        Map<String, String> nameByNorm = new LinkedHashMap<>();
        Map<String, Integer> idByNorm = new LinkedHashMap<>();

        for (Map.Entry<String, List<OnlineBinding>> e : online.entrySet()) {
            OnlineBinding first = e.getValue().get(0);
            displayKeyByNorm.put(e.getKey(), first.user.getAccountKey());
            nameByNorm.put(e.getKey(), first.user.getName());
            idByNorm.put(e.getKey(), first.user.getId());
        }
        for (LocalPlayerRecord r : historyRecords()) {
            String norm = normalizeKey(r.getAccountKey());
            displayKeyByNorm.putIfAbsent(norm, r.getAccountKey());
            nameByNorm.putIfAbsent(norm, r.getName());
            idByNorm.putIfAbsent(norm, r.getUserId());
        }

        List<Map<String, Object>> result = new ArrayList<>();
        LocalShopStore store = LocalShop.INSTANCE.getStore();
        for (Map.Entry<String, String> e : displayKeyByNorm.entrySet()) {
            String norm = e.getKey();
            String key = e.getValue();
            LocalShopAccount acc = store.account(key);
            Pair<Integer, Integer> prog = LocalEconomy.INSTANCE.progress(acc.getTotalExperience());
            int level = prog.getFirst();
            int expRem = prog.getSecond();
            int expNext = LocalEconomy.INSTANCE.experienceToNext(level);
            List<OnlineBinding> bindings = online.getOrDefault(norm, Collections.emptyList());

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("accountKey", key);
            m.put("name", nameByNorm.getOrDefault(norm, key));
            m.put("userId", idByNorm.getOrDefault(norm, 0));
            m.put("online", !bindings.isEmpty());
            m.put("playerSlot", bindings.isEmpty() ? -1 : bindings.get(0).slotIndex + 1);
            m.put("lucci", acc.getLucci());
            m.put("level", level);
            m.put("expRemainder", expRem);
            m.put("expNext", expNext);
            m.put("totalExperience", acc.getTotalExperience());
            m.put("itemCount", acc.getItems().size());
            m.put("bagCapacity", acc.getBagCapacity());
            m.put("bagExpanded", acc.getItems().containsKey(LocalShopStore.BAG_EXPANSION_ID));
            result.add(m);
        }
        return result;
    }

    public static Map<String, Object> getAccountDetail(String accountKey) {
        requireAccountKey(accountKey);
        LocalShopStore store = LocalShop.INSTANCE.getStore();
        LocalShopAccount acc = store.account(accountKey);
        Pair<Integer, Integer> prog = LocalEconomy.INSTANCE.progress(acc.getTotalExperience());
        int level = prog.getFirst();
        int expRem = prog.getSecond();
        int expNext = LocalEconomy.INSTANCE.experienceToNext(level);
        List<OnlineBinding> bindings = onlineBindingsByKey().getOrDefault(normalizeKey(accountKey), Collections.emptyList());

        Map<Integer, ItemView> byId = itemsById();
        Set<Integer> equippedIds = new HashSet<>();
        for (Map<Integer, Integer> slots : acc.getEquipment().values()) {
            equippedIds.addAll(slots.values());
        }

        List<Map<String, Object>> bag = new ArrayList<>();
        List<Integer> ids = new ArrayList<>(acc.getItems().keySet());
        Collections.sort(ids);
        for (int id : ids) {
            ItemView view = byId.get(id);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("itemId", id);
            row.put("count", acc.getItems().get(id));
            row.put("name", view != null ? view.zhName : ("物品 #" + id));
            row.put("origName", view != null ? view.origName : "");
            row.put("category", view != null ? view.category : -1);
            row.put("categoryName", view != null ? categoryLabel(view.category) : "未知");
            row.put("equipped", equippedIds.contains(id));
            bag.add(row);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountKey", accountKey);
        m.put("online", !bindings.isEmpty());
        m.put("playerSlot", bindings.isEmpty() ? -1 : bindings.get(0).slotIndex + 1);
        m.put("lucci", acc.getLucci());
        m.put("level", level);
        m.put("expRemainder", expRem);
        m.put("expNext", expNext);
        m.put("totalExperience", acc.getTotalExperience());
        m.put("bagCapacity", acc.getBagCapacity());
        m.put("bagExpanded", acc.getItems().containsKey(LocalShopStore.BAG_EXPANSION_ID));
        m.put("items", bag);
        return m;
    }

    // ==================== Live Account Mutations ====================

    public static boolean isOneGoldShop() {
        return ONE_GOLD_SHOP.get();
    }

    public static void runOnRoomExecutorPublic(Runnable task) throws Exception {
        runOnRoomExecutor(task);
    }

    public static LocalShopAccount mutateAccountPublic(String accountKey, AccountMutator mutator) throws Exception {
        return mutateAccount(accountKey, mutator);
    }

    public static void syncAccountPublic(
        String accountKey, LocalShopAccount acc, boolean syncGold, boolean syncProfile,
        Map<Integer, Integer> newlyAddedItems, boolean refreshAppearance, String notice
    ) {
        syncOnlineAccount(accountKey, acc, syncGold, syncProfile, newlyAddedItems, refreshAppearance, notice);
    }

    /**
     * Pushes live equipment[0] (UserInventory op 198) + bomberId (SlotBomber op 105 + waiting appearance)
     * to any online session for this account so equipping/unequipping super & extended cards updates
     * BOTH the right 3x3 portrait grid AND the left 1P slot immediately!
     */
    public static void syncOnlineEquipmentAndBomber(
        String accountKey,
        LocalShopAccount acc,
        int newBomberId,
        String notice
    ) {
        List<OnlineBinding> bindings = onlineBindingsByKey().getOrDefault(normalizeKey(accountKey), Collections.emptyList());
        for (OnlineBinding b : bindings) {
            b.user.applyAccount(acc);
            b.user.setSelectedBomber(newBomberId);
            b.socket.ch.eventLoop().execute(() -> {
                try {
                    if (!b.socket.ch.isActive()) return;
                    // P1-3: LocalEquipmentKt.localUserInventory MUST always receive the connection's 1P
                    // user (users[0]); it builds inventory 0 -> users[0] / inventory 1 -> users[1].
                    // Passing the 2P binding user here used to overwrite the 1P inventory on the client.
                    User p1User = b.socket.getUsers().isEmpty() ? null : b.socket.getUsers().get(0);
                    if (p1User == null) return;
                    b.socket.send(bnbemu.server.LocalEquipmentKt.localUserInventory(p1User, false, false));
                    Slot[] slots = Room.INSTANCE.getSlots();
                    for (int i = 0; i < slots.length; i++) {
                        if (slots[i] != null && slots[i].getUser() == b.user) {
                            SlotKt.setBomber(slots[i], newBomberId);
                            Room.INSTANCE.BC(bnbemu.packet.room.SlotBomberKt.SlotBomber(i, newBomberId));
                            Room.INSTANCE.refreshWaitingAppearance(b.user);
                            break;
                        }
                    }
                    safeSendStageNotice(b.socket, notice);
                } catch (Throwable t) {
                    System.err.println("[GM] Live equip/bomber sync error: " + t);
                }
            });
        }
    }

    public static void broadcastAccountNotice(String accountKey, String notice) {
        List<OnlineBinding> bindings = onlineBindingsByKey().getOrDefault(normalizeKey(accountKey), Collections.emptyList());
        for (OnlineBinding b : bindings) {
            b.socket.ch.eventLoop().execute(() -> safeSendStageNotice(b.socket, notice));
        }
    }

    /** Maximum number of distinct item stacks the client can ever reload from disk. */
    public static int bagCapacityFor(Set<Integer> itemIds) {
        return LocalShopStore.CAPACITY
            + (itemIds != null && itemIds.contains(LocalShopStore.BAG_EXPANSION_ID) ? 50 : 0);
    }

    /**
     * P0-2: single gate every account write must pass before it reaches LocalShopStore.commit().
     * Mirrors the 5 read-side invariants enforced by LocalShopStore.account() byte-for-byte, so an
     * account that would be rejected on next restart can never be persisted in the first place:
     *   1) lucci >= 0
     *   2) every itemId > 0 and 1 <= count <= 65535
     *   3) distinct item count <= (contains 20069 ? 178 : 128)
     *   4) equipment slot 0..254 and its itemId must exist in items
     *   5) 0 <= totalExperience <= LocalEconomy.maxExperience (12,977,950)
     *
     * @throws IllegalStateException with a Chinese, user-facing reason when the account is invalid.
     */
    public static void validateAccountBeforeCommit(LocalShopAccount acc) {
        if (acc == null) {
            throw new IllegalStateException("账号数据为空，已拒绝写入存档");
        }
        if (acc.getLucci() < 0) {
            throw new IllegalStateException("金币为负数（" + acc.getLucci() + "），已拒绝写入存档");
        }
        Map<Integer, Integer> items = acc.getItems();
        if (items == null) {
            throw new IllegalStateException("背包数据缺失，已拒绝写入存档");
        }
        for (Map.Entry<Integer, Integer> e : items.entrySet()) {
            int itemId = e.getKey() == null ? 0 : e.getKey();
            int count = e.getValue() == null ? 0 : e.getValue();
            if (itemId <= 0 || count < 1 || count > 65535) {
                throw new IllegalStateException(
                    "物品数据非法（id=" + itemId + ", 数量=" + count + "），已拒绝写入存档");
            }
        }
        int cap = bagCapacityFor(items.keySet());
        if (items.size() > cap) {
            throw new IllegalStateException(
                "背包已满（上限 " + cap + " 格，当前 " + items.size() + " 种），请先清理背包");
        }
        Map<Integer, Map<Integer, Integer>> equipment = acc.getEquipment();
        if (equipment != null) {
            for (Map.Entry<Integer, Map<Integer, Integer>> bucket : equipment.entrySet()) {
                if (bucket.getValue() == null) continue;
                for (Map.Entry<Integer, Integer> se : bucket.getValue().entrySet()) {
                    int slot = se.getKey() == null ? -1 : se.getKey();
                    int itemId = se.getValue() == null ? 0 : se.getValue();
                    if (slot < 0 || slot > 254) {
                        throw new IllegalStateException(
                            "装备槽位非法（槽 " + slot + "，允许 0..254），已拒绝写入存档");
                    }
                    if (itemId <= 0 || !items.containsKey(itemId)) {
                        throw new IllegalStateException(
                            "装备引用了背包中不存在的物品（槽 " + slot + "，物品 #" + itemId + "），已拒绝写入存档");
                    }
                }
            }
        }
        int maxExp = LocalEconomy.INSTANCE.getMaxExperience();
        if (acc.getTotalExperience() < 0 || acc.getTotalExperience() > maxExp) {
            throw new IllegalStateException(
                "经验值越界（" + acc.getTotalExperience() + "，允许 0.." + maxExp + "），已拒绝写入存档");
        }
    }

    /**
     * P0-2 helper for the equipment paths that call LocalShopStore.changeEquipment() directly
     * (they commit inside the Kotlin store, so the target equipment must be validated up-front):
     * checks every requested slot is 0..254 and every non-zero itemId is already owned.
     */
    public static void validateEquipmentChange(LocalShopAccount acc, List<Pair<Integer, Integer>> changes) {
        if (acc == null) throw new IllegalStateException("账号数据为空，已拒绝修改装备");
        if (changes == null) return;
        Set<Integer> items = acc.getItems().keySet();
        for (Pair<Integer, Integer> p : changes) {
            int slot = p.getFirst() == null ? -1 : p.getFirst();
            int itemId = p.getSecond() == null ? 0 : p.getSecond();
            if (slot < 0 || slot > 254) {
                throw new IllegalStateException("装备槽位非法（槽 " + slot + "，允许 0..254），已拒绝修改装备");
            }
            if (itemId != 0 && !items.contains(itemId)) {
                throw new IllegalStateException("账号未拥有物品 #" + itemId + "，无法装备到槽 " + slot);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static LocalShopAccount mutateAccount(String accountKey, AccountMutator mutator) throws Exception {
        requireAccountKey(accountKey);
        LocalShopStore store = LocalShop.INSTANCE.getStore();
        synchronized (store) {
            LocalShopAccount old = store.account(accountKey);
            LocalShopAccount next = mutator.apply(old);
            // P0-2: never persist an account that LocalShopStore.account() would reject on restart.
            validateAccountBeforeCommit(next);
            Method commitMethod = LocalShopStore.class.getDeclaredMethod("commit", String.class, LocalShopAccount.class);
            commitMethod.setAccessible(true);
            commitMethod.invoke(store, accountKey, next);

            Field accField = LocalShopStore.class.getDeclaredField("accounts");
            accField.setAccessible(true);
            Map<String, LocalShopAccount> cache = (Map<String, LocalShopAccount>) accField.get(store);
            cache.put(normalizeKey(accountKey), next);
            return next;
        }
    }

    public static void safeSendStageNotice(ClientSocket cs, String notice) {
        if (cs == null || cs.ch == null || !cs.ch.isActive() || notice == null || notice.isBlank()) return;
        if (isMatchRunning()) return;
        cs.send(StageNoticeKt.StageNotice(notice));
    }

    private static void syncOnlineAccount(
        String accountKey,
        LocalShopAccount acc,
        boolean syncGold,
        boolean syncProfile,
        Map<Integer, Integer> newlyAddedItems,
        boolean refreshAppearance,
        String notice
    ) {
        List<OnlineBinding> bindings = onlineBindingsByKey().getOrDefault(normalizeKey(accountKey), Collections.emptyList());
        for (OnlineBinding b : bindings) {
            b.user.applyAccount(acc);
            b.socket.ch.eventLoop().execute(() -> {
                try {
                    if (!b.socket.ch.isActive()) return;
                    if (syncGold) {
                        b.socket.send(UserDynamicInfoKt.UserDynamicInfo(b.slotIndex, acc.getLucci()));
                    }
                    if (newlyAddedItems != null && !newlyAddedItems.isEmpty()) {
                        for (Map.Entry<Integer, Integer> e : newlyAddedItems.entrySet()) {
                            b.socket.send(UserItemUpdateKt.UserItemUpdate(b.slotIndex, e.getKey(), e.getValue(), 0, 255, 0));
                        }
                    }
                    if (syncProfile) {
                        List<UserMapEntry> mapEntries = new ArrayList<>();
                        for (User u : b.socket.getUsers()) {
                            mapEntries.add(UserMapInfoKt.localUserMapEntry(u));
                        }
                        b.socket.send(
                            ChannelsExtraInfoKt.ChannelsExtraInfo(),
                            UserMapInfoKt.UserMapInfo(null, mapEntries),
                            SessionListKt.SessionList(LocalPlayers.INSTANCE.sessionEntries(b.socket))
                        );
                    }
                    if (refreshAppearance) {
                        Room.INSTANCE.refreshWaitingAppearance(b.user);
                    }
                    safeSendStageNotice(b.socket, notice);
                } catch (Throwable t) {
                    System.err.println("[GM] Live sync error: " + t);
                }
            });
        }
    }

    public static Map<String, Object> setGold(String accountKey, int gold) throws Exception {
        int clamped = Math.max(0, Math.min(gold, 9_999_999));
        LocalShopAccount next = mutateAccount(accountKey, old ->
            new LocalShopAccount(clamped, old.getItems(), old.getEquipment(), old.getTotalExperience(), old.getRewardReceipts())
        );
        String msg = "[GM] 金币已实时修改为 " + clamped;
        syncOnlineAccount(accountKey, next, true, false, null, false, msg);
        log("设置金币 account=" + accountKey + " lucci=" + clamped);
        return getAccountDetail(accountKey);
    }

    public static Map<String, Object> setLevel(String accountKey, int level, int expRemainder) throws Exception {
        int maxLv = LocalEconomy.INSTANCE.getMaxLevel();
        int clampedLv = Math.max(1, Math.min(level, maxLv));
        int maxRem = Math.max(0, LocalEconomy.INSTANCE.experienceToNext(clampedLv) - 1);
        int clampedRem = clampedLv >= maxLv ? 0 : Math.max(0, Math.min(expRemainder, maxRem));
        int totalExp = LocalEconomy.INSTANCE.totalExperience(clampedLv, clampedRem);

        LocalShopAccount next = mutateAccount(accountKey, old ->
            new LocalShopAccount(old.getLucci(), old.getItems(), old.getEquipment(), totalExp, old.getRewardReceipts())
        );
        String msg = "[GM] 等级已实时修改为 Lv." + clampedLv;
        syncOnlineAccount(accountKey, next, false, true, null, false, msg);
        ProgressionService.onLevelChangedExternally(accountKey, clampedLv);
        log("设置等级 account=" + accountKey + " level=" + clampedLv + " totalExp=" + totalExp);
        return getAccountDetail(accountKey);
    }

    public static Map<String, Object> giveItem(String accountKey, int itemId, int count, String mode) throws Exception {
        if (itemId <= 0) throw new IllegalArgumentException("无效物品 ID: " + itemId);
        int safeCount = Math.max(1, Math.min(count, 65535));
        boolean isSet = "set".equalsIgnoreCase(mode);
        Map<Integer, Integer> newlyAdded = new LinkedHashMap<>();
        final int[] finalQty = {0};

        LocalShopAccount next = mutateAccount(accountKey, old -> {
            Map<Integer, Integer> items = new LinkedHashMap<>(old.getItems());
            boolean alreadyHas = items.containsKey(itemId);
            int cap = old.getBagCapacity();
            if (!alreadyHas && items.size() >= cap) {
                if (!items.containsKey(LocalShopStore.BAG_EXPANSION_ID)) {
                    items.put(LocalShopStore.BAG_EXPANSION_ID, 1);
                    newlyAdded.put(LocalShopStore.BAG_EXPANSION_ID, 1);
                    cap = LocalShopStore.CAPACITY + 50;
                }
                if (items.size() >= cap) {
                    throw new IllegalStateException("背包已满 (" + items.size() + "/" + cap + ")，请先删除部分物品");
                }
            }
            int qty = isSet ? safeCount : Math.min(65535, items.getOrDefault(itemId, 0) + safeCount);
            items.put(itemId, qty);
            finalQty[0] = qty;
            if (!alreadyHas) {
                newlyAdded.put(itemId, qty);
            }
            return new LocalShopAccount(old.getLucci(), items, old.getEquipment(), old.getTotalExperience(), old.getRewardReceipts());
        });

        ItemView view = itemsById().get(itemId);
        String itemName = view != null ? view.zhName : ("#" + itemId);
        String msg = newlyAdded.containsKey(itemId)
            ? ("[GM] 已发放 " + itemName + " x" + finalQty[0])
            : ("[GM] 已更新 " + itemName + " 数量为 " + finalQty[0] + "（重开背包/下局生效）");
        syncOnlineAccount(accountKey, next, false, true, newlyAdded, true, msg);
        log("发放物品 account=" + accountKey + " item=" + itemId + "(" + itemName + ") finalCount=" + finalQty[0] + " new=" + newlyAdded.containsKey(itemId));
        return getAccountDetail(accountKey);
    }

    public static Map<String, Object> deleteItem(String accountKey, int itemId) throws Exception {
        final int[] clearedSlots = {0};
        LocalShopAccount next = mutateAccount(accountKey, old -> {
            if (!old.getItems().containsKey(itemId)) {
                throw new IllegalStateException("背包中不存在物品 #" + itemId + "，无需删除");
            }
            Map<Integer, Integer> items = new LinkedHashMap<>(old.getItems());
            items.remove(itemId);
            // P0-2: dropping the 20069 expansion card shrinks the capacity back to 128, so refuse
            // when the remaining distinct item count would no longer be loadable from disk.
            if (itemId == LocalShopStore.BAG_EXPANSION_ID && items.size() > LocalShopStore.CAPACITY) {
                throw new IllegalStateException("当前背包超过 128 种物品，无法删除背包扩容卡");
            }
            // Delete an equipped item must also clear every equipment slot still referencing it,
            // otherwise LocalShopStore.account() would reject the account as "装备引用不存在物品".
            Map<Integer, Map<Integer, Integer>> equip = new LinkedHashMap<>();
            for (Map.Entry<Integer, Map<Integer, Integer>> e : old.getEquipment().entrySet()) {
                Map<Integer, Integer> filtered = new LinkedHashMap<>();
                for (Map.Entry<Integer, Integer> se : e.getValue().entrySet()) {
                    if (se.getValue() != null && se.getValue() == itemId) {
                        clearedSlots[0]++;
                    } else {
                        filtered.put(se.getKey(), se.getValue());
                    }
                }
                if (!filtered.isEmpty()) equip.put(e.getKey(), filtered);
            }
            return new LocalShopAccount(old.getLucci(), items, equip, old.getTotalExperience(), old.getRewardReceipts());
        });

        String msg = "[GM] 已移除物品 #" + itemId
            + (clearedSlots[0] > 0 ? ("，并解除 " + clearedSlots[0] + " 个装备槽引用") : "")
            + "（重进背包/商店即可刷新显示）";
        syncOnlineAccount(accountKey, next, false, true, null, true, msg);
        log("删除物品 account=" + accountKey + " item=" + itemId + " clearedSlots=" + clearedSlots[0]);
        return getAccountDetail(accountKey);
    }

    public static Map<String, Object> clearBag(String accountKey, boolean keepExpansion) throws Exception {
        LocalShopAccount next = mutateAccount(accountKey, old -> {
            Map<Integer, Integer> items = new LinkedHashMap<>();
            if (keepExpansion && old.getItems().containsKey(LocalShopStore.BAG_EXPANSION_ID)) {
                items.put(LocalShopStore.BAG_EXPANSION_ID, old.getItems().get(LocalShopStore.BAG_EXPANSION_ID));
            }
            return new LocalShopAccount(old.getLucci(), items, Collections.emptyMap(), old.getTotalExperience(), old.getRewardReceipts());
        });
        syncOnlineAccount(accountKey, next, false, true, null, true, "[GM] 背包已清理（重新进入频道或重开背包生效）");
        log("清理背包 account=" + accountKey + " keepExpansion=" + keepExpansion);
        return getAccountDetail(accountKey);
    }

    public static Map<String, Object> applyPreset(String accountKey, String preset) throws Exception {
        String p = preset == null ? "" : preset.trim().toLowerCase(Locale.ROOT);
        Map<Integer, Integer> changed = new LinkedHashMap<>();
        String notice;
        LocalShopAccount next;
        switch (p) {
            case "expand" -> {
                return giveItem(accountKey, LocalShopStore.BAG_EXPANSION_ID, 1, "set");
            }
            case "supplies" -> {
                Set<Integer> supplyIds = new TreeSet<>();
                if (supplyIds.isEmpty()) {
                    for (ItemView iv : loadItems()) {
                        if (iv.category == 1) supplyIds.add(iv.itemId);
                    }
                }
                next = mutateAccount(accountKey, old -> {
                    Map<Integer, Integer> items = new LinkedHashMap<>(old.getItems());
                    if (!items.containsKey(LocalShopStore.BAG_EXPANSION_ID)) {
                        items.put(LocalShopStore.BAG_EXPANSION_ID, 1);
                        changed.put(LocalShopStore.BAG_EXPANSION_ID, 1);
                    }
                    int cap = LocalShopStore.CAPACITY + 50;
                    for (int id : supplyIds) {
                        boolean existed = items.containsKey(id);
                        if (!existed && items.size() >= cap) break;
                        items.put(id, 999);
                        if (!existed) changed.put(id, 999);
                    }
                    return new LocalShopAccount(old.getLucci(), items, old.getEquipment(), old.getTotalExperience(), old.getRewardReceipts());
                });
                notice = "[GM] 已发放全套战斗消耗品 x999（共 " + changed.size() + " 项）";
            }
            case "max" -> {
                int maxExp = LocalEconomy.INSTANCE.getMaxExperience();
                int maxGold = Math.max(LocalEconomy.INSTANCE.getWalletLimit(), 9_999_999);
                next = mutateAccount(accountKey, old -> {
                    Map<Integer, Integer> items = new LinkedHashMap<>(old.getItems());
                    boolean hadExp = items.containsKey(LocalShopStore.BAG_EXPANSION_ID);
                    items.put(LocalShopStore.BAG_EXPANSION_ID, 1);
                    if (!hadExp) changed.put(LocalShopStore.BAG_EXPANSION_ID, 1);
                    return new LocalShopAccount(maxGold, items, old.getEquipment(), maxExp, old.getRewardReceipts());
                });
                notice = "[GM] 已一键满级 Lv.720 + " + maxGold + " 金币 + 背包扩容";
            }
            case "bubbles" -> {
                List<Integer> bubbleIds = new ArrayList<>();
                for (ShopItemEntry s : ShopCatalog.INSTANCE.getDEFAULT_ITEMS()) {
                    if (s.getCategory() == 14 && !bubbleIds.contains(s.getItemId())) {
                        bubbleIds.add(s.getItemId());
                        if (bubbleIds.size() >= 15) break;
                    }
                }
                next = mutateAccount(accountKey, old -> {
                    Map<Integer, Integer> items = new LinkedHashMap<>(old.getItems());
                    if (!items.containsKey(LocalShopStore.BAG_EXPANSION_ID)) {
                        items.put(LocalShopStore.BAG_EXPANSION_ID, 1);
                        changed.put(LocalShopStore.BAG_EXPANSION_ID, 1);
                    }
                    int cap = LocalShopStore.CAPACITY + 50;
                    for (int id : bubbleIds) {
                        boolean existed = items.containsKey(id);
                        if (!existed && items.size() >= cap) break;
                        items.put(id, 1);
                        if (!existed) changed.put(id, 1);
                    }
                    return new LocalShopAccount(old.getLucci(), items, old.getEquipment(), old.getTotalExperience(), old.getRewardReceipts());
                });
                notice = "[GM] 已发放精选水泡合集（共 " + changed.size() + " 项）";
            }
            default -> throw new IllegalArgumentException("未知预设: " + preset);
        }
        syncOnlineAccount(accountKey, next, true, true, changed, true, notice);
        log("应用预设 account=" + accountKey + " preset=" + p);
        return getAccountDetail(accountKey);
    }

    public static Map<String, Object> backupAccount(String accountKey) throws Exception {
        requireAccountKey(accountKey);
        Path dir = accountsDir();
        String hash = sha256Hex(normalizeKey(accountKey));
        Path src = dir.resolve(hash + ".properties");
        if (!Files.exists(src)) {
            LocalShop.INSTANCE.getStore().account(accountKey);
            mutateAccount(accountKey, old -> old);
        }
        Path backupDir = dir.resolve("gm-backups");
        Files.createDirectories(backupDir);
        String safe = accountKey.replaceAll("[^a-zA-Z0-9_\\-\\u4e00-\\u9fff]", "_");
        Path dst = backupDir.resolve(LocalDateTime.now().format(FILE_TS_FMT) + "_" + safe + ".properties");
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
        log("备份存档 account=" + accountKey + " -> " + dst.getFileName());
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("backupPath", dst.toAbsolutePath().toString());
        return res;
    }

    // ==================== Live In-Match Bomber State & Mod Controls (GMT3) ====================

    public static int getGodMask() {
        return godMask;
    }

    public static Map<String, Object> getPlayerMods() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("statPatchEnabled", ClientPatcher.isStatPatchEnabled());
        m.put("godMask", godMask);
        m.put("auraMask", auraMask);
        m.put("antiDevilMask", antiDevilMask);
        m.put("passMask", passMask);
        m.put("autoMaxOnStart", autoMaxOnStart);
        m.put("infiniteSupplies", INFINITE_SUPPLIES.get());
        m.put("monsterDropsEnabled", MONSTER_DROPS_ENABLED.get());
        m.put("defaultKillMode", defaultKillMode);
        return m;
    }

    public static Map<String, Object> updatePlayerMods(
        int newGodMask, int newAuraMask, int newAntiDevilMask, int newPassMask,
        boolean newAutoMaxOnStart, boolean newInfiniteSupplies, boolean newMonsterDrops, String newKillMode
    ) throws Exception {
        godMask = newGodMask & 0xFF;
        auraMask = newAuraMask & 0xFF;
        antiDevilMask = newAntiDevilMask & 0xFF;
        passMask = newPassMask & 0xFF;
        autoMaxOnStart = newAutoMaxOnStart;
        INFINITE_SUPPLIES.set(newInfiniteSupplies);
        MONSTER_DROPS_ENABLED.set(newMonsterDrops);
        if ("bomb".equalsIgnoreCase(newKillMode) || "animated".equalsIgnoreCase(newKillMode)) {
            defaultKillMode = newKillMode.toLowerCase(Locale.ROOT);
        }

        boolean pushed = false;
        if (ClientPatcher.isStatPatchEnabled() && isMatchRunning()) {
            final boolean[] ok = {false};
            runOnRoomExecutor(() -> {
                if (isMatchRunning()) {
                    pushPersistentModsToRoom(godMask, auraMask, antiDevilMask, passMask);
                    ok[0] = true;
                }
            });
            pushed = ok[0];
        }
        log("更新局内状态开关: 无敌=0x" + Integer.toHexString(godMask) + " 光环=0x" + Integer.toHexString(auraMask)
            + " 防魔鬼=0x" + Integer.toHexString(antiDevilMask) + " 穿泡=0x" + Integer.toHexString(passMask)
            + " 无限道具=" + newInfiniteSupplies + " 怪物掉落=" + newMonsterDrops + (pushed ? " [已实时推送]" : ""));
        Map<String, Object> out = getPlayerMods();
        out.put("pushedLive", pushed);
        return out;
    }

    private static int applyMaskBits(int cur, int mask, boolean on) {
        return on ? ((cur | mask) & 0xFF) : ((cur & ~mask) & 0xFF);
    }

    /**
     * P1-10: single-field incremental toggle. Every surface (main window, floating bar, launcher
     * hotkey) submits only the one field it changed, so no surface can silently rewrite the
     * others' state with a stale full-group payload. The legacy full-group POST still works.
     */
    public static Map<String, Object> updatePlayerModField(String field, boolean enabled, String value, int slotMask)
        throws Exception {
        String f = field == null ? "" : field.trim().toLowerCase(Locale.ROOT);
        int mask = normalizeSlotMask(slotMask);
        if (mask == 0) mask = 1;
        switch (f) {
            case "god", "truegod" -> godMask = applyMaskBits(godMask, mask, enabled);
            case "aura" -> auraMask = applyMaskBits(auraMask, mask, enabled);
            case "antidevil", "anti_devil" -> antiDevilMask = applyMaskBits(antiDevilMask, mask, enabled);
            case "pass", "passbox", "pass_box" -> passMask = applyMaskBits(passMask, mask, enabled);
            case "infinitesupplies", "infsupply", "infinite" -> INFINITE_SUPPLIES.set(enabled);
            case "automaxonstart", "autofull", "automax" -> autoMaxOnStart = enabled;
            case "monsterdrops", "monsterdrop" -> MONSTER_DROPS_ENABLED.set(enabled);
            case "killmode", "defaultkillmode" -> {
                String v = (value == null || value.isBlank())
                    ? (enabled ? "bomb" : "animated")
                    : value.trim().toLowerCase(Locale.ROOT);
                if (!"bomb".equals(v) && !"animated".equals(v)) {
                    throw new IllegalArgumentException("未知的击杀演出模式: " + value);
                }
                defaultKillMode = v;
            }
            default -> throw new IllegalArgumentException("未知的局内开关字段: " + field);
        }

        boolean pushed = false;
        if (ClientPatcher.isStatPatchEnabled() && isMatchRunning()) {
            final boolean[] ok = {false};
            runOnRoomExecutor(() -> {
                if (isMatchRunning()) {
                    pushPersistentModsToRoom(godMask, auraMask, antiDevilMask, passMask);
                    ok[0] = true;
                }
            });
            pushed = ok[0];
        }
        log("单字段更新局内开关: " + f + "=" + enabled
            + " mask=0x" + Integer.toHexString(mask)
            + " 无敌=0x" + Integer.toHexString(godMask) + " 光环=0x" + Integer.toHexString(auraMask)
            + " 防魔鬼=0x" + Integer.toHexString(antiDevilMask) + " 穿泡=0x" + Integer.toHexString(passMask)
            + " 无限道具=" + INFINITE_SUPPLIES.get() + " 开局满属=" + autoMaxOnStart
            + (pushed ? " [已实时推送]" : ""));
        Map<String, Object> out = getPlayerMods();
        out.put("pushedLive", pushed);
        out.put("field", f);
        return out;
    }

    public static Map<String, Object> applyPlayerStats(int slotMask, int bombs, int power, int speed) throws Exception {
        ensureStatPatchAndMatch();
        int mask = normalizeSlotMask(slotMask);
        int safeB = bombs > 0 ? Math.max(1, Math.min(bombs, 12)) : 0;
        int safeP = power > 0 ? Math.max(1, Math.min(power, 15)) : 0;
        int safeS = speed > 0 ? Math.max(4, Math.min(speed, 10)) : 0;
        runOnRoomExecutor(() -> Room.INSTANCE.BC(new GmBootstrap.GmStatSyncPkt(mask, 2, safeB, safeP, safeS)));
        log("实时修改局内属性 mask=0x" + Integer.toHexString(mask) + " 泡泡=" + safeB + " 威力=" + safeP + " 速度=" + safeS);
        return Map.of("ok", true, "slotMask", mask, "bombs", safeB, "power", safeP, "speed", safeS);
    }

    public static Map<String, Object> applyPlayerAbilities(int slotMask, int kick, int throwGlove, int passBox) throws Exception {
        ensureStatPatchAndMatch();
        int mask = normalizeSlotMask(slotMask);
        runOnRoomExecutor(() -> Room.INSTANCE.BC(new GmBootstrap.GmStatSyncPkt(mask, 3, kick, throwGlove, passBox)));
        log("实时修改局内技能 mask=0x" + Integer.toHexString(mask) + " 踢鞋=" + kick + " 手套=" + throwGlove + " 穿箱=" + passBox);
        return Map.of("ok", true, "slotMask", mask);
    }

    public static Map<String, Object> applyPlayerMaxPreset(int slotMask) throws Exception {
        ensureStatPatchAndMatch();
        int mask = normalizeSlotMask(slotMask);
        runOnRoomExecutor(() -> Room.INSTANCE.BC(new GmBootstrap.GmStatSyncPkt(mask, 4, 0, 0, 0)));
        log("局内一键满属性 (10泡/满威力/满移速/踢鞋/手套) mask=0x" + Integer.toHexString(mask));
        return Map.of("ok", true, "slotMask", mask);
    }

    public static Map<String, Object> dropItemAtPlayer(int slotId, int itemType) throws Exception {
        if (!isMatchRunning()) throw new IllegalStateException("当前没有正在进行的对局");
        int safeSlot = Math.max(0, Math.min(slotId, 7));
        int[] coords = new int[2];
        boolean[] liveFoot = {false};
        runOnRoomExecutor(() -> {
            if (ClientPatcher.isGmt3Enabled()) {
                int seq = NEXT_DROP_SEQ.updateAndGet(cur -> cur >= 29999 ? 5200 : cur + 1);
                Room.INSTANCE.BC(new GmBootstrap.GmStatSyncPkt(1 << safeSlot, 5, itemType & 0xFF, seq & 0xFFFF, 0));
                liveFoot[0] = true;
                return;
            }
            LocalMapBounds bounds = currentMapBounds();
            Slot s = Room.INSTANCE.getSlots()[safeSlot];
            int col = Math.max(0, Math.min(s.getGridY(), bounds.getWidth() - 1));
            int row = Math.max(0, Math.min(s.getGridX(), bounds.getHeight() - 1));
            int dCol = (col + 1 < bounds.getWidth()) ? col + 1 : Math.max(0, col - 1);
            coords[0] = row;
            coords[1] = dCol;
            spawnMonsterDropInternal(itemType, row, dCol);
        });
        log("局内投放道具 type=" + itemType + (liveFoot[0] ? " [GMT3 角色实时脚下]" : " at row=" + coords[0] + ",col=" + coords[1]));
        return Map.of("ok", true, "itemType", itemType, "liveFoot", liveFoot[0], "row", coords[0], "col", coords[1]);
    }

    public static void spawnMonsterDrop(int itemType, int row, int col) {
        if (!MONSTER_DROPS_ENABLED.get() || !isMatchRunning()) return;
        EventLoop loop = (EventLoop) readStaticField(Room.class, "executor");
        Runnable task = () -> spawnMonsterDropInternal(itemType, row, col);
        if (loop != null && !loop.inEventLoop()) loop.execute(task);
        else task.run();
    }

    private static void spawnMonsterDropInternal(int itemType, int row, int col) {
        if (!isMatchRunning()) return;
        LocalMapBounds bounds = currentMapBounds();
        if (!bounds.contains(col, row)) return;
        int seq = NEXT_DROP_SEQ.updateAndGet(cur -> cur >= 29999 ? 5200 : cur + 1);
        Room.INSTANCE.BC(new GmBootstrap.MonsterDropItemPkt(seq, itemType & 0xFF, row & 0xFF, col & 0xFF));
    }

    private static void pushPersistentModsToRoom(int gMask, int aMask, int adMask, int pMask) {
        int arg1 = (gMask & 0xFF) | ((aMask & 0xFF) << 8) | (INFINITE_SUPPLIES.get() ? (1 << 16) : 0);
        Room.INSTANCE.BC(new GmBootstrap.GmStatSyncPkt(0xFF, 1, arg1, adMask & 0xFF, pMask & 0xFF));
    }

    private static void ensureStatPatchAndMatch() {
        if (!ClientPatcher.isStatPatchEnabled()) {
            throw new IllegalStateException("请先应用客户端实时引擎补丁 (GMT3) 并重启游戏客户端");
        }
        if (!isMatchRunning()) {
            throw new IllegalStateException("当前没有正在进行的对局，请进入对局后再修改局内属性");
        }
    }

    private static int humanSlotMask() {
        int mask = 0;
        Slot[] slots = Room.INSTANCE.getSlots();
        for (int i = 0; i < slots.length; i++) {
            if (slots[i].getUser() != null) mask |= (1 << i);
        }
        return mask == 0 ? 1 : mask;
    }

    private static int normalizeSlotMask(int slotMask) {
        return slotMask <= 0 ? humanSlotMask() : (slotMask & 0xFF);
    }

    private static LocalMapBounds currentMapBounds() {
        try {
            if (Room.INSTANCE.getLocalGameMode() == 14) {
                Method m = Room.class.getDeclaredMethod("loadedMonsterStage");
                m.setAccessible(true);
                LocalMonsterStage stage = (LocalMonsterStage) m.invoke(Room.INSTANCE);
                if (stage != null) {
                    LocalMapBounds b = LocalMapBounds.Companion.forBoard(stage.getName());
                    if (b != null) return b;
                }
            }
            int activeId = Room.INSTANCE.getActiveMapId();
            for (MapView mv : loadMaps()) {
                if (mv.mapId == activeId) {
                    LocalMapBounds b = LocalMapBounds.Companion.forBoard(mv.name);
                    if (b != null) return b;
                    break;
                }
            }
        } catch (Throwable ignored) {}
        return new LocalMapBounds(15, 13);
    }

    private static int currentBombSubType() {
        Object v = readStaticField(Room.class, "monsterBombContext");
        return (v instanceof Integer iv) ? iv : 0;
    }

    private static int nextGmBombId() {
        return NEXT_GM_BOMB_ID.updateAndGet(cur -> cur >= 0x5FFF ? 0x5800 : cur + 1);
    }

    // ==================== Live Item & Map Catalogs ====================

    public static Map<String, Object> searchItems(String query, int categoryFilter, boolean shopOnly, int page, int size) {
        List<ItemView> all = loadItems();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        int safeSize = Math.max(10, Math.min(size, 100));
        int safePage = Math.max(1, page);

        List<ItemView> matched = new ArrayList<>();
        for (ItemView v : all) {
            if (categoryFilter >= 0 && v.category != categoryFilter) continue;
            if (shopOnly && !v.inShop) continue;
            if (!q.isEmpty()) {
                boolean hit = String.valueOf(v.itemId).contains(q)
                    || v.zhName.toLowerCase(Locale.ROOT).contains(q)
                    || v.origName.toLowerCase(Locale.ROOT).contains(q)
                    || v.desc.toLowerCase(Locale.ROOT).contains(q);
                if (!hit) continue;
            }
            matched.add(v);
        }

        int total = matched.size();
        int from = Math.min((safePage - 1) * safeSize, total);
        int to = Math.min(from + safeSize, total);
        List<Map<String, Object>> pageItems = new ArrayList<>();
        for (int i = from; i < to; i++) {
            ItemView v = matched.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("itemId", v.itemId);
            row.put("category", v.category);
            row.put("categoryName", categoryLabel(v.category));
            row.put("name", v.zhName);
            row.put("origName", v.origName);
            row.put("desc", v.desc);
            row.put("inShop", v.inShop);
            row.put("price", v.shopPrice);
            pageItems.add(row);
        }

        Map<Integer, String> categories = new LinkedHashMap<>();
        Set<Integer> seenCats = new TreeSet<>();
        for (ItemView v : all) seenCats.add(v.category);
        for (int c : seenCats) categories.put(c, categoryLabel(c));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("total", total);
        res.put("page", safePage);
        res.put("size", safeSize);
        res.put("categories", categories);
        res.put("items", pageItems);
        return res;
    }

    public static List<Map<String, Object>> searchMaps(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> out = new ArrayList<>();
        for (MapView mv : loadMaps()) {
            if (!q.isEmpty()) {
                boolean hit = String.valueOf(mv.mapId).contains(q)
                    || mv.name.toLowerCase(Locale.ROOT).contains(q)
                    || mv.zhName.toLowerCase(Locale.ROOT).contains(q)
                    || mv.group.toLowerCase(Locale.ROOT).contains(q);
                if (!hit) continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("mapId", mv.mapId);
            m.put("themeId", mv.themeId);
            m.put("name", mv.name);
            m.put("zhName", mv.zhName);
            m.put("group", mv.group);
            out.add(m);
        }
        return out;
    }

    // ==================== Live Room & Match Controls ====================

    @SuppressWarnings("unchecked")
    private static List<LocalMonster> collectStageMonsters() {
        Map<Integer, LocalMonster> merged = new TreeMap<>();
        try {
            Method m = Room.class.getDeclaredMethod("loadedMonsterStage");
            m.setAccessible(true);
            LocalMonsterStage stage = (LocalMonsterStage) m.invoke(Room.INSTANCE);
            if (stage != null) {
                for (LocalMonster mon : stage.getMonsters().values()) {
                    if (mon.getInitial()) merged.put(mon.getId(), mon);
                }
            }
        } catch (Throwable ignored) {}
        try {
            Map<Integer, LocalMonster> spawned = (Map<Integer, LocalMonster>) readStaticField(Room.class, "spawnedMonsterObjects");
            if (spawned != null) {
                for (Map.Entry<Integer, LocalMonster> e : new LinkedHashMap<>(spawned).entrySet()) {
                    merged.put(e.getKey(), e.getValue());
                }
            }
        } catch (Throwable ignored) {}
        return new ArrayList<>(merged.values());
    }

    private static int firstHumanSlotIndex() {
        Slot[] slots = Room.INSTANCE.getSlots();
        for (int i = 0; i < slots.length; i++) {
            if (slots[i].getUser() != null) return i;
        }
        return 0;
    }

    private static ClientSocket primaryRoomClient() {
        for (Slot s : Room.INSTANCE.getSlots()) {
            User u = s.getUser();
            if (u != null && u.getC() != null && u.getC().ch != null && u.getC().ch.isActive()) {
                return u.getC();
            }
        }
        List<ClientSocket> all = activeSockets();
        return all.isEmpty() ? null : all.get(0);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> getRoomState() {
        Map<String, Object> res = new LinkedHashMap<>();
        int mode = Room.INSTANCE.getLocalGameMode();
        int mapId = Room.INSTANCE.getMapId();
        int activeMapId = Room.INSTANCE.getActiveMapId();
        res.put("gameMode", mode);
        res.put("gameModeName", modeLabel(mode));
        res.put("mapId", mapId);
        res.put("activeMapId", activeMapId);
        res.put("themeId", Room.INSTANCE.getThemeId());
        res.put("mapName", mapNameById(activeMapId));
        res.put("selectedMapName", mapNameById(mapId));
        res.put("unlimitedTime", UNLIMITED_TIME.get());
        res.put("timerPatchEnabled", ClientPatcher.isTimerPatchEnabled());
        res.put("statPatchEnabled", ClientPatcher.isStatPatchEnabled());
        res.put("aiBattleTimeLimitSec", customAiBattleSec != null ? customAiBattleSec : (int) (Room.INSTANCE.getAiBattleTimeLimitMs$bnb_emu() / 1000L));
        res.put("monsterTimeLimitSec", customMonsterSec != null ? customMonsterSec : (int) (Room.INSTANCE.getMonsterTimeLimitMs$bnb_emu() / 1000L));
        res.put("returnToRoomDelayMs", Room.INSTANCE.getReturnToRoomDelayMs$bnb_emu());
        res.put("bombCount", Room.INSTANCE.getBombs().size());

        boolean matchRunning = isMatchRunning();
        boolean gameOverSent = Boolean.TRUE.equals(readStaticField(Room.class, "gameOverSent"));
        res.put("matchRunning", matchRunning);
        res.put("gameOverSent", gameOverSent);

        List<Map<String, Object>> slotList = new ArrayList<>();
        Slot[] slots = Room.INSTANCE.getSlots();
        for (int i = 0; i < slots.length; i++) {
            Slot s = slots[i];
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("index", i);
            sm.put("hasUser", s.getUser() != null);
            sm.put("userName", s.getUser() != null ? s.getUser().getName() : "");
            sm.put("accountKey", s.getUser() != null ? s.getUser().getAccountKey() : "");
            sm.put("isAI", s.isAI());
            sm.put("npcDifficulty", s.getNpcDifficulty());
            sm.put("bomber", SlotKt.getBomber(s).intValue());
            sm.put("color", SlotKt.getColor(s).intValue());
            sm.put("alive", SlotKt.isAlive(s));
            sm.put("inMatch", SlotKt.isInMatch(s));
            slotList.add(sm);
        }
        res.put("slots", slotList);

        List<Map<String, Object>> monsterList = new ArrayList<>();
        try {
            if (mode == 14) {
                Map<Integer, Integer> health = (Map<Integer, Integer>) readStaticField(Room.class, "monsterHealth");
                Set<Integer> defeated = (Set<Integer>) readStaticField(Room.class, "defeatedMonsterObjects");
                Set<Integer> released = (Set<Integer>) readStaticField(Room.class, "releasedMonsterObjects");
                for (LocalMonster mon : collectStageMonsters()) {
                    int id = mon.getId();
                    boolean isDead = (defeated != null && defeated.contains(id)) || (released != null && released.contains(id));
                    int curHp = isDead ? 0 : (health != null && health.containsKey(id) ? health.get(id) : mon.getHp());
                    Map<String, Object> mm = new LinkedHashMap<>();
                    mm.put("id", id);
                    mm.put("type", mon.getType());
                    mm.put("boss", mon.getBoss());
                    mm.put("hp", curHp);
                    mm.put("maxHp", mon.getHp());
                    mm.put("defeated", isDead);
                    monsterList.add(mm);
                }
            }
        } catch (Throwable ignored) {}
        res.put("monsters", monsterList);
        return res;
    }

    public static Map<String, Object> broadcastNotice(String message) {
        if (message == null || message.isBlank()) throw new IllegalArgumentException("公告内容不能为空");
        if (isMatchRunning()) {
            throw new IllegalStateException("对局画面不支持顶部公告 (S23 仅在大厅/等待房间生效)，请退回房间后发送");
        }
        PKT pkt = StageNoticeKt.StageNotice(message.trim());
        int count = 0;
        for (ClientSocket cs : activeSockets()) {
            cs.ch.eventLoop().execute(() -> {
                if (cs.ch.isActive()) cs.send(pkt);
            });
            count++;
        }
        log("发送游戏公告 (" + count + " 连接): " + message.trim());
        return Map.of("ok", true, "sent", count);
    }

    public static Map<String, Object> reviveSlot(int slotId) throws Exception {
        if (slotId < 0 || slotId >= 8) throw new IllegalArgumentException("无效槽位: " + slotId);
        final boolean[] ok = {false};
        runOnRoomExecutor(() -> {
            if (!isMatchRunning()) throw new IllegalStateException("当前没有正在进行的对局");
            ok[0] = Room.INSTANCE.reviveBomber(slotId);
        });
        log("复活槽位 slot=" + slotId + " result=" + ok[0]);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", ok[0]);
        res.put("room", getRoomState());
        return res;
    }

    private static boolean isSameMonsterMatch(AtomicLong genRef, long expectedGen) {
        if (!isMatchRunning()) return false;
        if (Boolean.TRUE.equals(readStaticField(Room.class, "gameOverSent"))) return false;
        if (Room.INSTANCE.getLocalGameMode() != 14) return false;
        return genRef == null || expectedGen < 0L || genRef.get() == expectedGen;
    }

    public static Map<String, Object> killAllMonsters() throws Exception {
        return killAllMonsters(defaultKillMode);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> killAllMonsters(String mode) throws Exception {
        String effectiveMode = ("bomb".equalsIgnoreCase(mode)) ? "bomb" : "animated";
        final int[] affected = {0};
        final boolean[] forcedCleanup = {false};
        runOnRoomExecutor(() -> {
            if (!isMatchRunning()) throw new IllegalStateException("当前没有正在进行的对局");
            if (Room.INSTANCE.getLocalGameMode() != 14) {
                throw new IllegalStateException("当前不是怪物/Boss模式，请使用「击败全部 AI 对手」");
            }
            if (!Boolean.TRUE.equals(readStaticField(Room.class, "monsterControlGranted"))) {
                throw new IllegalStateException("怪物地图尚未加载就绪，请稍等 1 秒后再试");
            }
            Set<Integer> defeated = (Set<Integer>) readStaticField(Room.class, "defeatedMonsterObjects");
            Set<Integer> released = (Set<Integer>) readStaticField(Room.class, "releasedMonsterObjects");
            AtomicLong genRef = (AtomicLong) readStaticField(Room.class, "roomGeneration");
            long gen = genRef != null ? genRef.get() : -1L;
            EventLoop loop = (EventLoop) readStaticField(Room.class, "executor");
            int killer = firstHumanSlotIndex();

            List<LocalMonster> activeTargets = new ArrayList<>();
            List<LocalMonster> pendingRelease = new ArrayList<>();
            for (LocalMonster m : collectStageMonsters()) {
                int id = m.getId();
                if (released != null && released.contains(id)) continue;
                if (defeated != null && defeated.contains(id)) pendingRelease.add(m);
                else activeTargets.add(m);
            }

            if (activeTargets.isEmpty() && !pendingRelease.isEmpty()) {
                for (LocalMonster m : pendingRelease) {
                    Room.INSTANCE.onMonsterDestroyed(m.getId(), 0);
                    affected[0]++;
                }
                forcedCleanup[0] = true;
                return;
            }

            if ("bomb".equals(effectiveMode)) {
                affected[0] = activeTargets.size();
                launchWaterBombBarrage(killer, 2, true, genRef, gen, loop);
            } else {
                affected[0] = triggerAnimatedMonsterDefeat(activeTargets, killer, genRef, gen, loop);
            }
        });
        log((forcedCleanup[0] ? "强制清理残余怪物"
            : ("bomb".equals(effectiveMode) ? "触发全屏水泡轰炸清怪" : "触发怪物原生击败动画")) + " count=" + affected[0]);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("mode", effectiveMode);
        res.put("killed", affected[0]);
        res.put("animated", !forcedCleanup[0]);
        res.put("room", getRoomState());
        return res;
    }

    /** Mode A: Authentic in-place defeat animations (minions first, Bosses last, no (0,0) iceMon teleport). */
    @SuppressWarnings("unchecked")
    private static int triggerAnimatedMonsterDefeat(
        List<LocalMonster> activeTargets, int killer, AtomicLong genRef, long gen, EventLoop loop
    ) {
        Set<Integer> lockedBosses = (Set<Integer>) readStaticField(Room.class, "lockedBossObjects");
        Set<Integer> frozenSet = (Set<Integer>) readStaticField(Room.class, "frozenMonsterObjects");
        final long matchGen = matchGeneration.get();

        // Sort: non-boss minions FIRST, Bosses LAST so Boss scripts never delete minions prematurely!
        List<LocalMonster> sorted = new ArrayList<>(activeTargets);
        sorted.sort(Comparator.comparingInt((LocalMonster m) -> m.getBoss() ? 1 : 0).thenComparingInt(LocalMonster::getId));

        int nonBossCount = 0;
        for (LocalMonster m : sorted) if (!m.getBoss()) nonBossCount++;
        long stepMs = sorted.size() <= 1 ? 0L : Math.max(30L, Math.min(75L, 500L / Math.max(1, sorted.size())));
        long bossOffsetMs = nonBossCount > 0 ? Math.min(480L, nonBossCount * stepMs + 140L) : 0L;
        long maxAnimStartMs = 0L;
        List<Integer> targetIds = new ArrayList<>(sorted.size());

        int minionIdx = 0;
        int bossIdx = 0;
        for (LocalMonster m : sorted) {
            int id = m.getId();
            targetIds.add(id);
            int lethal = Math.max(m.getHp(), 9999);
            boolean isIce = "iceMon".equals(m.getType());
            boolean isBoss = m.getBoss();
            boolean alreadyLocked = lockedBosses != null && lockedBosses.contains(id);
            long startDelayMs = isBoss ? (bossOffsetMs + bossIdx++ * 120L) : (minionIdx++ * stepMs);

            Runnable trigger = () -> {
                if (!isMatchGenerationCurrent(matchGen)) return;
                if (!isSameMonsterMatch(genRef, gen)) return;
                Set<Integer> defNow = (Set<Integer>) readStaticField(Room.class, "defeatedMonsterObjects");
                Set<Integer> relNow = (Set<Integer>) readStaticField(Room.class, "releasedMonsterObjects");
                if ((defNow != null && defNow.contains(id)) || (relNow != null && relNow.contains(id))) return;

                if (isBoss && alreadyLocked) {
                    Room.INSTANCE.onMonsterFinish(id, killer);
                } else if (isBoss) {
                    Room.INSTANCE.onMonsterDamage(id, lethal, killer);
                    Runnable finishBoss = () -> {
                        if (!isMatchGenerationCurrent(matchGen)) return;
                        if (!isSameMonsterMatch(genRef, gen)) return;
                        Room.INSTANCE.onMonsterFinish(id, killer);
                    };
                    if (loop != null) loop.schedule(finishBoss, 850L, TimeUnit.MILLISECONDS);
                    else finishBoss.run();
                } else if (isIce) {
                    // Mark frozen in server state ONLY (do NOT send onMonsterFreeze(id,0,0) which teleports to (0,0)!)
                    // Then onMonsterDamage emits MonsterStageEvent(id, 4) right in place!
                    if (frozenSet != null) frozenSet.add(id);
                    Room.INSTANCE.onMonsterDamage(id, lethal, killer);
                } else {
                    Room.INSTANCE.onMonsterDamage(id, lethal, killer);
                }
            };

            if (startDelayMs == 0L || loop == null) trigger.run();
            else loop.schedule(trigger, startDelayMs, TimeUnit.MILLISECONDS);

            long animStartMs = startDelayMs + (isBoss && !alreadyLocked ? 850L : 0L);
            if (animStartMs > maxAnimStartMs) maxAnimStartMs = animStartMs;
        }

        if (!targetIds.isEmpty() && loop != null) {
            loop.schedule(() -> {
                if (!isMatchGenerationCurrent(matchGen)) return;
                if (!isSameMonsterMatch(genRef, gen)) return;
                if (Boolean.TRUE.equals(readStaticField(Room.class, "monsterTransitionPending"))) return;
                Set<Integer> def = (Set<Integer>) readStaticField(Room.class, "defeatedMonsterObjects");
                Set<Integer> rel = (Set<Integer>) readStaticField(Room.class, "releasedMonsterObjects");
                for (int id : targetIds) {
                    if (def != null && def.contains(id) && (rel == null || !rel.contains(id))) {
                        Room.INSTANCE.onMonsterDestroyed(id, 0);
                    }
                }
            }, maxAnimStartMs + 3200L, TimeUnit.MILLISECONDS);
        }
        return targetIds.size();
    }

    /** Mode B & ClearBoxes: water-bomb barrage across the board on the engine's native non-bomber owner pool. */
    @SuppressWarnings("unchecked")
    private static void launchWaterBombBarrage(
        int ownerSlot, int waves, boolean finishRemainingMonsters, AtomicLong genRef, long gen, EventLoop loop
    ) {
        LocalMapBounds bounds = currentMapBounds();
        int width = Math.max(5, Math.min(bounds.getWidth(), 17));
        int height = Math.max(5, Math.min(bounds.getHeight(), 15));
        int subType = currentBombSubType();
        int tempProtectionMask = godMask | humanSlotMask();
        boolean tempGodApplied = ClientPatcher.isStatPatchEnabled() && (tempProtectionMask != godMask);
        final long matchGen = matchGeneration.get();

        if (tempGodApplied) {
            pushPersistentModsToRoom(tempProtectionMask, auraMask, antiDevilMask, passMask);
        }

        // Build optimal checkerboard bomb grid (step 3 in both axes -> max power 15 cross covers every cell!)
        List<int[]> wave1 = new ArrayList<>();
        List<int[]> wave2 = new ArrayList<>();
        for (int r = 1; r < height - 1; r += 3) {
            for (int c = 1; c < width - 1; c += 3) {
                if (((r + c) & 1) == 0) wave1.add(new int[]{r, c});
                else wave2.add(new int[]{r, c});
            }
        }
        if (wave1.isEmpty()) wave1.add(new int[]{height / 2, width / 2});

        Runnable spawnWave1 = () -> fireBombWave(ownerSlot, subType, wave1, loop, genRef, gen, matchGen);
        spawnWave1.run();

        if (waves >= 2 && !wave2.isEmpty() && loop != null) {
            loop.schedule(() -> {
                if (!isMatchGenerationCurrent(matchGen)) return;
                if (!isMatchRunning()) return;
                if (genRef != null && gen >= 0L && genRef.get() != gen) return;
                fireBombWave(ownerSlot, subType, wave2, loop, genRef, gen, matchGen);
            }, 520L, TimeUnit.MILLISECONDS);
        }

        // Follow-up animated sweep for any high-HP Boss or walled-off monster that survived the water barrage
        if (finishRemainingMonsters && loop != null) {
            loop.schedule(() -> {
                if (!isMatchGenerationCurrent(matchGen)) return;
                if (!isSameMonsterMatch(genRef, gen)) return;
                Set<Integer> defeated = (Set<Integer>) readStaticField(Room.class, "defeatedMonsterObjects");
                Set<Integer> released = (Set<Integer>) readStaticField(Room.class, "releasedMonsterObjects");
                List<LocalMonster> survivors = new ArrayList<>();
                for (LocalMonster m : collectStageMonsters()) {
                    int id = m.getId();
                    if ((defeated != null && defeated.contains(id)) || (released != null && released.contains(id))) continue;
                    survivors.add(m);
                }
                if (!survivors.isEmpty()) {
                    triggerAnimatedMonsterDefeat(survivors, ownerSlot, genRef, gen, loop);
                }
            }, 1550L, TimeUnit.MILLISECONDS);
        }

        // Restore player's original God Mode mask after water waves dissipate
        if (tempGodApplied && loop != null) {
            loop.schedule(() -> {
                if (!isMatchGenerationCurrent(matchGen)) return;
                if (isMatchRunning()) {
                    pushPersistentModsToRoom(godMask, auraMask, antiDevilMask, passMask);
                }
            }, 2800L, TimeUnit.MILLISECONDS);
        }
    }

    private static void fireBombWave(int ownerSlot, int subType, List<int[]> cells, EventLoop loop,
                                     AtomicLong genRef, long gen, long matchGen) {
        if (cells.isEmpty()) return;
        // P1-5: always the engine's own non-bomber bomb pool (CBombOwnerNotBomber, 114 entity slots).
        // Never fall back to a human/AI bomber slot: that would occupy the player's CBombBag.
        final int effectiveOwner = BOMB_OWNER_NOT_BOMBER;
        // flag1 bits (CA.exe OnSetBomberEvent 0x0054a473 / CreateBomb 0x00534c3d):
        //   0x0f -> struct+0x10 -> bomb+0xb4   explosion power = 15 (max cross)
        //   0x40 -> struct+0x18 -> bomb+0xe4   Set => CBombBag::GetActiveBombs() skips it (0x0044bad1)
        //                                      and 0x0054a571 skips the pendingBombs decrement
        //   0x80 -> struct+0x14 -> bomb+0xcc   read by 0x00459baf (special/non-bomber bomb flag)
        int flag1 = 15 | 0x40 | 0x80;
        // Chunk into safe sub-batches of <= 8 bombs so the 114-slot non-bomber pool never overflows
        final int batchSize = 8;
        for (int start = 0; start < cells.size(); start += batchSize) {
            List<int[]> chunk = cells.subList(start, Math.min(cells.size(), start + batchSize));
            long delayMs = (start / batchSize) * 180L;
            Runnable fireChunk = () -> {
                if (!isMatchGenerationCurrent(matchGen)) return;
                if (!isMatchRunning()) return;
                if (genRef != null && gen >= 0L && genRef.get() != gen) return;
                List<Integer> ids = new ArrayList<>(chunk.size());
                for (int[] rc : chunk) {
                    int bid = nextGmBombId();
                    ids.add(bid);
                    Room.INSTANCE.BC(SetBomberEventKt.SetBomberEvent(
                        effectiveOwner, rc[0], rc[1], bid, bid, subType, 0, flag1, null, null, 0, 0, 0, 0
                    ));
                }
                Runnable detonate = () -> {
                    if (!isMatchGenerationCurrent(matchGen)) return;
                    if (!isMatchRunning()) return;
                    if (genRef != null && gen >= 0L && genRef.get() != gen) return;
                    Room.INSTANCE.BC(SetBombStateKt.SetBombStateBatch(ids, 0, 0));
                };
                if (loop != null) {
                    loop.schedule(detonate, 180L, TimeUnit.MILLISECONDS);
                    loop.schedule(detonate, 750L, TimeUnit.MILLISECONDS);
                } else {
                    detonate.run();
                }
            };
            if (delayMs == 0L || loop == null) fireChunk.run();
            else loop.schedule(fireChunk, delayMs, TimeUnit.MILLISECONDS);
        }
    }

    public static Map<String, Object> clearMapBoxes() throws Exception {
        if (!CLEAR_BOX_IN_FLIGHT.compareAndSet(false, true)) {
            throw new IllegalStateException("清箱水浪正在释放中，请等待上一波结束后再试");
        }
        boolean started = false;
        try {
            runOnRoomExecutor(() -> {
                if (!isMatchRunning()) throw new IllegalStateException("当前没有正在进行的对局");
                // P1-5: only an actually started standard stage may be flooded
                if (Boolean.TRUE.equals(readStaticField(Room.class, "gameOverSent"))) {
                    throw new IllegalStateException("本局已在结算中，无法清箱");
                }
                int activeMapId = Room.INSTANCE.getActiveMapId();
                if (activeMapId <= 0) {
                    throw new IllegalStateException("当前关卡尚未加载就绪，请稍等 1 秒后再试");
                }
                LocalMapBounds bounds = currentMapBounds();
                int cells = 0;
                for (int r = 1; r < Math.min(bounds.getHeight(), 15) - 1; r += 3) {
                    for (int c = 1; c < Math.min(bounds.getWidth(), 17) - 1; c += 3) cells++;
                }
                if (cells <= 0 || cells > BOMB_OWNER_NOT_BOMBER_SLOTS) {
                    throw new IllegalStateException("当前地图尺寸不适用于清箱水浪");
                }
                AtomicLong genRef = (AtomicLong) readStaticField(Room.class, "roomGeneration");
                long gen = genRef != null ? genRef.get() : -1L;
                EventLoop loop = (EventLoop) readStaticField(Room.class, "executor");
                launchWaterBombBarrage(firstHumanSlotIndex(), 2, false, genRef, gen, loop);
            });
            started = true;
        } finally {
            if (!started) CLEAR_BOX_IN_FLIGHT.set(false);
            else {
                // release the gate once the second wave and its detonations have fully dissipated
                EventLoop loop = (EventLoop) readStaticField(Room.class, "executor");
                Runnable release = () -> CLEAR_BOX_IN_FLIGHT.set(false);
                if (loop != null) loop.schedule(release, 3200L, TimeUnit.MILLISECONDS);
                else release.run();
            }
        }
        log("触发全图清箱水浪（原生 owner " + BOMB_OWNER_NOT_BOMBER + " 隔离池，已自动开启 2.8s 玩家保护）");
        return Map.of("ok", true, "room", getRoomState());
    }

    public static Map<String, Object> killAllAi() throws Exception {
        final int[] killed = {0};
        runOnRoomExecutor(() -> {
            if (!isMatchRunning()) throw new IllegalStateException("当前没有正在进行的对局");
            Slot[] slots = Room.INSTANCE.getSlots();
            for (int i = 0; i < slots.length; i++) {
                if (slots[i].isAI() && SlotKt.isAlive(slots[i])) {
                    Room.INSTANCE.onBomberDie(i);
                    killed[0]++;
                }
            }
        });
        log("秒杀场上 AI count=" + killed[0]);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("killed", killed[0]);
        res.put("room", getRoomState());
        return res;
    }

    public static Map<String, Object> winMatch() throws Exception {
        runOnRoomExecutor(() -> {
            if (!isMatchRunning()) throw new IllegalStateException("当前没有正在进行的对局");
            if (Boolean.TRUE.equals(readStaticField(Room.class, "gameOverSent"))) {
                throw new IllegalStateException("本局已在结算中，请稍候");
            }
            try {
                Method emit = Room.class.getDeclaredMethod("emitMatchResult", boolean.class, Integer.class, String.class);
                emit.setAccessible(true);
                emit.invoke(Room.INSTANCE, true, firstHumanSlotIndex(), "GM直接胜利结算");
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        });
        log("触发直接胜利结算");
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("room", getRoomState());
        return res;
    }

    public static Map<String, Object> returnToRoom() throws Exception {
        final long matchGen = bumpMatchGeneration("GM 立即返回等待房间");
        runOnRoomExecutor(() -> {
            if (!isMatchRunning()) throw new IllegalStateException("当前不在对局中");
            ClientSocket client = primaryRoomClient();
            Room.INSTANCE.cancelPendingReturn();
            Room.INSTANCE.endGame();
            Room.INSTANCE.BC(ReturnToRoomKt.ReturnToRoom(0));
            if (client != null) {
                EventLoop loop = (EventLoop) readStaticField(Room.class, "executor");
                Runnable restore = () -> {
                    if (!isMatchGenerationCurrent(matchGen)) return;
                    if (client.ch != null && client.ch.isActive()) {
                        LocalRoomSnapshotKt.sendLocalRoomSnapshot(client, true);
                        safeSendStageNotice(client, "[GM] 已返回等待房间");
                    }
                };
                if (loop != null) loop.schedule(restore, 450, TimeUnit.MILLISECONDS);
                else restore.run();
            }
        });
        log("立即返回等待房间");
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("room", getRoomState());
        return res;
    }

    public static Map<String, Object> selectMap(int mapId, int themeId) throws Exception {
        List<MapView> maps = loadMaps();
        int resolvedTheme = themeId;
        String mapLabel = "#" + mapId;
        MapView target = null;
        for (MapView mv : maps) {
            if (mv.mapId == mapId) {
                target = mv;
                if (resolvedTheme < 0) resolvedTheme = mv.themeId;
                mapLabel = mv.zhName + " (" + mv.name + ")";
                break;
            }
        }
        if (target == null) {
            throw new IllegalArgumentException("地图编号无效: #" + mapId + "（请刷新地图列表后重试）");
        }
        // P1-4: the waiting-room picker may legitimately offer virtual random entries (MonPenRandom...),
        // but an in-match forced reload must only ever target a concrete map that really exists in
        // client/fx.idx, otherwise CA.exe CMapResourceList::Load fails and the match dies.
        if (isMatchRunning()) {
            if (ClassicMapRegistry.isVirtualRandomMap(target.name)) {
                throw new IllegalStateException(
                    "局内强切地图不支持随机地图「" + target.zhName + "」，请选择一张具体地图");
            }
            if (!ClassicMapRegistry.isValidClientMap(target.name, target.themeId)) {
                throw new IllegalStateException(
                    "地图「" + target.zhName + "」在客户端资源中不存在或索引无效，已取消局内强切");
            }
        }
        final int finalTheme = Math.max(0, resolvedTheme);
        final String finalLabel = mapLabel;
        final boolean[] midMatch = {false};
        final long[] chainGen = {-1L};
        if (isMatchRunning()) {
            // P1-6: a forced in-match reload starts a brand new match; kill every stale delayed GM task
            chainGen[0] = bumpMatchGeneration("局内强切地图重开");
        }
        runOnRoomExecutor(() -> {
            boolean hasHumanInRoom = false;
            for (Slot s : Room.INSTANCE.getSlots()) {
                if (s.getUser() != null) { hasHumanInRoom = true; break; }
            }
            if (!hasHumanInRoom) {
                throw new IllegalStateException("当前尚未进入房间，请先在游戏内开设/进入房间后再切换地图");
            }
            boolean running = isMatchRunning();
            Room.INSTANCE.setThemeId(finalTheme);
            Room.INSTANCE.setMapId(mapId);
            if (!running) {
                SelectMapReqKt.fitLocalMapNpcSeats(mapId);
                Room.INSTANCE.BC(SelectMapKt.SelectMap(0, finalTheme, mapId));
                Room.INSTANCE.BC(StageNoticeKt.StageNotice("[GM] 房间地图已切换为: " + finalLabel));
            } else {
                midMatch[0] = true;
                final long expectedGen = chainGen[0];
                ClientSocket client = primaryRoomClient();
                Room.INSTANCE.cancelPendingReturn();
                Room.INSTANCE.endGame();
                Room.INSTANCE.BC(ReturnToRoomKt.ReturnToRoom(0));
                EventLoop loop = (EventLoop) readStaticField(Room.class, "executor");
                if (client != null && loop != null) {
                    loop.schedule(() -> {
                        if (!isMatchGenerationCurrent(expectedGen)) return;
                        if (client.ch == null || !client.ch.isActive()) return;
                        LocalRoomSnapshotKt.sendLocalRoomSnapshot(client, false);
                        loop.schedule(() -> {
                            if (!isMatchGenerationCurrent(expectedGen)) return;
                            if (client.ch == null || !client.ch.isActive()) return;
                            StartGameReqKt.launchLocalMatch(client, mapId, finalTheme, true);
                        }, 500, TimeUnit.MILLISECONDS);
                    }, 500, TimeUnit.MILLISECONDS);
                }
            }
        });
        log((midMatch[0] ? "局内强切地图并重开" : "切换等待房间地图") + " mapId=" + mapId + " themeId=" + finalTheme + " (" + finalLabel + ")");
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("midMatchReload", midMatch[0]);
        res.put("room", getRoomState());
        return res;
    }

    /**
     * P1-7: single source of truth for the "GMTM" payload. Unlimited -> 0 (HUD counts up), otherwise the
     * number of milliseconds the player has left starting NOW. The CA.exe GMTM timer cave (GMT7+) adds the already
     * elapsed in-match clock to this value before storing it as the board limit.
     */
    public static int computeGmtmRemainingMs(boolean unlimited, int targetSec) {
        return unlimited ? 0 : Math.max(0, targetSec) * 1000;
    }

    public static Map<String, Object> updateTimers(int aiBattleSec, int monsterSec, long returnDelayMs, boolean unlimited) throws Exception {
        return updateTimers(aiBattleSec, monsterSec, returnDelayMs, unlimited, false);
    }

    public static Map<String, Object> updateTimers(int aiBattleSec, int monsterSec, long returnDelayMs, boolean unlimited, boolean resetDefault) throws Exception {
        int safeAi = resetDefault ? 180 : Math.max(30, Math.min(aiBattleSec, 5999));
        int safeMon = resetDefault ? 120 : Math.max(30, Math.min(monsterSec, 5999));
        long retMs = resetDefault ? 10000L : Math.max(1000, Math.min(returnDelayMs, 30000));
        boolean effUnlim = !resetDefault && unlimited;

        UNLIMITED_TIME.set(effUnlim);
        customAiBattleSec = resetDefault ? null : safeAi;
        customMonsterSec = resetDefault ? null : safeMon;

        long serverAiMs = effUnlim ? 86_400_000L : safeAi * 1000L;
        long serverMonMs = effUnlim ? 86_400_000L : safeMon * 1000L;
        boolean patched = ClientPatcher.isTimerPatchEnabled();
        final boolean[] pushedLive = {false};

        runOnRoomExecutor(() -> {
            Room.INSTANCE.setAiBattleTimeLimitMs$bnb_emu(serverAiMs);
            Room.INSTANCE.setMonsterTimeLimitMs$bnb_emu(serverMonMs);
            Room.INSTANCE.setReturnToRoomDelayMs$bnb_emu(retMs);
            if (isMatchRunning()) {
                int mode = Room.INSTANCE.getLocalGameMode();
                if (effUnlim) {
                    writeStaticField(Room.class, "monsterDeadlineNanos", null);
                    writeStaticField(Room.class, "aiBattleDeadlineNanos", null);
                } else {
                    long now = System.nanoTime();
                    if (mode == 14) {
                        writeStaticField(Room.class, "monsterDeadlineNanos", now + TimeUnit.MILLISECONDS.toNanos(serverMonMs));
                    } else if (mode == 16 || mode == 0) {
                        writeStaticField(Room.class, "aiBattleDeadlineNanos", now + TimeUnit.MILLISECONDS.toNanos(serverAiMs));
                    }
                }
                if (patched && mode != 15) {
                    int gmMode = resetDefault ? 0 : (effUnlim ? 1 : 2);
                    int targetSec = (mode == 14) ? safeMon : safeAi;
                    // P1-7: the wire payload is "milliseconds left from NOW" (not an absolute limit).
                    // The client rebases it on the already elapsed in-match clock, so the HUD countdown and
                    // the server deadline above both reach zero at the same instant.
                    int remainingMs = computeGmtmRemainingMs(effUnlim, effUnlim ? 0 : targetSec);
                    Room.INSTANCE.BC(new GmBootstrap.GmTimerSyncPkt(gmMode, remainingMs));
                    pushedLive[0] = true;
                }
            }
        });
        String desc = resetDefault ? "恢复官方默认 (激战=180s 怪物=120s)"
            : (effUnlim ? "无限时间 (正计时无超时)" : ("激战=" + safeAi + "s 怪物=" + safeMon + "s"));
        log("更新局内计时: " + desc + " 返回延迟=" + retMs + "ms" + (pushedLive[0] ? " [已实时推送客户端时钟]" : ""));
        Map<String, Object> state = getRoomState();
        state.put("pushedLive", pushedLive[0]);
        return state;
    }

    /**
     * P1-7: dedicated single-field unlimited-timer entry shared by the main window, the floating
     * bar and the launcher F5 hotkey. It only flips the unlimited flag and reuses the currently
     * effective durations and return-to-room delay, so it can never overwrite another surface's
     * settings with hidden form defaults.
     */
    public static Map<String, Object> setInfiniteTime(boolean enabled) throws Exception {
        int ai = customAiBattleSec != null ? customAiBattleSec : (int) (Room.INSTANCE.getAiBattleTimeLimitMs$bnb_emu() / 1000L);
        int mon = customMonsterSec != null ? customMonsterSec : (int) (Room.INSTANCE.getMonsterTimeLimitMs$bnb_emu() / 1000L);
        long ret = Room.INSTANCE.getReturnToRoomDelayMs$bnb_emu();
        if (ai <= 0 || ai > 5999) ai = 180;
        if (mon <= 0 || mon > 5999) mon = 120;
        if (ret <= 0) ret = 10000L;
        return updateTimers(ai, mon, ret, enabled, false);
    }

    // ==================== Live Economy & Shop Price Control ====================

    public static Map<String, Object> getEconomy() throws Exception {
        Properties cfg = economyConfig();
        Map<String, Object> values = new LinkedHashMap<>();
        for (String k : ECONOMY_KEYS) {
            values.put(k, Integer.parseInt(cfg.getProperty(k, "0")));
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("values", values);
        res.put("oneGoldShop", ONE_GOLD_SHOP.get());
        return res;
    }

    public static Map<String, Object> updateEconomy(Map<String, Object> body) throws Exception {
        Properties cfg = economyConfig();
        for (String k : ECONOMY_KEYS) {
            if (body.containsKey(k)) {
                int v = Math.max(0, Math.min(GmJson.intVal(body, k, 0), 9_999_999));
                cfg.setProperty(k, String.valueOf(v));
            }
        }
        Path propPath = Path.of("classes", "data", "local-economy.properties");
        if (Files.exists(propPath.getParent())) {
            StringBuilder sb = new StringBuilder("# Updated by PopTag Real-Time GM Tool\n");
            for (String k : ECONOMY_KEYS) {
                sb.append(k).append('=').append(cfg.getProperty(k, "0")).append('\n');
            }
            Files.writeString(propPath, sb.toString(), StandardCharsets.UTF_8);
        }
        log("热更新经济倍率配置并落盘");
        return getEconomy();
    }

    private static void setLazyValue(Class<?> owner, String delegateFieldName, Object newValue) throws Exception {
        Field df = owner.getDeclaredField(delegateFieldName);
        df.setAccessible(true);
        Lazy<?> lazy = (Lazy<?>) df.get(null);
        Field vf = lazy.getClass().getDeclaredField("_value");
        vf.setAccessible(true);
        vf.set(lazy, newValue);
    }

    public static synchronized Map<String, Object> setOneGoldShop(boolean enabled) throws Exception {
        List<ShopItemEntry> current = ShopCatalog.INSTANCE.getDEFAULT_ITEMS();
        byte[] currentBlob = ShopCatalog.INSTANCE.getCACHED_BLOB();
        int currentHash = ShopCatalog.INSTANCE.getCATALOG_HASH();
        if (originalShopCatalog == null) {
            originalShopCatalog = new ArrayList<>(current);
            originalShopBlob = currentBlob;
            originalShopHash = currentHash;
        }

        if (enabled) {
            List<ShopItemEntry> discounted = new ArrayList<>(originalShopCatalog.size());
            for (ShopItemEntry e : originalShopCatalog) {
                ShopItemTail t = e.getTail();
                ShopItemTail newTail = new ShopItemTail(
                    t.getPrice1() > 0 ? 1 : t.getPrice1(),
                    t.getPrice2(), t.getF3(), t.getF4(), t.getF5(), t.getF6(),
                    t.getF7(), t.getF8(), t.getF9(), t.getF10(), t.getF11(),
                    t.getF12(), t.getF13(), t.getF14()
                );
                discounted.add(new ShopItemEntry(
                    e.getProdId(), e.getCategory(), e.getName(), e.getPeriodType(),
                    e.getItemId(), e.getCount(), e.getDesc(), newTail
                ));
            }
            byte[] block = ShopCatalog.INSTANCE.buildBlock(discounted);
            byte[] compressed = bnbemu.packet.SsdCompressionKt.compressLargeSsd(block);
            int compLen = (compressed[1] & 0xFF) | ((compressed[2] & 0xFF) << 8) | ((compressed[3] & 0xFF) << 16);
            int newHash = ShopCatalog.INSTANCE.adler32Zero(compressed, 5, compLen);
            byte[] newBlob = ChannelsExtraInfoKt.ssdEncode(compressed);
            publishShopCatalog(Collections.unmodifiableList(discounted), newBlob, newHash);
        } else {
            publishShopCatalog(Collections.unmodifiableList(originalShopCatalog), originalShopBlob, originalShopHash);
        }

        ONE_GOLD_SHOP.set(enabled);
        cachedItems = null;
        cachedItemsById = null;

        // P1-9: push the freshly published S65 catalog to every online client so the shop shows the
        // new prices immediately instead of only after the next login/channel change.
        for (ClientSocket cs : activeSockets()) {
            cs.ch.eventLoop().execute(() -> {
                try {
                    if (cs.ch != null && cs.ch.isActive()) {
                        cs.send(bnbemu.packet.ShopCatalogKt.ShopCatalog());
                    }
                } catch (Throwable t) {
                    System.err.println("[GM] 推送商城目录失败: " + t);
                }
            });
        }

        String msg = enabled ? "[GM] 已开启全商城 1 金币特惠（实时生效，购买仅扣 1 金币）"
                             : "[GM] 已恢复商城原始价格";
        for (ClientSocket cs : activeSockets()) {
            cs.ch.eventLoop().execute(() -> safeSendStageNotice(cs, msg));
        }
        log("全商城 1 金币模式=" + enabled + " (ShopCatalog 已热重建)");
        return getEconomy();
    }

    /**
     * P1-9: publishes item list + S65 blob + version hash as one atomic step under the ShopCatalog
     * monitor, so no concurrent reader can ever observe a list from one price mode paired with the
     * blob/hash of the other (which makes CA.exe drop the whole shop when adler32/version mismatch).
     */
    private static void publishShopCatalog(List<ShopItemEntry> items, byte[] blob, int hash) throws Exception {
        synchronized (ShopCatalog.INSTANCE) {
            setLazyValue(ShopCatalog.class, "DEFAULT_ITEMS$delegate", items);
            setLazyValue(ShopCatalog.class, "CACHED_BLOB$delegate", blob);
            setLazyValue(ShopCatalog.class, "CATALOG_HASH$delegate", Integer.valueOf(hash));
        }
    }

    // ==================== Client PE Patches (LAA & GMT2) & Logs ====================

    public static Map<String, Object> checkClientLaa() {
        return ClientPatcher.checkLaa();
    }

    public static Map<String, Object> applyClientLaa() throws Exception {
        return ClientPatcher.applyLaa();
    }

    public static Map<String, Object> checkClientTimerPatch() {
        return ClientPatcher.checkTimerPatch();
    }

    public static Map<String, Object> applyClientTimerPatch() throws Exception {
        return ClientPatcher.applyAllPatches(ClientPatcher.resolveCaPath());
    }

    public static Map<String, Object> getLogs() {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("gmLogs", new ArrayList<>(GM_LOGS));
        List<String> serverLines = new ArrayList<>();
        Path logPath = Path.of("..", "logs", "server.out.log").normalize().toAbsolutePath();
        if (Files.exists(logPath)) {
            try {
                byte[] raw = Files.readAllBytes(logPath);
                String text;
                try {
                    text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
                } catch (Throwable notUtf8) {
                    String nativeEnc = System.getProperty("native.encoding", "GBK");
                    text = new String(raw, java.nio.charset.Charset.forName(nativeEnc));
                }
                String[] all = text.split("\\r?\\n");
                int start = Math.max(0, all.length - 120);
                for (int i = start; i < all.length; i++) {
                    if (!all[i].isEmpty()) serverLines.add(all[i]);
                }
            } catch (Throwable ignored) {}
        }
        res.put("serverLog", serverLines);
        return res;
    }

    // ==================== In-Game Chat GM Commands ====================

    public static String executeChatCommand(ClientSocket client, String rawText) {
        String normalized = rawText.trim();
        if (normalized.startsWith("／")) normalized = "/" + normalized.substring(1);
        String[] parts = normalized.split("\\s+");
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        User user = client.getUsers().isEmpty() ? null : client.getUsers().get(0);
        String accountKey = user != null ? user.getAccountKey() : null;

        try {
            switch (cmd) {
                case "/help", "/gm" -> {
                    return "[GM指令] /char 角色 | /equip 角色 | /unequip [角色] | /god on|off | /maxstat | /clearbox | /kill | /time <秒|unlim|reset> | /gold 数值 | /lv 等级 | /give 物品 [数量]";
                }
                case "/equip", "/穿戴" -> {
                    if (accountKey == null) return "[GM] 未找到当前登录账号";
                    if (parts.length < 2) return "[GM] 用法: /equip <角色名>，如 /equip 超级小乖、/equip 海盗船长";
                    CharacterRegistry.CharDef def = CharacterRegistry.findByQuery(parts[1]);
                    if (def == null) return "[GM] 找不到匹配角色: " + parts[1];
                    CharacterRegistry.setCharacterEquipped(accountKey, def.bomberId(), true);
                    return null;
                }
                case "/unequip", "/卸下" -> {
                    if (accountKey == null) return "[GM] 未找到当前登录账号";
                    if (parts.length >= 2) {
                        CharacterRegistry.CharDef def = CharacterRegistry.findByQuery(parts[1]);
                        if (def == null) return "[GM] 找不到匹配角色: " + parts[1];
                        CharacterRegistry.setCharacterEquipped(accountKey, def.bomberId(), false);
                        return null;
                    }
                    // No argument: unequip currently active extended card, or current super card if active
                    int curBomber = user != null ? user.getSelectedBomber() : 0;
                    int extBomber = CharacterRegistry.resolveEquippedExtendedBomber(accountKey);
                    if (extBomber >= 0) {
                        CharacterRegistry.setCharacterEquipped(accountKey, extBomber, false);
                        return null;
                    }
                    CharacterRegistry.CharDef curDef = CharacterRegistry.findByBomberId(curBomber);
                    if (curDef != null && curDef.cardItemId() > 0) {
                        CharacterRegistry.setCharacterEquipped(accountKey, curDef.bomberId(), false);
                        return null;
                    }
                    return "[GM] 当前未穿戴任何超人或扩展角色卡（也可以指定名称，如 /unequip 超级小乖）";
                }
                case "/char", "/bomber", "/hero" -> {
                    if (parts.length < 2) return "[GM] 用法: /char <角色中文名或编号>，如 /char 海盗船长、/char 布朗熊、/char 皮蛋";
                    CharacterRegistry.CharDef def = CharacterRegistry.findByQuery(parts[1]);
                    if (def == null) return "[GM] 找不到匹配角色: " + parts[1];
                    int slot = 0;
                    if (user != null) {
                        Slot[] slots = Room.INSTANCE.getSlots();
                        for (int i = 0; i < slots.length; i++) {
                            if (slots[i].getUser() == user) { slot = i; break; }
                        }
                    }
                    CharacterRegistry.selectRoomCharacter(slot, def.bomberId());
                    return null;
                }
                case "/god" -> {
                    boolean on = parts.length < 2 ? (godMask == 0) : (!"off".equalsIgnoreCase(parts[1]) && !"0".equals(parts[1]));
                    int mask = on ? humanSlotMask() : 0;
                    updatePlayerMods(mask, auraMask, antiDevilMask, passMask, autoMaxOnStart, INFINITE_SUPPLIES.get(), MONSTER_DROPS_ENABLED.get(), defaultKillMode);
                    return on ? "[GM] 已开启真无敌（水柱/怪物/Boss 免疫）" : "[GM] 已关闭真无敌";
                }
                case "/maxstat" -> {
                    applyPlayerMaxPreset(humanSlotMask());
                    return "[GM] 已拉满局内属性（10泡/满威力/满速/踢鞋/手套）";
                }
                case "/clearbox" -> {
                    clearMapBoxes();
                    return "[GM] 已释放全图清箱水浪";
                }
                case "/quest" -> {
                    if (accountKey == null) return "[GM] 未找到当前登录账号";
                    Map<String, Object> r = ProgressionService.claimReward(accountKey, "all", "");
                    return "[GM] 奖励领取完成：" + r.getOrDefault("claimedSummary", "");
                }
                case "/gold", "/lucci", "/money" -> {
                    if (accountKey == null) return "[GM] 未找到当前登录账号";
                    int amount = parts.length >= 2 ? Integer.parseInt(parts[1]) : 9_999_999;
                    setGold(accountKey, amount);
                    return "[GM] 金币已设为 " + amount;
                }
                case "/lv", "/level" -> {
                    if (accountKey == null) return "[GM] 未找到当前登录账号";
                    int lv = parts.length >= 2 ? Integer.parseInt(parts[1]) : 720;
                    setLevel(accountKey, lv, 0);
                    return "[GM] 等级已设为 Lv." + lv;
                }
                case "/give", "/item" -> {
                    if (accountKey == null) return "[GM] 未找到当前登录账号";
                    if (parts.length < 2) return "[GM] 用法: /give <物品ID或中文名> [数量]";
                    int qty = parts.length >= 3 ? Integer.parseInt(parts[2]) : 1;
                    int itemId = resolveItemId(parts[1]);
                    if (itemId <= 0) return "[GM] 找不到匹配物品: " + parts[1];
                    giveItem(accountKey, itemId, qty, "add");
                    ItemView iv = itemsById().get(itemId);
                    return "[GM] 已发放 " + (iv != null ? iv.zhName : ("#" + itemId)) + " x" + qty;
                }
                case "/expand" -> {
                    if (accountKey == null) return "[GM] 未找到当前登录账号";
                    applyPreset(accountKey, "expand");
                    return "[GM] 已解锁背包扩容 (+50格)";
                }
                case "/supplies", "/itempack" -> {
                    if (accountKey == null) return "[GM] 未找到当前登录账号";
                    applyPreset(accountKey, "supplies");
                    return "[GM] 已发放全套战斗消耗品 x999";
                }
                case "/max" -> {
                    if (accountKey == null) return "[GM] 未找到当前登录账号";
                    applyPreset(accountKey, "max");
                    return "[GM] 已一键满级+满金币+背包扩容";
                }
                case "/revive" -> {
                    int slot = 0;
                    if (parts.length >= 2) {
                        slot = Integer.parseInt(parts[1]) - 1;
                    } else if (user != null) {
                        Slot[] slots = Room.INSTANCE.getSlots();
                        for (int i = 0; i < slots.length; i++) {
                            if (slots[i].getUser() == user) { slot = i; break; }
                        }
                    }
                    Map<String, Object> r = reviveSlot(slot);
                    return Boolean.TRUE.equals(r.get("ok")) ? "[GM] 复活成功" : "[GM] 当前无需复活或不在对局中";
                }
                case "/kill", "/clear" -> {
                    int mode = Room.INSTANCE.getLocalGameMode();
                    if (mode == 14) {
                        String kmode = parts.length >= 2 ? parts[1] : defaultKillMode;
                        Map<String, Object> r = killAllMonsters(kmode);
                        return "[GM] 已清除怪物/Boss: " + r.get("killed") + " 只 (" + r.get("mode") + ")";
                    } else {
                        Map<String, Object> r = killAllAi();
                        return "[GM] 已击败 AI 对手: " + r.get("killed") + " 个";
                    }
                }
                case "/win" -> {
                    winMatch();
                    return "[GM] 已触发直接胜利结算";
                }
                case "/back", "/room" -> {
                    returnToRoom();
                    return "[GM] 正在返回等待房间";
                }
                case "/time" -> {
                    if (parts.length < 2) return "[GM] 用法: /time <秒数|unlim|reset>";
                    if ("reset".equalsIgnoreCase(parts[1]) || "default".equalsIgnoreCase(parts[1])) {
                        updateTimers(180, 120, 10000L, false, true);
                        return "[GM] 已恢复官方默认对局计时";
                    }
                    if ("unlim".equalsIgnoreCase(parts[1]) || "0".equals(parts[1])) {
                        updateTimers(180, 120, 10000L, true, false);
                        return "[GM] 已开启无限时间（正计时无超时）";
                    }
                    int sec = Integer.parseInt(parts[1]);
                    updateTimers(sec, sec, 10000L, false, false);
                    return "[GM] 已实时设置对局限时 " + sec + " 秒";
                }
                case "/shop1" -> {
                    boolean on = parts.length < 2 || (!"off".equalsIgnoreCase(parts[1]) && !"0".equals(parts[1]));
                    setOneGoldShop(on);
                    return on ? "[GM] 全商城 1 金币已开启" : "[GM] 已恢复商城原价";
                }
                case "/notice" -> {
                    if (parts.length < 2) return "[GM] 用法: /notice <公告内容>";
                    String text = normalized.substring(parts[0].length()).trim();
                    broadcastNotice(text);
                    return null;
                }
                default -> {
                    return "[GM] 未知指令 " + cmd + "，输入 /help 查看可用命令";
                }
            }
        } catch (Throwable t) {
            return "[GM] 指令执行失败: " + t.getMessage();
        }
    }

    private static int resolveItemId(String token) {
        try {
            return Integer.parseInt(token);
        } catch (NumberFormatException ignored) {}
        String q = token.toLowerCase(Locale.ROOT);
        for (ItemView v : loadItems()) {
            if (v.zhName.equalsIgnoreCase(token)) return v.itemId;
        }
        for (ItemView v : loadItems()) {
            if (v.zhName.toLowerCase(Locale.ROOT).contains(q) || v.origName.toLowerCase(Locale.ROOT).contains(q)) {
                return v.itemId;
            }
        }
        return -1;
    }

    // ==================== Internal Helpers & Caches ====================

    private static List<ItemView> loadItems() {
        List<ItemView> cur = cachedItems;
        if (cur != null) return cur;
        synchronized (GmService.class) {
            if (cachedItems != null) return cachedItems;
            Map<Integer, Integer> shopPriceByItem = new HashMap<>();
            for (ShopItemEntry s : ShopCatalog.INSTANCE.getDEFAULT_ITEMS()) {
                shopPriceByItem.putIfAbsent(s.getItemId(), s.getTail().getPrice1());
            }
            List<ItemView> list = new ArrayList<>();
            Map<Integer, ItemView> map = new HashMap<>();
            for (ItemDefEntry e : ItemDef.INSTANCE.getDEFAULT_ITEMS()) {
                String zh = SUPPLY_ZH_NAMES.get(e.getItemId());
                if (zh == null) {
                    zh = LocalChineseNames.INSTANCE.item(e.getName(), e.getName(), e.getCategory(), e.getItemId());
                }
                if (zh == null || zh.isBlank()) zh = e.getName();
                boolean inShop = shopPriceByItem.containsKey(e.getItemId());
                int price = shopPriceByItem.getOrDefault(e.getItemId(), 0);
                ItemView v = new ItemView(e.getItemId(), e.getCategory(), zh, e.getName(), e.getDesc(), inShop, price);
                list.add(v);
                map.putIfAbsent(e.getItemId(), v);
            }
            list.sort(Comparator.comparingInt((ItemView v) -> v.inShop ? 0 : 1).thenComparingInt(v -> v.category).thenComparingInt(v -> v.itemId));
            cachedItems = Collections.unmodifiableList(list);
            cachedItemsById = Collections.unmodifiableMap(map);
            return cachedItems;
        }
    }

    private static Map<Integer, ItemView> itemsById() {
        if (cachedItemsById == null) loadItems();
        return cachedItemsById;
    }

    private static List<MapView> loadMaps() {
        List<MapView> cur = cachedMaps;
        if (cur != null) return cur;
        synchronized (GmService.class) {
            if (cachedMaps != null) return cachedMaps;
            List<MapView> list = new ArrayList<>();
            int idx = 0;
            for (FxdynRecord r : FxdynMapInfo.INSTANCE.getLocalizedRecords()) {
                if (r.getFlag() != 0) continue;
                String zh = r.getDisplay();
                if (zh == null || zh.isBlank()) zh = LocalChineseNames.INSTANCE.map(r);
                list.add(new MapView(idx, r.getSortOrder(), r.getName(), zh, r.getGroup()));
                idx++;
            }
            cachedMaps = Collections.unmodifiableList(list);
            return cachedMaps;
        }
    }

    private static String mapNameById(int mapId) {
        for (MapView m : loadMaps()) {
            if (m.mapId == mapId) return m.zhName + " (" + m.name + ")";
        }
        return "Map #" + mapId;
    }

    private static void runOnRoomExecutor(Runnable task) throws Exception {
        EventLoop loop = (EventLoop) readStaticField(Room.class, "executor");
        if (loop == null || loop.inEventLoop()) {
            task.run();
            return;
        }
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] err = {null};
        loop.execute(() -> {
            // P1-6: a caller that already gave up must not run its task late and mutate a newer room state
            if (cancelled.get()) {
                latch.countDown();
                return;
            }
            try {
                task.run();
            } catch (Throwable t) {
                err[0] = t;
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(5, TimeUnit.SECONDS)) {
            cancelled.set(true);
            throw new IllegalStateException("房间线程执行超时");
        }
        if (err[0] != null) {
            if (err[0] instanceof Exception ex) throw ex;
            throw new RuntimeException(err[0]);
        }
    }

    private static Properties economyConfig() throws Exception {
        Field f = LocalEconomy.class.getDeclaredField("config");
        f.setAccessible(true);
        return (Properties) f.get(null);
    }

    private static Object readStaticField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeStaticField(Class<?> cls, String name, Object val) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            f.set(null, val);
        } catch (Throwable ignored) {}
    }

    private static Path accountsDir() {
        return Path.of(System.getProperty("bnbemu.accountsDir", "data/local-accounts"));
    }

    private static void requireAccountKey(String key) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("账号名不能为空");
    }

    private static String sha256Hex(String input) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    private static String modeLabel(int mode) {
        return switch (mode) {
            case 0 -> "对战模式 (PvP)";
            case 14 -> "怪物 / Boss 模式";
            case 15 -> "单人练习模式";
            case 16 -> "激战模式 (NPC)";
            default -> "模式 #" + mode;
        };
    }

    private static String categoryLabel(int cat) {
        return switch (cat) {
            case 1 -> "战斗消耗品";
            case 3 -> "角色/基础";
            case 10 -> "装饰/场景";
            case 11 -> "面饰/眼镜";
            case 12 -> "头饰/服饰";
            case 13 -> "背饰/披风";
            case 14 -> "水泡皮肤";
            case 15 -> "实用/特殊道具";
            case 16 -> "角色解锁卡";
            case 17 -> "翅膀/特效";
            case 18 -> "名牌/背景装饰";
            case 19 -> "套装/时装";
            case 20 -> "背景/旗帜/边框";
            case 36 -> "角色进阶卡";
            default -> "分类 " + cat;
        };
    }

    @FunctionalInterface
    public interface AccountMutator {
        LocalShopAccount apply(LocalShopAccount old) throws Exception;
    }

    private record OnlineBinding(ClientSocket socket, User user, int slotIndex) {}
    private record ItemView(int itemId, int category, String zhName, String origName, String desc, boolean inShop, int shopPrice) {}
    private record MapView(int mapId, int themeId, String name, String zhName, String group) {}
}
