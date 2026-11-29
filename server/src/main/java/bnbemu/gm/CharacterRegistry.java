package bnbemu.gm;

import bnbemu.netty.ClientSocket;
import bnbemu.packet.ChannelsExtraInfoKt;
import bnbemu.packet.ItemDef;
import bnbemu.packet.ItemDefEntry;
import bnbemu.packet.ShopCatalog;
import bnbemu.packet.ShopItemEntry;
import bnbemu.packet.ShopItemTail;
import bnbemu.packet.SsdCompressionKt;
import bnbemu.packet.room.SlotBomberKt;
import bnbemu.server.LocalEconomy;
import bnbemu.server.LocalShop;
import bnbemu.server.LocalShopAccount;
import bnbemu.server.LocalShopStore;
import bnbemu.server.Room;
import bnbemu.server.Slot;
import bnbemu.server.SlotKt;
import bnbemu.server.User;
import kotlin.Pair;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 30-Character Registry (Base 8 + Native Super 6 + Extended/Collab/314 Ported 16).
 *
 * Implements the "buy in shop -> unlock card (cat=16) -> selectable in room" model
 * matching official CN/TW PopTag servers, backed by Attr/BomberAttr exact stats.
 */
public final class CharacterRegistry {
    public record CharDef(
        int bomberId,
        String code,
        String name,
        String enName,
        String tier,       // "base", "super", "extended"
        int baseCharId,
        int equipSubIdx,   // 0..7 for base/native-super (slots 144..151); 8..23 for 16 extended (slots 152..167, inside CA.exe bucket 6's 24-slot limit!)
        int cardItemId,    // 0 for free base characters; 2082 or 91600008..91600031 for unlockable
        int shopProdId,    // 0 for free base characters; 91600000 + bomberId
        String spriteKey,
        int price,
        int minSpeed,
        int maxSpeed,
        int minBomb,
        int maxBomb,
        int minPower,
        int maxPower,
        boolean experimental,
        String stabilityNote
    ) {
        public int equipSlot() {
            return 144 + equipSubIdx;
        }
    }

    public static final int RANDOM_BOMBER = 13;

    private static volatile boolean unlockAll = false; // Default false = 买谁解锁谁
    private static volatile boolean catalogInstalled = false;

