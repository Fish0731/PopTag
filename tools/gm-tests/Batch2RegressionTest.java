import bnbemu.data.FxdynMapInfo;
import bnbemu.data.FxdynRecord;
import bnbemu.gm.CharacterRegistry;
import bnbemu.gm.ClassicMapRegistry;
import bnbemu.gm.GmBootstrap;
import bnbemu.gm.GmService;
import bnbemu.gm.NativeQuestService;
import bnbemu.gm.ProgressionService;
import bnbemu.netty.ClientSocket;
import bnbemu.netty.PKT;
import bnbemu.packet.UserInventoryEntry;
import bnbemu.packet.UserInventoryKt;
import bnbemu.server.LocalShop;
import bnbemu.server.LocalShopAccount;
import bnbemu.server.LocalShopStore;
import bnbemu.server.User;
import io.netty.channel.embedded.EmbeddedChannel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Batch 2 isolated regression test (P0-2 / P0-4 / P1-1 / P1-3 / P1-4 / P1-8 / P1-9 / P2-2).
 *
 * MUST be launched with -Dbnbemu.accountsDir=<temp> so the real player1 save is never touched:
 *   java -Dbnbemu.accountsDir="%TEMP%\poptag-batch2-test" -cp "<build>\classes;<game>\server\classes;<libs>" Batch2RegressionTest
 *
 * Exits with 0 only when every assertion passes (System.exit is required because Room/packet
 * statics may keep non-daemon threads alive).
 */
public final class Batch2RegressionTest {

    private static int passed = 0;
    private static final List<String> FAILURES = new ArrayList<>();

    public static void main(String[] args) {
        String accountsDir = System.getProperty("bnbemu.accountsDir", "");
        System.out.println("[TEST] accountsDir = " + accountsDir);
        if (accountsDir.isBlank() || !accountsDir.toLowerCase(Locale.ROOT).contains("temp")) {
            System.out.println("[TEST] REFUSING: -Dbnbemu.accountsDir must point at a temp dir");
            System.exit(2);
        }

        try {
            CharacterRegistry.installShopCards();
        } catch (Throwable t) {
            System.out.println("[TEST] installShopCards failed (non fatal): " + t);
        }

        run("P0-2 统一提交校验 (五项读档不变量)", Batch2RegressionTest::testCommitValidation);
        run("P0-2 128/178 满包边界拒购(扣款前拦截)", Batch2RegressionTest::testBagFullPurchase);
        run("P0-2 超128禁删 20069 扩容卡", Batch2RegressionTest::testDeleteExpansionGuard);
        run("P0-2 删除已装备物品同步清 equip", Batch2RegressionTest::testDeleteEquippedItem);
        run("P0-4 满包领奖不坏档 + receipts 幂等可重试", Batch2RegressionTest::testQuestRewardRetry);
        run("P0-4 成长奖励 receipts 幂等 + 无 .tmp 残留", Batch2RegressionTest::testProgressionReceipt);
        run("P1-1 C273 购卡不被打回 / 清零优先卸下", Batch2RegressionTest::testChangeEquipDecision);
        run("P1-3 2P 同步构造库存不覆盖 1P", Batch2RegressionTest::testTwoPlayerInventory);
        run("GMT8 S198 卸下角色卡后不再下发给客户端", Batch2RegressionTest::testS198UnequippedCardFilter);
        run("P1-4 地图 delegates(含 records) 与 sortOrder", Batch2RegressionTest::testMapRegistry);
        run("P2-2 启动前目录就绪", Batch2RegressionTest::testStartupPrewarm);

        System.out.println();
        System.out.println("[TEST] PASSED=" + passed + " FAILED=" + FAILURES.size());
        for (String f : FAILURES) System.out.println("[TEST] FAIL: " + f);
        System.exit(FAILURES.isEmpty() ? 0 : 1);
    }

    private interface Check { void run() throws Exception; }