    public static final List<CharDef> CHARACTERS = List.of(
        // === Base 8 (Always unlocked) ===
        new CharDef(0,  "C00", "皮蛋",       "Dao",          "base",     0,  0,  0,        0,        "Item/Bomber0",  0,      5, 7,  1, 10, 1, 7, false, ""),
        new CharDef(1,  "C01", "黑妞",       "Dizini",       "base",     1,  1,  0,        0,        "Item/Bomber1",  0,      4, 8,  2, 7,  1, 9, false, ""),
        new CharDef(2,  "C03", "小强",       "Mos",          "base",     2,  2,  0,        0,        "Item/Bomber2",  0,      5, 8,  1, 8,  1, 5, false, ""),
        new CharDef(3,  "C05", "葱头",       "Ethi",         "base",     3,  3,  0,        0,        "Item/Bomber3",  0,      4, 8,  1, 10, 1, 8, false, ""),
        new CharDef(4,  "C04", "蓝蓝",       "Marid",        "base",     4,  4,  0,        0,        "Item/Bomber4",  0,      4, 8,  2, 9,  1, 6, false, ""),
        new CharDef(5,  "C06", "宝宝",       "Bazzi",        "base",     5,  5,  0,        0,        "Item/Bomber5",  0,      5, 9,  1, 6,  1, 7, false, ""),
        new CharDef(6,  "C02", "小乖",       "Uni",          "base",     6,  6,  0,        0,        "Item/Bomber6",  0,      5, 8,  1, 6,  2, 7, false, ""),
        new CharDef(7,  "C07", "墩墩",       "Kephi",        "base",     7,  7,  0,        0,        "Item/Bomber7",  0,      4, 8,  1, 9,  2, 8, false, ""),

        // === Native 6 Super Characters (.patch 0x00b94100 toggleable via card in equip slots 144..151) ===
        new CharDef(10, "C10", "蓝妹妹",     "SuperMarid",   "super",    4,  4,  2082,     91600010, "Item/Bomber10", 120000, 5, 9,  2, 9,  1, 7, false, ""),
        new CharDef(11, "C11", "墩小爷",     "SuperKephi",   "super",    7,  7,  91600011, 91600011, "Item/Bomber11", 180000, 5, 9,  2, 8,  1, 9, false, ""),
        new CharDef(12, "C12", "超级小乖",   "SuperUni",     "super",    6,  6,  91600012, 91600012, "Item/Bomber12", 180000, 5, 8,  2, 8,  2, 7, false, ""),
        new CharDef(14, "C13", "皮蛋超人",   "SuperDao",     "super",    0,  0,  91600014, 91600014, "Item/Bomber14", 200000, 6, 10, 2, 8,  1, 8, false, ""),
        new CharDef(17, "C20", "超级小强",   "SuperMos",     "super",    2,  2,  91600017, 91600017, "Item/Bomber17", 200000, 6, 8,  2, 9,  1, 9, false, ""),
        new CharDef(18, "C21", "超级黑妞",   "SuperDizni",   "super",    1,  1,  91600018, 91600018, "Item/Bomber18", 200000, 5, 9,  2, 9,  2, 8, false, ""),

        // === Extended, Collab & 314 CN Ported 16 Characters (equipSubIdx 8..23 -> equipSlot 152..167) ===
        new CharDef(8,  "C08", "月野兔",     "Moon",         "extended", 8,  8,  91600008, 91600008, "Item/Bomber8",  150000, 6, 10, 2, 9,  1, 7, false, ""),
        new CharDef(9,  "C09", "小忽",       "Hoo",          "extended", 9,  9,  91600009, 91600009, "Item/Bomber9",  150000, 5, 10, 3, 9,  1, 7, false, ""),
        new CharDef(15, "C18", "超级月野兔", "SuperMoon",    "extended", 15, 10, 91600015, 91600015, "Item/Bomber15", 250000, 6, 10, 2, 9,  2, 8, false, ""),
        new CharDef(16, "C19", "洋葱妹妹",   "Onion",        "extended", 16, 11, 91600016, 91600016, "Item/Bomber16", 160000, 7, 9,  1, 9,  1, 8, false, ""),
        new CharDef(19, "C22", "雷",         "Ray",          "extended", 19, 12, 91600019, 91600019, "Item/Bomber19", 160000, 6, 10, 2, 9,  1, 7, false, ""),
        new CharDef(21, "C14", "海盗船长",   "Lodumani",     "extended", 21, 13, 91600021, 91600021, "Item/Bomber21", 280000, 6, 9,  3, 9,  3, 7, false, ""),
        new CharDef(22, "C15", "圣诞老人",   "Santa",        "extended", 22, 14, 91600022, 91600022, "Item/Bomber22", 280000, 5, 9,  2, 9,  2, 8, false, ""),
        new CharDef(23, "C17", "超级葱头",   "SuperEthi",    "extended", 23, 15, 91600023, 91600023, "Item/Bomber23", 220000, 5, 10, 3, 9,  1, 7, false, ""),
        new CharDef(24, "C16", "赤眼武道家", "DarkFighter",  "extended", 24, 16, 91600024, 91600024, "Item/Bomber24", 260000, 5, 9,  2, 9,  2, 8, false, ""),
        new CharDef(25, "C25", "超级小忽",   "SuperHoo",     "extended", 25, 17, 91600025, 91600025, "Item/Bomber25", 260000, 6, 10, 3, 9,  2, 8, false, ""),
        new CharDef(26, "C26", "露西",       "Lucy",         "extended", 26, 18, 91600026, 91600026, "Item/Bomber26", 160000, 6, 10, 2, 9,  1, 7, false, ""),
        new CharDef(27, "C27", "超级雷",     "SuperRay",     "extended", 27, 19, 91600027, 91600027, "Item/Bomber27", 260000, 6, 10, 2, 9,  2, 8, false, ""),
        new CharDef(28, "C28", "超级露西",   "SuperLucy",    "extended", 28, 20, 91600028, 91600028, "Item/Bomber28", 260000, 6, 10, 2, 9,  2, 8, false, ""),
        new CharDef(29, "C29", "超级洋葱妹妹", "SuperOnion", "extended", 29, 21, 91600029, 91600029, "Item/Bomber29", 280000, 7, 10, 2, 10, 1, 7, false, ""),
        new CharDef(30, "C23", "布朗熊",     "Brown",        "extended", 30, 22, 91600030, 91600030, "Item/Bomber30", 220000, 4, 6,  3, 10, 2, 10, false, ""),
        new CharDef(31, "C24", "可妮兔",     "Cony",         "extended", 31, 23, 91600031, 91600031, "Item/Bomber31", 220000, 7, 10, 1, 7,  1, 9, false, "")
    );

    private static final Map<Integer, CharDef> BY_BOMBER_ID = new LinkedHashMap<>();
    private static final Map<Integer, CharDef> BY_CARD_ITEM_ID = new LinkedHashMap<>();
    static {
        for (CharDef c : CHARACTERS) {
            BY_BOMBER_ID.put(c.bomberId, c);
            if (c.cardItemId > 0) {
                BY_CARD_ITEM_ID.put(c.cardItemId, c);
            }
        }
    }

    private CharacterRegistry() {}

    public static CharDef findByBomberId(int bomberId) {
        return BY_BOMBER_ID.get(bomberId);
    }

    public static CharDef findByCardItemId(int itemId) {
        return BY_CARD_ITEM_ID.get(itemId);
    }

    public static CharDef findByQuery(String token) {
        if (token == null || token.isBlank()) return null;
        String t = token.trim();
        try {
            int id = Integer.parseInt(t);
            return BY_BOMBER_ID.get(id);
        } catch (NumberFormatException ignored) {}
        String low = t.toLowerCase(Locale.ROOT);
        for (CharDef c : CHARACTERS) {
            if (c.name.equalsIgnoreCase(t) || c.enName.equalsIgnoreCase(t) || c.code.equalsIgnoreCase(t)) {
                return c;
            }
        }
        for (CharDef c : CHARACTERS) {
            if (c.name.toLowerCase(Locale.ROOT).contains(low) || c.enName.toLowerCase(Locale.ROOT).contains(low)) {
                return c;
            }
        }
        return null;
    }

    public static boolean isValidBomberId(int bomberId) {
        return bomberId == RANDOM_BOMBER || BY_BOMBER_ID.containsKey(bomberId);
    }

    /**
     * Returns the base character ID (0..7) for a native super character (10,11,12,14,17,18),
     * or -1 if bomberId is not one of the 6 native 3x3-grid super characters.
     */
    public static int getNativeBaseForSuper(int bomberId) {
        CharDef def = BY_BOMBER_ID.get(bomberId);
        if (def != null && "super".equals(def.tier) && def.baseCharId >= 0 && def.baseCharId <= 7) {
            return def.baseCharId;
        }
        return -1;
    }

    /**
     * Mirrors CA.exe 0x00672024 / 0x0065975c: if a player has a cat=16 super card equipped in
     * equipSlot = 144 + baseBomberId (for baseBomberId in 0..7) and owns that card, resolves
     * the effective super bomberId (e.g. 7 -> 11 墩小爷, 4 -> 10 蓝妹妹, 6 -> 12 超级小乖).
     */
    public static int resolveEquippedBomberForBase(String accountKey, int baseBomberId) {
        if (baseBomberId < 0 || baseBomberId > 7) return baseBomberId;
        if (accountKey == null || accountKey.isBlank()) return baseBomberId;
        try {
            LocalShopAccount acc = LocalShop.INSTANCE.getStore().account(accountKey);
            Map<Integer, Integer> eq0 = acc.getEquipment().get(0);
            if (eq0 == null) return baseBomberId;
            Integer equippedItemId = eq0.get(144 + baseBomberId);
            if (equippedItemId == null || equippedItemId <= 0) return baseBomberId;
            if (!acc.getItems().containsKey(equippedItemId)) return baseBomberId;
            CharDef card = BY_CARD_ITEM_ID.get(equippedItemId);
            if (card != null && !card.experimental && "super".equals(card.tier) && card.baseCharId == baseBomberId) {
                return card.bomberId;
            }
        } catch (Throwable ignored) {}
        return baseBomberId;
    }

    /**
     * Checks equipment[0] slots >= 152 for an equipped & owned extended character unlock card
     * (e.g. 91600021 海盗船长 in slot 165 = 144+21). Returns its bomberId or -1 if none equipped.
     */
    public static int resolveEquippedExtendedBomber(String accountKey) {
        if (accountKey == null || accountKey.isBlank()) return -1;
        try {
            LocalShopAccount acc = LocalShop.INSTANCE.getStore().account(accountKey);
            Map<Integer, Integer> eq0 = acc.getEquipment().get(0);
            if (eq0 == null || eq0.isEmpty()) return -1;
            int found = -1;
            for (Map.Entry<Integer, Integer> e : eq0.entrySet()) {
                int slot = e.getKey();
                int itemId = e.getValue() != null ? e.getValue() : 0;
                if (slot < 152 || itemId <= 0) continue;
                if (!acc.getItems().containsKey(itemId)) continue;
                CharDef card = BY_CARD_ITEM_ID.get(itemId);
                if (card != null && !card.experimental && "extended".equals(card.tier)) {
                    found = card.bomberId;
                }
            }
            return found;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * Resolves the authoritative bomberId for an account entering a lobby/room or after unequip:
     * 1) If an extended character card (slot >= 152) is equipped & owned -> returns that extended bomberId.
     * 2) Otherwise resolves the base character (0..7, downgrading unequipped super/extended cleanly!)
     *    and upgrades it only if its native super card (slot 144+base) is currently equipped & owned.
     */
    public static int resolveEffectiveBomber(String accountKey, int currentBomber) {
        int ext = resolveEquippedExtendedBomber(accountKey);
        if (ext >= 0 && ownsCharacter(accountKey, ext)) {
            return ext;
        }
        int baseId;
        if (currentBomber >= 0 && currentBomber <= 7) {
            baseId = currentBomber;
        } else {
            int nativeBase = getNativeBaseForSuper(currentBomber);
            baseId = (nativeBase >= 0) ? nativeBase : 0;
        }
        return resolveEquippedBomberForBase(accountKey, baseId);
    }