    private static void run(String name, Check c) {
        try {
            c.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            FAILURES.add(name + " -> " + t);
            System.out.println("[FAIL] " + name + " -> " + t);
            t.printStackTrace(System.out);
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void expectThrow(String needle, Check c) throws Exception {
        try {
            c.run();
        } catch (Throwable t) {
            String m = String.valueOf(t.getMessage());
            check(m.contains(needle), "expected error containing '" + needle + "' but got: " + m);
            return;
        }
        throw new AssertionError("expected an exception containing '" + needle + "' but nothing was thrown");
    }

    // ==================== Account helpers ====================

    private static Map<Integer, Integer> bagOf(int count, boolean withExpansion) {
        Map<Integer, Integer> m = new LinkedHashMap<>();
        if (withExpansion) m.put(LocalShopStore.BAG_EXPANSION_ID, 1);
        for (int i = 0; m.size() < count; i++) {
            int id = 700000 + i;
            if (id == LocalShopStore.BAG_EXPANSION_ID) continue;
            m.put(id, 1);
        }
        return m;
    }

    private static LocalShopAccount setAccount(
        String key, int lucci, Map<Integer, Integer> items,
        Map<Integer, Map<Integer, Integer>> equip, int exp) throws Exception {
        return GmService.mutateAccountPublic(key, old ->
            new LocalShopAccount(lucci, items, equip, exp, old.getRewardReceipts()));
    }

    /** Proves the persisted file can be reloaded by a BRAND NEW LocalShopStore (restart safety). */
    private static LocalShopAccount reload(String key) {
        LocalShopStore fresh = new LocalShopStore(Path.of(System.getProperty("bnbemu.accountsDir")));
        return fresh.account(key);
    }

    private static CharacterRegistry.CharDef charByName(String fragment) {
        for (CharacterRegistry.CharDef c : CharacterRegistry.CHARACTERS) {
            if (c.cardItemId() > 0 && !c.experimental() && c.name().contains(fragment)) return c;
        }
        return null;
    }

    private static CharacterRegistry.CharDef charByBomber(int bomberId) {
        for (CharacterRegistry.CharDef c : CharacterRegistry.CHARACTERS) {
            if (c.bomberId() == bomberId) return c;
        }
        return null;
    }

    // ==================== T1: commit validation ====================

    private static void testCommitValidation() throws Exception {
        String key = "batch2_valid";
        setAccount(key, 1000, bagOf(5, false), Map.of(), 0);
        GmService.validateAccountBeforeCommit(new LocalShopAccount());

        // (1) negative gold
        expectThrow("金币为负数", () -> GmService.validateAccountBeforeCommit(
            new LocalShopAccount(-1, bagOf(1, false), Map.of(), 0, List.of())));
        // (2) bad item id / count
        expectThrow("物品数据非法", () -> {
            Map<Integer, Integer> bad = new LinkedHashMap<>();
            bad.put(0, 1);
            GmService.validateAccountBeforeCommit(new LocalShopAccount(0, bad, Map.of(), 0, List.of()));
        });
        expectThrow("物品数据非法", () -> {
            Map<Integer, Integer> bad = new LinkedHashMap<>();
            bad.put(5, 70000);
            GmService.validateAccountBeforeCommit(new LocalShopAccount(0, bad, Map.of(), 0, List.of()));
        });
        // (3) over capacity without expansion
        expectThrow("背包已满", () -> GmService.validateAccountBeforeCommit(
            new LocalShopAccount(0, bagOf(129, false), Map.of(), 0, List.of())));
        // (3b) 178 allowed WITH expansion
        GmService.validateAccountBeforeCommit(
            new LocalShopAccount(0, bagOf(178, true), Map.of(), 0, List.of()));
        // (4) equipment slot out of range / missing item
        expectThrow("装备槽位非法", () -> GmService.validateAccountBeforeCommit(
            new LocalShopAccount(0, bagOf(2, false), Map.of(0, Map.of(255, 700000)), 0, List.of())));
        expectThrow("装备引用了背包中不存在的物品", () -> GmService.validateAccountBeforeCommit(
            new LocalShopAccount(0, bagOf(2, false), Map.of(0, Map.of(144, 999999)), 0, List.of())));
        // (5) experience out of range
        expectThrow("经验值越界", () -> GmService.validateAccountBeforeCommit(
            new LocalShopAccount(0, bagOf(2, false), Map.of(), 99_999_999, List.of())));

        // mutateAccount must refuse to persist an invalid target
        expectThrow("背包已满", () -> setAccount("batch2_invalid_target", 0, bagOf(200, true), Map.of(), 0));
        LocalShopStore fresh = new LocalShopStore(Path.of(System.getProperty("bnbemu.accountsDir")));
        LocalShopAccount untouched = fresh.account("batch2_invalid_target");
        check(untouched.getItems().isEmpty(), "rejected account must keep its previous (empty) bag, got "
            + untouched.getItems().size());
    }

    // ==================== T2: 128 / 178 bag boundary ====================

    private static void testBagFullPurchase() throws Exception {
        CharacterRegistry.CharDef pirate = charByName("海盗");
        check(pirate != null, "海盗船长 card definition not found");
        int cost = pirate.price();

        // A) 178 stacks AND the expansion card already owned -> hard full, must be REFUSED before charging
        String a = "batch2_full178";
        setAccount(a, 1_000_000, bagOf(178, true), Map.of(), 0);
        expectThrow("背包已满（上限 128/178 格），请先清理背包", () -> CharacterRegistry.buyCharacterCard(a, pirate.bomberId()));
        LocalShopAccount afterA = reload(a);
        check(afterA.getLucci() == 1_000_000, "gold must NOT be charged on full-bag rejection, got " + afterA.getLucci());
        check(!afterA.getItems().containsKey(pirate.cardItemId()), "card must not be added on rejection");
        check(afterA.getItems().size() == 178, "bag size must stay 178, got " + afterA.getItems().size());

        // B) 128 stacks without expansion -> the purchase is legal: the +50 expansion card is added
        //    BEFORE the card is inserted (128 -> 178 capacity), so 129 stacks are persisted.
        String b = "batch2_full128";
        setAccount(b, 1_000_000, bagOf(128, false), Map.of(), 0);
        Map<String, Object> ok = CharacterRegistry.buyCharacterCard(b, pirate.bomberId());
        check(Boolean.TRUE.equals(ok.get("purchased")), "purchase must report purchased=true");
        LocalShopAccount afterB = reload(b);
        check(afterB.getItems().containsKey(pirate.cardItemId()), "card must be persisted");
        check(afterB.getItems().containsKey(LocalShopStore.BAG_EXPANSION_ID), "expansion card must be auto-added");
        check(afterB.getItems().size() == 130, "bag size must be 130 (128 + expansion + card), got " + afterB.getItems().size());
        check(afterB.getBagCapacity() == 178, "capacity must be 178 after auto expansion");
        check(afterB.getLucci() == 1_000_000 - cost, "gold must be charged exactly " + cost);
        GmService.validateAccountBeforeCommit(afterB);

        // C) 178 stacks WITH expansion -> hard full again (regression guard for the 178 boundary)
        String c = "batch2_full178b";
        setAccount(c, 1_000_000, bagOf(178, true), Map.of(), 0);
        expectThrow("背包已满（上限 128/178 格），请先清理背包", () -> CharacterRegistry.buyCharacterCard(c, pirate.bomberId()));
        LocalShopAccount afterC = reload(c);
        check(afterC.getLucci() == 1_000_000, "gold must NOT be charged at 178 boundary");
        check(afterC.getItems().size() == 178, "bag size must stay 178");

        // D) 127 stacks, no expansion -> succeeds and lands exactly on 128
        String d = "batch2_under128";
        setAccount(d, 1_000_000, bagOf(127, false), Map.of(), 0);
        CharacterRegistry.buyCharacterCard(d, pirate.bomberId());
        LocalShopAccount afterD = reload(d);
        check(afterD.getItems().size() == 128, "bag size must be 128, got " + afterD.getItems().size());
        GmService.validateAccountBeforeCommit(afterD);
        System.out.println("       [info] 海盗船长 cost=" + cost
            + " | 128(no-exp)->130(+expansion), 178(+exp)->rejected, 127->128");
    }

    // ==================== T3: delete expansion guard ====================

    private static void testDeleteExpansionGuard() throws Exception {
        String key = "batch2_del_exp";
        setAccount(key, 100, bagOf(141, true), Map.of(), 0); // 20069 + 140 others
        expectThrow("当前背包超过 128 种物品，无法删除背包扩容卡", () -> GmService.deleteItem(key, LocalShopStore.BAG_EXPANSION_ID));
        LocalShopAccount kept = reload(key);
        check(kept.getItems().containsKey(LocalShopStore.BAG_EXPANSION_ID), "expansion card must still be there");
        check(kept.getBagCapacity() == 178, "capacity must still be 178");

        // Shrink to 128 total (20069 + 127) -> now the removal is legal
        Map<Integer, Integer> okBag = bagOf(128, true);
        setAccount(key, 100, okBag, Map.of(), 0);
        GmService.deleteItem(key, LocalShopStore.BAG_EXPANSION_ID);
        LocalShopAccount after = reload(key);
        check(!after.getItems().containsKey(LocalShopStore.BAG_EXPANSION_ID), "expansion card must be removed");
        check(after.getItems().size() == 127, "remaining stacks must be 127, got " + after.getItems().size());
        check(after.getBagCapacity() == 128, "capacity must fall back to 128");
        GmService.validateAccountBeforeCommit(after);
    }

    // ==================== T4: delete equipped item ====================

    private static void testDeleteEquippedItem() throws Exception {
        String key = "batch2_del_equipped";
        int itemId = 10000;
        Map<Integer, Integer> items = new LinkedHashMap<>();
        items.put(itemId, 5);
        items.put(10001, 5);
        Map<Integer, Map<Integer, Integer>> equip = new LinkedHashMap<>();
        equip.put(0, new LinkedHashMap<>(Map.of(144, itemId)));
        setAccount(key, 100, items, equip, 0);

        GmService.deleteItem(key, itemId);
        LocalShopAccount after = reload(key);
        check(!after.getItems().containsKey(itemId), "item must be deleted");
        for (Map<Integer, Integer> bucket : after.getEquipment().values()) {
            check(!bucket.containsValue(itemId), "equipment must no longer reference the deleted item");
        }
        GmService.validateAccountBeforeCommit(after);
    }

    // ==================== T5: quest reward retry + receipt ====================

    private static void testQuestRewardRetry() throws Exception {
        String key = "batch2_quest_retry";
        setAccount(key, 0, bagOf(178, true), Map.of(), 0);

        Method grant = NativeQuestService.class.getDeclaredMethod(
            "grantItemsAndGold", String.class, String.class, int.class, Map.class, String.class);
        grant.setAccessible(true);

        Map<Integer, Integer> rewardItems = new LinkedHashMap<>();
        rewardItems.put(10000, 5);
        rewardItems.put(10001, 5);

        Object r1 = grant.invoke(null, key, "quest-welcome-13", 10_000, rewardItems, "[TEST] 满包领奖");
        check(Boolean.FALSE.equals(r1), "full-bag grant must fail (retryable), got " + r1);
        LocalShopAccount blocked = reload(key);
        check(blocked.getLucci() == 0, "no gold on failed grant, got " + blocked.getLucci());
        check(!blocked.getRewardReceipts().contains("quest-welcome-13"), "no receipt on failed grant");
        check(blocked.getItems().size() == 178, "bag must stay 178");

        // Free two slots, retry: exactly one payout, receipt recorded, save readable
        Map<Integer, Integer> freed = new LinkedHashMap<>(bagOf(176, true));
        setAccount(key, 0, freed, Map.of(), 0);
        Object r2 = grant.invoke(null, key, "quest-welcome-13", 10_000, rewardItems, "[TEST] 满包领奖重试");
        check(Boolean.TRUE.equals(r2), "retry must succeed, got " + r2);
        LocalShopAccount ok = reload(key);
        check(ok.getLucci() == 10_000, "gold must be +10000 once, got " + ok.getLucci());
        check(ok.getRewardReceipts().contains("quest-welcome-13"), "receipt must be persisted");
        check(ok.getItems().getOrDefault(10000, 0) == 5, "reward needles must be granted");
        GmService.validateAccountBeforeCommit(ok);

        // Replay the same receipt -> no double payout
        Object r3 = grant.invoke(null, key, "quest-welcome-13", 10_000, rewardItems, "[TEST] 重放");
        check(Boolean.TRUE.equals(r3), "replay must be treated as already granted");
        LocalShopAccount replay = reload(key);
        check(replay.getLucci() == 10_000, "replay must not pay twice, got " + replay.getLucci());

        // Quest state file itself must be readable and leave no .tmp behind
        NativeQuestService.QuestStateData st = NativeQuestService.loadQuestState(key);
        NativeQuestService.saveQuestState(key, st);
        NativeQuestService.saveQuestState(key, NativeQuestService.loadQuestState(key));
        Path dir = Path.of(System.getProperty("bnbemu.accountsDir"), "gm-progress");
        check(Files.isDirectory(dir), "gm-progress dir must exist");
        try (var s = Files.list(dir)) {
            check(s.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")), "no .tmp files may remain");
        }
    }

    // ==================== T6: progression receipt ====================

    private static void testProgressionReceipt() throws Exception {
        String key = "batch2_prog_receipt";
        setAccount(key, 0, bagOf(3, false), Map.of(), 0);

        Method grant = ProgressionService.class.getDeclaredMethod(
            "grantBundle", String.class, String.class, int.class, int.class, List.class, String.class);
        grant.setAccessible(true);

        List<?> empty = List.of();
        grant.invoke(null, key, "prog-ms-5", 5_000, 0, empty, "[TEST] 等级礼包");
        LocalShopAccount first = reload(key);
        check(first.getLucci() == 5_000, "milestone gold must be granted once, got " + first.getLucci());
        check(first.getRewardReceipts().contains("prog-ms-5"), "progression receipt must be persisted");

        grant.invoke(null, key, "prog-ms-5", 5_000, 0, empty, "[TEST] 等级礼包重放");
        LocalShopAccount second = reload(key);
        check(second.getLucci() == 5_000, "replay must not pay twice, got " + second.getLucci());
        GmService.validateAccountBeforeCommit(second);

        Path dir = Path.of(System.getProperty("bnbemu.accountsDir"), "gm-progress");
        try (var s = Files.list(dir)) {
            check(s.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")), "no .tmp progress files may remain");
        }
    }

    // ==================== T7: C273 decision ====================

    private static void testChangeEquipDecision() throws Exception {
        CharacterRegistry.CharDef brown = charByName("布朗");
        CharacterRegistry.CharDef pirate = charByName("海盗");
        check(brown != null && pirate != null, "布朗熊/海盗船长 definitions required");
        int brownCard = brown.cardItemId();
        int brownSlot = brown.equipSlot();
        int pirateCard = pirate.cardItemId();
        int pirateSlot = pirate.equipSlot();
        check(brownSlot >= 152 && pirateSlot >= 152, "extended cards must live in slots >= 152");

        String key = "batch2_c273";
        Map<Integer, Integer> items = new LinkedHashMap<>();
        items.put(brownCard, 1);
        items.put(pirateCard, 1);
        Map<Integer, Map<Integer, Integer>> equip = new LinkedHashMap<>();
        equip.put(0, new LinkedHashMap<>(Map.of(brownSlot, brownCard)));
        setAccount(key, 1000, items, equip, 0);

        // Just bought 海盗船长: residual 布朗熊 positive slot must NOT win, regardless of order
        GmBootstrap.recordCardPurchase(key, 0, pirateCard);
        check(GmBootstrap.decideExtendedCardAction(key, 0,
                List.of(), List.of(brownCard, pirateCard), brownCard, brownSlot) == pirateCard,
            "purchase must win over residual slot (brown first)");
        check(GmBootstrap.decideExtendedCardAction(key, 0,
                List.of(), List.of(pirateCard, brownCard), brownCard, brownSlot) == pirateCard,
            "purchase must win over residual slot (pirate first)");

        // Explicit zero on the equipped slot wins over a residual positive slot
        check(GmBootstrap.decideExtendedCardAction("batch2_c273_nopurchase", 0,
                List.of(brownSlot), List.of(brownCard), brownCard, brownSlot) == 0,
            "explicit 0 on equipped slot must unequip");

        // No explicit intent -> keep authoritative card (never 'last item wins')
        check(GmBootstrap.decideExtendedCardAction("batch2_c273_nopurchase", 0,
                List.of(), List.of(brownCard), brownCard, brownSlot) == -1,
            "no new card -> keep authoritative card");

        // DB half: equipping the pirate really replaces brown, and unequip really clears it
        CharacterRegistry.equipSingleExtendedCard(key, pirateSlot, pirateCard, null);
        Map<Integer, Integer> eq0 = reload(key).getEquipment().get(0);
        check(eq0 != null && eq0.get(pirateSlot) == pirateCard, "pirate card must be persisted at its slot");
        check(eq0 == null || !eq0.containsValue(brownCard), "brown bear card must have been cleared");

        CharacterRegistry.equipSingleExtendedCard(key, pirateSlot, 0, null);
        Map<Integer, Integer> afterUnequip = reload(key).getEquipment().get(0);
        check(afterUnequip == null || afterUnequip.isEmpty(), "unequip must leave no extended card behind");
        GmService.validateAccountBeforeCommit(reload(key));
    }

    // ==================== T8: 2P inventory sync ====================

    private static void testTwoPlayerInventory() throws Exception {
        String keyA = "batch2_p1";
        String keyB = "batch2_p2";
        Map<Integer, Integer> bagA = new LinkedHashMap<>();
        bagA.put(801, 1);
        Map<Integer, Integer> bagB = new LinkedHashMap<>();
        bagB.put(802, 1);
        setAccount(keyA, 111, bagA, Map.of(), 0);
        setAccount(keyB, 222, bagB, Map.of(), 0);

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast(new io.netty.channel.ChannelOutboundHandlerAdapter() {
            @Override
            public void write(io.netty.channel.ChannelHandlerContext ctx, Object msg, io.netty.channel.ChannelPromise promise) throws Exception {
                ctx.write(msg, promise);
            }
        });
        ClientSocket socket = new ClientSocket();
        socket.setCh(channel);
        socket.setCtx(channel.pipeline().firstContext());
        User u1 = new User(socket, 1, "P1", 1, 111, 0, 0, 0, 0, "", "", keyA);
        User u2 = new User(socket, 2, "P2", 1, 222, 0, 0, 0, 0, "", "", keyB);
        socket.getUsers().add(u1);
        socket.getUsers().add(u2);
        GmBootstrap.ACTIVE_SOCKETS.add(socket);

        try {
            LocalShopAccount accB = LocalShop.INSTANCE.getStore().account(keyB);
            GmService.syncOnlineEquipmentAndBomber(keyB, accB, 5, null);
            channel.runPendingTasks();

            Object inventoryPkt = null;
            for (Object out : channel.outboundMessages()) {
                if (out != null && out.getClass().getName().contains("UserInventory")) {
                    inventoryPkt = out;
                    break;
                }
            }
            check(inventoryPkt != null, "an S198 UserInventory packet must be sent");

            @SuppressWarnings("unchecked")
            List<List<Object>> inventories = (List<List<Object>>) readInventories(inventoryPkt);
            check(inventories != null && inventories.size() >= 2, "packet must carry two inventories");

            boolean p1Has801 = containsItem(inventories.get(0), 801);
            boolean p1Has802 = containsItem(inventories.get(0), 802);
            boolean p2Has802 = containsItem(inventories.get(1), 802);
            check(p1Has801, "inventory[0] must be built from 1P (item 801)");
            check(!p1Has802, "inventory[0] must NOT be overwritten by 2P item 802");
            check(p2Has802, "inventory[1] must be built from 2P (item 802)");
        } finally {
            GmBootstrap.ACTIVE_SOCKETS.remove(socket);
            channel.finishAndReleaseAll();
        }
    }

    // ==================== T8b: GMT8 S198 unequipped character card filter ====================

    /**
     * CA.exe 0x0065d55f pushes every cat==16 entry into bucket 6 even at slot 255, so an unequipped super
     * card keeps painting its 3x3 avatar. The server must therefore strip character cards that are not in a
     * real equip slot of the authoritative account, while leaving ordinary bag items untouched.
     */
    private static void testS198UnequippedCardFilter() throws Exception {
        CharacterRegistry.CharDef kephi = charByBomber(11); // 墩小爷 (native super, slot 151)
        check(kephi != null, "墩小爷 definition not found");
        int card = kephi.cardItemId();
        int slot = kephi.equipSlot();
        check(slot >= 144 && slot <= 167, "墩小爷 must live in equip slot 144..167, got " + slot);
        int plainItem = 700123;

        String key = "batch2_s198_card";
        Map<Integer, Integer> items = new LinkedHashMap<>();
        items.put(card, 1);
        items.put(plainItem, 1);
        setAccount(key, 1000, items, Map.of(0, new LinkedHashMap<>(Map.of(slot, card))), 0);

        // The filter only needs the owning users/account; no Netty pipeline is involved here.
        ClientSocket socket = new ClientSocket();
        User u = new User(socket, 1, "P1", 1, 1000, 0, 0, 0, 0, "", "", key);
        socket.getUsers().add(u);

        // A-D: the four packet shapes that decide bucket 6 in CA.exe
        {
            // (A) unequipped: the card travels as a slot-255 bag entry -> must be filtered out
            PKT rawBag = buildInventory(card, 255, plainItem);
            PKT cleanBag = GmBootstrap.sanitizeOutboundUserInventory(rawBag, socket);
            check(cleanBag != rawBag, "an unequipped character card must force a rebuilt S198");
            List<List<Object>> bagInvs = inventoriesOf(cleanBag);
            check(!containsItem(bagInvs.get(0), card), "slot-255 character card must not reach CA.exe");
            check(containsItem(bagInvs.get(0), plainItem), "ordinary bag items must be preserved");
            check(!containsItem(bagInvs.get(0), 2082), "unowned phantom 2082 must stay filtered (P1-1)");

            // (B) equipped: the card sits in its real equip slot -> must be forwarded untouched
            setAccount(key, 1000, items, Map.of(0, new LinkedHashMap<>(Map.of(slot, card))), 0);
            PKT rawEquipped = buildInventory(card, slot, plainItem, false);
            PKT cleanEquipped = GmBootstrap.sanitizeOutboundUserInventory(rawEquipped, socket);
            check(cleanEquipped == rawEquipped, "an equipped character card must pass through unchanged");
            List<List<Object>> eqInvs = inventoriesOf(cleanEquipped);
            check(containsItem(eqInvs.get(0), card), "equipped character card must still be sent");
            check(slotOf(eqInvs.get(0), card) == slot,
                "equipped character card must keep its equip slot " + slot);

            // (C) unequip again (equipment cleared) -> the card must disappear even if still owned
            setAccount(key, 1000, items, Map.of(), 0);
            PKT rawUnequip = buildInventory(card, 255, plainItem);
            PKT cleanUnequip = GmBootstrap.sanitizeOutboundUserInventory(rawUnequip, socket);
            check(!containsItem(inventoriesOf(cleanUnequip).get(0), card),
                "after unequipping, S198 must no longer carry 墩小爷");

            // (D) stale equip slot that no longer maps to the card -> filtered as well
            setAccount(key, 1000, items, Map.of(0, new LinkedHashMap<>(Map.of(slot, plainItem))), 0);
            PKT rawStale = buildInventory(card, slot, plainItem);
            PKT cleanStale = GmBootstrap.sanitizeOutboundUserInventory(rawStale, socket);
            check(!containsItem(inventoriesOf(cleanStale).get(0), card),
                "a slot not mapped to this card must not be trusted");
            System.out.println("       [info] 墩小爷 card=" + card + " slot=" + slot
                + " | 255->filtered, equipped->kept, unequipped->filtered, stale slot->filtered");
        }
    }

    private static PKT buildInventory(int cardItemId, int cardSlot, int plainItemId) {
        return buildInventory(cardItemId, cardSlot, plainItemId, true);
    }

    private static PKT buildInventory(int cardItemId, int cardSlot, int plainItemId, boolean withPhantom) {
        UserInventoryEntry cardEntry = new UserInventoryEntry(
            cardItemId, cardSlot, 1, "", new byte[8], 2_400_000, 0);
        UserInventoryEntry plainEntry = new UserInventoryEntry(
            plainItemId, 255, 1, "", new byte[8], 2_400_000, 0);
        List<UserInventoryEntry> bag = new ArrayList<>();
        bag.add(cardEntry);
        bag.add(plainEntry);
        if (withPhantom) {
            bag.add(new UserInventoryEntry(2082, 255, 1, "", new byte[8], 2_400_000, 0));
        }
        return UserInventoryKt.UserInventory(List.of(bag, List.of()));
    }

    @SuppressWarnings("unchecked")
    private static List<List<Object>> inventoriesOf(PKT pkt) throws Exception {
        Object invs = readInventories(pkt);
        check(invs instanceof List, "packet must carry an inventories list");
        return (List<List<Object>>) invs;
    }

    private static int slotOf(List<Object> entries, int itemId) throws Exception {
        if (entries == null) return -1;
        for (Object e : entries) {
            if (e == null) continue;
            Method item = e.getClass().getMethod("getItemId");
            if (((Number) item.invoke(e)).intValue() != itemId) continue;
            Method slot = e.getClass().getMethod("getSlot");
            return ((Number) slot.invoke(e)).intValue();
        }
        return -1;
    }

    private static Object readInventories(Object pkt) throws Exception {
        for (Field f : pkt.getClass().getDeclaredFields()) {
            if (!f.getName().contains("inventories")) continue;
            f.setAccessible(true);
            return f.get(pkt);
        }
        return null;
    }

    private static boolean containsItem(List<Object> entries, int itemId) throws Exception {
        if (entries == null) return false;
        for (Object e : entries) {
            if (e == null) continue;
            Method m = e.getClass().getMethod("getItemId");
            if (((Number) m.invoke(e)).intValue() == itemId) return true;
        }
        return false;
    }

    // ==================== T9: map registry ====================

    private static void testMapRegistry() throws Exception {
        ClassicMapRegistry.installClassicMaps();
        List<FxdynRecord> records = FxdynMapInfo.INSTANCE.getRecords();
        List<FxdynRecord> game = FxdynMapInfo.INSTANCE.getGameRecords();
        check(records.size() > 109, "records$delegate must expose the merged table, got " + records.size());
        check(records.size() == game.size(), "records and gameRecords must stay in sync: "
            + records.size() + " vs " + game.size());

        check(sortOrderOf(records, "MonPen01") == 276, "MonPen01 sortOrder must be 276, got " + sortOrderOf(records, "MonPen01"));
        check(sortOrderOf(records, "Patrit14") == 521, "Patrit14 sortOrder must be 521, got " + sortOrderOf(records, "Patrit14"));
        check(sortOrderOf(records, "Cemetery04") == 53, "Cemetery04 sortOrder must be 53, got " + sortOrderOf(records, "Cemetery04"));
        check(indexOf(records, "Cemetery04") >= 0, "classic-only map must be visible through getRecords()");
        check(ClassicMapRegistry.isValidClientMap("MonPen01", 276), "MonPen01 must validate against fx.idx");
        check(ClassicMapRegistry.isVirtualRandomMap("MonPenRandom"), "random entry must be flagged virtual");
        check(!ClassicMapRegistry.isVirtualRandomMap("MonPen01"), "concrete map must not be flagged random");
        System.out.println("       [info] records=" + records.size() + " MonPen01=276 Patrit14=521 Cemetery04=53");
    }

    private static int sortOrderOf(List<FxdynRecord> list, String name) {
        for (FxdynRecord r : list) {
            if (name.equalsIgnoreCase(r.getName())) return r.getSortOrder();
        }
        return -1;
    }

    private static int indexOf(List<FxdynRecord> list, String name) {
        for (int i = 0; i < list.size(); i++) {
            if (name.equalsIgnoreCase(list.get(i).getName())) return i;
        }
        return -1;
    }

    // ==================== T10: startup prewarm ====================

    private static void testStartupPrewarm() throws Exception {
        NativeQuestService.prewarm();
        ProgressionService.prewarm();
        Path dir = Path.of(System.getProperty("bnbemu.accountsDir"), "gm-progress");
        check(Files.isDirectory(dir), "gm-progress must exist before any listener starts");
        check(ClassicMapRegistry.getInstalledCount() > 0, "classic maps must be installed before listen");
    }
}