    /**
     * Persists a single extended character card equip (cardItemId > 0) or unequip (cardItemId == 0)
     * in equipment[0], automatically clearing any other extended card in slots >= 152 so MyPage
     * always displays at most one active extended character unlock card cleanly.
     */
    public static LocalShopAccount equipSingleExtendedCard(
        String accountKey,
        int equipSlot,
        int cardItemId,
        List<Pair<Integer, Integer>> extraSafePairs
    ) {
        LocalShopStore store = LocalShop.INSTANCE.getStore();
        LocalShopAccount acc = store.account(accountKey);
        List<Pair<Integer, Integer>> changes = new ArrayList<>();
        Map<Integer, Integer> eq0 = acc.getEquipment().get(0);
        if (eq0 != null) {
            for (Map.Entry<Integer, Integer> e : eq0.entrySet()) {
                int s = e.getKey();
                int iid = e.getValue() != null ? e.getValue() : 0;
                if (s >= 152 && s != equipSlot && iid > 0) {
                    CharDef c = BY_CARD_ITEM_ID.get(iid);
                    if (c != null && "extended".equals(c.tier)) {
                        changes.add(new Pair<>(s, 0));
                    }
                }
            }
        }
        if (extraSafePairs != null && !extraSafePairs.isEmpty()) {
            changes.addAll(extraSafePairs);
        }
        changes.add(new Pair<>(equipSlot, cardItemId));
        // P0-2: changeEquipment() commits inside the Kotlin store, so validate the intended slots first.
        GmService.validateEquipmentChange(acc, changes);
        return store.changeEquipment(accountKey, 0, changes);
    }

    /**
     * Unequips all extended character unlock cards (slots >= 152) on the account so clicking a
     * base/super character on the room 3x3 grid cleanly switches back without snapping back later.
     */
    public static boolean clearEquippedExtendedCards(String accountKey) {
        if (accountKey == null || accountKey.isBlank()) return false;
        try {
            LocalShopStore store = LocalShop.INSTANCE.getStore();
            LocalShopAccount acc = store.account(accountKey);
            Map<Integer, Integer> eq0 = acc.getEquipment().get(0);
            if (eq0 == null || eq0.isEmpty()) return false;
            List<Pair<Integer, Integer>> unequip = new ArrayList<>();
            for (Map.Entry<Integer, Integer> e : eq0.entrySet()) {
                int s = e.getKey();
                int iid = e.getValue() != null ? e.getValue() : 0;
                if (s >= 152 && iid > 0) {
                    CharDef c = BY_CARD_ITEM_ID.get(iid);
                    if (c != null && "extended".equals(c.tier)) {
                        unequip.add(new Pair<>(s, 0));
                    }
                }
            }
            if (unequip.isEmpty()) return false;
            GmService.validateEquipmentChange(acc, unequip);
            store.changeEquipment(accountKey, 0, unequip);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isUnlockAll() {
        return unlockAll;
    }

    /**
     * Injects all 22 character unlock cards into ItemDef and ShopCatalog lazy delegates at startup.
     *
     * CA.exe shop routing (verified via 0x00661504 / 0x00661825 / 0x00670732 / 0x006769a0):
     * - shopCat = 16 -> Tab 1 (道具) -> SubTab 0 (功能/角色, front page!)
     * - tail.f7 <= -10000 -> ALSO pinned on Tab 0 (推荐 Shop Home)!
     * - itemCat = 16 -> CA.exe 0x006769a0 loads sprite "Item/Bomber%d" (packed in fx.idd).
     */
    public static synchronized void installShopCards() {
        if (catalogInstalled) return;
        try {
            // 1. Ensure ItemDef has all 22 character cards (and fix spriteKey/targetCharId on any existing)
            List<ItemDefEntry> origItems = ItemDef.INSTANCE.getDEFAULT_ITEMS();
            Map<Integer, CharDef> byCard = new HashMap<>(BY_CARD_ITEM_ID);
            List<ItemDefEntry> mergedItems = new ArrayList<>(origItems.size() + 8);
            Set<Integer> existingItemIds = new HashSet<>();
            boolean itemsChanged = false;
            for (ItemDefEntry e : origItems) {
                CharDef c = byCard.get(e.getItemId());
                if (c != null && (!c.spriteKey.equals(e.getName()) || e.getTargetCharId() != c.equipSubIdx)) {
                    mergedItems.add(new ItemDefEntry(
                        c.cardItemId,
                        16,
                        c.spriteKey,
                        c.bomberId,
                        c.equipSubIdx,
                        1,
                        c.name + "使用权",
                        0,
                        1
                    ));
                    itemsChanged = true;
                } else {
                    mergedItems.add(e);
                }
                existingItemIds.add(e.getItemId());
            }
            int addedItems = 0;
            for (CharDef c : CHARACTERS) {
                if (c.cardItemId > 0 && !existingItemIds.contains(c.cardItemId)) {
                    mergedItems.add(new ItemDefEntry(
                        c.cardItemId,
                        16,
                        c.spriteKey,
                        c.bomberId,
                        c.equipSubIdx,
                        1,
                        c.name + "使用权",
                        0,
                        1
                    ));
                    existingItemIds.add(c.cardItemId);
                    addedItems++;
                    itemsChanged = true;
                }
            }
            // 2. Inject all 22 stable character cards into ShopCatalog:
            //    shopCat = 16 -> Tab 1 (道具) SubTab 0; f7 = -10100 - bomberId -> ALSO featured in Tab 0 (推荐)!
            List<ShopItemEntry> origShop = ShopCatalog.INSTANCE.getDEFAULT_ITEMS();
            Set<Integer> existingProdIds = new HashSet<>();
            Set<Integer> existingShopItems = new HashSet<>();
            for (ShopItemEntry sp : origShop) {
                existingProdIds.add(sp.getProdId());
                existingShopItems.add(sp.getItemId());
            }

            List<ShopItemEntry> mergedShop = new ArrayList<>(origShop);
            int addedShop = 0;
            for (CharDef c : CHARACTERS) {
                if (c.cardItemId > 0 && !c.experimental && !existingProdIds.contains(c.shopProdId) && !existingShopItems.contains(c.cardItemId)) {
                    long featuredRank = -10100L - c.bomberId; // <= -10000: also appears in Tab 0 (推荐)
                    ShopItemTail tail = new ShopItemTail(c.price, c.price, 0, 0, 0, 0, featuredRank, 0, 1, 0L, 0, 0L, 0L, 1);
                    mergedShop.add(new ShopItemEntry(
                        c.shopProdId,
                        16,
                        c.name + "解锁卡",
                        1,
                        c.cardItemId,
                        1,
                        c.spriteKey,
                        tail
                    ));
                    existingProdIds.add(c.shopProdId);
                    existingShopItems.add(c.cardItemId);
                    addedShop++;
                }
            }
            // 3. Load verified CN cosmetics & hidden 2010 shop expansion from /data/cn_shop_expansion.tsv
            int expItemAdded = 0;
            int expShopAdded = 0;
            try (InputStream in = CharacterRegistry.class.getResourceAsStream("/data/cn_shop_expansion.tsv")) {
                if (in != null) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (line.isEmpty() || line.startsWith("#")) continue;
                            String[] c = line.split("\t", -1);
                            if (c.length < 12) continue;
                            int itemId = Integer.parseInt(c[0].trim());
                            int prodId = Integer.parseInt(c[1].trim());
                            int itemCat = Integer.parseInt(c[2].trim());
                            int shopCat = Integer.parseInt(c[3].trim());
                            int periodType = Integer.parseInt(c[4].trim());
                            String defName = c[5].trim();
                            int skinId = Integer.parseInt(c[6].trim());
                            int targetCharId = Integer.parseInt(c[7].trim());
                            int param = Integer.parseInt(c[8].trim());
                            String shopName = c[9].trim();
                            String shopDesc = c[10].trim();
                            int price = Integer.parseInt(c[11].trim());
                            if (!existingItemIds.contains(itemId)) {
                                mergedItems.add(new ItemDefEntry(
                                    itemId, itemCat, defName, skinId, targetCharId, param, shopName, 0, 1
                                ));
                                existingItemIds.add(itemId);
                                expItemAdded++;
                                itemsChanged = true;
                            }
                            if (!existingProdIds.contains(prodId) && !existingShopItems.contains(itemId)) {
                                ShopItemTail tail = new ShopItemTail(price, price, 0, 0, 0, 0, 0L, 0, 1, 0L, 0, 0L, 0L, 1);
                                mergedShop.add(new ShopItemEntry(
                                    prodId, shopCat, shopName, periodType, itemId, 1, shopDesc, tail
                                ));
                                existingProdIds.add(prodId);
                                existingShopItems.add(itemId);
                                expShopAdded++;
                                addedShop++;
                            }
                        }
                    }
                }
            } catch (Throwable ex) {
                System.err.println("[GM] 加载 cn_shop_expansion.tsv 失败: " + ex);
            }

            if (itemsChanged) {
                setLazyValue(ItemDef.class, "DEFAULT_ITEMS$delegate", Collections.unmodifiableList(mergedItems));
                byte[] itemBlob = ItemDef.INSTANCE.encode(mergedItems);
                setLazyValue(ItemDef.class, "CACHED_BLOB$delegate", itemBlob);
            }
            if (addedShop > 0) {
                List<ShopItemEntry> immutableShop = Collections.unmodifiableList(mergedShop);
                setLazyValue(ShopCatalog.class, "DEFAULT_ITEMS$delegate", immutableShop);
                byte[] block = ShopCatalog.INSTANCE.buildBlock(immutableShop);
                byte[] compressed = SsdCompressionKt.compressLargeSsd(block);
                int compLen = (compressed[1] & 0xFF) | ((compressed[2] & 0xFF) << 8) | ((compressed[3] & 0xFF) << 16);
                int newHash = ShopCatalog.INSTANCE.adler32Zero(compressed, 5, compLen);
                byte[] encodedBlob = ChannelsExtraInfoKt.ssdEncode(compressed);
                setLazyValue(ShopCatalog.class, "CATALOG_HASH$delegate", newHash);
                setLazyValue(ShopCatalog.class, "CACHED_BLOB$delegate", encodedBlob);
            }

            catalogInstalled = true;
            GmService.log("已注册全角色与国服商城扩容: 30 角色卡 + 国服/隐藏装扮 (+ItemDef " + (addedItems + expItemAdded) + ", +ShopCatalog " + addedShop + ", 其中扩容 " + expShopAdded + ")");
        } catch (Throwable t) {
            System.err.println("[GM] installShopCards failed: " + t);
            t.printStackTrace(System.err);
        }
    }

    private static void setLazyValue(Class<?> owner, String fieldName, Object value) throws Exception {
        Field delegateField = owner.getDeclaredField(fieldName);
        delegateField.setAccessible(true);
        Object lazyObj = delegateField.get(null);
        Field valField = lazyObj.getClass().getDeclaredField("_value");
        valField.setAccessible(true);
        valField.set(lazyObj, value);
    }

    public static boolean ownsCharacter(String accountKey, int bomberId) {
        if (bomberId >= 0 && bomberId <= 7) return true;
        if (bomberId == RANDOM_BOMBER) return true;
        CharDef def = BY_BOMBER_ID.get(bomberId);
        if (def == null || def.experimental) return false;
        if (unlockAll) return true;
        if (accountKey == null || accountKey.isBlank()) return false;
        try {
            LocalShopAccount acc = LocalShop.INSTANCE.getStore().account(accountKey);
            return acc.getItems().containsKey(def.cardItemId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Map<String, Object> getCatalogView(String accountKey) {
        if (accountKey == null || accountKey.isBlank()) {
            accountKey = GmService.resolveDefaultAccountKey();
        }
        LocalShopAccount acc = null;
        if (accountKey != null && !accountKey.isBlank()) {
            try {
                acc = LocalShop.INSTANCE.getStore().account(accountKey);
            } catch (Throwable ignored) {}
        }

        List<Map<String, Object>> list = new ArrayList<>();
        int unlockedCount = 0;
        for (CharDef c : CHARACTERS) {
            boolean free = (c.cardItemId == 0);
            boolean cardOwned = !free && acc != null && acc.getItems().containsKey(c.cardItemId);
            boolean owned = !c.experimental && (free || unlockAll || cardOwned);
            if (owned) unlockedCount++;
            boolean equipped = false;
            if (!free && cardOwned && acc != null) {
                Map<Integer, Integer> eq0 = acc.getEquipment().get(0);
                if (eq0 != null) {
                    Integer eqId = eq0.get(c.equipSlot());
                    equipped = eqId != null && eqId == c.cardItemId;
                }
            }

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bomberId", c.bomberId);
            m.put("code", c.code);
            m.put("name", c.name);
            m.put("enName", c.enName);
            m.put("tier", c.tier);
            m.put("baseCharId", c.baseCharId);
            m.put("equipSlot", c.equipSlot());
            m.put("cardItemId", c.cardItemId);
            m.put("shopProdId", c.shopProdId);
            m.put("price", GmService.isOneGoldShop() && c.price > 0 ? 1 : c.price);
            m.put("origPrice", c.price);
            m.put("free", free);
            m.put("cardOwned", cardOwned);
            m.put("owned", owned);
            m.put("equipped", equipped);
            m.put("experimental", c.experimental);
            m.put("stabilityNote", c.stabilityNote);
            m.put("portrait", String.format("/assets/chars/char_%02d.png", c.bomberId));
            m.put("minSpeed", c.minSpeed);
            m.put("maxSpeed", c.maxSpeed);
            m.put("minBomb", c.minBomb);
            m.put("maxBomb", c.maxBomb);
            m.put("minPower", c.minPower);
            m.put("maxPower", c.maxPower);
            list.add(m);
        }

        List<Map<String, Object>> unported = Collections.emptyList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("unlockAll", unlockAll);
        out.put("unlockedCount", unlockedCount);
        out.put("totalCount", CHARACTERS.size());
        out.put("accountKey", accountKey == null ? "" : accountKey);
        out.put("lucci", acc != null ? acc.getLucci() : 0);
        out.put("characters", list);
        out.put("unported314", unported);
        return out;
    }

    public static Map<String, Object> buyCharacterCard(String accountKey, int bomberId) throws Exception {
        if (accountKey == null || accountKey.isBlank()) {
            accountKey = GmService.resolveDefaultAccountKey();
        }
        if (accountKey == null || accountKey.isBlank()) {
            throw new IllegalArgumentException("请先选择或登录账号");
        }
        CharDef def = BY_BOMBER_ID.get(bomberId);
        if (def == null) {
            throw new IllegalArgumentException("未知的角色 ID: " + bomberId);
        }
        if (def.experimental) {
            throw new IllegalStateException(def.name + " 为 2010 缺资产隔离角色（" + def.stabilityNote + "），暂不开放购买");
        }
        if (def.cardItemId == 0) {
            throw new IllegalArgumentException(def.name + " 为默认免费角色，无需购买");
        }
        int cost = GmService.isOneGoldShop() ? 1 : def.price;
        final boolean[] expansionAdded = {false};
        LocalShopAccount next = GmService.mutateAccountPublic(accountKey, old -> {
            if (old.getItems().containsKey(def.cardItemId)) {
                throw new IllegalStateException("账号已拥有 " + def.name + " 解锁卡");
            }
            if (old.getLucci() < cost) {
                throw new IllegalStateException("金币不足（需要 " + cost + " 金币，当前 " + old.getLucci() + "）");
            }
            Map<Integer, Integer> bag = new LinkedHashMap<>(old.getItems());
            int cap = old.getBagCapacity();
            // P0-2: decide the capacity BEFORE charging. A full bag may only accept the card via the
            // +50 expansion card; if even that is not enough we refuse instead of writing a broken save.
            if (bag.size() >= cap && !bag.containsKey(LocalShopStore.BAG_EXPANSION_ID)) {
                bag.put(LocalShopStore.BAG_EXPANSION_ID, 1);
                cap = LocalShopStore.CAPACITY + 50;
                expansionAdded[0] = true;
            }
            if (bag.size() >= cap) {
                throw new IllegalStateException("背包已满（上限 128/178 格），请先清理背包");
            }
            bag.put(def.cardItemId, 1);
            return old.copy(
                old.getLucci() - cost,
                Collections.unmodifiableMap(bag),
                old.getEquipment(),
                old.getTotalExperience(),
                old.getRewardReceipts()
            );
        });

        Map<Integer, Integer> added = new LinkedHashMap<>();
        if (expansionAdded[0]) added.put(LocalShopStore.BAG_EXPANSION_ID, 1);
        added.put(def.cardItemId, 1);
        GmService.syncAccountPublic(
            accountKey, next, true, false, added, false,
            "[角色商城] 成功购买「" + def.name + "」解锁卡 (-" + cost + " 金币)"
        );
        GmService.log("购卡解锁角色 account=" + accountKey + " bomber=" + bomberId + " (" + def.name + ") item=" + def.cardItemId + " cost=" + cost);

        // Remember the genuinely successful card purchase so C273 (bucket-6 snapshot from CA.exe)
        // can prefer this card instead of being pulled back to a stale 166 Brown Bear slot.
        GmBootstrap.recordCardPurchase(accountKey, -1, def.cardItemId);

        // Auto-equip newly purchased card (matching in-game Shop behavior) so it works right away and can be unequipped anytime.
        // P1-9: report "purchased" and "equipped" separately - during a match the card is bought but only
        // takes effect next round, which must be visible to the launcher instead of a silent failure.
        boolean inMatch = GmService.isMatchRunning();
        boolean equipped = false;
        String equipError = null;
        if (!inMatch) {
            try {
                setCharacterEquipped(accountKey, bomberId, true);
                equipped = true;
            } catch (Throwable t) {
                equipError = t.getMessage();
                GmService.log("购卡后自动穿戴失败 account=" + accountKey + " bomber=" + bomberId + " -> " + equipError);
            }
        }

        Map<String, Object> out = getCatalogView(accountKey);
        out.put("purchased", true);
        out.put("equipped", equipped);
        out.put("inMatch", inMatch);
        out.put("boughtBomberId", bomberId);
        out.put("boughtName", def.name);
        out.put("message", equipped
            ? ("已购买并穿戴「" + def.name + "」")
            : (inMatch
                ? ("已购买「" + def.name + "」，当前在对局中，下局生效")
                : ("已购买「" + def.name + "」，但自动穿戴未生效"
                    + (equipError == null ? "，请到角色馆手动穿戴" : ("（" + equipError + "）")))));
        return out;
    }

    /**
     * Equips or unequips an owned super or extended character unlock card directly (used by GM UI
     * and /equip, /unequip chat commands). Synchronizes equipment[0], UserInventory (op 198),
     * right 3x3 portrait grid, and waiting room 1P slot immediately!
     */
    public static Map<String, Object> setCharacterEquipped(String accountKey, int bomberId, boolean equipped) throws Exception {
        if (accountKey == null || accountKey.isBlank()) {
            accountKey = GmService.resolveDefaultAccountKey();
        }
        if (accountKey == null || accountKey.isBlank()) {
            throw new IllegalArgumentException("请先选择或登录账号");
        }
        CharDef def = BY_BOMBER_ID.get(bomberId);
        if (def == null || def.cardItemId <= 0) {
            throw new IllegalArgumentException("该角色无需穿戴或卸下解锁卡");
        }
        if (def.experimental) {
            throw new IllegalStateException("「" + def.name + "」暂不支持穿戴");
        }
        if (GmService.isMatchRunning()) {
            throw new IllegalStateException("对局进行中不可穿卸角色卡，请回房间后再试");
        }
        LocalShopStore store = LocalShop.INSTANCE.getStore();
        LocalShopAccount acc = store.account(accountKey);
        if (equipped && !acc.getItems().containsKey(def.cardItemId)) {
            throw new IllegalStateException("账号尚未购买「" + def.name + "」解锁卡");
        }

        LocalShopAccount next;
        int targetBomber;
        String notice;
        if ("super".equals(def.tier)) {
            List<Pair<Integer, Integer>> changes = new ArrayList<>();
            if (equipped) {
                // Equipping a native super clears any extended card so the super character is active immediately
                Map<Integer, Integer> eq0 = acc.getEquipment().get(0);
                if (eq0 != null) {
                    for (Map.Entry<Integer, Integer> e : eq0.entrySet()) {
                        if (e.getKey() >= 152 && e.getValue() != null && e.getValue() > 0) {
                            CharDef ext = BY_CARD_ITEM_ID.get(e.getValue());
                            if (ext != null && "extended".equals(ext.tier)) {
                                changes.add(new Pair<>(e.getKey(), 0));
                            }
                        }
                    }
                }
                changes.add(new Pair<>(def.equipSlot(), def.cardItemId));
                targetBomber = def.bomberId;
                notice = "[角色卡] 已穿戴「" + def.name + "」，右侧头像与当前角色已同步生效";
            } else {
                changes.add(new Pair<>(def.equipSlot(), 0));
                targetBomber = def.baseCharId;
                CharDef baseDef = BY_BOMBER_ID.get(def.baseCharId);
                String baseName = baseDef != null ? baseDef.name : ("角色#" + def.baseCharId);
                notice = "[角色卡] 已卸下「" + def.name + "」，恢复为「" + baseName + "」";
            }
            GmService.validateEquipmentChange(acc, changes);
            next = store.changeEquipment(accountKey, 0, changes);
        } else {            // Extended character card (slots 152..167)
            if (equipped) {
                next = equipSingleExtendedCard(accountKey, def.equipSlot(), def.cardItemId, null);
                targetBomber = def.bomberId;
                notice = "[角色卡] 已穿戴「" + def.name + "」，进入或留在房间即可直接使用";
            } else {
                next = equipSingleExtendedCard(accountKey, def.equipSlot(), 0, null);
                targetBomber = resolveEffectiveBomber(accountKey, 0);
                CharDef restoredDef = BY_BOMBER_ID.get(targetBomber);
                String rName = restoredDef != null ? restoredDef.name : "皮蛋";
                notice = "[角色卡] 已卸下「" + def.name + "」，恢复为「" + rName + "」";
            }
        }

        GmService.syncOnlineEquipmentAndBomber(accountKey, next, targetBomber, notice);
        GmService.log((equipped ? "穿戴" : "卸下") + "角色卡 account=" + accountKey + " bomber=" + bomberId + " (" + def.name + ") -> active=" + targetBomber);
        Map<String, Object> out = getCatalogView(accountKey);
        out.put("bomberId", bomberId);
        out.put("equipped", equipped);
        out.put("activeBomberId", targetBomber);
        return out;
    }

    public static Map<String, Object> selectRoomCharacter(int slotId, int bomberId) throws Exception {
        if (!isValidBomberId(bomberId)) {
            throw new IllegalArgumentException("不支持的角色编号: " + bomberId);
        }
        CharDef def = bomberId == RANDOM_BOMBER ? null : BY_BOMBER_ID.get(bomberId);
        if (def != null && def.experimental) {
            throw new IllegalStateException("「" + def.name + "」" + def.stabilityNote + "，禁止切换以免闪退");
        }
        if (GmService.isMatchRunning()) {
            throw new IllegalStateException("对局进行中不可切换角色，请回等待房间后再切");
        }
        int safeSlot = Math.max(0, Math.min(slotId, 7));
        String[] resultName = {bomberId == RANDOM_BOMBER ? "随机" : def.name};

        GmService.runOnRoomExecutorPublic(() -> {
            Slot[] slots = Room.INSTANCE.getSlots();
            Slot slot = slots[safeSlot];
            User user = slot.getUser();
            if (user == null) {
                throw new IllegalStateException("房间槽位 " + (safeSlot + 1) + "P 当前没有在线玩家（请先进入等待房间）");
            }
            if (!ownsCharacter(user.getAccountKey(), bomberId)) {
                throw new IllegalStateException("角色「" + resultName[0] + "」尚未购买解锁卡，请先在商城购卡或开启 GM 全解锁");
            }
            if (bomberId != RANDOM_BOMBER) {
                user.setSelectedBomber(bomberId);
                if (def != null && "extended".equals(def.tier)) {
                    try {
                        LocalShopAccount acc = LocalShop.INSTANCE.getStore().account(user.getAccountKey());
                        if (acc.getItems().containsKey(def.cardItemId)) {
                            equipSingleExtendedCard(user.getAccountKey(), def.equipSlot(), def.cardItemId, null);
                        }
                    } catch (Throwable ignored) {}
                } else {
                    clearEquippedExtendedCards(user.getAccountKey());
                }
            }
            SlotKt.setBomber(slot, bomberId);
            Room.INSTANCE.BC(SlotBomberKt.SlotBomber(safeSlot, bomberId));
            GmService.safeSendStageNotice(user.getC(), "[角色切换] 已切换为「" + resultName[0] + "」(ID=" + bomberId + ")");
        });

        GmService.log("切换房间角色 slot=" + (safeSlot + 1) + "P bomberId=" + bomberId + " (" + resultName[0] + ")");
        return Map.of("ok", true, "slot", safeSlot, "bomberId", bomberId, "name", resultName[0]);
    }

    public static Map<String, Object> setUnlockAll(boolean enabled, String accountKey) {
        unlockAll = enabled;
        GmService.log("切换全角色 GM 一键全解锁=" + enabled);
        return getCatalogView(accountKey);
    }
}
